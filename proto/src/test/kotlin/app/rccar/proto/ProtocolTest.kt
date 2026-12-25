package app.rccar.proto

import app.rccar.proto.rtsp.H264Depacketizer
import app.rccar.proto.rtsp.JpegDepacketizer
import app.rccar.proto.rtsp.RtpPacket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.random.Random

class ProtocolTest {

    @Test fun wlFrameMatchesOriginalEncoding() {
        assertEquals("66 80 80 80 00 00 80 99", WlFrame.build(0f, 0f).toHex())
        // full right, full forward, fast: 0xFF each, xor = FF^FF^80^01
        assertEquals("66 FF FF 80 01 00 81 99", WlFrame.build(100f, 100f, 0f, 1).toHex())
        assertEquals("66 00 00 80 00 00 80 99", WlFrame.build(-100f, -100f).toHex())
        // 50% → 0.5*128+128 = 192 = C0
        assertEquals(0xC0.toByte(), WlFrame.axis(50f))
    }

    @Test fun chipDetection() {
        assertEquals(Chip.ANYKA, ChipDetector.fromLocalIp("192.168.0.100")!!.chip)
        assertEquals(Chip.ANYKA_IP213, ChipDetector.fromLocalIp("192.168.10.2")!!.chip)
        assertEquals(Chip.JR, ChipDetector.fromLocalIp("192.168.1.33")!!.chip)
        assertEquals(Chip.W8028, ChipDetector.fromLocalIp("192.168.210.5")!!.chip)
        assertEquals(Chip.BK, ChipDetector.fromLocalIp("192.168.18.9")!!.chip)
        assertEquals(Chip.XR872, ChipDetector.fromLocalIp("192.168.28.9")!!.chip)
        assertEquals(8866, ChipDetector.fromLocalIp("172.19.10.100")!!.port)
        assertEquals(null, ChipDetector.fromLocalIp("172.16.10.100")!!.aesKey)
        assertEquals(null, ChipDetector.fromLocalIp("10.0.0.5"))
        assertEquals(0x6A, ChipDetector.macKey("12:34:56:78:9a:bc"))
        assertEquals(0xFF, ChipDetector.macKey("02:00:00:00:00:00"))
    }

    @Test fun cc5aFramesMatchSpec() {
        assertEquals("CC 5A 01 05 02 01 07", cc5aFrame(1, 0x05, byteArrayOf(1)).toHex())
        assertEquals("CC 5A 02 05 02 01 04", cc5aFrame(2, 0x05, byteArrayOf(1)).toHex())
        assertEquals("CC 5A 01 82 02 36 B7", cc5aFrame(1, 0x82, byteArrayOf(0x36)).toHex())
    }

    @Test fun anykaParserHandlesSplitsGarbageAndScrambling() {
        val frames = (1..5).map { i -> Random(i).nextBytes(1000 + i * 77) }
        val stream = ByteArrayOutputStream()
        stream.write(byteArrayOf(1, 2, 3, 'l'.code.toByte(), 'e'.code.toByte())) // garbage incl. partial magic
        frames.forEachIndexed { i, f ->
            val payload = ByteArray(32 + f.size)
            putLe32(payload, 0, if (i % 2 == 0) 2 else 1) // codec
            putLe32(payload, 8, 123457 * (i + 1))         // scramble key
            f.copyInto(payload, 32)
            val scrambled = i == 3
            if (scrambled) AnykaStreamParser.descramble(payload, 0, f.size) // self-inverse
            val pkt = AnykaDriver.leweiCmd(0, 0, payload)
            pkt[10] = 1; pkt[11] = 1; pkt[12] = 0; pkt[13] = 0
            if (scrambled) putLe32(pkt, 26, 1)
            stream.write(pkt)
            stream.write(AnykaDriver.leweiCmd(1, 0)) // ping reply between frames
        }
        val all = stream.toByteArray()
        val got = ArrayList<Pair<Boolean, ByteArray>>()
        val p = AnykaStreamParser { jpeg, d, o, l -> got += jpeg to d.copyOfRange(o, o + l) }
        var i = 0
        val rnd = Random(7)
        while (i < all.size) { val n = minOf(all.size - i, 1 + rnd.nextInt(700)); p.feed(all, i, n); i += n }
        assertEquals(5, got.size)
        frames.forEachIndexed { k, f ->
            assertEquals(k % 2 == 0, got[k].first)
            assertArrayEquals("frame $k", f, got[k].second)
        }
    }

