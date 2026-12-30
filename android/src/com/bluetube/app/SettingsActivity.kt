package com.bluetube.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Configurações do BlueTube — simples e direto, no mesmo visual escuro
 * da barra principal.
 */
class SettingsActivity : Activity() {

    private val BG = Color.parseColor("#0B1B33")
    private val CARD = Color.parseColor("#132A54")
    private val TEXT = Color.parseColor("#E8EEF8")
    private val DIM = Color.parseColor("#8FA0BE")
    private val ACCENT = Color.parseColor("#3FA9F5")

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        col.addView(header("BlueTube"))
        col.addView(section("Downloads"))
        col.addView(row("Qualidade do download", qualityLabel()) {
            pickQuality()
        })
        col.addView(section("Reprodução"))
        col.addView(switchRow("Tocar em segundo plano",
            "Continuar ouvindo com a tela apagada ou outro app aberto.",
            getPref().getBoolean("bg_play", true)) {
            getPref().edit().putBoolean("bg_play", it).apply()
        })
        col.addView(section("Dados"))
        col.addView(row("Limpar cache do YouTube", "Remove arquivos temporários. Login e histórico ficam.") {
            webViewCacheClear()
        })
        col.addView(row("Verificar atualização", "Confere se há versão nova no GitHub.") {
            startActivity(Intent(this, MainActivity::class.java)
                .putExtra("check_update", true))
        })
        col.addView(section("Sobre"))
        col.addView(row("Versão", installedVersion()) { })
        col.addView(row("Política de anúncios", "O BlueTube bloqueia anúncios de vídeo, banner e rastreadores do YouTube e da web. Nenhum bloqueador garante 100% para sempre — o YouTube muda com frequência.") { })

        scroll.addView(col)
        setContentView(scroll)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun getPref() = getSharedPreferences("bt", Context.MODE_PRIVATE)

    private fun installedVersion(): String {
        return try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" }
        catch (e: Exception) { "?" }
    }

    private fun qualityLabel(): String {
        return when (getPref().getString("dl_quality", "1080")) {
            "360" -> "360p"; "480" -> "480p"; "720" -> "720p"
            "1080" -> "1080p (recomendado)"; "1440" -> "1440p"
            "2160" -> "2160p (4K)"; else -> "720p"
        }
    }

    private fun pickQuality() {
        val opts = arrayOf("360p — menor arquivo", "480p — leve",
            "720p — bom", "1080p — Full HD", "1440p — 2K", "2160p — 4K")
        val vals = arrayOf("360", "480", "720", "1080", "1440", "2160")
        val curPref = getPref().getString("dl_quality", "1080")
        val cur = vals.indexOf(curPref).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Qualidade do download")
            .setSingleChoiceItems(opts, cur) { d, which ->
                getPref().edit().putString("dl_quality", vals[which]).apply()
                d.dismiss()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun webViewCacheClear() {
        try {
            android.webkit.WebView(this).apply {
                // só cache e histórico de navegação: cookies e storage
                // ficam, senão o login do Google caía junto
                clearCache(true); clearHistory(); clearFormData()
                destroy()
            }
            Toast.makeText(this, "Cache limpo.", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Não foi possível limpar.", Toast.LENGTH_SHORT).show()
        }
    }

    // ------------------------------------------------------------ widgets

    private fun header(t: String): TextView = TextView(this).apply {
        text = t
        textSize = 22f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(TEXT)
        setPadding(0, dp(8), 0, dp(16))
    }

    private fun section(t: String): TextView = TextView(this).apply {
        text = t.uppercase()
        textSize = 12f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(ACCENT)
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun row(title: String, sub: String?, onClick: () -> Unit): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(14)
            setPadding(p, p, p, p)
            isClickable = true
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(8)
        }
        l.layoutParams = lp
        l.addView(TextView(this).apply {
            text = title
            textSize = 15f
            setTextColor(TEXT)
            setPadding(0, 0, 0, if (sub != null) dp(2) else 0)
        })
        if (sub != null) {
            l.addView(TextView(this).apply {
                text = sub
                textSize = 12f
                setTextColor(DIM)
            })
        }
        return l
    }

    private fun switchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(CARD)
            val p = dp(14)
            setPadding(p, p, p, p)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        val txt = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        txt.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(TEXT) })
        txt.addView(TextView(this).apply { text = sub; textSize = 12f; setTextColor(DIM); setPadding(0, dp(2), 0, 0) })
        l.addView(txt, LinearLayout.LayoutParams(0, -2, 1f))
        val sw = Switch(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, v -> onChange(v) }
        }
        l.addView(sw)
        return l
    }

    override fun onBackPressed() { finish() }
}
