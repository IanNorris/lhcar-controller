package app.rccar.proto.rtsp

import app.rccar.proto.be16
import app.rccar.proto.hex
import app.rccar.proto.u

/** RFC 6184 H.264 depacketizer (single NAL, STAP-A, FU-A). Emits each NAL with a 4-byte start code. */
class H264Depacketizer(private val out: (ByteArray, Int, Int) -> Unit) {
    private val fu = ByteArray(1_000_000)
    private var fuLen = 0
    private var fuActive = false
    private var lastSeq = -1
    private val tmp = ByteArray(70_000)

    fun onRtp(p: RtpPacket) {
        val lost = lastSeq >= 0 && ((lastSeq + 1) and 0xFFFF) != p.seq
        lastSeq = p.seq
        if (lost) fuActive = false
        val d = p.data
        val off = p.payloadOff
        val len = p.payloadLen
        if (len < 1) return
        when (val type = d[off].toInt() and 0x1F) {
            in 1..23 -> emit(d, off, len)
            24 -> {
                var q = off + 1
                val end = off + len
                while (q + 2 <= end) {
                    val n = be16(d, q)
                    q += 2
                    if (n <= 0 || q + n > end) break
                    emit(d, q, n)
                    q += n
                }
            }
            28 -> {
                if (len < 2) return
                val fuh = d[off + 1].toInt()
                if (fuh and 0x80 != 0) {
                    START.copyInto(fu)
                    fu[4] = ((d[off].toInt() and 0xE0) or (fuh and 0x1F)).toByte()
                    fuLen = 5
                    fuActive = true
                }
                if (!fuActive) return
                val n = len - 2
                if (fuLen + n > fu.size) { fuActive = false; return }
                System.arraycopy(d, off + 2, fu, fuLen, n)
                fuLen += n
                if (fuh and 0x40 != 0) {
                    out(fu, 0, fuLen)
                    fuActive = false
                }
            }
            else -> if (type != 0) Unit
        }
    }

    private fun emit(d: ByteArray, off: Int, len: Int) {
        if (len + 4 > tmp.size) return
        START.copyInto(tmp)
        System.arraycopy(d, off, tmp, 4, len)
        out(tmp, 0, len + 4)
    }

    companion object {
        val START = byteArrayOf(0, 0, 0, 1)
    }
}

/**
 * RFC 2435 JPEG depacketizer that rebuilds the JPEG header byte-for-byte the way live555 2019.02.03
 * (used by the original app) does, so later JR fix-ups see the same offsets.
 */
