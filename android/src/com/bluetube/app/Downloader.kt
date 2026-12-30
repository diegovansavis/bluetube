package com.bluetube.app

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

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

    /** Extrai o id do vídeo de watch?v=, youtu.be/, /shorts/, /live/. */
    fun videoIdOf(pageUrl: String): String? {
        val u = pageUrl.lowercase()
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
     *  sites e apps de terceiros usam. Se expirar, caímos no plano B:
     *  raspar a chave vigente da página do vídeo. */
    private const val FALLBACK_KEY = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w"

    fun resolve(context: Context, pageUrl: String, audioOnly: Boolean = false): Resolved? {
        return try {
            val vid = videoIdOf(pageUrl) ?: return null
            val body = playerBody(vid)
            // plano A: API direta com a chave conhecida — rápido e sem
            // depender de baixar a página inteira do YouTube
            var j = fetchPlayer(FALLBACK_KEY, body)
            if (j?.optJSONObject("streamingData") == null) {
                // plano B: raspa a chave vigente na página do vídeo
                val page = httpGet("https://www.youtube.com/watch?v=$vid", mapOf(
                    "Accept-Language" to "pt-BR,pt;q=0.9"
                )) ?: return null
                val key = Regex("\"INNERTUBE_API_KEY\"\\s*:\\s*\"([^\"]+)\"").find(page)?.groupValues?.get(1)
                    ?: return null
                j = fetchPlayer(key, body) ?: return null
            }
            val sd = j.optJSONObject("streamingData") ?: return null
            val title = sdTitle(j, vid)
            pickFormat(context, sd, title, audioOnly)
        } catch (e: Exception) {
            null
        }
    }

    private fun playerBody(vid: String): String {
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
        }.toString()
    }

    /** POST no youtubei/v1/player; devolve a resposta inteira ou null. */
    private fun fetchPlayer(key: String, body: String): JSONObject? {
        return try {
            val api = "https://www.youtube.com/youtubei/v1/player?key=$key&prettyPrint=false"
            val resp = httpPost(api, body, mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "User-Agent" to "com.google.android.youtube/20.10.38 (Linux; U; Android 11)"
            )) ?: return null
            JSONObject(resp)
        } catch (e: Exception) { null }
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

    private fun httpGet(url: String, headers: Map<String, String>): String? {
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 20000
            c.instanceFollowRedirects = true
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
            readAll(c)
        } catch (e: Exception) { null }
    }

    private fun httpPost(url: String, body: String, headers: Map<String, String>): String? {
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 20000
            c.requestMethod = "POST"
            c.doOutput = true
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            readAll(c)
        } catch (e: Exception) { null }
    }

    private fun readAll(c: HttpURLConnection): String? {
        return try {
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            stream?.let {
                BufferedReader(InputStreamReader(it, StandardCharsets.UTF_8)).use { br -> br.readText() }
            }
        } catch (e: Exception) { null } finally { c.disconnect() }
    }
}
