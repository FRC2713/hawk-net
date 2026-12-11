package org.frc2713.hawknet.sim

import org.frc2713.hawknet.HawkNetRelayRole
import org.frc2713.hawknet.engine.DevicePowerState
import org.frc2713.hawknet.engine.MeshLocalStore
import java.util.SplittableRandom

/**
 * A seeded fault schedule. Each [SimFault] resolves its times and target Peers from its own seed
 * sub-stream (`faults/<kind>/<n>`, n = its position among faults of that kind), so the same run seed
 * always yields the same fault timeline, and adding a fault of one kind never moves another kind's faults.
 *
 * Wire it with [SimFaultRuntime]: the runtime wraps the run's topology and radio model (so partitions
 * and interference work with any radio model, including #67's), then [SimFaultRuntime.install] schedules
 * every fault on a [MeshSim] once its Peers exist.
 */
internal class SimFaultSchedule(val faults: List<SimFault>) {
    constructor(vararg faults: SimFault) : this(faults.toList())

    operator fun plus(other: SimFaultSchedule) = SimFaultSchedule(faults + other.faults)

    /**
     * Latest virtual ms at which any fault can still be active (seeded times count at their upper bound),
     * 0 for no faults, or null when a fault never stops (an open-ended [SimWindow]).
     */
    val endMs: Long?
        get() {
            var end = 0L
            for (fault in faults) end = maxOf(end, fault.endMs ?: return null)
            return end
        }

    companion object {
        val NONE = SimFaultSchedule(emptyList())
    }
}

/** When a fault fires: a fixed virtual time, or a seeded uniform time in `[fromMs, untilMs)`. */
internal sealed interface SimWhen {
    fun resolve(random: SplittableRandom): Long

    /** The latest time [resolve] can return. */
    val latestMs: Long

    data class At(val ms: Long) : SimWhen {
        override fun resolve(random: SplittableRandom) = ms
        override val latestMs get() = ms
    }

    data class Within(val fromMs: Long, val untilMs: Long) : SimWhen {
        init {
            require(untilMs > fromMs)
        }

        override fun resolve(random: SplittableRandom) = fromMs + random.nextLong(untilMs - fromMs)
        override val latestMs get() = untilMs - 1
    }
}

/** A virtual-time window `[fromMs, untilMs)`. */
internal data class SimWindow(val fromMs: Long = 0L, val untilMs: Long = Long.MAX_VALUE) {
    operator fun contains(ms: Long) = ms >= fromMs && ms < untilMs

    /** [untilMs], or null for a window that never closes. */
    val endMs: Long? get() = untilMs.takeIf { it != Long.MAX_VALUE }

    companion object {
        val ALWAYS = SimWindow()
    }
}

/** Which Peers a fault hits: fixed Peer indices, or a seeded pick among the eligible Peers. */
internal sealed interface SimTargets {
    fun resolve(eligible: List<SimPeer>, random: SplittableRandom): List<SimPeer>

    class Peers(vararg val indices: Int) : SimTargets {
        override fun resolve(eligible: List<SimPeer>, random: SplittableRandom): List<SimPeer> {
            val all = eligible.firstOrNull()?.sim?.peers ?: return emptyList()
            return indices.map { all[it] }
        }
    }

    /** [count] distinct eligible Peers. */
    data class Random(val count: Int) : SimTargets {
        override fun resolve(eligible: List<SimPeer>, random: SplittableRandom) = pick(eligible, count, random)
    }

    /** A seeded [fraction] of the eligible Peers (at least one). */
    data class Fraction(val fraction: Double) : SimTargets {
        override fun resolve(eligible: List<SimPeer>, random: SplittableRandom) =
            pick(eligible, maxOf(1, (eligible.size * fraction).toInt()), random)
    }

    companion object {
        /** Seeded partial Fisher-Yates; result is in Peer index order. */
        fun pick(eligible: List<SimPeer>, count: Int, random: SplittableRandom): List<SimPeer> {
            val pool = eligible.toMutableList()
            val n = minOf(count, pool.size)
            for (i in 0 until n) {
                val j = i + random.nextInt(pool.size - i)
                pool[i] = pool[j].also { pool[j] = pool[i] }
            }
            return pool.take(n).sortedBy { it.index }
        }
    }
}

internal sealed interface SimFault {
    /** Seed sub-stream label prefix and trace label prefix. */
    val kind: String

    /** Latest virtual ms at which this fault can still be active, or null if it never stops. */
    val endMs: Long?

    enum class ChurnMode {
        /** `engine.stop()`, then `engine.start()` after the downtime. */
        STOP_START,

        /** Cold restart: a new engine over the same persisted store. */
        RESTART,

        /** Cold restart over an empty store; the venue re-joins the Peer's Channels (app reinstalled, invite re-scanned). */
        WIPE,
    }

    /**
     * Inside Sync Sessions during [window]: each frame is dropped with [dropProbability], else delivered
     * [reorderDelayMs] late (outside the link's FIFO, so later frames overtake it) with [reorderProbability].
     */
    data class FrameLoss(
        val dropProbability: Double,
        val reorderProbability: Double = 0.0,
        val reorderDelayMs: Long = 200L,
        val window: SimWindow = SimWindow.ALWAYS,
    ) : SimFault {
        override val kind = "frames"
        override val endMs get() = window.endMs
    }

