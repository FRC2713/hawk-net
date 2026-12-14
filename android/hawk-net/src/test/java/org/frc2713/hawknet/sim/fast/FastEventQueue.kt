package org.frc2713.hawknet.sim.fast

import java.util.PriorityQueue
import java.util.SplittableRandom

/**
 * Lightweight single-threaded discrete-event priority queue with seeded Fisher-Yates tie-breaking
 * for same-instant events. Zero coroutines, zero coroutine dispatchers, zero allocations beyond
 * the scheduled [Event] node.
 */
internal class FastEventQueue(
    private val ties: SplittableRandom,
) {
    private class Event(
        val atMs: Long,
        val seq: Long,
        val action: () -> Unit,
    ) : Comparable<Event> {
        override fun compareTo(other: Event): Int {
            val cmp = atMs.compareTo(other.atMs)
            return if (cmp != 0) cmp else seq.compareTo(other.seq)
        }
    }

    private val queue = PriorityQueue<Event>()
    private val batch = ArrayList<Event>()
    private var nextSeq = 0L

    var nowMs: Long = 0L
        private set

    var processedEvents: Long = 0L
        private set

    fun schedule(delayMs: Long, action: () -> Unit) {
        scheduleAt(nowMs + maxOf(0L, delayMs), action)
    }

    fun scheduleAt(atMs: Long, action: () -> Unit) {
        val at = maxOf(atMs, nowMs)
        queue.add(Event(at, nextSeq++, action))
    }

    /** Advances virtual time to [endMs], executing all events scheduled at or before [endMs]. */
    fun runUntil(endMs: Long) {
        while (true) {
            val head = queue.peek() ?: break
            if (head.atMs > endMs) break
            val t = head.atMs
            nowMs = t
            batch.clear()
            while (true) {
                val next = queue.peek() ?: break
                if (next.atMs > t) break
                batch.add(queue.poll()!!)
            }
            var remaining = batch.size
            if (remaining == 1) {
                processedEvents++
                batch[0].action()
            } else {
                while (remaining > 0) {
                    val pick = ties.nextInt(remaining)
                    val ev = batch[pick]
                    batch[pick] = batch[remaining - 1]
                    remaining--
                    processedEvents++
                    ev.action()
                }
            }
            batch.clear()
        }
        if (endMs > nowMs) nowMs = endMs
    }
}
