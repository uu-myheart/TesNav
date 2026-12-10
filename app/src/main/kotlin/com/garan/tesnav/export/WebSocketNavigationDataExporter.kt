package com.garan.tesnav.export

import android.os.SystemClock
import com.garan.tesnav.model.C3HudState
import com.garan.tesnav.model.CommaState
import com.garan.tesnav.model.GeoPoint
import com.garan.tesnav.model.NavigationState
import com.garan.tesnav.util.RouteGeometrySimplifier
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

data class NavigationWireEnvelope(
    val schemaVersion: Int = 1,
    val state: NavigationState,
)

data class RouteWireEnvelope(
    val schemaVersion: Int = 1,
    val route: RouteWireData,
)

data class TrafficLightCaptureEnvelope(
    @SerializedName("traffic_light_capture") val trafficLightCapture: Boolean = true,
)

data class RouteWireData(
    val revision: Long,
    val available: Boolean,
    val pathId: Long? = null,
    val totalDistanceMeters: Int? = null,
    val sourcePointCount: Int = 0,
    val toleranceMeters: Double? = null,
    val points: List<GeoPoint> = emptyList(),
)

private data class CommaWireEnvelope(
    val schemaVersion: Int,
    val type: String?,
    val timestampMs: Long,
    val data: CommaWireData?,
    val hud: C3HudState?,
)

private data class CommaWireData(
    @SerializedName("is_tesla_nav_active")
    val isTeslaNavActive: Boolean,
)

/** Local receipt time is monotonic and does not require synchronized clocks. */
data class ReceivedC3HudState(val state: C3HudState, val receivedAtMs: Long)
data class C3SettingResult(val name: String, val value: Any?, val success: Boolean, val error: String?)

