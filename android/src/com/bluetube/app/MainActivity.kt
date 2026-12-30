package com.bluetube.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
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
    private lateinit var bottomBar: LinearLayout
    private val tabViews = mutableListOf<TextView>()
    private var fullscreenView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var pendingIntentUrl: String? = null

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
                // 1) bloqueia anúncios na rede antes de baixarem
                if (AdBlock.isBlocked(url)) {
                    return WebResourceResponse("text/plain", "utf-8",
                        ByteArrayInputStream(ByteArray(0)))
                }
                // 2) reescreve o HTML do YouTube injetando o script no <head>
                //    — roda antes dos scripts da página (equivalente ao
                //    AddScriptToExecuteOnDocumentCreated do WebView2)
                if (request.isForMainFrame && AdBlock.isYoutubePage(url) &&
                    !url.contains("accounts.google")
                ) {
                    val html = fetchHtml(url)
                    if (html != null) {
                        val patched = patchHtml(html)
                        if (patched != null) {
                            return WebResourceResponse("text/html", "utf-8",
                                ByteArrayInputStream(patched.toByteArray(Charsets.UTF_8)))
                        }
                    }
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                searchBox.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                // reforço: se a reescrita não pegou (cache, redirect),
                // injeta de novo — os ganchos de API ainda ajudam
                view?.evaluateJavascript(AdBlock.PAGE_SCRIPT, null)
                updateTabsFor(url)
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
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                window.decorView.systemUiVisibility = 0
            }
        }

        web.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        root.addView(web)
        bottomBar = buildBottomBar()
        root.addView(bottomBar)
        setContentView(root)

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
        if (intent.getBooleanExtra("check_update", false)) checkUpdate(true)
    }

    private fun bgPlay() = getSharedPreferences("bt", Context.MODE_PRIVATE)
        .getBoolean("bg_play", true)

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

    // ------------------------------------------------------ barra de abas
    // Mesmas abas do GreenTuber: Principal, Música, Mixes e Jogos.

    private data class Tab(val label: String, val icon: String, val url: String)

    private val tabs = listOf(
        Tab("Principal", "🏠", "https://m.youtube.com/"),
        Tab("Música", "🎵", "https://music.youtube.com/"),
        Tab("Mixes", "🎧", "https://m.youtube.com/feed/mix"),
        Tab("Jogos", "🎮", "https://m.youtube.com/gaming")
    )

    private fun buildBottomBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#0B1B33"))
            layoutParams = LinearLayout.LayoutParams(-1, dp(56))
        }
        tabs.forEachIndexed { i, t ->
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    selectTab(i)
                    web.loadUrl(t.url)
                }
            }
            val glyph = TextView(this).apply {
                text = t.icon
                textSize = 17f
                gravity = Gravity.CENTER
            }
            val lbl = TextView(this).apply {
                text = t.label
                textSize = 10f
                gravity = Gravity.CENTER
                setPadding(0, dp(1), 0, 0)
            }
            item.addView(glyph); item.addView(lbl)
            tabViews.add(glyph); tabViews.add(lbl)
            bar.addView(item, LinearLayout.LayoutParams(0, -1, 1f))
        }
        selectTab(0)
        return bar
    }

    private fun selectTab(i: Int) {
        val on = Color.parseColor("#3FA9F5")
        val off = Color.parseColor("#8FA0BE")
        tabViews.forEachIndexed { idx, v ->
            v.setTextColor(if (idx / 2 == i) on else off)
            v.setTypeface(v.typeface, if (idx / 2 == i) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
    }

    /** Destaca a aba certa conforme a página aberta. */
    private fun updateTabsFor(url: String?) {
        if (url.isNullOrEmpty()) return
        val u = url.lowercase()
        val idx = when {
            u.contains("music.youtube.com") -> 1
            u.contains("/feed/mix") -> 2
            u.contains("/gaming") -> 3
            else -> 0
        }
        selectTab(idx)
    }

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
        m.menu.add("Atualizar agora")
        m.menu.add("Entrar na conta Google")
        m.menu.add("Sobre o BlueTube")
        m.setOnMenuItemClickListener { item ->
            when (item.title.toString()) {
                "Configurações" -> startActivity(Intent(this, SettingsActivity::class.java))
                "Atualizar agora" -> { checkUpdate(true); true }
                "Entrar na conta Google" -> web.loadUrl("https://accounts.google.com/")
                "Sobre o BlueTube" -> showAbout()
            }
            true
        }
        m.show()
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
        fun download(pageUrl: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Resolvendo vídeo…", Toast.LENGTH_SHORT).show()
                Thread {
                    val r = Downloader.resolve(this@MainActivity, pageUrl)
                    runOnUiThread {
                        if (r == null) {
                            Toast.makeText(this@MainActivity,
                                "Não consegui resolver este vídeo para download.",
                                Toast.LENGTH_LONG).show()
                            return@runOnUiThread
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
                        Downloader.enqueue(this@MainActivity, r)
                        Toast.makeText(this@MainActivity,
                            "Download iniciado: ${r.title}", Toast.LENGTH_LONG).show()
                    }
                }.start()
            }
        }

        @JavascriptInterface
        fun version(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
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

    /** Baixa o HTML da página para reescrever com o script no <head>.
     *  Segue redirects na mão e devolve ao CookieManager TODOS os
     *  Set-Cookie do caminho — sem isso o login do Google se perde
     *  ("fala que logou mas não logou"). */
    private fun fetchHtml(url: String): String? {
        return try {
            val cm = CookieManager.getInstance()
            var current = url
            var hops = 0
            while (hops < 6) {
                val c = URL(current).openConnection() as HttpURLConnection
                c.connectTimeout = 12000; c.readTimeout = 20000
                c.instanceFollowRedirects = false
                val cookie = cm.getCookie(current)
                if (!cookie.isNullOrEmpty()) c.setRequestProperty("Cookie", cookie)
                c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Accept", "text/html,application/xhtml+xml")
                c.setRequestProperty("Accept-Encoding", "identity")
                c.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9")
                val code = c.responseCode
                // grava os cookies que o YouTube/Google mandam em cada salto
                c.headerFields["Set-Cookie"]?.forEach { sc ->
                    try { cm.setCookie(current, sc) } catch (e: Exception) {}
                }
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrEmpty()) return null
                    current = URL(URL(current), loc).toString()
                    hops++
                    continue
                }
                if (code !in 200..299) { c.disconnect(); return null }
                val ct = c.getHeaderField("Content-Type") ?: ""
                if (!ct.contains("html")) { c.disconnect(); return null }
                val text = c.inputStream.bufferedReader(Charsets.UTF_8).readText()
                c.disconnect()
                if (text.length > 4_000_000) return null
                // se o redirect saiu do YouTube (ex.: tela de consentimento
                // de outro domínio), deixa o WebView navegar normal
                if (!AdBlock.isYoutubePage(current)) return null
                return text
            }
            null
        } catch (e: Exception) { null }
    }

    /** Injeta o <script> logo após <head> (ou no início do <html>/<body>). */
    private fun patchHtml(html: String): String? {
        val tag = "<script>" + AdBlock.PAGE_SCRIPT + "</script>"
        val lower = html.lowercase()
        return when {
            lower.contains("<head") -> {
                val idx = lower.indexOf("<head")
                val close = html.indexOf('>', idx)
                if (close < 0) null
                else html.substring(0, close + 1) + tag + html.substring(close + 1)
            }
            lower.contains("<html") -> {
                val idx = lower.indexOf("<html")
                val close = html.indexOf('>', idx)
                if (close < 0) null
                else html.substring(0, close + 1) + tag + html.substring(close + 1)
            }
            else -> null
        }
    }

    private fun errorPage(): String = """
        <html><head><meta name="viewport" content="width=device-width,initial-scale=1">
        <style>body{margin:0;min-height:100vh;display:flex;flex-direction:column;align-items:center;justify-content:center;background:#0B1B33;color:#E8EEF8;font-family:sans-serif;text-align:center;padding:24px}
h1{font-size:20px;margin:0 0 8px}p{color:#8FA0BE;font-size:14px;max-width:320px;line-height:1.5}
button{margin-top:20px;background:#1E63FF;color:#fff;border:0;border-radius:24px;padding:12px 28px;font-size:15px;font-weight:600}</style></head>
        <body><h1>Sem conexão</h1><p>O BlueTube não conseguiu abrir esta página. Verifique a internet e tente de novo.</p>
        <button onclick="location.reload()">Tentar de novo</button></body></html>
    """.trimIndent()

    override fun onBackPressed() {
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
