package org.frc2713.scouting

import android.app.Application
import org.frc2713.hawknet.HawkNetClient

class ScoutingApplication : Application() {
    val mesh: HawkNetClient by lazy {
        HawkNetClient.create(this)
    }
}
