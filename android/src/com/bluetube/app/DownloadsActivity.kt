package com.bluetube.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Downloads do BlueTube — lista o que foi baixado para
 * Filmes/BlueTube (e o diretório interno em Android antigo),
 * toca com um toque e apaga com confirmação.
 */
class DownloadsActivity : Activity() {

    private val BG = Color.parseColor("#0B1B33")
    private val CARD = Color.parseColor("#132A54")
    private val TEXT = Color.parseColor("#E8EEF8")
    private val DIM = Color.parseColor("#8FA0BE")
    private val ACCENT = Color.parseColor("#3FA9F5")

    data class Item(val name: String, val size: Long, val date: Long, val uri: Uri?, val file: File?)

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        val scroll = ScrollView(this).apply { setBackgroundColor(BG) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }
        col.addView(TextView(this).apply {
            text = "⬇ Downloads"
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(TEXT)
            setPadding(0, dp(8), 0, dp(4))
        })
        col.addView(TextView(this).apply {
            text = "Vídeos baixados pelo BlueTube ficam em Filmes/BlueTube."
            textSize = 12f
            setTextColor(DIM)
            setPadding(0, 0, 0, dp(14))
        })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(list)
        scroll.addView(col)
        setContentView(scroll)

        val items = loadItems()
        if (items.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Nenhum download ainda.\nAbra um vídeo no YouTube e toque no botão ⬇ BlueTube."
                textSize = 14f
                setTextColor(DIM)
                gravity = Gravity.CENTER
                setPadding(0, dp(60), 0, 0)
            })
            return
        }
        for (it in items) list.addView(row(it))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun loadItems(): List<Item> {
        val out = mutableListOf<Item>()
        if (Build.VERSION.SDK_INT >= 29) {
            // MediaStore: vídeos em Movies/BlueTube
            try {
                val coll = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
                val sel = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
                val args = arrayOf("%BlueTube%")
                contentResolver.query(coll, arrayOf(
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media._ID
                ), sel, args, "${MediaStore.Video.Media.DATE_MODIFIED} DESC")?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(3)
                        out.add(Item(
                            c.getString(0) ?: "video",
                            c.getLong(1),
                            c.getLong(2) * 1000,
                            Uri.withAppendedPath(coll, id.toString()),
                            null
                        ))
                    }
                }
            } catch (e: Exception) {}
        } else {
            // Android antigo: pasta interna do app
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "BlueTube")
            dir.listFiles()?.filter { it.extension.equals("mp4", true) }?.forEach {
                out.add(Item(it.nameWithoutExtension, it.length(), it.lastModified(), null, it))
            }
        }
        return out.sortedByDescending { it.date }
    }

    private fun row(it: Item): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(CARD)
            val p = dp(14)
            setPadding(p, p, p, p)
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }
        l.addView(TextView(this).apply {
            text = it.name
            textSize = 15f
            setTextColor(TEXT)
            setPadding(0, 0, 0, dp(2))
        })
        val fmt = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR"))
        l.addView(TextView(this).apply {
            text = "${humanSize(it.size)} · ${fmt.format(Date(it.date))}"
            textSize = 12f
            setTextColor(DIM)
        })
        l.setOnClickListener { v ->
            // toque: opções (tocar / apagar)
            val opts = arrayOf("Assistir", "Apagar")
            AlertDialog.Builder(this)
                .setTitle(it.name.take(40))
                .setItems(opts) { _, which ->
                    if (which == 0) play(it) else confirmDelete(it)
                }
                .show()
        }
        return l
    }

    private fun humanSize(b: Long): String {
        return when {
            b >= 1_000_000 -> "%.1f MB".format(b / 1_000_000.0)
            b >= 1_000 -> "%.0f KB".format(b / 1_000.0)
            else -> "$b B"
        }
    }

    private fun play(it: Item) {
        try {
            val uri = it.uri ?: it.file?.let {
                ApkFileProvider.uriForMovie(this, it)
            } ?: return
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            // sem app de vídeo: pelo menos abre a pasta
            try {
                val dir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "BlueTube")
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setData(Uri.fromFile(dir)); addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (ignored: Exception) {}
        }
    }

    private fun confirmDelete(it: Item) {
        AlertDialog.Builder(this)
            .setTitle("Apagar download?")
            .setMessage("\"${it.name.take(50)}\" será apagado do aparelho.")
            .setPositiveButton("Apagar") { _, _ -> delete(it) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun delete(it: Item) {
        try {
            if (it.uri != null) {
                contentResolver.delete(it.uri, null, null)
            } else {
                it.file?.delete()
            }
            Toast.makeText(this, "Apagado.", Toast.LENGTH_SHORT).show()
            recreate()
        } catch (e: Exception) {}
    }

    override fun onBackPressed() { finish() }
}
