package app.rccar.proto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** AES "IT" envelope + 82-byte command header used by the Fullhan FHDEV_NET SDK. */
class FhCodec(key: String, private val user: String = FhDriver.USER, private val pass: String = FhDriver.PASS) {
    private val keySpec = SecretKeySpec(key.toByteArray(Charsets.US_ASCII).copyOf(16), "AES")

    fun message(proto: Int, cmd: Int, sub: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val m = ByteArray(82 + payload.size)
        m[0] = proto.toByte(); m[1] = 0x51; m[3] = cmd.toByte(); m[4] = sub.toByte()
        user.toByteArray(Charsets.US_ASCII).copyInto(m, 10, 0, minOf(32, user.length))
        pass.toByteArray(Charsets.US_ASCII).copyInto(m, 42, 0, minOf(32, pass.length))
        putLe16(m, 79, payload.size + 1)
        payload.copyInto(m, 82)
        return m
    }

    fun seal(plain: ByteArray): ByteArray {
        val padded = (plain.size + 15) / 16 * 16
        val c = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, keySpec) }
        val enc = c.doFinal(plain.copyOf(padded))
        val out = ByteArray(10 + padded)
        out[0] = 'I'.code.toByte(); out[1] = 'T'.code.toByte()
        putLe32(out, 2, padded + 4)
        putLe32(out, 6, plain.size)
        enc.copyInto(out, 10)
        return out
    }

    /** Reads one envelope and returns the decrypted message. */
    fun open(inp: DataInputStream): ByteArray {
        val h = ByteArray(6)
        inp.readFully(h)
        if (h[0] != 'I'.code.toByte() || h[1] != 'T'.code.toByte()) throw IOException("FH: bad envelope ${h.toHex()}")
        val l = le32(h, 2)
        if (l < 4 || l > 1 shl 20) throw IOException("FH: bad length $l")
        val body = ByteArray(l)
        inp.readFully(body)
        val plainLen = le32(body, 0)
        val encLen = (l - 4) / 16 * 16
        val c = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.DECRYPT_MODE, keySpec) }
        val dec = c.doFinal(body, 4, encLen)
        return dec.copyOf(minOf(plainLen, dec.size).coerceAtLeast(0))
    }

    companion object {
        fun ackPayload(m: ByteArray): ByteArray {
            if (m.size < 82) return ByteArray(0)
            val n = (le16(m, 79) - 1).coerceIn(0, m.size - 82)
            return m.copyOfRange(82, 82 + n)
        }
    }
}

/** One TCP connection speaking FH command messages. */
class FhConn(ip: String, port: Int, private val codec: FhCodec) : java.io.Closeable {
    val socket = Socket().apply { tcpNoDelay = true; connect(InetSocketAddress(ip, port), 3000); soTimeout = 5000 }
    val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 256 * 1024))
    private val out: OutputStream = socket.getOutputStream()

    fun send(proto: Int, cmd: Int, sub: Int, payload: ByteArray = ByteArray(0)) {
        val b = codec.seal(codec.message(proto, cmd, sub, payload))
        synchronized(out) { out.write(b); out.flush() }
    }

    /** Sends a request and waits for its ack (cmd, sub+1). Returns the ack payload. */
    @Synchronized
    fun call(proto: Int, cmd: Int, sub: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        send(proto, cmd, sub, payload)
        repeat(10) {
            val m = codec.open(input)
            if (m.size >= 82 && m[3].u == cmd && m[4].u == sub + 1) {
                val status = le32(m, 5)
                if (status != 0) throw IOException("FH: cmd $cmd/$sub failed, status $status")
                return FhCodec.ackPayload(m)
            }
        }
        throw IOException("FH: no ack for $cmd/$sub")
    }

    override fun close() = closeQuietly(socket)
}

/** Parses the raw stream socket: 44-byte header `00 00 01 type …`, u32 LE length at 16, then payload. */
class FhFrameReader(private val inp: InputStream) {
    private val din = if (inp is DataInputStream) inp else DataInputStream(inp)
    private val hdr = ByteArray(44)
    private var buf = ByteArray(512 * 1024)

    /** Calls [onVideo] for each video frame (type, payload). Returns only by throwing. */
    fun pump(onVideo: (type: Int, data: ByteArray, len: Int) -> Unit) {
        while (true) {
            // resync on 00 00 01 Ax
            var a = -1; var b = -1; var c = -1
            while (true) {
                val x = din.read()
                if (x < 0) throw IOException("FH stream closed")
                if (a == 0 && b == 0 && c == 1 && x in 0xA0..0xA5 && x != 0xA3) {
                    hdr[0] = 0; hdr[1] = 0; hdr[2] = 1; hdr[3] = x.toByte()
                    break
                }
                a = b; b = c; c = x
            }
            din.readFully(hdr, 4, 40)
            val len = le32(hdr, 16)
            if (len < 0 || len > 4_000_000) continue
            if (len > buf.size) buf = ByteArray(len)
            din.readFully(buf, 0, len)
            val type = hdr[3].u
            if (type in 0xA0..0xA2) onVideo(type, buf, len)
        }
    }
}

