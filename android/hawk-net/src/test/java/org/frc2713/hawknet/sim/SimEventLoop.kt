package org.frc2713.hawknet.sim

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import java.util.PriorityQueue
import java.util.SplittableRandom

/**
 * Single-threaded event loop on the shared virtual clock.
 *
 * Events live in the simulator's own queue. For every distinct due instant one wake-up coroutine
 * runs on [dispatcher] (same [TestCoroutineScheduler] as every Peer), so simulator events and engine
 * coroutines interleave in virtual time. When a wake-up fires, every event due at that instant is
 * run in an order drawn from the `ties` seed stream instead of the scheduler's fixed FIFO order.
 * Events scheduled for the current instant while a batch runs form a new batch that runs after the
 * engine coroutines already queued for that instant.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimEventLoop(
    val scheduler: TestCoroutineScheduler,
    private val ties: SplittableRandom,
) {
    private class Event(val atMs: Long, val seq: Long, val action: () -> Unit)

    val dispatcher = StandardTestDispatcher(scheduler, name = "sim")
    val scope = CoroutineScope(SupervisorJob() + dispatcher)

    private val queue = PriorityQueue<Event>(compareBy<Event> { it.atMs }.thenBy { it.seq })
    private val wakeTimes = HashSet<Long>()
    private var nextSeq = 0L
    private val batch = ArrayList<Event>()

    val nowMs: Long get() = scheduler.currentTime

    /** First exception thrown by a simulator event; [MeshSim] rethrows it from the driving call. */
    var failure: Throwable? = null
        private set

    fun recordFailure(t: Throwable) {
        if (failure == null) failure = t
    }

    fun schedule(delayMs: Long, action: () -> Unit) = scheduleAt(nowMs + maxOf(0L, delayMs), action)

    fun scheduleAt(atMs: Long, action: () -> Unit) {
        val at = maxOf(atMs, nowMs)
        queue.add(Event(at, nextSeq++, action))
        if (wakeTimes.add(at)) {
            scope.launch {
                val wait = at - scheduler.currentTime
                if (wait > 0) delay(wait)
                wakeTimes.remove(at)
                drainDue()
            }
        }
    }

    private fun drainDue() {
        val now = nowMs
        batch.clear()
        while (queue.isNotEmpty() && queue.peek().atMs <= now) batch.add(queue.poll())
        // Seeded Fisher-Yates pick: order of same-instant events comes only from the seed.
        var remaining = batch.size
        while (remaining > 0) {
            val pick = ties.nextInt(remaining)
            val event = batch[pick]
            batch[pick] = batch[remaining - 1]
            remaining--
            try {
                event.action()
            } catch (t: Throwable) {
                recordFailure(t)
            }
        }
        batch.clear()
    }
}