class JpegDepacketizer(
    private val sdpWidth: Int,
    private val sdpHeight: Int,
    private val out: (ByteArray, Int, Int) -> Unit,
) {
    private val frame = ByteArray(600_000)
    private var len = 0
    private var active = false
    private var expected = 0

    fun onRtp(p: RtpPacket) {
        val d = p.data
        var q = p.payloadOff
        val end = p.payloadOff + p.payloadLen
        if (end - q < 8) return
        val fragOff = (d[q + 1].u shl 16) or (d[q + 2].u shl 8) or d[q + 3].u
        val type = d[q + 4].u
        val qf = d[q + 5].u
        var w = d[q + 6].u * 8
        var h = d[q + 7].u * 8
        q += 8
        var dri = 0
        if (type in 64..127) {
            if (end - q < 4) return
            dri = be16(d, q)
            q += 4
        }
        var qtables: ByteArray? = null
        if (qf >= 128 && fragOff == 0) {
            if (end - q < 4) return
            val qlen = be16(d, q + 2)
            q += 4
            if (qlen > 0) {
                if (end - q < qlen) return
                qtables = d.copyOfRange(q, q + qlen)
                q += qlen
            }
        }
        if (fragOff == 0) {
            if (w == 0) w = if (sdpWidth > 0) sdpWidth else 2048
            if (h == 0) h = if (sdpHeight > 0) sdpHeight else 2048
            val tables = if (qf < 128) defaultQtables(qf) else qtables ?: run { active = false; return }
            len = createHeader(frame, type and 1, w, h, tables, dri)
            active = true
            expected = 0
        } else if (!active || fragOff != expected) {
            active = false
            return
        }
        val n = end - q
        if (len + n + 2 > frame.size) { active = false; return }
        System.arraycopy(d, q, frame, len, n)
        len += n
        expected += n
        if (p.marker && active) {
            if (len < 2 || frame[len - 2].u != 0xFF || frame[len - 1].u != 0xD9) {
                frame[len++] = 0xFF.toByte(); frame[len++] = 0xD9.toByte()
            }
            out(frame, 0, len)
            active = false
        }
    }

    companion object {
        /** Luma then chroma quantizers in zig-zag order (RFC 2435 / live555 defaultQuantizers). */
        val DEFAULT_QUANTIZERS: ByteArray = hex(
            "100b0c0e0c0a100e0d0e1211101318281a181616183123251d283a333d3c3933383740485c4e404457453738506d51575f626768673e4d71797064785c6567631112121815182f1a1a2f634238426363636363636363636363636363636363636363636363636363636363636363636363636363636363636363636363636363"
        )

        private val LUM_DC_LENS = byteArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
        private val LUM_DC_SYMS = ByteArray(12) { it.toByte() }
        private val LUM_AC_LENS = byteArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d)
        private val LUM_AC_SYMS = hex(
            "01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"
        )
        private val CHM_DC_LENS = byteArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
        private val CHM_DC_SYMS = ByteArray(12) { it.toByte() }
        private val CHM_AC_LENS = byteArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77)
        private val CHM_AC_SYMS = hex(
            "000102031104052131061241510761711322328108144291a1b1c109233352f0156272d10a162434e125f11718191a262728292a35363738393a434445464748494a535455565758595a636465666768696a737475767778797a82838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae2e3e4e5e6e7e8e9eaf2f3f4f5f6f7f8f9fa"
        )

        fun defaultQtables(qIn: Int): ByteArray {
            val factor = qIn.coerceIn(1, 99)
            val q = if (qIn < 50) 5000 / factor else 200 - factor * 2
            return ByteArray(128) { i -> ((DEFAULT_QUANTIZERS[i].u * q + 50) / 100).coerceIn(1, 255).toByte() }
        }

        /** live555 JPEGVideoRTPSource::createJPEGHeader. Returns header length. */
        fun createHeader(buf: ByteArray, type: Int, w: Int, h: Int, qt: ByteArray, dri: Int): Int {
            var p = 0
            fun put(vararg v: Int) { for (x in v) buf[p++] = x.toByte() }
            val qtlen = qt.size
            val numQ = if (qtlen > 64) 2 else 1
            put(0xFF, 0xD8)
            put(0xFF, 0xE0, 0x00, 0x10, 'J'.code, 'F'.code, 'I'.code, 'F'.code, 0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00)
            if (dri > 0) put(0xFF, 0xDD, 0x00, 0x04, dri shr 8, dri and 0xFF)
            val t1 = if (numQ == 1) qtlen else qtlen / 2
            put(0xFF, 0xDB, 0x00, t1 + 3, 0x00)
            System.arraycopy(qt, 0, buf, p, t1); p += t1
            if (numQ > 1) {
                val t2 = qtlen - qtlen / 2
                put(0xFF, 0xDB, 0x00, t2 + 3, 0x01)
                System.arraycopy(qt, t1, buf, p, t2); p += t2
            }
            put(0xFF, 0xC0, 0x00, 0x11, 0x08, h shr 8, h and 0xFF, w shr 8, w and 0xFF, 0x03,
                0x01, if (type != 0) 0x22 else 0x21, 0x00,
                0x02, 0x11, if (numQ == 1) 0x00 else 0x01,
                0x03, 0x11, if (numQ == 1) 0x00 else 0x01)
            p = huffman(buf, p, LUM_DC_LENS, LUM_DC_SYMS, 0, 0)
            p = huffman(buf, p, LUM_AC_LENS, LUM_AC_SYMS, 0, 1)
            p = huffman(buf, p, CHM_DC_LENS, CHM_DC_SYMS, 1, 0)
            p = huffman(buf, p, CHM_AC_LENS, CHM_AC_SYMS, 1, 1)
            put(0xFF, 0xDA, 0x00, 0x0C, 0x03, 0x01, 0x00, 0x02, 0x11, 0x03, 0x11, 0x00, 0x3F, 0x00)
            return p
        }

        private fun huffman(buf: ByteArray, start: Int, lens: ByteArray, syms: ByteArray, tableNo: Int, tableClass: Int): Int {
            var p = start
            buf[p++] = 0xFF.toByte(); buf[p++] = 0xC4.toByte()
            buf[p++] = 0
            buf[p++] = (3 + lens.size + syms.size).toByte()
            buf[p++] = ((tableClass shl 4) or tableNo).toByte()
            lens.copyInto(buf, p); p += lens.size
            syms.copyInto(buf, p); p += syms.size
            return p
        }
    }
}
