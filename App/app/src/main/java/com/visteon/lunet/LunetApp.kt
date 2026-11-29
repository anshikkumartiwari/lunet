package com.visteon.lunet

import android.app.Application
import android.content.Intent
import android.os.Build
import android.util.Log
import com.visteon.lunet.ble.BleConnectionState
import com.visteon.lunet.ble.ClusterTelemetry
import com.visteon.lunet.ble.DriveMode
import com.visteon.lunet.ble.Gear
import com.visteon.lunet.ble.LunetBleManager
import com.visteon.lunet.ble.LunetBleService
import com.visteon.lunet.ble.NavDirection
import com.visteon.lunet.bridge.CarKeyEvent
import com.visteon.lunet.bridge.CarKeyManager
import com.visteon.lunet.bridge.MediaBridgeManager
import com.visteon.lunet.bridge.PhoneFinderManager
import com.visteon.lunet.bridge.SyncEngine
import com.visteon.lunet.bridge.TelephonyBridgeManager
import com.visteon.lunet.bridge.VideoCastManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class LunetApp : Application() {

    private val tag = "LunetApp"
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var bleManager: LunetBleManager
        private set
    lateinit var mediaBridge: MediaBridgeManager
        private set
    lateinit var telephonyBridge: TelephonyBridgeManager
        private set
    lateinit var phoneFinder: PhoneFinderManager
        private set
    lateinit var syncEngine: SyncEngine
        private set
    lateinit var carKeyManager: CarKeyManager
        private set
    lateinit var videoCastManager: VideoCastManager
        private set

    // Feature toggles for Bridge screen
    val syncMusicEnabled = MutableStateFlow(true)
    val syncNotifsEnabled = MutableStateFlow(true)
    val syncNavEnabled = MutableStateFlow(true)
    val syncCallsEnabled = MutableStateFlow(true)
    val syncTimeBattWeather = MutableStateFlow(true)
    val autoReconnectEnabled = MutableStateFlow(true)

    // Cluster telemetry state
    private val _telemetry = MutableStateFlow(ClusterTelemetry())
    val telemetry: StateFlow<ClusterTelemetry> = _telemetry.asStateFlow()

    // Recent notifications mirror cache
    private val _recentNotifications = MutableStateFlow<List<com.visteon.lunet.ble.NotifMirrorItem>>(emptyList())
    val recentNotifications: StateFlow<List<com.visteon.lunet.ble.NotifMirrorItem>> = _recentNotifications.asStateFlow()

    // Notification listener active flag
    private val _isNotificationListenerActive = MutableStateFlow(false)
    val isNotificationListenerActive: StateFlow<Boolean> = _isNotificationListenerActive.asStateFlow()

    private var syncPeriodicJob: Job? = null
    private var weatherPeriodicJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        instance = this

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(tag, "FATAL UNCAUGHT EXCEPTION on thread ${thread.name}: ${throwable.message}", throwable)
            try {
                val crashFile = java.io.File(filesDir, "last_crash.txt")
                val sw = java.io.StringWriter()
                val pw = java.io.PrintWriter(sw)
                throwable.printStackTrace(pw)
                crashFile.writeText(sw.toString())
            } catch (_: Exception) {}
            defaultHandler?.uncaughtException(thread, throwable)
        }

        bleManager = LunetBleManager(this)
        mediaBridge = MediaBridgeManager(this)
        phoneFinder = PhoneFinderManager(this)
        syncEngine = SyncEngine(this) { packet ->
            bleManager.enqueuePacket(packet)
        }

        telephonyBridge = TelephonyBridgeManager(this) { callPacket ->
            if (syncCallsEnabled.value) {
                bleManager.enqueuePacket(callPacket)
            }
        }

        carKeyManager = CarKeyManager(this) { event, isLocked ->
            Log.i(tag, "CarKey event received: $event (isLocked=$isLocked)")
            when (event) {
                CarKeyEvent.SINGLE_CLICK -> {
                    val cmd = if (isLocked) "CMD:LOCK:LOCK" else "CMD:LOCK:UNLOCK"
                    bleManager.enqueuePacket(cmd)
                    _telemetry.value = _telemetry.value.copy(
                        latestAlertText = if (isLocked) "Doors Locked" else "Doors Unlocked"
                    )
                }
                CarKeyEvent.DOUBLE_CLICK -> {
                    startCarBuzzer()
                }
            }
        }

        videoCastManager = VideoCastManager(this) { packet ->
            bleManager.enqueuePacket(packet)
        }

        observeIncomingBlePackets()
        observeMediaChanges()
        observeConnectionState()
    }

    fun setNotificationListenerActive(active: Boolean) {
        _isNotificationListenerActive.value = active
    }

    fun startBleForegroundService() {
        try {
            val serviceIntent = Intent(this, LunetBleService::class.java).apply {
                action = LunetBleService.ACTION_CONNECT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.e(tag, "Failed to start BLE foreground service: ${e.message}")
        }
    }

    private fun observeConnectionState() {
        appScope.launch {
            bleManager.connectionState.collectLatest { state ->
                if (state == BleConnectionState.CONNECTED) {
                    delay(300)
                    if (syncTimeBattWeather.value) {
                        syncEngine.triggerFullSync()
                        syncEngine.fetchLiveWeatherAndSend()
                    }
                    if (syncMusicEnabled.value) {
                        bleManager.enqueuePacket(mediaBridge.formatMediaPacket())
                    }
                    startPeriodicSync()
                    startWeatherPeriodicSync()
                } else {
                    stopPeriodicSync()
                    stopWeatherPeriodicSync()
                }
            }
        }
    }

    private fun startPeriodicSync() {
        syncPeriodicJob?.cancel()
        syncPeriodicJob = appScope.launch {
            while (isActive && bleManager.connectionState.value == BleConnectionState.CONNECTED) {
                delay(60000)
                if (syncTimeBattWeather.value) {
                    syncEngine.triggerFullSync()
                }
            }
        }
    }

    private fun stopPeriodicSync() {
        syncPeriodicJob?.cancel()
        syncPeriodicJob = null
    }

    private fun startWeatherPeriodicSync() {
        weatherPeriodicJob?.cancel()
        weatherPeriodicJob = appScope.launch {
            while (isActive && bleManager.connectionState.value == BleConnectionState.CONNECTED) {
                // Weather sync every 20 minutes while connected
                delay(20 * 60 * 1000L)
                if (syncTimeBattWeather.value) {
                    Log.i(tag, "Executing 20-minute automatic weather sync")
                    syncEngine.fetchLiveWeatherAndSend()
                }
            }
        }
    }

    private fun stopWeatherPeriodicSync() {
        weatherPeriodicJob?.cancel()
        weatherPeriodicJob = null
    }

    private fun observeMediaChanges() {
        appScope.launch {
            mediaBridge.playbackInfo.collectLatest { info ->
                _telemetry.value = _telemetry.value.copy(
                    nowPlayingTitle = info.title,
                    nowPlayingArtist = info.artist,
                    isMediaPlaying = info.isPlaying,
                    mediaProgress = info.progressPercent,
                    mediaVolume = info.volumePercent
                )
                if (syncMusicEnabled.value && bleManager.connectionState.value == BleConnectionState.CONNECTED) {
                    bleManager.enqueuePacket(mediaBridge.formatMediaPacket())
                }
            }
        }
    }

    private fun observeIncomingBlePackets() {
        appScope.launch {
            bleManager.incomingPackets.collect { rawPkt ->
                handleIncomingClusterPacket(rawPkt)
            }
        }
    }

    private fun handleIncomingClusterPacket(pkt: String) {
        Log.i(tag, "Dispatching incoming cluster packet: $pkt")
        when {
            pkt.startsWith("CMD:MEDIA:") || pkt.startsWith("CMD:VOL:") || pkt.startsWith("CMD:EQ:") -> {
                mediaBridge.handleClusterCommand(pkt)
            }
            pkt.startsWith("CMD:CALL:") -> telephonyBridge.handleClusterCommand(pkt)
            pkt == "CMD:PHONE:PING" -> phoneFinder.triggerAlarm("ESP32 Cluster Ping")
            pkt == "CMD:SYNC:REQ" -> {
                if (syncTimeBattWeather.value) {
                    syncEngine.triggerFullSync()
                    syncEngine.fetchLiveWeatherAndSend()
                }
                if (syncMusicEnabled.value) {
                    bleManager.enqueuePacket(mediaBridge.formatMediaPacket())
                }
            }
            pkt.startsWith("EVT:GEAR:") -> {
                val gChar = pkt.substringAfter("EVT:GEAR:").trim().firstOrNull() ?: 'P'
                val gear = when (gChar) {
                    'P' -> Gear.PARK
                    'R' -> Gear.REVERSE
                    'N' -> Gear.NEUTRAL
                    'D' -> Gear.DRIVE
                    else -> Gear.PARK
                }
                _telemetry.value = _telemetry.value.copy(gear = gear)
            }
            pkt.startsWith("EVT:MODE:") -> {
                val mStr = pkt.substringAfter("EVT:MODE:").trim()
                val mode = when (mStr) {
                    "ECO" -> DriveMode.ECO
                    "SPORT" -> DriveMode.SPORT
                    else -> DriveMode.COMFORT
                }
                _telemetry.value = _telemetry.value.copy(mode = mode)
            }
            pkt == "EVT:LOCK:LOCKED" -> {
                carKeyManager.setCarLockedFromCluster(true)
                _telemetry.value = _telemetry.value.copy(latestAlertText = "Doors Locked")
            }
            pkt == "EVT:LOCK:UNLOCKED" -> {
                carKeyManager.setCarLockedFromCluster(false)
                _telemetry.value = _telemetry.value.copy(latestAlertText = "Doors Unlocked")
            }
            pkt == "EVT:BUZZER:ALERT" -> {
                _isCarBuzzerActive.value = true
                _telemetry.value = _telemetry.value.copy(latestAlertText = "Car Alarm Active")
            }
            pkt == "EVT:BUZZER:STOP" -> {
                _isCarBuzzerActive.value = false
                _telemetry.value = _telemetry.value.copy(latestAlertText = "Car Alarm Silenced")
            }
            pkt.startsWith("NET:IP|") -> {
                val ip = pkt.substringAfter("NET:IP|").trim()
                if (ip.isNotEmpty() && ip != "DISCONNECTED") {
                    videoCastManager.setClusterIp(ip)
                    Log.i(tag, "Discovered Cluster IP: $ip")
                }
            }
            pkt == "EVT:CAST:STOPPED" -> {
                videoCastManager.stopCasting()
            }
        }
    }

    var notifListenerService: com.visteon.lunet.bridge.LunetNotificationListenerService? = null

    fun syncNotificationHistory() {
        notifListenerService?.syncRecentNotificationsHistory()
    }

    fun onNotificationCaptured(appName: String, message: String) {
        val cleanApp = LunetBleManager.sanitizeField(appName).take(20)
        val cleanMsg = LunetBleManager.sanitizeField(message).take(50)
        val item = com.visteon.lunet.ble.NotifMirrorItem(appName = cleanApp, message = cleanMsg)
        val currentList = _recentNotifications.value.toMutableList()
        currentList.add(0, item)
        _recentNotifications.value = currentList.take(5)

        _telemetry.value = _telemetry.value.copy(
            latestAlertText = "$cleanApp: $cleanMsg"
        )

        if (syncNotifsEnabled.value) {
            val notifPacket = "NOTIF:$cleanApp|$cleanMsg"
            bleManager.enqueuePacket(notifPacket)
        }
    }

    fun onNavigationUpdated(
        maneuver: String,
        distMeters: Int,
        street: String,
        etaMin: Int,
        remKm: Float,
        rawPacket: String
    ) {
        val dir = when (maneuver) {
            "LEFT" -> NavDirection.LEFT
            "RIGHT" -> NavDirection.RIGHT
            "UTURN" -> NavDirection.UTURN
            else -> NavDirection.STRAIGHT
        }
        _telemetry.value = _telemetry.value.copy(
            navDirection = dir,
            navDistanceM = distMeters,
            navStreet = street,
            navEtaMin = etaMin,
            navRemKm = remKm
        )
        if (syncNavEnabled.value) {
            bleManager.enqueuePacket(rawPacket)
        }
    }

    fun onNavigationDismissed() {
        _telemetry.value = _telemetry.value.copy(
            navDirection = NavDirection.STRAIGHT,
            navDistanceM = 0,
            navStreet = "Start route in Google Maps",
            navEtaMin = 0,
            navRemKm = 0f
        )
        if (syncNavEnabled.value) {
            bleManager.enqueuePacket("NAV:IDLE")
        }
    }

    // Demo Remote Controls
    fun setSpeed(spd: Float) {
        _telemetry.value = _telemetry.value.copy(speedKmh = spd)
        bleManager.enqueuePacket(String.format(java.util.Locale.US, "SPEED:%.1f", spd))
    }

    fun setSpeedLimit(limit: Int) {
        _telemetry.value = _telemetry.value.copy(speedLimitKmh = limit)
        bleManager.enqueuePacket("LIMIT:$limit")
    }

    fun setGear(gear: Gear) {
        _telemetry.value = _telemetry.value.copy(gear = gear)
        bleManager.enqueuePacket("GEAR:${gear.code}")
    }

    fun setDriveMode(mode: DriveMode) {
        _telemetry.value = _telemetry.value.copy(mode = mode)
        bleManager.enqueuePacket("MODE:${mode.label}")
    }

    fun setSoc(soc: Float) {
        _telemetry.value = _telemetry.value.copy(evSocPercent = soc)
        bleManager.enqueuePacket(String.format(java.util.Locale.US, "SOC:%.1f", soc))
    }

    // Car Buzzer Controls (Cluster Alarm)
    private val _isCarBuzzerActive = MutableStateFlow(false)
    val isCarBuzzerActive: StateFlow<Boolean> = _isCarBuzzerActive.asStateFlow()
    private var carBuzzerJob: Job? = null

    fun toggleCarBuzzer() {
        if (_isCarBuzzerActive.value) {
            stopCarBuzzer()
        } else {
            startCarBuzzer()
        }
    }

    fun startCarBuzzer() {
        _isCarBuzzerActive.value = true
        bleManager.enqueuePacket("CMD:BUZZER:ALERT")
        _telemetry.value = _telemetry.value.copy(latestAlertText = "Car Alarm Active")
        carBuzzerJob?.cancel()
        carBuzzerJob = appScope.launch {
            delay(3600) // matches cluster hardware alert duration
            _isCarBuzzerActive.value = false
        }
    }

    fun stopCarBuzzer() {
        _isCarBuzzerActive.value = false
        carBuzzerJob?.cancel()
        carBuzzerJob = null
        bleManager.enqueuePacket("CMD:BUZZER:STOP")
        _telemetry.value = _telemetry.value.copy(latestAlertText = "Car Alarm Silenced")
    }

    companion object {
        var instance: LunetApp? = null
            private set
    }
}
