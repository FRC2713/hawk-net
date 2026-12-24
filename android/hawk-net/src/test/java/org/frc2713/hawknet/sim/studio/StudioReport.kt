package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.fast.FastSimMetrics
import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap
import kotlin.math.ceil

/** Freeze the intended audience at publication. Count each receiver once, even after a wipe. */
internal class StudioReport {
    private class Target(val channel: Int, val at: Long, val waiting: MutableSet<Int>, val pits: Set<Int>) {
        val total = waiting.size
        val onTime = IntArray(3)
    }

    private class Counts(var total: Long = 0, var reached: Long = 0)
    private val targets = ArrayList<Target>()
    private val channels = sortedMapOf<Int, Counts>()
    private val latency = TreeMap<Long, Int>()
    private val deadlines = listOf(30, 60, 300)
    private var pitTotal = 0L
    private var pitReached = 0L
    private var subscribers = emptyMap<Int?, List<StudioPeer>>()
    private var areas = emptyList<StudioArea>()
    private class Activity(var sessions: Long = 0, var lost: Long = 0, var delivered: Long = 0)
    private val activity = mutableMapOf<Int, Activity>()
    private val receivers = ArrayList<Activity?>()

    // Cache the receiver's area at topology refresh to keep the advertising hot path allocation-free.
    fun locate(index: Int, p: SimPosition) {
        while (receivers.size <= index) receivers.add(null)
        receivers[index] = area(p.xM, p.yM)?.let { activity.getOrPut(it.id) { Activity() } }
    }

    fun advertisement(index: Int, lost: Boolean) {
        val a = receivers.getOrNull(index) ?: return
        if (lost) a.lost++ else a.delivered++
    }

    fun update(scene: StudioScene) {
        subscribers = scene.peers.groupBy { it.channel }
        areas = scene.areas
    }

    private fun area(x: Double, y: Double) = areas.lastOrNull { x in it.x..it.x + it.w && y in it.y..it.y + it.h }

    fun session(x: Double, y: Double) {
        val id = area(x, y)?.id ?: return
        activity.getOrPut(id) { Activity() }.sessions++
    }

    fun publish(r: StudioWorld.Published, position: (Int) -> SimPosition) {
        val waiting = subscribers[r.channel].orEmpty().mapTo(HashSet()) { it.id }
        waiting.remove(r.publisherId)
        val pits = if (area(r.x, r.y)?.name?.startsWith("Stand", true) == true) {
            waiting.filterTo(HashSet()) { id ->
                val p = position(id)
                area(p.xM, p.yM)?.name?.startsWith("Pit", true) == true
            }
        } else emptySet<Int>()
        pitTotal += pits.size
        targets.add(Target(r.channel, r.atMs, waiting, pits))
        channels.getOrPut(r.channel) { Counts() }.total += waiting.size
    }

    fun received(no: Int, id: Int, now: Long) {
        val target = targets[no - 1]
        if (!target.waiting.remove(id)) return
        channels.getValue(target.channel).reached++
        if (id in target.pits) pitReached++
        val ms = now - target.at
        latency[ms] = (latency[ms] ?: 0) + 1
        for (i in deadlines.indices) if (ms <= deadlines[i] * 1000L) target.onTime[i]++
    }

    fun json(now: Long, metrics: FastSimMetrics, bufferBytes: Long, full: Boolean): JSONObject {
        val reached = channels.values.sumOf { it.reached }
        val out = JSONObject().put("nowMs", now).put("published", targets.size)
            .put("reached", reached).put("total", channels.values.sumOf { it.total })
            .put("pitReached", pitReached).put("pitTotal", pitTotal)
            .put("bytes", metrics.modeledWireBytes).put("relayBytes", bufferBytes)
            .put("peakPeerRelayBytes", metrics.maxRelayBufferBytes).put("evictions", metrics.relayEvictions)
            .put("completed", metrics.syncCompleted).put("attempts", metrics.syncAttempts)
            .put("adsLost", metrics.advertisementsLost).put("adsDelivered", metrics.advertisementsDelivered)
        if (reached > 0) {
            out.put("bytesPerDelivery", metrics.modeledWireBytes / reached)
            for (p in listOf(50, 95, 99)) {
                var left = ceil(reached * p / 100.0).toLong()
                for ((ms, count) in latency) {
                    left -= count
                    if (left <= 0) {
                        out.put("p${p}Ms", ms)
                        break
                    }
                }
            }
        }
        for ((i, seconds) in deadlines.withIndex()) {
            var eligible = 0L
            var onTime = 0L
            for (t in targets) if (now - t.at >= seconds * 1000L) {
                eligible += t.total
                onTime += t.onTime[i]
            }
            out.put("within$seconds", JSONObject().put("total", eligible).put("reached", onTime))
        }
        val rows = channels.entries.sortedBy { (_, v) -> if (v.total == 0L) 2.0 else v.reached.toDouble() / v.total }
        out.put("channels", JSONArray((if (full) rows else rows.take(5)).map { (id, v) ->
            JSONObject().put("channel", id).put("total", v.total).put("reached", v.reached)
        }))
        return out.put("areas", JSONArray(areas.map { a ->
            val counts = activity[a.id] ?: Activity()
            JSONObject().put("id", a.id).put("name", a.name).put("sessions", counts.sessions)
                .put("adsLost", counts.lost).put("adsDelivered", counts.delivered)
        }))
    }
}
