package com.coveplayer.client

import com.coveplayer.core.Account
import com.coveplayer.core.HttpsOrigin
import com.coveplayer.core.Page
import com.coveplayer.core.Video
import com.coveplayer.core.Version
import com.coveplayer.core.Query
import com.coveplayer.core.Server
import com.coveplayer.core.ServerError
import com.coveplayer.core.Transport
import java.io.IOException
import java.net.Inet4Address
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONException
import org.json.JSONObject

internal fun Video.mediaInformation(version: Version? = null) = buildList {
    add(title)
    if (metadata.isNotBlank()) add(metadata)
    sources.filter { version == null || it.id == version.id }.forEach { source ->
        add(source.name)
        if (source.format.isNotEmpty()) add(source.format)
        if (source.audio.isNotEmpty()) add("音轨   " + source.audio.joinToString("、") { it.label })
        if (source.subtitles.isNotEmpty()) add("字幕   " + source.subtitles.joinToString("、") { it.label })
    }
    if (chapters.isNotEmpty()) add("章节   " + chapters.joinToString("、") { it.name })
}

class Library internal constructor(val server: Server, val images: OkHttpClient, val query: Query,
              val page: Page, val item: Video? = null, val resume: List<Video> = emptyList(),
              internal val cache: MediaCache, internal val stale: Boolean = false) {
    val videos get() = page.videos
    var focus = 0
    var row = 0
    var cardSelected = item == null && (videos.isNotEmpty() || resume.isNotEmpty())
    var actionIndex = 0

    internal fun resourcePage() = Library(server, images, Query("资源库", resources = true),
        Page(emptyList(), false), cache = cache)

    internal fun folderPage() = Library(server, images, Query("我的媒体库", folderPicker = true),
        Page(emptyList(), false), cache = cache)

    internal fun searchPage() = Library(server, images, Query("搜索", searchPage = true),
        Page(emptyList(), false), cache = cache)

    val section get() = when {
        query.home -> "首页"
        query.resources -> "资源库"
        query.folderPicker -> "我的媒体库"
        query.settings -> "设置"
        query.favorites -> "收藏"
        query.search != null || query.searchPage -> "搜索"
        else -> "媒体库"
    }

    internal fun load(next: Query, allowStale: Boolean = true): Library {
        val read = cache.Read(allowStale)
        val detail = next.detail?.let { atStage("加载媒体详情") { read.details(it) } }
        val content = when {
            next.settings || next.resources || next.folderPicker || next.searchPage || detail != null && !detail.series -> Page(emptyList(), false)
            detail != null -> atStage("读取剧集列表") { read.browse(next.copy(seriesId = detail.id), limit = 50) }
            else -> atStage("加载媒体列表") { read.browse(next, limit = if (next.seriesId == null) 30 else 50) }
        }
        val resume = if (next.home && next.showResume) atStage("读取续播记录") {
            read.browse(Query(resume = true), deferMiss = true).videos
        } else emptyList()
        return Library(server, images, next, content, detail, resume, cache, read.stale)
    }
}

// 旧播放停止、下一次查询进度和账号变更共用队列，跨 Activity 重建仍保持顺序。
val requests = Executors.newSingleThreadExecutor()

internal const val TV_USER_AGENT = "CovePlayer-TV/0.1.0"

@Volatile internal var lanHttpEnabled = false

internal fun ipv4First(addresses: List<InetAddress>) = addresses.sortedBy { it !is Inet4Address }

@Suppress("DEPRECATION_ERROR")
internal val http = OkHttpClient.Builder()
    .dns(object : Dns {
        override fun lookup(hostname: String) = ipv4First(Dns.SYSTEM.lookup(hostname))
    })
    .apply { configureServerTls() }
    .proxySelector(AppProxy.Selector())
    .proxyAuthenticator { route, response ->
        val auth = route?.let { NodeSubscription.authorization(it.proxy()) }
        if (auth == null || response.request().header("Proxy-Authorization") != null) null
        else response.request().newBuilder().header("Proxy-Authorization", auth).build()
    }
    .followRedirects(false)
    .addNetworkInterceptor { chain ->
        val url = chain.request().url()
        if (!url.isHttps && chain.request().tag(SessionRedirectCache::class.java) == null &&
            (!lanHttpEnabled || !HttpsOrigin.isLanAddress(url.host()))) {
            throw IOException("仅允许已开启的局域网 HTTP 连接")
        }
        val target = url.uri()
        RequestCooldown.check(target)
        val response = chain.proceed(chain.request())
        if (response.code() == 429 && RangeWindow.speculative.get() != true) {
            val retryAfter = response.header("Retry-After")
            val trace = chain.request().tag(RequestTrace::class.java)
            val reason = response.use { trace?.let { response.serverReason(it.secrets) }.orEmpty() }
            throw RequestCooldown.limit(target, retryAfter, reason)
        }
        if (response.isSuccessful) RequestCooldown.success(target)
        response
    }
    .addInterceptor { chain ->
        RequestCooldown.check(chain.request().url().uri())
        val request = chain.request().newBuilder().header("User-Agent", TV_USER_AGENT).build()
        chain.proceed(request)
    }.build()