    @Test fun bkReassemblyUndoesScramblingAndTrailer() {
        val jpeg = realJpeg(320, 240)
        val key = 0x6A
        val withTrailer = jpeg + byteArrayOf(1, 2, 3, 4, 5)
        val packets = fragment(withTrailer, frameId = 9) { pkt, pn -> UdpJpegReassembler.descramble(pkt, pn, pkt.size, key) }
        val re = UdpJpegReassembler(bk = true, key = key)
        var out: ByteArray? = null
        packets.forEach { re.feed(it, it.size) { b, o, l -> out = b.copyOfRange(o, o + l) } }
        assertArrayEquals(jpeg, out)
        assertNotNull(ImageIO.read(ByteArrayInputStream(out)))
    }

    @Test fun xrReassemblyDropsIncompleteFrames() {
        val jpeg = realJpeg(640, 480)
        val packets = fragment(jpeg, frameId = 1)
        val re = UdpJpegReassembler(bk = false)
        val outs = ArrayList<ByteArray>()
        // frame with a missing middle packet must be dropped, the next intact frame delivered
        packets.filterIndexed { i, _ -> i != 1 }.forEach { re.feed(it, it.size) { b, o, l -> outs += b.copyOfRange(o, o + l) } }
        fragment(jpeg, frameId = 2).forEach { re.feed(it, it.size) { b, o, l -> outs += b.copyOfRange(o, o + l) } }
        assertEquals(1, outs.size)
        assertArrayEquals(jpeg, outs[0])
        assertEquals(1L, re.incomplete)
    }

    @Test fun reassemblyCountsEachLostFrameOnce() {
        val jpeg = realJpeg(640, 480)
        fun frame(id: Int) = fragment(jpeg, frameId = id)
        assertTrue(frame(1).size >= 4)
        val re = UdpJpegReassembler(bk = false)
        var good = 0
        fun play(pkts: List<ByteArray>) = pkts.forEach { re.feed(it, it.size) { _, _, _ -> good++ } }
        play(frame(1).drop(1)) // first packet lost
        play(frame(2).dropLast(1)) // last packet lost
        play(frame(3).filterIndexed { i, _ -> i != 1 }) // middle packet lost
        play(frame(4).flatMap { listOf(it, it) }) // every packet duplicated: still fine
        play(frame(5))
        assertEquals(2, good)
        assertEquals(3L, re.incomplete)
    }

    @Test fun reassemblyAcceptsOutOfOrderPackets() {
        val jpeg = realJpeg(640, 480)
        val re = UdpJpegReassembler(bk = false)
        val outs = ArrayList<ByteArray>()
        fun play(pkts: List<ByteArray>) = pkts.forEach { re.feed(it, it.size) { b, o, l -> outs += b.copyOfRange(o, o + l) } }
        play(fragment(jpeg, frameId = 1))
        play(fragment(jpeg, frameId = 2).reversed())
        assertEquals(2, outs.size)
        assertArrayEquals(jpeg, outs[1])
        assertEquals(1L, re.reordered)
        assertEquals(0L, re.incomplete)
    }

    @Test fun reassemblyHandsOutTheIntactStartOfABrokenFrame() {
        val jpeg = realJpeg(640, 480)
        val partials = ArrayList<ByteArray>()
        val re = UdpJpegReassembler(bk = false) { b, o, l -> partials += b.copyOfRange(o, o + l) }
        var good = 0
        fun play(pkts: List<ByteArray>) = pkts.forEach { re.feed(it, it.size) { _, _, _ -> good++ } }
        val broken = fragment(jpeg, frameId = 1)
        val next = fragment(jpeg, frameId = 2)
        play(broken.filterIndexed { i, _ -> i != 2 })
        play(next.take(1))
        play(listOf(broken[2])) // turns up too late: must not disturb the new frame
        play(next.drop(1))
        assertEquals(1, good)
        assertEquals(1L, re.missing)
        assertEquals(1, partials.size)
        val intact = 2 * UdpJpegReassembler.CHUNK
        assertArrayEquals(jpeg.copyOf(intact) + byteArrayOf(0xFF.toByte(), 0xD9.toByte()), partials[0])
    }

