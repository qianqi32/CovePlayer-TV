package com.coveplayer.client

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import com.coveplayer.core.Account
import com.coveplayer.core.HttpsOrigin
import okhttp3.Request

/** Android TV Provider 读取的本地只读海报缓存。 */
internal class TvArtworkProvider : ContentProvider() {
    companion object {
        private const val MAX_BYTES = 2L * 1024 * 1024
        private val types = mapOf("image/png" to "png", "image/webp" to "webp", "image/jpeg" to "jpg")

        @Suppress("DEPRECATION_ERROR")
        fun artwork(app: Context, account: Account, source: String): String {
            val fallback = "android.resource://${app.packageName}/${app.applicationInfo.icon}"
            if (source.isBlank()) return fallback
            TrustedCertificates.load(app)
            val origin = runCatching { HttpsOrigin(account.address) { lanHttpEnabled } }.getOrNull() ?: return fallback
            if (!origin.allowsResource(source)) return fallback
            return try {
                val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val readers = app.packageManager.queryIntentActivities(home, 0).map { it.activityInfo.packageName }.toSet()
                if (readers.isEmpty()) return fallback
                val key = "${account.deviceId}\u0000$source"
                val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
                val directory = app.cacheDir.resolve("tv-artwork")
                directory.mkdirs()
                val existing = types.values.asSequence().map { directory.resolve("$hash.$it") }
                    .firstOrNull { it.isFile && it.length() in 1..MAX_BYTES }
                val file = existing ?: run {
                    val client = origin.resourceClient(mapOf("X-Emby-Token" to account.token))
                        .newBuilder().callTimeout(2, TimeUnit.SECONDS).build()
                    val request = Request.Builder().url(source).build()
                    client.newCall(request).execute().use { response ->
                        val body = response.body()?.takeIf { response.isSuccessful } ?: return fallback
                        val stream = body.source()
                        if (body.contentLength() > MAX_BYTES || stream.request(MAX_BYTES + 1)) return fallback
                        val bytes = stream.readByteArray()
                        val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dimensions)
                        val extension = types[dimensions.outMimeType] ?: return fallback
                        if (dimensions.outWidth !in 1..4096 || dimensions.outHeight !in 1..4096) return fallback
                        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
                        while (maxOf(dimensions.outWidth, dimensions.outHeight) / options.inSampleSize > 768) {
                            options.inSampleSize *= 2
                        }
                        val shrink = options.inSampleSize > 1
                        val target = directory.resolve("$hash." + if (shrink) "jpg" else extension)
                        val temporary = File.createTempFile("art", ".tmp", directory)
                        try {
                            if (shrink) {
                                val image = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return fallback
                                try {
                                    temporary.outputStream().use {
                                        if (!image.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it)) return fallback
                                    }
                                } finally { image.recycle() }
                            } else temporary.writeBytes(bytes)
                            if (!temporary.renameTo(target)) return fallback
                        } finally { temporary.delete() }
                        target
                    }
                }
                file.setLastModified(System.currentTimeMillis())
                val cached = directory.listFiles().orEmpty().filter { it.isFile }.sortedByDescending { it.lastModified() }
                var size = 0L
                for (image in cached) {
                    size += image.length()
                    if (size > 64L * 1024 * 1024 && image != file) image.delete()
                }
                val uri = Uri.parse("content://${app.packageName}.tv-artwork").buildUpon()
                    .appendPath(account.deviceId).appendPath(file.name).build()
                readers.forEach { app.grantUriPermission(it, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                uri.toString()
            } catch (_: Exception) {
                fallback
            }
        }
    }

    private fun file(uri: Uri): File? {
        val app = context ?: return null
        val owner = uri.pathSegments.takeIf { it.size == 2 }?.first() ?: return null
        if (AccountDatabase.get(app).current() != owner || Accounts(app).hidden(owner)) return null
        val name = uri.lastPathSegment?.takeIf { it.matches(Regex("[a-f0-9]{64}\\.(jpg|jpeg|png|webp)")) } ?: return null
        val root = context?.cacheDir?.resolve("tv-artwork") ?: return null
        val target = root.resolve(name).canonicalFile
        return target.takeIf { it.parentFile == root.canonicalFile && it.isFile }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (mode != "r") throw SecurityException("只读图片缓存")
        return file(uri)?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
    }

    override fun getType(uri: Uri) = when (uri.lastPathSegment?.substringAfterLast('.')) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        else -> "image/jpeg"
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val target = file(uri) ?: return null
        val columns = projection ?: arrayOf("_display_name", "_size")
        return MatrixCursor(columns).apply { addRow(columns.map { if (it == "_size") target.length() else target.name }) }
    }

    override fun insert(uri: Uri, values: ContentValues?) = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException()
    override fun onCreate() = true
}
