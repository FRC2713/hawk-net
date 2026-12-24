package org.frc2713.hawknet.relay.relay

import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.HawkNetConfig
import org.frc2713.hawknet.HawkNetNotificationConfig
import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.HawkNetService
import org.frc2713.hawknet.HawkNetServiceState
import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.relay.MainActivity
import org.frc2713.hawknet.relay.R
import org.frc2713.hawknet.relay.data.RelayPreferences
import org.frc2713.hawknet.relay.data.RelayPreferencesStore

class RelayController(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefsStore = RelayPreferencesStore(appContext)

    val client: HawkNetClient = HawkNetClient.create(
        context = appContext,
        config = HawkNetConfig(
            databaseName = "hawk_net_relay.db",
            relayBuffer = RELAY_BUFFER_CONFIG,
            powerMode = HawkNetPowerMode.ADAPTIVE,
            relayRole = HawkNetRelayRole.PREFERRED,
        ),
    )

    private val _uiState = MutableStateFlow(
        RelayUiState(
            peerIdHex = client.peerIdHex,
            relayBufferMaxBytes = RELAY_BUFFER_CONFIG.maxTotalBytes,
            hasBluetoothPermissions = HawkNetClient.hasRequiredPermissions(appContext),
            isBluetoothEnabled = readBluetoothEnabled(),
        ),
    )
    val uiState: StateFlow<RelayUiState> = _uiState.asStateFlow()

    @Volatile
    private var lastObservedRelayedCount: Long = 0L

    @Volatile
    private var wasServiceRunning: Boolean = HawkNetService.isRunning.value

    @Volatile
    private var expectingServiceStop: Boolean = false

    private var activeTimerJob: Job? = null

    init {
        readInitialBatteryState()
        registerSystemReceivers()
        observeFlows()
    }

    fun toggleRelay() {
        val currentlyWanted = _uiState.value.userWantsRelay
        setUserWantsRelay(!currentlyWanted)
    }

    fun setUserWantsRelay(wanted: Boolean) {
        _uiState.update {
            it.copy(
                userWantsRelay = wanted,
                hasBluetoothPermissions = HawkNetClient.hasRequiredPermissions(appContext),
                isBluetoothEnabled = readBluetoothEnabled(),
            )
        }
        reconcilePolicy()
    }

    fun refreshPermissionsAndBluetooth() {
        _uiState.update {
            it.copy(
                hasBluetoothPermissions = HawkNetClient.hasRequiredPermissions(appContext),
                isBluetoothEnabled = readBluetoothEnabled(),
            )
        }
        reconcilePolicy()
    }

    fun setBatteryThreshold(percent: Int) {
        scope.launch {
            prefsStore.setBatteryThreshold(percent)
        }
    }

    fun setStationModeEnabled(enabled: Boolean) {
        scope.launch {
            prefsStore.setStationModeEnabled(enabled)
        }
    }

    fun completeOnboarding() {
        scope.launch {
            prefsStore.setOnboardingCompleted(true)
        }
    }

    fun clearRelayBuffer() {
        scope.launch {
            client.clearRelayBuffer()
        }
    }

    fun resetLifetimeStats() {
        scope.launch {
            prefsStore.resetLifetimeStats()
        }
    }

    private fun observeFlows() {
        scope.launch {
            prefsStore.preferences.collect { prefs ->
                _uiState.update { it.copy(preferences = prefs) }
                reconcilePolicy()
            }
        }

        scope.launch {
            client.peers.collect { peers ->
                _uiState.update { it.copy(nearbyPeers = peers) }
                if (peers.isNotEmpty()) {
                    prefsStore.updatePeakNearbyPeers(peers.size)
                }
                updateLiveNotificationIfRunning()
            }
        }

        scope.launch {
            client.stats.collect { stats ->
                val delta = RelayFormatters.computeRelayedDelta(
                    previousTotal = lastObservedRelayedCount,
                    currentTotal = stats.recordsRelayedForOthers,
                )
                lastObservedRelayedCount = stats.recordsRelayedForOthers
                if (delta > 0L) {
                    prefsStore.addRecordsRelayed(delta)
                }
                _uiState.update {
                    it.copy(
                        sessionRecordsRelayed = stats.recordsRelayedForOthers,
                        relayBufferRecordCount = stats.relayBufferRecordCount,
                        relayBufferBytes = stats.relayBufferBytes,
                        localRelayWillingness = stats.localRelayWillingness,
                        radioMode = stats.radioMode,
                    )
                }
                updateLiveNotificationIfRunning()
            }
        }

        scope.launch {
            HawkNetService.state.collect { serviceState ->
                if (serviceState is HawkNetServiceState.Error) {
                    // Foreground start failed after start() returned (for example an Android 14+
                    // SecurityException in onStartCommand), so stop asking for the Relay.
                    onServiceStartFailed(serviceState.message, serviceState.cause)
                }
            }
        }

        scope.launch {
            HawkNetService.isRunning.collect { running ->
                val stoppedExternally = wasServiceRunning && !running && !expectingServiceStop
                wasServiceRunning = running
                if (!running) {
                    expectingServiceStop = false
                }
                if (stoppedExternally && _uiState.value.userWantsRelay) {
                    // User tapped "Stop" in the persistent foreground notification
                    _uiState.update {
                        it.copy(
                            userWantsRelay = false,
                            runStatus = RelayRunStatus.STOPPED,
                        )
                    }
                    updateActiveTimer(running = false)
                } else {
                    reconcilePolicy()
                }
            }
        }
    }

    private fun reconcilePolicy() {
        val state = _uiState.value
        val decision = RelayPolicy.evaluate(
            RelayPolicyInput(
                userWantsRelay = state.userWantsRelay,
                hasBluetoothPermissions = state.hasBluetoothPermissions,
                isBluetoothEnabled = state.isBluetoothEnabled,
                batteryPercent = state.batteryPercent,
                isCharging = state.isCharging,
                batteryThresholdPercent = state.preferences.batteryThresholdPercent,
                stationModeEnabled = state.preferences.stationModeEnabled,
            ),
        )

        client.setRelayRole(decision.targetRole)

        if (_uiState.value.runStatus != decision.status) {
            _uiState.update { it.copy(runStatus = decision.status) }
        }

        if (decision.shouldRunMesh) {
            if (!HawkNetService.isRunning.value) {
                expectingServiceStop = false
                try {
                    HawkNetService.start(
                        context = appContext,
                        client = client,
                        notification = buildNotificationConfig(),
                    )
                } catch (t: Throwable) {
                    // Android 12+ refuses foreground-service starts from the background
                    // (for example when a battery broadcast resumes the Relay).
                    onServiceStartFailed("Failed to start HawkNetService", t)
                    return
                }
            } else {
                updateLiveNotificationIfRunning()
            }
            updateActiveTimer(running = true)
        } else {
            if (HawkNetService.isRunning.value) {
                expectingServiceStop = true
                HawkNetService.stop(appContext)
            }
            updateActiveTimer(running = false)
        }
    }

    private fun onServiceStartFailed(message: String, cause: Throwable?) {
        Log.w(TAG, message, cause)
        _uiState.update {
            it.copy(
                userWantsRelay = false,
                runStatus = RelayRunStatus.STOPPED,
            )
        }
        updateActiveTimer(running = false)
    }

    private fun updateActiveTimer(running: Boolean) {
        if (running) {
            if (activeTimerJob?.isActive == true) return
            activeTimerJob = scope.launch {
                while (isActive) {
                    delay(ACTIVE_TIMER_TICK_MS)
                    if (_uiState.value.isActivelyRelaying) {
                        prefsStore.addActiveSeconds(ACTIVE_TIMER_TICK_MS / 1000L)
                    }
                }
            }
        } else {
            activeTimerJob?.cancel()
            activeTimerJob = null
        }
    }

    private fun updateLiveNotificationIfRunning() {
        if (!HawkNetService.isRunning.value) return
        HawkNetService.updateNotification(appContext, buildNotificationConfig())
    }

    private fun buildNotificationConfig(): HawkNetNotificationConfig {
        val state = _uiState.value
        val launchIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            appContext,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return HawkNetNotificationConfig(
            channelId = "hawknet_relay_service",
            channelName = "HawkNet Relay",
            channelDescription = "Keeps offline BLE Mesh relaying active while your screen is off",
            notificationId = 2713,
            title = "HawkNet Relay Active",
            contentText = RelayFormatters.buildNotificationText(
                nearbyPeers = state.nearbyPeers.size,
                recordsRelayed = state.sessionRecordsRelayed,
            ),
            smallIconResId = R.drawable.ic_relay_notification,
            contentIntent = contentPendingIntent,
            stopActionLabel = "Stop",
        )
    }

    private fun readBluetoothEnabled(): Boolean {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter?.isEnabled == true
    }

    private fun readInitialBatteryState() {
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        applyBatteryIntent(intent)
    }

    private fun applyBatteryIntent(intent: Intent?) {
        if (intent == null) return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = if (level >= 0 && scale > 0) {
            ((level * 100) / scale).coerceIn(0, 100)
        } else {
            null
        }
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val charging = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val prev = _uiState.value
        if (prev.batteryPercent != percent || prev.isCharging != charging) {
            _uiState.update {
                it.copy(
                    batteryPercent = percent,
                    isCharging = charging,
                )
            }
            reconcilePolicy()
        }
    }

    private fun registerSystemReceivers() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val btState = intent.getIntExtra(
                            BluetoothAdapter.EXTRA_STATE,
                            BluetoothAdapter.ERROR,
                        )
                        val enabled = btState == BluetoothAdapter.STATE_ON
                        if (_uiState.value.isBluetoothEnabled != enabled) {
                            _uiState.update { it.copy(isBluetoothEnabled = enabled) }
                            reconcilePolicy()
                        }
                    }

                    Intent.ACTION_BATTERY_CHANGED -> applyBatteryIntent(intent)

                    Intent.ACTION_POWER_CONNECTED,
                    Intent.ACTION_POWER_DISCONNECTED,
                    -> readInitialBatteryState()
                }
            }
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(receiver, filter)
            }
        }
    }

    companion object {
        private const val TAG = "HawkNetRelay"
        private const val ACTIVE_TIMER_TICK_MS = 10_000L

        val RELAY_BUFFER_CONFIG = RelayBufferConfig(
            maxTotalBytes = RelayBufferConfig.MAX_TOTAL_BYTES_CEILING, // 32 MB
            maxPerChannelBytes = RelayBufferConfig.MAX_PER_CHANNEL_BYTES_CEILING, // 4 MB
            foreignTtlSec = RelayBufferConfig.MAX_FOREIGN_TTL_SEC_CEILING, // 24 hours
            maxHops = 8,
            maxForeignPullPerSession = RelayBufferConfig.MAX_FOREIGN_PULL_CEILING, // 256
        )
    }
}
