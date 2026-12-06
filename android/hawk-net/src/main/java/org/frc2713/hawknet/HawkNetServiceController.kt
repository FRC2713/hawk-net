package org.frc2713.hawknet

import android.app.Service
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
            onError("Failed to enter foreground service mode", t)
            synchronized(lock) {
                _isRunning.value = false
            }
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
            _isRunning.value = true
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
            _isRunning.value = false
            previous
        }
        if (clientToStop != null) {
            stopClient(clientToStop)
        }
        host.exitForeground()
        host.stopSelf()
    }
}
