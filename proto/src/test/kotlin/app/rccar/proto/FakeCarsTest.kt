package app.rccar.proto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * End-to-end tests: each chip driver talks to a fake car on localhost that implements the device side
 * of the reverse-engineered protocol, and we check video arrives and drive frames reach the "car".
 */
class FakeCarsTest {
    private val lo = "127.0.0.1"

    class Sink : VideoSink {
        val h264 = CopyOnWriteArrayList<ByteArray>()
        val jpeg = CopyOnWriteArrayList<ByteArray>()
        override fun onH264(data: ByteArray, off: Int, len: Int) { h264 += data.copyOfRange(off, off + len) }
        override fun onJpeg(data: ByteArray, off: Int, len: Int) { jpeg += data.copyOfRange(off, off + len) }
    }

    private val log = Logger { println(it) }
    private val drive = WlFrame.build(50f, -25f, 0f, 1)

    /** Runs [driver], sending a drive frame every 70 ms, until [done] or timeout. */
    private fun drive(driver: CarDriver, timeoutMs: Long = 15_000, done: () -> Boolean) = runBlocking {
        val job = launch(Dispatchers.IO) { driver.run() }
        val ctl = launch(Dispatchers.IO) { while (true) { delay(70); driver.sendControl(drive) } }
        try {
            withTimeout(timeoutMs) { while (!done()) delay(50) }
        } finally {
            ctl.cancel(); job.cancel()
        }
    }

