package com.bluetube.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import org.json.JSONObject

/**
 * Download de vídeos do YouTube no BlueTube.
 *
 * Resolve o vídeo pela API interna do YouTube (InnerTube, mesmo endpoint
 * que o site usa) com contexto de cliente Android — que devolve URLs
 * diretas de stream, sem propaganda. Depois baixa com o DownloadManager
 * do sistema, que já mostra notificação de progresso e conclui sozinho.
 *
 * Limitação honesta: formatos que exigem decifrar assinatura (signatureCipher)
 * são pulados — o cliente Android quase sempre devolve URL direta.
 */
object Downloader {

    data class Resolved(val url: String, val mime: String, val title: String, val ext: String)

    /** Extrai o id do vídeo de watch?v=, youtu.be/, /shorts/, /live/.
     *  CUIDADO: ids do YouTube são case-sensitive — NUNCA usar
     *  lowercase() aqui (era a causa do playabilityStatus=ERROR). */
    fun videoIdOf(pageUrl: String): String? {
        val u = pageUrl
        var id: String? = null
        Regex("[?&]v=([a-zA-Z0-9_-]{11})").find(u)?.let { id = it.groupValues[1] }
        if (id == null) Regex("youtu\\.be/([a-zA-Z0-9_-]{11})").find(u)?.let { id = it.groupValues[1] }
        if (id == null) Regex("/(?:shorts|live|embed)/([a-zA-Z0-9_-]{11})").find(u)?.let { id = it.groupValues[1] }
        return id
    }

    /**
     * Baixa a página do vídeo, descobre a chave pública da API
     * (INNERTUBE_API_KEY embutida pelo próprio YouTube) e pede o
     * player no endpoint youtubei com contexto Android.
     */
    /** Chave pública do InnerTube para o cliente Android — a mesma que
     *  sites e apps de terceiros usam. O POST e feito DENTRO do WebView
     *  (sessao real do YouTube): o youtubei recusa chamadas HTTP
     *  diretas do app com playabilityStatus=ERROR. */
    const val FALLBACK_KEY = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w"