    /** Each link opened during [window] is severed with [probability], a seeded `0..maxDelayMs` after it opens. */
    data class MidSessionDisconnect(
        val probability: Double,
        val maxDelayMs: Long = 0L,
        val window: SimWindow = SimWindow.ALWAYS,
    ) : SimFault {
        override val kind = "disconnect"
        override val endMs get() = window.endMs
    }

    /**
     * Splits the Mesh in two at [at]: [sideA] versus everyone else. Advertisements and connects stop
     * crossing the cut and links across it are severed; it heals [healAfterMs] later.
     */
    data class Partition(
        val sideA: SimTargets,
        val at: SimWhen,
        val healAfterMs: Long,
    ) : SimFault {
        override val kind = "partition"
        override val endMs get() = at.latestMs + healAfterMs
    }

    /**
     * Transient congestion from [at] for [durationMs]: each advertisement, connect attempt and frame is lost
     * with [lossProbability] on top of whatever the radio model decides.
     */
    data class InterferenceBurst(
        val at: SimWhen,
        val durationMs: Long,
        val lossProbability: Double,
    ) : SimFault {
        override val kind = "interference"
        override val endMs get() = at.latestMs + durationMs
    }

    /** Pushes [state] (battery, charging) through each target's power-state provider at [at]. */
    data class PowerStateChange(
        val targets: SimTargets,
        val at: SimWhen,
        val state: DevicePowerState,
    ) : SimFault {
        override val kind = "power"
        override val endMs get() = at.latestMs
    }

    /** Calls `setRelayRole(role)` on each target at [at]. */
    data class RelayRoleChange(
        val targets: SimTargets,
        val at: SimWhen,
        val role: HawkNetRelayRole,
    ) : SimFault {
        override val kind = "role"
        override val endMs get() = at.latestMs
    }

    /** Peer churn: each target goes down at its own seeded time and comes back [downtimeMs] later. */
    data class Churn(
        val mode: ChurnMode,
        val targets: SimTargets,
        val at: SimWhen,
        val downtimeMs: Long,
    ) : SimFault {
        override val kind = "churn"
        override val endMs get() = at.latestMs + downtimeMs
    }
}

/** What faults need from the run that owns the Peers. */
internal interface SimFaultHooks {
    /** Peers a seeded target pick may choose (for example: not the publishers). */
    fun eligible(peer: SimPeer): Boolean = true

    /** The store a wiped Peer restarts with. */
    fun freshStore(peer: SimPeer): MeshLocalStore

    /** The controllable power-state provider of [peer], if it has one. */
    fun powerState(peer: SimPeer): SimPowerState? = null

    /** Called after a wiped Peer's new engine exists and before it starts: re-join its Channels. */
    fun onWiped(peer: SimPeer) {}
}

/**
 * Applies a [SimFaultSchedule] to one run. Build it before the [MeshSim] and pass [topology] and
 * [radioModel] to the sim; call [install] once Peers exist.
 */
