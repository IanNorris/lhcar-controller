package app.rccar

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Network
import android.net.wifi.ScanResult
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.rccar.proto.CarDriver
import app.rccar.proto.ChipDetector
import app.rccar.proto.Logger
import app.rccar.proto.VideoSink
import app.rccar.proto.WlFrame
import app.rccar.ui.AspectFrame
import app.rccar.ui.H264Decoder
import app.rccar.ui.JoystickView
import app.rccar.ui.JpegView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), WifiLink.Listener, VideoSink {
    private val scope = MainScope()
    private lateinit var wifi: WifiLink

    private lateinit var aspectFrame: AspectFrame
    private lateinit var surfaceView: SurfaceView
    private lateinit var jpegView: JpegView
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var speedButton: Button
    private lateinit var repairButton: Button
    private lateinit var throttle: JoystickView
    private lateinit var steering: JoystickView

    private val h264 = H264Decoder(
        onSize = { w, h -> runOnUiThread { if (h > 0) aspectFrame.aspect = w.toFloat() / h } },
        log = { log(it) },
    )

    @Volatile private var driver: CarDriver? = null
    private var driverJob: Job? = null
    private var carIp: String? = null
    private var wifiText = ""
    @Volatile private var speedLevel = 0
    @Volatile private var repairFrames = true
    private var started = false
    private var foreground = false
    private val logLines = ArrayDeque<String>()
    private val logger = Logger { log(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        wifi = WifiLink(this, this)
        startControlLoop()
        startStatusLoop()
        val missing = permissionsNeeded().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) begin() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        begin()
    }

    private fun permissionsNeeded() = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        add(Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    }

    private fun begin() {
        if (started) return
        started = true
        val saved = wifi.saved
        if (saved != null) wifi.connect(saved) else showWifiPicker()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        wifi.setLowLatency(true)
        carIp?.let { startDriver(it) }
    }

    override fun onStop() {
        super.onStop()
        foreground = false
        wifi.setLowLatency(false)
        stopDriver()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopDriver()
        wifi.release()
        jpegView.shutdown()
        scope.cancel()
    }

    // ---- WiFi -------------------------------------------------------------------------------

    override fun onCarNetwork(network: Network, localIp: String?, bssid: String?) = runOnUiThread {
        carIp = localIp
        if (localIp == null) {
            log("car WiFi has no IPv4 address yet")
            return@runOnUiThread
        }
        if (foreground) startDriver(localIp)
    }

    override fun onCarNetworkLost() = runOnUiThread {
        carIp = null
        stopDriver()
    }

    override fun onWifiStatus(text: String) = runOnUiThread {
        wifiText = text
        log(text)
    }

    /** The list refreshes by itself whenever Android has new scan results. */
    private fun showWifiPicker() {
        val builder = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        var results = emptyList<ScanResult>()
        val names = ArrayAdapter<String>(builder.context, android.R.layout.simple_list_item_1)
        val dialog = builder
            .setTitle(PICKER_TITLE)
            .setAdapter(names) { _, i ->
                val r = results[i]
                askPassword(WifiLink.ssidOf(r), r.BSSID, WifiLink.isOpen(r))
            }
            .setNeutralButton("Rescan", null) // replaced below so that it doesn't close the dialog
            .setNegativeButton("Type name") { _, _ -> askText("WiFi name", false) { ssid -> askPassword(ssid, null, false) } }
            .create()
        fun refresh() {
            results = wifi.scanResults()
            names.clear()
            names.addAll(results.map { r ->
                val ssid = WifiLink.ssidOf(r)
                (if (WifiLink.looksLikeCar(ssid)) "🚗 " else "") + ssid + (if (WifiLink.isOpen(r)) "" else "  🔒")
            })
        }
        fun scan() {
            dialog.setTitle(if (wifi.startScan()) "Scanning…" else "Android is limiting scans; this list will update soon")
        }
        val watching = wifi.watchScanResults {
            refresh()
            dialog.setTitle(PICKER_TITLE)
        }
        // Android allows four scans every two minutes.
        val rescans = scope.launch { while (isActive) { delay(31_000); scan() } }
        dialog.setOnDismissListener { rescans.cancel(); watching.close() }
        refresh()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { scan() }
        scan()
    }

    private fun askPassword(ssid: String, bssid: String?, open: Boolean) {
        if (open) return chooseCar(WifiLink.SavedCar(ssid, null, bssid))
        askText("Password for \"$ssid\" (leave empty if none)", true) { pass ->
            chooseCar(WifiLink.SavedCar(ssid, pass.ifEmpty { null }, bssid))
        }
    }

    private fun askText(title: String, password: Boolean, then: (String) -> Unit) {
        val edit = EditText(this).apply {
            inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setView(edit)
            .setPositiveButton("OK") { _, _ -> then(edit.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun chooseCar(car: WifiLink.SavedCar) {
        if (car.ssid.isEmpty()) return
        wifi.saved = car
        stopDriver()
        wifi.connect(car)
    }

    // ---- driver -----------------------------------------------------------------------------

    private fun startDriver(localIp: String) {
        stopDriver()
        val target = ChipDetector.fromLocalIp(localIp)
        if (target == null) {
            log("Unknown car network (phone IP $localIp) — is this the car's WiFi?")
            return
        }
        log("Car detected: $target")
        driverJob = scope.launch {
            delay(400) // let the BSSID arrive (JR boards need it)
            val d = ChipDetector.create(target, this@MainActivity, logger, wifi.bssid)
            driver = d
            try {
                d.run()
            } finally {
                if (driver === d) driver = null
            }
        }
    }

    private fun stopDriver() {
        driverJob?.cancel()
        driverJob = null
        driver = null
        h264.reset()
        jpegView.clear()
    }

    override fun onH264(data: ByteArray, off: Int, len: Int) = h264.feed(data, off, len)

    override fun onJpeg(data: ByteArray, off: Int, len: Int) = jpegView.submit(data, off, len)

    override fun onPartialJpeg(data: ByteArray, off: Int, len: Int) {
        if (repairFrames) jpegView.submit(data, off, len, partial = true)
    }

    /** Same behaviour as the original: send every 70 ms while a stick is held, and for 3 s after release. */
    private fun startControlLoop() = scope.launch(Dispatchers.Default) {
        while (isActive) {
            delay(70)
            val d = driver ?: continue
            val now = System.currentTimeMillis()
            val active = throttle.touching || steering.touching ||
                now - maxOf(throttle.releasedAt, steering.releasedAt) < 3000
            if (active) d.sendControl(WlFrame.build(steering.value, throttle.value, 0f, speedLevel))
        }
    }

    private fun startStatusLoop() = scope.launch {
        var last: CarDriver? = null
        var lastFrames = 0L
        var lastIncomplete = 0L
        var lastShown = 0L
        while (isActive) {
            delay(1000)
            val d = driver
            if (d !== last) { last = d; lastFrames = 0; lastIncomplete = 0 }
            val frames = d?.framesReceived ?: 0L
            val incomplete = d?.framesIncomplete ?: 0L
            val shown = jpegView.framesShown
            val fps = frames - lastFrames
            val lost = incomplete - lastIncomplete
            val shownFps = shown - lastShown
            lastFrames = frames; lastIncomplete = incomplete; lastShown = shown
            status.text = when {
                d == null -> wifiText.ifEmpty { "Not connected" }
                frames == 0L && incomplete == 0L -> "${d.name}: connecting video…"
                // Complete frames, frames lost to missing packets, frames actually drawn.
                d.countsIncomplete -> "${d.name}: $fps fps · $lost incomplete · $shownFps shown"
                else -> "${d.name}: $fps fps"
            }
        }
    }

    private fun log(msg: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + msg
        android.util.Log.i("RCCar", msg)
        runOnUiThread {
            logLines.addLast(line)
            while (logLines.size > 14) logLines.removeFirst()
            logView.text = logLines.joinToString("\n")
        }
    }

    // ---- UI ---------------------------------------------------------------------------------

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        aspectFrame = AspectFrame(this)
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = h264.setSurface(holder.surface)
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) = h264.setSurface(null)
        })
        aspectFrame.addView(surfaceView)
        root.addView(aspectFrame, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        jpegView = JpegView(this)
        root.addView(jpegView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x66000000)
            setPadding(dp(12), dp(4), dp(12), dp(4))
        }
        status = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; text = "Starting…" }
        bar.addView(status, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        speedButton = smallButton("Speed: slow") {
            speedLevel = 1 - speedLevel
            speedButton.text = if (speedLevel == 0) "Speed: slow" else "Speed: fast"
        }
        bar.addView(speedButton)
        repairButton = smallButton("Repair: on") {
            repairFrames = !repairFrames
            repairButton.text = if (repairFrames) "Repair: on" else "Repair: off"
        }
        bar.addView(repairButton)
        bar.addView(smallButton("Log") { logView.visibility = if (logView.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
        bar.addView(smallButton("WiFi") { showWifiPicker() })
        root.addView(bar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        logView = TextView(this).apply {
            setTextColor(0xFFB0FFB0.toInt()); textSize = 11f; typeface = Typeface.MONOSPACE
            setBackgroundColor(0xAA000000.toInt()); setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
        }
        root.addView(logView, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply { topMargin = dp(48) })

        throttle = JoystickView(this, horizontal = false, label = "GO")
        root.addView(throttle, FrameLayout.LayoutParams(dp(120), dp(240), Gravity.BOTTOM or Gravity.START).apply {
            leftMargin = dp(36); bottomMargin = dp(20)
        })
        steering = JoystickView(this, horizontal = true, label = "STEER")
        root.addView(steering, FrameLayout.LayoutParams(dp(260), dp(130), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(36); bottomMargin = dp(30)
        })

        setContentView(root)
    }

    private fun smallButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        textSize = 13f
        minHeight = 0; minimumHeight = 0
        setPadding(dp(12), dp(4), dp(12), dp(4))
        setOnClickListener { onClick() }
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
        }
    }

    private companion object {
        const val PICKER_TITLE = "Pick the car's WiFi"
    }
}
