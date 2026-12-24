package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.PlacedTopology
import org.frc2713.hawknet.sim.SimPosition
import org.frc2713.hawknet.sim.fast.FastSimMetrics
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.SplittableRandom

class ChampionshipTest {
    @Test
    fun fullLayoutRoundTripsAndRejectsOverflow() {
        val scene = championship(JSONObject())
        assertEquals(10_000, scene.peers.size)
        assertEquals(500, scene.peers.mapNotNull { it.channel }.distinct().size)
        assertEquals(3000, scene.peers.count { it.role == StudioRole.SCOUT })
        assertEquals(2500, scene.peers.count { it.motion == StudioMotion.PATH })
        assertEquals(scene, championship(JSONObject()))
        assertEquals(scene, StudioScene.fromJson(scene.toJson()))
        assertThrows(IllegalArgumentException::class.java) { championship(JSONObject().put("teams", 501)) }
        assertThrows(IllegalArgumentException::class.java) { championship(JSONObject().put("members", Int.MAX_VALUE)) }
    }

    @Test
    fun gridMatchesAllPairsIncludingMovesAcrossCellBoundariesAndRemoval() {
        val random = SplittableRandom(31)
        val positions = MutableList(250) { SimPosition(random.nextDouble(180.0), random.nextDouble(180.0)) }
        val grid = StudioTopology(42)
        val brute = PlacedTopology(positions, seed = 42)
        positions.forEachIndexed(grid::add)
        fun check(removed: Int = -1) {
            for (i in positions.indices) {
                val expected = positions.indices.filter { j ->
                    i != j && i != removed && j != removed && positions[i].distanceTo(positions[j]) <= 100
                }.mapNotNull { j -> brute.rssi(i, j)?.let { j to it } }.toMap()
                val actual = mutableMapOf<Int, Int>()
                grid.forEachNeighbor(i, positions.size) { j, rssi -> actual[j] = rssi }
                assertEquals(expected, actual)
            }
        }
        check()
        for (i in 0..50) {
            positions[i] = SimPosition(399.9 + i / 10.0, 100.0)
            grid.move(i, positions[i])
        }
        grid.remove(3)
        check(3)
    }

    @Test
    fun deadlinesUseMatureCohortsAndCountFirstArrivalOnce() {
        val report = StudioReport()
        val scene = championship(JSONObject("""{"teams":1,"scouts":1,"members":2,"fields":1,"walkers":0,"backbones":0}"""))
        report.update(scene)
        val p = scene.peers.first().home
        report.publish(StudioWorld.Published(1, 1, "x", 1, 0, p.xM, p.yM)) { scene.peers[it - 1].home }
        report.received(1, 2, 30_000)
        report.received(1, 2, 31_000)
        report.received(1, 3, 32_000)
        val json = report.json(50_000, FastSimMetrics(), 0, true)
        assertEquals(2, json.getLong("pitReached"))
        assertEquals(2, json.getLong("total"))
        assertEquals(1, json.getJSONObject("within30").getLong("reached"))
        assertEquals(0, json.getJSONObject("within60").getLong("total"))
        assertEquals(32_000, json.getLong("p99Ms"))
    }

    @Test
    fun focusFiltersOnlyTheViewAndReplayStopsAtTheExactTime() {
        val session = StudioSession()
        session.handle(JSONObject("""{"type":"championship","teams":100,"walkers":0,"backbones":0}"""))
        assertTrue(session.paused)
        val world = session.world
        world.publish(1)
        world.publish(world.scene.peers.first { it.channel == 91 }.id)
        session.handle(JSONObject("""{"type":"focus","channel":91}"""))
        val snapshot = session.snapshot()
        assertEquals(0, snapshot.getJSONArray("links").length())
        assertEquals(1, snapshot.getJSONArray("records").length())
        assertEquals(91, snapshot.getJSONArray("records").getJSONObject(0).getInt("channel"))
        assertEquals(2, world.report().getInt("published"))
        session.handle(JSONObject("""{"type":"replay","seconds":1}"""))
        repeat(15) { session.play(500.0, 1_000_000_000L) }
        assertEquals(1000L, session.world.nowMs)
        assertTrue(session.paused)
        assertEquals(91, session.world.focus)
        assertTrue(session.world.records.isEmpty())
    }

    @Test
    fun liveAndBatchGiveIdenticalResults() {
        val scene = championship(JSONObject("""{"teams":12,"walkers":601,"backbones":0}"""))
        fun run(batch: Boolean): String {
            val world = StudioWorld(scene, batch)
            repeat(80) {
                world.runFor(1000)
                if (!batch) world.frameJson(true)
            }
            return world.report().toString()
        }
        assertEquals(run(true), run(false))
    }
}
