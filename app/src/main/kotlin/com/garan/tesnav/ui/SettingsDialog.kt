package com.garan.tesnav.ui

import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.amap.api.navi.model.AMapNaviPath
import com.garan.tesnav.model.GeoPoint
import com.garan.tesnav.model.ScreenmateTeslaNavState
import com.garan.tesnav.service.NavigationForegroundService
import com.garan.tesnav.util.RouteGeometrySimplifier
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Centered settings dialog with live Comma and Home Assistant state. */
class SettingsDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val service: NavigationForegroundService,
) {
    private val observationJobs = mutableListOf<Job>()
    private var applyingSyncToggle = false
    private var renderedRouteSignature: String? = null

    fun show() {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        val title = TextView(context).apply {
            text = "设置"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(38, 50, 56))
            setPadding(dp(16), dp(14), dp(8), dp(10))
        }
        val close = Button(context).apply { text = "关闭" }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            orientation = LinearLayout.HORIZONTAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        @Suppress("DEPRECATION")
        val syncToggle = Switch(context).apply {
            text = "同步特斯拉导航"
            textSize = 17f
            isChecked = service.teslaSyncEnabled.value
        }
        val webSocketText = bodyText("Comma WebSocket：STOPPED")
        val screenmateTeslaNavText = bodyText("screenmate_tesla_nav_active：断开")
        val homeAssistantConnectionText = bodyText("Home Assistant：DISABLED")
        val homeAssistantNavigationText = bodyText("HA 导航：未知")
        val destinationText = bodyText("HA 目的地：—")
        val webSocketErrorText = errorText()
        val homeAssistantErrorText = errorText()
        val navigationErrorText = errorText()
        val routeOverviewPreferences = context.getSharedPreferences(ROUTE_OVERVIEW_PREFS, Context.MODE_PRIVATE)
        @Suppress("DEPRECATION")
        val routeOverviewToggle = Switch(context).apply {
            text = "显示路线全览统计"
            textSize = 17f
            isChecked = routeOverviewPreferences.getBoolean(SHOW_ROUTE_OVERVIEW, true)
        }
        @Suppress("DEPRECATION")
        val navigationOverlayToggle = Switch(context).apply {
            text = "导航悬浮窗"
            textSize = 17f
            isChecked = service.navigationOverlayEnabled.value
        }
        val navigationOverlayHint = bodyText("在 TesNav 和其他应用中显示相同内容。首次开启需在系统设置里允许 TesNav 显示在其他应用上层。").apply {
            textSize = 14f
        }
        @Suppress("DEPRECATION")
        val c3HudToggle = Switch(context).apply {
            text = "显示 C3 状态"
            textSize = 17f
            isChecked = service.c3HudDisplayEnabled.value
        }
        @Suppress("DEPRECATION")
        val fakeC3StateToggle = Switch(context).apply {
            text = "fake c3 state"
            textSize = 17f
            isChecked = service.fakeC3StateEnabled.value
            isEnabled = c3HudToggle.isChecked
        }
        val supportsPip = context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        @Suppress("DEPRECATION")
        val navigationPipToggle = Switch(context).apply {
            text = "导航地图全览画中画"
            textSize = 17f
            isEnabled = supportsPip
            isChecked = supportsPip && service.navigationPipEnabled.value
        }
        val navigationPipHint = bodyText(
            if (supportsPip) "开始导航后，返回桌面或切换应用时以画中画显示整条路线。"
            else "此设备的系统未启用画中画。",
        ).apply { textSize = 14f }
        val routeOverviewTitle = bodyText("路线全览统计").apply {
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }
        val routeOverviewStats = bodyText("当前没有规划路线").apply {
            textSize = 15f
            setLineSpacing(0f, 1.18f)
        }
        val routeOverviewView = RouteOverviewView(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.rgb(245, 248, 250))
                setStroke(dp(1), Color.rgb(207, 216, 220))
                cornerRadius = dp(10).toFloat()
            }
        }
        val fullRouteTitle = bodyText("完整坐标点全览").apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        val simplifiedRouteTitle = bodyText("精简坐标点全览").apply {
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
        }
        val simplifiedRouteStats = bodyText("当前没有规划路线").apply {
            textSize = 15f
            setLineSpacing(0f, 1.18f)
        }
        val simplifiedRouteOverviewView = RouteOverviewView(context).apply {
            background = GradientDrawable().apply {
                setColor(Color.rgb(245, 248, 250))
                setStroke(dp(1), Color.rgb(207, 216, 220))
                cornerRadius = dp(10).toFloat()
            }
        }
        val routeOverviewBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.rgb(250, 252, 253))
                setStroke(dp(1), Color.rgb(224, 230, 234))
                cornerRadius = dp(12).toFloat()
            }
            addView(routeOverviewTitle, matchWidthParams())
            addView(routeOverviewStats, matchWidthParams(dp(10)))
            addView(fullRouteTitle, matchWidthParams(dp(14)))
            addView(routeOverviewView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)).apply {
                topMargin = dp(8)
            })
            addView(simplifiedRouteTitle, matchWidthParams(dp(16)))
            addView(simplifiedRouteStats, matchWidthParams(dp(8)))
            addView(simplifiedRouteOverviewView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)).apply {
                topMargin = dp(8)
            })
            visibility = if (routeOverviewToggle.isChecked) View.VISIBLE else View.GONE
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(20))
            addView(syncToggle, matchWidthParams())
            addView(navigationOverlayToggle, matchWidthParams(dp(12)))
            addView(navigationOverlayHint, matchWidthParams(dp(4)))
            addView(c3HudToggle, matchWidthParams(dp(12)))
            addView(fakeC3StateToggle, matchWidthParams(dp(4)))
            addView(navigationPipToggle, matchWidthParams(dp(12)))
            addView(navigationPipHint, matchWidthParams(dp(4)))
            addView(webSocketText, matchWidthParams(dp(12)))
            addView(screenmateTeslaNavText, matchWidthParams(dp(6)))
            addView(webSocketErrorText, matchWidthParams(dp(6)))
            addView(homeAssistantConnectionText, matchWidthParams(dp(16)))
            addView(homeAssistantNavigationText, matchWidthParams(dp(6)))
            addView(destinationText, matchWidthParams(dp(6)))
            addView(homeAssistantErrorText, matchWidthParams(dp(6)))
            addView(navigationErrorText, matchWidthParams(dp(12)))
            addView(routeOverviewToggle, matchWidthParams(dp(18)))
            addView(routeOverviewBlock, matchWidthParams(dp(24)))
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            addView(body, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val dialog = Dialog(context).apply {
            setContentView(content)
            setCanceledOnTouchOutside(true)
        }

        syncToggle.setOnCheckedChangeListener { _, enabled ->
            if (!applyingSyncToggle) service.setTeslaSyncEnabled(enabled)
        }
        navigationOverlayToggle.setOnCheckedChangeListener { _, enabled ->
            if (enabled && !Settings.canDrawOverlays(context)) {
                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                try {
                    context.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "请在系统设置中开启 TesNav 的悬浮窗权限", Toast.LENGTH_LONG).show()
                }
            }
            service.setNavigationOverlayEnabled(enabled)
        }
        navigationPipToggle.setOnCheckedChangeListener { _, enabled -> service.setNavigationPipEnabled(enabled) }
        c3HudToggle.setOnCheckedChangeListener { _, enabled ->
            service.setC3HudDisplayEnabled(enabled)
            fakeC3StateToggle.isEnabled = enabled
        }
        fakeC3StateToggle.setOnCheckedChangeListener { _, enabled -> service.setFakeC3StateEnabled(enabled) }
        routeOverviewToggle.setOnCheckedChangeListener { _, enabled ->
            routeOverviewPreferences.edit().putBoolean(SHOW_ROUTE_OVERVIEW, enabled).apply()
            routeOverviewBlock.visibility = if (enabled) View.VISIBLE else View.GONE
        }
        close.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            observationJobs.forEach(Job::cancel)
            observationJobs.clear()
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.CENTER)
            val metrics = context.resources.displayMetrics
            setLayout((metrics.widthPixels * 0.90f).toInt(), (metrics.heightPixels * 0.86f).toInt())
        }

        observationJobs += scope.launch {
            service.teslaSyncEnabled.collect { enabled ->
                if (syncToggle.isChecked != enabled) {
                    applyingSyncToggle = true
                    syncToggle.isChecked = enabled
                    applyingSyncToggle = false
                }
            }
        }
        observationJobs += scope.launch {
            service.exporter.connectionState.collect { state ->
                webSocketText.text = "Comma WebSocket：${state.name}"
            }
        }
        observationJobs += scope.launch {
            service.screenmateTeslaNav.collect { renderScreenmateTeslaNav(screenmateTeslaNavText, it) }
        }
        observationJobs += scope.launch {
            service.exporter.lastError.collect { renderError(webSocketErrorText, it) }
        }
        observationJobs += scope.launch {
            service.homeAssistantClient.connectionState.collect {
                homeAssistantConnectionText.text = "Home Assistant：${it.name}"
            }
        }
        observationJobs += scope.launch {
            service.homeAssistantClient.navigationState.collect { state ->
                homeAssistantNavigationText.text = when (state.navigationActive) {
                    true -> "HA 导航：开启"
                    false -> "HA 导航：关闭"
                    null -> "HA 导航：未知"
                }
                destinationText.text = if (state.navigationActive == true && state.destination != null) {
                    "HA 目的地：${state.destination.latitude}, ${state.destination.longitude}"
                } else {
                    "HA 目的地：—"
                }
            }
        }
        observationJobs += scope.launch {
            service.homeAssistantClient.lastError.collect { renderError(homeAssistantErrorText, it) }
        }
        observationJobs += scope.launch {
            service.stateStore.state.collect { state ->
                renderError(navigationErrorText, state.errorMessage)
                renderRouteOverview(
                    state.routePlanned,
                    routeOverviewStats,
                    routeOverviewView,
                    simplifiedRouteTitle,
                    simplifiedRouteStats,
                    simplifiedRouteOverviewView,
                )
            }
        }
    }

    private fun renderScreenmateTeslaNav(
        view: TextView,
        state: ScreenmateTeslaNavState,
    ) {
        view.text = if (state.available && state.active != null) {
            "screenmate_tesla_nav_active：${state.active}"
        } else {
            "screenmate_tesla_nav_active：断开"
        }
    }

    private fun renderError(view: TextView, error: String?) {
        view.text = error.orEmpty()
        view.visibility = if (error.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun renderRouteOverview(
        routePlanned: Boolean,
        statsView: TextView,
        overviewView: RouteOverviewView,
        simplifiedTitle: TextView,
        simplifiedStatsView: TextView,
        simplifiedOverviewView: RouteOverviewView,
    ) {
        val path = service.currentPath().takeIf { routePlanned }
        val coordinates = path?.coordList.orEmpty()
        val signature = if (path == null || coordinates.size < 2) {
            "empty"
        } else {
            val first = coordinates.first()
            val last = coordinates.last()
            "${path.pathid}:${path.allLength}:${coordinates.size}:${first.latitude}:${first.longitude}:${last.latitude}:${last.longitude}"
        }
        if (signature == renderedRouteSignature) return
        renderedRouteSignature = signature

        if (path == null || coordinates.size < 2) {
            statsView.text = "当前没有规划路线"
            overviewView.setRoute(emptyList())
            simplifiedTitle.text = "精简坐标点全览"
            simplifiedStatsView.text = "当前没有规划路线"
            simplifiedOverviewView.setRoute(emptyList())
            return
        }

        val points = coordinates.map { GeoPoint(it.latitude, it.longitude) }
        val distances = points.zipWithNext(::distanceMeters)
        val sortedDistances = distances.sorted()
        val minimum = sortedDistances.firstOrNull() ?: 0.0
        val median = sortedDistances.getOrNull(sortedDistances.size / 2) ?: 0.0
        val average = distances.average().takeUnless(Double::isNaN) ?: 0.0
        val maximum = sortedDistances.lastOrNull() ?: 0.0
        val compactJsonBytes = compactJsonSize(points)
        val linkCount = path.steps.orEmpty().sumOf { it.links.orEmpty().size }
        statsView.text = buildString {
            appendLine("路线长度：${formatDistance(path.allLength)}")
            appendLine("坐标点：${points.size} · Steps：${path.steps.orEmpty().size} · Links：$linkCount")
            appendLine(
                "相邻点间距：最小 ${formatMeters(minimum)} · 中位 ${formatMeters(median)} · " +
                    "平均 ${formatMeters(average)} · 最大 ${formatMeters(maximum)}",
            )
            append("紧凑坐标 JSON 估算：${formatBytes(compactJsonBytes)}")
        }
        overviewView.setRoute(points)
        simplifiedTitle.text = "精简坐标点全览（计算中）"
        simplifiedStatsView.text = "正在根据全览图尺寸计算精简数据"
        simplifiedOverviewView.setRoute(emptyList())
        simplifiedOverviewView.post {
            if (renderedRouteSignature != signature) return@post
            val result = simplifyRouteForOverview(points, simplifiedOverviewView)
            renderSimplifiedRoute(points, result, simplifiedTitle, simplifiedStatsView, simplifiedOverviewView)
        }
    }

    private fun renderSimplifiedRoute(
        originalPoints: List<GeoPoint>,
        result: RouteGeometrySimplifier.Result,
        titleView: TextView,
        statsView: TextView,
        overviewView: RouteOverviewView,
    ) {
        val simplifiedPoints = result.points
        titleView.text = "精简坐标点全览（${simplifiedPoints.size} / ${originalPoints.size} 点）"
        val simplifiedDistances = simplifiedPoints.zipWithNext(::distanceMeters)
        val sortedSimplifiedDistances = simplifiedDistances.sorted()
        val simplifiedMinimum = sortedSimplifiedDistances.firstOrNull() ?: 0.0
        val simplifiedMedian = sortedSimplifiedDistances.getOrNull(sortedSimplifiedDistances.size / 2) ?: 0.0
        val simplifiedAverage = simplifiedDistances.average().takeUnless(Double::isNaN) ?: 0.0
        val simplifiedMaximum = sortedSimplifiedDistances.lastOrNull() ?: 0.0
        val reductionPercent = (1.0 - simplifiedPoints.size.toDouble() / originalPoints.size) * 100.0
        statsView.text = buildString {
            appendLine(
                "坐标点：${simplifiedPoints.size} · 减少：${String.format(Locale.US, "%.1f%%", reductionPercent)}",
            )
            appendLine("动态容差：${formatMeters(result.toleranceMeters)}（屏幕偏差 ${SIMPLIFICATION_TOLERANCE_PIXELS} px）")
            appendLine(
                "相邻点间距：最小 ${formatMeters(simplifiedMinimum)} · 中位 ${formatMeters(simplifiedMedian)} · " +
                    "平均 ${formatMeters(simplifiedAverage)} · 最大 ${formatMeters(simplifiedMaximum)}",
            )
            append("紧凑坐标 JSON 估算：${formatBytes(compactJsonSize(simplifiedPoints))}")
        }
        overviewView.setRoute(simplifiedPoints)
    }

    private fun simplifyRouteForOverview(
        points: List<GeoPoint>,
        overviewView: RouteOverviewView,
    ): RouteGeometrySimplifier.Result {
        val drawingPadding = 28f * context.resources.displayMetrics.density
        return RouteGeometrySimplifier.simplifyForViewport(
            points = points,
            viewportWidthPixels = overviewView.width.toDouble(),
            viewportHeightPixels = overviewView.height.toDouble(),
            paddingPixels = drawingPadding.toDouble(),
            tolerancePixels = SIMPLIFICATION_TOLERANCE_PIXELS,
        )
    }

    private fun distanceMeters(first: GeoPoint, second: GeoPoint): Double {
        val latitude1 = Math.toRadians(first.latitude)
        val latitude2 = Math.toRadians(second.latitude)
        val latitudeDelta = latitude2 - latitude1
        val longitudeDelta = Math.toRadians(second.longitude - first.longitude)
        val a = sin(latitudeDelta / 2).let { it * it } +
            cos(latitude1) * cos(latitude2) * sin(longitudeDelta / 2).let { it * it }
        return EARTH_RADIUS_METERS * 2 * atan2(sqrt(a), sqrt((1 - a).coerceAtLeast(0.0)))
    }

    private fun compactJsonSize(points: List<GeoPoint>): Int = 2 + points.sumOf {
        it.latitude.toString().length + it.longitude.toString().length + 4
    }

    private fun formatDistance(meters: Int): String = if (meters >= 1000) {
        String.format(Locale.US, "%.1f km", meters / 1000.0)
    } else {
        "$meters m"
    }

    private fun formatMeters(meters: Double): String = String.format(Locale.US, "%.1f m", meters)

    private fun formatBytes(bytes: Int): String = if (bytes >= 1024) {
        String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    } else {
        "$bytes B"
    }

    private fun bodyText(value: String): TextView = TextView(context).apply {
        text = value
        textSize = 16f
        setTextColor(Color.rgb(38, 50, 56))
    }

    private fun errorText(): TextView = bodyText("").apply {
        setTextColor(Color.rgb(198, 40, 40))
        visibility = View.GONE
    }

    private fun matchWidthParams(topMargin: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply { this.topMargin = topMargin }

    private companion object {
        const val EARTH_RADIUS_METERS = 6_371_000.0
        const val SIMPLIFICATION_TOLERANCE_PIXELS = 1.5
        const val ROUTE_OVERVIEW_PREFS = "route_overview_settings"
        const val SHOW_ROUTE_OVERVIEW = "show_route_overview"
    }
}