/**
 * FH (Fullhan) boards, phone on 172.16/17/19.x. Pure-Kotlin version of what libFHDEV_Net.so does:
 * TCP command socket A, notify socket B, heartbeat socket C, stream socket S, and a UDP serial port
 * for the drive frames. See docs/protocol/fh_xr872.md §1.3.
 */
class FhDriver(
    sink: VideoSink,
    logger: Logger,
    private val ip: String,
    private val port: Int,
    aesKey: String,
    private val encId: Int,
) : CarDriver(sink, logger) {
    override val name = "FH"
    private val codec = FhCodec(aesKey)

    @Volatile private var serial: DatagramSocket? = null
    @Volatile private var serialDest: InetSocketAddress? = null

    override suspend fun run() = withContext(Dispatchers.IO) {
        retryForever("session") { session() }
    }

    override fun sendControl(frame: ByteArray) {
        val s = serial ?: return
        val d = serialDest ?: return
        try { s.send(DatagramPacket(frame, frame.size, d)) } catch (_: IOException) { }
    }

    private suspend fun session() {
        FhConn(ip, port, codec).session { a ->
            val probe = a.call(0x00, 1, 1)
            val devType = if (probe.isEmpty()) 8 else probe[0].u
            val proto = when (devType) {
                8 -> 0x62; 7 -> 0x81; 9 -> 0x83; 10 -> 0x63; 11 -> 0x00
                1 -> throw IOException("FH device class 61 (older firmware) is not supported yet")
                else -> throw IOException("FH: unknown device type $devType")
            }
            log("logged in, device type $devType (proto %02X)".format(proto))
            FhConn(ip, port, codec).session { b ->
                FhConn(ip, port, codec).session { c ->
                    b.send(proto, 7, 1)
                    b.socket.soTimeout = 0
                    launch { val buf = ByteArray(4096); while (b.input.read(buf) >= 0) { } }
                    launch { heartbeat(c, proto) }
                    runCatching { a.call(proto, 3, 23) }
                    runCatching { a.call(proto, 3, 11) }
                    startSerial(a, proto)
                    try {
                        var attempt = 0
                        while (true) {
                            try {
                                video(a, proto, ++attempt)
                            } catch (e: IOException) {
                                log("video: ${e.message}")
                            }
                            delay(300)
                        }
                    } finally {
                        val s = serial
                        serial = null
                        closeQuietly(s)
                        runCatching { a.send(proto, 1, 3) } // logout
                    }
                }
            }
        }
    }

    private suspend fun heartbeat(c: FhConn, proto: Int) {
        c.socket.soTimeout = 2000
        var misses = 0
        while (true) {
            delay(5000)
            try {
                c.call(proto, 7, 3)
                misses = 0
            } catch (e: IOException) {
                if (++misses >= 4) throw IOException("FH heartbeat lost")
            }
        }
    }

    private fun startSerial(a: FhConn, proto: Int) {
        val cfg = ByteArray(20)
        putLe32(cfg, 0, 4800); putLe32(cfg, 4, 8); putLe32(cfg, 8, 1)
        runCatching { a.call(proto, 3, 37, cfg) }.onFailure { log("serial config: ${it.message}") }
        val udp = DatagramSocket()
        val req = ByteArray(8)
        putLe32(req, 0, 1); putLe16(req, 4, udp.localPort); putLe16(req, 6, 1)
        val resp = try {
            a.call(proto, 14, 15, req)
        } catch (e: IOException) {
            udp.close(); throw e
        }
        if (resp.size < 2) { udp.close(); throw IOException("FH: bad serial reply ${resp.toHex()}") }
        serialDest = InetSocketAddress(ip, le16(resp, 0))
        serial = udp
        log("serial up → udp:${le16(resp, 0)}")
        Thread { // drain replies from the car MCU
            val p = DatagramPacket(ByteArray(1024), 1024)
            while (!udp.isClosed) try { p.length = 1024; udp.receive(p) } catch (_: Exception) { }
        }.apply { isDaemon = true }.start()
    }

    private suspend fun video(a: FhConn, proto: Int, attempt: Int) {
        runCatching { a.call(proto, 2, 47, byteArrayOf(0, encId.toByte())) }
        FhConn(ip, port, codec).session { s ->
            val p = ByteArray(11)
            p[0] = encId.toByte(); p[1] = 1
            putLe32(p, 6, 40 + attempt % 100)
            p[10] = 1
            s.call(proto, 4, 1, p)
            s.socket.soTimeout = 0
            log("video stream started")
            launch { videoWatchdog() }
            FhFrameReader(s.input).pump { _, data, len ->
                frameArrived()
                sink.onH264(data, 0, len)
            }
        }
    }

    companion object {
        const val USER = "guanxukeji"
        const val PASS = "gxrdw60"
        const val DEFAULT_KEY = "1234567890123456"
    }
}

