@file:Suppress("DEPRECATION", "DEPRECATION_ERROR")
package com.coveplayer.client

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.coveplayer.core.ServerError
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

internal class TvUpdate(val tag: String, val asset: String, private val url: String, val size: Long, val preview: Boolean) {
    companion object {
        private const val repo = "qianqi32/CovePlayer-TV"
        // GitHub 发布附件跳转到 HTTPS 下载域名，禁止降级到 HTTP。
        private val client = http.newBuilder().followRedirects(true).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build()
        private val downloads = client.newBuilder().callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS).build()

        // 同一版本的预发布先于正式版，数字标识按数值排序，例如 beta.10 高于 beta.2。
        private val tagPattern = Regex("v?[0-9]+[.][0-9]+[.][0-9]+(?:-[0-9A-Za-z-]+(?:[.][0-9A-Za-z-]+)*)?")

        private fun compareVersions(left: String, right: String): Int {
            fun parts(tag: String) = tag.removePrefix("v").replaceFirst('-', '.').split('.')
            val a = parts(left)
            val b = parts(right)
            for (i in 0 until minOf(a.size, b.size)) {
                val x = a[i].toLongOrNull()
                val y = b[i].toLongOrNull()
                val diff = when {
                    x != null && y != null -> x.compareTo(y)
                    x != null -> -1
                    y != null -> 1
                    else -> a[i].compareTo(b[i])
                }
                if (diff != 0) return diff
            }
            return if (minOf(a.size, b.size) == 3) b.size.compareTo(a.size) else a.size.compareTo(b.size)
        }

        fun latest(context: Context, includePreview: Boolean): TvUpdate? {
            val endpoint = if (includePreview) "releases?per_page=30" else "releases/latest"
            val request = Request.Builder().url("https://api.github.com/repos/$repo/$endpoint").build()
            val releases = client.newCall(request).execute().use { response ->
                if (response.code() == 404) throw ServerError("当前渠道暂无可访问的发布")
                if (!response.isSuccessful) throw ServerError("检查更新失败（HTTP ${response.code()}）")
                val source = response.body()!!.source()
                if (source.request(2097153L)) throw ServerError("发布信息过大")
                val body = source.readUtf8()
                if (includePreview) JSONArray(body) else JSONArray().put(JSONObject(body))
            }
            val current = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
            if (!tagPattern.matches(current)) throw ServerError("当前版本号格式不支持")
            val candidates = (0 until releases.length()).mapNotNull { releases.optJSONObject(it) }.filter { release ->
                val tag = release.optString("tag_name")
                !release.optBoolean("draft") && tagPattern.matches(tag) &&
                    (includePreview || !release.optBoolean("prerelease") && '-' !in tag)
            }.sortedWith { a, b -> compareVersions(b.getString("tag_name"), a.getString("tag_name")) }
            if (candidates.isEmpty()) throw ServerError("当前渠道暂无可识别的版本")
            var incompatible: String? = null
            for (release in candidates) {
                val tag = release.getString("tag_name")
                if (compareVersions(tag, current) <= 0) break
                compatibleAsset(context, release, tag)?.let { return it }
                if (incompatible == null) incompatible = tag
            }
            if (incompatible != null) throw ServerError("$incompatible 没有适合本版本和 CPU 的安装包")
            return null
        }

        private fun compatibleAsset(context: Context, release: JSONObject, tag: String): TvUpdate? {
            val assets = release.getJSONArray("assets")
            val abis = if (Build.VERSION.SDK_INT >= 21) Build.SUPPORTED_ABIS.toList() else listOf(Build.CPU_ABI, Build.CPU_ABI2)
            val lite = context.packageName.endsWith(".lite")
            for (abi in abis.filter { it.isNotBlank() } + "universal") {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.getString("name")
                    val lower = name.lowercase()
                    if (!lower.endsWith(".apk") || "debug" in lower || "unsigned" in lower || ("lite" in lower) != lite) continue
                    if (!(lite && abi == "universal" && !Regex("arm64-v8a|armeabi-v7a|x86").containsMatchIn(lower)) &&
                        !Regex("(^|[-.])$abi([-.]|$)").containsMatchIn(lower)) continue
                    val url = asset.getString("browser_download_url")
                    if (url.startsWith("https://github.com/$repo/releases/download/$tag/") && asset.getLong("size") in 1..536870912L)
                        return TvUpdate(tag, name, url, asset.getLong("size"), release.optBoolean("prerelease") || '-' in tag)
                }
            }
            return null
        }
    }

    fun download(context: Context): Intent {
        val legacy = Build.VERSION.SDK_INT < 24
        val directory = if (legacy) context.getDir("updates", Context.MODE_PRIVATE) else File(context.cacheDir, "updates")
        if (!directory.isDirectory && !directory.mkdirs()) throw ServerError("无法创建更新目录")
        val file = File(directory, "update.apk")
        if (file.exists() && !file.delete()) throw ServerError("无法替换旧安装包")
        try {
            downloads.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw ServerError("下载失败（HTTP ${response.code()}）")
                val input = response.body()!!.byteStream()
                file.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > size) throw ServerError("安装包大小异常")
                        output.write(buffer, 0, count)
                    }
                    if (total != size) throw ServerError("安装包下载不完整")
                }
            }
            val pm = context.packageManager
            val old = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            val apk = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES)
            if (apk == null || apk.packageName != old.packageName || apk.versionCode <= old.versionCode ||
                apk.versionName != tag.removePrefix("v") || old.signatures.isNullOrEmpty() ||
                apk.signatures?.toSet() != old.signatures?.toSet()) throw ServerError("安装包版本、包名或签名不匹配")
            val uri = if (legacy) {
                // 旧安装器需要文件路径，仅开放已校验 APK 的读取和专用目录的穿越权限。
                if (!directory.setExecutable(true, false) || !file.setReadable(true, false))
                    throw ServerError("无法向系统安装器提供安装包")
                android.net.Uri.fromFile(file)
            } else FileProvider.getUriForFile(context, context.packageName + ".updates", file)
            return Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }
}
