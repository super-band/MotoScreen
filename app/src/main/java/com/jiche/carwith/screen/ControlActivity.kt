package com.jiche.carwith.screen

import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.math.abs

/**
 * Immersive in-app controller. It is deliberately a normal Activity, not an overlay:
 * Car+ stays alive behind our local CarLife head-unit loopback and the Surface remains
 * in our own process when the phone display is turned off.
 */
class ControlActivity : Activity() {
    private lateinit var preview: TextureView
    private var previewSurface: Surface? = null
    private lateinit var fps: TextView
    private var attached = false
    private var lastX = 0
    private var lastY = 0
    private var edgeSwipeTracking = false
    private var edgeSwipeDirection = 0
    private var edgeSwipeStartX = 0f
    private var edgeSwipeStartY = 0f
    private var backCallback: OnBackInvokedCallback? = null
    private val virtualHandler = Handler(Looper.getMainLooper())
    private var pendingVirtualSelect: Runnable? = null
    private var lastVirtualSelectAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = OnBackInvokedCallback { finish() }.also {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    it,
                )
            }
        }
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        // TextureView (not SurfaceView): the in-app preview path is proven to render on this
        // fork while the SurfaceView window surface stayed black on the MIUI theme.
        preview = TextureView(this).apply {
            // NOTE: TextureView throws on setBackground* — the black comes from the root.
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(
                    surfaceTexture: SurfaceTexture,
                    width: Int,
                    height: Int,
                ) {
                    surfaceTexture.setDefaultBufferSize(
                        if (width > 0) width else 1280,
                        if (height > 0) height else 720,
                    )
                    attach()
                }

                override fun onSurfaceTextureSizeChanged(
                    surfaceTexture: SurfaceTexture,
                    width: Int,
                    height: Int,
                ) {
                    surfaceTexture.setDefaultBufferSize(
                        if (width > 0) width else 1280,
                        if (height > 0) height else 720,
                    )
                    if (attached) {
                        detach()
                    }
                    attach()
                }

                override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                    detach()
                    return true
                }

                override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
            }
            setOnTouchListener(::onTouch)
        }

        val exit = Button(this).apply {
            text = "退出全屏"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(180, 18, 24, 32))
            setOnClickListener { finish() }
        }
        fps = TextView(this).apply {
            setTextColor(Color.rgb(126, 230, 181))
            textSize = 13f
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(150, 10, 14, 20))
            setPadding(18, 8, 18, 8)
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(-1, -1))
            addView(
                exit,
                FrameLayout.LayoutParams(dp(96), dp(42), Gravity.TOP or Gravity.START).apply {
                    leftMargin = dp(14)
                    topMargin = dp(14)
                },
            )
            addView(
                fps,
                FrameLayout.LayoutParams(dp(180), dp(42), Gravity.TOP or Gravity.END).apply {
                    rightMargin = dp(14)
                    topMargin = dp(14)
                },
            )
            if (VirtualControlsStore.isEnabled(this@ControlActivity)) {
                addView(
                    buildVirtualControls(),
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        dp(60),
                        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                    ).apply { bottomMargin = dp(16) },
                )
            }
        }
        setContentView(root)
        hideSystemUi()
        renderFps()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        MiniState.log(
            "[BTN] ACTIVITY KEY code=$keyCode action=DOWN repeat=${event.repeatCount} " +
                "device=${event.deviceId} source=0x${event.source.toString(16)}",
        )
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        MiniState.log(
            "[BTN] ACTIVITY KEY code=$keyCode action=UP repeat=${event.repeatCount} " +
                "device=${event.deviceId} source=0x${event.source.toString(16)}",
        )
        return super.onKeyUp(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        attach()
        hideSystemUi()
        MiniState.listener = { runOnUiThread(::renderFps) }
        renderFps()
    }

    override fun onPause() {
        detach()
        MiniState.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
        }
        backCallback = null
        pendingVirtualSelect?.let(virtualHandler::removeCallbacks)
        pendingVirtualSelect = null
        virtualHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    private fun hideSystemUi() {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility =
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    private fun attach() {
        val pipe = MiniRuntime.pipeline
        if (attached || pipe == null) return
        val texture = preview.surfaceTexture ?: return
        val w = if (preview.width > 0) preview.width else 1280
        val h = if (preview.height > 0) preview.height else 720
        texture.setDefaultBufferSize(w, h)
        val surface = Surface(texture)
        previewSurface = surface
        pipe.attachPreview(surface, w, h)
        attached = true
    }

    private fun detach() {
        if (!attached) return
        runCatching { MiniRuntime.pipeline?.clearPreview() }
        runCatching { previewSurface?.release() }
        previewSurface = null
        attached = false
    }

    private fun onTouch(view: android.view.View, event: MotionEvent): Boolean {
        if (handleLocalCarLifeEdgeBack(view, event)) return true
        val pointer = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) {
            event.actionIndex
        } else {
            event.findPointerIndex(event.getPointerId(0)).coerceAtLeast(0)
        }
        val mapped = mapPoint(event.getX(pointer), event.getY(pointer), view.width, view.height)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (mapped != null) {
                lastX = mapped.first
                lastY = mapped.second
                MiniRuntime.receiver?.sendTouch(0, lastX, lastY)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (mapped != null) {
                MiniRuntime.receiver?.sendTouchComposite(
                    MotionEvent.ACTION_POINTER_DOWN or (event.actionIndex shl 8),
                    mapped.first,
                    mapped.second,
                )
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount <= 1) {
                    if (mapped != null) {
                        lastX = mapped.first
                        lastY = mapped.second
                        MiniRuntime.receiver?.sendTouch(2, lastX, lastY)
                    }
                } else {
                    for (index in 0 until event.pointerCount) {
                        val point = mapPoint(event.getX(index), event.getY(index), view.width, view.height)
                            ?: continue
                        MiniRuntime.receiver?.sendTouchComposite(
                            MotionEvent.ACTION_MOVE or (index shl 8),
                            point.first,
                            point.second,
                        )
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (mapped != null) {
                MiniRuntime.receiver?.sendTouchComposite(
                    MotionEvent.ACTION_POINTER_UP or (event.actionIndex shl 8),
                    mapped.first,
                    mapped.second,
                )
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                MiniRuntime.receiver?.sendTouch(1, lastX, lastY)
        }
        return true
    }


    private fun handleLocalCarLifeEdgeBack(view: android.view.View, event: MotionEvent): Boolean {
        if (!MiniState.localCarLife) return false
        val edgeWidth = dp(28).toFloat()
        val finishDistance = dp(88).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeSwipeTracking = false
                edgeSwipeDirection = when {
                    event.x <= edgeWidth -> 1
                    event.x >= view.width - edgeWidth -> -1
                    else -> 0
                }
                if (edgeSwipeDirection != 0) {
                    edgeSwipeTracking = true
                    edgeSwipeStartX = event.x
                    edgeSwipeStartY = event.y
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> if (edgeSwipeTracking) {
                val dx = (event.x - edgeSwipeStartX) * edgeSwipeDirection
                val dy = abs(event.y - edgeSwipeStartY)
                if (dx >= finishDistance && dx > dy * 1.2f) {
                    edgeSwipeTracking = false
                    finish()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (edgeSwipeTracking) {
                edgeSwipeTracking = false
                return true
            }
        }
        return false
    }

    private fun buildVirtualControls(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setBackgroundColor(Color.argb(170, 10, 14, 20))
        }
        fun add(label: String, onClick: () -> Unit) {
            bar.addView(Button(this).apply {
                text = label
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(210, 20, 28, 38))
                minWidth = 0
                minimumWidth = 0
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(dp(72), dp(46)).apply {
                marginEnd = dp(8)
            })
        }
        add("上") {
            sendVirtualAction(
                if (HandlebarModeStore.isSequence(this@ControlActivity)) HbAction.KNOB_BACK else HbAction.DPAD_UP,
                "上",
            )
        }
        add("下") {
            sendVirtualAction(
                if (HandlebarModeStore.isSequence(this@ControlActivity)) HbAction.KNOB_FORWARD else HbAction.DPAD_DOWN,
                "下",
            )
        }
        add("SET") { virtualSelect() }
        return bar
    }

    private fun virtualSelect() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastVirtualSelectAt in 0 until 350L) {
            pendingVirtualSelect?.let(virtualHandler::removeCallbacks)
            pendingVirtualSelect = null
            lastVirtualSelectAt = 0L
            sendVirtualAction(HbAction.BACK, "SET双击")
            return
        }
        lastVirtualSelectAt = now
        val single = Runnable {
            pendingVirtualSelect = null
            lastVirtualSelectAt = 0L
            sendVirtualAction(HbAction.SELECT, "SET")
        }
        pendingVirtualSelect = single
        virtualHandler.postDelayed(single, 300L)
    }

    private fun sendVirtualAction(action: HbAction, label: String) {
        val command = HandlebarDispatch.commandOf(action)
        val receiver = MiniRuntime.receiver
        if (command == null || receiver == null) {
            MiniState.log("[BTN] VIRTUAL $label dropped: receiver=${receiver != null} command=${command != null}")
            return
        }
        MiniState.log(
            "[BTN] VIRTUAL button=$label action=${action.id} " +
                "kind=${command.kind} code=0x${command.code.toString(16)}",
        )
        when (command.kind) {
            HandlebarDispatch.Command.Kind.HARD_KEY -> receiver.sendHardKey(command.code)
            HandlebarDispatch.Command.Kind.VOICE ->
                receiver.sendVoiceControl(command.code, HandlebarDispatch.VOICE_START_OPT)
        }
        MiniState.setCar("虚拟按键 · ${action.id}", Stage.OK)
    }

    private fun mapPoint(x: Float, y: Float, w: Int, h: Int): Pair<Int, Int>? =
        MiniRuntime.pipeline?.mapPreviewToSource(x, y, w, h)

    private fun renderFps() {
        if (!::fps.isInitialized) return
        fps.text = if (MiniState.framesPerSecond > 0) {
            "${MiniState.framesPerSecond} fps"
        } else {
            "等待画面"
        }
        if (MiniState.framesPerSecond <= 0 && !MiniState.running) {
            finish()
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)
}
