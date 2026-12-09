package org.frc2713.hawknet.sim

/**
 * Which radio a run uses, as plain configuration: `SimChannelConfig.named("dense").build()` gives a fresh
 * [SimChannelModel] for `MeshSimScenario(channelModel = ...)` or `MeshSim(channelModel = ...)`.
 * [Ideal] separates protocol bugs from channel effects; [Dense] adds venue-density loss.
 */
internal sealed interface SimChannelConfig {
    val name: String

    fun build(): SimChannelModel

    /** Lossless, zero-latency radio: the old `SimulatedMeshBus` behaviour. */
    data object Ideal : SimChannelConfig {
        override val name = "ideal"
        override fun build(): SimChannelModel = IdealChannelModel()
    }

    /** Density-aware radio with the documented, uncalibrated [DenseChannelParams] defaults unless overridden. */
    data class Dense(val params: DenseChannelParams = DenseChannelParams()) : SimChannelConfig {
        override val name = "dense"
        override fun build(): SimChannelModel = DenseChannelModel(params)
    }

    companion object {
        val NAMES = listOf(Ideal.name, "dense")

        /** Config for a runner flag such as `-Pchannel=dense`. */
        fun named(name: String): SimChannelConfig = when (name.lowercase()) {
            Ideal.name -> Ideal
            "dense" -> Dense()
            else -> throw IllegalArgumentException("Unknown channel '$name'; expected one of $NAMES")
        }
    }
}
