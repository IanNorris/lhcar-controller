package app.rccar.proto.rtsp

import app.rccar.proto.be16
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI

data class RtspResponse(val status: Int, val headers: Map<String, String>, val body: String) {
    fun header(name: String) = headers[name.lowercase()]
}

data class SdpTrack(
    val control: String?,
    val payloadType: Int,
    val encoding: String,
    val fmtp: Map<String, String>,
    val width: Int,
    val height: Int,
)

/** RTP header fields we need. */
class RtpPacket(val data: ByteArray, val payloadOff: Int, val payloadLen: Int, val seq: Int, val marker: Boolean, val pt: Int) {
    companion object {
        fun parse(d: ByteArray, len: Int): RtpPacket? {
            if (len < 12 || (d[0].toInt() and 0xC0) != 0x80) return null
            val cc = d[0].toInt() and 0x0F
            val ext = (d[0].toInt() and 0x10) != 0
            val pad = (d[0].toInt() and 0x20) != 0
            var off = 12 + cc * 4
            if (ext) {
                if (off + 4 > len) return null
                off += 4 + be16(d, off + 2) * 4
            }
            var end = len
            if (pad) end -= d[len - 1].toInt() and 0xFF
            if (off > end) return null
            return RtpPacket(d, off, end - off, be16(d, 2), (d[1].toInt() and 0x80) != 0, d[1].toInt() and 0x7F)
        }
    }
}

/**
 * Minimal RTSP client: DESCRIBE / SETUP (UDP or TCP-interleaved) / PLAY / OPTIONS / TEARDOWN.
 * In TCP mode, after [play] call [readInterleaved] to receive RTP; don't use [request] after that.
 */
class RtspClient(val url: String, private val userAgent: String = "LHCar") : Closeable {
    private val uri = URI(url)
    private val host = uri.host
    private val port = if (uri.port > 0) uri.port else 554
    private val socket = Socket()
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private var cseq = 1
    var session: String? = null
        private set
    private var base = url

