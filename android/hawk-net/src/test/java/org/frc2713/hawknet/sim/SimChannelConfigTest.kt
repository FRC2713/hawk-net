package org.frc2713.hawknet.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimChannelConfigTest {

    private fun scenario(channel: SimChannelModel? = null): MeshSimScenario {
        val base = MeshSimScenario(
            seed = 64L,
            peerCount = 8,
            durationMs = 3 * 60_000L,
            workload = SimWorkload.SharedChannel(publishers = 4, recordsPerPublisher = 2),
        )
        return if (channel == null) base else base.copy(channelModel = channel)
    }

    @Test
    fun theIdealConfigReproducesTheDefaultSimulatorRunExactly() {
        val default = scenario().run()
        val ideal = scenario(SimChannelConfig.named("ideal").build()).run()

        assertEquals(default.traceHash, ideal.traceHash)
        assertEquals(default.convergedAtMs, ideal.convergedAtMs)
    }

    @Test
    fun theDenseConfigIsSelectedByNameAloneAndStillConverges() {
        val config = SimChannelConfig.named("dense")
        val model = config.build() as DenseChannelModel
        val dense = scenario(model).run()
        val ideal = scenario().run()

        assertEquals(DenseChannelParams(), model.params)
        assertNotNull("8 Peers on the dense channel never converged", dense.convergedAtMs)
        assertNotEquals(ideal.traceHash, dense.traceHash)
        assertTrue("dense convergence ${dense.convergedAtMs} should be slower than ideal ${ideal.convergedAtMs}", dense.convergedAtMs!! > ideal.convergedAtMs!!)
        assertTrue(model.telemetry.connectAttempts > 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnknownChannelNameIsRejected() {
        SimChannelConfig.named("lossy")
    }
}
