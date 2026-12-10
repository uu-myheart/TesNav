package com.garan.tesnav.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.garan.tesnav.export.WebSocketNavigationDataExporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Direct C3 Params controls. Displayed values change only after a successful reply. */
class C3SettingsDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val exporter: WebSocketNavigationDataExporter,
) {
    private val jobs = mutableListOf<Job>()
    private val values = mutableMapOf<String, Any>()
    private val controls = mutableMapOf<String, Control>()
    private val pending = mutableSetOf<String>()

    private data class Control(val render: (Any?, Boolean) -> Unit)

    fun show() {
        val title = TextView(context).apply {
            text = "C3 设置"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(DARK)
        }
        val close = Button(context).apply { text = "关闭" }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(close)
        }
        val message = TextView(context).apply {
            text = "正在读取 C3 设置…"
            textSize = 14f
            setTextColor(MUTED)
            setPadding(0, dp(8), 0, dp(12))
        }
        val cards = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            addView(card().apply {
                addView(toggle("ACC Speed", "CustomAccSpeedEnabled"))
                addView(toggle("acc_min", "CustomAccMinEnabled"))
                addView(number("CustomAccMinKph"))
                addView(toggle("Auto Speed +", "CustomAccAutoSpeedIncreaseEnabled"))
            }, cardParams())
            addView(card().apply {
                addView(toggle("Disable Cabin Camera", "TeslaDisableCabinCamera"))
                addView(toggle("Custom Speed Limit", "TeslaCustomSpeedLimit"))
                addView(toggle("RP2040 Scroll", "RP2040ScrollEnabled"))
            }, cardParams().apply { marginStart = dp(12) })
            addView(card().apply {
                addView(toggle("Kick Ass", "TeslaKickAss"))
                addView(toggle("Keep Close", "TeslaKeepClose"))
            }, cardParams().apply { marginStart = dp(12) })
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            setBackgroundColor(Color.rgb(248, 250, 252))
            addView(header)
            addView(message)
            addView(ScrollView(context).apply { addView(cards) })
        }
        val dialog = Dialog(context).apply {
            setContentView(content)
            setCanceledOnTouchOutside(true)
        }
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            jobs.forEach { it.cancel() }
            jobs.clear()
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            val metrics = context.resources.displayMetrics
            setLayout((metrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        jobs += scope.launch {
            exporter.c3Settings.collect { snapshot ->
                if (snapshot != null) {
                    values.clear()
                    values.putAll(snapshot)
                    controls.forEach { (name, control) -> control.render(values[name], name in pending) }
                    message.text = ""
                }
            }
        }
        jobs += scope.launch {
            exporter.c3SettingResults.collect { result ->
                if (result.name !in pending) return@collect
                pending.remove(result.name)
                if (result.success && result.value != null) values[result.name] = result.value
                controls[result.name]?.render(values[result.name], false)
                if (!result.success) message.text = "${result.name}：${result.error ?: "设置失败"}"
            }
        }
        if (!exporter.requestC3Settings()) message.text = "C3 连接尚未就绪"
    }

    private fun card(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        minimumHeight = dp(250)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.rgb(226, 232, 238))
        }
        elevation = dp(2).toFloat()
    }

    private fun cardParams() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)

    private fun toggle(label: String, name: String): View {
        val text = label(label)
        @Suppress("DEPRECATION")
        val switch = Switch(context).apply { isClickable = false; isFocusable = false }
        val progress = progress()
        val syncing = label("同步中").apply { textSize = 12f; setTextColor(MUTED); visibility = View.GONE }
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(progress)
            addView(syncing)
            addView(switch)
            setOnClickListener {
                val current = values[name] as? Boolean ?: return@setOnClickListener
                if (name !in pending) send(name, !current)
            }
        }
        controls[name] = Control { value, busy ->
            switch.isChecked = value == true
            progress.visibility = if (busy) View.VISIBLE else View.GONE
            syncing.visibility = if (busy) View.VISIBLE else View.GONE
            row.isEnabled = value is Boolean && !busy
            row.alpha = if (row.isEnabled) 1f else 0.6f
        }
        controls[name]?.render(null, false)
        return row
    }

    private fun number(name: String): View {
        val minus = Button(context).apply { text = "−"; minWidth = 0; minimumWidth = 0 }
        val plus = Button(context).apply { text = "+"; minWidth = 0; minimumWidth = 0 }
        val number = label("— km/h").apply { gravity = Gravity.CENTER; textSize = 16f }
        val progress = progress()
        val syncing = label("同步中").apply { textSize = 12f; setTextColor(MUTED); visibility = View.GONE }
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            addView(minus, LinearLayout.LayoutParams(dp(42), dp(48)))
            addView(number, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(progress)
            addView(syncing)
            addView(plus, LinearLayout.LayoutParams(dp(42), dp(48)))
        }
        minus.setOnClickListener { (values[name] as? Int)?.let { if (it > 5 && name !in pending) send(name, it - 5) } }
        plus.setOnClickListener { (values[name] as? Int)?.let { if (it < 140 && name !in pending) send(name, it + 5) } }
        controls[name] = Control { value, busy ->
            number.text = "${value ?: "—"} km/h"
            progress.visibility = if (busy) View.VISIBLE else View.GONE
            syncing.visibility = if (busy) View.VISIBLE else View.GONE
            minus.isEnabled = value is Int && value > 5 && !busy
            plus.isEnabled = value is Int && value < 140 && !busy
        }
        controls[name]?.render(null, false)
        return row
    }

    private fun send(name: String, value: Any) {
        if (!exporter.setC3Setting(name, value)) return
        pending.add(name)
        controls[name]?.render(values[name], true)
    }

    private fun label(value: String) = TextView(context).apply {
        text = value
        textSize = 16f
        setTextColor(DARK)
    }

    private fun progress() = ProgressBar(context).apply {
        visibility = View.GONE
        layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()

    private companion object {
        val DARK = Color.rgb(38, 50, 56)
        val MUTED = Color.rgb(100, 116, 139)
    }
}
