package org.frc2713.hawknet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.flow.StateFlow

/**
 * Opt-in Android connected-device Foreground Service for keeping the HawkNet BLE Mesh
 * active while the screen is off (e.g., mentor pocket-relay mode or dedicated relay tablet).
 *
 * Foreground-only apps using [HawkNetClient] directly do NOT need to declare this service,
 * foreground-service permissions, or notifications.
 *
 * To opt in, declare the service and connected-device foreground-service permissions in your
 * app's `AndroidManifest.xml`:
 * ```xml
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 * <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
 * <!-- Optional on Android 13+ to display the ongoing notification -->
 * <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
 *
 * <application ...>
 *     <service
 *         android:name="org.frc2713.hawknet.HawkNetService"
 *         android:exported="false"
 *         android:foregroundServiceType="connectedDevice" />
 * </application>
 * ```
 *
 * Then start and stop relaying with:
 * ```kotlin
 * HawkNetService.start(context, hawkNetClient)
 * // ...
 * HawkNetService.stop(context)
 * ```
 */
open class HawkNetService : Service() {

    inner class LocalBinder : Binder() {
        val service: HawkNetService
            get() = this@HawkNetService

        val client: HawkNetClient?
            get() = controller.currentClient()
    }

    private val binder = LocalBinder()

