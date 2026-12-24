package org.frc2713.hawknet.relay

import android.app.Application
import org.frc2713.hawknet.HawkNetService
import org.frc2713.hawknet.relay.relay.RelayController

class HawkNetRelayApp : Application() {
    lateinit var relayController: RelayController
        private set

    override fun onCreate() {
        super.onCreate()
        relayController = RelayController(this)
        // Ensure START_STICKY process restarts reuse our 32 MB / 24 h Relay Buffer config
        HawkNetService.setClientProvider { relayController.client }
    }
}
