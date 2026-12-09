package com.garan.tesnav.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.amap.api.location.AMapLocationClient
import com.amap.api.maps.MapsInitializer
import com.amap.api.navi.model.AMapNaviPath
import com.garan.tesnav.BuildConfig
import com.garan.tesnav.MainActivity
import com.garan.tesnav.data.CommaStateStore
import com.garan.tesnav.data.NavigationRepository
import com.garan.tesnav.data.NavigationStateStore
import com.garan.tesnav.export.ExportConfig
import com.garan.tesnav.export.ExportConnectionState
import com.garan.tesnav.export.WebSocketNavigationDataExporter
import com.garan.tesnav.homeassistant.HomeAssistantConnectionState
import com.garan.tesnav.homeassistant.HomeAssistantNavigationClient
import com.garan.tesnav.homeassistant.TeslaNavigationDestination
import com.garan.tesnav.model.C3HudState
import com.garan.tesnav.model.GeoPoint
import com.garan.tesnav.model.NavigationState
import com.garan.tesnav.model.ScreenmateTeslaNavState
import com.garan.tesnav.ui.NavigationOverlay
import co.screenmate.can.privileged.PrivilegedBroadcastClient
import co.screenmate.can.privileged.VendorSignals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlin.random.Random

/** Keeps the navigation engine, state callbacks, and WebSocket alive in background. */
class NavigationForegroundService : Service() {
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null

    lateinit var stateStore: NavigationStateStore
        private set
    lateinit var commaStateStore: CommaStateStore
        private set
    lateinit var exporter: WebSocketNavigationDataExporter
        private set
    lateinit var homeAssistantClient: HomeAssistantNavigationClient
        private set
    private lateinit var repository: NavigationRepository
    private lateinit var navigationOverlay: NavigationOverlay
    private val overlayEnabled = MutableStateFlow(false)
    val navigationOverlayEnabled: StateFlow<Boolean> = overlayEnabled.asStateFlow()
    private val pipEnabled = MutableStateFlow(false)
    val navigationPipEnabled: StateFlow<Boolean> = pipEnabled.asStateFlow()
    private val c3HudEnabled = MutableStateFlow(false)
    val c3HudDisplayEnabled: StateFlow<Boolean> = c3HudEnabled.asStateFlow()
    private val fakeC3HudEnabled = MutableStateFlow(false)
    val fakeC3StateEnabled: StateFlow<Boolean> = fakeC3HudEnabled.asStateFlow()

    private val mutableTeslaSyncEnabled = MutableStateFlow(false)
    val teslaSyncEnabled: StateFlow<Boolean> = mutableTeslaSyncEnabled.asStateFlow()
    private val mutableScreenmateTeslaNav = MutableStateFlow(ScreenmateTeslaNavState())
    val screenmateTeslaNav: StateFlow<ScreenmateTeslaNavState> = mutableScreenmateTeslaNav.asStateFlow()
    private var screenmateClient: PrivilegedBroadcastClient? = null
    private val screenmateNavRouteActiveId: Int =
        VendorSignals["UI_NAV_ROUTE_ACTIVE"]?.propertyId ?: 0x21400306
    private val screenmateFollowDistanceId: Int =
        VendorSignals["UI_ACC_FOLLOW_DISTANCE_SETTING"]?.propertyId ?: 0x21400526
    private val screenmateLeftScrollTicksId: Int =
        VendorSignals["VCLEFT_SWC_LEFT_SCROLL_TICKS"]?.propertyId ?: 0x21400474

    private var screenmateReady = false
    private var lastScrollTicks: Int? = null
    private var scrollDownAtElapsed: Long? = null
    private var lastTeslaNavActive: Boolean? = null
    private var routeRequestDestination: TeslaNavigationDestination? = null
    private var activeTeslaDestination: TeslaNavigationDestination? = null
    private var failedTeslaDestination: TeslaNavigationDestination? = null