internal class SimFaultRuntime(
    val schedule: SimFaultSchedule,
    baseTopology: SimTopology,
    baseRadioModel: SimRadioModel,
) {
    private val cuts = ArrayList<Set<Int>>()
    private val bursts = ArrayList<Pair<SimFault.InterferenceBurst, SplittableRandom>>()

    /** [baseTopology] minus links that cross an active partition. */
    val topology: SimTopology = object : SimTopology {
        override fun rssi(from: SimPeer, to: SimPeer): Int? =
            if (isCut(from, to)) null else baseTopology.rssi(from, to)
    }

    /** [baseRadioModel] plus loss from active interference bursts. */
    val radioModel: SimRadioModel = object : SimRadioModel by baseRadioModel {
        override fun advertisementDelayMs(from: SimPeer, to: SimPeer, rssi: Int, random: SplittableRandom): Long? =
            if (interfered()) null else baseRadioModel.advertisementDelayMs(from, to, rssi, random)

        override fun connect(client: SimPeer, server: SimPeer, rssi: Int, random: SplittableRandom): SimConnectOutcome =
            if (interfered()) SimConnectOutcome.Failed(0L, "interference") else baseRadioModel.connect(client, server, rssi, random)
    }

    private fun isCut(a: SimPeer, b: SimPeer) = cuts.any { side -> (a.index in side) != (b.index in side) }

    private fun interfered(): Boolean = bursts.any { (fault, random) -> random.nextDouble() < fault.lossProbability }

    private val _timeline = ArrayList<String>()

    /** Every fault action, as `"<virtual ms> <label>"`, in the order it fired. Replays exactly per seed. */
    val timeline: List<String> get() = _timeline

    private lateinit var sim: MeshSim
    private lateinit var hooks: SimFaultHooks

    fun install(sim: MeshSim, hooks: SimFaultHooks) {
        this.sim = sim
        this.hooks = hooks
        val ordinals = HashMap<String, Int>()
        for (fault in schedule.faults) {
            val n = ordinals.merge(fault.kind, 1, Int::plus)!! - 1
            val random = sim.seeds.splittable("${SimSeeds.FAULTS}/${fault.kind}/$n")
            when (fault) {
                is SimFault.Churn -> installChurn(fault, random)
                is SimFault.FrameLoss -> frameLosses.add(fault to random)
                is SimFault.MidSessionDisconnect -> installDisconnects(fault, random)
                is SimFault.Partition -> installPartition(fault, random)
                is SimFault.InterferenceBurst -> installBurst(fault, random)
                is SimFault.PowerStateChange -> forEachTarget(fault.targets, fault.at, random, "power ${fault.state}") { peer ->
                    checkNotNull(hooks.powerState(peer)) { "Peer ${peer.index} has no controllable power state" }.set(fault.state)
                }
                is SimFault.RelayRoleChange -> forEachTarget(fault.targets, fault.at, random, "role ${fault.role}") { peer ->
                    peer.engine.setRelayRole(fault.role)
                }
            }
        }
        installFrameInterceptor()
    }

    private val frameLosses = ArrayList<Pair<SimFault.FrameLoss, SplittableRandom>>()

    /** Frames a [SimFault.FrameLoss] delivered late. */
    var framesReordered: Int = 0
        private set

    private fun installFrameInterceptor() {
        val previous = sim.frameInterceptor
        sim.frameInterceptor = SimFrameInterceptor { link, from, to, frame ->
            val now = sim.nowMs
            if (interfered()) return@SimFrameInterceptor SimFrameFate.Drop
            for ((fault, random) in frameLosses) {
                if (now !in fault.window) continue
                val roll = random.nextDouble()
                if (roll < fault.dropProbability) return@SimFrameInterceptor SimFrameFate.Drop
                if (roll < fault.dropProbability + fault.reorderProbability) {
                    framesReordered++
                    return@SimFrameInterceptor SimFrameFate.DeliverOutOfOrder(fault.reorderDelayMs)
                }
            }
            previous.intercept(link, from, to, frame)
        }
    }

    private fun forEachTarget(targets: SimTargets, at: SimWhen, random: SplittableRandom, label: String, action: (SimPeer) -> Unit) {
        for (peer in targets.resolve(eligiblePeers(), random)) {
            fire(at.resolve(random), "$label ${peer.index}") { action(peer) }
        }
    }

    private fun installPartition(fault: SimFault.Partition, random: SplittableRandom) {
        val side = fault.sideA.resolve(eligiblePeers(), random).map { it.index }.toSet()
        val at = fault.at.resolve(random)
        fire(at, "partition ${side.sorted()}") {
            cuts.add(side)
            sim.openLinks.filter { isCut(it.client, it.server) }.forEach { it.sever() }
        }
        fire(at + fault.healAfterMs, "heal ${side.sorted()}") { cuts.remove(side) }
    }

    private fun installBurst(fault: SimFault.InterferenceBurst, random: SplittableRandom) {
        val at = fault.at.resolve(random)
        val entry = fault to random
        fire(at, "interference on p=${fault.lossProbability}") { bursts.add(entry) }
        fire(at + fault.durationMs, "interference off") { bursts.remove(entry) }
    }

    private fun installDisconnects(fault: SimFault.MidSessionDisconnect, random: SplittableRandom) {
        sim.addObserver { event ->
            if (event is SimEvent.Connected && event.atMs in fault.window && random.nextDouble() < fault.probability) {
                val delay = if (fault.maxDelayMs > 0) random.nextLong(fault.maxDelayMs + 1) else 0L
                val link = sim.openLinks.first { it.id == event.connectionId }
                sim.schedule(delay, "disconnect link ${event.connectionId}") {
                    _timeline.add("${sim.nowMs} disconnect link ${event.connectionId}")
                    link.sever()
                }
            }
        }
    }

    private fun eligiblePeers() = sim.peers.filter { hooks.eligible(it) }

    private fun fire(atMs: Long, label: String, action: () -> Unit) {
        sim.scheduleAt(atMs, label) {
            _timeline.add("${sim.nowMs} $label")
            action()
        }
    }

    private fun installChurn(fault: SimFault.Churn, random: SplittableRandom) {
        for (peer in fault.targets.resolve(eligiblePeers(), random)) {
            val downAt = fault.at.resolve(random)
            val mode = fault.mode.name.lowercase()
            fire(downAt, "churn $mode down ${peer.index}") {
                peer.engine.stop()
                sim.severLinks(peer)
            }
            fire(downAt + fault.downtimeMs, "churn $mode up ${peer.index}") {
                when (fault.mode) {
                    SimFault.ChurnMode.STOP_START -> Unit
                    SimFault.ChurnMode.RESTART -> sim.restartPeer(peer)
                    SimFault.ChurnMode.WIPE -> {
                        sim.restartPeer(peer, hooks.freshStore(peer))
                        hooks.onWiped(peer)
                    }
                }
                peer.engine.start()
            }
        }
    }
}
