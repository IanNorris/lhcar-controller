package app.rccar.proto

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** Receives decoded-ready video. Implementations must copy data before returning. */
interface VideoSink {
    /** Annex-B H.264: either one whole access unit or one NAL unit, with start code(s). */
    fun onH264(data: ByteArray, off: Int, len: Int)

    /** One complete JPEG image. */
    fun onJpeg(data: ByteArray, off: Int, len: Int)

    /** The intact beginning of a JPEG whose later packets were lost, closed with an end marker. */
    fun onPartialJpeg(data: ByteArray, off: Int, len: Int) {}
}

fun interface Logger {
    fun log(msg: String)
}

/**
 * One car "chip family". [run] keeps every channel connected (reconnecting forever) until the
 * calling coroutine is cancelled. [sendControl] is called from the control loop every 70 ms.
 */
abstract class CarDriver(protected val sink: VideoSink, private val logger: Logger) {
    abstract val name: String

    abstract suspend fun run()

    /** Send one 8-byte WL control frame. Must be cheap and must never throw. */
    abstract fun sendControl(frame: ByteArray)

    @Volatile
    var lastFrameAt = 0L
        private set

    @Volatile
    var framesReceived = 0L
        private set

    /** Frames that started arriving but had to be thrown away (lost packets), if [countsIncomplete]. */
    @Volatile
    var framesIncomplete = 0L
        protected set

    /** Whether this board's driver can tell when a frame was lost. */
    open val countsIncomplete: Boolean get() = false

    /** Tells the watchdog that video is still flowing, even if no frame was complete. */
    protected fun videoAlive() {
        lastFrameAt = System.currentTimeMillis()
    }

    protected fun frameArrived() {
        videoAlive()
        framesReceived++
    }

    protected fun log(msg: String) = logger.log("[$name] $msg")

    /** Throws once no video frame has arrived for [timeoutMs] since this was started. */
    protected suspend fun videoWatchdog(timeoutMs: Long = 3000) {
        val start = System.currentTimeMillis()
        while (true) {
            delay(250)
            val last = maxOf(lastFrameAt, start)
            if (System.currentTimeMillis() - last > timeoutMs) throw IOException("no video for ${timeoutMs}ms")
        }
    }

    /** Runs [block] forever, logging failures and waiting [delayMs] between attempts. */
    protected suspend fun retryForever(what: String, delayMs: Long = 500, block: suspend () -> Unit) {
        while (true) {
            try {
                block()
                log("$what closed, reconnecting")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("$what: ${e.javaClass.simpleName}: ${e.message}")
            }
            delay(delayMs)
        }
    }
}

/**
 * Runs [block] with this resource; closes it when the block finishes, fails, or the coroutine is
 * cancelled (closing is what unblocks a thread stuck in a blocking socket read). Helper coroutines
 * launched inside [block] are cancelled when the block returns; if one of them throws, the
 * resource is closed and the whole call fails with that exception.
 */
suspend fun <C : Closeable> C.session(block: suspend CoroutineScope.(C) -> Unit) {
    val res = this
    try {
        coroutineScope {
            launch {
                try {
                    awaitCancellation()
                } finally {
                    closeQuietly(res)
                }
            }
            block(res)
            coroutineContext.cancelChildren()
        }
    } finally {
        closeQuietly(res)
    }
}

fun closeQuietly(c: Closeable?) {
    try {
        c?.close()
    } catch (_: Exception) {
    }
}

// ---- byte helpers -------------------------------------------------------------------------

fun le32(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

fun le16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

fun be16(b: ByteArray, off: Int): Int = ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

fun putLe32(b: ByteArray, off: Int, v: Int) {
    b[off] = v.toByte(); b[off + 1] = (v shr 8).toByte(); b[off + 2] = (v shr 16).toByte(); b[off + 3] = (v shr 24).toByte()
}

fun putLe16(b: ByteArray, off: Int, v: Int) {
    b[off] = v.toByte(); b[off + 1] = (v shr 8).toByte()
}

fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

fun ByteArray.toHex(len: Int = size): String = take(len).joinToString(" ") { "%02X".format(it) }

val Byte.u: Int get() = toInt() and 0xFF

/** `CC 5A seq cmd len data… xor` command frame used by BK / JR / XR872 boards. */
fun cc5aFrame(seq: Int, cmd: Int, data: ByteArray): ByteArray {
    val out = ByteArray(data.size + 6)
    out[0] = 0xCC.toByte(); out[1] = 0x5A
    out[2] = seq.toByte(); out[3] = cmd.toByte(); out[4] = (data.size + 1).toByte()
    data.copyInto(out, 5)
    var x = 0
    for (i in 2 until out.size - 1) x = x xor out[i].toInt()
    out[out.size - 1] = x.toByte()
    return out
}