    inner class LocalBinder : Binder() {
        fun getService(): NavigationForegroundService = this@NavigationForegroundService
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        promoteToForeground("正在启动导航服务")
        acquireWakeLock()

        MapsInitializer.updatePrivacyShow(applicationContext, true, true)
        MapsInitializer.updatePrivacyAgree(applicationContext, true)
        AMapLocationClient.updatePrivacyShow(applicationContext, true, true)
        AMapLocationClient.updatePrivacyAgree(applicationContext, true)

        stateStore = NavigationStateStore()
        navigationOverlay = NavigationOverlay(this)
        overlayEnabled.value = overlayPreferences().getBoolean(NAVIGATION_OVERLAY_ENABLED, false)
        pipEnabled.value = overlayPreferences().getBoolean(NAVIGATION_PIP_ENABLED, false)
        c3HudEnabled.value = overlayPreferences().getBoolean(C3_HUD_ENABLED, false)
        fakeC3HudEnabled.value = overlayPreferences().getBoolean(FAKE_C3_HUD_ENABLED, false)
        commaStateStore = CommaStateStore()
        homeAssistantClient = HomeAssistantNavigationClient()
        mutableTeslaSyncEnabled.value = preferences().getBoolean(HA_SYNC_ENABLED, false)
        repository = NavigationRepository(applicationContext, stateStore) { path ->
            if (!::exporter.isInitialized) return@NavigationRepository
            if (path == null) {
                exporter.clearRoute()
            } else {
                exporter.publishRoute(
                    pathId = path.pathid,
                    totalDistanceMeters = path.allLength,
                    points = path.coordList.orEmpty().map { GeoPoint(it.latitude, it.longitude) },
                )
            }
        }
        repository.initialize()
        exporter = WebSocketNavigationDataExporter(
            config = ExportConfig(
                enabled = BuildConfig.EXPORT_ENABLED,
                webSocketUrl = BuildConfig.WEBSOCKET_URL,
                apiToken = BuildConfig.API_TOKEN,
                intervalMs = BuildConfig.EXPORT_INTERVAL_MS,
            ),
            stateProvider = { stateStore.state.value },
            onCommaState = commaStateStore::set,
        )
        observeRuntime()
        exporter.start()
        startScreenmateClient()
        if (mutableTeslaSyncEnabled.value) startHomeAssistant()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        updateNotification()
        return START_STICKY
    }

    fun planRoute(latitude: Double, longitude: Double): Boolean = repository.planRoute(latitude, longitude)
    fun startRealtime(): Boolean = repository.startRealtime()
    fun startSimulation(): Boolean = repository.startSimulation()
    fun pauseSimulation(): Boolean = repository.pauseSimulation()
    fun resumeSimulation(): Boolean = repository.resumeSimulation()
    fun stopNavigation() = repository.stopNavigation()
    fun currentPath(): AMapNaviPath? = repository.currentPath()

    fun setNavigationOverlayEnabled(enabled: Boolean) {
        overlayEnabled.value = enabled
        overlayPreferences().edit().putBoolean(NAVIGATION_OVERLAY_ENABLED, enabled).apply()
    }

    fun setNavigationPipEnabled(enabled: Boolean) {
        overlayPreferences().edit().putBoolean(NAVIGATION_PIP_ENABLED, enabled).apply()
        pipEnabled.value = enabled
    }

    fun setC3HudDisplayEnabled(enabled: Boolean) {
        overlayPreferences().edit().putBoolean(C3_HUD_ENABLED, enabled).apply()
        c3HudEnabled.value = enabled
    }

    fun setFakeC3StateEnabled(enabled: Boolean) {
        overlayPreferences().edit().putBoolean(FAKE_C3_HUD_ENABLED, enabled).apply()
        fakeC3HudEnabled.value = enabled
    }

    fun setTeslaSyncEnabled(enabled: Boolean) {
        if (mutableTeslaSyncEnabled.value == enabled) return
        mutableTeslaSyncEnabled.value = enabled
        preferences().edit().putBoolean(HA_SYNC_ENABLED, enabled).apply()
        resetTeslaSyncTracking()
        if (enabled) {
            startHomeAssistant()
            applyScreenmateNavActive(mutableScreenmateTeslaNav.value)
        } else {
            homeAssistantClient.stop()
        }
    }

