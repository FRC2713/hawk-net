package org.frc2713.hawknet

import android.app.Service
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observable lifecycle state of [HawkNetService].
 */
sealed class HawkNetServiceState {
    data object Stopped : HawkNetServiceState()
    data object Starting : HawkNetServiceState()
    data object Running : HawkNetServiceState()
    data class Error(
        val message: String,
        val cause: Throwable? = null,
    ) : HawkNetServiceState()
}

internal interface HawkNetServiceHost {
    fun enterForeground(config: HawkNetNotificationConfig)
    fun updateForegroundNotification(config: HawkNetNotificationConfig)
    fun exitForeground()
    fun stopSelf()
}

/**
 * Pure-JVM lifecycle controller for [HawkNetService].
 *
 * Isolates foreground transition ordering, client resolution, notification updates, and
 * idempotent teardown from Android's [Service] framework so all behavior is unit-testable.
 */
internal class HawkNetServiceController<C : Any>(
    private val startClient: (C) -> Unit,
    private val stopClient: (C) -> Unit,
    private val createDefaultClient: () -> C,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val lock = Any()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _state = MutableStateFlow<HawkNetServiceState>(HawkNetServiceState.Stopped)
    val state: StateFlow<HawkNetServiceState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<Throwable?>(null)
    val lastError: StateFlow<Throwable?> = _lastError.asStateFlow()

    fun markStartRequested() {
        synchronized(lock) {
            _lastError.value = null
            if (!_isRunning.value) {
                _state.value = HawkNetServiceState.Starting
            }
            _isRunning.value = true
        }
    }

    fun onStartFailed(message: String, error: Throwable) {
        onError(message, error)
        synchronized(lock) {
            _isRunning.value = false
            _lastError.value = error
            _state.value = HawkNetServiceState.Error(message, error)
        }
    }

    fun cancelPendingStart() {
        synchronized(lock) {
            if (_state.value != HawkNetServiceState.Running) {
                activeClient = null
                attachedClient = null
                _isRunning.value = false
                _state.value = HawkNetServiceState.Stopped
            }
        }
    }

    @Volatile
    private var attachedClient: C? = null

    @Volatile
    private var clientProvider: (() -> C)? = null

    @Volatile
    private var activeClient: C? = null

    @Volatile
    private var notificationConfig: HawkNetNotificationConfig = HawkNetNotificationConfig()

    fun currentClient(): C? = activeClient ?: attachedClient

    fun currentNotificationConfig(): HawkNetNotificationConfig = notificationConfig

    fun attachClient(client: C) {
        synchronized(lock) {
            attachedClient = client
        }
    }

    fun detachClient(client: C? = null) {
        synchronized(lock) {
            if (client == null || attachedClient === client) {
                attachedClient = null
            }
        }
    }

    fun setClientProvider(provider: (() -> C)?) {
        synchronized(lock) {
            clientProvider = provider
        }
    }

    fun setNotificationConfig(config: HawkNetNotificationConfig) {
        synchronized(lock) {
            notificationConfig = config
        }
    }

    fun onStartCommand(action: String?, host: HawkNetServiceHost): Int {
        return when (action) {
            HawkNetService.ACTION_STOP -> {
                stopActive(host)
                Service.START_NOT_STICKY
            }
            HawkNetService.ACTION_UPDATE_NOTIFICATION -> {
                val running = synchronized(lock) { _isRunning.value }
                if (running) {
                    host.updateForegroundNotification(notificationConfig)
                    Service.START_STICKY
                } else {
                    host.stopSelf()
                    Service.START_NOT_STICKY
                }
            }
            HawkNetService.ACTION_START, null -> {
                startActive(host)
            }
            else -> {
                if (_isRunning.value) Service.START_STICKY else Service.START_NOT_STICKY
            }
        }
    }

    fun onDestroy() {
        val clientToStop: C? = synchronized(lock) {
            val previous = activeClient
            activeClient = null
            _isRunning.value = false
            if (_state.value !is HawkNetServiceState.Error) {
                _state.value = HawkNetServiceState.Stopped
            }
            previous
        }
        if (clientToStop != null) {
            stopClient(clientToStop)
        }
    }

    private fun startActive(host: HawkNetServiceHost): Int {
        val config = notificationConfig
        try {
            host.enterForeground(config)
        } catch (t: Throwable) {
            onStartFailed("Failed to enter foreground service mode", t)
            host.stopSelf()
            return Service.START_NOT_STICKY
        }

        val previousClientToStop: C?
        val resolvedClient: C
        synchronized(lock) {
            val existing = activeClient
            val candidate = attachedClient
                ?: existing
                ?: clientProvider?.invoke()
                ?: createDefaultClient()

            previousClientToStop = if (existing != null && existing !== candidate) {
                existing
            } else {
                null
            }
            activeClient = candidate
            resolvedClient = candidate
            _lastError.value = null
            _isRunning.value = true
            _state.value = HawkNetServiceState.Running
        }

        if (previousClientToStop != null) {
            stopClient(previousClientToStop)
        }
        startClient(resolvedClient)
        return Service.START_STICKY
    }

    private fun stopActive(host: HawkNetServiceHost) {
        val clientToStop: C? = synchronized(lock) {
            val previous = activeClient
            activeClient = null
            attachedClient = null
            _isRunning.value = false
            _state.value = HawkNetServiceState.Stopped
            previous
        }
        if (clientToStop != null) {
            stopClient(clientToStop)
        }
        host.exitForeground()
        host.stopSelf()
    }
}