    /** Corpo do POST youtubei/v1/player com contexto Android — devolve
     *  URLs diretas de stream, sem assinatura. */
    fun playerBodyJson(vid: String): String {
        return JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "ANDROID")
                    put("clientVersion", "20.10.38")
                    put("androidSdkVersion", 30)
                    put("hl", "pt")
                    put("gl", "BR")
                })
            })
            put("videoId", vid)
            // flags que o app oficial manda: sem elas o youtubei
            // responde playabilityStatus=ERROR de forma intermitente
            put("contentCheckOk", true)
            put("racyCheckOk", true)
        }.toString()
    }

    /** JS executado no WebView: pede o player na API do YouTube com a
     *  sessao da pagina e devolve o JSON cru via BlueTube.dlResult.
     *  Tenta ate 3x: o youtubei devolve ERROR intermitente para o
     *  cliente Android quando falta PO token. */
    fun fetchPlayerJs(vid: String): String {
        val body = playerBodyJson(vid).replace("'", "\\'")
        return """(function(){try{
var tries=0;
function go(){
fetch('https://www.youtube.com/youtubei/v1/player?key=$FALLBACK_KEY&prettyPrint=false',
{method:'POST',headers:{'Content-Type':'application/json'},body:'$body'})
.then(function(r){return r.text();})
.then(function(t){
var ok=false;try{var j=JSON.parse(t);ok=!!(j.streamingData&&j.streamingData.adaptiveFormats&&j.streamingData.adaptiveFormats.length);}catch(e){}
if(ok||++tries>=5){try{window.BlueTube.dlResult(t);}catch(e){}}
else{setTimeout(go,1200);}})
.catch(function(){if(++tries>=5){try{window.BlueTube.dlResult('');}catch(e){}}else{setTimeout(go,1200);}});}
go();
}catch(e){try{window.BlueTube.dlResult('');}catch(e2){}}})()"""
    }

    /** Recebe o JSON do player (vindo do WebView), extrai streamingData
     *  e escolhe o formato. Devolve null se nao der. */
    fun resolveJson(context: Context, jsonText: String, audioOnly: Boolean): Resolved? {
        return try {
            if (jsonText.isEmpty()) { android.util.Log.w("BlueTube", "resolveJson: json vazio"); return null }
            val j = JSONObject(jsonText)
            val sd = j.optJSONObject("streamingData") ?: run {
                val ps = j.optJSONObject("playabilityStatus")?.optString("status", "?")
                android.util.Log.w("BlueTube", "resolveJson: sem streamingData playability=$ps")
                return null
            }
            val vid = j.optJSONObject("videoDetails")?.optString("videoId") ?: "video"
            val title = sdTitle(j, vid)
            val r = pickFormat(context, sd, title, audioOnly)
            if (r == null) android.util.Log.w("BlueTube", "resolveJson: pickFormat null audio=$audioOnly")
            r
        } catch (e: Exception) {
            android.util.Log.e("BlueTube", "resolveJson exception", e)
            null
        }
    }

    private fun sdTitle(j: JSONObject, vid: String): String {
        return try {
            j.optJSONObject("videoDetails")?.optString("title")?.ifEmpty { "video_$vid" }
                ?: "video_$vid"
        } catch (e: Exception) { "video_$vid" }
    }

    /** Baixa só o áudio: melhor faixa de audio por bitrate.
     *  mp4a vira .m4a (toca em tudo); webm/opus vira .webm. */
    private fun pickAudio(sd: JSONObject, title: String): Resolved? {
        var best: JSONObject? = null
        var bestScore = -1
        var bestExt = "m4a"
        val arrays = listOf(sd.optJSONArray("formats"), sd.optJSONArray("adaptiveFormats"))
        for (a in arrays) {
            a ?: continue
            for (i in 0 until a.length()) {
                val f = a.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType", "")
                if (!mime.startsWith("audio/")) continue
                if (f.optString("url").isEmpty() || f.optString("signatureCipher").isNotEmpty()) continue
                // bitrate vem no mimeType (audio/webm; codecs="opus"; bitrate=251675) ou no campo bitrate
                val mBr = Regex("bitrate=(\\d+)").find(mime)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val br = if (mBr > 0) mBr else f.optInt("bitrate", f.optInt("averageBitrate", 0))
                // mp4a (AAC) pontua um pouco mais: .m4a toca em qualquer aparelho
                val score = br + if (mime.contains("mp4")) 5000 else 0
                if (score > bestScore) {
                    bestScore = score; best = f
                    bestExt = if (mime.contains("mp4")) "m4a" else "webm"
                }
            }
        }
        return best?.let { Resolved(it.optString("url"), it.optString("mimeType", "audio/mp4"), safeName(title), bestExt) }
    }

    /** Prefere mp4 muxado (vídeo+áudio juntos) até a qualidade escolhida. */
    private fun pickFormat(context: Context, sd: JSONObject, title: String, audioOnly: Boolean): Resolved? {
        if (audioOnly) return pickAudio(sd, title)
        val pref = context.getSharedPreferences("bt", Context.MODE_PRIVATE)
            .getString("dl_quality", "1080") ?: "1080"
        val maxH = when (pref) {
            "360" -> 360; "480" -> 480; "720" -> 720
            "1080" -> 1080; "1440" -> 1440; "2160" -> 2160
            else -> 1080
        }
        val formats = mutableListOf<JSONObject>()
        sd.optJSONArray("formats")?.let { a -> for (i in 0 until a.length()) a.optJSONObject(i)?.let { formats.add(it) } }
        // muxados primeiro (tocam em qualquer lugar); se não houver, pega o
        // melhor vídeo adaptativo (sem áudio) como fallback honesto
        var bestMuxed: JSONObject? = null
        var bestH = -1
        var bestFps = -1
        for (f in formats) {
            val mime = f.optString("mimeType", "")
            if (!mime.contains("mp4")) continue
            if (f.optString("url").isEmpty() || f.optString("signatureCipher").isNotEmpty()) continue
            val h = f.optInt("height", 0)
            val fps = f.optInt("fps", 30)
            // mesma altura: prefere 60fps quando o video tem
            if (h <= maxH && (h > bestH || (h == bestH && fps > bestFps))) {
                bestH = h; bestFps = fps; bestMuxed = f
            }
        }
        if (bestMuxed != null) {
            val h = bestMuxed.optInt("height", 0)
            val ext = "mp4"
            val safe = safeName(title)
            return Resolved(bestMuxed.optString("url"), "video/mp4", safe, ext)
        }
        // fallback: melhor adaptativo de vídeo (o usuário pode juntar áudio depois;
        // baixamos mesmo assim para não deixar sem opção)
        var bestV: JSONObject? = null
        var bestVh = -1
        var bestVfps = -1
        sd.optJSONArray("adaptiveFormats")?.let { a ->
            for (i in 0 until a.length()) {
                val f = a.optJSONObject(i) ?: continue
                val mime = f.optString("mimeType", "")
                if (!mime.startsWith("video/mp4")) continue
                if (f.optString("url").isEmpty() || f.optString("signatureCipher").isNotEmpty()) continue
                val h = f.optInt("height", 0)
                val fps = f.optInt("fps", 30)
                if (h <= maxH && (h > bestVh || (h == bestVh && fps > bestVfps))) {
                    bestVh = h; bestVfps = fps; bestV = f
                }
            }
        }
        val picked = bestV
        if (picked != null) {
            return Resolved(picked.optString("url"), "video/mp4", safeName(title), "mp4")
        }
        return null
    }

    private fun safeName(s: String): String {
        return s.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim()
            .take(80).ifEmpty { "video" }
    }

    /** Enfileira o download no DownloadManager do sistema. */
    fun enqueue(context: Context, r: Resolved): Long {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val req = DownloadManager.Request(Uri.parse(r.url))
            .setTitle(r.title)
            .setDescription("BlueTube — baixando vídeo")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(
                if (r.mime.startsWith("audio/")) Environment.DIRECTORY_MUSIC
                else Environment.DIRECTORY_MOVIES,
                "BlueTube/${r.title}.${r.ext}")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
        return dm.enqueue(req)
    }
}
