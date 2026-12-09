package org.frc2713.hawknet.sim

/**
 * Which radio a run uses, as plain configuration: `SimRadioConfig.named("dense").build()` gives a fresh
 * [SimRadioModel] for `MeshSimScenario(radioModel = ...)` or `MeshSim(radioModel = ...)`.
 * [Ideal] separates protocol bugs from radio effects; [Dense] adds venue-density loss.
 */
internal sealed class SimRadioConfig(
    /** Runner flag value (`-Pradio=<name>`). */
    val name: String,
) {
    abstract fun build(): SimRadioModel

    /** Lossless, zero-latency radio: the old `SimulatedMeshBus` behaviour. */
    data object Ideal : SimRadioConfig("ideal") {
        override fun build(): SimRadioModel = IdealRadioModel()
    }

    /** Density-aware radio with the documented, uncalibrated [DenseRadioParams] defaults unless overridden. */
    data class Dense(val params: DenseRadioParams = DenseRadioParams()) : SimRadioConfig(NAME) {
        override fun build(): SimRadioModel = DenseRadioModel(params)

        companion object {
            const val NAME = "dense"
        }
    }

    companion object {
        /** The config each name selects, with default parameters. The only list of names. */
        private val BY_NAME: Map<String, () -> SimRadioConfig> = linkedMapOf(
            Ideal.name to { Ideal },
            Dense.NAME to { Dense() },
        )

        val NAMES: List<String> get() = BY_NAME.keys.toList()

        /** Config for the runner flag `-Pradio=<name>`. */
        fun named(name: String): SimRadioConfig =
            BY_NAME[name.lowercase()]?.invoke() ?: throw IllegalArgumentException("Unknown radio '$name'; expected one of $NAMES")
    }
}
