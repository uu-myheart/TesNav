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
import com.garan.tesnav.homeassistant.HomeAssistantNavigationState
import com.garan.tesnav.homeassistant.TeslaNavigationDestination
import com.garan.tesnav.model.GeoPoint
import com.garan.tesnav.model.NavigationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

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

    private val mutableTeslaSyncEnabled = MutableStateFlow(false)
    val teslaSyncEnabled: StateFlow<Boolean> = mutableTeslaSyncEnabled.asStateFlow()
    private val mutableTeslaNavActivePriority = MutableStateFlow(true)
    val teslaNavActivePriority: StateFlow<Boolean> = mutableTeslaNavActivePriority.asStateFlow()

    private var commaStateReady = false
    private var lastTeslaNavActive: Boolean? = null
    private var lastHomeAssistantNavActive: Boolean? = null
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
        commaStateStore = CommaStateStore()
        homeAssistantClient = HomeAssistantNavigationClient()
        mutableTeslaSyncEnabled.value = preferences().getBoolean(HA_SYNC_ENABLED, false)
        mutableTeslaNavActivePriority.value = preferences().getBoolean(HA_TESLA_NAV_ACTIVE_PRIORITY, true)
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

    fun setTeslaSyncEnabled(enabled: Boolean) {
        if (mutableTeslaSyncEnabled.value == enabled) return
        mutableTeslaSyncEnabled.value = enabled
        preferences().edit().putBoolean(HA_SYNC_ENABLED, enabled).apply()
        resetTeslaSyncTracking()
        if (enabled) startHomeAssistant() else homeAssistantClient.stop()
    }

    fun setTeslaNavActivePriority(enabled: Boolean) {
        if (mutableTeslaNavActivePriority.value == enabled) return
        mutableTeslaNavActivePriority.value = enabled
        preferences().edit().putBoolean(HA_TESLA_NAV_ACTIVE_PRIORITY, enabled).apply()
        applyNavigationSource()
    }

    override fun onDestroy() {
        if (::homeAssistantClient.isInitialized) homeAssistantClient.release()
        if (::exporter.isInitialized) exporter.stop()
        if (::repository.isInitialized) repository.release()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun observeRuntime() {
        scope.launch {
            stateStore.state.collect { state ->
                handleTeslaRouteProgress(state)
                tryStartTeslaNavigation()
                updateNotification()
            }
        }
        scope.launch {
            exporter.connectionState.collect { state ->
                if (state != ExportConnectionState.CONNECTED) {
                    commaStateReady = false
                    lastTeslaNavActive = null
                }
                updateNotification()
            }
        }
        scope.launch {
            commaStateStore.state.collect { state ->
                if (state.timestampMs == 0L || exporter.connectionState.value != ExportConnectionState.CONNECTED) return@collect
                commaStateReady = true
                handleTeslaNavigationActive(state.isTeslaNavActive)
            }
        }
        scope.launch {
            homeAssistantClient.navigationState.collect { state ->
                handleHomeAssistantNavigation(state)
            }
        }
        scope.launch {
            homeAssistantClient.connectionState.collect {
                tryStartTeslaNavigation()
                updateNotification()
            }
        }
    }

    private fun startHomeAssistant() {
        homeAssistantClient.start(BuildConfig.HOME_ASSISTANT_URL, BuildConfig.HOME_ASSISTANT_TOKEN)
    }

    private fun handleTeslaNavigationActive(active: Boolean) {
        if (!mutableTeslaSyncEnabled.value) return
        if (!mutableTeslaNavActivePriority.value) {
            lastTeslaNavActive = active
            return
        }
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

    private fun handleHomeAssistantNavigation(state: HomeAssistantNavigationState) {
        if (!mutableTeslaSyncEnabled.value) return
        if (mutableTeslaNavActivePriority.value) {
            tryStartTeslaNavigation()
            return
        }
        val active = state.navigationActive == true
        if (lastHomeAssistantNavActive == active) {
            if (active) tryStartTeslaNavigation()
            return
        }
        lastHomeAssistantNavActive = active
        if (active) {
            failedTeslaDestination = null
            handleTeslaRouteProgress(stateStore.state.value)
            tryStartTeslaNavigation()
        } else {
            stopTeslaSyncedNavigation()
        }
    }

    private fun applyNavigationSource() {
        if (!mutableTeslaSyncEnabled.value) return
        if (mutableTeslaNavActivePriority.value) {
            lastHomeAssistantNavActive = null
            if (lastTeslaNavActive == false) {
                stopTeslaSyncedNavigation()
            } else {
                tryStartTeslaNavigation()
            }
        } else {
            val haActive = homeAssistantClient.navigationState.value.navigationActive == true
            lastHomeAssistantNavActive = haActive
            if (haActive) {
                failedTeslaDestination = null
                handleTeslaRouteProgress(stateStore.state.value)
                tryStartTeslaNavigation()
            } else {
                stopTeslaSyncedNavigation()
            }
        }
    }

    private fun stopTeslaSyncedNavigation() {
        routeRequestDestination = null
        activeTeslaDestination = null
        failedTeslaDestination = null
        repository.stopNavigation()
    }

    private fun teslaNavActiveGateSatisfied(): Boolean {
        if (!mutableTeslaNavActivePriority.value) return true
        return commaStateReady && lastTeslaNavActive == true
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
        commaStateReady = false
        lastTeslaNavActive = null
        lastHomeAssistantNavActive = null
        routeRequestDestination = null
        activeTeslaDestination = null
        failedTeslaDestination = null
    }

    private fun preferences() = getSharedPreferences(HA_PREFS, MODE_PRIVATE)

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
        const val HA_PREFS = "home_assistant_sync"
        const val HA_SYNC_ENABLED = "enabled"
        const val HA_TESLA_NAV_ACTIVE_PRIORITY = "is_tesla_nav_active_priority"

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, NavigationForegroundService::class.java),
            )
        }
    }
}
