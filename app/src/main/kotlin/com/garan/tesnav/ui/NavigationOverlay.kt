package com.garan.tesnav.ui

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import com.garan.tesnav.model.NavigationMode
import com.garan.tesnav.model.NavigationState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/** Read-only navigation card owned by the foreground service, not by a map Activity. */
internal class NavigationOverlay(private val context: Context) {
    private var panel: Panel? = null

    fun render(state: NavigationState?) {
        if (state == null ||
            (state.navigationMode != NavigationMode.REALTIME && state.navigationMode != NavigationMode.SIMULATION) ||
            !Settings.canDrawOverlays(context)
        ) {
            hide()
            return
        }

        // We read the local producer; WebSocket freshness belongs to the remote C3 receiver.
        val frame = C3NavigationGuidance.frame(state)
        if (frame.isEmpty) {
            hide()
            return
        }
        panel?.let {
            it.render(frame)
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
            newPanel.render(frame)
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

        fun attach() {
            // A non-touchable overlay can pass touches to the underlying app only within this opacity limit.
            val opacity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                requireNotNull(context.getSystemService(InputManager::class.java)).maximumObscuringOpacityForTouch
            } else {
                1f
            }
            windowManager.addView(root, WindowManager.LayoutParams(
                WRAP_CONTENT,
                WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.RIGHT
                x = dp(16)
                y = dp(12)
                alpha = minOf(0.8f, opacity)
                title = "TesNav Navigation Overlay"
            })
        }

        fun detach() {
            windowManager.removeViewImmediate(root)
        }

        fun render(frame: C3NavigationGuidance.Frame) = root.render(frame)

        private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).roundToInt()
    }

    companion object {
        private const val TAG = "NavigationOverlay"
        private var startedActivities = 0
        private val visible = MutableStateFlow(false)
        val appVisible = visible.asStateFlow()

        fun onActivityStarted() {
            startedActivities++
            visible.value = true
        }

        fun onActivityStopped() {
            startedActivities--
            visible.value = startedActivities > 0
        }
    }
}
