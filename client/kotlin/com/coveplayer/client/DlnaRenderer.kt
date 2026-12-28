package com.coveplayer.client

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Xml
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.xmlpull.v1.XmlPullParser

internal class DlnaFault(val code: Int, message: String) : Exception(message)

/** 前台启用的 UPnP MediaRenderer，局域网控制请求交由主线程上的播放控制器处理。 */
internal class DlnaRenderer(context: Context, private val name: String, id: String,
                            private val control: (String, String, Map<String, String>) -> Map<String, String>) : Closeable {
    private data class Service(val name: String, val actions: Map<String, List<Pair<String, Boolean>>>) {
        val type get() = "urn:schemas-upnp-org:service:$name:1"
        val serviceId get() = "urn:upnp-org:serviceId:$name"
    }

    private fun action(inputs: String = "", outputs: String = "") =
        inputs.split(' ').filter { it.isNotBlank() }.map { it to false } +
            outputs.split(' ').filter { it.isNotBlank() }.map { it to true }

    private val services = listOf(
        Service("AVTransport", linkedMapOf(
            "SetAVTransportURI" to action("InstanceID CurrentURI CurrentURIMetaData"),
            "SetNextAVTransportURI" to action("InstanceID NextURI NextURIMetaData"),
            "GetMediaInfo" to action("InstanceID", "NrTracks MediaDuration CurrentURI CurrentURIMetaData NextURI NextURIMetaData PlayMedium RecordMedium WriteStatus"),
            "GetTransportInfo" to action("InstanceID", "CurrentTransportState CurrentTransportStatus CurrentSpeed"),
            "GetPositionInfo" to action("InstanceID", "Track TrackDuration TrackMetaData TrackURI RelTime AbsTime RelCount AbsCount"),
            "GetDeviceCapabilities" to action("InstanceID", "PlayMedia RecMedia RecQualityModes"),
            "GetTransportSettings" to action("InstanceID", "PlayMode RecQualityMode"),
            "GetCurrentTransportActions" to action("InstanceID", "Actions"),
            "Play" to action("InstanceID Speed"), "Pause" to action("InstanceID"),
            "Stop" to action("InstanceID"), "Seek" to action("InstanceID Unit Target"),
            "Next" to action("InstanceID"), "Previous" to action("InstanceID")
        )),
        Service("RenderingControl", linkedMapOf(
            "GetVolume" to action("InstanceID Channel", "CurrentVolume"),
            "SetVolume" to action("InstanceID Channel DesiredVolume"),
            "GetMute" to action("InstanceID Channel", "CurrentMute"),
            "SetMute" to action("InstanceID Channel DesiredMute")
        )),
        Service("ConnectionManager", linkedMapOf(
            "GetProtocolInfo" to action(outputs = "Source Sink"),
            "GetCurrentConnectionIDs" to action(outputs = "ConnectionIDs"),
            "GetCurrentConnectionInfo" to action("ConnectionID", "RcsID AVTransportID ProtocolInfo PeerConnectionManager PeerConnectionID Direction Status")
        ))
    )
    private val udn = "uuid:$id"
    private val deviceType = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private val group = InetAddress.getByName("239.255.255.250")
    private val interfaces = NetworkInterface.getNetworkInterfaces().toList().filter { nic ->
        nic.isUp && !nic.isLoopback && nic.supportsMulticast() && nic.inetAddresses.toList().any { it is Inet4Address && it.isSiteLocalAddress }
    }
    private val addresses = interfaces.flatMap { nic -> nic.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress } }
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val multicastLock = wifi?.createMulticastLock("CovePlayerDLNA")?.apply { setReferenceCounted(false) }
    private val http = ServerSocket()
    private val ssdp = MulticastSocket(null)
    private val workers = Executors.newFixedThreadPool(2)
    private val events = Executors.newSingleThreadScheduledExecutor()
    private val subscriptions = linkedMapOf<String, Subscription>()
    private val connections = mutableSetOf<Socket>()
    @Volatile private var closed = false
    private var lastAlive = 0L
    val location: String get() = "http://${addresses.first().hostAddress}:${http.localPort}/device.xml"
    private data class Subscription(val service: Service, val callback: URI, val sid: String,
                                    var expires: Long, var sequence: Long = 0, var last: String = "")

    init {
        try {
            if (addresses.isEmpty()) throw IOException("未找到支持组播的局域网 IPv4 地址")
            http.reuseAddress = true
            http.bind(InetSocketAddress(0), 8)
            multicastLock?.acquire()
            ssdp.reuseAddress = true
            ssdp.bind(InetSocketAddress(1900))
            ssdp.soTimeout = 2000
            ssdp.timeToLive = 2
            interfaces.forEach { ssdp.joinGroup(InetSocketAddress(group, 1900), it) }
            workers.execute(::serveHttp)
            workers.execute(::serveSsdp)
            events.scheduleWithFixedDelay({ publishEvents() }, 1, 2, TimeUnit.SECONDS)
        } catch (error: Exception) {
            close()
            throw error
        }
    }

    private fun targets() = listOf("upnp:rootdevice", udn, deviceType) + services.map { it.type }
    private fun usn(target: String) = if (target == udn) udn else "$udn::$target"
    private fun location(address: InetAddress) = "http://${address.hostAddress}:${http.localPort}/device.xml"
    private fun interfaceAddress(peer: InetAddress): Inet4Address? = interfaces.flatMap { it.interfaceAddresses }
        .firstOrNull { info ->
            val local = info.address as? Inet4Address ?: return@firstOrNull false
            if (peer !is Inet4Address || !local.isSiteLocalAddress) return@firstOrNull false
            val bits = info.networkPrefixLength.toInt().coerceIn(0, 32)
            val mask = if (bits == 0) 0 else -1 shl (32 - bits)
            fun ip(address: InetAddress) = address.address.fold(0) { value, byte -> (value shl 8) or (byte.toInt() and 255) }
            (ip(peer) and mask) == (ip(local) and mask)
        }?.address as? Inet4Address

    private fun announce(alive: Boolean) {
        for (nic in interfaces) {
            val address = nic.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress } ?: continue
            runCatching {
                ssdp.networkInterface = nic
                for (target in targets()) {
                    val message = "NOTIFY * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nNT: $target\r\n" +
                        "NTS: ssdp:${if (alive) "alive" else "byebye"}\r\nUSN: ${usn(target)}\r\n" +
                        (if (alive) "CACHE-CONTROL: max-age=180\r\nLOCATION: ${location(address)}\r\nSERVER: Android UPnP/1.0 CovePlayer/0.1.0\r\n" else "") + "\r\n"
                    val bytes = message.toByteArray(Charsets.US_ASCII)
                    ssdp.send(DatagramPacket(bytes, bytes.size, group, 1900))
                }
            }
        }
    }

    private fun serveSsdp() {
        while (!closed) {
            try {
                val now = android.os.SystemClock.elapsedRealtime()
                if (lastAlive == 0L || now - lastAlive >= 60_000) { announce(true); lastAlive = now }
                val packet = DatagramPacket(ByteArray(8192), 8192)
                ssdp.receive(packet)
                val address = interfaceAddress(packet.address) ?: continue
                val lines = String(packet.data, 0, packet.length, Charsets.US_ASCII).split("\r\n")
                if (!lines.first().equals("M-SEARCH * HTTP/1.1", true)) continue
                val headers = lines.drop(1).filter { ':' in it }.associate { it.substringBefore(':').lowercase(Locale.US) to it.substringAfter(':').trim() }
                if (!headers["man"].orEmpty().contains("ssdp:discover", true)) continue
                val requested = headers["st"].orEmpty()
                for (target in targets().filter { requested.equals("ssdp:all", true) || it.equals(requested, true) }) {
                    val response = ("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=180\r\nEXT:\r\n" +
                        "LOCATION: ${location(address)}\r\nSERVER: Android UPnP/1.0 CovePlayer/0.1.0\r\nST: $target\r\nUSN: ${usn(target)}\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    ssdp.send(DatagramPacket(response, response.size, packet.address, packet.port))
                }
            } catch (_: SocketTimeoutException) {
            } catch (_: IOException) { if (closed) return }
        }
    }

    private fun serveHttp() {
        while (!closed) {
            val socket = try { http.accept() } catch (_: IOException) { return }
            synchronized(connections) { if (closed) { socket.close(); return }; connections.add(socket) }
            try {
                if (interfaceAddress(socket.inetAddress) == null) continue
                socket.soTimeout = 3000
                request(socket)
            } catch (_: IOException) {
            } catch (_: Exception) {
                // 单个无效的控制报文不能影响局域网接收服务。
            } finally {
                runCatching { socket.close() }
                synchronized(connections) { connections.remove(socket) }
            }
        }
    }

    private fun readLine(input: BufferedInputStream, max: Int = 8192): String {
        val bytes = java.io.ByteArrayOutputStream()
        while (bytes.size() < max) {
            val b = input.read()
            if (b == -1) throw IOException("请求连接已关闭")
            if (b == 10) return bytes.toString("US-ASCII").trimEnd('\r')
            bytes.write(b)
        }
        throw IOException("请求头过长")
    }

    private fun request(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val line = readLine(input).split(' ')
        if (line.size != 3) return reply(socket, "400 Bad Request", "")
        val method = line[0]
        val path = line[1].substringBefore('?')
        val headers = linkedMapOf<String, String>()
        for (index in 0 until 64) {
            val header = readLine(input)
            if (header.isEmpty()) break
            if (index == 63 || ':' !in header) return reply(socket, "400 Bad Request", "")
            headers[header.substringBefore(':').lowercase(Locale.US)] = header.substringAfter(':').trim()
        }
        if (method == "GET" && path == "/device.xml") return reply(socket, "200 OK", deviceXml())
        val service = services.firstOrNull { path.substringBeforeLast('/') == "/${it.name}" }
            ?: return reply(socket, "404 Not Found", "")
        if (method == "GET" && path.endsWith("/scpd.xml")) return reply(socket, "200 OK", serviceXml(service))
        if (path.endsWith("/event")) return subscription(socket, service, method, headers)
        if (method != "POST" || !path.endsWith("/control")) return reply(socket, "405 Method Not Allowed", "")
        val length = headers["content-length"]?.toIntOrNull() ?: return reply(socket, "411 Length Required", "")
        if (length !in 1..65536 || headers.containsKey("transfer-encoding")) return reply(socket, "400 Bad Request", "")
        val body = ByteArray(length)
        java.io.DataInputStream(input).readFully(body)
        val soapAction = headers["soapaction"].orEmpty().trim('"')
        val action = soapAction.substringAfterLast('#')
        try {
            if (soapAction.substringBeforeLast('#') != service.type || action !in service.actions) throw DlnaFault(401, "Invalid Action")
            val args = parseAction(String(body, Charsets.UTF_8), service, action)
            if (args["InstanceID"]?.let { it != "0" } == true) throw DlnaFault(718, "Invalid InstanceID")
            val result = control(service.name, action, args)
            val response = "<u:${action}Response xmlns:u=\"${service.type}\">" + result.entries.joinToString("") { "<${it.key}>${escape(it.value)}</${it.key}>" } + "</u:${action}Response>"
            reply(socket, "200 OK", envelope(response))
        } catch (fault: DlnaFault) {
            reply(socket, "500 Internal Server Error", fault(fault.code, fault.message.orEmpty()))
        } catch (_: Exception) {
            reply(socket, "500 Internal Server Error", fault(501, "Action Failed"))
        }
    }

    private fun parseAction(body: String, service: Service, action: String): Map<String, String> {
        if (body.contains("<!DOCTYPE", true) || body.contains("<!ENTITY", true)) throw DlnaFault(402, "Invalid Args")
        val parser = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true); setInput(body.reader()) }
        val result = linkedMapOf<String, String>()
        var depth = -1
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == action && parser.namespace == service.type) depth = parser.depth
            else if (depth >= 0 && parser.eventType == XmlPullParser.START_TAG && parser.depth == depth + 1) {
                val key = parser.name
                result[key] = parser.nextText()
            } else if (depth >= 0 && parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) return result
            parser.next()
        }
        throw DlnaFault(402, "Invalid Args")
    }

    private fun subscription(socket: Socket, service: Service, method: String, headers: Map<String, String>) {
        val sid = headers["sid"]
        val seconds = headers["timeout"]?.substringAfter("Second-", "")?.toIntOrNull()?.coerceIn(30, 300) ?: 300
        synchronized(subscriptions) {
            if (method == "UNSUBSCRIBE") {
                if (sid == null || subscriptions[sid]?.service != service || subscriptions[sid]?.callback?.host != socket.inetAddress.hostAddress) return reply(socket, "412 Precondition Failed", "")
                subscriptions.remove(sid)
                return reply(socket, "200 OK", "")
            }
            if (method != "SUBSCRIBE") return reply(socket, "405 Method Not Allowed", "")
            val subscription = if (sid != null) {
                subscriptions[sid]?.takeIf { it.service == service && it.callback.host == socket.inetAddress.hostAddress }
                    ?: return reply(socket, "412 Precondition Failed", "")
            } else {
                if (!headers["nt"].orEmpty().equals("upnp:event", true) || subscriptions.size >= 12) return reply(socket, "412 Precondition Failed", "")
                val callback = runCatching { URI(headers["callback"].orEmpty().removeSurrounding("<", ">")) }.getOrNull()
                    ?.takeIf { it.scheme == "http" && it.host == socket.inetAddress.hostAddress && it.userInfo == null && it.fragment == null }
                    ?: return reply(socket, "412 Precondition Failed", "")
                Subscription(service, callback, "uuid:${UUID.randomUUID()}", 0).also { subscriptions[it.sid] = it }
            }
            subscription.expires = android.os.SystemClock.elapsedRealtime() + seconds * 1000L
            reply(socket, "200 OK", "", "SID: ${subscription.sid}\r\nTIMEOUT: Second-$seconds\r\n")
        }
    }

    private fun publishEvents() {
        val current = synchronized(subscriptions) {
            subscriptions.values.removeAll { it.expires <= android.os.SystemClock.elapsedRealtime() }
            subscriptions.values.toList()
        }
        val states = mutableMapOf<Service, String>()
        for (sub in current) {
            if (closed) return
            runCatching {
                val xml = states.getOrPut(sub.service) {
                    val values = control(sub.service.name, "_Event", emptyMap())
                    val properties = if (sub.service.name == "ConnectionManager") values else {
                        val ns = if (sub.service.name == "AVTransport") "AVT" else "RCS"
                        val changes = values.entries.joinToString("") { "<${it.key}${if (ns == "RCS") " channel=\"Master\"" else ""} val=\"${escape(it.value)}\"/>" }
                        mapOf("LastChange" to "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/$ns/\"><InstanceID val=\"0\">$changes</InstanceID></Event>")
                    }
                    "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" + properties.entries.joinToString("") { "<e:property><${it.key}>${escape(it.value)}</${it.key}></e:property>" } + "</e:propertyset>"
                }
                if (xml != sub.last) {
                    val target = sub.callback
                    val port = target.port.takeIf { it > 0 } ?: 80
                    val client = Socket()
                    try {
                        client.connect(InetSocketAddress(target.host, port), 1200)
                        client.soTimeout = 1200
                        val body = xml.toByteArray(Charsets.UTF_8)
                        val path = target.rawPath.ifBlank { "/" } + (target.rawQuery?.let { "?$it" } ?: "")
                        val header = "NOTIFY $path HTTP/1.1\r\nHOST: ${target.host}:$port\r\nCONTENT-TYPE: text/xml; charset=utf-8\r\nCONTENT-LENGTH: ${body.size}\r\nNT: upnp:event\r\nNTS: upnp:propchange\r\nSID: ${sub.sid}\r\nSEQ: ${sub.sequence}\r\nCONNECTION: close\r\n\r\n"
                        client.getOutputStream().apply { write(header.toByteArray(Charsets.US_ASCII)); write(body); flush() }
                        if (!readLine(BufferedInputStream(client.getInputStream())).contains(" 200 ")) throw IOException("事件未接收")
                    } finally {
                        runCatching { client.close() }
                    }
                    sub.last = xml
                    sub.sequence = if (sub.sequence == 4294967295L) 1 else sub.sequence + 1
                }
            }.onFailure { synchronized(subscriptions) { subscriptions.remove(sub.sid) } }
        }
    }

    private fun deviceXml() = """<?xml version="1.0" encoding="utf-8"?><root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0"><specVersion><major>1</major><minor>0</minor></specVersion><device><deviceType>$deviceType</deviceType><friendlyName>${escape(name)}</friendlyName><manufacturer>CovePlayer</manufacturer><modelName>CovePlayer TV</modelName><modelNumber>0.1.0</modelNumber><UDN>$udn</UDN><dlna:X_DLNADOC>DMR-1.50</dlna:X_DLNADOC><serviceList>${services.joinToString("") { "<service><serviceType>${it.type}</serviceType><serviceId>${it.serviceId}</serviceId><SCPDURL>/${it.name}/scpd.xml</SCPDURL><controlURL>/${it.name}/control</controlURL><eventSubURL>/${it.name}/event</eventSubURL></service>" }}</serviceList></device></root>"""

    private fun variable(service: Service, argument: String): String = when (argument) {
        "InstanceID" -> "A_ARG_TYPE_InstanceID"
        "Channel" -> "A_ARG_TYPE_Channel"
        "CurrentVolume", "DesiredVolume" -> "Volume"
        "CurrentMute", "DesiredMute" -> "Mute"
        "CurrentTransportState" -> "TransportState"
        "CurrentTransportStatus" -> "TransportStatus"
        "CurrentSpeed", "Speed" -> "TransportPlaySpeed"
        "CurrentURI" -> "AVTransportURI"
        "CurrentURIMetaData" -> "AVTransportURIMetaData"
        "NextURI" -> "NextAVTransportURI"
        "NextURIMetaData" -> "NextAVTransportURIMetaData"
        "Track" -> "CurrentTrack"
        "TrackDuration" -> "CurrentTrackDuration"
        "TrackURI" -> "CurrentTrackURI"
        "TrackMetaData" -> "CurrentTrackMetaData"
        "RelTime" -> "RelativeTimePosition"
        "AbsTime" -> "AbsoluteTimePosition"
        "RelCount" -> "RelativeCounterPosition"
        "AbsCount" -> "AbsoluteCounterPosition"
        "NrTracks" -> "NumberOfTracks"
        "MediaDuration" -> "CurrentMediaDuration"
        "Actions" -> "CurrentTransportActions"
        "Unit" -> "A_ARG_TYPE_SeekMode"
        "Target" -> "A_ARG_TYPE_SeekTarget"
        "Source" -> "SourceProtocolInfo"
        "Sink" -> "SinkProtocolInfo"
        "ConnectionIDs" -> "CurrentConnectionIDs"
        else -> if (service.name == "ConnectionManager") "A_ARG_TYPE_$argument" else argument
    }

    private fun serviceXml(service: Service): String {
        val variables = service.actions.values.flatten().map { variable(service, it.first) }.distinct()
        val actions = service.actions.entries.joinToString("") { (name, args) ->
            "<action><name>$name</name>" + (if (args.isEmpty()) "" else "<argumentList>" + args.joinToString("") { (arg, out) ->
                "<argument><name>$arg</name><direction>${if (out) "out" else "in"}</direction><relatedStateVariable>${variable(service, arg)}</relatedStateVariable></argument>"
            } + "</argumentList>") + "</action>"
        }
        val table = variables.joinToString("") { variable ->
            val type = when (variable) {
                "A_ARG_TYPE_InstanceID", "CurrentTrack", "NumberOfTracks" -> "ui4"
                "Volume" -> "ui2"
                "Mute" -> "boolean"
                "RelativeCounterPosition", "AbsoluteCounterPosition", "A_ARG_TYPE_ConnectionID", "A_ARG_TYPE_RcsID", "A_ARG_TYPE_AVTransportID", "A_ARG_TYPE_PeerConnectionID" -> "i4"
                "AVTransportURI", "NextAVTransportURI", "CurrentTrackURI" -> "uri"
                else -> "string"
            }
            val evented = service.name == "ConnectionManager" && variable in listOf("SourceProtocolInfo", "SinkProtocolInfo", "CurrentConnectionIDs")
            "<stateVariable sendEvents=\"${if (evented) "yes" else "no"}\"><name>$variable</name><dataType>$type</dataType>" +
                (if (variable == "Volume") "<allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange>" else "") + "</stateVariable>"
        } + if (service.name != "ConnectionManager") "<stateVariable sendEvents=\"yes\"><name>LastChange</name><dataType>string</dataType></stateVariable>" else ""
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?><scpd xmlns=\"urn:schemas-upnp-org:service-1-0\"><specVersion><major>1</major><minor>0</minor></specVersion><actionList>$actions</actionList><serviceStateTable>$table</serviceStateTable></scpd>"
    }

    private fun envelope(body: String) = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>$body</s:Body></s:Envelope>"
    private fun fault(code: Int, description: String) = envelope("<s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail><UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>$code</errorCode><errorDescription>${escape(description)}</errorDescription></UPnPError></detail></s:Fault>")
    private fun escape(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    private fun reply(socket: Socket, status: String, body: String, extra: String = "") {
        val bytes = body.toByteArray(Charsets.UTF_8)
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status\r\nContent-Type: text/xml; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n$extra\r\n".toByteArray(Charsets.US_ASCII))
            write(bytes); flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        if (ssdp.isBound && !ssdp.isClosed) announce(false)
        runCatching { ssdp.close() }
        runCatching { http.close() }
        synchronized(connections) { connections.forEach { runCatching { it.close() } }; connections.clear() }
        workers.shutdownNow()
        events.shutdownNow()
        if (multicastLock?.isHeld == true) multicastLock.release()
    }
}
