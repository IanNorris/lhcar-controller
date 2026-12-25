package app.rccar.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import android.view.View
import android.widget.FrameLayout
import java.nio.ByteBuffer

/**
 * Feeds Annex-B H.264 (access units or single NALs) into a hardware decoder rendering to a Surface.
 * Waits for SPS + PPS + an IDR before starting, and restarts itself if the stream changes or the codec errors.
 */
class H264Decoder(private val onSize: (Int, Int) -> Unit, private val log: (String) -> Unit) {
    private val lock = Object()
    private var surface: Surface? = null
    private var codec: MediaCodec? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var configuredSps: ByteArray? = null
    private var waitingForIdr = true
    private var outThread: Thread? = null

    fun setSurface(s: Surface?) = synchronized(lock) {
        stopCodec()
        surface = s
    }

    fun reset() = synchronized(lock) {
        stopCodec()
        sps = null; pps = null
    }

    fun feed(data: ByteArray, off: Int, len: Int) = synchronized(lock) {
        var hasIdr = false
        forEachNal(data, off, len) { s, e ->
            when (data[s].toInt() and 0x1F) {
                7 -> sps = data.copyOfRange(s, e)
                8 -> pps = data.copyOfRange(s, e)
                5 -> hasIdr = true
            }
        }
        val sp = sps ?: return
        val pp = pps ?: return
        val surf = surface ?: return
        if (codec != null && !configuredSps.contentEquals(sp)) stopCodec()
        if (codec == null) {
            try {
                startCodec(surf, sp, pp)
            } catch (e: Exception) {
                log("decoder start failed: ${e.message}")
                stopCodec()
                return
            }
        }
        if (waitingForIdr) {
            if (!hasIdr) return
            waitingForIdr = false
        }
        val c = codec ?: return
        try {
            val idx = c.dequeueInputBuffer(20_000)
            if (idx < 0) return // decoder busy: drop (it'll catch up on the next frame)
            val buf = c.getInputBuffer(idx) ?: return
            if (len > buf.capacity()) { c.queueInputBuffer(idx, 0, 0, 0, 0); return }
            buf.clear(); buf.put(data, off, len)
            c.queueInputBuffer(idx, 0, len, System.nanoTime() / 1000, 0)
        } catch (e: Exception) {
            log("decoder error: ${e.message}; restarting")
            stopCodec()
        }
    }

    private fun startCodec(surf: Surface, sp: ByteArray, pp: ByteArray) {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(START + sp))
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(START + pp))
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2_000_000)
        if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            c.configure(fmt, surf, null, 0)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= 30) {
                fmt.removeKey(MediaFormat.KEY_LOW_LATENCY)
                c.configure(fmt, surf, null, 0)
            } else throw e
        }
        c.start()
        codec = c
        configuredSps = sp
        waitingForIdr = true
        outThread = Thread({ drain(c) }, "h264-out").apply { isDaemon = true; start() }
        log("H.264 decoder started")
    }

    private fun drain(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = c.dequeueOutputBuffer(info, 50_000)
                when {
                    idx >= 0 -> c.releaseOutputBuffer(idx, true)
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = c.outputFormat
                        var w = f.getInteger(MediaFormat.KEY_WIDTH)
                        var h = f.getInteger(MediaFormat.KEY_HEIGHT)
                        if (f.containsKey("crop-right") && f.containsKey("crop-left")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                        if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                        onSize(w, h)
                    }
                }
                if (Thread.interrupted()) return
            }
        } catch (_: Exception) {
            // codec stopped/released
        }
    }

    private fun stopCodec() {
        val c = codec ?: return
        codec = null
        configuredSps = null
        outThread?.interrupt()
        runCatching { c.stop() }
        runCatching { c.release() }
        outThread = null
        waitingForIdr = true
    }

    companion object {
        private val START = byteArrayOf(0, 0, 0, 1)

        /** Calls [f] with (start, end) of every NAL payload (after its start code). */
        inline fun forEachNal(d: ByteArray, off: Int, len: Int, f: (Int, Int) -> Unit) {
            val end = off + len
            var i = off
            var nalStart = -1
            while (i + 3 <= end) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 && d[i + 2].toInt() == 1) {
                    if (nalStart >= 0) {
                        var e = i
                        if (e > nalStart && d[e - 1].toInt() == 0) e-- // 4-byte start code
                        f(nalStart, e)
                    }
                    nalStart = i + 3
                    i += 3
                } else i++
            }
            if (nalStart in 0 until end) f(nalStart, end)
        }
    }
}

