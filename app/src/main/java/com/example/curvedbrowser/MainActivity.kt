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
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

class MainActivity : Activity(), SensorEventListener {

    companion object {
        private const val HOME = "https://duckduckgo.com"

        /** Flip to true if the curved screen stays black on your phone (slower, but more compatible). */
        private const val SOFTWARE_CANVAS = false

        /** Page pixels scrolled per pixel of finger drag. */
        private const val SCROLL_GAIN = 2.0f

        private const val DEF_ARC_DEG = 100
        private const val DEF_HEIGHT = 2.95f
        private const val DEF_RADIUS = 3.0f
        private const val DEF_CSS_W = 1024
    }

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CurvedScreenRenderer
    private lateinit var webView: WebView
    private lateinit var urlBar: EditText
    private lateinit var panel: LinearLayout
    private lateinit var sbWidth: SeekBar
    private lateinit var sbHeight: SeekBar
    private lateinit var sbDistance: SeekBar
    private lateinit var sbZoom: SeekBar
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null

    // screen settings
    private var arcDeg = DEF_ARC_DEG
    private var height = DEF_HEIGHT
    private var radius = DEF_RADIUS
    private var cssW = DEF_CSS_W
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

    // touch handling
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragging = false
    private var anchorX = 0f
    private var anchorY = 0f
    private var gestureDownTime = 0L
    private var touchSlop = 0

    @SuppressLint("ClickableViewAccessibility", "SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val density = resources.displayMetrics.density
        loadPrefs()
        computePageSize()

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        val root = FrameLayout(this)

        // The real WebView sits underneath the opaque GL view; we paint it into a texture ourselves.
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
        pushShape()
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

        // toolbar: back, address, go, settings, recenter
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
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            addView(toolButton("◀") { goBack() })
            addView(urlBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(toolButton("Go") { go() })
            addView(toolButton("⚙") { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE })
            addView(toolButton("⟲") { recenterRequested = true })
        }

        // screen settings panel
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            val pad = (10 * density).toInt()
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }
        sbWidth = addSlider("Width", 140, arcDeg - 40, { "${40 + it}°" }) {
            arcDeg = 40 + it; pushShape()
        }
        sbHeight = addSlider("Height", 40, ((height - 1f) * 10f).toInt(), { "%.1f".format(1f + it * 0.1f) }) {
            height = 1f + it * 0.1f; pushShape()
        }
        sbDistance = addSlider("Distance", 45, ((radius - 1.5f) * 10f).toInt(), { "%.1f".format(1.5f + it * 0.1f) }) {
            radius = 1.5f + it * 0.1f; pushShape()
        }
        sbZoom = addSlider("Page width", 40, (cssW - 640) / 32, { "${640 + it * 32} px" }) {
            cssW = 640 + it * 32
        }
        panel.addView(Button(this).apply {
            text = "Reset to default"
            setTextColor(Color.WHITE)
            setOnClickListener { resetSettings() }
        })

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(panel, LinearLayout.LayoutParams((340 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(
            top,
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

    /** Adds a labelled slider to [panel]. [onChange] runs live; the page is re-laid out on release. */
    private fun addSlider(
        title: String,
        max: Int,
        start: Int,
        fmt: (Int) -> String,
        onChange: (Int) -> Unit
    ): SeekBar {
        val label = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            text = title + ": " + fmt(start)
        }
        val sb = SeekBar(this)
        sb.max = max
        sb.progress = start.coerceIn(0, max)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                label.text = title + ": " + fmt(p)
                if (fromUser) onChange(p)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                applyPageSize()
                savePrefs()
            }
        })
        panel.addView(label)
        panel.addView(sb)
        return sb
    }

    // ---- screen settings -----------------------------------------------------------------

    private fun pushShape() {
        renderer.setShape(radius, Math.toRadians(arcDeg.toDouble()).toFloat(), height)
    }

    /** Page size in pixels so the page keeps the same aspect ratio as the physical curved screen. */
    private fun computePageSize() {
        val d = resources.displayMetrics.density
        val arcLen = radius * Math.toRadians(arcDeg.toDouble()).toFloat()
        var w = (cssW * d).toInt().coerceIn(256, 4096)
        var h = (w * height / arcLen).toInt()
        if (h > 4096) {
            w = (w * 4096f / h).toInt()
            h = 4096
        }
        pageW = w
        pageH = h.coerceAtLeast(200)
    }