    @Test fun rfc2435DepacketizerRebuildsDecodableJpeg() {
        val src = realJpeg(320, 240)
        val parts = splitJpeg(src)
        // RFC 2435 type 1 (4:2:0), Q=255 with in-band tables, 3 fragments
        val scan = parts.scan
        val rtp = ArrayList<ByteArray>()
        var off = 0
        var seq = 100
        while (off < scan.size) {
            val n = minOf(1000, scan.size - off)
            val hdr = ByteArrayOutputStream()
            hdr.write(byteArrayOf(0x80.toByte(), (26 or if (off + n == scan.size) 0x80 else 0).toByte(), (seq shr 8).toByte(), seq.toByte()))
            hdr.write(ByteArray(8))
            hdr.write(byteArrayOf(0, (off shr 16).toByte(), (off shr 8).toByte(), off.toByte(), 1, 255.toByte(), (320 / 8).toByte(), (240 / 8).toByte()))
            if (off == 0) {
                hdr.write(byteArrayOf(0, 0, 0, 128.toByte()))
                hdr.write(parts.qtables)
            }
            hdr.write(scan, off, n)
            rtp += hdr.toByteArray()
            off += n; seq++
        }
        var out: ByteArray? = null
        val dep = JpegDepacketizer(0, 0) { b, o, l -> out = b.copyOfRange(o, o + l) }
        rtp.forEach { dep.onRtp(RtpPacket.parse(it, it.size)!!) }
        val rebuilt = ImageIO.read(ByteArrayInputStream(out))
        val orig = ImageIO.read(ByteArrayInputStream(src))
        assertNotNull(rebuilt)
        assertEquals(orig.width, rebuilt.width)
        for (y in 0 until orig.height step 17) for (x in 0 until orig.width step 13) assertEquals(orig.getRGB(x, y), rebuilt.getRGB(x, y))
        // header layout identical to live555's (623 bytes before scan data, no DRI)
        assertEquals("FF DA", out!!.copyOfRange(609, 611).toHex()) // SOS marker at 609..610
    }

    @Test fun jrFixInsertsDriBeforeSof() {
        val jpeg = realJpeg(640, 480)
        val buf = jpeg.copyOf(jpeg.size + 700)
        val n = JrJpegFix().process(buf, jpeg.size)
        assertEquals(jpeg.size + 6, n)
        val sof = (0 until n - 1).first { buf[it].u == 0xFF && buf[it + 1].u == 0xC0 }
        assertEquals("FF DD 00 04 00 0A", buf.copyOfRange(sof - 6, sof).toHex()) // 640/64 = 10
        assertEquals(611, JrJpegFix.HEAD_TABLE.size)
    }

    @Test fun h264FuaReassembly() {
        val nal = byteArrayOf(0x65) + Random(3).nextBytes(3000)
        val out = ArrayList<ByteArray>()
        val dep = H264Depacketizer { b, o, l -> out += b.copyOfRange(o, o + l) }
        var seq = 1
        fun rtp(payload: ByteArray) = (byteArrayOf(0x80.toByte(), 96, 0, (seq++).toByte()) + ByteArray(8) + payload).let { RtpPacket.parse(it, it.size)!! }
        // STAP-A with SPS + PPS
        dep.onRtp(rtp(byteArrayOf(24, 0, 3, 0x67, 1, 2, 0, 2, 0x68, 9)))
        var off = 1
        while (off < nal.size) {
            val n = minOf(1200, nal.size - off)
            val fuh = (if (off == 1) 0x80 else 0) or (if (off + n == nal.size) 0x40 else 0) or 5
            dep.onRtp(rtp(byteArrayOf(0x7C, fuh.toByte()) + nal.copyOfRange(off, off + n)))
            off += n
        }
        assertEquals(3, out.size)
        assertEquals("00 00 00 01 67 01 02", out[0].toHex())
        assertArrayEquals(byteArrayOf(0, 0, 0, 1) + nal, out[2])
    }

