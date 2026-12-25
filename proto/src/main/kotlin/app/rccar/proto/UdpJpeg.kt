package app.rccar.proto

import kotlinx.coroutines.CancellationException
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
 * Every non-final datagram is exactly 1472 bytes, so a fragment's position follows from its number and
 * datagrams may arrive in any order. BK additionally scrambles one byte per datagram with [key] and appends a
 * 5-byte trailer after the JPEG EOI. A frame is given up when the next one starts; [onPartial] then gets the
 * part before the first missing fragment.
 */
class UdpJpegReassembler(
    private val bk: Boolean,
    private val key: Int = 0,
    private val onPartial: ((ByteArray, Int, Int) -> Unit)? = null,
) {
    private val buf = ByteArray(256 * CHUNK)
    private val have = BooleanArray(256)
    private var count = 0
    private var highest = -1
    private var total = -1 // number of fragments, known once the final one arrives
    private var end = 0
    private var frameId = -1
    private var prevId = -1
    private var assembling = false
    private var late = false

    /** Frames that were seen but could not be completed. */
    var incomplete = 0L
        private set

    /** Datagrams known to be missing from those frames. */
    var missing = 0L
        private set

    /** Frames completed even though their datagrams arrived out of order. */
    var reordered = 0L
        private set

    fun feed(d: ByteArray, len: Int, out: (ByteArray, Int, Int) -> Unit) {
        if (len < 4) return
        val last = d[1].toInt() == 1
        if (len != CHUNK + 4 && !last) return
        val fid = d[0].u
        val pn = d[2].u
        val idx = (pn - 1) and 0xFF
        if (fid == prevId) return // straggler from a frame already given up
        if (fid != frameId) {
            abandon()
            prevId = frameId
            begin(fid)
        } else if (idx == 0 && (!assembling || (have[0] && highest > 0))) {
            abandon()
            begin(fid)
        } else if (!assembling) {
            return
        }
        val n = len - 4
        val at = idx * CHUNK
        if (have[idx] || at + n > buf.size) return
        if (bk) descramble(d, pn, len, key)
        System.arraycopy(d, 4, buf, at, n)
        have[idx] = true
        count++
        if (idx < highest) late = true else highest = idx
        if (last) {
            total = idx + 1
            end = at + n
        }
        if (total < 0 || count < total) return
        assembling = false
        val size = jpegSize(end)
        if (size < 0) {
            incomplete++
            return
        }
        if (late) reordered++
        out(buf, 0, size)
    }

    private fun begin(fid: Int) {
        frameId = fid
        have.fill(false)
        count = 0; highest = -1; total = -1; end = 0
        late = false
        assembling = true
    }

    private fun abandon() {
        if (!assembling) return
        assembling = false
        incomplete++
        missing += (if (total > 0) total else highest + 1) - count
        val cb = onPartial ?: return
        var intact = 0
        while (intact < 256 && have[intact]) intact++
        // Needs the headers plus some picture; if every fragment is here the frame was bad for another reason.
        if (intact < 2 || intact == total || buf[0].u != 0xFF || buf[1].u != 0xD8) return
        val size = intact * CHUNK
        if (size + 2 > buf.size) return
        buf[size] = 0xFF.toByte()
        buf[size + 1] = 0xD9.toByte()
        cb(buf, 0, size + 2)
    }

    /** Length of the JPEG in the first [n] bytes without trailing bytes, or -1 if it isn't a complete JPEG. */
    private fun jpegSize(n: Int): Int {
        if (n < 7 || buf[0].u != 0xFF || buf[1].u != 0xD8) return -1
        if (bk) return if (buf[n - 7].u == 0xFF && buf[n - 6].u == 0xD9) n - 5 else -1
        // XR872 frames end in FF D9; tolerate a few trailing bytes just in case.
        var e = n
        while (e >= 2 && n - e < 16) {
            if (buf[e - 2].u == 0xFF && buf[e - 1].u == 0xD9) return e
            e--
        }
        return -1
    }

    companion object {
        /** Picture bytes in every datagram but the last. */
        const val CHUNK = 1468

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
 * A video stall restarts only the video socket, so the car can still be driven meanwhile.
 */
class BkDriver(sink: VideoSink, logger: Logger, private val ip: String) : CarDriver(sink, logger) {
    override val name = "BK"
    override val countsIncomplete get() = true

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
                var failures = 0
                while (true) {
                    val before = framesReceived
                    try {
                        video()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IOException) {
                        log("video: ${e.message}; restarting video only")
                    }
                    failures = if (framesReceived == before) failures + 1 else 0
                    if (failures >= 4) throw IOException("video isn't coming back")
                    delay(2200)
                    requestMac(sock) // the original app asks again before every video start; drain() reads the reply
                }
            } finally {
                ctl = null
            }
        }
    }

    private suspend fun queryMac(sock: DatagramSocket): ByteArray {
        val pkt = DatagramPacket(ByteArray(1024), 1024)
        while (true) {
            coroutineContext.ensureActive()
            requestMac(sock)
            val until = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < until) {
                try {
                    pkt.length = 1024
                    sock.receive(pkt)
                } catch (_: SocketTimeoutException) {
                    break
                }
                parseMac(pkt)?.let { return it }
            }
        }
    }

    private fun requestMac(sock: DatagramSocket) {
        for (seq in 1..3) {
            val q = cc5aFrame(seq, 0x05, byteArrayOf(0x01))
            sock.send(DatagramPacket(q, q.size, dev))
        }
    }

    private fun parseMac(pkt: DatagramPacket): ByteArray? {
        val d = pkt.data
        val ok = pkt.length >= 12 && d[0].u == 0xCC && d[1].u == 0x5A && d[3].u == 0x05 && d[4].u == 0x07
        return if (ok) d.copyOfRange(5, 11) else null
    }

    private fun drain(sock: DatagramSocket) {
        val pkt = DatagramPacket(ByteArray(1024), 1024)
        while (!sock.isClosed) {
            try { pkt.length = 1024; sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
            parseMac(pkt)?.let { mac -> key = mac.sumOf { it.u } and 0xFF }
        }
    }

    private suspend fun video() {
        DatagramSocket().session { vs ->
            vs.soTimeout = 500
            // Each JPEG arrives as a burst of datagrams; leave room for several (the OS may cap this).
            vs.receiveBufferSize = 1 shl 20
            val dst = InetSocketAddress(ip, VIDEO_PORT)
            delay(10)
            vs.send(DatagramPacket(START, START.size, dst))
            log("video requested (receive buffer ${vs.receiveBufferSize / 1024} KB)")
            // The loop below never suspends, so it stays on this thread until the finally block.
            val thread = Thread.currentThread()
            val oldPriority = thread.priority
            thread.priority = Thread.MAX_PRIORITY
            try {
                val re = UdpJpegReassembler(bk = true, key = key) { b, o, l -> videoAlive(); sink.onPartialJpeg(b, o, l) }
                val incompleteBefore = framesIncomplete
                var complete = 0L
                var reportAt = System.currentTimeMillis() + REPORT_MS
                val pkt = DatagramPacket(ByteArray(14720), 14720)
                val start = System.currentTimeMillis()
                while (true) {
                    coroutineContext.ensureActive()
                    var got = true
                    try { pkt.length = 14720; vs.receive(pkt) } catch (_: SocketTimeoutException) { got = false }
                    if (got) {
                        re.feed(pkt.data, pkt.length) { b, o, l ->
                            if (complete++ == 0L) log(describeJpeg(b, l))
                            frameArrived()
                            sink.onJpeg(b, o, l)
                        }
                        framesIncomplete = incompleteBefore + re.incomplete
                    }
                    if (System.currentTimeMillis() >= reportAt) {
                        reportAt += REPORT_MS
                        log("frames: $complete complete (${re.reordered} out of order), ${re.incomplete} incomplete, ${re.missing} packets missing")
                    }
                    if (System.currentTimeMillis() - maxOf(lastFrameAt, start) > 3000) throw IOException("no video for 3s")
                }
            } finally {
                thread.priority = oldPriority
                try { vs.send(DatagramPacket(STOP, STOP.size, dst)) } catch (_: IOException) { }
            }
        }
    }

    companion object {
        const val VIDEO_PORT = 7070
        const val CTL_PORT = 7080
        private const val REPORT_MS = 15_000L

        /** Size and restart interval, for the log. Restart markers would allow repairing more of a frame. */
        fun describeJpeg(b: ByteArray, len: Int): String {
            var size = "?"
            var restart = 0
            var i = 2
            while (i + 9 < len && b[i].u == 0xFF) {
                val marker = b[i + 1].u
                if (marker == 0xDA) break
                if (marker in 0xC0..0xC2) size = "${be16(b, i + 7)}x${be16(b, i + 5)}"
                if (marker == 0xDD) restart = be16(b, i + 4)
                i += 2 + be16(b, i + 2)
            }
            return "first frame: $size, ${len / 1024} KB, restart interval $restart"
        }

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
