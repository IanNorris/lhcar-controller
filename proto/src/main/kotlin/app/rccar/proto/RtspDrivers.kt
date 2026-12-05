package app.rccar.proto

import app.rccar.proto.rtsp.H264Depacketizer
import app.rccar.proto.rtsp.JpegDepacketizer
import app.rccar.proto.rtsp.RtpPacket
import app.rccar.proto.rtsp.RtspClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.util.Base64
import kotlin.random.Random

/**
 * JR boards, phone on 192.168.1.x / 192.168.99.x. Video: RTSP `rtsp://ip:7070/webcam`, RTP/JPEG over UDP.
 * Drive frames (XORed with key = sum of the car AP's BSSID octets) are sent as raw UDP datagrams *from the
 * client RTCP socket* to the server's RTP port + 1. No RTCP reports are sent. See docs/protocol/jr_w8028.md.
 */
class JrDriver(sink: VideoSink, logger: Logger, private val ip: String, private val key: Int) : CarDriver(sink, logger) {
    override val name = "JR"

    @Volatile private var ctlSock: DatagramSocket? = null
    @Volatile private var ctlDest: InetSocketAddress? = null

    override suspend fun run() = withContext(Dispatchers.IO) {
        log("drive key %02X".format(key))
        coroutineScope {
            launch { retryForever("cmd") { cmdSession() } }
            launch { retryForever("video/control") { rtspSession() } }
        }
        Unit
    }

    override fun sendControl(frame: ByteArray) = sendRaw(frame)

    private fun sendRaw(data: ByteArray) {
        val s = ctlSock ?: return
        val d = ctlDest ?: return
        val enc = ByteArray(data.size) { (data[it].toInt() xor key).toByte() }
        try { s.send(DatagramPacket(enc, enc.size, d)) } catch (_: IOException) { }
    }

    private suspend fun cmdSession() {
        DatagramSocket().session { sock ->
            val dst = InetSocketAddress(ip, 7777)
            sock.send(DatagramPacket(byteArrayOf(0), 1, dst))
            val getMac = cc5aFrame(1, 0x05, byteArrayOf(0x01))
            sock.send(DatagramPacket(getMac, getMac.size, dst))
            val pkt = DatagramPacket(ByteArray(1024), 1024)
            while (true) { pkt.length = 1024; sock.receive(pkt) }
        }
    }

    private fun bindRtpPair(): Pair<DatagramSocket, DatagramSocket> {
        repeat(50) {
            val p = 50000 + Random.nextInt(5000) * 2
            val a = try { DatagramSocket(p) } catch (_: SocketException) { return@repeat }
            try {
                return a to DatagramSocket(p + 1)
            } catch (_: SocketException) {
                a.close()
            }
        }
        throw IOException("no free RTP port pair")
    }

    private suspend fun rtspSession() {
        val (rtp, rtcp) = bindRtpPair()
        rtcp.session {
            rtp.session {
                RtspClient("rtsp://$ip:7070/webcam").session { c ->
                    c.connect()
                    val track = c.describe()
                    val serverRtp = c.setupUdp(track, rtp.localPort)
                    c.play()
                    ctlDest = InetSocketAddress(ip, serverRtp + 1)
                    ctlSock = rtcp
                    log("streaming (${track.encoding}), control → :${serverRtp + 1}")
                    try {
                        launch {
                            val hb = byteArrayOf(0)
                            while (true) { delay(1000); sendRaw(hb) }
                        }
                        launch {
                            delay(5000)
                            while (true) { c.options(); delay(10_000) }
                        }
                        launch { videoWatchdog() }
                        launch {
                            // Drain anything the car sends to the RTCP socket.
                            val pkt = DatagramPacket(ByteArray(2048), 2048)
                            while (true) { pkt.length = 2048; rtcp.receive(pkt) }
                        }
                        val work = ByteArray(700_000)
                        val fix = JrJpegFix()
                        val dep = JpegDepacketizer(track.width, track.height) { b, o, l ->
                            if (l + 700 <= work.size) {
                                System.arraycopy(b, o, work, 0, l)
                                val n = fix.process(work, l)
                                frameArrived()
                                sink.onJpeg(work, 0, n)
                            }
                        }
                        val pkt = DatagramPacket(ByteArray(65536), 65536)
                        while (true) {
                            pkt.length = 65536
                            rtp.receive(pkt)
                            RtpPacket.parse(pkt.data, pkt.length)?.let { dep.onRtp(it) }
                        }
                    } finally {
                        ctlSock = null
                        c.teardownQuietly()
                    }
                }
            }
        }
    }
}

/** The JR app's per-frame JPEG fix-ups (JpegFixer + forced DRI), reproduced exactly. */
class JrJpegFix {
    /** Width/8 remembered across frames, like the original. */
    private var width8 = 0

    /** Fixes [buf] in place (needs ~620 spare bytes) and returns the new length. */
    fun process(buf: ByteArray, len0: Int): Int {
        var len = tryFix(buf, len0)
        var sof = -1
        for (i in 0 until len) {
            if (i + 8 < len && buf[i].u == 0xFF && buf[i + 1].u == 0xC0) {
                width8 = (be16(buf, i + 7)) / 8
                sof = i
                break
            }
        }
        val interval = (width8 / 8).toByte()
        for (i in 0 until len) {
            if (i + 5 < len && buf[i].u == 0xFF && buf[i + 1].u == 0xDD) {
                buf[i + 4] = 0
                buf[i + 5] = interval
            }
        }
        if (sof < 0) return len // original would insert at offset 0, which breaks SOI; skip instead
        System.arraycopy(buf, sof, buf, sof + 6, len - sof)
        buf[sof] = 0xFF.toByte(); buf[sof + 1] = 0xDD.toByte(); buf[sof + 2] = 0; buf[sof + 3] = 4
        buf[sof + 4] = 0; buf[sof + 5] = interval
        len += 6
        return len
    }