/** Persistent WebSocket transport for navigation uploads and C3 HUD snapshots. */
class WebSocketNavigationDataExporter(
    private val config: ExportConfig,
    private val stateProvider: () -> NavigationState?,
    private val onCommaState: (CommaState) -> Unit,
) : NavigationDataExporter {
    private val mutableConnectionState = MutableStateFlow(ExportConnectionState.STOPPED)
    override val connectionState: StateFlow<ExportConnectionState> = mutableConnectionState
    private val mutableLastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = mutableLastError
    private val mutableC3HudState = MutableStateFlow<ReceivedC3HudState?>(null)
    val c3HudState: StateFlow<ReceivedC3HudState?> = mutableC3HudState.asStateFlow()
    private val mutableC3Settings = MutableStateFlow<Map<String, Any>?>(null)
    val c3Settings: StateFlow<Map<String, Any>?> = mutableC3Settings.asStateFlow()
    private val mutableC3SettingResults = MutableSharedFlow<C3SettingResult>(extraBufferCapacity = 16)
    val c3SettingResults: SharedFlow<C3SettingResult> = mutableC3SettingResults

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()
    private val client = OkHttpClient.Builder()
        .pingInterval(5, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var running = false
    @Volatile private var socket: WebSocket? = null
    @Volatile private var captureSocket: WebSocket? = null
    private val captureConnected = AtomicBoolean(false)
    private var reconnectJob: Job? = null
    private var captureReconnectJob: Job? = null
    private var publisherJob: Job? = null
    private val routeRevision = AtomicLong(0L)
    @Volatile private var latestRouteEnvelope: RouteWireEnvelope? = null

    override fun start() {
        if (!config.enabled || config.webSocketUrl.isBlank() || running) return
        running = true
        connect()
        connectCapture()
    }

    override fun stop() {
        running = false
        reconnectJob?.cancel()
        reconnectJob = null
        captureReconnectJob?.cancel()
        captureReconnectJob = null
        publisherJob?.cancel()
        publisherJob = null
        socket?.close(1000, "service stopped")
        socket = null
        mutableC3HudState.value = null
        captureSocket?.close(1000, "service stopped")
        captureSocket = null
        captureConnected.set(false)
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        scope.cancel()
        mutableConnectionState.value = ExportConnectionState.STOPPED
    }

    private fun connect() {
        if (!running) return
        mutableConnectionState.value = ExportConnectionState.STARTING
        val request = Request.Builder().url(config.webSocketUrl).apply {
            if (config.apiToken.isNotBlank()) header("Authorization", "Bearer ${config.apiToken}")
        }.build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                mutableC3HudState.value = null
                socket = webSocket
                mutableConnectionState.value = ExportConnectionState.CONNECTED
                mutableLastError.value = null
                sendLatestSnapshot()
                sendLatestRoute()
                startFixedRatePublisher()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket || !running) return
                val document = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
                if (document.has("settings")) {
                    val values = document.getAsJsonObject("settings") ?: return
                    mutableC3Settings.value = values.entrySet().associate { (name, element) ->
                        name to (if (element.isJsonPrimitive && element.asJsonPrimitive.isBoolean) element.asBoolean else element.asInt)
                    }
                    return
                }
                if (document.has("settingResult")) {
                    val result = document.getAsJsonObject("settingResult") ?: return
                    val name = result.get("name")?.takeUnless { it.isJsonNull }?.asString ?: return
                    val success = result.get("success")?.asBoolean == true
                    val value = result.get("value")?.takeUnless { it.isJsonNull }?.let {
                        if (it.asJsonPrimitive.isBoolean) it.asBoolean else it.asInt
                    }
                    mutableC3SettingResults.tryEmit(C3SettingResult(name, value, success, result.get("error")?.asString))
                    return
                }
                val envelope = runCatching {
                    gson.fromJson(text, CommaWireEnvelope::class.java)
                }.getOrNull() ?: return
                if (envelope.schemaVersion != 1) return
                if (envelope.type == "commaHud") {
                    val hud = envelope.hud ?: return
                    mutableC3HudState.value = ReceivedC3HudState(hud, SystemClock.elapsedRealtime())
                    return
                }
                val data = envelope.data ?: return
                onCommaState(
                    CommaState(
                        timestampMs = envelope.timestampMs,
                        isTeslaNavActive = data.isTeslaNavActive,
                    ),
                )
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val wasCurrent = socket === webSocket
                if (wasCurrent) {
                    socket = null
                    mutableC3HudState.value = null
                }
                if (running && wasCurrent) scheduleReconnect("连接已关闭：$code $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val wasCurrent = socket === webSocket
                if (wasCurrent) {
                    socket = null
                    mutableC3HudState.value = null
                }
                if (running && wasCurrent) scheduleReconnect(t.message ?: t.javaClass.simpleName)
            }
        })
    }

    fun requestC3Settings(): Boolean {
        mutableC3Settings.value = null
        return socket?.send("{\"settingsGet\":true}") == true
    }

    fun setC3Setting(name: String, value: Any): Boolean =
        socket?.send(gson.toJson(mapOf("setting" to mapOf("name" to name, "value" to value)))) == true

    fun publishRoute(pathId: Long, totalDistanceMeters: Int, points: List<GeoPoint>) {
        val revision = routeRevision.incrementAndGet()
        val sourcePoints = points.toList()
        scope.launch {
            val simplified = RouteGeometrySimplifier.simplifyForViewport(
                points = sourcePoints,
                viewportWidthPixels = ROUTE_REFERENCE_WIDTH_PIXELS,
                viewportHeightPixels = ROUTE_REFERENCE_HEIGHT_PIXELS,
                tolerancePixels = ROUTE_TOLERANCE_PIXELS,
            )
            if (routeRevision.get() != revision) return@launch
            val envelope = RouteWireEnvelope(
                route = RouteWireData(
                    revision = revision,
                    available = true,
                    pathId = pathId,
                    totalDistanceMeters = totalDistanceMeters,
                    sourcePointCount = sourcePoints.size,
                    toleranceMeters = simplified.toleranceMeters,
                    points = simplified.points,
                ),
            )
            latestRouteEnvelope = envelope
            sendRoute(envelope)
        }
    }

    fun clearRoute() {
        val revision = routeRevision.incrementAndGet()
        val envelope = RouteWireEnvelope(
            route = RouteWireData(
                revision = revision,
                available = false,
            ),
        )
        latestRouteEnvelope = envelope
        sendRoute(envelope)
    }

    @Synchronized
    private fun sendLatestSnapshot() {
        val state = stateProvider() ?: return
        val sent = socket?.send(gson.toJson(NavigationWireEnvelope(state = state))) == true
        if (sent) mutableLastError.value = null
        else if (running) scheduleReconnect("WebSocket 发送失败")
    }

    @Synchronized
    private fun sendLatestRoute() {
        latestRouteEnvelope?.let(::sendRoute)
    }

    fun sendTrafficLightCapture() {
        sendTrafficLightCaptureNow()
    }

    @Synchronized
    private fun sendTrafficLightCaptureNow() {
        if (!captureConnected.get()) return
        val sent = captureSocket?.send(gson.toJson(TrafficLightCaptureEnvelope())) == true
        if (!sent) {
            captureConnected.set(false)
            if (running) scheduleCaptureReconnect()
        }
    }

    @Synchronized
    private fun connectCapture() {
        if (!running) return
        val url = captureWebSocketUrl()
        if (url.isEmpty()) return
        val request = Request.Builder().url(url).build()
        captureSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                captureSocket = webSocket
                captureConnected.set(true)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onCaptureClosed(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onCaptureClosed(webSocket)
            }
        })
    }

    @Synchronized
    private fun onCaptureClosed(webSocket: WebSocket) {
        val wasCurrent = captureSocket === webSocket
        if (wasCurrent) {
            captureSocket = null
            captureConnected.set(false)
        }
        if (running && wasCurrent) scheduleCaptureReconnect()
    }

    private fun scheduleCaptureReconnect() {
        if (captureReconnectJob?.isActive == true || !running) return
        captureReconnectJob = scope.launch {
            var waitMs = 1_000L
            while (isActive && running && !captureConnected.get()) {
                delay(waitMs)
                connectCapture()
                delay(1_000L)
                waitMs = (waitMs * 2).coerceAtMost(10_000L)
            }
        }
    }

    private fun captureWebSocketUrl(): String {
        return runCatching {
            val uri = URI(config.webSocketUrl)
            val host = uri.host ?: return ""
            URI(uri.scheme ?: "ws", null, host, 7767, "/", null, null).toString()
        }.getOrDefault("")
    }

    @Synchronized
    private fun sendRoute(envelope: RouteWireEnvelope) {
        if (mutableConnectionState.value != ExportConnectionState.CONNECTED) return
        val sent = socket?.send(gson.toJson(envelope)) == true
        if (sent) mutableLastError.value = null
        else if (running) scheduleReconnect("WebSocket 路线发送失败")
    }

    @Synchronized
    private fun startFixedRatePublisher() {
        publisherJob?.cancel()
        publisherJob = scope.launch {
            val interval = config.intervalMs.coerceAtLeast(100L)
            while (isActive && running) {
                delay(interval)
                if (mutableConnectionState.value == ExportConnectionState.CONNECTED) sendLatestSnapshot()
            }
        }
    }

    @Synchronized
    private fun scheduleReconnect(message: String) {
        publisherJob?.cancel()
        publisherJob = null
        mutableLastError.value = message
        mutableConnectionState.value = ExportConnectionState.ERROR
        if (reconnectJob?.isActive == true || !running) return
        reconnectJob = scope.launch {
            var waitMs = 1_000L
            while (isActive && running && mutableConnectionState.value != ExportConnectionState.CONNECTED) {
                delay(waitMs)
                connect()
                delay(1_000L)
                waitMs = (waitMs * 2).coerceAtMost(10_000L)
            }
        }
    }

    private companion object {
        const val ROUTE_REFERENCE_WIDTH_PIXELS = 1920.0
        const val ROUTE_REFERENCE_HEIGHT_PIXELS = 1080.0
        const val ROUTE_TOLERANCE_PIXELS = 1.5
    }
}