    private val host = object : HawkNetServiceHost {
        override fun enterForeground(config: HawkNetNotificationConfig) {
            val notification = buildNotification(config)
            startForeground(
                config.notificationId,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        }

        override fun updateForegroundNotification(config: HawkNetNotificationConfig) {
            val notification = buildNotification(config)
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(config.notificationId, notification)
        }

        override fun exitForeground() {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }

        override fun stopSelf() {
            this@HawkNetService.stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeServiceContext = applicationContext
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeServiceContext = applicationContext
        return controller.onStartCommand(intent?.action, host)
    }

    override fun onDestroy() {
        controller.onDestroy()
        super.onDestroy()
    }

    /**
     * Ensures the notification channel exists and builds the ongoing foreground notification.
     * Subclasses may override this to further customize notification appearance.
     */
    protected open fun buildNotification(config: HawkNetNotificationConfig): Notification {
        ensureNotificationChannel(config)
        val builder = Notification.Builder(this, config.channelId)
            .setSmallIcon(config.smallIconResId)
            .setContentTitle(config.title)
            .setContentText(config.contentText)
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)

        config.contentIntent?.let { builder.setContentIntent(it) }

        val stopLabel = config.stopActionLabel
        if (!stopLabel.isNullOrBlank()) {
            val stopPendingIntent = PendingIntent.getService(
                this,
                STOP_ACTION_REQUEST_CODE,
                createStopIntent(this, this::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(
                Notification.Action.Builder(null, stopLabel, stopPendingIntent).build(),
            )
        }

        return builder.build()
    }

    private fun ensureNotificationChannel(config: HawkNetNotificationConfig) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(config.channelId)
        if (existing == null) {
            val channel = NotificationChannel(
                config.channelId,
                config.channelName,
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = config.channelDescription
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "HawkNetService"
        private const val STOP_ACTION_REQUEST_CODE = 27130

        const val ACTION_START = "org.frc2713.hawknet.action.START_SERVICE"
        const val ACTION_STOP = "org.frc2713.hawknet.action.STOP_SERVICE"
        const val ACTION_UPDATE_NOTIFICATION = "org.frc2713.hawknet.action.UPDATE_NOTIFICATION"

        @Volatile
        private var activeServiceContext: Context? = null

        private val controller = HawkNetServiceController<HawkNetClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = {
                val ctx = activeServiceContext
                    ?: error("HawkNetService started without an initialized Context")
                HawkNetClient.create(ctx)
            },
            onError = { message, error ->
                Log.e(TAG, message, error)
            },
        )

        /**
         * Emits `true` from the moment [start] is requested until [HawkNetService] stops or fails
         * to enter foreground mode, so `if (!HawkNetService.isRunning.value) mesh.stop()` in
         * `Activity.onStop()` is safe even before `onStartCommand()` runs.
         */
        val isRunning: StateFlow<Boolean>
            get() = controller.isRunning

        /**
         * Live lifecycle and error state of [HawkNetService].
         */
        val state: StateFlow<HawkNetServiceState>
            get() = controller.state

        /**
         * Most recent foreground-start failure (e.g. Android 14+ `SecurityException`), or `null`
         * when running cleanly.
         */
        val lastError: StateFlow<Throwable?>
            get() = controller.lastError

        /**
         * Attaches an existing [HawkNetClient] instance for [HawkNetService] to start and stop.
         */
        fun attachClient(client: HawkNetClient) {
            controller.attachClient(client)
        }

        /**
         * Detaches a previously attached [HawkNetClient].
         * If [client] is non-null, detaches only if it matches the currently attached instance.
         */
        fun detachClient(client: HawkNetClient? = null) {
            controller.detachClient(client)
        }

        /**
         * Registers a factory invoked when [HawkNetService] starts (or restarts after process
         * death via `START_STICKY`) without an attached [HawkNetClient].
         */
        fun setClientProvider(provider: ((Context) -> HawkNetClient)?) {
            if (provider != null) {
                controller.setClientProvider {
                    val ctx = activeServiceContext
                        ?: error("HawkNetService started without an initialized Context")
                    provider(ctx)
                }
            } else {
                controller.setClientProvider(null)
            }
        }

        /**
         * Attaches [client], configures notification metadata, and starts [HawkNetService]
         * in foreground connected-device mode.
         */
        fun start(
            context: Context,
            client: HawkNetClient,
            notification: HawkNetNotificationConfig = HawkNetNotificationConfig(),
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ) {
            attachClient(client)
            start(context = context, notification = notification, serviceClass = serviceClass)
        }

        /**
         * Configures notification metadata and starts [HawkNetService] in foreground
         * connected-device mode using the attached client, registered client provider, or a
         * default [HawkNetClient].
         */
        fun start(
            context: Context,
            notification: HawkNetNotificationConfig = HawkNetNotificationConfig(),
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ) {
            val appContext = context.applicationContext
            activeServiceContext = appContext
            controller.setNotificationConfig(notification)
            controller.markStartRequested()
            try {
                appContext.startForegroundService(createStartIntent(appContext, serviceClass))
            } catch (t: Throwable) {
                controller.onStartFailed("Failed to start foreground service", t)
                throw t
            }
        }

        /**
         * Updates the ongoing notification metadata while [HawkNetService] is running.
         */
        fun updateNotification(
            context: Context,
            notification: HawkNetNotificationConfig,
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ) {
            val appContext = context.applicationContext
            controller.setNotificationConfig(notification)
            if (controller.isRunning.value) {
                appContext.startService(createUpdateNotificationIntent(appContext, serviceClass))
            }
        }

        /**
         * Stops [HawkNetService], stops its managed [HawkNetClient], clears any statically
         * attached client reference, and removes the foreground notification.
         */
        fun stop(
            context: Context,
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ) {
            val appContext = context.applicationContext
            if (controller.state.value == HawkNetServiceState.Running) {
                try {
                    appContext.startService(createStopIntent(appContext, serviceClass))
                } catch (_: IllegalStateException) {
                    controller.cancelPendingStart()
                    appContext.stopService(Intent(appContext, serviceClass))
                }
            } else {
                controller.cancelPendingStart()
                appContext.stopService(Intent(appContext, serviceClass))
            }
        }

        fun createStartIntent(
            context: Context,
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ): Intent = Intent(context, serviceClass).setAction(ACTION_START)

        fun createStopIntent(
            context: Context,
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ): Intent = Intent(context, serviceClass).setAction(ACTION_STOP)

        fun createUpdateNotificationIntent(
            context: Context,
            serviceClass: Class<out HawkNetService> = HawkNetService::class.java,
        ): Intent = Intent(context, serviceClass).setAction(ACTION_UPDATE_NOTIFICATION)
    }
}
