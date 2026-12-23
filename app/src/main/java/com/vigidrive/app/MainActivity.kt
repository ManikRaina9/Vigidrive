package com.vigidrive.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.speech.tts.TextToSpeech
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.Executors

/**
 * VigiDrive app v1: mode select -> camera/gallery frames -> on-device fog
 * model (1 fps) -> 3/8 radar logic -> ESP32 over Wi-Fi + voice + CSV log.
 * Simulated radar target button covers E4/TTC before the LD2451 arrives.
 */
class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var statusText: TextView
    private lateinit var detailText: TextView
    private lateinit var preview: PreviewView
    private lateinit var modeGroup: RadioGroup
    private lateinit var miniStatusText: TextView
    private lateinit var mainScroll: ScrollView
    private lateinit var bottomBar: View
    private lateinit var floatingPreviewContainer: ViewGroup
    private lateinit var targetLabelText: TextView
    private lateinit var targetValueText: TextView
    private lateinit var ttcValueText: TextView
    private lateinit var speedValueText: TextView
    private lateinit var inferenceValueText: TextView
    private var floatingPreview = false
    private var bottomBarHidden = false
    private var lastScrollY = 0
    private lateinit var drivingOverlay: View
    private lateinit var drivingStatusText: TextView
    private lateinit var previewContainer: ViewGroup
    private lateinit var miniPreviewContainer: ViewGroup
    private var drivingViewDismissed = false
    private lateinit var rootLayout: View
    // Weather themes: change ONLY on sustained detection (10 consecutive
    // no/light frames; dense via existing 3-frame radar rule), never on a
    // single frame - per-frame colour switching is distracting.
    private enum class WeatherTheme { NEUTRAL, CLEAR, LIGHT_CLOUD, DENSE }
    private var currentTheme = WeatherTheme.NEUTRAL
    private var stableTheme = WeatherTheme.NEUTRAL // last non-dense theme
    private var noFogStreak = 0
    private var lightFogStreak = 0
    private var themeAnimator: ValueAnimator? = null
    private var themeTop = Color.rgb(5, 11, 20)
    private var themeBottom = Color.rgb(10, 22, 38)
    private var themeBanner = Color.rgb(18, 53, 36)
    private var themeDriving = Color.rgb(20, 83, 45)
    private var voiceEnabled = true
    private var autoDrivingView = true
    @Volatile private var backgroundPaused = false

    private val executor = Executors.newSingleThreadExecutor()
    // ESP32 HTTP calls get their own thread: a 1.5 s connect timeout when
    // the phone is not on the unit hotspot must not stall frame analysis.
    private val networkExecutor = Executors.newSingleThreadExecutor()
    private var classifier: FogClassifier? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private val stateMachine = FogStateMachine()
    private var logger: TripLogger? = null
    private var tts: TextToSpeech? = null
    private var running = false
    // Gallery demo: while classifying saved photos, live camera frames
    // (usually no-fog indoors) would reset the 3-dense-frame streak
    // between picks, so RADAR ON would never trigger. Pause live
    // classification until the user toggles OFF -> ON again.
    @Volatile private var livePausedForGallery = false
    private var lastFrameMs = 0L

    // GPS speed: listener/manager kept as fields (a local listener can be
    // garbage-collected and updates silently stop), values @Volatile
    // because classifyBitmap reads them on the executor thread.
    @Volatile private var speedKmh = 0.0
    @Volatile private var lat = 0.0
    @Volatile private var lon = 0.0
    @Volatile private var lastSpeedMs = 0L
    private var locationManager: LocationManager? = null
    private var prevLocation: Location? = null
    private val speedHandler = Handler(Looper.getMainLooper())
    private val staleSpeedCheck = object : Runnable {
        override fun run() {
            // No fresh fix for >5 s (tunnel, indoors, GPS lost): speed is
            // unknown, show 0 rather than a frozen stale value.
            if (speedKmh != 0.0 &&
                System.currentTimeMillis() - lastSpeedMs > 5000
            ) {
                speedKmh = 0.0
                updateSpeedUi()
            }
            if (running) speedHandler.postDelayed(this, 1000)
        }
    }
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lat = location.latitude
            lon = location.longitude
            val rawKmh = when {
                location.hasSpeed() -> location.speed * 3.6
                else -> derivedSpeedKmh(location) // some fixes carry no speed
            }
            if (rawKmh != null) {
                // Deadband kills standstill GPS jitter; EMA smooths spikes.
                val cleaned = if (rawKmh < 2.0) 0.0 else rawKmh
                speedKmh = if (cleaned == 0.0 || speedKmh == 0.0) cleaned
                    else 0.6 * cleaned + 0.4 * speedKmh
                lastSpeedMs = System.currentTimeMillis()
                updateSpeedUi()
            }
            prevLocation = location
        }
    }
    private var simDistanceM = 0.0
    private var simClosingMs = 0.0
    private var simStep = 0
    private var lastAlert = "SAFE"
    @Volatile private var selectedMode = DrivingMode.HIGHWAY

    private val galleryPicker = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val bitmap = contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it)
            }
            if (bitmap != null) {
                livePausedForGallery = true
                Toast.makeText(
                    this,
                    "Gallery test: live frames paused. Press OFF then ON to resume camera.",
                    Toast.LENGTH_LONG
                ).show()
                classifyAndShow(bitmap)
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.CAMERA] == true) startCamera()
        if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) startGps()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        rootLayout = findViewById(R.id.rootLayout)
        statusText = findViewById(R.id.statusText)
        detailText = findViewById(R.id.detailText)
        preview = findViewById(R.id.preview)
        modeGroup = findViewById(R.id.modeGroup)
        miniStatusText = findViewById(R.id.miniStatusText)
        mainScroll = findViewById(R.id.mainScroll)
        drivingOverlay = findViewById(R.id.drivingOverlay)
        drivingStatusText = findViewById(R.id.drivingStatusText)
        previewContainer = findViewById(R.id.previewContainer)
        miniPreviewContainer = findViewById(R.id.miniPreviewContainer)
        bottomBar = findViewById(R.id.bottomBar)
        floatingPreviewContainer = findViewById(R.id.floatingPreviewContainer)
        targetLabelText = findViewById(R.id.targetLabelText)
        targetValueText = findViewById(R.id.targetValueText)
        ttcValueText = findViewById(R.id.ttcValueText)
        speedValueText = findViewById(R.id.speedValueText)
        inferenceValueText = findViewById(R.id.inferenceValueText)
        // No tap-to-shrink: tapping the floating mini feed scrolls back to top.
        preview.setOnClickListener {
            if (floatingPreview) mainScroll.smoothScrollTo(0, 0)
        }
        setupScrollBehaviour()
        refreshModeCards()
        findViewById<Button>(R.id.drivingViewButton).setOnClickListener {
            if (running) enterDrivingView() else
                Toast.makeText(this, "Press ON first", Toast.LENGTH_SHORT).show()
        }
        val customizeOverlay = findViewById<View>(R.id.customizeOverlay)
        val manualStatusText = findViewById<TextView>(R.id.manualStatusText)
        fun refreshManualStatus() {
            manualStatusText.text = when (stateMachine.forcedRadar) {
                null -> "Auto — fog detection decides"
                true -> "MANUAL — radar forced ON"
                false -> "MANUAL — radar forced OFF"
            }
        }
        fun setManualRadar(value: Boolean?) {
            if (!running) {
                Toast.makeText(this, "Press system ON first", Toast.LENGTH_SHORT).show()
                return
            }
            val changed = stateMachine.setForced(value)
            if (stateMachine.radarActive) applyTheme(WeatherTheme.DENSE)
            else if (currentTheme == WeatherTheme.DENSE) applyTheme(stableTheme)
            refreshManualStatus()
            sendStateToUnit()
            speak(when (value) {
                null -> "Radar automatic."
                true -> "Radar manually on."
                false -> "Radar manually off."
            })
            if (changed && stateMachine.radarActive && autoDrivingView && !drivingViewDismissed) {
                hideOverlay(customizeOverlay)
                enterDrivingView()
            }
        }
        findViewById<Button>(R.id.customizeButton).setOnClickListener {
            refreshManualStatus()
            showOverlay(customizeOverlay)
        }
        findViewById<Button>(R.id.customizeBackButton).setOnClickListener {
            hideOverlay(customizeOverlay)
        }
        findViewById<Button>(R.id.manualAutoButton).setOnClickListener { setManualRadar(null) }
        findViewById<Button>(R.id.manualOnButton).setOnClickListener { setManualRadar(true) }
        findViewById<Button>(R.id.manualOffButton).setOnClickListener { setManualRadar(false) }
        val voiceBtn = findViewById<Button>(R.id.voiceToggleButton)
        voiceBtn.setOnClickListener {
            voiceEnabled = !voiceEnabled
            voiceBtn.text = "Voice alerts: " + if (voiceEnabled) "ON" else "OFF"
        }
        val autoBtn = findViewById<Button>(R.id.autoDrivingToggleButton)
        autoBtn.setOnClickListener {
            autoDrivingView = !autoDrivingView
            autoBtn.text = "Auto driving view in dense fog: " + if (autoDrivingView) "ON" else "OFF"
        }
        findViewById<Button>(R.id.exitDrivingButton).setOnClickListener {
            // Exit ONLY the colour driving view. System, camera analysis and
            // radar state keep running; user can now use the phone / go Home
            // (PiP small window) for music or calls.
            drivingViewDismissed = true
            exitDrivingView()
        }
        tts = TextToSpeech(this, this)
        logger = TripLogger(this)

        executor.execute {
            try {
                classifier = FogClassifier(this)
                runOnUiThread { detailText.text = "Model loaded. Log: ${logger?.path()}" }
            } catch (e: Exception) {
                runOnUiThread { statusText.text = "Model load failed: ${e.message}" }
            }
        }

        findViewById<Button>(R.id.startButton).setOnClickListener { btn ->
            livePausedForGallery = false
            running = !running
            (btn as Button).text = if (running) "ON ●" else "OFF ●"
            btn.setBackgroundResource(
                if (running) R.drawable.bg_pill_on else R.drawable.bg_pill_off
            )
            if (running) {
                // Every ON starts from a clean fog/radar state; stale dense
                // state from before OFF must not carry into the new session.
                stateMachine.reset()
                resetTheme()
                drivingViewDismissed = false
                lastAlert = "SAFE"
                statusText.text = "Starting camera…"
                requestPermissions()
                speak("VigiDrive started. ${currentMode().name.lowercase()} mode.")
            } else {
                stopSystem()
            }
        }
        findViewById<Button>(R.id.galleryButton).setOnClickListener {
            galleryPicker.launch("image/*")
        }
        findViewById<Button>(R.id.simButton).setOnClickListener { cycleSimulatedTarget() }
        selectedMode = when (modeGroup.checkedRadioButtonId) {
            R.id.modeAutomatic -> DrivingMode.AUTOMATIC
            R.id.modeMountain -> DrivingMode.MOUNTAIN
            else -> DrivingMode.HIGHWAY
        }
        modeGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedMode = when (checkedId) {
                R.id.modeAutomatic -> DrivingMode.AUTOMATIC
                R.id.modeMountain -> DrivingMode.MOUNTAIN
                else -> DrivingMode.HIGHWAY
            }
            refreshModeCards()
            sendStateToUnit()
        }
    }

    private fun currentMode(): DrivingMode = selectedMode

    private fun requestPermissions() {
        val needed = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            startCamera(); startGps()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            val previewUseCase = Preview.Builder().build().also {
                it.surfaceProvider = preview.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(executor) { proxy -> analyseFrame(proxy) }
            try {
                provider.unbindAll()
                val camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, previewUseCase, analysis
                )
                // CameraX preview has no stock-camera HDR/brightness boost and
                // looks darker; add ~+1 EV exposure compensation if supported.
                try {
                    val exposure = camera.cameraInfo.exposureState
                    if (exposure.isExposureCompensationSupported) {
                        val step = exposure.exposureCompensationStep.toDouble()
                        val wanted = if (step > 0) Math.round(1.0 / step).toInt() else 1
                        val index = wanted.coerceIn(
                            exposure.exposureCompensationRange.lower,
                            exposure.exposureCompensationRange.upper
                        )
                        camera.cameraControl.setExposureCompensationIndex(index)
                    }
                } catch (_: Exception) { }
            } catch (e: Exception) {
                statusText.text = "Camera failed: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopSystem() {
        // OFF means fully off: stop preview + analysis, clear fog/radar
        // state and tell the ESP32 unit, so reopening/restarting the app
        // never shows a live feed or stale dense-fog state while OFF.
        cameraProvider?.unbindAll()
        stopGps()
        exitDrivingView()
        drivingViewDismissed = false
        stateMachine.reset()
        resetTheme()
        lastAlert = "SAFE"
        statusText.text = "●  System OFF"
        miniStatusText.text = "VigiDrive\nSystem OFF"
        detailText.text = "Select a mode and press ON to start."
        targetLabelText.text = "🎯 TARGET • STOP 0 m"
        targetValueText.text = "0 m"
        ttcValueText.text = "-"
        speedValueText.text = "0 km/h"
        inferenceValueText.text = "- ms"
        sendStateToUnit()
    }

    private fun analyseFrame(proxy: ImageProxy) {
        try {
            val now = System.currentTimeMillis()
            if (!running || livePausedForGallery || backgroundPaused || now - lastFrameMs < 1000) return
            lastFrameMs = now
            val bitmap = proxyToBitmap(proxy) ?: return
            classifyBitmap(bitmap)
        } finally {
            proxy.close()
        }
    }

    private fun proxyToBitmap(proxy: ImageProxy): Bitmap? {
        val plane = proxy.planes.firstOrNull() ?: return null
        val width = proxy.width
        val height = proxy.height
        val rowStride = plane.rowStride
        val buffer = plane.buffer
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (rowStride == width * 4) {
            buffer.rewind()
            bitmap.copyPixelsFromBuffer(buffer)
        } else {
            val row = ByteArray(rowStride)
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                buffer.position(y * rowStride)
                buffer.get(row, 0, minOf(rowStride, buffer.remaining()))
                for (x in 0 until width) {
                    val i = x * 4
                    val r = row[i].toInt() and 0xFF
                    val g = row[i + 1].toInt() and 0xFF
                    val b = row[i + 2].toInt() and 0xFF
                    pixels[y * width + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        }
        val rotation = proxy.imageInfo.rotationDegrees
        if (rotation == 0) return bitmap
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, true)
    }

    private fun classifyAndShow(bitmap: Bitmap) = executor.execute { classifyBitmap(bitmap) }

    private fun classifyBitmap(bitmap: Bitmap) {
        if (!running) return
        val model = classifier ?: return
        val started = System.currentTimeMillis()
        val result = model.classify(bitmap)
        val latencyMs = System.currentTimeMillis() - started
        val changed = stateMachine.update(result)
        val mode = currentMode()
        if (System.currentTimeMillis() - lastSpeedMs > 5000) speedKmh = 0.0
        val stopping = SafetyMath.stoppingDistanceM(speedKmh, stateMachine.radarActive)
        val ttc = SafetyMath.ttcSeconds(simDistanceM, simClosingMs)
        val alert = if (stateMachine.radarActive) SafetyMath.alertLevel(ttc) else "SAFE"

        logger?.log(
            result, stateMachine.radarActive, mode, speedKmh, lat, lon,
            stopping, simDistanceM, simClosingMs, ttc, alert
        )
        if (changed) {
            sendStateToUnit()
            speak(
                if (stateMachine.radarActive) "Dense fog detected. Radar warning on."
                else "Fog cleared. Radar warning off."
            )
        }
        if (alert != lastAlert && (alert == "WARNING" || alert == "CRITICAL")) {
            speak("Vehicle ahead, ${simDistanceM.toInt()} metres. $alert.")
        }
        lastAlert = alert

        runOnUiThread {
            val fogName = result.label.replace('_', ' ').uppercase()
            // Text updates every frame; theme/banner colour is debounced
            // (10-frame streaks, dense via 3-frame radar rule).
            updateThemeForFrame(result.label)
            val themeIcon = when (currentTheme) {
                WeatherTheme.CLEAR -> "☀"
                WeatherTheme.LIGHT_CLOUD -> "🌥"
                WeatherTheme.DENSE -> "🌫"
                WeatherTheme.NEUTRAL -> "●"
            }
            statusText.text =
                if (stateMachine.radarActive) "⚠  DENSE FOG — RADAR ON\n$themeIcon  $fogName ${"%.0f".format(result.confidence * 100)}%"
                else "$themeIcon  $fogName ${"%.0f".format(result.confidence * 100)}% — radar standby"
            miniStatusText.text =
                "VigiDrive\n$fogName\n" + if (stateMachine.radarActive) "RADAR ON • $alert" else "Radar standby"
            drivingStatusText.text =
                if (stateMachine.radarActive) "⚠ RADAR ON" + (if (stateMachine.forcedRadar != null) " (MANUAL)" else "\nDENSE FOG") + "\n$alert"
                else "$fogName\nRadar standby"
            if (changed && stateMachine.radarActive && autoDrivingView && !drivingViewDismissed) {
                enterDrivingView()
            }
            if (changed && !stateMachine.radarActive) drivingViewDismissed = false
            detailText.text =
                "📡 Alert: $alert  •  Mode: ${mode.name}  •  Closing: $simClosingMs m/s"
            targetLabelText.text = "🎯 TARGET • STOP ${"%.0f".format(stopping)} m"
            targetValueText.text = "${simDistanceM.toInt()} m"
            ttcValueText.text = ttc?.let { "%.1f s".format(it) } ?: "-"
            speedValueText.text = "${"%.0f".format(speedKmh)} km/h"
            inferenceValueText.text = "$latencyMs ms"
        }
    }


    private fun resetTheme() {
        noFogStreak = 0
        lightFogStreak = 0
        stableTheme = WeatherTheme.NEUTRAL
        applyTheme(WeatherTheme.NEUTRAL)
    }

    private fun updateThemeForFrame(label: String) {
        if (stateMachine.radarActive) {
            // Dense + radar ON (3-frame rule / manual): safety first.
            noFogStreak = 0; lightFogStreak = 0
            applyTheme(WeatherTheme.DENSE)
            return
        }
        if (currentTheme == WeatherTheme.DENSE) {
            // Radar just turned off (8-frame rule): back to previous
            // stable theme until a new 10-frame streak forms.
            applyTheme(stableTheme)
        }
        when (label) {
            "no_fog" -> { noFogStreak++; lightFogStreak = 0 }
            "light_fog" -> { lightFogStreak++; noFogStreak = 0 }
            else -> { noFogStreak = 0; lightFogStreak = 0 }
        }
        if (noFogStreak >= 10 && stableTheme != WeatherTheme.CLEAR) {
            stableTheme = WeatherTheme.CLEAR
            applyTheme(WeatherTheme.CLEAR)
        } else if (lightFogStreak >= 10 && stableTheme != WeatherTheme.LIGHT_CLOUD) {
            stableTheme = WeatherTheme.LIGHT_CLOUD
            applyTheme(WeatherTheme.LIGHT_CLOUD)
        }
    }

    private fun applyTheme(theme: WeatherTheme) {
        if (theme == currentTheme) return
        currentTheme = theme
        // top, bottom, banner, driving-overlay colours per theme. All
        // stay dark enough for white text/cards; mode cards keep their
        // red/amber/green identity and are not recoloured.
        val target = when (theme) {
            WeatherTheme.NEUTRAL -> intArrayOf(
                Color.rgb(5, 11, 20), Color.rgb(10, 22, 38),
                Color.rgb(18, 53, 36), Color.rgb(20, 83, 45))
            WeatherTheme.CLEAR -> intArrayOf( // bright sky -> teal-green
                Color.rgb(11, 61, 102), Color.rgb(15, 81, 50),
                Color.rgb(22, 101, 52), Color.rgb(20, 83, 45))
            WeatherTheme.LIGHT_CLOUD -> intArrayOf( // grey-blue mist
                Color.rgb(51, 65, 85), Color.rgb(30, 58, 76),
                Color.rgb(113, 84, 32), Color.rgb(100, 80, 30))
            WeatherTheme.DENSE -> intArrayOf( // near-black storm, red tint
                Color.rgb(10, 5, 5), Color.rgb(42, 10, 10),
                Color.rgb(127, 29, 29), Color.rgb(153, 27, 27))
        }
        val from = intArrayOf(themeTop, themeBottom, themeBanner, themeDriving)
        themeAnimator?.cancel()
        val evaluator = ArgbEvaluator()
        themeAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 600
            addUpdateListener { anim ->
                val f = anim.animatedValue as Float
                themeTop = evaluator.evaluate(f, from[0], target[0]) as Int
                themeBottom = evaluator.evaluate(f, from[1], target[1]) as Int
                themeBanner = evaluator.evaluate(f, from[2], target[2]) as Int
                themeDriving = evaluator.evaluate(f, from[3], target[3]) as Int
                rootLayout.background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(themeTop, themeBottom)
                )
                statusText.background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(themeBanner, themeBanner)
                ).apply {
                    cornerRadius = 22f * resources.displayMetrics.density
                    setStroke(
                        (1f * resources.displayMetrics.density).toInt(),
                        Color.argb(90, 255, 255, 255)
                    )
                }
                drivingOverlay.setBackgroundColor(themeDriving)
            }
            start()
        }
    }

    private fun cycleSimulatedTarget() {
        val scenarios = listOf(
            0.0 to 0.0, 60.0 to 10.0, 25.0 to 8.0, 10.0 to 6.0
        )
        simStep = (simStep + 1) % scenarios.size
        simDistanceM = scenarios[simStep].first
        simClosingMs = scenarios[simStep].second
        Toast.makeText(
            this,
            "Simulated target: ${simDistanceM.toInt()} m, closing $simClosingMs m/s",
            Toast.LENGTH_SHORT
        ).show()
        val ttc = SafetyMath.ttcSeconds(simDistanceM, simClosingMs)
        val alert = if (stateMachine.radarActive) SafetyMath.alertLevel(ttc) else "SAFE (radar off)"
        detailText.text =
            "📡 Simulated target  •  Closing: $simClosingMs m/s  •  Alert: $alert"
        targetValueText.text = "${simDistanceM.toInt()} m"
        ttcValueText.text = ttc?.let { "%.1f s".format(it) } ?: "-"
        // Speak here too: with live frames paused for the gallery demo,
        // no classifyBitmap call follows to trigger the voice alert.
        if (alert == "WARNING" || alert == "CRITICAL") {
            speak("Vehicle ahead, ${simDistanceM.toInt()} metres. $alert.")
        }
        lastAlert = alert
        networkExecutor.execute {
            try {
                Esp32Client.sendSimulatedTarget(simDistanceM, simClosingMs)
            } catch (_: Exception) { /* unit not connected yet: Monday demo still works on phone */ }
        }
    }

    private fun sendStateToUnit() {
        val active = stateMachine.radarActive
        val mode = currentMode()
        networkExecutor.execute {
            try {
                Esp32Client.sendFogState(active, mode)
            } catch (_: Exception) { /* join the VigiDrive hotspot to reach the unit */ }
        }
    }

    private fun startGps() {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val manager = getSystemService(LocationManager::class.java) ?: return
        locationManager = manager
        // Re-register cleanly so repeated ON presses don't stack listeners.
        try { manager.removeUpdates(locationListener) } catch (_: Exception) { }
        // GPS for accurate speed outdoors + NETWORK so there is still a
        // fix indoors / in town where GPS alone never locks. Callbacks on
        // the main looper so the speed box can update live.
        for (provider in listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        )) {
            try {
                if (manager.isProviderEnabled(provider)) {
                    manager.requestLocationUpdates(
                        provider, 1000L, 0f, locationListener,
                        Looper.getMainLooper()
                    )
                }
            } catch (_: Exception) { }
        }
        // Seed from a fresh last-known fix so speed shows immediately.
        try {
            val last = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            ).mapNotNull { manager.getLastKnownLocation(it) }
                .maxByOrNull { it.time }
            if (last != null && last.hasSpeed() &&
                System.currentTimeMillis() - last.time < 30000
            ) {
                lat = last.latitude; lon = last.longitude
                val kmh = last.speed * 3.6
                speedKmh = if (kmh < 2.0) 0.0 else kmh
                lastSpeedMs = System.currentTimeMillis()
                updateSpeedUi()
            }
        } catch (_: Exception) { }
        speedHandler.removeCallbacks(staleSpeedCheck)
        speedHandler.postDelayed(staleSpeedCheck, 1000)
    }

    private fun stopGps() {
        try { locationManager?.removeUpdates(locationListener) }
        catch (_: Exception) { }
        speedHandler.removeCallbacks(staleSpeedCheck)
        speedKmh = 0.0
        lastSpeedMs = 0L
        prevLocation = null
    }

    /** Speed from distance/time when a fix has no speed field. */
    private fun derivedSpeedKmh(location: Location): Double? {
        val prev = prevLocation ?: return null
        val dtSec = (location.time - prev.time) / 1000.0
        if (dtSec < 0.5 || dtSec > 10.0) return null
        if (location.hasAccuracy() && location.accuracy > 50f) return null
        return prev.distanceTo(location) / dtSec * 3.6
    }

    /** Live speed + stopping-distance boxes, called on every GPS fix. */
    private fun updateSpeedUi() {
        if (!running) return
        val stopping = SafetyMath.stoppingDistanceM(
            speedKmh, stateMachine.radarActive
        )
        speedValueText.text = "${"%.0f".format(speedKmh)} km/h"
        targetLabelText.text = "🎯 TARGET • STOP ${"%.0f".format(stopping)} m"
    }

    private fun speak(text: String) {
        if (!voiceEnabled) return
        tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "vigidrive")
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts?.language = Locale.US
    }

    private fun enterDrivingView() {
        if (drivingOverlay.visibility == View.VISIBLE) return
        (preview.parent as? ViewGroup)?.removeView(preview)
        preview.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        miniPreviewContainer.addView(preview)
        showOverlay(drivingOverlay)
    }

    private fun exitDrivingView() {
        if (drivingOverlay.visibility != View.VISIBLE) return
        (preview.parent as? ViewGroup)?.removeView(preview)
        preview.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        // Return to wherever the feed lives now: floating (scrolled) or full.
        if (floatingPreview) floatingPreviewContainer.addView(preview)
        else previewContainer.addView(preview)
        hideOverlay(drivingOverlay)
    }

    private fun showOverlay(view: View) {
        view.animate().cancel()
        view.visibility = View.VISIBLE
        view.alpha = 0f
        view.translationY = 28f * resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f).setDuration(300).start()
    }

    private fun hideOverlay(view: View) {
        view.animate().cancel()
        view.animate().alpha(0f)
            .translationY(28f * resources.displayMetrics.density)
            .setDuration(260)
            .withEndAction {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationY = 0f
            }.start()
    }

    private fun refreshModeCards() {
        val checked = modeGroup.checkedRadioButtonId
        fun card(id: Int, on: Int, off: Int) {
            findViewById<View>(id).setBackgroundResource(if (checked == id) on else off)
        }
        card(R.id.modeHighway, R.drawable.bg_mode_highway_on, R.drawable.bg_mode_highway_off)
        card(R.id.modeAutomatic, R.drawable.bg_mode_automatic_on, R.drawable.bg_mode_automatic_off)
        card(R.id.modeMountain, R.drawable.bg_mode_mountain_on, R.drawable.bg_mode_mountain_off)
    }

    private fun setupScrollBehaviour() {
        val density = resources.displayMetrics.density
        // Hysteresis band: float only well past the camera card, restore
        // only near the very top, so the two never fight each other.
        val floatThreshold = (200 * density).toInt()
        val restoreThreshold = (60 * density).toInt()
        mainScroll.setOnScrollChangeListener { _, _, scrollY, _, _ ->
            val dy = scrollY - lastScrollY
            lastScrollY = scrollY
            if (drivingOverlay.visibility == View.VISIBLE) return@setOnScrollChangeListener
            if (!floatingPreview && scrollY > floatThreshold) setFloatingPreview(true)
            else if (floatingPreview && scrollY < restoreThreshold) setFloatingPreview(false)
            // Bottom bar follows scroll DIRECTION only; it never changes
            // content height, so it cannot cause scroll snap-back.
            if (dy > 14 && scrollY > floatThreshold) setBottomBarHidden(true)
            else if (dy < -14 || scrollY < restoreThreshold) setBottomBarHidden(false)
        }
        setupFloatingDrag()
    }

    /**
     * Draggable floating feed: drag anywhere (clamped on screen), release
     * snaps to the nearest side edge; a plain tap scrolls back to top and
     * restores the full feed. Touch is handled on the PreviewView itself
     * because it is the topmost child and would otherwise eat the events.
     */
    private fun setupFloatingDrag() {
        var downRawX = 0f; var downRawY = 0f
        var startTx = 0f; var startTy = 0f
        var dragging = false
        preview.setOnTouchListener { _, event ->
            if (!floatingPreview || drivingOverlay.visibility == View.VISIBLE) {
                return@setOnTouchListener false
            }
            val density = resources.displayMetrics.density
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    floatingPreviewContainer.animate().cancel()
                    downRawX = event.rawX; downRawY = event.rawY
                    startTx = floatingPreviewContainer.translationX
                    startTy = floatingPreviewContainer.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging &&
                        (Math.abs(dx) > 10 * density || Math.abs(dy) > 10 * density)
                    ) dragging = true
                    if (dragging) {
                        val c = floatingPreviewContainer
                        val root = rootLayout
                        // Clamp so the whole window stays on screen.
                        val minTx = (10 * density) - c.left
                        val maxTx = (root.width - c.width - 10 * density) - c.left
                        val minTy = (10 * density) - c.top
                        val maxTy = (root.height - c.height - 10 * density) - c.top
                        c.translationX = (startTx + dx).coerceIn(minTx, maxTx)
                        c.translationY = (startTy + dy).coerceIn(minTy, maxTy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) {
                        // Tap: back to top, full feed restores via scroll.
                        mainScroll.smoothScrollTo(0, 0)
                    } else {
                        // Snap to nearest side edge, keep vertical place.
                        val c = floatingPreviewContainer
                        val centreX = c.left + c.translationX + c.width / 2f
                        val snapTx = if (centreX < rootLayout.width / 2f) {
                            (10 * density) - c.left
                        } else {
                            (rootLayout.width - c.width - 10 * density) - c.left
                        }
                        c.animate().translationX(snapTx).setDuration(280)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun setBottomBarHidden(hidden: Boolean) {
        if (hidden == bottomBarHidden) return
        bottomBarHidden = hidden
        bottomBar.animate().cancel()
        bottomBar.animate()
            .translationY(if (hidden) bottomBar.height.toFloat() + 40f * resources.displayMetrics.density else 0f)
            .alpha(if (hidden) 0f else 1f)
            .setDuration(300)
            .start()
    }

    private fun setFloatingPreview(floating: Boolean) {
        if (floating == floatingPreview) return
        floatingPreview = floating
        // v9 ROOT-CAUSE FIX for scroll snap-back: v8 animated the preview
        // slot height 300dp -> 0 while scrolled, shrinking total content
        // height; ScrollView then clamped scrollY to the new maximum and
        // the page jumped back up on finger release. The slot height now
        // NEVER changes (placeholder card shows instead), so content
        // height is constant and scroll position is stable.
        if (floating) {
            (preview.parent as? ViewGroup)?.removeView(preview)
            preview.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            floatingPreviewContainer.addView(preview)
            // Default position: top-right (layout gravity), reset any
            // previous drag offset.
            floatingPreviewContainer.translationX = 0f
            floatingPreviewContainer.translationY = 0f
            floatingPreviewContainer.visibility = View.VISIBLE
            floatingPreviewContainer.alpha = 0f
            floatingPreviewContainer.scaleX = 0.85f
            floatingPreviewContainer.scaleY = 0.85f
            floatingPreviewContainer.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(320)
                .setInterpolator(DecelerateInterpolator()).start()
        } else {
            (preview.parent as? ViewGroup)?.removeView(preview)
            preview.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            previewContainer.addView(preview)
            floatingPreviewContainer.animate().alpha(0f).scaleX(0.85f).scaleY(0.85f)
                .setDuration(260)
                .withEndAction {
                    floatingPreviewContainer.visibility = View.GONE
                    floatingPreviewContainer.translationX = 0f
                    floatingPreviewContainer.translationY = 0f
                }
                .start()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // WhatsApp-style small window when leaving the app while running.
        // Radar state is held by the ESP32 unit; classification freezes
        // until return, so dense-fog radar does not shut down in background.
        if (running && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                enterPictureInPictureMode(
                    PictureInPictureParams.Builder()
                        .setAspectRatio(Rational(16, 9))
                        .build()
                )
            } catch (_: Exception) { }
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        mainScroll.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        bottomBar.visibility = if (isInPictureInPictureMode) View.GONE else View.VISIBLE
        if (isInPictureInPictureMode) floatingPreviewContainer.visibility = View.GONE
        else if (floatingPreview) floatingPreviewContainer.visibility = View.VISIBLE
        miniStatusText.visibility = if (isInPictureInPictureMode) View.VISIBLE else View.GONE
        backgroundPaused = isInPictureInPictureMode
        if (isInPictureInPictureMode) sendStateToUnit()
    }

    override fun onPause() {
        super.onPause()
        if (running && !isInPictureInPictureMode) {
            // Phone in use / app in background: freeze current fog state and
            // hold radar state on the unit instead of letting it time out.
            backgroundPaused = true
            sendStateToUnit()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isInPictureInPictureMode) backgroundPaused = false
    }

    override fun onDestroy() {
        stopGps()
        tts?.shutdown()
        executor.shutdown()
        networkExecutor.shutdown()
        super.onDestroy()
    }
}