/** Shows JPEG frames, decoded on a background thread (latest frame wins), scaled to fit. */
class JpegView(context: Context) : View(context) {
    private val lock = Object()
    private var pending: ByteArray? = null
    private var pendingLen = 0
    private var pendingPartial = false
    private var shown: Bitmap? = null
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = Rect()
    @Volatile private var running = true
    private var recycleBuf: ByteArray? = null

    // The last two bitmaps drawn may still be in use by the render thread, so they are never decoded into.
    private var drawn: Bitmap? = null
    private var drawnBefore: Bitmap? = null
    @Volatile var framesShown = 0L
        private set

    private val decoder = Thread({
        var spare = ByteArray(0)
        val pool = arrayOfNulls<Bitmap>(4) // at most 3 are shown/drawn, so one is always free
        while (running) {
            val len: Int
            val slot: Int
            val partial: Boolean
            val previous: Bitmap?
            synchronized(lock) {
                while (pending == null && running) lock.wait()
                if (!running) return@Thread
                val p = pending!!
                len = pendingLen
                partial = pendingPartial
                previous = shown
                pending = null
                if (spare.size < len) spare = ByteArray(len)
                System.arraycopy(p, 0, spare, 0, len)
                recycleBuf = p
                slot = pool.indexOfFirst { it == null || (it !== shown && it !== drawn && it !== drawnBefore) }
            }
            val bmp = decode(spare, len, pool[slot]) ?: continue
            pool[slot] = bmp
            if (partial && !fillFrom(previous, bmp)) continue
            synchronized(lock) { shown = bmp }
            postInvalidate()
        }
    }, "jpeg-decode").apply { isDaemon = true; start() }

    /** Decodes into [reuse] when possible; a different frame size needs a new bitmap. */
    private fun decode(data: ByteArray, len: Int, reuse: Bitmap?): Bitmap? {
        val opts = BitmapFactory.Options().apply { inMutable = true; inBitmap = reuse }
        return try {
            BitmapFactory.decodeByteArray(data, 0, len, opts)
        } catch (_: IllegalArgumentException) {
            opts.inBitmap = null
            runCatching { BitmapFactory.decodeByteArray(data, 0, len, opts) }.getOrNull()
        }
    }

    /**
     * The decoder leaves the missing end of a partial JPEG flat mid-grey. Covers it with the same area of
     * [previous]. Returns false if there is nothing to cover it with or too little of the new picture arrived.
     */
    private fun fillFrom(previous: Bitmap?, bmp: Bitmap): Boolean {
        if (previous == null || previous.width != bmp.width || previous.height != bmp.height) return false
        val row = IntArray(bmp.width)
        var y = bmp.height - 1
        while (y >= 0) {
            bmp.getPixels(row, 0, bmp.width, 0, y, bmp.width, 1)
            if (row.any { it != MISSING }) break
            y -= 8
        }
        val keep = y / 16 * 16 // the block row where the data ran out is only partly good
        if (keep < bmp.height / 3) return false
        val area = Rect(0, keep, bmp.width, bmp.height)
        Canvas(bmp).drawBitmap(previous, area, area, null)
        return true
    }

    /** [partial] frames are patched with the previous picture, and never replace a complete one still waiting. */
    fun submit(data: ByteArray, off: Int, len: Int, partial: Boolean = false): Unit = synchronized(lock) {
        if (partial && pending != null && !pendingPartial) return
        var b = recycleBuf
        if (b == null || b.size < len) b = ByteArray(len + 4096)
        recycleBuf = null
        System.arraycopy(data, off, b, 0, len)
        pending = b
        pendingLen = len
        pendingPartial = partial
        lock.notifyAll()
    }

    fun clear() {
        synchronized(lock) { shown = null; pending = null }
        postInvalidate()
    }

    fun shutdown() {
        running = false
        synchronized(lock) { lock.notifyAll() }
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = synchronized(lock) {
            val b = shown ?: return
            if (b !== drawn) { drawnBefore = drawn; drawn = b; framesShown++ }
            b
        }
        val s = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val w = (bmp.width * s).toInt()
        val h = (bmp.height * s).toInt()
        dst.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(bmp, null, dst, paint)
    }

    private companion object {
        const val MISSING = 0xFF808080.toInt()
    }
}

/** Centers its single child at a fixed aspect ratio, as large as fits. */
class AspectFrame(context: Context) : FrameLayout(context) {
    var aspect = 16f / 9f
        set(v) { if (v > 0 && v != field) { field = v; requestLayout() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        var cw = w
        var ch = (w / aspect).toInt()
        if (ch > h) { ch = h; cw = (h * aspect).toInt() }
        setMeasuredDimension(w, h)
        for (i in 0 until childCount) {
            getChildAt(i).measure(MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            val x = (width - c.measuredWidth) / 2
            val y = (height - c.measuredHeight) / 2
            c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
        }
    }
}