private val api = http.newBuilder()
    .eventListenerFactory { it.request().tag(RequestTrace::class.java) ?: okhttp3.EventListener.NONE }
    .connectTimeout(8, TimeUnit.SECONDS)
    .readTimeout(15, TimeUnit.SECONDS)
    .writeTimeout(15, TimeUnit.SECONDS)
    .callTimeout(28, TimeUnit.SECONDS)
    .build()

private val jellyfinPlayback by lazy {
    api.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS).build()
}

internal val transport = serverTransport { it.execute() }
internal val mcpProbeTransport by lazy {
    serverTransport(api.newBuilder().callTimeout(1200, TimeUnit.MILLISECONDS).build()) { it.execute() }
}

@Suppress("DEPRECATION_ERROR")
internal fun serverTransport(client: OkHttpClient = api, execute: (okhttp3.Call) -> okhttp3.Response): Transport {
    return Transport { url, headers, body, delete ->
        val request = Request.Builder().url(url)
        headers.forEach { (key, value) -> request.header(key, value) }
        if (delete) request.delete()
        if (body != null) {
            request.header("Content-Type", "application/json")
            // 两端共用 OkHttp 3 和 4 的兼容接口。
            @Suppress("DEPRECATION")
            request.post(RequestBody.create(null, body.toString()))
        }
        val trace = RequestTrace(listOfNotNull(headers["X-Emby-Token"], body?.optString("Pw"), body?.optString("pw")))
        request.tag(RequestTrace::class.java, trace)
        try {
            val slow = headers.containsKey("X-Emby-Language") && URI(url).path.endsWith("/PlaybackInfo", true)
            val selected = if (slow && client === api) jellyfinPlayback else client
            execute(selected.newCall(request.build())).use { response ->
                val code = response.code()
                val html = response.header("Content-Type").orEmpty().contains("html", true)
                if (code !in 200..299) {
                    throw ServerError(serverHttpErrorMessage(code, response.serverReason(trace.secrets)), code,
                        html = html && code < 500)
                }
                val content = if (html) "" else response.body()?.string().orEmpty()
                if (html || content.trimStart().startsWith('<')) {
                    throw ServerError("服务器返回网页，请检查媒体服务地址", html = true)
                }
                when {
                    content.isBlank() -> JSONObject()
                    content.trimStart().startsWith('[') -> JSONObject().put("Items", org.json.JSONArray(content))
                    else -> JSONObject(content)
                }
            }
        } catch (error: RateLimited) {
            throw ServerError(error.message!!, 429)
        } catch (error: IOException) {
            val rejected = generateSequence<Throwable>(error) { it.cause }.take(12).filterIsInstance<RejectedCertificate>().firstOrNull()
            val target = URI(url)
            val cause = if (rejected == null) error else CertificatePrompt(
                certificateKey(target.host, if (target.port == -1) 443 else target.port), rejected.leaf, error)
            throw StageFailure(networkMessage(error, trace.phase, trace.channel), cause)
        }
    }
}

fun Account.server(requests: Transport = transport) =
    Server(address, deviceId, requests) { lanHttpEnabled }.also { it.restore(this) }

internal fun downloadTransport(attempt: OfflineDownloadAttempt) =
    serverTransport(attempt.bind(api), attempt::execute)

private class StageFailure(message: String, cause: IOException) : IOException(message, cause)

internal fun <T> atStage(stage: String, action: () -> T): T = try {
    action()
} catch (error: ServerError) {
    throw ServerError("$stage · ${error.message}", error.status, error.html)
} catch (error: IOException) {
    throw StageFailure("$stage · ${failureMessage(error)}", error)
} catch (error: JSONException) {
    throw ServerError("$stage · 服务器响应格式异常")
}

