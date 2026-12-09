package org.frc2713.hawknet

import android.app.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HawkNetServiceTest {

    private class FakeClient(val name: String = "default") {
        var startCount = 0
        var stopCount = 0
        var running = false

        fun start(events: MutableList<String>? = null) {
            startCount++
            running = true
            events?.add("client.start:$name")
        }

        fun stop(events: MutableList<String>? = null) {
            stopCount++
            running = false
            events?.add("client.stop:$name")
        }
    }

    private class FakeServiceHost(
        private val events: MutableList<String> = mutableListOf(),
        private val failForeground: (() -> Throwable)? = null,
    ) : HawkNetServiceHost {
        var foregroundConfig: HawkNetNotificationConfig? = null
        var foregroundEnterCount = 0
        var notificationUpdateCount = 0
        var foregroundExitCount = 0
        var stopSelfCount = 0

        override fun enterForeground(config: HawkNetNotificationConfig) {
            failForeground?.invoke()?.let { throw it }
            foregroundEnterCount++
            foregroundConfig = config
            events.add("host.enterForeground:${config.title}")
        }

        override fun updateForegroundNotification(config: HawkNetNotificationConfig) {
            notificationUpdateCount++
            foregroundConfig = config
            events.add("host.updateNotification:${config.title}")
        }

        override fun exitForeground() {
            foregroundExitCount++
            events.add("host.exitForeground")
        }

        override fun stopSelf() {
            stopSelfCount++
            events.add("host.stopSelf")
        }
    }

    @Test
    fun notificationConfigProvidesSensibleDefaults() {
        val config = HawkNetNotificationConfig()

        assertEquals(HawkNetNotificationConfig.DEFAULT_CHANNEL_ID, config.channelId)
        assertEquals(HawkNetNotificationConfig.DEFAULT_CHANNEL_NAME, config.channelName)
        assertEquals(HawkNetNotificationConfig.DEFAULT_NOTIFICATION_ID, config.notificationId)
        assertTrue(config.notificationId > 0)
        assertTrue(config.title.isNotBlank())
        assertTrue(config.contentText.isNotBlank())
        assertNull(config.contentIntent)
        assertEquals(HawkNetNotificationConfig.DEFAULT_STOP_ACTION_LABEL, config.stopActionLabel)
    }

    @Test(expected = IllegalArgumentException::class)
    fun notificationConfigRejectsBlankChannelId() {
        HawkNetNotificationConfig(channelId = "   ")
    }

    @Test(expected = IllegalArgumentException::class)
    fun notificationConfigRejectsBlankChannelName() {
        HawkNetNotificationConfig(channelName = "")
    }

    @Test(expected = IllegalArgumentException::class)
    fun notificationConfigRejectsNonPositiveNotificationId() {
        HawkNetNotificationConfig(notificationId = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun notificationConfigRejectsBlankTitle() {
        HawkNetNotificationConfig(title = " ")
    }

    @Test
    fun startEntersForegroundBeforeStartingAttachedClientAndReturnsSticky() {
        val events = mutableListOf<String>()
        val client = FakeClient("attached")
        val host = FakeServiceHost(events)
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start(events) },
            stopClient = { it.stop(events) },
            createDefaultClient = { FakeClient("fallback") },
        )

        val customNotification = HawkNetNotificationConfig(title = "Pit Relay")
        controller.attachClient(client)
        controller.setNotificationConfig(customNotification)

        val mode = controller.onStartCommand(HawkNetService.ACTION_START, host)

        assertEquals(Service.START_STICKY, mode)
        assertTrue(controller.isRunning.value)
        assertEquals(1, host.foregroundEnterCount)
        assertEquals(customNotification, host.foregroundConfig)
        assertEquals(1, client.startCount)
        assertEquals(listOf("host.enterForeground:Pit Relay", "client.start:attached"), events)
    }

    @Test
    fun nullIntentStickyRestartResumesForegroundAndClient() {
        val client = FakeClient("provider")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.setClientProvider { client }

        val mode = controller.onStartCommand(null, host)

        assertEquals(Service.START_STICKY, mode)
        assertTrue(controller.isRunning.value)
        assertEquals(1, host.foregroundEnterCount)
        assertEquals(1, client.startCount)
    }

    @Test
    fun stopActionStopsClientExitsForegroundAndStopsService() {
        val events = mutableListOf<String>()
        val client = FakeClient("attached")
        val host = FakeServiceHost(events)
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start(events) },
            stopClient = { it.stop(events) },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(client)
        controller.onStartCommand(HawkNetService.ACTION_START, host)
        events.clear()

        val mode = controller.onStartCommand(HawkNetService.ACTION_STOP, host)

        assertEquals(Service.START_NOT_STICKY, mode)
        assertFalse(controller.isRunning.value)
        assertEquals(1, client.stopCount)
        assertEquals(1, host.foregroundExitCount)
        assertEquals(1, host.stopSelfCount)
        assertEquals(
            listOf("client.stop:attached", "host.exitForeground", "host.stopSelf"),
            events,
        )
    }

    @Test
    fun onDestroyIdempotentlyStopsClient() {
        val client = FakeClient("attached")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(client)
        controller.onStartCommand(HawkNetService.ACTION_START, host)

        controller.onDestroy()
        controller.onDestroy()

        assertFalse(controller.isRunning.value)
        assertEquals(1, client.stopCount)
    }

    @Test
    fun clientResolutionFallsBackFromAttachedToProviderToDefaultFactory() {
        val host = FakeServiceHost()
        val fallback = FakeClient("fallback")
        val providerClient = FakeClient("provider")
        val attached = FakeClient("attached")

        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { fallback },
        )

        // 1. Default factory when neither attached nor provider is set
        controller.onStartCommand(HawkNetService.ACTION_START, host)
        assertEquals(fallback, controller.currentClient())
        assertEquals(1, fallback.startCount)
        controller.onStartCommand(HawkNetService.ACTION_STOP, host)

        // 2. Provider takes precedence over default factory
        controller.setClientProvider { providerClient }
        controller.onStartCommand(HawkNetService.ACTION_START, host)
        assertEquals(providerClient, controller.currentClient())
        assertEquals(1, providerClient.startCount)
        controller.onStartCommand(HawkNetService.ACTION_STOP, host)

        // 3. Explicitly attached client takes precedence over provider
        controller.attachClient(attached)
        controller.onStartCommand(HawkNetService.ACTION_START, host)
        assertEquals(attached, controller.currentClient())
        assertEquals(1, attached.startCount)
    }

    @Test
    fun updateNotificationRefreshesActiveNotificationWithoutRestartingClient() {
        val client = FakeClient("attached")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(client)
        controller.onStartCommand(HawkNetService.ACTION_START, host)

        val updated = HawkNetNotificationConfig(
            title = "HawkNet Relay",
            contentText = "3 nearby peers • 12 relayed",
        )
        controller.setNotificationConfig(updated)
        val mode = controller.onStartCommand(HawkNetService.ACTION_UPDATE_NOTIFICATION, host)

        assertEquals(Service.START_STICKY, mode)
        assertEquals(1, client.startCount)
        assertEquals(0, client.stopCount)
        assertEquals(1, host.notificationUpdateCount)
        assertEquals(updated, host.foregroundConfig)
    }

    @Test
    fun updateNotificationWhenNotRunningStopsWithoutStartingClient() {
        val client = FakeClient("attached")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(client)

        val mode = controller.onStartCommand(HawkNetService.ACTION_UPDATE_NOTIFICATION, host)

        assertEquals(Service.START_NOT_STICKY, mode)
        assertFalse(controller.isRunning.value)
        assertEquals(0, client.startCount)
        assertEquals(0, host.notificationUpdateCount)
        assertEquals(1, host.stopSelfCount)
    }

    @Test
    fun switchingAttachedClientOnRestartStopsPreviousClient() {
        val first = FakeClient("first")
        val second = FakeClient("second")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(first)
        controller.onStartCommand(HawkNetService.ACTION_START, host)

        controller.attachClient(second)
        controller.onStartCommand(HawkNetService.ACTION_START, host)

        assertEquals(1, first.stopCount)
        assertEquals(1, second.startCount)
        assertEquals(second, controller.currentClient())
        assertTrue(controller.isRunning.value)
    }

    @Test
    fun detachClientOnlyClearsMatchingInstance() {
        val first = FakeClient("first")
        val other = FakeClient("other")
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(first)

        controller.detachClient(other)
        assertEquals(first, controller.currentClient())

        controller.detachClient(first)
        assertNull(controller.currentClient())
    }

    @Test
    fun foregroundSecurityExceptionCleansUpWithoutStartingClient() {
        val client = FakeClient("attached")
        val errors = mutableListOf<Throwable>()
        val host = FakeServiceHost(
            failForeground = { SecurityException("Missing FOREGROUND_SERVICE_CONNECTED_DEVICE") },
        )
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
            onError = { _, error -> errors.add(error) },
        )
        controller.attachClient(client)

        val mode = controller.onStartCommand(HawkNetService.ACTION_START, host)

        assertEquals(Service.START_NOT_STICKY, mode)
        assertFalse(controller.isRunning.value)
        assertEquals(0, client.startCount)
        assertEquals(1, host.stopSelfCount)
        assertEquals(1, errors.size)
        assertTrue(errors.single() is SecurityException)
        assertTrue(controller.state.value is HawkNetServiceState.Error)
        assertTrue(controller.lastError.value is SecurityException)
    }

    @Test
    fun markStartRequestedSetsRunningAndStartingStateBeforeOnStartCommand() {
        val client = FakeClient("attached")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(client)

        controller.markStartRequested()
        assertTrue("isRunning must be true synchronously on start request", controller.isRunning.value)
        assertEquals(HawkNetServiceState.Starting, controller.state.value)

        controller.onStartCommand(HawkNetService.ACTION_START, host)
        assertTrue(controller.isRunning.value)
        assertEquals(HawkNetServiceState.Running, controller.state.value)
        assertNull(controller.lastError.value)
    }

    @Test
    fun explicitStopClearsStaticallyAttachedClientReference() {
        val client = FakeClient("attached")
        val host = FakeServiceHost()
        val controller = HawkNetServiceController<FakeClient>(
            startClient = { it.start() },
            stopClient = { it.stop() },
            createDefaultClient = { FakeClient("fallback") },
        )
        controller.attachClient(client)
        controller.onStartCommand(HawkNetService.ACTION_START, host)

        controller.onStartCommand(HawkNetService.ACTION_STOP, host)

        assertNull("Explicit stop must release attachedClient", controller.currentClient())
        assertEquals(HawkNetServiceState.Stopped, controller.state.value)
    }

    @Test
    fun coreLibraryManifestHasZeroInternetForegroundServiceOrServiceDeclarations() {
        val manifestFile = java.io.File("src/main/AndroidManifest.xml")
        assertTrue("Expected manifest at ${manifestFile.absolutePath}", manifestFile.exists())
        val manifest = manifestFile.readText()

        assertFalse("Core :hawk-net must not declare INTERNET", manifest.contains("android.permission.INTERNET"))
        assertFalse(
            "Core :hawk-net must not force FOREGROUND_SERVICE on foreground-only apps",
            manifest.contains("FOREGROUND_SERVICE"),
        )
        assertFalse(
            "Core :hawk-net must not force POST_NOTIFICATIONS on foreground-only apps",
            manifest.contains("POST_NOTIFICATIONS"),
        )
        assertFalse(
            "Core :hawk-net must not declare <service> in its default manifest",
            manifest.contains("<service"),
        )
    }

    @Test
    fun coreLibraryBuildHasZeroComposeOrUiDependencies() {
        val buildFile = java.io.File("build.gradle.kts")
        assertTrue("Expected build file at ${buildFile.absolutePath}", buildFile.exists())
        val gradle = buildFile.readText()

        assertFalse("Core :hawk-net must not depend on Compose", gradle.contains("compose", ignoreCase = true))
        assertFalse("Core :hawk-net must not depend on Material UI", gradle.contains("material", ignoreCase = true))
    }
}

