package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol
import kotlin.math.pow
import kotlin.math.roundToInt

internal data class ChannelGradient(
    val minHopsToSubscriber: Int,
    val encounterScore: Int,
)

/**
 * In-memory bounded PRoPHET encounter table tracking delivery predictability gradients
 * for up to [MAX_ENTRIES] opaque foreign `channelIdHex` entries.
 */
internal class EncounterTable {
    private data class Entry(
        var minHopsToSubscriber: Int,
        var score: Double,
        var lastEncounterMs: Long,
        var lastDecayedAtMs: Long,
    )

    private val lock = Any()
    private val entries = HashMap<String, Entry>()

    fun recordRemoteManifest(
        remoteManifest: List<ChannelManifest>,
        localSubscribedChannelIds: Set<String>,
        nowMs: Long,
    ) {
        synchronized(lock) {
            decayAndPruneLocked(nowMs)
            val seenChannels = HashSet<String>(remoteManifest.size)
            for (remote in remoteManifest) {
                val channelId = remote.channelIdHex
                if (!seenChannels.add(channelId)) continue
                if (channelId in localSubscribedChannelIds) {
                    entries.remove(channelId)
                    continue
                }

                val existing = entries[channelId]
                val pOld = ((existing?.score ?: 0.0) / MAX_SCORE_DOUBLE).coerceIn(0.0, 1.0)

                if (remote.isSubscribed) {
                    val pNew = pOld + (1.0 - pOld) * DIRECT_ALPHA
                    val newScore = (pNew * MAX_SCORE_DOUBLE).coerceIn(0.0, MAX_SCORE_DOUBLE)
                    entries[channelId] = Entry(
                        minHopsToSubscriber = 1,
                        score = newScore,
                        lastEncounterMs = nowMs,
                        lastDecayedAtMs = nowMs,
                    )
                } else if (remote.minHopsToSubscriber in 1..MAX_TRANSITIVE_REMOTE_HOPS && remote.encounterScore > 0) {
                    val pRemote = (remote.encounterScore / MAX_SCORE_DOUBLE).coerceIn(0.0, 1.0)
                    val pNew = pOld + (1.0 - pOld) * pRemote * TRANSITIVE_BETA
                    val newScore = (pNew * MAX_SCORE_DOUBLE).coerceIn(0.0, MAX_SCORE_DOUBLE)
                    if (newScore >= PRUNE_THRESHOLD.toDouble()) {
                        val existingHops = existing?.minHopsToSubscriber ?: HawkNetProtocol.UNKNOWN_HOPS
                        val candidateHops = (remote.minHopsToSubscriber + 1).coerceAtMost(MAX_TRANSITIVE_REMOTE_HOPS + 1)
                        entries[channelId] = Entry(
                            minHopsToSubscriber = minOf(existingHops, candidateHops),
                            score = newScore,
                            lastEncounterMs = nowMs,
                            lastDecayedAtMs = nowMs,
                        )
                    }
                }
            }
            enforceCapLocked()
        }
    }

    fun removeChannel(channelIdHex: String) {
        synchronized(lock) {
            entries.remove(channelIdHex)
        }
    }

    fun gradientFor(channelIdHex: String, nowMs: Long): ChannelGradient? {
        synchronized(lock) {
            val entry = entries[channelIdHex] ?: return null
            val decayed = decayedScore(entry, nowMs)
            if (decayed < PRUNE_THRESHOLD.toDouble()) {
                entries.remove(channelIdHex)
                return null
            }
            entry.score = decayed
            entry.lastDecayedAtMs = maxOf(entry.lastDecayedAtMs, nowMs)
            return ChannelGradient(
                minHopsToSubscriber = entry.minHopsToSubscriber,
                encounterScore = decayed.roundToInt().coerceIn(0, HawkNetProtocol.MAX_ENCOUNTER_SCORE),
            )
        }
    }

    fun scoreFor(channelIdHex: String, nowMs: Long): Int =
        gradientFor(channelIdHex, nowMs)?.encounterScore ?: 0

    fun hasPositiveGradient(channelIdHex: String, nowMs: Long): Boolean {
        val g = gradientFor(channelIdHex, nowMs) ?: return false
        return g.encounterScore > 0 && g.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS
    }

    fun scoresSnapshot(nowMs: Long): Map<String, Int> {
        synchronized(lock) {
            decayAndPruneLocked(nowMs)
            val result = HashMap<String, Int>(entries.size)
            for ((channelId, entry) in entries) {
                result[channelId] = entry.score.roundToInt().coerceIn(0, HawkNetProtocol.MAX_ENCOUNTER_SCORE)
            }
            return result
        }
    }

    fun gradientsSnapshot(nowMs: Long): Map<String, ChannelGradient> {
        synchronized(lock) {
            decayAndPruneLocked(nowMs)
            val result = HashMap<String, ChannelGradient>(entries.size)
            for ((channelId, entry) in entries) {
                result[channelId] = ChannelGradient(
                    minHopsToSubscriber = entry.minHopsToSubscriber,
                    encounterScore = entry.score.roundToInt().coerceIn(0, HawkNetProtocol.MAX_ENCOUNTER_SCORE),
                )
            }
            return result
        }
    }

    fun size(nowMs: Long): Int {
        synchronized(lock) {
            decayAndPruneLocked(nowMs)
            return entries.size
        }
    }

    private fun decayAndPruneLocked(nowMs: Long) {
        val iter = entries.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            val decayed = decayedScore(entry, nowMs)
            if (decayed < PRUNE_THRESHOLD.toDouble()) {
                iter.remove()
            } else {
                entry.score = decayed
                entry.lastDecayedAtMs = maxOf(entry.lastDecayedAtMs, nowMs)
            }
        }
    }

    private fun decayedScore(entry: Entry, nowMs: Long): Double {
        val elapsedMs = nowMs - entry.lastDecayedAtMs
        if (elapsedMs <= 0L) return entry.score
        val factor = 0.5.pow(elapsedMs.toDouble() / HALF_LIFE_MS.toDouble())
        return entry.score * factor
    }

    private fun enforceCapLocked() {
        while (entries.size > MAX_ENTRIES) {
            val victim = entries.entries.minWithOrNull(
                compareBy<Map.Entry<String, Entry>> { it.value.score }
                    .thenBy { it.value.lastEncounterMs }
                    .thenBy { it.key },
            ) ?: break
            entries.remove(victim.key)
        }
    }

    companion object {
        const val MAX_ENTRIES = 128
        const val HALF_LIFE_MS = 900_000L // 15 minutes
        const val PRUNE_THRESHOLD = 5
        const val MANIFEST_INCLUSION_THRESHOLD = 16
        const val DIRECT_ALPHA = 0.75
        const val TRANSITIVE_BETA = 0.5
        const val MAX_TRANSITIVE_REMOTE_HOPS = 6
        private const val MAX_SCORE_DOUBLE = HawkNetProtocol.MAX_ENCOUNTER_SCORE.toDouble()
    }
}