internal fun discoverServers(): Map<String, String> {
    val found = linkedMapOf<String, String>()
    val socket = DatagramSocket()
    try {
        socket.broadcast = true
        val broadcast = InetAddress.getByName("255.255.255.255")
        for (query in listOf("who is EmbyServer?", "Who is JellyfinServer?")) {
            val bytes = query.toByteArray()
            socket.send(DatagramPacket(bytes, bytes.size, broadcast, 7359))
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 1600
        val bytes = ByteArray(4096)
        while (found.size < 64) {
            val remaining = deadline - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) break
            socket.soTimeout = remaining.toInt()
            val packet = DatagramPacket(bytes, bytes.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                break
            }
            // 同一端口可能收到其他设备的无关报文。
            val result = try {
                JSONObject(String(bytes, 0, packet.length, Charsets.UTF_8))
            } catch (_: JSONException) {
                continue
            }
            val address = (result.opt("Address") as? String)?.trim()?.trimEnd('/') ?: continue
            val name = (result.opt("Name") as? String)?.trim() ?: continue
            val uri = try { URI(address) } catch (_: URISyntaxException) { continue }
            if (uri.scheme?.lowercase() !in listOf("https", "http") || uri.host == null ||
                uri.userInfo != null || uri.query != null || uri.fragment != null) continue
            found[address] = name.take(80).ifBlank { uri.host }
        }
    } finally {
        runCatching { socket.close() }
    }
    return found
}

fun connect(address: String, name: String, password: String,
            deviceId: String = java.util.UUID.randomUUID().toString(), jellyfin: Boolean = false): Server {
    if (name.isBlank()) throw ServerError("请输入用户名")
    val server = Server(address, deviceId, transport) { lanHttpEnabled }
    atStage("登录认证") { server.signIn(name, password, jellyfin) }
    return server
}

internal fun openLibrary(context: android.content.Context, server: Server, query: Query): Library {
    return Library(server, server.origin.resourceClient(server.headers), query, Page(emptyList(), false),
        cache = MediaCache(context, server)).load(query)
}

// 图床、STRM 和 HLS 可能跳到外部 CDN。仅在当前连接同源时注入认证头。
@Suppress("DEPRECATION_ERROR")
internal fun HttpsOrigin.resourceClient(headers: Map<String, String>, playback: Boolean = false,
                                        session: SessionRedirectCache? = null) = http.newBuilder()
        .proxySelector(AppProxy.Selector(endpoint, playback))
        .apply {
            if (playback) {
                if (!AppProxy.mediaHttp2) protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                addInterceptor(session ?: SessionRedirectCache(this@resourceClient, null))
            }
        }
        .followRedirects(true)
        .followSslRedirects(playback || cleartext)
        .addNetworkInterceptor { chain ->
            chain.proceed(resourceRequest(chain.request(), headers, playback))
        }.build()

@Suppress("DEPRECATION_ERROR")
internal fun HttpsOrigin.resourceRequest(incoming: Request, headers: Map<String, String>, playback: Boolean): Request {
    val request = incoming.newBuilder()
    val target = incoming.url()
    val url = target.toString()
    if (target.uri().rawUserInfo != null || (!playback || sameServer(url)) && !allowsResource(url))
        throw IOException("媒体地址超出允许的连接范围")
    if (sameServer(url)) {
        headers.forEach { (key, value) -> request.header(key, value) }
    } else {
        val token = headers["X-Emby-Token"]
        if (!token.isNullOrEmpty() && (target.uri().path + "?" + target.query().orEmpty()).contains(token))
            throw IOException("跨域地址含服务器凭据")
        for (name in incoming.headers().names()) {
            if (name.lowercase() !in mediaHeaders) request.removeHeader(name)
        }
    }
    if (playback) request.header("Accept-Encoding", "identity")
    return request.build()
}

private val mediaHeaders = setOf("host", "connection", "user-agent", "range", "accept", "accept-language",
    "accept-encoding", "if-range", "if-none-match", "if-modified-since", "cache-control")

fun failureMessage(error: Throwable): String = when (error) {
    is ServerError -> error.message!!
    is java.security.GeneralSecurityException -> "账号密钥不可用，请重新登录"
    is StageFailure, is RateLimited -> error.message!!
    is IOException -> networkMessage(error)
    is JSONException -> "服务器响应格式异常，请检查 Emby 或 Jellyfin 地址"
    is URISyntaxException, is IllegalArgumentException -> "地址无效，请填写完整地址和端口"
    else -> "操作失败（${error.javaClass.simpleName}）"
}
