package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioWorldTest {
    private fun peer(id: Int, x: Double, role: StudioRole, channel: Int? = null) = StudioPeer(id, SimPosition(x, 10.0), role, channel)

    private fun command(text: String) = JSONObject(text)

    @Test
    fun walkingCourierCarriesARecordBetweenRoomsOutOfRadioRange() {
        val world = StudioWorld(StudioScenes["courier"])
        val far = world.scene.peers.filter { it.channel == 1 && it.home.xM > 50 }
        val record = world.publish(1)
        assertTrue("rooms must start out of range", far.none { it.id in world.linkedPeers(1) })
        world.runFor(20_000)
        assertTrue(far.none { world.holding(it.id, record) != null })
        world.runFor(10 * 60_000)
        far.forEach { assertEquals("Peer ${it.id}", "subscribed", world.holding(it.id, record)) }
    }

    @Test
    fun sameSceneReplaysTheSameRun() {
        fun run() = StudioWorld(StudioScenes["event"]).apply { runFor(5 * 60_000) }.snapshotJson().toString()
        assertEquals(run(), run())
    }

    @Test
    fun peopleStayNearTheirPathWithoutWalkingInSingleFile() {
        val world = StudioWorld(StudioScenes["event"])
        val path = world.scene.paths.first { it.name == "Stands to pits" }
        val line = PathLine(path.points, path.loop)
        val walkers = world.scene.peers.filter { it.pathId == path.id }
        var strayed = 0.0
        val start = walkers.map { world.positionOf(it.id) }
        repeat(60) {
            world.runFor(10_000)
            for (w in walkers) strayed = maxOf(strayed, line.points.minOf { it.distanceTo(world.positionOf(w.id)) })
        }
        assertTrue("strayed $strayed m", strayed in 0.3..6.0)
        assertTrue(walkers.indices.count { start[it].distanceTo(world.positionOf(walkers[it].id)) > 5 } > walkers.size / 2)
    }

    @Test
    fun driveTeamsWaitForTheMatchToEnd() {
        val world = StudioWorld(StudioScenes["event"])
        val path = world.scene.paths.first { it.departure == StudioDeparture.MATCH }
        val team = world.scene.peers.filter { it.pathId == path.id }
        fun away() = team.count { world.positionOf(it.id).distanceTo(path.points.first()) > 12 }
        world.runFor(StudioWorld.FIRST_MATCH_END_MS - 1_000)
        assertEquals(0, away())
        world.runFor(90_000)
        assertEquals("two groups of three leave per match", 6, away())
    }

    @Test
    fun peersCanBeAddedMovedRewiredAndRemovedDuringARun() {
        val scene = StudioScene("t", 200.0, 20.0, listOf(peer(1, 10.0, StudioRole.SCOUT, 1), peer(2, 12.0, StudioRole.MEMBER, 1)))
        val world = StudioWorld(scene)
        val record = world.publish(1)
        world.runFor(60_000)
        assertEquals("subscribed", world.holding(2, record))

        world.update(world.scene.copy(peers = world.scene.peers + peer(3, 190.0, StudioRole.RELAY)))
        assertTrue(world.linkedPeers(3).isEmpty())
        world.movePeers(mapOf(3 to SimPosition(11.0, 11.0)))
        assertEquals(setOf(1, 2), world.linkedPeers(3))
        world.runFor(60_000)
        assertEquals("relay", world.holding(3, record))

        // Joining the Channel is a new device: it starts empty and then syncs as a subscriber.
        world.update(world.scene.copy(peers = world.scene.peers.map { if (it.id == 3) it.copy(role = StudioRole.MEMBER, channel = 1) else it }))
        assertEquals(null, world.holding(3, record))
        world.runFor(60_000)
        assertEquals("subscribed", world.holding(3, record))

        world.update(world.scene.copy(peers = world.scene.peers.filter { it.id != 1 }))
        assertEquals(setOf(3), world.linkedPeers(2))
        world.runFor(10_000)
    }

    @Test
    fun framesReplayedOnASnapshotMatchTheWorld() {
        val world = StudioWorld(StudioScenes["event"])
        world.clearPending()
        val held = HashMap<Pair<Int, Int>, Int>()
        repeat(100) {
            world.runFor(3_000)
            val frame = world.frameJson(withLinks = false)
            frame.optJSONArray("records")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { held[it.getInt("no") to it.getInt("from")] = 2 } }
            frame.optJSONArray("changes")?.let { a ->
                for (i in 0 until a.length()) {
                    val c = a.getJSONArray(i)
                    if (c.length() == 2) held.remove(c.getInt(0) to c.getInt(1)) else held[c.getInt(0) to c.getInt(2)] = c.getInt(3)
                }
            }
        }
        val holds = world.snapshotJson().getJSONArray("holds")
        val expected = List(holds.length()) { holds.getJSONArray(it) }.associate { (it.getInt(0) to it.getInt(1)) to it.getInt(2) }
        assertTrue(expected.size > 100)
        assertEquals(expected, held)
    }

    @Test
    fun sceneSurvivesSavingAndLoading() {
        for (key in StudioScenes.titles.keys) {
            val scene = StudioScenes[key]
            assertEquals(scene, StudioScene.fromJson(JSONObject(scene.toJson().toString())))
        }
    }

    @Test
    fun freehandStrokeBecomesASmoothPathPeopleCanJoinAndLeave() {
        val session = StudioSession()
        session.handle(command("""{"type":"venue","key":"blank"}"""))
        val stroke = JSONArray((0..200).map { JSONArray(listOf(5 + it * 0.3, 20 + 8 * Math.sin(it / 25.0) + it % 2 * 0.1)) })
        val id = session.handle(JSONObject().put("type", "addPath").put("points", stroke).put("people", 6)).body.getInt("id")
        val path = session.world.scene.paths.single()
        assertEquals(id, path.id)
        assertFalse(path.loop)
        assertTrue("kept ${path.points.size} points", path.points.size in 5..40)
        assertEquals(6, session.world.scene.peers.size)

        session.handle(command("""{"type":"pathPeople","id":$id,"count":4}"""))
        assertEquals(4, session.world.scene.peers.size)
        session.world.runFor(30_000)
        val standing = session.world.positionOf(1)
        session.handle(command("""{"type":"deletePath","id":$id}"""))
        session.world.runFor(30_000)
        assertTrue(session.world.scene.peers.all { it.motion == StudioMotion.STILL })
        assertEquals(0.0, standing.distanceTo(session.world.positionOf(1)), 0.01)
    }

    @Test
    fun strokeThatReturnsToItsStartIsALoop() {
        val session = StudioSession()
        session.handle(command("""{"type":"venue","key":"blank"}"""))
        val ring = JSONArray((0..100).map { JSONArray(listOf(30 + 10 * Math.cos(it / 100.0 * 6.2), 25 + 10 * Math.sin(it / 100.0 * 6.2))) })
        session.handle(JSONObject().put("type", "addPath").put("points", ring).put("people", 3))
        assertTrue(session.world.scene.paths.single().loop)
        val before = session.world.positionOf(1)
        session.world.runFor(15_000)
        assertNotEquals(before, session.world.positionOf(1))
    }

    @Test
    fun undoBringsBackDeletedPeers() {
        val session = StudioSession()
        val before = session.world.scene
        session.handle(command("""{"type":"deletePeers","ids":[1,2,3]}"""))
        assertEquals(before.peers.size - 3, session.world.scene.peers.size)
        assertEquals(true, session.statusJson(JSONObject()).getBoolean("canUndo"))
        session.handle(command("""{"type":"undo"}"""))
        assertEquals(before, session.world.scene)
        assertEquals(false, session.statusJson(JSONObject()).getBoolean("canUndo"))
        assertThrows(IllegalArgumentException::class.java) { session.handle(command("""{"type":"undo"}""")) }
    }

    @Test
    fun badCommandsAreRefusedAndChangeNothing() {
        val session = StudioSession()
        val before = session.world.scene
        for (bad in listOf(
            """{"type":"nope"}""",
            """{"type":"addPeers","points":[[1,1]],"role":"MEMBER","channel":1001}""",
            """{"type":"updatePeers","ids":[1],"motion":"PATH","pathId":77}""",
            """{"type":"updatePath","id":1,"speedMps":900}""",
            """{"type":"settings","routing":"warp-drive"}""",
        )) {
            assertThrows(bad, IllegalArgumentException::class.java) { session.handle(command(bad)) }
        }
        assertEquals(before, session.world.scene)
    }
}
