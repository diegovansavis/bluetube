package com.bluetube.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** FileProvider simples (sem AndroidX): serve o APK de atualização do
 *  cache interno e os vídeos baixados da pasta externa do app. */
class ApkFileProvider : ContentProvider() {

    private fun fileForUri(uri: Uri): File? {
        val path = uri.path ?: return null
        val ctx = context ?: return null
        val f = when {
            path.startsWith("/cache/") ->
                File(ctx.cacheDir, path.substring("/cache/".length))
            path.startsWith("/movies/") -> {
                val base = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                    ?: return null
                File(base, path.substring("/movies/".length))
            }
            else -> return null
        }
        return try {
            // Nunca sair das pastas permitidas.
            val okCache = f.canonicalPath.startsWith(ctx.cacheDir.canonicalPath)
            val extBase = ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            val okMovies = extBase != null &&
                f.canonicalPath.startsWith(extBase.canonicalPath)
            if (okCache || okMovies) f else null
        } catch (e: Exception) {
            null
        }
    }

    override fun onCreate(): Boolean = true

    @Throws(FileNotFoundException::class)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = fileForUri(uri)
        if (f == null || !f.exists()) throw FileNotFoundException(uri.toString())
        val m = if (mode.contains("w"))
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE
        else ParcelFileDescriptor.MODE_READ_ONLY
        return ParcelFileDescriptor.open(f, m)
    }

    override fun getType(uri: Uri): String {
        val p = (uri.path ?: "").lowercase()
        return when {
            p.endsWith(".apk") -> "application/vnd.android.package-archive"
            p.endsWith(".mp4") -> "video/mp4"
            p.endsWith(".jpg") || p.endsWith(".jpeg") -> "image/jpeg"
            p.endsWith(".png") -> "image/png"
            else -> "application/octet-stream"
        }
    }

    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "com.bluetube.app.fileprovider"

        /** APK de atualização mora no cache interno: /cache/updates/x.apk */
        fun uriForFile(context: Context, file: File): Uri {
            val cache = context.cacheDir.absolutePath
            val path = file.absolutePath
            val rel = if (path.startsWith(cache)) path.substring(cache.length)
                      else "/" + file.name
            return Uri.Builder().scheme("content").authority(AUTHORITY)
                .path("/cache$rel").build()
        }

        /** Vídeo baixado em Android antigo: /movies/BlueTube/x.mp4 */
        fun uriForMovie(context: Context, file: File): Uri {
            val base = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            val rel = if (base != null && file.absolutePath.startsWith(base.absolutePath))
                file.absolutePath.substring(base.absolutePath.length)
            else "/" + file.name
            return Uri.Builder().scheme("content").authority(AUTHORITY)
                .path("/movies$rel").build()
        }
    }
}
