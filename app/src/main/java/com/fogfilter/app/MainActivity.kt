package com.fogfilter.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.util.Size
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity(), FogRenderer.Listener {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: FogRenderer
    private lateinit var prefs: SharedPreferences
    private lateinit var settings: FogSettings

    private lateinit var overlay: View
    private lateinit var status: TextView
    private lateinit var btnCompare: TextView
    private lateinit var btnView: TextView
    private lateinit var btnAdjust: TextView
    private lateinit var adjustPanel: View
    private lateinit var compareLabel: View
    private lateinit var sliderContainer: LinearLayout
    private lateinit var presetRow: LinearLayout
    private val presetChips = mutableListOf<TextView>()
    private var modeChip: TextView? = null
    private val sliders = mutableListOf<Triple<SeekBar, TextView, (FogSettings) -> Float>>()
    private var autoSwitch: SwitchCompat? = null

    private var compare = false
    private var cameraProvider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var camera: Camera? = null
    private var surfaceTexture: SurfaceTexture? = null
    private var hasPermission = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            hasPermission = granted
            if (granted) startCamera()
            else Toast.makeText(this, R.string.permission_needed, Toast.LENGTH_LONG).show()
        }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) = updateRotation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        prefs = getSharedPreferences("fogfilter", Context.MODE_PRIVATE)
        settings = FogSettings.load(prefs)
        fitView = prefs.getBoolean("fitView", false)

        overlay = findViewById(R.id.overlay)
        status = findViewById(R.id.status)
        btnCompare = findViewById(R.id.btnCompare)
        btnView = findViewById(R.id.btnView)
        btnAdjust = findViewById(R.id.btnAdjust)
        adjustPanel = findViewById(R.id.adjustPanel)
        compareLabel = findViewById(R.id.compareLabel)
        sliderContainer = findViewById(R.id.sliderContainer)
        presetRow = findViewById(R.id.presetRow)

        ViewCompat.setOnApplyWindowInsetsListener(overlay) { v, insets ->
            val i = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(i.left, i.top, i.right, i.bottom)
            insets
        }

        renderer = FogRenderer(this)
        glView = findViewById(R.id.glView)
        glView.setEGLContextClientVersion(2)
        glView.preserveEGLContextOnPause = true
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY

        buildControls()
        setupGestures()
        applySettings()

        if (!prefs.getBoolean("safetyAccepted", false)) showSafetyNotice()

        hasPermission = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    override fun onStart() {
        super.onStart()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
    }

    override fun onStop() {
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        glView.onResume()
    }

    override fun onPause() {
        glView.onPause()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateRotation()
    }

    // ---- Camera ---------------------------------------------------------------------------

    override fun onSurfaceTextureCreated(surfaceTexture: SurfaceTexture) {
        surfaceTexture.setOnFrameAvailableListener { glView.requestRender() }
        runOnUiThread {
            this.surfaceTexture = surfaceTexture
            startCamera()
        }
    }

    private fun startCamera() {
        if (!hasPermission || surfaceTexture == null) return
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val selector = ResolutionSelector.Builder()
            // 4:3 is the native sensor shape on almost all phones: the widest field of view.
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(1920, 1440),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                )
            )
            .build()
        val p = Preview.Builder()
            .setResolutionSelector(selector)
            .setTargetRotation(displayRotation())
            .build()
        p.setSurfaceProvider(ContextCompat.getMainExecutor(this)) { provideSurface(it) }
        try {
            provider.unbindAll()
            camera = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, p)
            preview = p
            updateRotation()
        } catch (e: Exception) {
            Toast.makeText(this, "Camera error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun provideSurface(request: SurfaceRequest) {
        val st = surfaceTexture
        if (st == null) {
            request.willNotProvideSurface()
            return
        }
        val res = request.resolution
        renderer.bufferWidth = res.width
        renderer.bufferHeight = res.height
        request.setTransformationInfoListener(ContextCompat.getMainExecutor(this)) { info ->
            updateRotation()
        }
        st.setDefaultBufferSize(res.width, res.height)
        val surface = Surface(st)
        request.provideSurface(surface, ContextCompat.getMainExecutor(this)) { surface.release() }
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int =
        (if (android.os.Build.VERSION.SDK_INT >= 30) display?.rotation
        else windowManager.defaultDisplay.rotation) ?: Surface.ROTATION_0

    /** Re-derives the image rotation from the current display orientation. */
    private fun updateRotation() {
        val rotation = displayRotation()
        preview?.targetRotation = rotation
        camera?.cameraInfo?.let { renderer.sensorToDisplay = it.getSensorRotationDegrees(rotation) }
        glView.requestRender()
    }

    // ---- Gestures -------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                val zs = cam.cameraInfo.zoomState.value ?: return false
                val ratio = (zs.zoomRatio * detector.scaleFactor)
                    .coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                cam.cameraControl.setZoomRatio(ratio)
                showStatus("Zoom ${"%.1f".format(ratio)}x")
                return true
            }
        })
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (compare) {
                    // Move the compare divider to the tapped position.
                    compareSplit = (e.x / glView.width).coerceIn(0.05f, 0.95f)
                    applySettings()
                } else {
                    overlay.visibility = if (overlay.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                overlay.visibility = if (overlay.visibility == View.VISIBLE) View.INVISIBLE else View.VISIBLE
                return true
            }
        })
        glView.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (!scale.isInProgress) tap.onTouchEvent(ev)
            if (compare && ev.actionMasked == MotionEvent.ACTION_MOVE && ev.pointerCount == 1) {
                compareSplit = (ev.x / glView.width).coerceIn(0.05f, 0.95f)
                applySettings()
            }
            true
        }
    }

    private var compareSplit = 0.5f
    private var fitView = false

    // ---- Controls -------------------------------------------------------------------------

    private fun buildControls() {
        for (preset in FogSettings.PRESETS) {
            val chip = makeChip(preset.preset) {
                val mode = preset.copy()
                settings = mode
                syncControls()
                applySettings()
            }
            presetChips += chip
            presetRow.addView(chip)
        }
        modeChip = makeChip("") {
            val modes = ColorMode.entries
            settings.mode = modes[(settings.mode.ordinal + 1) % modes.size]
            settings.preset = "Custom"
            syncControls()
            applySettings()
        }
        presetRow.addView(modeChip)

        btnCompare.setOnClickListener {
            compare = !compare
            compareSplit = 0.5f
            btnCompare.isSelected = compare
            compareLabel.visibility = if (compare) View.VISIBLE else View.GONE
            applySettings()
        }
        btnView.setOnClickListener {
            fitView = !fitView
            prefs.edit().putBoolean("fitView", fitView).apply()
            syncChips()
            applySettings()
        }
        btnAdjust.setOnClickListener {
            val show = adjustPanel.visibility != View.VISIBLE
            adjustPanel.visibility = if (show) View.VISIBLE else View.GONE
            btnAdjust.isSelected = show
        }

        addSlider("Fog removal", { it.dehaze }) { s, v -> s.dehaze = v }
        addSlider("Local contrast", { it.detail }) { s, v -> s.detail = v }
        addSlider("Sharpen", { it.sharpen }) { s, v -> s.sharpen = v }
        addSlider("Brightness", { it.brightness }) { s, v -> s.brightness = v }
        addSlider("Shadow lift", { it.shadows }) { s, v -> s.shadows = v }
        addSlider("Edge highlight", { it.edges }) { s, v -> s.edges = v }

        val sw = SwitchCompat(this).apply {
            text = "Auto exposure"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
            setPadding(0, dp(8), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (checked != settings.autoExposure) {
                    settings.autoExposure = checked
                    settings.preset = "Custom"
                    syncControls()
                    applySettings()
                }
            }
        }
        autoSwitch = sw
        sliderContainer.addView(sw)

        sliderContainer.addView(TextView(this).apply {
            text = "Pinch to zoom · Tap to hide controls · In Compare, drag to move the divider · View: Fit shows the whole camera frame"
            setTextColor(0x99FFFFFF.toInt())
            textSize = 12f
            setPadding(0, dp(10), 0, 0)
        })
        syncControls()
    }

    private fun addSlider(label: String, get: (FogSettings) -> Float, set: (FogSettings, Float) -> Unit) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        row.addView(TextView(this).apply {
            text = label
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 14f
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(this).apply {
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.amber))
            textSize = 14f
        }
        row.addView(value)
        val bar = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    set(settings, progress / 100f)
                    value.text = "$progress"
                    settings.preset = "Custom"
                    syncChips()
                    applySettings()
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        sliderContainer.addView(row)
        sliderContainer.addView(bar)
        sliders += Triple(bar, value, get)
    }

    private fun makeChip(text: String, onClick: () -> Unit): TextView =
        TextView(this, null, 0, R.style.Chip).apply {
            this.text = text
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(4); marginEnd = dp(4) }
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun syncControls() {
        for ((bar, value, get) in sliders) {
            val v = (get(settings) * 100).roundToInt()
            bar.progress = v
            value.text = "$v"
        }
        autoSwitch?.isChecked = settings.autoExposure
        syncChips()
    }

    private fun syncChips() {
        for (chip in presetChips) chip.isSelected = chip.text == settings.preset
        modeChip?.text = "Colour: ${settings.mode.label}"
        btnView.setText(if (fitView) R.string.view_fit else R.string.view_fill)
    }

    private fun applySettings() {
        renderer.params = settings.toParams(if (compare) compareSplit else 0f, fitView)
        glView.requestRender()
        settings.save(prefs)
        showStatus(settings.preset)
    }

    private fun showStatus(text: String) {
        status.text = text
    }

    private fun showSafetyNotice() {
        AlertDialog.Builder(this)
            .setTitle(R.string.safety_title)
            .setMessage(R.string.safety_body)
            .setCancelable(false)
            .setPositiveButton(R.string.safety_ok) { _, _ ->
                prefs.edit().putBoolean("safetyAccepted", true).apply()
            }
            .show()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).roundToInt()
}