    @Test fun fhEnvelopeRoundTripAndLayout() {
        val codec = FhCodec("guanxukj@fh8620.")
        val msg = codec.message(0x62, 14, 15, byteArrayOf(1, 0, 0, 0, 0x34, 0x12, 1, 0))
        assertEquals(90, msg.size)
        assertEquals(0x51, msg[1].u); assertEquals(14, msg[3].u); assertEquals(15, msg[4].u)
        assertEquals("guanxukeji", String(msg, 10, 10)); assertEquals("gxrdw60", String(msg, 42, 7))
        assertEquals(9, le16(msg, 79))
        val wire = codec.seal(msg)
        assertEquals("49 54", wire.toHex(2))
        assertEquals(96 + 4, le32(wire, 2)); assertEquals(90, le32(wire, 6))
        val back = codec.open(java.io.DataInputStream(ByteArrayInputStream(wire)))
        assertArrayEquals(msg, back)
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0x34, 0x12, 1, 0), FhCodec.ackPayload(back))
    }

    @Test fun fhFrameReaderResyncs() {
        val s = ByteArrayOutputStream()
        fun frame(type: Int, body: ByteArray) {
            val h = ByteArray(44); h[2] = 1; h[3] = type.toByte(); putLe32(h, 16, body.size)
            s.write(h); s.write(body)
        }
        s.write(byteArrayOf(9, 0, 0, 1, 0x33, 7)) // junk
        frame(0xA1, byteArrayOf(0, 0, 0, 1, 0x65, 1))
        frame(0xA4, byteArrayOf(5, 5, 5)) // audio, skipped
        frame(0xA0, byteArrayOf(0, 0, 0, 1, 0x41, 2))
        val got = ArrayList<Int>()
        try {
            FhFrameReader(ByteArrayInputStream(s.toByteArray())).pump { t, d, l -> got += t; assertEquals(6, l); assertEquals(0x65.toByte().takeIf { t == 0xA1 } ?: 0x41, d[4]) }
        } catch (_: java.io.IOException) { }
        assertEquals(listOf(0xA1, 0xA0), got)
    }

    // ---- helpers ---------------------------------------------------------------------------

    companion object {
        fun realJpeg(w: Int, h: Int): ByteArray {
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, (x * 255 / w shl 16) or (y * 255 / h shl 8) or ((x + y) and 0xFF))
            return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
        }

        fun fragment(data: ByteArray, frameId: Int, mutate: (ByteArray, Int) -> Unit = { _, _ -> }): List<ByteArray> {
            val out = ArrayList<ByteArray>()
            var off = 0
            var pn = 1
            while (off < data.size) {
                val n = minOf(1468, data.size - off)
                val last = off + n == data.size
                val p = ByteArray(4 + n)
                p[0] = frameId.toByte(); p[1] = if (last) 1 else 0; p[2] = pn.toByte()
                data.copyInto(p, 4, off, off + n)
                mutate(p, pn)
                out += p
                off += n; pn++
            }
            return out
        }

        class JpegParts(val qtables: ByteArray, val scan: ByteArray)

        /** Pulls the two 8-bit DQT tables and the entropy-coded scan (incl. EOI) out of a baseline JPEG. */
        fun splitJpeg(j: ByteArray): JpegParts {
            val q = ByteArrayOutputStream()
            var i = 2
            while (i < j.size) {
                val m = j[i + 1].u
                val len = be16(j, i + 2)
                if (m == 0xDB) {
                    var k = i + 4
                    while (k < i + 2 + len) { q.write(j, k + 1, 64); k += 65 }
                }
                if (m == 0xDA) return JpegParts(q.toByteArray(), j.copyOfRange(i + 2 + len, j.size))
                i += 2 + len
            }
            error("no SOS")
        }
    }
}
