package org.frc2713.hawknet.relay.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.relayDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hawknet_relay_prefs",
)

data class RelayPreferences(
    val batteryThresholdPercent: Int = DEFAULT_BATTERY_THRESHOLD_PERCENT,
    val stationModeEnabled: Boolean = false,
    val onboardingCompleted: Boolean = false,
    val lifetimeRecordsRelayed: Long = 0L,
    val lifetimeActiveSeconds: Long = 0L,
    val peakNearbyPeers: Int = 0,
) {
    companion object {
        const val DEFAULT_BATTERY_THRESHOLD_PERCENT = 20
        const val MIN_BATTERY_THRESHOLD_PERCENT = 5
        const val MAX_BATTERY_THRESHOLD_PERCENT = 50
    }
}

class RelayPreferencesStore(context: Context) {
    private val dataStore = context.applicationContext.relayDataStore

    val preferences: Flow<RelayPreferences> = dataStore.data.map { prefs ->
        RelayPreferences(
            batteryThresholdPercent = (prefs[KEY_BATTERY_THRESHOLD]
                ?: RelayPreferences.DEFAULT_BATTERY_THRESHOLD_PERCENT)
                .coerceIn(
                    RelayPreferences.MIN_BATTERY_THRESHOLD_PERCENT,
                    RelayPreferences.MAX_BATTERY_THRESHOLD_PERCENT,
                ),
            stationModeEnabled = prefs[KEY_STATION_MODE] ?: false,
            onboardingCompleted = prefs[KEY_ONBOARDING_COMPLETED] ?: false,
            lifetimeRecordsRelayed = (prefs[KEY_LIFETIME_RECORDS] ?: 0L).coerceAtLeast(0L),
            lifetimeActiveSeconds = (prefs[KEY_LIFETIME_ACTIVE_SEC] ?: 0L).coerceAtLeast(0L),
            peakNearbyPeers = (prefs[KEY_PEAK_PEERS] ?: 0).coerceAtLeast(0),
        )
    }

    suspend fun setBatteryThreshold(percent: Int) {
        val clamped = percent.coerceIn(
            RelayPreferences.MIN_BATTERY_THRESHOLD_PERCENT,
            RelayPreferences.MAX_BATTERY_THRESHOLD_PERCENT,
        )
        dataStore.edit { it[KEY_BATTERY_THRESHOLD] = clamped }
    }

    suspend fun setStationModeEnabled(enabled: Boolean) {
        dataStore.edit { it[KEY_STATION_MODE] = enabled }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { it[KEY_ONBOARDING_COMPLETED] = completed }
    }

    suspend fun addRecordsRelayed(delta: Long) {
        if (delta <= 0L) return
        dataStore.edit { prefs ->
            prefs[KEY_LIFETIME_RECORDS] = (prefs[KEY_LIFETIME_RECORDS] ?: 0L) + delta
        }
    }

    suspend fun addActiveSeconds(deltaSeconds: Long) {
        if (deltaSeconds <= 0L) return
        dataStore.edit { prefs ->
            prefs[KEY_LIFETIME_ACTIVE_SEC] = (prefs[KEY_LIFETIME_ACTIVE_SEC] ?: 0L) + deltaSeconds
        }
    }

    suspend fun updatePeakNearbyPeers(count: Int) {
        if (count <= 0) return
        dataStore.edit { prefs ->
            val current = prefs[KEY_PEAK_PEERS] ?: 0
            if (count > current) {
                prefs[KEY_PEAK_PEERS] = count
            }
        }
    }

    suspend fun resetLifetimeStats() {
        dataStore.edit { prefs ->
            prefs[KEY_LIFETIME_RECORDS] = 0L
            prefs[KEY_LIFETIME_ACTIVE_SEC] = 0L
            prefs[KEY_PEAK_PEERS] = 0
        }
    }

    private companion object {
        val KEY_BATTERY_THRESHOLD = intPreferencesKey("battery_threshold_percent")
        val KEY_STATION_MODE = booleanPreferencesKey("station_mode_enabled")
        val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val KEY_LIFETIME_RECORDS = longPreferencesKey("lifetime_records_relayed")
        val KEY_LIFETIME_ACTIVE_SEC = longPreferencesKey("lifetime_active_seconds")
        val KEY_PEAK_PEERS = intPreferencesKey("peak_nearby_peers")
    }
}
