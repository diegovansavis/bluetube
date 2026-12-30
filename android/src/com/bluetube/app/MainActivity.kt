package com.bluetube.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * BlueTube — YouTube sem anúncio, tema escuro e downloads.
 *
 * O conteúdo é o YouTube móvel dentro do WebView (a interface que o
 * Diego conhece), com uma barra própria em cima no estilo BlueTube.
 * Anúncios morrem em 3 camadas (rede, reescrita do HTML e limpeza da
 * API interna) — a mesma técnica validada no VelozBrowser.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var topBar: LinearLayout
    private lateinit var searchBox: LinearLayout
    private lateinit var searchEdit: EditText
    private var fullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingIntentUrl: String? = null
    private var fakeFs = false

    companion object {
        const val HOME = "https://m.youtube.com/"
        const val UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val UPDATE_API = "https://api.github.com/repos/diegovansavis/bluetube/releases/latest"
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.parseColor("#0B1B33")
        window.navigationBarColor = Color.parseColor("#0B1B33")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B1B33"))
        }
        topBar = buildTopBar()
        root.addView(topBar)
        searchBox = buildSearchBar()
        root.addView(searchBox)

        web = WebView(this)
        // depuração do WebView ligada: permite inspecionar a pagina
        // via chrome://inspect e CDP (essencial para diagnosticar a ponte JS)
        WebView.setWebContentsDebuggingEnabled(true)
        val ws = web.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        @Suppress("DEPRECATION") ws.databaseEnabled = true
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.mediaPlaybackRequiresUserGesture = false
        ws.setSupportMultipleWindows(true)
        ws.javaScriptCanOpenWindowsAutomatically = true
        ws.userAgentString = UA
        ws.loadsImagesAutomatically = true
        ws.blockNetworkImage = false
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(web, true)
        }

        web.addJavascriptInterface(Bridge(), "BlueTube")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?, request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                // bloqueia anúncios na rede antes de baixarem
                if (AdBlock.isBlocked(url)) {
                    return WebResourceResponse("text/plain", "utf-8",
                        ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                searchBox.visibility = View.GONE
                // injeta o bloqueio o mais cedo possível: no onPageStarted
                // o documento já existe e os scripts do YouTube ainda não
                // rodaram — os ganchos de fetch/XHR entram antes da
                // primeira resposta da API, sem baixar a página 2x
                view?.evaluateJavascript(AdBlock.PAGE_SCRIPT, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // reforço: se a reescrita não pegou (cache, redirect),
                // injeta de novo — os ganchos de API ainda ajudam
                view?.evaluateJavascript(AdBlock.PAGE_SCRIPT, null)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url == null) return false
                // intents do YouTube (app oficial) e outros esquemas externos
                if (url.startsWith("intent://")) {
                    try {
                        startActivity(Intent.parseUri(url, Intent.URI_INTENT_SCHEME))
                    } catch (e: Exception) {
                        val fallback = url.substringAfter("S.browser_fallback_url=")
                        if (fallback.isNotEmpty() && fallback != url) view?.loadUrl(fallback)
                    }
                    return true
                }
                if (!url.startsWith("http")) {
                    try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    catch (e: Exception) {}
                    return true
                }
                return false
            }

            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    view?.loadDataWithBaseURL(request.url.toString(), errorPage(), "text/html", "utf-8", null)
                }
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {}

            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                resultMsg: android.os.Message?
            ): Boolean {
                // window.open / target=_blank abre na mesma janela
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = view
                resultMsg.sendToTarget()
                return true
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (fullscreenView != null) { callback?.onCustomViewHidden(); return }
                if (view == null) { callback?.onCustomViewHidden(); return }
                fullscreenView = view
                customViewCallback = callback
                val decor = window.decorView as FrameLayout
                decor.addView(view, FrameLayout.LayoutParams(-1, -1))
                // esconde TUDO que é nosso: se qualquer coisa ficar
                // visível, o vídeo em fullscreen não cobre a tela
                topBar.visibility = View.GONE
                searchBox.visibility = View.GONE
                web.visibility = View.GONE
                enterLandscape()
                window.decorView.systemUiVisibility =
                    View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            }

            override fun onHideCustomView() {
                val decor = window.decorView as FrameLayout
                fullscreenView?.let { decor.removeView(it) }
                fullscreenView = null
                customViewCallback?.onCustomViewHidden()
                customViewCallback = null
                topBar.visibility = View.VISIBLE
                web.visibility = View.VISIBLE
                exitLandscape()
            }
        }

        web.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        root.addView(web)
        setContentView(root)

        // Picture-in-Picture: o video continua flutuando quando o
        // usuario sai do app (Android 12+ entra sozinho; 8-11 manual)
        if (Build.VERSION.SDK_INT >= 31) {
            setPictureInPictureParams(android.app.PictureInPictureParams.Builder()
                .setAutoEnterEnabled(true).build())
        }

        // intent de link do YouTube (toque em link fora do app)
        pendingIntentUrl = intent?.data?.toString()
        if (saved != null) {
            web.restoreState(saved)
        } else {
            web.loadUrl(pendingIntentUrl ?: HOME)
        }
        checkUpdate(intent?.getBooleanExtra("check_update", false) == true)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("check_update", false)) { checkUpdate(true); return }
        // link do YouTube chegando com o app ja aberto: navega de verdade
        intent.data?.toString()?.let { web.loadUrl(it) }
    }

    private fun bgPlay() = getSharedPreferences("bt", Context.MODE_PRIVATE)
        .getBoolean("bg_play", true)

    override fun onUserLeaveHint() {
        // Android 8-11 nao tem auto-enter: entra em PiP ao sair do app
        if (Build.VERSION.SDK_INT in 26..30 && !isInPictureInPictureMode) {
            try {
                enterPictureInPictureMode(android.app.PictureInPictureParams.Builder()
                    .setAspectRatio(android.util.Rational(16, 9)).build())
            } catch (e: Exception) {}
        }
        super.onUserLeaveHint()
    }

    override fun onPause() {
        // só pausa o WebView se o usuário desligou "tocar em segundo plano"
        if (!bgPlay()) web.onPause()
        super.onPause()
    }

    override fun onResume() {
        if (!bgPlay()) web.onResume()
        super.onResume()
    }

    // ------------------------------------------------------------- barra

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0B1B33"))
            setPadding(dp(14), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(-1, dp(52))
        }
        // logo: play azul + nome
        val logo = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val play = TextView(this).apply {
            text = "▶"
            textSize = 15f
            setTextColor(Color.parseColor("#3FA9F5"))
            setPadding(0, 0, dp(6), 0)
        }
        val name = TextView(this).apply {
            text = "BlueTube"
            textSize = 17f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        logo.addView(play); logo.addView(name)
        bar.addView(logo, LinearLayout.LayoutParams(0, -2, 1f))

        bar.addView(iconBtn("🔍") { toggleSearch() })
        bar.addView(iconBtn("⬇") { startActivity(Intent(this, DownloadsActivity::class.java)) })
        bar.addView(iconBtn("⋮") { showMenu(it) })
        return bar
    }

    private fun iconBtn(glyph: String, onClick: (View) -> Unit): TextView {
        val b = TextView(this).apply {
            text = glyph
            textSize = 18f
            setTextColor(Color.parseColor("#C7D3E8"))
            gravity = Gravity.CENTER
            val p = dp(10)
            setPadding(p, p, p, p)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick(it) }
        }
        return b
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildSearchBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#132A54"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        val edit = EditText(this).apply {
            hint = "Pesquisar no YouTube"
            setHintTextColor(Color.parseColor("#7C8AA5"))
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    doSearch(text.toString()); true
                } else false
            }
        }
        searchEdit = edit
        bar.addView(edit, LinearLayout.LayoutParams(0, -2, 1f))
        val close = TextView(this).apply {
            text = "✕"
            textSize = 17f
            setTextColor(Color.parseColor("#C7D3E8"))
            setPadding(dp(12), dp(4), dp(4), dp(4))
            setOnClickListener { searchBox.visibility = View.GONE }
        }
        bar.addView(close)
        return bar
    }

    private fun toggleSearch() {
        if (searchBox.visibility == View.VISIBLE) {
            searchBox.visibility = View.GONE
        } else {
            searchBox.visibility = View.VISIBLE
            searchEdit.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(searchEdit, 0)
        }
    }

    private fun doSearch(q: String) {
        val query = q.trim()
        if (query.isEmpty()) return
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(searchEdit.windowToken, 0)
        searchBox.visibility = View.GONE
        val url = if (query.startsWith("http")) query
        else "https://www.youtube.com/results?search_query=" + Uri.encode(query)
        web.loadUrl(url)
    }

    private fun showMenu(anchor: View) {
        val m = PopupMenu(this, anchor, Gravity.END)
        m.menu.add("Configurações")
        m.menu.add("Baixar este vídeo")
        m.menu.add("Só o áudio deste vídeo")
        m.menu.add("Timer de desligar")
        m.menu.add("Cancelar timer")
        m.menu.add("Atualizar agora")
        m.menu.add("Entrar na conta Google")
        m.menu.add("Sobre o BlueTube")
        m.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Configurações" -> startActivity(Intent(this, SettingsActivity::class.java))
                "Baixar este vídeo" -> web.url?.let { startDownload(it, false) }
                "Só o áudio deste vídeo" -> web.url?.let { startDownload(it, true) }
                "Timer de desligar" -> pickSleepTimer()
                "Cancelar timer" -> cancelSleepTimer()
                "Atualizar agora" -> { checkUpdate(true); true }
                "Entrar na conta Google" -> web.loadUrl("https://accounts.google.com/")
                "Sobre o BlueTube" -> showAbout()
            }
            true
        }
        m.show()
    }

    // ------------------------------------------------------ timer de desligar

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var sleepRunnable: Runnable? = null

    private fun pickSleepTimer() {
        val mins = arrayOf("15 minutos", "30 minutos", "45 minutos", "60 minutos")
        AlertDialog.Builder(this)
            .setTitle("Desligar o áudio depois de…")
            .setItems(mins) { _, which ->
                val min = (which + 1) * 15
                armSleepTimer(min)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun armSleepTimer(min: Int) {
        cancelSleepTimer()
        sleepRunnable = Runnable {
            // pausa todos os videos/audio da pagina
            web.evaluateJavascript(
                "document.querySelectorAll('video').forEach(function(v){try{v.pause();}catch(e){}})", null)
            Toast.makeText(this, "Timer: áudio desligado.", Toast.LENGTH_SHORT).show()
        }
        handler.postDelayed(sleepRunnable!!, min * 60_000L)
        Toast.makeText(this, "Timer de $min min ativado.", Toast.LENGTH_SHORT).show()
    }

    private fun cancelSleepTimer() {
        sleepRunnable?.let { handler.removeCallbacks(it) }
        sleepRunnable = null
        Toast.makeText(this, "Timer cancelado.", Toast.LENGTH_SHORT).show()
    }

    private fun showAbout() {
        val v = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        AlertDialog.Builder(this)
            .setTitle("BlueTube $v")
            .setMessage("YouTube sem anúncio, com downloads e tema escuro.\n\n" +
                "Feito para o Diego, com identidade própria.")
            .setPositiveButton("Fechar", null)
            .show()
    }

    // ------------------------------------------------------------ ponte JS

    inner class Bridge {
        @JavascriptInterface
        fun download(pageUrl: String, mode: String) {
            runOnUiThread { startDownload(pageUrl, mode == "audio") }
        }

        /** O fetchPlayerJs devolve o JSON do player do YouTube aqui. */
        @JavascriptInterface
        fun dlResult(json: String) {
            runOnUiThread { finishDownload(json) }
        }

        @JavascriptInterface
        fun version(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"

        /** O player do YouTube avisa quando entra/sai de tela cheia.
         *  "1" = fullscreen nativo, "fake" = fullscreen via CSS (plano B),
         *  "0" = saiu. Em todos os casos o app gira para landscape. */
        @JavascriptInterface
        fun fs(state: String) {
            runOnUiThread {
                when (state) {
                    "1" -> enterLandscape()
                    "fake" -> { fakeFs = true; enterLandscape() }
                    else -> exitLandscape()
                }
            }
        }
    }

    /** Download pedido pelo botão flutuante (JS) ou pelo menu ⋮.
     *  O POST na API do YouTube é feito DENTRO do WebView (fetchPlayerJs):
     *  chamada HTTP direta do app recebe playabilityStatus=ERROR. */
    private var pendingDlAudio = false

    private fun startDownload(pageUrl: String, audioOnly: Boolean) {
        val vid = Downloader.videoIdOf(pageUrl)
        if (vid == null) {
            Toast.makeText(this, "Esta página não é um vídeo do YouTube.", Toast.LENGTH_LONG).show()
            return
        }
        pendingDlAudio = audioOnly
        Toast.makeText(this,
            if (audioOnly) "Resolvendo áudio…" else "Resolvendo vídeo…",
            Toast.LENGTH_SHORT).show()
        web.evaluateJavascript(Downloader.fetchPlayerJs(vid), null)
    }

    /** O WebView devolve o JSON do player do YouTube; escolhe o formato
     *  e enfileira no DownloadManager. */
    private fun finishDownload(jsonText: String) {
        val r = Downloader.resolveJson(this, jsonText, pendingDlAudio)
        if (r == null) {
            Toast.makeText(this,
                if (pendingDlAudio) "Não consegui extrair o áudio deste vídeo."
                else "Não consegui resolver este vídeo para download.",
                Toast.LENGTH_LONG).show()
            return
        }
        // permissão de notificação (Android 13+) para o
        // DownloadManager avisar quando terminar
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
        // permissão de escrita em Android antigo
        if (Build.VERSION.SDK_INT in 23..28) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 8)
            }
        }
        android.util.Log.i("BlueTube", "download enfileirado: ${r.title} (${r.ext}) audio=$pendingDlAudio")
        Downloader.enqueue(this, r)
        Toast.makeText(this,
            "Download iniciado: ${r.title}", Toast.LENGTH_LONG).show()
    }

    private fun enterLandscape() {
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (fullscreenView == null) {
            window.decorView.systemUiVisibility =
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private fun exitLandscape() {
        if (fullscreenView != null) return // o custom view nativo restaura sozinho
        fakeFs = false
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = 0
    }

    // ---------------------------------------------------------- atualização

    private fun checkUpdate(manual: Boolean) {
        Thread {
            try {
                val conn = URL(UPDATE_API).openConnection() as HttpURLConnection
                conn.connectTimeout = 10000; conn.readTimeout = 15000
                conn.setRequestProperty("User-Agent", "BlueTube-Android")
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode != 200) { conn.disconnect(); return@Thread }
                val body = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val j = JSONObject(body)
                val tag = j.optString("tag_name", "")
                val remoteVer = tag.removePrefix("v")
                if (remoteVer.isEmpty() || remoteVer == installedVersion()) {
                    if (manual) runOnUiThread {
                        Toast.makeText(this, "Você já está na versão mais recente.", Toast.LENGTH_SHORT).show()
                    }
                    return@Thread
                }
                val notes = j.optString("body", "")
                // acha o asset .apk da release
                var apkUrl = ""
                j.optJSONArray("assets")?.let { a ->
                    for (i in 0 until a.length()) {
                        val asset = a.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk")) { apkUrl = asset.optString("browser_download_url", ""); break }
                    }
                }
                if (apkUrl.isEmpty()) return@Thread
                runOnUiThread { showUpdateDialog(remoteVer, notes, apkUrl) }
            } catch (e: Exception) { /* sem internet: segue normal */ }
        }.start()
    }

    private fun installedVersion(): String {
        return try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }
        catch (e: Exception) { "" }
    }

    private fun showUpdateDialog(ver: String, notes: String, apkUrl: String) {
        val msg = buildString {
            append("Nova versão ").append(ver).append(" disponível.\n\n")
            val clean = notes.lines().filter { it.isNotBlank() }.take(8).joinToString("\n") { "• " + it.trim().removePrefix("- ") }
            if (clean.isNotEmpty()) append(clean) else append("Correções e melhorias.")
        }
        AlertDialog.Builder(this)
            .setTitle("Atualização do BlueTube")
            .setMessage(msg)
            .setPositiveButton("Atualizar") { _, _ -> downloadUpdate(apkUrl) }
            .setNegativeButton("Depois", null)
            .show()
    }

    private fun downloadUpdate(apkUrl: String) {
        Toast.makeText(this, "Baixando atualização…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val dir = File(cacheDir, "updates").apply { mkdirs() }
                val apk = File(dir, "BlueTube-update.apk")
                val conn = URL(apkUrl).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000; conn.readTimeout = 60000
                conn.setRequestProperty("User-Agent", "BlueTube-Android")
                conn.inputStream.use { inp ->
                    apk.outputStream().use { out -> inp.copyTo(out) }
                }
                conn.disconnect()
                runOnUiThread { installApk(apk) }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Falha ao baixar a atualização. Tente de novo mais tarde.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun installApk(apk: File) {
        try {
            val uri = ApkFileProvider.uriForFile(this, apk)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível abrir o instalador.", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------ helpers

    private fun errorPage(): String = """
        <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;min-height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;background:#0B1B33;color:#E8EEF8;font-family:sans-serif;text-align:center;padding:24px}
h1{font-size:20px;margin:0 0 8px}p{color:#8FA0BE;font-size:14px;max-width:320px;line-height:1.5}
button{margin-top:20px;background:#1E63FF;color:#fff;border:0;border-radius:24px;padding:12px 28px;font-size:15px;font-weight:600}</style></head>
        <body><h1>Sem conexão</h1><p>O BlueTube não conseguiu abrir esta página. Verifique a internet e tente de novo.</p>
        <button onclick="location.reload()">Tentar de novo</button></body></html>
    """.trimIndent()

    override fun onBackPressed() {
        if (fakeFs) {
            fakeFs = false
            web.evaluateJavascript("window.__btFakeOff&&window.__btFakeOff()", null)
            exitLandscape()
            return
        }
        if (searchBox.visibility == View.VISIBLE) { searchBox.visibility = View.GONE; return }
        if (web.canGoBack()) { web.goBack(); return }
        if (fullscreenView != null) { web.webChromeClient?.onHideCustomView(); return }
        super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        // NÃO chama web.onPause(): é o que mantém o áudio/vídeo tocando
        // com a tela apagada ou outro app aberto (requisito do BlueTube).
        web.destroy()
        super.onDestroy()
    }
}
