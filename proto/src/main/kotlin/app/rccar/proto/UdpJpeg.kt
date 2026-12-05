package app.rccar.proto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.coroutines.coroutineContext

/**
 * Reassembles the BK / XR872 UDP JPEG stream. Datagram = `frameId, lastFlag, packetNo(1-based), x` + fragment.
 * Every non-final datagram is exactly 1472 bytes. BK additionally scrambles one byte per datagram with [key]
 * and appends a 5-byte trailer after the JPEG EOI.
 */
class UdpJpegReassembler(private val bk: Boolean, var key: Int = 0) {
    private val buf = ByteArray(300_000)
    private var pos = 0
    private var frameId = -1
    private var lastPkt = -1

    fun feed(d: ByteArray, len: Int, out: (ByteArray, Int, Int) -> Unit) {
        if (len < 4) return
        val last = d[1].toInt() == 1
        if (len != 1472 && !last) return
        val fid = d[0].u
        val pn = d[2].u
        if (pn == 1) {
            pos = 0; frameId = fid; lastPkt = 1
        } else if ((lastPkt + 1) % 256 != pn) {
            lastPkt = -1
            return
        }
        lastPkt = pn
        if (frameId != fid) return
        if (bk) descramble(d, pn, len, key)
        val n = len - 4
        if (pos + n >= buf.size) {
            pos = 0
            return
        }
        System.arraycopy(d, 4, buf, pos, n)
        pos += n
        if (!last || pos < 7) return
        if (buf[0].u != 0xFF || buf[1].u != 0xD8) return
        if (bk) {
            if (buf[pos - 7].u == 0xFF && buf[pos - 6].u == 0xD9) out(buf, 0, pos - 5)
        } else {
            // XR872 frames end in FF D9; tolerate a few trailing bytes just in case.
            var end = pos
            while (end >= 2 && pos - end < 16) {
                if (buf[end - 2].u == 0xFF && buf[end - 1].u == 0xD9) { out(buf, 0, end); return }
                end--
            }
        }
    }

    companion object {
        fun descramble(d: ByteArray, pn: Int, len: Int, key: Int) {
            if (len == 4) return
            val off = ((3 shl (pn % 16)) + (key and 255)) % (len - 4) + 4
            if (off in 0 until len) d[off] = (d[off].toInt() xor key).toByte()
        }
    }
}

/**
 * BK boards, phone on 192.168.18.x. One UDP socket to :7080 for MAC query + drive frames
 * (drive frames XORed with key = sum(MAC) & 0xFF); video via UDP :7070 (`20 36 01` start, `20 37` stop).
 */
class BkDriver(sink: VideoSink, logger: Logger, private val ip: String) : CarDriver(sink, logger) {
    override val name = "BK"

    @Volatile private var ctl: DatagramSocket? = null
    @Volatile private var key = 0
    private val dev by lazy { InetSocketAddress(ip, CTL_PORT) }

    override suspend fun run() = withContext(Dispatchers.IO) {
        retryForever("session", delayMs = 2200) { session() }
    }

    override fun sendControl(frame: ByteArray) {
        val s = ctl ?: return
        val k = key
        val enc = ByteArray(frame.size) { (frame[it].toInt() xor k).toByte() }
        try { s.send(DatagramPacket(enc, enc.size, dev)) } catch (_: IOException) { }
    }

    private suspend fun session() {
        DatagramSocket().session { sock ->
            sock.soTimeout = 500
            sock.send(DatagramPacket(byteArrayOf(0), 1, dev))
            val mac = queryMac(sock)
            key = mac.sumOf { it.u } and 0xFF
            log("MAC ${mac.toHex()} → key %02X".format(key))
            ctl = sock
            try {
                launch { drain(sock) }
                video()
            } finally {
                ctl = null
            }
        }
    }

