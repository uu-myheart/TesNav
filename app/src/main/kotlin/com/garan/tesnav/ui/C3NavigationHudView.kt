package com.garan.tesnav.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import org.json.JSONObject
import kotlin.math.ceil

/** C3 distance, maneuver atlas, speed-camera sign and lane row at quarter scale in dp. */
internal class C3NavigationHudView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG)
    private val atlas by lazy { GuidanceAtlas(context) }

    private var frame = C3NavigationGuidance.Frame(null, emptyList(), null)
    private var statusLines = emptyList<String>()
    private var mppSpeedLimit: Int? = null
    private var openpilotEnabled = false
    private var cpuMaxTempC: Int? = null
    private var statusTop = 0f
    private var temperatureTop = 0f
    private val statusTextSize = 16f
    private val statusLineHeight = 22f
    private val inset = 12f
    private val signRadius = 19f
    private val iconWidth = 48f
    private val iconHeight = 39.5f
    private val laneSlot = 41f
    private val laneHeight = 37.5f
    private val laneTop = 69f
    private var cameraCenter = 0f
    private var mppCenter = 0f
    private var turnIconLeft = 0f
    private var contentWidth = 0f
    private var contentHeight = 0f
    private val cardBackground = GradientDrawable().apply {
        setColor(Color.rgb(16, 24, 35))
        cornerRadius = inset * density
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        background = cardBackground
    }

    fun render(newFrame: C3NavigationGuidance.Frame, newStatusLines: List<String>, newMppSpeedLimit: Int?, newOpenpilotEnabled: Boolean, newCpuMaxTempC: Int?) {
        if (frame == newFrame && statusLines == newStatusLines && mppSpeedLimit == newMppSpeedLimit && openpilotEnabled == newOpenpilotEnabled && cpuMaxTempC == newCpuMaxTempC) return
        frame = newFrame
        statusLines = newStatusLines
        mppSpeedLimit = newMppSpeedLimit
        openpilotEnabled = newOpenpilotEnabled
        cpuMaxTempC = newCpuMaxTempC
        cardBackground.setStroke(ceil(density).toInt() * 2, if (openpilotEnabled) Color.argb(175, 66, 149, 211) else Color.TRANSPARENT)

        val turnWidth = frame.turn?.let {
            turnIconLeft = measure(it.distance, 25.75f) + 13f
            turnIconLeft + iconWidth
        } ?: 0f
        val cameraWidth = frame.camera?.let {
            val halfWidth = maxOf(signRadius, measure(it.distance, 15f) / 2, measure(it.label, 10f) / 2)
            cameraCenter = maxOf(halfWidth, turnWidth + if (frame.turn == null) 0f else 12f + signRadius)
            cameraCenter + halfWidth
        } ?: 0f
        val mppWidth = mppSpeedLimit?.let {
            mppCenter = if (frame.camera != null) cameraWidth + 12f + signRadius
                        else maxOf(signRadius, turnWidth + (if (frame.turn == null) 0f else 12f) + signRadius)
            mppCenter + signRadius
        } ?: 0f
        val statusWidth = statusLines.maxOfOrNull { measure(it, statusTextSize) } ?: 0f
        val temperatureWidth = cpuMaxTempC?.let { measure("$it°C", 13f) } ?: 0f
        contentWidth = maxOf(turnWidth, cameraWidth, mppWidth, frame.lanes.size * laneSlot, statusWidth, temperatureWidth, if (openpilotEnabled) 36f else 0f)
        val header = when {
            frame.camera != null -> 66f
            frame.turn != null -> iconHeight
            mppSpeedLimit != null -> signRadius * 2
            else -> 0f
        }
        val navigationHeight = if (frame.lanes.isEmpty()) header else (if (header == 0f) 0f else laneTop) + laneHeight
        val statusHeight = statusLines.size * statusLineHeight
        statusTop = navigationHeight +
            (if (statusHeight > 0f && navigationHeight > 0f) 8f else 0f) +
            (if (statusHeight > 0f && cpuMaxTempC != null) statusLineHeight else 0f)
        val mainHeight = maxOf(statusTop + statusHeight, if (openpilotEnabled) 18f else 0f)
        temperatureTop = mainHeight + if (cpuMaxTempC != null && mainHeight > 0f) 4f else 0f
        contentHeight = temperatureTop + if (cpuMaxTempC != null) 18f else mainHeight
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = (contentWidth + inset * 2) * density
        val width = resolveSize(ceil(desiredWidth).toInt(), widthMeasureSpec)
        val scale = minOf(1f, width / desiredWidth)
        val height = ceil((contentHeight + inset * 2) * density * scale).toInt()
        setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val scale = minOf(density, width / (contentWidth + inset * 2))
        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(inset, inset)
        frame.turn?.let {
            configureText(25.75f, Color.WHITE, Paint.Align.LEFT)
            canvas.drawText(it.distance, 0f, baseline(iconHeight / 2), text)
            atlas.draw(canvas, it.icon, RectF(turnIconLeft, 0f, turnIconLeft + iconWidth, iconHeight))
        }
        frame.camera?.let { drawCamera(canvas, it) }
        mppSpeedLimit?.let { drawMppLimit(canvas, it) }
        val top = if (frame.turn == null && frame.camera == null && mppSpeedLimit == null) 0f else laneTop
        frame.lanes.forEachIndexed { index, icon ->
            val left = index * laneSlot + 2f
            atlas.draw(canvas, icon, RectF(left, top, left + laneSlot - 4f, top + laneHeight))
        }
        if (statusLines.isNotEmpty()) {
            configureText(statusTextSize, Color.WHITE, Paint.Align.LEFT)
            statusLines.forEachIndexed { index, line ->
                val centerY = statusTop + (index + 0.5f) * statusLineHeight
                canvas.drawText(line, 0f, baseline(centerY), text)
            }
        }
        cpuMaxTempC?.let {
            configureText(13f, Color.WHITE, Paint.Align.RIGHT)
            canvas.drawText("$it°C", contentWidth, baseline(temperatureTop + 9f), text)
        }
        canvas.restore()
    }

    private fun drawCamera(canvas: Canvas, camera: C3NavigationGuidance.Camera) {
        shape.color = Color.rgb(0, 140, 255)
        canvas.drawCircle(cameraCenter, signRadius, signRadius, shape)
        shape.color = Color.WHITE
        canvas.drawCircle(cameraCenter, signRadius, signRadius * 0.72f, shape)
        val limit = camera.limit.toString()
        drawCentered(canvas, limit, if (limit.length >= 3) 15.5f else 18.5f, signRadius, Color.BLACK)
        drawCentered(canvas, camera.distance, 15f, 45f, Color.WHITE)
        drawCentered(canvas, camera.label, 10f, 58.5f, Color.WHITE)
    }

    private fun drawMppLimit(canvas: Canvas, limit: Int) {
        shape.color = Color.rgb(235, 32, 32)
        canvas.drawCircle(mppCenter, signRadius, signRadius, shape)
        shape.color = Color.WHITE
        canvas.drawCircle(mppCenter, signRadius, signRadius * 0.72f, shape)
        val value = limit.toString()
        configureText(if (value.length >= 3) 15.5f else 18.5f, Color.BLACK, Paint.Align.CENTER)
        canvas.drawText(value, mppCenter, baseline(signRadius), text)
    }

    private fun drawCentered(canvas: Canvas, value: String, size: Float, centerY: Float, color: Int) {
        configureText(size, color, Paint.Align.CENTER)
        canvas.drawText(value, cameraCenter, baseline(centerY), text)
    }

    private fun baseline(centerY: Float): Float = centerY - (text.ascent() + text.descent()) / 2

    private fun measure(value: String, size: Float): Float {
        configureText(size, Color.WHITE, Paint.Align.LEFT)
        return text.measureText(value)
    }

    private fun configureText(size: Float, color: Int, align: Paint.Align) {
        text.textSize = size
        text.color = color
        text.textAlign = align
    }

    private class GuidanceAtlas(context: Context) {
        private fun load(context: Context, name: String): Bitmap =
            context.assets.open("c3_navigation/$name").use { requireNotNull(BitmapFactory.decodeStream(it)) }

        private val base = load(context, "lane_guidance_base.png")
        private val highlight = load(context, "lane_guidance_hi.png")
        private val icons = context.assets.open("c3_navigation/lane_guidance.json").bufferedReader().use {
            val entries = JSONObject(it.readText()).getJSONObject("icons")
            entries.keys().asSequence().associateWith { name ->
                val cell = entries.getJSONObject(name)
                val x = cell.getInt("x")
                val y = cell.getInt("y")
                Rect(x, y, x + cell.getInt("w"), y + cell.getInt("h"))
            }
        }
        private val basePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val highlightPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = PorterDuffColorFilter(Color.rgb(66, 149, 211), PorterDuff.Mode.SRC_IN)
        }

        fun draw(canvas: Canvas, icon: C3NavigationGuidance.Icon, destination: RectF) {
            val cell = icon.candidates().firstNotNullOfOrNull(icons::get) ?: return
            canvas.save()
            if (icon.flipX) canvas.scale(-1f, 1f, destination.centerX(), destination.centerY())
            canvas.drawBitmap(base, cell, destination, basePaint)
            canvas.drawBitmap(highlight, cell, destination, highlightPaint)
            canvas.restore()
        }
    }
}
