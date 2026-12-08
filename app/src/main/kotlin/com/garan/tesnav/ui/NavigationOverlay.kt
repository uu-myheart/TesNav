package com.garan.tesnav.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import com.garan.tesnav.model.C3HudState
import com.garan.tesnav.model.NavigationMode
import com.garan.tesnav.model.NavigationState
import kotlin.math.abs
import kotlin.math.roundToInt

/** Navigation card owned by the foreground service, not by a map Activity. */
internal class NavigationOverlay(private val context: Context) {
    private var panel: Panel? = null

    fun render(state: NavigationState, c3State: C3HudState) {
        if (!Settings.canDrawOverlays(context)) {
            hide()
            return
        }

        val frame = when (state.navigationMode) {
            NavigationMode.REALTIME, NavigationMode.SIMULATION -> C3NavigationGuidance.frame(state)
            else -> EMPTY_NAVIGATION
        }
        val statusLines = c3State.displayLines()
        val mppSpeedLimit = c3State.mppSpeedLimit?.takeIf { it in 1..155 }
        if (frame.isEmpty && statusLines.isEmpty() && mppSpeedLimit == null && !c3State.openpilotEnabled && c3State.cpuMaxTempC == null) {
            hide()
            return
        }
        panel?.let {
            it.render(frame, statusLines, mppSpeedLimit, c3State.openpilotEnabled, c3State.cpuMaxTempC)
            return
        }
        val display = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val displayContext = context.createDisplayContext(display)
        try {
            val windowContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            } else {
                displayContext
            }
            val newPanel = Panel(windowContext)
            newPanel.render(frame, statusLines, mppSpeedLimit, c3State.openpilotEnabled, c3State.cpuMaxTempC)
            newPanel.attach()
            panel = newPanel
        } catch (error: WindowManager.BadTokenException) {
            Log.w(TAG, "Navigation overlay was not accepted", error)
        } catch (error: WindowManager.InvalidDisplayException) {
            Log.w(TAG, "Navigation overlay display is unavailable", error)
        } catch (error: SecurityException) {
            Log.w(TAG, "Navigation overlay permission is unavailable", error)
        }
    }

    fun hide() {
        panel?.detach()
        panel = null
    }

    private class Panel(private val context: Context) {
        private val windowManager = requireNotNull(context.getSystemService(WindowManager::class.java))
        private val root = C3NavigationHudView(context)
        private val position = context.getSharedPreferences("navigation_overlay_position", Context.MODE_PRIVATE)
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val availableFrame = Rect()
        private val params = WindowManager.LayoutParams(
            WRAP_CONTENT,
            WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.RIGHT
            x = dp(position.getFloat("right_dp", 16f))
            y = dp(position.getFloat("top_dp", 12f))
            alpha = 0.7f
            title = "TesNav Navigation Overlay"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setFitInsetsTypes(overlayInsets())
                setFitInsetsIgnoringVisibility(true)
            }
        }
        private var pointerId = MotionEvent.INVALID_POINTER_ID
        private var initialTouchX = 0f
        private var initialTouchY = 0f
        private var initialWindowX = 0
        private var initialWindowY = 0
        private var dragging = false

        // The HUD handles dragging only; a tap on its surface has no action.
        @SuppressLint("ClickableViewAccessibility")
        fun attach() {
            root.setOnTouchListener { _, event -> handleTouch(event) }
            root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                // Re-clamp when the card changes size.
                root.post {
                    if (root.isAttachedToWindow) {
                        readAvailableFrame()
                        moveTo(params.x, params.y)
                    }
                }
            }
            windowManager.addView(root, params)
        }

        fun detach() {
            windowManager.removeViewImmediate(root)
        }

        fun render(frame: C3NavigationGuidance.Frame, statusLines: List<String>, mppSpeedLimit: Int?, openpilotEnabled: Boolean, cpuMaxTempC: Int?) =
            root.render(frame, statusLines, mppSpeedLimit, openpilotEnabled, cpuMaxTempC)

        private fun handleTouch(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    readAvailableFrame()
                    pointerId = event.getPointerId(0)
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    initialWindowX = params.x
                    initialWindowY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val index = event.findPointerIndex(pointerId)
                    if (index >= 0) {
                        // Use display coordinates because the view itself moves during the gesture.
                        val dx = event.getRawX(index) - initialTouchX
                        val dy = event.getRawY(index) - initialTouchY
                        if (dragging || abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            dragging = true
                            // RIGHT gravity measures x inward from the right edge.
                            moveTo(initialWindowX - dx.roundToInt(), initialWindowY + dy.roundToInt())
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> finishDrag()
                MotionEvent.ACTION_POINTER_UP -> {
                    if (event.getPointerId(event.actionIndex) == pointerId) finishDrag()
                }
            }
            return true
        }

        private fun finishDrag() {
            if (dragging) {
                val density = context.resources.displayMetrics.density
                position.edit().putFloat("right_dp", params.x / density).putFloat("top_dp", params.y / density).apply()
            }
            dragging = false
            pointerId = MotionEvent.INVALID_POINTER_ID
        }

        private fun readAvailableFrame() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = windowManager.currentWindowMetrics
                val insets = metrics.windowInsets.getInsetsIgnoringVisibility(overlayInsets())
                availableFrame.set(metrics.bounds)
                availableFrame.inset(insets.left, insets.top, insets.right, insets.bottom)
            } else {
                root.getWindowVisibleDisplayFrame(availableFrame)
            }
        }

        private fun moveTo(x: Int, y: Int) {
            if (availableFrame.isEmpty) return
            val clampedX = x.coerceIn(0, (availableFrame.width() - root.width).coerceAtLeast(0))
            val clampedY = y.coerceIn(0, (availableFrame.height() - root.height).coerceAtLeast(0))
            if (params.x == clampedX && params.y == clampedY) return
            params.x = clampedX
            params.y = clampedY
            windowManager.updateViewLayout(root, params)
        }

        @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
        private fun overlayInsets(): Int = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()

        private fun dp(value: Float): Int = (value * context.resources.displayMetrics.density).roundToInt()
    }

    companion object {
        private const val TAG = "NavigationOverlay"
        private val EMPTY_NAVIGATION = C3NavigationGuidance.Frame(null, emptyList(), null)
    }
}
