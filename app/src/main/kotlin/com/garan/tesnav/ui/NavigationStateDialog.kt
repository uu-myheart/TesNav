package com.garan.tesnav.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.garan.tesnav.export.ReceivedC3HudState
import com.garan.tesnav.model.NavigationMode
import com.garan.tesnav.model.NavigationState
import com.google.gson.GsonBuilder
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Large live JSON inspector with indentation and syntax coloring. */
class NavigationStateDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val state: StateFlow<NavigationState>,
    private val c3State: StateFlow<ReceivedC3HudState?>,
) {
    private val gson = GsonBuilder().setPrettyPrinting().create()
    private val updateJobs = mutableListOf<Job>()

    fun show() {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val jsonText = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setTextColor(Color.rgb(38, 50, 56))
            setTextIsSelectable(true)
            setPadding(dp(16), dp(12), dp(16), dp(20))
        }
        val speedText = TextView(context).apply {
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(0, 120, 255))
            setPadding(dp(16), dp(12), dp(16), dp(8))
            visibility = View.GONE
        }
        val scroll = SwipeScrollView(context).apply {
            isFillViewport = true
            addView(
                jsonText,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        val title = TextView(context).apply {
            text = "实时数据"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(38, 50, 56))
            setPadding(dp(16), dp(14), dp(8), dp(10))
        }
        val navigationTab = Button(context).apply { text = "NavigationState"; setAllCaps(false) }
        val c3Tab = Button(context).apply { text = "C3 HUD"; setAllCaps(false) }
        val tabs = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(navigationTab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(c3Tab, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val close = Button(context).apply { text = "关闭" }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(speedText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val dialog = Dialog(context).apply {
            setContentView(content)
            setCanceledOnTouchOutside(true)
        }
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            updateJobs.forEach { it.cancel() }
            updateJobs.clear()
        }
        var page = 0
        var latestNavigation = state.value
        var latestC3 = c3State.value
        fun renderPage() {
            navigationTab.setTextColor(if (page == 0) Color.rgb(0, 120, 255) else Color.DKGRAY)
            c3Tab.setTextColor(if (page == 1) Color.rgb(0, 120, 255) else Color.DKGRAY)
            val navigating = page == 0 && (latestNavigation.navigationMode == NavigationMode.REALTIME ||
                latestNavigation.navigationMode == NavigationMode.SIMULATION)
            speedText.visibility = if (navigating) View.VISIBLE else View.GONE
            if (navigating) speedText.text = "当前速度：%.1f km/h".format(latestNavigation.speedKph)
            jsonText.text = syntaxHighlight(if (page == 0) gson.toJson(latestNavigation) else gson.toJson(latestC3?.state))
        }
        fun selectPage(next: Int) {
            if (page == next) return
            page = next
            renderPage()
            scroll.scrollTo(0, 0)
        }
        navigationTab.setOnClickListener { selectPage(0) }
        c3Tab.setOnClickListener { selectPage(1) }
        scroll.onSwipe = { direction -> selectPage(if (direction < 0) 1 else 0) }
        renderPage()
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            val metrics = context.resources.displayMetrics
            setLayout((metrics.widthPixels * 0.90f).toInt(), (metrics.heightPixels * 0.86f).toInt())
        }
        updateJobs += scope.launch {
            state.collect { navigationState ->
                latestNavigation = navigationState
                if (page == 0) renderPage()
            }
        }
        updateJobs += scope.launch {
            c3State.collect { snapshot ->
                latestC3 = snapshot
                if (page == 1) renderPage()
            }
        }
    }

    private class SwipeScrollView(context: Context) : ScrollView(context) {
        var onSwipe: ((Int) -> Unit)? = null
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var swiping = false

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    swiping = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    if (abs(dx) > touchSlop * 2 && abs(dx) > abs(event.y - downY)) {
                        swiping = true
                        return true
                    }
                }
            }
            return super.onInterceptTouchEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (swiping) {
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    onSwipe?.invoke(if (event.x < downX) -1 else 1)
                    swiping = false
                } else if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    swiping = false
                }
                return true
            }
            return super.onTouchEvent(event)
        }
    }

    private fun syntaxHighlight(json: String): SpannableString {
        val result = SpannableString(json)
        applyColor(result, STRING_PATTERN, Color.rgb(46, 125, 50))
        applyColor(result, NUMBER_PATTERN, Color.rgb(230, 81, 0))
        applyColor(result, LITERAL_PATTERN, Color.rgb(123, 31, 162))
        applyColor(result, KEY_PATTERN, Color.rgb(0, 120, 255))
        return result
    }

    private fun applyColor(text: SpannableString, pattern: Regex, color: Int) {
        pattern.findAll(text).forEach { match ->
            text.setSpan(
                ForegroundColorSpan(color),
                match.range.first,
                match.range.last + 1,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
    }

    private companion object {
        val STRING_PATTERN = Regex("\"(?:\\\\.|[^\"\\\\])*\"")
        val KEY_PATTERN = Regex("\"(?:\\\\.|[^\"\\\\])*\"(?=\\s*:)")
        val NUMBER_PATTERN = Regex("(?<![A-Za-z0-9_])[-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?")
        val LITERAL_PATTERN = Regex("\\b(?:true|false|null)\\b")
    }
}