    private suspend fun queryMac(sock: DatagramSocket): ByteArray {
        val pkt = DatagramPacket(ByteArray(1024), 1024)
        while (true) {
            coroutineContext.ensureActive()
            for (seq in 1..3) {
                val q = cc5aFrame(seq, 0x05, byteArrayOf(0x01))
                sock.send(DatagramPacket(q, q.size, dev))
            }
            val until = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < until) {
                try {
                    pkt.length = 1024
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    break
                }
                val d = pkt.data
                if (pkt.length >= 12 && d[0].u == 0xCC && d[1].u == 0x5A && d[3].u == 0x05 && d[4].u == 0x07) {
                    return d.copyOfRange(5, 11)
                }
            }
        }
    }

    private fun drain(sock: DatagramSocket) {
        val pkt = DatagramPacket(ByteArray(1024), 1024)
        while (!sock.isClosed) {
            try { pkt.length = 1024; sock.receive(pkt) } catch (_: SocketTimeoutException) { }
        }
    }

    private suspend fun video() {
        DatagramSocket().session { vs ->
            vs.soTimeout = 500
            val dst = InetSocketAddress(ip, VIDEO_PORT)
            delay(10)
            vs.send(DatagramPacket(START, START.size, dst))
            log("video requested")
            try {
                val re = UdpJpegReassembler(bk = true, key = key)
                val pkt = DatagramPacket(ByteArray(14720), 14720)
                val start = System.currentTimeMillis()
                while (true) {
                    coroutineContext.ensureActive()
                    var got = true
                    try { pkt.length = 14720; vs.receive(pkt) } catch (_: SocketTimeoutException) { got = false }
                    if (got) re.feed(pkt.data, pkt.length) { b, o, l -> frameArrived(); sink.onJpeg(b, o, l) }
                    if (System.currentTimeMillis() - maxOf(lastFrameAt, start) > 3000) throw IOException("no video for 3s")
                }
            } finally {
                try { vs.send(DatagramPacket(STOP, STOP.size, dst)) } catch (_: IOException) { }
            }
        }
    }

    companion object {
        const val VIDEO_PORT = 7070
        const val CTL_PORT = 7080
        val START = byteArrayOf(0x20, 0x36, 0x01)
        val STOP = byteArrayOf(0x20, 0x37)
    }
}

/**
 * XR872 boards, phone on 192.168.28.x. Plain UDP, no crypto. Local port 7080 ↔ device 7080 for drive
 * frames; local port 7070 receives video after sending `CC 5A 01 82 02 36 B7` to device :7080.
 */
class Xr872Driver(sink: VideoSink, logger: Logger, private val ip: String) : CarDriver(sink, logger) {
    override val name = "XR872"

    @Volatile private var ctl: DatagramSocket? = null
    private val dev by lazy { InetSocketAddress(ip, 7080) }

    override suspend fun run() = withContext(Dispatchers.IO) {
        coroutineScope {
            launch { retryForever("control") { controlSession() } }
            launch { retryForever("video", delayMs = 1500) { videoSession() } }
        }
        Unit
    }

    override fun sendControl(frame: ByteArray) {
        val s = ctl ?: return
        try { s.send(DatagramPacket(frame, frame.size, dev)) } catch (_: IOException) { }
    }

    private fun bound(port: Int) = DatagramSocket(null).apply {
        reuseAddress = true
        bind(InetSocketAddress(port))
    }

    private suspend fun controlSession() {
        bound(7080).session { sock ->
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
        bound(7070).session { vs ->
            vs.soTimeout = 500
            vs.send(DatagramPacket(START, START.size, dev))
            log("video requested")
            val devAddr = InetAddress.getByName(ip)
            try {
                val re = UdpJpegReassembler(bk = false)
                val pkt = DatagramPacket(ByteArray(14720), 14720)
                val start = System.currentTimeMillis()
                while (true) {
                    coroutineContext.ensureActive()
                    var got = true
                    try { pkt.length = 14720; vs.receive(pkt) } catch (_: SocketTimeoutException) { got = false }
                    if (got && pkt.address == devAddr) {
                        re.feed(pkt.data, pkt.length) { b, o, l -> frameArrived(); sink.onJpeg(b, o, l) }
                    }
                    if (System.currentTimeMillis() - maxOf(lastFrameAt, start) > 3000) throw IOException("no video for 3s")
                }
            } finally {
                try { vs.send(DatagramPacket(STOP, STOP.size, dev)) } catch (_: IOException) { }
            }
        }
    }

    companion object {
        val START = hex("CC5A01820236B7")
        val STOP = hex("CC5A01820237B6")
    }
}
