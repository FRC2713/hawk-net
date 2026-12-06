package org.frc2713.hawknet.engine

import org.frc2713.hawknet.HawkNetPowerMode
import org.frc2713.hawknet.HawkNetRadioMode

/**
 * Trickle-style radio duty cycling: steps the advertising [HawkNetRadioMode] down from ACTIVE to
 * QUIET to IDLE as Mesh activity (State Digest mismatches, Sync Sessions) goes quiet, and maps
 * each mode onto a [MeshScanMode] with a restart cooldown so scans are not thrashed.
 *
 * Thread-safe: every transition runs under one lock and is pushed to [transport] inside it, so the
 * radio never sees modes out of order. Methods return a human-readable transition line when the
 * radio mode changed (the caller logs it and republishes stats), or `null` when nothing changed.
 */
internal class TrickleController(
    private val config: MeshEngineConfig,
    private val transport: MeshTransport,
    clock: () -> Long,
    private val isSyncActive: () -> Boolean,
) {
    private val lock = Any()
    private var lastActivityMs: Long = clock()
    private var lastScanStartMs: Long = clock()
    private var appliedScanMode: MeshScanMode

    @Volatile
    var radioMode: HawkNetRadioMode = initialRadioMode(config.powerMode)
        private set

    init {
        appliedScanMode = scanModeFor(radioMode)
    }

    /** Resets to the power mode's starting state and pushes it to the transport (called on Mesh start). */
    fun reset(nowMs: Long) = synchronized(lock) {
        // BATTERY_SAVER starts IDLE and only wakes on real activity, so it has no "recent" activity yet.
        lastActivityMs = if (config.powerMode == HawkNetPowerMode.BATTERY_SAVER) Long.MIN_VALUE else nowMs
        lastScanStartMs = nowMs
        radioMode = initialRadioMode(config.powerMode)
        appliedScanMode = scanModeFor(radioMode)
        transport.updateRadioMode(radioMode)
        transport.updateScanMode(appliedScanMode)
    }

    /** Marks Mesh activity (e.g. a digest mismatch) at [nowMs], waking the radio if needed. */
    fun recordActivity(nowMs: Long, reason: String): String? = synchronized(lock) {
        lastActivityMs = nowMs
        applyLocked(nowMs, reason)
    }

    /** Re-evaluates decay toward QUIET/IDLE without registering new activity. */
    fun evaluate(nowMs: Long): String? = synchronized(lock) { applyLocked(nowMs, reason = null) }

    private fun applyLocked(nowMs: Long, reason: String?): String? {
        var transitionLog: String? = null
        val target = desiredRadioModeLocked(nowMs)
        if (target != radioMode) {
            val previous = radioMode
            radioMode = target
            transport.updateRadioMode(target)
            transitionLog = "Radio mode $previous -> $target${reason?.let { " ($it)" } ?: ""}"
        }
        val targetScanMode = scanModeFor(radioMode)
        if (targetScanMode != appliedScanMode && (nowMs - lastScanStartMs) >= config.scanModeCooldownMs) {
            appliedScanMode = targetScanMode
            lastScanStartMs = nowMs
            transport.updateScanMode(targetScanMode)
        }
        return transitionLog
    }

    private fun desiredRadioModeLocked(nowMs: Long): HawkNetRadioMode = when (config.powerMode) {
        HawkNetPowerMode.LOW_LATENCY -> HawkNetRadioMode.ACTIVE
        HawkNetPowerMode.ADAPTIVE -> {
            val elapsed = (nowMs - lastActivityMs).coerceAtLeast(0L)
            when {
                elapsed >= config.trickleIdleAfterMs -> HawkNetRadioMode.IDLE
                elapsed >= config.trickleQuietAfterMs -> HawkNetRadioMode.QUIET
                else -> HawkNetRadioMode.ACTIVE
            }
        }
        HawkNetPowerMode.BATTERY_SAVER -> when {
            isSyncActive() -> HawkNetRadioMode.QUIET
            lastActivityMs != Long.MIN_VALUE &&
                (nowMs - lastActivityMs).coerceAtLeast(0L) < config.trickleQuietAfterMs -> HawkNetRadioMode.QUIET
            else -> HawkNetRadioMode.IDLE
        }
    }

    companion object {
        fun initialRadioMode(powerMode: HawkNetPowerMode): HawkNetRadioMode = when (powerMode) {
            HawkNetPowerMode.ADAPTIVE, HawkNetPowerMode.LOW_LATENCY -> HawkNetRadioMode.ACTIVE
            HawkNetPowerMode.BATTERY_SAVER -> HawkNetRadioMode.IDLE
        }

        fun scanModeFor(radioMode: HawkNetRadioMode): MeshScanMode = when (radioMode) {
            HawkNetRadioMode.ACTIVE, HawkNetRadioMode.QUIET -> MeshScanMode.LOW_LATENCY
            HawkNetRadioMode.IDLE -> MeshScanMode.BALANCED
        }
    }
}
