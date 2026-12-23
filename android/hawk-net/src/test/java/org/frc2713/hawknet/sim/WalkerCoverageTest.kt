package org.frc2713.hawknet.sim

import org.junit.Assert.*
import org.junit.Test

class WalkerCoverageTest {
    @Test
    fun schedulePreservesFixedPeersAndStaggersOutboundTripsAtWalkingSpeed() {
        val duration = VenueScenario.STANDS_TO_PIT.defaultDurationMs
        val random = StandsToPitLayout.seeded(300, duration, 7)
        val shuttle = StandsToPitLayout.seeded(300, duration, 7, staggered = true)
        assertEquals(random.near, shuttle.near)
        assertEquals(random.far, shuttle.far)
        assertEquals(random.roles(), shuttle.roles())
        val fixed = shuttle.walkers.first().peer
        assertEquals(random.positions.take(fixed), shuttle.positions.take(fixed))
        val departures = mutableListOf<Long>()
        for (walker in shuttle.walkers) {
            assertEquals(0L, walker.atMs.first())
            assertEquals(shuttle.positions[walker.peer], walker.positionAt(0))
            assertTrue(walker.atMs.last() >= duration)
            for (i in 1 until walker.atMs.size) {
                val dt = walker.atMs[i] - walker.atMs[i - 1]
                assertTrue(dt > 0)
                val from = walker.points[i - 1]
                val to = walker.points[i]
                if (from != to) {
                    assertEquals(1.4, from.distanceTo(to) * 1000 / dt, 0.001)
                    if (from.yM < to.yM) departures.add(walker.atMs[i - 1])
                }
            }
        }
        assertEquals((0L until duration step 140_000L).toList(), departures.sorted())
    }

    @Test
    fun lateGapInSeedSevenLimitsEvenInstantForwarding() {
        val random = WalkerCoverage.measure(7, staggered = false)
        val shuttle = WalkerCoverage.measure(7, staggered = true)
        assertEquals(130, random.pairs)
        assertEquals(122, random.reached)
        assertEquals(random.pairs, shuttle.onTime)
        assertTrue(shuttle.worstMs!! <= VenueScenario.DELIVERY_DEADLINE_MS)
        assertTrue(WalkerCoverage.measure(7, staggered = true, stride = 2).onTime <= shuttle.onTime)
    }
}