    override fun onDestroy() {
        if (::navigationOverlay.isInitialized) navigationOverlay.hide()
        stopScreenmateClient()
        if (::homeAssistantClient.isInitialized) homeAssistantClient.release()
        if (::exporter.isInitialized) exporter.stop()
        if (::repository.isInitialized) repository.release()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun startScreenmateClient() {
        val client = PrivilegedBroadcastClient(
            applicationContext,
            requestedSignals = intArrayOf(
                screenmateNavRouteActiveId,
                screenmateFollowDistanceId,
                screenmateLeftScrollTicksId,
            ),
        )
        screenmateClient = client
        client.start()
        scope.launch { client.ticks.collect { publishScreenmateTeslaNav() } }
        scope.launch { client.stale.collect { publishScreenmateTeslaNav() } }
    }

    private fun stopScreenmateClient() {
        screenmateClient?.stop()
        screenmateClient = null
        mutableScreenmateTeslaNav.value = ScreenmateTeslaNavState()
        if (::stateStore.isInitialized) {
            stateStore.update { copy(accFollowDistanceSetting = null, swcLeftScrollTicks = null) }
        }
        lastScrollTicks = null
        scrollDownAtElapsed = null
    }

    private fun publishScreenmateTeslaNav() {
        val client = screenmateClient ?: return
        val navId = screenmateNavRouteActiveId
        val navFresh = client.isSignalFresh(navId)
        val navValue = client.latestInt(navId)
        mutableScreenmateTeslaNav.value = ScreenmateTeslaNavState(
            available = navFresh && navValue != null,
            active = navValue.takeIf { navFresh },
        )
        val followFresh = client.isSignalFresh(screenmateFollowDistanceId)
        val followValue = client.latestInt(screenmateFollowDistanceId)?.takeIf { followFresh }
        val scrollFresh = client.isSignalFresh(screenmateLeftScrollTicksId)
        val scrollValue = client.latestInt(screenmateLeftScrollTicksId)?.takeIf { scrollFresh }
        if (!::stateStore.isInitialized) return
        val current = stateStore.state.value
        if (current.accFollowDistanceSetting != followValue || current.swcLeftScrollTicks != scrollValue) {
            stateStore.update {
                copy(accFollowDistanceSetting = followValue, swcLeftScrollTicks = scrollValue)
            }
        }
        noteLeftScroll(scrollValue)
    }

    private fun noteLeftScroll(scrollValue: Int?) {
        if (scrollValue == null || scrollValue == lastScrollTicks) return
        lastScrollTicks = scrollValue
        val now = SystemClock.elapsedRealtime()
        if (scrollValue == 63) {
            scrollDownAtElapsed = now
            return
        }
        if (scrollValue != 1) return
        val downAt = scrollDownAtElapsed
        scrollDownAtElapsed = null
        if (downAt != null && now - downAt < 800L && ::exporter.isInitialized) {
            exporter.sendTrafficLightCapture()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeRuntime() {
        scope.launch {
            val c3States = combine(overlayEnabled, c3HudEnabled, fakeC3HudEnabled) { overlay, enabled, fake ->
                if (overlay && enabled) fake else null
            }.flatMapLatest { fake ->
                when (fake) {
                    null -> flowOf(C3HudState())
                    true -> simulatedC3States()
                    false -> exporter.c3HudState.transformLatest { snapshot ->
                        if (snapshot != null) {
                            // Clear stalled snapshots even when the socket has not reported a disconnect.
                            val remainingMs = C3_HUD_MAX_AGE_MS - (SystemClock.elapsedRealtime() - snapshot.receivedAtMs)
                            if (remainingMs > 0) {
                                emit(snapshot.state)
                                delay(remainingMs)
                            }
                        }
                        emit(C3HudState())
                    }
                }
            }
            combine(stateStore.state, overlayEnabled, c3States) { state, enabled, c3 ->
                if (enabled) state to c3 else null
            }.collect { content ->
                if (content == null) navigationOverlay.hide()
                else navigationOverlay.render(content.first, content.second)
            }
        }
        scope.launch {
            stateStore.state.collect { state ->
                handleTeslaRouteProgress(state)
                tryStartTeslaNavigation()
                updateNotification()
            }
        }
        scope.launch {
            exporter.connectionState.collect {
                updateNotification()
            }
        }
        scope.launch {
            screenmateTeslaNav.collect { applyScreenmateNavActive(it) }
        }
        scope.launch {
            homeAssistantClient.navigationState.collect {
                if (mutableTeslaSyncEnabled.value) tryStartTeslaNavigation()
            }
        }
        scope.launch {
            homeAssistantClient.connectionState.collect {
                tryStartTeslaNavigation()
                updateNotification()
            }
        }
    }

    private fun simulatedC3States() = flow {
        // Each flag is chosen independently, including the two Keep Close states.
        while (true) {
            emit(C3HudState(
                keepCloseStart = Random.nextBoolean(),
                keepCloseStop = Random.nextBoolean(),
                radarFallback = Random.nextBoolean(),
                kickAss = Random.nextBoolean(),
                autoSpeedDecrease = Random.nextBoolean(),
            ))
            delay(1_500L)
        }
    }

    private fun startHomeAssistant() {
        homeAssistantClient.start(BuildConfig.HOME_ASSISTANT_URL, BuildConfig.HOME_ASSISTANT_TOKEN)
    }

    private fun applyScreenmateNavActive(state: ScreenmateTeslaNavState) {
        if (!state.available || state.active == null) {
            screenmateReady = false
            lastTeslaNavActive = null
            return
        }
        screenmateReady = true
        handleTeslaNavigationActive(state.active == 1)
    }

    private fun handleTeslaNavigationActive(active: Boolean) {
        if (!mutableTeslaSyncEnabled.value) return
        if (lastTeslaNavActive == active) {
            if (active) tryStartTeslaNavigation()
            return
        }
        lastTeslaNavActive = active
        if (active) {
            failedTeslaDestination = null
            handleTeslaRouteProgress(stateStore.state.value)
            tryStartTeslaNavigation()
        } else {
            stopTeslaSyncedNavigation()
        }
    }

    private fun stopTeslaSyncedNavigation() {
        routeRequestDestination = null
        activeTeslaDestination = null
        failedTeslaDestination = null
        repository.stopNavigation()
    }

    private fun teslaNavActiveGateSatisfied(): Boolean {
        return screenmateReady && lastTeslaNavActive == true
    }

    private fun tryStartTeslaNavigation() {
        if (!mutableTeslaSyncEnabled.value) return
        if (exporter.connectionState.value != ExportConnectionState.CONNECTED) return
        if (!teslaNavActiveGateSatisfied()) return
        if (homeAssistantClient.connectionState.value != HomeAssistantConnectionState.CONNECTED) return

        val homeAssistantState = homeAssistantClient.navigationState.value
        if (homeAssistantState.navigationActive != true) return
        val destination = homeAssistantState.destination ?: return
        if (destination == activeTeslaDestination || destination == routeRequestDestination || destination == failedTeslaDestination) return

        val navigationState = stateStore.state.value
        if (navigationState.latitude == null || navigationState.longitude == null) return
        val accepted = repository.planRoute(
            latitude = destination.latitude,
            longitude = destination.longitude,
            startedFromTeslaSync = true,
        )
        if (accepted) {
            routeRequestDestination = destination
        } else {
            failedTeslaDestination = destination
        }
    }

    private fun handleTeslaRouteProgress(state: NavigationState) {
        val requestedDestination = routeRequestDestination ?: return
        if (!mutableTeslaSyncEnabled.value || !teslaNavActiveGateSatisfied()) return

        if (state.routePlanned && state.startedFromTeslaSync) {
            val latestDestination = homeAssistantClient.navigationState.value.destination
            routeRequestDestination = null
            if (latestDestination != requestedDestination) {
                tryStartTeslaNavigation()
            } else if (repository.startRealtime()) {
                activeTeslaDestination = requestedDestination
                failedTeslaDestination = null
            } else {
                failedTeslaDestination = requestedDestination
            }
        } else if (state.errorMessage?.startsWith("路线规划失败") == true ||
            state.errorMessage?.startsWith("路线规划请求失败") == true
        ) {
            routeRequestDestination = null
            failedTeslaDestination = requestedDestination
        }
    }

    private fun resetTeslaSyncTracking() {
        screenmateReady = false
        lastTeslaNavActive = null
        routeRequestDestination = null
        activeTeslaDestination = null
        failedTeslaDestination = null
    }

    private fun preferences() = getSharedPreferences(HA_PREFS, MODE_PRIVATE)

    private fun overlayPreferences() = getSharedPreferences("navigation_overlay", MODE_PRIVATE)

    private fun updateNotification() {
        if (!::stateStore.isInitialized || !::exporter.isInitialized) return
        val content = "${stateStore.state.value.navigationMode.name} · Comma ${exporter.connectionState.value.name}"
        getSystemService(NotificationManager::class.java)?.notify(
            NOTIFICATION_ID,
            buildNotification(content),
        )
    }

    private fun promoteToForeground(content: String) {
        val notification = buildNotification(content)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(content: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            pendingFlags(),
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NavigationForegroundService::class.java).setAction(ACTION_STOP_SERVICE),
            pendingFlags(),
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("TesNav 后台导航")
            .setContentText(content)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "停止后台服务", stopIntent)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TesNav 后台导航",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "保持导航回调和 WebSocket 在后台运行"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val powerManager = getSystemService(PowerManager::class.java) ?: return
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TesNav:NavigationRuntime").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private fun pendingFlags(): Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    companion object {
        private const val ACTION_STOP_SERVICE = "com.garan.tesnav.action.STOP_RUNTIME"
        private const val CHANNEL_ID = "tesnav_navigation_runtime"
        private const val NOTIFICATION_ID = 1001
        private const val NAVIGATION_OVERLAY_ENABLED = "enabled"
        private const val NAVIGATION_PIP_ENABLED = "pip_enabled"
        private const val C3_HUD_ENABLED = "c3_hud_enabled"
        private const val FAKE_C3_HUD_ENABLED = "fake_c3_hud_enabled"
        private const val C3_HUD_MAX_AGE_MS = 2_000L
        const val HA_PREFS = "home_assistant_sync"
        const val HA_SYNC_ENABLED = "enabled"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, NavigationForegroundService::class.java),
            )
        }
    }
}
