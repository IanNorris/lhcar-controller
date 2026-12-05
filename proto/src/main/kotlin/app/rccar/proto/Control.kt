package app.rccar.proto

/**
 * The 8-byte "WLCarProtocol" drive frame used by every chip family:
 * `66 dir throttle camera speed flags xor(b1..b5) 99`.
 * Axis values are -100..100 (right / forward positive), encoded as `(v/100)*128+128`.
 */
object WlFrame {
    fun build(direction: Float, throttle: Float, camera: Float = 0f, speedLevel: Int = 0, fire: Boolean = false): ByteArray {
        val b = ByteArray(8)
        b[0] = 0x66
        b[1] = axis(direction)
        b[2] = axis(throttle)
        b[3] = axis(camera)
        b[4] = speedLevel.toByte()
        b[5] = if (fire) 4 else 0
        b[6] = (b[1].toInt() xor b[2].toInt() xor b[3].toInt() xor b[4].toInt() xor b[5].toInt()).toByte()
        b[7] = 0x99.toByte()
        return b
    }

    /** Same clamping and float→byte truncation as the original app. */
    fun axis(v: Float): Byte {
        val c = if (v.isNaN()) 0f else v.coerceIn(-99.99f, 99.99f)
        return ((c / 100f) * 128f + 128f).toInt().toByte()
    }
}

/** Which board is in the car, decided (as the original app does) from the phone's IP on the car WiFi. */
enum class Chip { FH, JR, W8028, ANYKA, ANYKA_IP213, BK, XR872 }

data class CarTarget(val chip: Chip, val deviceIp: String, val port: Int = 0, val aesKey: String? = null) {
    override fun toString() = "$chip @ $deviceIp" + (if (port != 0) ":$port" else "")
}

object ChipDetector {
    const val FH_KEY = "guanxukj@fh8620."

    fun fromLocalIp(ip: String): CarTarget? = when {
        ip.startsWith("172.19.") -> CarTarget(Chip.FH, "172.19.10.1", 8866, FH_KEY)
        ip.startsWith("172.17.") -> CarTarget(Chip.FH, "172.17.10.1", 8888, FH_KEY)
        ip.startsWith("172.16.") -> CarTarget(Chip.FH, "172.16.10.1", 8888, null)
        ip.startsWith("192.168.1.") -> CarTarget(Chip.JR, "192.168.1.1", 7070)
        ip.startsWith("192.168.99.") -> CarTarget(Chip.JR, "192.168.99.1", 7070)
        ip.startsWith("192.168.210.") -> CarTarget(Chip.W8028, "192.168.210.1", 554)
        ip.startsWith("192.168.0.") -> CarTarget(Chip.ANYKA, "192.168.0.1")
        ip.startsWith("192.168.10.") -> CarTarget(Chip.ANYKA_IP213, "192.168.10.1")
        ip.startsWith("192.168.18.") -> CarTarget(Chip.BK, "192.168.18.1")
        ip.startsWith("192.168.28.") -> CarTarget(Chip.XR872, "192.168.28.1")
        else -> null
    }

    /** XOR key the BK / JR boards use: sum of the six MAC octets, low byte. Android's placeholder MAC → 0xFF. */
    fun macKey(mac: String?): Int {
        if (mac == null || mac == "02:00:00:00:00:00") return 0xFF
        val parts = mac.split(":")
        if (parts.size != 6) return 0xFF
        return parts.sumOf { it.toInt(16) } and 0xFF
    }

    fun create(t: CarTarget, sink: VideoSink, log: Logger, bssid: String?): CarDriver = when (t.chip) {
        Chip.ANYKA -> AnykaDriver(sink, log, t.deviceIp, ip213 = false)
        Chip.ANYKA_IP213 -> AnykaDriver(sink, log, t.deviceIp, ip213 = true)
        Chip.BK -> BkDriver(sink, log, t.deviceIp)
        Chip.XR872 -> Xr872Driver(sink, log, t.deviceIp)
        Chip.W8028 -> W8028Driver(sink, log, t.deviceIp)
        Chip.JR -> JrDriver(sink, log, t.deviceIp, macKey(bssid))
        Chip.FH -> FhDriver(sink, log, t.deviceIp, t.port, t.aesKey ?: FhDriver.DEFAULT_KEY,
            encId = if (t.deviceIp == "172.19.10.1") 2 else 1)
    }
}