    private fun server(port: Int, host: String = lo, handler: (Socket) -> Unit): ServerSocket {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(host, port))
        thread(isDaemon = true) {
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: Exception) { break }
                thread(isDaemon = true) { try { handler(s) } catch (_: Exception) { } finally { closeQuietly(s) } }
            }
        }
        return ss
    }

    @Test fun anyka() {
        val controls = ConcurrentLinkedQueue<ByteArray>()
        var cmdSeen = false
        val jpeg = ProtocolTest.realJpeg(160, 120)
        val servers = listOf(
            server(8060) { s ->
                val d = DataInputStream(s.getInputStream()); val h = ByteArray(46); d.readFully(h)
                if (le32(h, 10) == 4) cmdSeen = true
                while (d.read() >= 0) { }
            },
            server(7060) { s ->
                val d = DataInputStream(s.getInputStream()); val h = ByteArray(46); d.readFully(h)
                assertEquals(2, le32(h, 10)); assertEquals(1, le32(h, 14))
                val out = s.getOutputStream()
                repeat(20) {
                    val payload = ByteArray(32 + jpeg.size); putLe32(payload, 0, 2); jpeg.copyInto(payload, 32)
                    val pkt = AnykaDriver.leweiCmd(0, 0, payload); pkt[10] = 1; pkt[11] = 1; pkt[12] = 0; pkt[13] = 0
                    out.write(pkt); out.flush(); Thread.sleep(30)
                }
                while (d.read() >= 0) { }
            },
            server(50000) { s ->
                val d = DataInputStream(s.getInputStream())
                while (true) {
                    val b = d.readUnsignedByte()
                    if (b == 0x66) { val f = ByteArray(8); f[0] = 0x66; d.readFully(f, 1, 7); controls += f }
                }
            },
        )
        val sink = Sink()
        try {
            drive(AnykaDriver(sink, log, lo, ip213 = false)) { sink.jpeg.size >= 5 && controls.size >= 3 }
        } finally { servers.forEach { closeQuietly(it) } }
        assertTrue(cmdSeen)
        assertTrue(sink.jpeg[0].contentEquals(jpeg))
        assertEquals(drive.toHex(), controls.peek().toHex())
    }

    @Test fun bk() {
        val mac = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a.toByte(), 0xbc.toByte())
        val key = 0x6A
        val controls = ConcurrentLinkedQueue<ByteArray>()
        val jpeg = ProtocolTest.realJpeg(320, 240)
        val ctl = DatagramSocket(InetSocketAddress(lo, 7080))
        val vid = DatagramSocket(InetSocketAddress(lo, 7070))
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(2048), 2048)
            while (!ctl.isClosed) try {
                p.length = 2048; ctl.receive(p)
                val d = p.data.copyOf(p.length)
                if (d.size == 7 && d[0].u == 0xCC && d[3].u == 0x05) {
                    val r = byteArrayOf(0xCC.toByte(), 0x5A, d[2], 0x05, 0x07) + mac + byteArrayOf(0)
                    ctl.send(DatagramPacket(r, r.size, p.socketAddress))
                } else if (d.size == 8) controls += ByteArray(8) { (d[it].toInt() xor key).toByte() }
            } catch (_: Exception) { }
        }
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(64), 64)
            try {
                vid.receive(p)
                assertEquals("20 36 01", p.data.toHex(p.length))
                val to = p.socketAddress
                for (f in 1..30) {
                    ProtocolTest.fragment(jpeg + ByteArray(5), f) { pkt, pn -> UdpJpegReassembler.descramble(pkt, pn, pkt.size, key) }
                        .forEach { vid.send(DatagramPacket(it, it.size, to)) }
                    Thread.sleep(30)
                }
            } catch (_: Exception) { }
        }
        val sink = Sink()
        try {
            drive(BkDriver(sink, log, lo)) { sink.jpeg.size >= 5 && controls.size >= 3 }
        } finally { ctl.close(); vid.close() }
        assertTrue(sink.jpeg[0].contentEquals(jpeg))
        assertEquals(drive.toHex(), controls.peek().toHex())
    }

    @Test fun bkKeepsDrivingWhileVideoRestarts() {
        val mac = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9a.toByte(), 0xbc.toByte())
        val key = 0x6A
        val controlTimes = CopyOnWriteArrayList<Long>()
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val jpeg = ProtocolTest.realJpeg(320, 240)
        val ctl = DatagramSocket(InetSocketAddress(lo, 7080))
        val vid = DatagramSocket(InetSocketAddress(lo, 7070))
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(2048), 2048)
            while (!ctl.isClosed) try {
                p.length = 2048; ctl.receive(p)
                if (p.length == 7) {
                    val r = byteArrayOf(0xCC.toByte(), 0x5A, p.data[2], 0x05, 0x07) + mac + byteArrayOf(0)
                    ctl.send(DatagramPacket(r, r.size, p.socketAddress))
                } else if (p.length == 8) controlTimes += System.nanoTime() / 1_000_000
            } catch (_: Exception) { }
        }
        thread(isDaemon = true) {
            // Every start request gets three frames, then the video stalls.
            val p = DatagramPacket(ByteArray(64), 64)
            while (!vid.isClosed) try {
                p.length = 64; vid.receive(p)
                if (p.length != 3) continue
                starts.incrementAndGet()
                for (f in 1..3) {
                    ProtocolTest.fragment(jpeg + ByteArray(5), f) { pkt, pn -> UdpJpegReassembler.descramble(pkt, pn, pkt.size, key) }
                        .forEach { vid.send(DatagramPacket(it, it.size, p.socketAddress)) }
                }
            } catch (_: Exception) { }
        }
        val sink = Sink()
        try {
            drive(BkDriver(sink, log, lo), timeoutMs = 20_000) { starts.get() >= 2 && sink.jpeg.size >= 4 }
        } finally { ctl.close(); vid.close() }
        val longestGap = controlTimes.zipWithNext { a, b -> b - a }.max()
        assertTrue("no control for $longestGap ms", longestGap < 1000)
    }

    @Test fun fh() {
        val codec = FhCodec(ChipDetector.FH_KEY)
        val controls = ConcurrentLinkedQueue<ByteArray>()
        val serialUdp = DatagramSocket(InetSocketAddress(lo, 0))
        var heartbeats = 0
        fun reply(s: Socket, req: ByteArray, payload: ByteArray = ByteArray(0)) {
            val m = codec.message(req[0].u, req[3].u, req[4].u + 1, payload)
            s.getOutputStream().write(codec.seal(m)); s.getOutputStream().flush()
        }
        val nal = byteArrayOf(0, 0, 0, 1, 0x67, 1, 0, 0, 0, 1, 0x68, 2, 0, 0, 0, 1, 0x65) + ByteArray(500) { it.toByte() }
        val srv = server(8888) { s ->
            val d = DataInputStream(s.getInputStream())
            while (true) {
                val m = codec.open(d)
                assertEquals("guanxukeji", String(m, 10, 10))
                when (m[3].u to m[4].u) {
                    1 to 1 -> reply(s, m, byteArrayOf(8))
                    7 to 1 -> {}
                    7 to 3 -> { heartbeats++; reply(s, m) }
                    14 to 15 -> {
                        val p = FhCodec.ackPayload(m)
                        val r = ByteArray(2); putLe16(r, 0, serialUdp.localPort); reply(s, m, r)
                        assertEquals(1, le32(p, 0))
                    }
                    4 to 1 -> {
                        reply(s, m)
                        val out = s.getOutputStream()
                        repeat(30) { n ->
                            val h = ByteArray(44); h[2] = 1; h[3] = (if (n == 0) 0xA1 else 0xA0).toByte(); putLe32(h, 16, nal.size)
                            out.write(h); out.write(nal); out.flush(); Thread.sleep(30)
                        }
                    }
                    else -> reply(s, m)
                }
            }
        }
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(64), 64)
            while (!serialUdp.isClosed) try { p.length = 64; serialUdp.receive(p); controls += p.data.copyOf(p.length) } catch (_: Exception) { }
        }
        val sink = Sink()
        try {
            drive(FhDriver(sink, log, lo, 8888, ChipDetector.FH_KEY, 1)) { sink.h264.size >= 5 && controls.size >= 3 }
        } finally { closeQuietly(srv); serialUdp.close() }
        assertTrue(sink.h264[0].contentEquals(nal))
        assertEquals(drive.toHex(), controls.peek().toHex())
    }

    /** Fake RTSP server: answers DESCRIBE/SETUP/PLAY, then streams via [stream]. */
    private fun rtspServer(port: Int, sdp: String, host: String = lo, onSetup: (transport: String) -> String, stream: (Socket, String) -> Unit) = server(port, host) { s ->
        val r = BufferedReader(InputStreamReader(s.getInputStream()))
        val out = s.getOutputStream()
        var transport = ""
        while (true) {
            val req = r.readLine() ?: break
            val h = HashMap<String, String>()
            while (true) { val l = r.readLine() ?: return@server; if (l.isEmpty()) break; h[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
            val method = req.substringBefore(' ')
            val cseq = h["cseq"]
            val extra = when (method) {
                "DESCRIBE" -> "Content-Base: ${req.split(' ')[1]}\r\nContent-Type: application/sdp\r\nContent-Length: ${sdp.length}\r\n"
                "SETUP" -> { transport = onSetup(h["transport"]!!); "Transport: $transport\r\nSession: 1234;timeout=60\r\n" }
                else -> ""
            }
            out.write("RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n$extra\r\n${if (method == "DESCRIBE") sdp else ""}".toByteArray()); out.flush()
            if (method == "PLAY") thread(isDaemon = true) { try { stream(s, h["transport"] ?: transport) } catch (_: Exception) { } }
        }
    }

    @Test fun w8028() {
        val car = "127.0.0.2"
        val controls = ConcurrentLinkedQueue<ByteArray>()
        val cmdJson = StringBuffer()
        var jpgBeats = 0
        val servers = listOf(
            server(6699, car) { s -> val b = ByteArray(4096); while (true) { val n = s.getInputStream().read(b); if (n < 0) break; cmdJson.append(String(b, 0, n)) } },
            server(40000, car) { s -> while (s.getInputStream().read() >= 0) jpgBeats++ },
        )
        val udp = DatagramSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName(car), 7080)) }
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(64), 64)
            while (!udp.isClosed) try { p.length = 64; udp.receive(p); if (p.length == 8) controls += p.data.copyOf(8) } catch (_: Exception) { }
        }
        val idr = byteArrayOf(0x65) + ByteArray(3000) { (it * 7).toByte() }
        val sdp = "v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=fmtp:96 packetization-mode=1;sprop-parameter-sets=Z0IAHw==,aM48gA==\r\na=control:track1\r\n"
        val rtsp = rtspServer(8554, sdp, car, { it }) { s, tr ->
            assertTrue(tr.contains("RTP/AVP/TCP"))
            val out = s.getOutputStream()
            var seq = 0
            fun send(payload: ByteArray) {
                val rtp = byteArrayOf(0x80.toByte(), 96, (seq shr 8).toByte(), (seq++).toByte()) + ByteArray(8) + payload
                synchronized(out) { out.write(byteArrayOf('$'.code.toByte(), 0, (rtp.size shr 8).toByte(), rtp.size.toByte())); out.write(rtp); out.flush() }
            }
            repeat(60) {
                var off = 1
                while (off < idr.size) {
                    val n = minOf(1000, idr.size - off)
                    val fuh = (if (off == 1) 0x80 else 0) or (if (off + n == idr.size) 0x40 else 0) or 5
                    send(byteArrayOf(0x7C, fuh.toByte()) + idr.copyOfRange(off, off + n)); off += n
                }
                Thread.sleep(30)
            }
        }
        val sink = Sink()
        try {
            drive(W8028Driver(sink, log, car, rtspPort = 8554)) {
                sink.h264.size >= 7 && controls.size >= 3 && cmdJson.contains("\"CMD\":0") && jpgBeats >= 1
            }
        } finally { servers.forEach { closeQuietly(it) }; closeQuietly(rtsp); udp.close() }
        assertEquals("00 00 00 01 67 42 00 1F", sink.h264[0].toHex()) // SPS from the SDP comes first
        assertTrue(sink.h264.any { it.contentEquals(byteArrayOf(0, 0, 0, 1) + idr) })
        assertTrue(cmdJson.startsWith("{\"CMD\":29,\"PARAM\":{\"YEAR\":"))
        assertEquals(drive.toHex(), controls.peek().toHex())
    }

    @Test fun jr() {
        val key = 0x6A
        val controls = ConcurrentLinkedQueue<ByteArray>()
        val srvRtp = DatagramSocket(InetSocketAddress(lo, 0))
        val srvRtcp = DatagramSocket(InetSocketAddress(lo, srvRtp.localPort + 1))
        val cmd = DatagramSocket(InetSocketAddress(lo, 7777))
        val jpeg = ProtocolTest.realJpeg(320, 240)
        val parts = ProtocolTest.splitJpeg(jpeg)
        thread(isDaemon = true) {
            val p = DatagramPacket(ByteArray(64), 64)
            while (!srvRtcp.isClosed) try {
                p.length = 64; srvRtcp.receive(p)
                if (p.length == 8) controls += ByteArray(8) { (p.data[it].toInt() xor key).toByte() }
            } catch (_: Exception) { }
        }
        val sdp = "v=0\r\nm=video 0 RTP/AVP 26\r\na=control:track0\r\n"
        val rtsp = rtspServer(7070, sdp, lo, { tr -> "$tr;server_port=${srvRtp.localPort}-${srvRtp.localPort + 1}" }) { _, tr ->
            val clientPort = Regex("client_port=(\\d+)").find(tr)!!.groupValues[1].toInt()
            val dst = InetSocketAddress(lo, clientPort)
            var seq = 0
            repeat(30) {
                var off = 0
                val scan = parts.scan
                while (off < scan.size) {
                    val n = minOf(1000, scan.size - off)
                    val b = java.io.ByteArrayOutputStream()
                    b.write(byteArrayOf(0x80.toByte(), (26 or if (off + n == scan.size) 0x80 else 0).toByte(), (seq shr 8).toByte(), (seq++).toByte()))
                    b.write(ByteArray(8))
                    b.write(byteArrayOf(0, (off shr 16).toByte(), (off shr 8).toByte(), off.toByte(), 1, 255.toByte(), 40, 30))
                    if (off == 0) { b.write(byteArrayOf(0, 0, 0, 128.toByte())); b.write(parts.qtables) }
                    b.write(scan, off, n)
                    val d = b.toByteArray()
                    srvRtp.send(DatagramPacket(d, d.size, dst))
                    off += n
                }
                Thread.sleep(30)
            }
        }
        val sink = Sink()
        try {
            drive(JrDriver(sink, log, lo, key)) { sink.jpeg.size >= 5 && controls.size >= 3 }
        } finally { closeQuietly(rtsp); srvRtp.close(); srvRtcp.close(); cmd.close() }
        val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(sink.jpeg[0]))
        assertEquals(320, img.width)
        assertEquals(drive.toHex(), controls.peek().toHex())
    }
}
