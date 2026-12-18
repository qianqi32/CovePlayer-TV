package com.coveplayer.client

import com.coveplayer.core.Account
import com.coveplayer.core.Page
import com.coveplayer.core.Video
import com.coveplayer.core.Query
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Transport
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URISyntaxException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONException
import org.json.JSONObject

class Library(val server: Server, val images: OkHttpClient, val query: Query,
              val page: Page, val item: Video? = null, val resume: List<Video> = emptyList()) {
    val videos get() = page.videos
    var focus = 0
    var row = 0
    var cardSelected = false

    fun load(next: Query): Library {
        val detail = next.detail?.let(server::details)
        val content = when {
            next.settings || detail != null && !detail.series -> Page(emptyList(), false)
            detail != null -> server.browse(next.copy(seriesId = detail.id))
            else -> server.browse(next)
        }
        val resume = if (next.home) server.browse(Query(resume = true)).videos else emptyList()
        return Library(server, images, next, content, detail, resume)
    }
}

// 旧播放停止、下一次查询进度和账号变更共用队列，跨 Activity 重建仍保持顺序。
val requests = Executors.newSingleThreadExecutor()

internal val http = OkHttpClient.Builder().followRedirects(false).build()

@Suppress("DEPRECATION_ERROR")
private val transport = Transport { url, headers, body, delete ->
    val request = Request.Builder().url(url)
    headers.forEach { (key, value) -> request.header(key, value) }
    if (delete) request.delete()
    if (body != null) {
        request.header("Content-Type", "application/json; charset=utf-8")
        // 两端共用 OkHttp 3 和 4 的兼容接口。
        @Suppress("DEPRECATION")
        request.post(RequestBody.create(null, body.toString()))
    }
    http.newCall(request.build()).execute().use { response ->
        when (response.code()) {
            401, 403 -> throw ServerError("认证失败，请检查账号和访问权限", response.code())
            !in 200..299 -> throw ServerError("服务器请求失败（HTTP ${response.code()}）", response.code())
        }
        val content = response.body()?.string().orEmpty()
        if (content.isBlank()) JSONObject() else JSONObject(content)
    }
}

fun Account.server() = Server(address, deviceId, transport).also { it.restore(this) }

fun connect(address: String, name: String, password: String): Server {
    if (name.isBlank()) throw ServerError("请输入用户名")
    val server = Server(address, java.util.UUID.randomUUID().toString(), transport)
    server.signIn(name, password)
    return server
}

fun openLibrary(server: Server): Library {
    val query = Query("首页", home = true)
    val page = server.browse(query)
    val images = http.newBuilder().addInterceptor { chain ->
        val request = chain.request().newBuilder()
        server.headers.forEach { (key, value) -> request.header(key, value) }
        chain.proceed(request.build())
    }.build()
    return Library(server, images, query, page, resume = server.browse(Query(resume = true)).videos)
}

fun failureMessage(error: Throwable): String = when (error) {
    is ServerError -> error.message!!
    is java.security.GeneralSecurityException -> "账号密钥不可用，请重新登录"
    is SSLException -> "HTTPS 连接失败，请检查证书、系统时间和 TLS 支持"
    is SocketTimeoutException -> "连接超时，请重试"
    is IOException -> "网络请求失败，请检查服务器地址和连接"
    is JSONException -> "服务器响应格式异常，请检查 Emby 或 Jellyfin 地址"
    is URISyntaxException, is IllegalArgumentException -> "地址无效，请使用完整 HTTPS 地址"
    else -> "操作失败（${error.javaClass.simpleName}）"
}
