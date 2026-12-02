package com.example.curvedbrowser

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

class MainActivity : Activity(), SensorEventListener {

    companion object {
        /** Page size in CSS pixels. The WebView is sized to this * screen density. */
        private const val CSS_W = 1024
        private const val CSS_H = 576
        private const val HOME = "https://duckduckgo.com"

        /** Flip to true if the curved screen stays black on your phone (slower, but more compatible). */
        private const val SOFTWARE_CANVAS = false
    }

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CurvedScreenRenderer
    private lateinit var webView: WebView
    private lateinit var urlBar: EditText
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null

    private var pageW = 0
    private var pageH = 0

    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var surface: Surface? = null
    private var drawing = false

    // head tracking
    private val rot = FloatArray(16)
    private val remapped = FloatArray(16)
    private val ry = FloatArray(16)
    private val tmp = FloatArray(16)
    // transpose of the ENU -> OpenGL basis change, column-major
    private val ct = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, -1f, 0f, 0f,
        0f, 0f, 0f, 1f
    )
    private var yaw = 0f
    @Volatile private var recenterRequested = true

    // touch -> page mapping
    private var downX = 0f
    private var downY = 0f
    private var dragging = false
    private var dragAnchorX = 0f
    private var dragAnchorY = 0f
    private var dragLastX = 0f
    private var dragLastY = 0f
    private var gestureDownTime = 0L
    private var touchSlop = 0

    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        val density = resources.displayMetrics.density
        pageW = (CSS_W * density).toInt()
        pageH = (CSS_H * density).toInt()

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        val root = FrameLayout(this)

        // The real WebView. It sits underneath the GL view (which is opaque and covers it);
        // we paint it into a texture ourselves every frame.
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != null && !urlBar.hasFocus()) urlBar.setText(url)
                }
            }
        }
        root.addView(webView, FrameLayout.LayoutParams(pageW, pageH))

        renderer = CurvedScreenRenderer(pageW, pageH) { s ->
            surface = s
            ui.post { startDrawing() }
        }
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            setOnTouchListener { _, e -> onGlTouch(e); true }
        }
        root.addView(
            glView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // gaze reticle in the middle of the view
        val dotSize = (14 * density).toInt()
        val reticle = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(40, 255, 255, 255))
                setStroke((2 * density).toInt(), Color.argb(230, 255, 255, 255))
            }
        }
        root.addView(reticle, FrameLayout.LayoutParams(dotSize, dotSize, Gravity.CENTER))

        // small toolbar: back, address, go, recenter
        urlBar = EditText(this).apply {
            setSingleLine(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            hint = "Search or enter address"
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO) { go(); true } else false
            }
        }
        val back = toolButton("◀") { goBack() }
        val goBtn = toolButton("Go") { go() }
        val center = toolButton("⟲") { recenterRequested = true }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            addView(back)
            addView(urlBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(goBtn)
            addView(center)
        }
        root.addView(
            bar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )

        setContentView(root)
        webView.loadUrl(HOME)
    }

    private fun toolButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        minWidth = 0
        minimumWidth = 0
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.TRANSPARENT)
        setOnClickListener { onClick() }
    }

    // ---- navigation ----------------------------------------------------------------------

    private fun go() {
        val t = urlBar.text.toString().trim()
        if (t.isEmpty()) return
        val url = when {
            t.startsWith("http://") || t.startsWith("https://") -> t
            t.contains(" ") || !t.contains(".") -> "https://duckduckgo.com/?q=" + Uri.encode(t)
            else -> "https://$t"
        }
        webView.loadUrl(url)
        urlBar.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(urlBar.windowToken, 0)
    }

    private fun goBack() {
        if (webView.canGoBack()) webView.goBack()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    // ---- WebView -> texture --------------------------------------------------------------

    private val drawRunnable = object : Runnable {
        override fun run() {
            paintWebViewIntoSurface()
            if (drawing) ui.postDelayed(this, 33) // ~30 fps
        }
    }

    private fun startDrawing() {
        if (drawing) return
        drawing = true
        ui.post(drawRunnable)
    }

    private fun stopDrawing() {
        drawing = false
        ui.removeCallbacks(drawRunnable)
    }

    private fun paintWebViewIntoSurface() {
        val s = surface ?: return
        if (!s.isValid) return
        try {
            val canvas = if (SOFTWARE_CANVAS || android.os.Build.VERSION.SDK_INT < 23) s.lockCanvas(null)
            else s.lockHardwareCanvas()
            try {
                webView.draw(canvas)
            } finally {
                s.unlockCanvasAndPost(canvas)
            }
        } catch (e: Exception) {
            // surface was torn down while pausing/resuming; the next frame will recover
        }
    }

    // ---- head tracking -------------------------------------------------------------------

    @Suppress("DEPRECATION")
    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rot, e.values)
        if (windowManager.defaultDisplay.rotation == Surface.ROTATION_270) {
            SensorManager.remapCoordinateSystem(rot, SensorManager.AXIS_MINUS_Y, SensorManager.AXIS_X, remapped)
        } else {
            SensorManager.remapCoordinateSystem(rot, SensorManager.AXIS_Y, SensorManager.AXIS_MINUS_X, remapped)
        }

        if (recenterRequested) {
            // heading of the camera's forward vector in OpenGL world coordinates
            yaw = atan2(-remapped[2], -remapped[6])
            recenterRequested = false
        }
        Matrix.setRotateM(ry, 0, -Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
        // remapped (row-major) read as column-major is R^T; view = R^T * C^T * Ry(-yaw)
        Matrix.multiplyMM(tmp, 0, remapped, 0, ct, 0)
        val view = FloatArray(16)
        Matrix.multiplyMM(view, 0, tmp, 0, ry, 0)
        renderer.viewMatrix = view
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---- gaze + touch -> page coordinates ------------------------------------------------

    /** Where the centre reticle hits the curved screen, in WebView pixels, or null if off-screen. */
    private fun reticlePixel(): Pair<Float, Float>? {
        val v = renderer.viewMatrix
        // ray through the screen centre, in room coordinates = -(third row of the view rotation)
        val dx = -v[2]
        val dy = -v[6]
        val dz = -v[10]
        val theta = atan2(dx, -dz)
        if (abs(theta) > CurvedScreenRenderer.ARC / 2) return null
        val horiz = hypot(dx, dz)
        if (horiz < 1e-4f) return null
        val y = dy / horiz * CurvedScreenRenderer.RADIUS
        if (abs(y) > CurvedScreenRenderer.SCREEN_H / 2) return null
        val px = (theta / CurvedScreenRenderer.ARC + 0.5f) * pageW
        val py = (0.5f - y / CurvedScreenRenderer.SCREEN_H) * pageH
        return Pair(px, py)
    }

    private fun sendToPage(action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(gestureDownTime, SystemClock.uptimeMillis(), action, x, y, 0)
        ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /** Tap = click where you are looking. Drag = scroll the page under the reticle. */
    private fun onGlTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                val dy = e.y - downY
                if (!dragging && hypot(dx, dy) > touchSlop) {
                    val p = reticlePixel() ?: return
                    dragging = true
                    dragAnchorX = p.first; dragAnchorY = p.second
                    gestureDownTime = SystemClock.uptimeMillis()
                    sendToPage(MotionEvent.ACTION_DOWN, dragAnchorX, dragAnchorY)
                }
                if (dragging) {
                    dragLastX = (dragAnchorX + dx).coerceIn(1f, pageW - 1f)
                    dragLastY = (dragAnchorY + dy).coerceIn(1f, pageH - 1f)
                    sendToPage(MotionEvent.ACTION_MOVE, dragLastX, dragLastY)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    sendToPage(MotionEvent.ACTION_UP, dragLastX, dragLastY)
                    dragging = false
                } else {
                    val p = reticlePixel() ?: return
                    gestureDownTime = SystemClock.uptimeMillis()
                    sendToPage(MotionEvent.ACTION_DOWN, p.first, p.second)
                    ui.postDelayed({ sendToPage(MotionEvent.ACTION_UP, p.first, p.second) }, 60)
                    urlBar.clearFocus()
                    webView.requestFocus()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    sendToPage(MotionEvent.ACTION_CANCEL, dragLastX, dragLastY)
                    dragging = false
                }
            }
        }
    }

    // ---- lifecycle -----------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        glView.onResume()
        webView.onResume()
        rotationSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        recenterRequested = true
        if (surface != null) startDrawing()
    }

    override fun onPause() {
        stopDrawing()
        sensorManager.unregisterListener(this)
        webView.onPause()
        glView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
