package org.frc2713.hawknet.sim

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.SplittableRandom

/**
 * Derives independent sub-streams from one run seed. Each stream is keyed by a label
 * (`peer/<i>/random`, `peer/<i>/id`, `topology`, `channel`, `faults`, `ties`, ...) and is
 * SHA-256(seed || label), so adding a Peer or a new stream never shifts an existing one.
 */
internal class SimSeeds(val runSeed: Long) {
    fun stream(label: String): Long {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update(ByteBuffer.allocate(Long.SIZE_BYTES).putLong(runSeed).array())
        sha.update(label.toByteArray(Charsets.UTF_8))
        return ByteBuffer.wrap(sha.digest(), 0, Long.SIZE_BYTES).long
    }

    /** A `java.util.Random` for code that requires that type (for example `MeshEngine`'s randomness seam). */
    fun javaRandom(label: String): java.util.Random = java.util.Random(stream(label))

    fun splittable(label: String): SplittableRandom = SplittableRandom(stream(label))

    companion object {
        const val TIES = "ties"
        const val CHANNEL = "channel"
        const val TOPOLOGY = "topology"
        const val FAULTS = "faults"
        const val WORKLOAD = "workload"
        const val TRANSPORT = "transport"
        fun peerRandom(index: Int) = "peer/$index/random"
        fun peerIdentity(index: Int, attempt: Int) = "peer/$index/id/$attempt"
    }
}
