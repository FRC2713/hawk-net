package org.frc2713.hawknet.sim

/** One broken protocol invariant. [atMs] is virtual ms since the run started; [peer] is a Peer index if known. */
internal data class SimViolation(
    val invariant: String,
    val atMs: Long,
    val peer: Int?,
    val message: String,
) {
    override fun toString(): String = "[$invariant] at ${atMs}ms${peer?.let { " peer $it" } ?: ""}: $message"
}

/**
 * A reusable invariant check. Attach any number to any scenario through [MeshSimScenario.probes]
 * (or a registered scenario's [RunnableSimScenario.invariants]); a run with any violation fails.
 * Instances hold per-run state: create a new one per run.
 */
internal abstract class SimInvariant(val name: String) : SimProbe {
    private val _violations = ArrayList<SimViolation>()

    /** The first [MAX_RECORDED] violations. [violationCount] counts all of them. */
    val violations: List<SimViolation> get() = _violations

    var violationCount = 0L
        private set

    protected fun violate(atMs: Long, peer: Int?, message: String) {
        violationCount++
        if (_violations.size < MAX_RECORDED) _violations.add(SimViolation(name, atMs, peer, message))
    }

    companion object {
        const val MAX_RECORDED = 20
    }
}