    private fun applyPageSize() {
        computePageSize()
        webView.layoutParams = FrameLayout.LayoutParams(pageW, pageH)
        renderer.setBufferSize(pageW, pageH)
    }

    private fun resetSettings() {
        arcDeg = DEF_ARC_DEG
        height = DEF_HEIGHT
        radius = DEF_RADIUS
        cssW = DEF_CSS_W
        sbWidth.progress = arcDeg - 40
        sbHeight.progress = ((height - 1f) * 10f).toInt()
        sbDistance.progress = ((radius - 1.5f) * 10f).toInt()
        sbZoom.progress = (cssW - 640) / 32
        pushShape()
        applyPageSize()
        savePrefs()
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        arcDeg = p.getInt("arcDeg", DEF_ARC_DEG).coerceIn(40, 180)
        height = p.getFloat("height", DEF_HEIGHT).coerceIn(1f, 5f)
        radius = p.getFloat("radius", DEF_RADIUS).coerceIn(1.5f, 6f)
        cssW = p.getInt("cssW", DEF_CSS_W).coerceIn(640, 1920)
    }

    private fun savePrefs() {
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
            .putInt("arcDeg", arcDeg).putFloat("height", height)
            .putFloat("radius", radius).putInt("cssW", cssW).apply()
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
                // buffers are recycled, so wipe leftovers or old frames ghost through
                canvas.drawColor(Color.BLACK)
                webView.draw(canvas)
            } finally {
                s.unlockCanvasAndPost(canvas)
            }
        } catch (e: Exception) {
            // surface was replaced or torn down; the next frame will recover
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
        val r = renderer.radius
        val arc = renderer.arc
        val h = renderer.height
        // ray through the screen centre, in room coordinates = -(third row of the view rotation)
        val dx = -v[2]
        val dy = -v[6]
        val dz = -v[10]
        val theta = atan2(dx, -dz)
        if (abs(theta) > arc / 2) return null
        val horiz = hypot(dx, dz)
        if (horiz < 1e-4f) return null
        val y = dy / horiz * r
        if (abs(y) > h / 2) return null
        val px = (theta / arc + 0.5f) * pageW
        val py = (0.5f - y / h) * pageH
        return Pair(px, py)
    }

    private fun sendToPage(action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(gestureDownTime, SystemClock.uptimeMillis(), action, x, y, 0)
        ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(ev)
        ev.recycle()
    }

    /**
     * Scrolls whatever scrollable element is under (px, py) using JavaScript, which is more
     * reliable than faking touch drags into a WebView that is hidden behind the GL view.
     * Finger delta is in screen pixels; positive dy (finger down) scrolls the page up.
     */
    private fun scrollPage(px: Float, py: Float, fingerDx: Float, fingerDy: Float) {
        val d = resources.displayMetrics.density
        val cx = px / d
        val cy = py / d
        val sx = -fingerDx / d * SCROLL_GAIN
        val sy = -fingerDy / d * SCROLL_GAIN
        val js = "(function(x,y,dx,dy){" +
            "var el=document.elementFromPoint(x,y);" +
            "while(el&&el!==document.body&&el!==document.documentElement){" +
            "var s=getComputedStyle(el);" +
            "var cy=(s.overflowY=='auto'||s.overflowY=='scroll')&&el.scrollHeight>el.clientHeight;" +
            "var cx=(s.overflowX=='auto'||s.overflowX=='scroll')&&el.scrollWidth>el.clientWidth;" +
            "if(cy||cx){el.scrollBy(cx?dx:0,cy?dy:0);return;}" +
            "el=el.parentElement;}" +
            "window.scrollBy(dx,dy);})($cx,$cy,$sx,$sy);"
        webView.evaluateJavascript(js, null)
    }

    /** Tap = click where you are looking. Drag = scroll the page under the reticle. */
    private fun onGlTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y
                lastX = e.x; lastY = e.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && hypot(e.x - downX, e.y - downY) > touchSlop) {
                    val p = reticlePixel() ?: return
                    anchorX = p.first; anchorY = p.second
                    dragging = true
                    lastX = e.x; lastY = e.y
                } else if (dragging) {
                    scrollPage(anchorX, anchorY, e.x - lastX, e.y - lastY)
                    lastX = e.x; lastY = e.y
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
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
            MotionEvent.ACTION_CANCEL -> dragging = false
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
