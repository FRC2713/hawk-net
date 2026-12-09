package org.frc2713.hawknet.sim

import org.frc2713.hawknet.HawkNetRadioMode

/**
 * Every parameter of [DenseChannelModel] and [PlacedTopology] in one place. Each property's source and
 * calibration status is listed in [SOURCES]; all defaults are placeholders until the Layer 3 device
 * bench measures them (see `docs/research/venue-scale-simulation.md`, finding 3 and "Gaps in the evidence").
 */
internal data class DenseChannelParams(
    // ---- Placement: log-distance path loss + body shadowing (PlacedTopology) ----
    /** RSSI in dBm heard 1 m from a Peer advertising at Android `TX_POWER_HIGH`. */
    val rssiAt1mDbm: Double = -59.0,
    /** Log-distance path-loss exponent n: RSSI falls by 10·n dB per decade of distance. */
    val pathLossExponent: Double = 2.5,
    /** Extra loss on links longer than [bodyShadowingMinDistanceM], for people and tablets in the way. */
    val bodyShadowingDb: Double = 6.0,
    /** Links shorter than this (neighbouring seats) are not body-shadowed. */
    val bodyShadowingMinDistanceM: Double = 1.0,
    /** Standard deviation of the fixed, seeded per-link log-normal shadowing. */
    val shadowingSigmaDb: Double = 4.0,
    /** Weakest RSSI a scanner still reports; weaker links are out of range. */
    val scannerSensitivityDbm: Double = -95.0,

    // ---- Advertisement and scan-response delivery ----
    /**
     * Effective vulnerable window of one advertising packet in the pure-ALOHA collision model
     * `P(no collision) = exp(-2 · Σ window / interval_k)` over the other advertisers in range.
     */
    val advertisingCollisionWindowMs: Double = 0.197,
    /**
     * Same, for the SCAN_REQ/SCAN_RSP exchange. HawkNet carries its service data in the scan response
     * (`AndroidBleTransport.buildScanResponseData`), so a Peer is only heard when both packets get through.
     */
    val scanResponseCollisionWindowMs: Double = 0.197,
    /** Fraction of collision-free packets the scanner itself drops (host stack and scan duty cycle). */
    val scannerDropProbability: Double = 0.36,
    /**
     * Advertising events a scanner gets to hear one advertisement before the simulator counts it lost.
     * A simulated advertisement is delivered after the first successful event, so density shows up as
     * both loss and delay.
     */
    val advertisingAttemptsPerReport: Int = 10,
    /** Advertising interval per [HawkNetRadioMode] (Android `AdvertisingSetParameters.INTERVAL_*`). */
    val advertisingIntervalMs: Map<HawkNetRadioMode, Long> = mapOf(
        HawkNetRadioMode.ACTIVE to 100L,
        HawkNetRadioMode.QUIET to 250L,
        HawkNetRadioMode.IDLE to 1_000L,
    ),
    /** How often a started Peer re-sends its advertisement to every scanner in range (simulator refresh). */
    val readvertiseIntervalMs: Long = 5_000L,
    /** How long a per-receiver count of advertisers in range is reused before recounting (simulator cost knob). */
    val densityRefreshMs: Long = 1_000L,

    // ---- GATT connections ----
    /** Probability that a GATT connect attempt fails for radio reasons. */
    val connectFailureProbability: Double = 0.1,
    /** Shortest successful GATT connect (connect + MTU exchange + service discovery). */
    val connectLatencyMinMs: Long = 300L,
    /** Mean of the exponential extra latency added to [connectLatencyMinMs]. */
    val connectLatencyMeanExtraMs: Long = 700L,
    /** How long a failed connect takes before the client is told. */
    val connectFailureLatencyMs: Long = 2_000L,
    /** Concurrent GATT connections per Peer (client and server roles together, including pending connects). */
    val maxConcurrentConnections: Int = 7,
    /** How long a connect refused by [maxConcurrentConnections] takes to fail. */
    val connectCapRejectLatencyMs: Long = 100L,

    // ---- Sync Session links ----
    /** Application-level throughput of one direction of a GATT link. */
    val sessionThroughputBytesPerSec: Long = 20_000L,
    /** Mean time between radio drops of an open link (exponential); null disables mid-session disconnects. */
    val meanTimeBetweenDisconnectsMs: Long? = 120_000L,

    // ---- Scanning ----
    /** Scan starts (radio start and every scan-mode switch) allowed per [scanStartWindowMs]. */
    val maxScanStartsPerWindow: Int = 5,
    val scanStartWindowMs: Long = 30_000L,
) {
    fun advertisingIntervalMs(mode: HawkNetRadioMode): Long = advertisingIntervalMs.getValue(mode)

    enum class Calibration {
        /** Derived from a published measurement, not yet measured on our hardware. */
        UNCALIBRATED,

        /** An assumption with no verified source; replace with a Layer 3 measurement. */
        UNVERIFIED,

        /** A simulator knob, not a radio property. */
        SIMULATOR,
    }

    data class Source(val calibration: Calibration, val source: String)

    companion object {
        private const val NIKODEM = "Nikodem & Bawiec, Sensors 2019 (research finding 3)"
        private const val GAP = "research 'Gaps in the evidence'"

        /** Source and calibration status of every constructor property, keyed by property name. */
        val SOURCES: Map<String, Source> = mapOf(
            "rssiAt1mDbm" to Source(Calibration.UNVERIFIED, "common BLE 1 m reference (iBeacon measured power); $GAP"),
            "pathLossExponent" to Source(Calibration.UNVERIFIED, "log-distance model, indoor crowd guess between free space (2) and obstructed (3); $GAP"),
            "bodyShadowingDb" to Source(Calibration.UNVERIFIED, "body attenuation is listed under $GAP"),
            "bodyShadowingMinDistanceM" to Source(Calibration.UNVERIFIED, "assumption: adjacent seats have line of sight"),
            "shadowingSigmaDb" to Source(Calibration.UNVERIFIED, "log-normal shadowing, typical indoor value; $GAP"),
            "scannerSensitivityDbm" to Source(Calibration.UNVERIFIED, "typical phone BLE receiver sensitivity; $GAP"),
            "advertisingCollisionWindowMs" to Source(
                Calibration.UNCALIBRATED,
                "$NIKODEM: fitted so ~210 advertisers at 250 ms collide with p≈0.28 (reported 0.22-0.33)",
            ),
            "scanResponseCollisionWindowMs" to Source(Calibration.UNVERIFIED, "assumed equal to advertisingCollisionWindowMs; the study used non-scannable beacons"),
            "scannerDropProbability" to Source(Calibration.UNCALIBRATED, "$NIKODEM: ~64% of one tag's packets received with only 2 tags present"),
            "advertisingAttemptsPerReport" to Source(Calibration.SIMULATOR, "bounds advertisement delay at 10 advertising intervals"),
            "advertisingIntervalMs" to Source(Calibration.UNCALIBRATED, "Android AdvertisingSetParameters INTERVAL_LOW/MEDIUM/HIGH, as AndroidBleTransport maps radio modes"),
            "readvertiseIntervalMs" to Source(Calibration.SIMULATOR, "same refresh as IdealChannelModel; must stay well under the 25 s stale-Peer timeout"),
            "densityRefreshMs" to Source(Calibration.SIMULATOR, "cost knob for counting advertisers in range"),
            "connectFailureProbability" to Source(Calibration.UNVERIFIED, "assumption; Android GATT connect reliability is listed under $GAP"),
            "connectLatencyMinMs" to Source(Calibration.UNVERIFIED, "assumption; $GAP"),
            "connectLatencyMeanExtraMs" to Source(Calibration.UNVERIFIED, "assumption; $GAP"),
            "connectFailureLatencyMs" to Source(Calibration.UNVERIFIED, "assumption; $GAP"),
            "maxConcurrentConnections" to Source(Calibration.UNVERIFIED, "commonly cited Android limit; concurrent GATT connections are listed under $GAP"),
            "connectCapRejectLatencyMs" to Source(Calibration.UNVERIFIED, "assumption: the stack refuses quickly"),
            "sessionThroughputBytesPerSec" to Source(Calibration.UNVERIFIED, "assumption for a congested 2.4 GHz link; replace with BENCH_SYNC rateKBps from the bench"),
            "meanTimeBetweenDisconnectsMs" to Source(Calibration.UNVERIFIED, "assumption; $GAP"),
            "maxScanStartsPerWindow" to Source(Calibration.UNVERIFIED, "Android scan-start throttle (5 per 30 s); listed under $GAP"),
            "scanStartWindowMs" to Source(Calibration.UNVERIFIED, "Android scan-start throttle (5 per 30 s); listed under $GAP"),
        )
    }
}