    fun connect(timeoutMs: Int = 5000) {
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), timeoutMs)
        socket.soTimeout = 5000
        input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        output = socket.getOutputStream()
    }

    fun request(method: String, target: String, extra: Map<String, String> = emptyMap()): RtspResponse {
        send(method, target, extra)
        while (true) {
            val r = readResponse()
            if (r != null) {
                if (r.status != 200) throw IOException("$method → RTSP ${r.status}")
                return r
            }
        }
    }

    private fun send(method: String, target: String, extra: Map<String, String>) {
        val sb = StringBuilder()
        sb.append("$method $target RTSP/1.0\r\nCSeq: ${cseq++}\r\nUser-Agent: $userAgent\r\n")
        session?.let { sb.append("Session: $it\r\n") }
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        synchronized(output) { output.write(sb.toString().toByteArray(Charsets.US_ASCII)); output.flush() }
    }

    /** Reads one RTSP response. Returns null if an interleaved '$' frame was skipped instead. */
    private fun readResponse(): RtspResponse? {
        val first = input.read()
        if (first < 0) throw IOException("RTSP connection closed")
        if (first == '$'.code) {
            skipInterleaved()
            return null
        }
        val status = (first.toChar() + readLine()).split(" ").getOrNull(1)?.toIntOrNull() ?: throw IOException("bad RTSP reply")
        val headers = readHeaders()
        val n = headers["content-length"]?.trim()?.toIntOrNull() ?: 0
        val body = ByteArray(n)
        readFully(body, 0, n)
        return RtspResponse(status, headers, String(body, Charsets.UTF_8))
    }

    private fun readHeaders(): Map<String, String> {
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        return headers
    }

    private fun readLine(): String {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("RTSP connection closed")
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
        }
        return b.toString("US-ASCII")
    }

    private fun readFully(b: ByteArray, off: Int, len: Int) {
        var o = off
        while (o < off + len) {
            val n = input.read(b, o, off + len - o)
            if (n < 0) throw IOException("RTSP connection closed")
            o += n
        }
    }

    private fun skipInterleaved() {
        val hdr = ByteArray(3)
        readFully(hdr, 0, 3)
        val n = be16(hdr, 1)
        readFully(ByteArray(n), 0, n)
    }

    /** DESCRIBE and return the first video track. */
    fun describe(): SdpTrack {
        val r = request("DESCRIBE", url, mapOf("Accept" to "application/sdp"))
        base = r.header("content-base") ?: r.header("content-location") ?: url
        return parseSdp(r.body) ?: throw IOException("no video track in SDP")
    }

    fun controlUrl(t: SdpTrack): String {
        val c = t.control
        return when {
            c == null || c == "*" -> base
            c.startsWith("rtsp://", ignoreCase = true) -> c
            else -> base.trimEnd('/') + "/" + c
        }
    }

    /** SETUP with RTP over UDP. Returns the server's RTP port. */
    fun setupUdp(t: SdpTrack, clientRtpPort: Int): Int {
        val r = request("SETUP", controlUrl(t), mapOf("Transport" to "RTP/AVP;unicast;client_port=$clientRtpPort-${clientRtpPort + 1}"))
        takeSession(r)
        val tr = r.header("transport") ?: throw IOException("SETUP: no Transport")
        val m = Regex("server_port=(\\d+)").find(tr) ?: throw IOException("SETUP: no server_port in '$tr'")
        return m.groupValues[1].toInt()
    }

    /** SETUP with RTP interleaved on the RTSP connection (channels 0/1). */
    fun setupTcp(t: SdpTrack) {
        val r = request("SETUP", controlUrl(t), mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"))
        takeSession(r)
    }

    private fun takeSession(r: RtspResponse) {
        session = r.header("session")?.substringBefore(';')?.trim()
    }

    fun play() {
        request("PLAY", base, mapOf("Range" to "npt=0.000-"))
        socket.soTimeout = 0
    }

    /** UDP mode keep-alive: OPTIONS, reading the reply. */
    fun options() {
        socket.soTimeout = 5000
        try { request("OPTIONS", url) } finally { socket.soTimeout = 0 }
    }

    /** TCP mode: send a raw '$' frame (used for RTCP receiver reports). */
    fun sendInterleaved(channel: Int, data: ByteArray) {
        val hdr = byteArrayOf('$'.code.toByte(), channel.toByte(), (data.size shr 8).toByte(), data.size.toByte())
        synchronized(output) { output.write(hdr); output.write(data); output.flush() }
    }

    /** TCP mode: blocks, delivering each interleaved frame until the connection closes. */
    fun readInterleaved(onFrame: (channel: Int, data: ByteArray, len: Int) -> Unit) {
        val buf = ByteArray(70_000)
        while (true) {
            val c = input.read()
            if (c < 0) throw IOException("RTSP connection closed")
            if (c == '$'.code) {
                readFully(buf, 0, 3)
                val ch = buf[0].toInt() and 0xFF
                val n = be16(buf, 1)
                readFully(buf, 0, n)
                onFrame(ch, buf, n)
            } else if (c == 'R'.code) {
                // An RTSP reply (e.g. to a keep-alive): skip it.
                readLine()
                val h = readHeaders()
                val n = h["content-length"]?.toIntOrNull() ?: 0
                if (n > 0) readFully(ByteArray(n), 0, n)
            }
        }
    }

    fun teardownQuietly() {
        try {
            if (session != null) send("TEARDOWN", base, emptyMap())
        } catch (_: Exception) {
        }
    }

    override fun close() {
        try { socket.close() } catch (_: Exception) { }
    }

    companion object {
        fun parseSdp(sdp: String): SdpTrack? {
            var inVideo = false
            var pt = -1
            var enc = ""
            var control: String? = null
            val fmtp = HashMap<String, String>()
            var w = 0
            var h = 0
            for (raw in sdp.lines()) {
                val line = raw.trim()
                if (line.startsWith("m=")) {
                    if (inVideo) break
                    inVideo = line.startsWith("m=video")
                    if (inVideo) pt = line.split(" ").getOrNull(3)?.toIntOrNull() ?: -1
                    continue
                }
                if (!inVideo) continue
                when {
                    line.startsWith("a=rtpmap:") -> enc = line.substringAfter(' ').substringBefore('/').uppercase()
                    line.startsWith("a=control:") -> control = line.substringAfter("a=control:")
                    line.startsWith("a=fmtp:") -> line.substringAfter(' ').split(';').forEach {
                        val kv = it.trim().split('=', limit = 2)
                        if (kv.size == 2) fmtp[kv[0].lowercase()] = kv[1]
                    }
                    line.startsWith("a=x-dimensions:") -> line.substringAfter(':').split(',').let {
                        w = it.getOrNull(0)?.trim()?.toIntOrNull() ?: 0
                        h = it.getOrNull(1)?.trim()?.toIntOrNull() ?: 0
                    }
                }
            }
            if (!inVideo && pt < 0) return null
            if (enc.isEmpty() && pt == 26) enc = "JPEG"
            return SdpTrack(control, pt, enc, fmtp, w, h)
        }

        /** Minimal RTCP receiver report + SDES, so servers that want RTCP keep the session alive. */
        fun receiverReport(ssrc: Int): ByteArray {
            val cname = "lhcar".toByteArray()
            val sdesLen = 4 + 4 + 2 + cname.size
            val sdesPadded = (sdesLen + 1 + 3) / 4 * 4 // + end item, padded to 32-bit
            val out = ByteArray(8 + sdesPadded)
            out[0] = 0x80.toByte(); out[1] = 201.toByte(); out[2] = 0; out[3] = 1
            putBe32(out, 4, ssrc)
            out[8] = 0x81.toByte(); out[9] = 202.toByte()
            val words = sdesPadded / 4 - 1
            out[10] = (words shr 8).toByte(); out[11] = words.toByte()
            putBe32(out, 12, ssrc)
            out[16] = 1; out[17] = cname.size.toByte()
            cname.copyInto(out, 18)
            return out
        }

        private fun putBe32(b: ByteArray, off: Int, v: Int) {
            b[off] = (v shr 24).toByte(); b[off + 1] = (v shr 16).toByte(); b[off + 2] = (v shr 8).toByte(); b[off + 3] = v.toByte()
        }
    }
}
