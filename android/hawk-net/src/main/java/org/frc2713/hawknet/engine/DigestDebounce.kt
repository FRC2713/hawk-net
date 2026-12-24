package org.frc2713.hawknet.engine

/** Only the timer for the most recent arrival may advertise a new State Digest. */
internal class DigestDebounce(private val delayMs: Long) {
    private var generation = 0L

    @Synchronized
    fun restart(schedule: (Long, Long) -> Unit) {
        schedule(delayMs, ++generation)
    }

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation
}
