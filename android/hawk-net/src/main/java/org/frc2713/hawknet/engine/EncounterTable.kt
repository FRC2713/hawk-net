package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.AnchorGradient
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol
import kotlin.math.pow
import kotlin.math.roundToInt

internal data class ChannelGradient(
    val minHopsToSubscriber: Int,
    val encounterScore: Int,
    val anchors: List<AnchorGradient> = emptyList(),
)

/**
 * In-memory bounded PRoPHET encounter table tracking delivery predictability gradients
 * for up to [MAX_ENTRIES] opaque foreign `channelIdHex` entries.
 */
internal class EncounterTable(private val perAnchor: Boolean = false) {
    private data class Entry(
        var minHopsToSubscriber: Int,
        var score: Double,
        var lastEncounterMs: Long,
        var lastDecayedAtMs: Long,
        val routes: MutableMap<Int, Entry>? = null,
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

                if (perAnchor) {
                    updateRoutes(channelId, remote.anchors.orEmpty(), nowMs)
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

    // Keep the strongest score and shortest distance for existing Relay Buffer and admission decisions.
    private fun Entry.summarize(routes: Map<Int, Entry>) {
        score = routes.values.maxOf { it.score }
        minHopsToSubscriber = routes.values.minOf { it.minHopsToSubscriber }
        lastEncounterMs = routes.values.maxOf { it.lastEncounterMs }
    }

    private fun updateRoutes(id: String, advertised: List<AnchorGradient>, now: Long) {
        if (advertised.isEmpty()) return
        val routes = entries[id]?.routes ?: linkedMapOf()
        for (route in advertised) {
            if (route.minHops > MAX_TRANSITIVE_REMOTE_HOPS) continue
            val old = routes[route.tag]
            val previous = old?.score ?: 0.0
            val gain = if (route.minHops == 0) DIRECT_ALPHA else TRANSITIVE_BETA * route.score / MAX_SCORE_DOUBLE
            val score = previous + (MAX_SCORE_DOUBLE - previous) * gain
            if (score < PRUNE_THRESHOLD) continue
            val hops = minOf(route.minHops + 1, old?.minHopsToSubscriber ?: HawkNetProtocol.UNKNOWN_HOPS)
            routes[route.tag] = Entry(hops, score, now, now)
        }
        while (routes.size > AnchorGradient.LIMIT) {
            val victim = routes.minWith(compareBy<Map.Entry<Int, Entry>> { it.value.score }
                .thenBy { it.value.lastEncounterMs }.thenBy { it.key })
            routes.remove(victim.key)
        }
        if (routes.isNotEmpty()) {
            entries.getOrPut(id) { Entry(0, 0.0, now, now, routes) }.summarize(routes)
        }
    }

    private fun Entry.snapshot() = ChannelGradient(
        minHopsToSubscriber, score.roundToInt(),
        routes?.map { (tag, entry) -> AnchorGradient(tag, entry.minHopsToSubscriber, entry.score.roundToInt()) }.orEmpty(),
    )

    private fun decay(entry: Entry, now: Long): Boolean {
        if (now <= entry.lastDecayedAtMs) return true
        val routes = entry.routes
        if (routes != null) {
            routes.values.removeAll { !decay(it, now) }
            if (routes.isEmpty()) return false
            entry.summarize(routes)
        } else {
            entry.score = decayedScore(entry, now)
        }
        entry.lastDecayedAtMs = now
        return entry.score >= PRUNE_THRESHOLD
    }

    fun removeChannel(channelIdHex: String) {
        synchronized(lock) {
            entries.remove(channelIdHex)
        }
    }

    fun gradientFor(channelIdHex: String, nowMs: Long): ChannelGradient? {
        synchronized(lock) {
            val entry = entries[channelIdHex] ?: return null
            if (!decay(entry, nowMs)) {
                entries.remove(channelIdHex)
                return null
            }
            return entry.snapshot()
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
                result[channelId] = entry.snapshot()
            }
            return result
        }
    }

    /** Passive simulator sample. Counting must not advance decay or change eviction order. */
    fun anchorCount(): Int = synchronized(lock) { entries.values.sumOf { it.routes?.size ?: 0 } }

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
            if (!decay(entry, nowMs)) iter.remove()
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