    companion object {
        val HEAD_TABLE = hex(
            "ffd8ffe000104a46494600020100000100010000ffdb0084000f090b0d0b090f0d0b0d100f0f10162518161414162d1f211a25362e3838342e34323c4356493c3f503f32344b654b50585b5f615f3a476970695d70565d5f5b010f10101612162b18182b5b3d343d5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5b5bffdd00040028ffc4001f0000010501010101010100000000000000000102030405060708090a0bffc400b5100002010303020403050504040000017d01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9faffc4001f0100030101010101010101010000000000000102030405060708090a0bffc400b51100020102040403040705040400010277000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9faffc000110801e0028003012100021101031101"
        )

        /** JpegFixer.tryFix: if a 3-component SOS sits at offset 1053, replace the header with HEAD_TABLE. */
        fun tryFix(b: ByteArray, len: Int): Int {
            if (len < 1057 || b[1053].u != 0xFF || b[1054].u != 0xDA || b[1055].u != 0x00 || b[1056].u != 0x0C) return len
            val tail = len - 1053
            System.arraycopy(b, 1053, b, HEAD_TABLE.size, tail)
            HEAD_TABLE.copyInto(b, 0)
            return tail + HEAD_TABLE.size
        }
    }
}

/**
 * W8028 boards, phone on 192.168.210.x. Command channel = TCP 6699 (JSON) + TCP 40000 (needs a `00`
 * byte every second), drive frames = plain UDP local 7080 → device 7080, video = RTSP H.264 over
 * interleaved TCP at rtsp://ip/.
 */
class W8028Driver(sink: VideoSink, logger: Logger, private val ip: String, private val rtspPort: Int = 554) :
    CarDriver(sink, logger) {
    override val name = "W8028"

    @Volatile private var ctl: DatagramSocket? = null
    private val dev by lazy { InetSocketAddress(ip, 7080) }

    override suspend fun run() = withContext(Dispatchers.IO) {
        coroutineScope {
            launch { retryForever("cmd") { cmdSession() } }
            launch { retryForever("control") { controlSession() } }
            launch { retryForever("video") { videoSession() } }
        }
        Unit
    }

    override fun sendControl(frame: ByteArray) {
        val s = ctl ?: return
        try { s.send(DatagramPacket(frame, frame.size, dev)) } catch (_: IOException) { }
    }

    private fun tcp(port: Int) = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress(ip, port), 5000) }

    private suspend fun cmdSession() {
        tcp(6699).session { cmd ->
            tcp(40000).session { jpg ->
                val jout = jpg.getOutputStream()
                launch { while (true) { jout.write(0); jout.flush(); delay(1000) } }
                launch { val b = ByteArray(4096); val i = jpg.getInputStream(); while (i.read(b) >= 0) { } }
                val out = cmd.getOutputStream()
                val c = java.util.Calendar.getInstance()
                val time = "{\"CMD\":29,\"PARAM\":{\"YEAR\":${c.get(1)},\"MONTH\":${c.get(2) + 1},\"DAY\":${c.get(5)}," +
                    "\"HOUR\":${c.get(11)},\"MINUTE\":${c.get(12)},\"SECOND\":${c.get(13)}}}"
                out.write(time.toByteArray()); out.flush()
                delay(100)
                out.write("{\"CMD\":0,\"PARAM\":-1}".toByteArray()); out.flush()
                log("command channel up")
                val b = ByteArray(4096)
                val inp = cmd.getInputStream()
                while (inp.read(b) >= 0) { }
            }
        }
    }

    private suspend fun controlSession() {
        DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(7080)) }.session { sock ->
            delay(500)
            sock.send(DatagramPacket(byteArrayOf(0), 1, dev))
            ctl = sock
            log("control socket ready")
            try {
                val pkt = DatagramPacket(ByteArray(1024), 1024)
                while (true) { pkt.length = 1024; sock.receive(pkt) }
            } finally {
                ctl = null
            }
        }
    }

    private suspend fun videoSession() {
        RtspClient(if (rtspPort == 554) "rtsp://$ip/" else "rtsp://$ip:$rtspPort/").session { c ->
            c.connect()
            val track = c.describe()
            c.setupTcp(track)
            c.play()
            log("streaming (${track.encoding})")
            try {
                // Hand the decoder SPS/PPS from the SDP up front, if present.
                track.fmtp["sprop-parameter-sets"]?.split(',')?.forEach { ps ->
                    runCatching { Base64.getDecoder().decode(ps.trim()) }.getOrNull()?.let { nal ->
                        val b = H264Depacketizer.START + nal
                        sink.onH264(b, 0, b.size)
                    }
                }
                val ssrc = Random.nextInt()
                launch { while (true) { delay(5000); c.sendInterleaved(1, RtspClient.receiverReport(ssrc)) } }
                launch { videoWatchdog() }
                val dep = H264Depacketizer { b, o, l ->
                    val t = b[o + 4].toInt() and 0x1F
                    if (t == 1 || t == 5) frameArrived()
                    sink.onH264(b, o, l)
                }
                c.readInterleaved { ch, data, len ->
                    if (ch == 0) RtpPacket.parse(data, len)?.let { dep.onRtp(it) }
                }
            } finally {
                c.teardownQuietly()
            }
        }
    }
}
