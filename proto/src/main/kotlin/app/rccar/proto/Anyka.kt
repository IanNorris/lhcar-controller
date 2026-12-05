package app.rccar.proto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Anyka boards ("lewei_cmd" protocol). Phone on 192.168.0.x (standard) or 192.168.10.x (IP213).
 * Video TCP 7060, command TCP 8060 (standard only), drive frames TCP 50000.
 * See docs/protocol/anyka_bk.md.
 */
class AnykaDriver(sink: VideoSink, logger: Logger, private val ip: String, private val ip213: Boolean) :
    CarDriver(sink, logger) {
    override val name = if (ip213) "Anyka-IP213" else "Anyka"

    @Volatile private var cmdUp = false
    @Volatile private var rxOut: OutputStream? = null

    override suspend fun run() = withContext(Dispatchers.IO) {
        coroutineScope {
            if (!ip213) launch { retryForever("cmd") { cmdSession() } }
            launch { retryForever("control") { rxtxSession() } }
            launch { retryForever("video") { videoSession() } }
        }
        Unit
    }

    override fun sendControl(frame: ByteArray) {
        val out = rxOut ?: return
        try {
            synchronized(out) { out.write(frame); out.flush() }
        } catch (_: IOException) {
        }
    }

    private fun connect(port: Int): Socket {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(ip, port), 5000)
        return s
    }

    private suspend fun cmdSession() {
        connect(CMD_PORT).session { sock ->
            val out = sock.getOutputStream()
            val time = ByteArray(8).also { putLe32(it, 0, (System.currentTimeMillis() / 1000).toInt()) }
            out.write(leweiCmd(CMD_SET_TIME, 0, time)); out.flush()
            cmdUp = true
            log("command channel up")
            try {
                launch { pingLoop(out) }
                val inp = sock.getInputStream()
                val buf = ByteArray(2048)
                while (inp.read(buf) >= 0) { /* drain replies */ }
            } finally {
                cmdUp = false
            }
        }
    }

    private suspend fun rxtxSession() {
        connect(RXTX_PORT).session { sock ->
            val out = sock.getOutputStream()
            rxOut = out
            log("control channel up")
            try {
                launch {
                    val hb = byteArrayOf(0)
                    while (true) {
                        delay(1000)
                        synchronized(out) { out.write(hb); out.flush() }
                    }
                }
                val inp = sock.getInputStream()
                val buf = ByteArray(1024)
                while (inp.read(buf) >= 0) { /* battery etc. not needed */ }
            } finally {
                rxOut = null
            }
        }
    }

    private suspend fun videoSession() {
        if (!ip213) {
            // The original app never starts video before the command channel is up; wait a bit for it.
            val t0 = System.currentTimeMillis()
            while (!cmdUp && System.currentTimeMillis() - t0 < 3000) delay(50)
        }
        connect(VIDEO_PORT).session { sock ->
            val out = sock.getOutputStream()
            out.write(if (ip213) leweiCmd(0x33, 0) else leweiCmd(CMD_START_VIDEO, 1)); out.flush()
            log("video requested")
            launch { pingLoop(out) }
            launch { videoWatchdog() }
            val parser = AnykaStreamParser { jpeg, data, off, len ->
                frameArrived()
                if (jpeg) sink.onJpeg(data, off, len) else sink.onH264(data, off, len)
            }
            val inp = sock.getInputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = inp.read(buf)
                if (n < 0) break
                parser.feed(buf, 0, n)
            }
        }
    }

    private suspend fun pingLoop(out: OutputStream) {
        while (true) {
            delay(1000)
            synchronized(out) { out.write(PING); out.flush() }
        }
    }

    companion object {
        const val VIDEO_PORT = 7060
        const val CMD_PORT = 8060
        const val RXTX_PORT = 50000
        const val CMD_PING = 1
        const val CMD_START_VIDEO = 2
        const val CMD_SET_TIME = 4
        val MAGIC = "lewei_cmd\u0000".toByteArray(Charsets.US_ASCII)
        val PING = leweiCmd(CMD_PING, 0)

        fun leweiCmd(cmd: Int, param: Int, payload: ByteArray = ByteArray(0)): ByteArray {
            val b = ByteArray(46 + payload.size)
            MAGIC.copyInto(b)
            putLe32(b, 10, cmd)
            putLe32(b, 14, param)
            putLe32(b, 22, payload.size)
            payload.copyInto(b, 46)
            return b
        }
    }
}

/** Splits the TCP 7060 byte stream into lewei_cmd packets and hands out video frames. */
class AnykaStreamParser(private val onFrame: (isJpeg: Boolean, data: ByteArray, off: Int, len: Int) -> Unit) {
    private var buf = ByteArray(1 shl 20)
    private var size = 0

    fun feed(src: ByteArray, off: Int, len: Int) {
        if (size + len > buf.size) {
            if (size + len > MAX_BUF) size = 0 // garbage; resync
            else buf = buf.copyOf(maxOf(buf.size * 2, size + len))
        }
        System.arraycopy(src, off, buf, size, len)
        size += len
        process()
    }

    private fun process() {
        var pos = 0
        while (true) {
            val m = indexOfMagic(pos)
            if (m < 0) {
                pos = maxOf(pos, size - (MAGIC.size - 1))
                break
            }
            pos = m
            if (size - pos < HEADER) break
            val l = le32(buf, pos + 22)
            if (l < 0 || l > MAX_PAYLOAD) {
                pos++
                continue
            }
            if (size - pos < HEADER + l) break
            handle(pos, l)
            pos += HEADER + l
        }
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, size - pos)
            size -= pos
        }
    }

    private fun handle(pos: Int, l: Int) {
        val type = buf[pos + 10].toInt()
        val sub = buf[pos + 11].toInt()
        if ((type == 1 || type == 3) && sub == 1 && l > 32) {
            val p = pos + HEADER
            val isJpeg = le32(buf, p) == 2
            val n = l - 32
            if (le32(buf, pos + 26) == 1) descramble(buf, p, n)
            onFrame(isJpeg, buf, p + 32, n)
        }
    }

    private fun indexOfMagic(from: Int): Int {
        var i = from
        val last = size - MAGIC.size
        outer@ while (i <= last) {
            for (j in MAGIC.indices) if (buf[i + j] != MAGIC[j]) { i++; continue@outer }
            return i
        }
        return -1
    }

    companion object {
        const val HEADER = 46
        const val MAX_PAYLOAD = 2_000_000
        const val MAX_BUF = 8 shl 20
        private val MAGIC = AnykaDriver.MAGIC

        /** Inverts the one byte the firmware flips (device type 1). [p] = payload start, [n] = frame length. */
        fun descramble(b: ByteArray, p: Int, n: Int) {
            val k = le32(b, p + 8)
            val idx = if (n % 2 == 1) (((k xor n) + n) xor n) % n else ((((k xor n) + n) + 1) xor n) % n
            val at = 32 + idx
            if (at in 0 until 32 + n) b[p + at] = b[p + at].toInt().inv().toByte()
        }
    }
}
