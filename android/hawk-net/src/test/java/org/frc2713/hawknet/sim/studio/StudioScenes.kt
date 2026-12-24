package org.frc2713.hawknet.sim.studio

import org.frc2713.hawknet.sim.SimPosition

/** Ready-made venues to start from. */
internal object StudioScenes {
    private val builders = linkedMapOf(
        "event" to ("Regional event" to ::event),
        "courier" to ("Two rooms, one courier" to ::courier),
        "blank" to ("Empty floor" to ::blank),
    )

    val titles: Map<String, String> = builders.mapValues { it.value.first }

    operator fun get(key: String): StudioScene =
        requireNotNull(builders[key]) { "Unknown venue '$key'. Known: ${builders.keys.joinToString()}" }.second()

    private fun at(x: Double, y: Double) = SimPosition(x, y)

    private class Builder {
        val peers = ArrayList<StudioPeer>()

        fun add(p: SimPosition, role: StudioRole, channel: Int? = null, motion: StudioMotion = StudioMotion.STILL, path: Int? = null) {
            peers.add(StudioPeer(peers.size + 1, p, role, channel, motion, path))
        }

        fun onPath(count: Int, path: StudioPath, role: StudioRole = StudioRole.RELAY, channel: Int? = null) =
            repeat(count) { add(path.points.first(), role, channel, StudioMotion.PATH, path.id) }
    }

    private fun blank() = StudioScene("Empty floor", 80.0, 50.0)

    private fun courier(): StudioScene {
        val b = Builder()
        val walk = StudioPath(
            1, "Courier", listOf(at(14.0, 22.0), at(35.0, 17.0), at(62.0, 24.0), at(87.0, 19.0)),
            groupSize = 1, pauseSec = 40, spreadM = 1.0,
        )
        for (i in 0 until 8) {
            b.add(at(8.0 + i % 4 * 2.4, 12.0 + i / 4 * 2.6), if (i == 0) StudioRole.SCOUT else if (i < 5) StudioRole.MEMBER else StudioRole.RELAY, if (i < 5) 1 else null)
            b.add(at(84.0 + i % 4 * 2.4, 10.0 + i / 4 * 2.6), if (i < 4) StudioRole.MEMBER else StudioRole.RELAY, if (i < 4) 1 else null)
        }
        b.onPath(1, walk)
        return StudioScene(
            "Two rooms, one courier", 100.0, 36.0, b.peers, listOf(walk),
            listOf(StudioArea(1, "Stands", 3.0, 6.0, 22.0, 20.0), StudioArea(2, "Pits", 78.0, 4.0, 19.0, 20.0)),
            matchMinutes = 4.0,
        )
    }

    /**
     * A district-sized event. Teams sit in blocks in the stands and keep a crew in the pits, too far apart for
     * radio, so Records only cross with the people who walk between them.
     */
    private fun event(): StudioScene {
        val b = Builder()
        val teams = 6
        fun pit(t: Int) = at(116.0 + t % 3 * 11.0, 13.0 + t / 3 * 15.0)

        // Stands: a block of five per team, one of them scouting, with spectators between the blocks.
        for (t in 0 until teams) {
            val x = 9.0 + t % 3 * 15.0
            val y = 84.0 + t / 3 * 8.0
            for (i in 0 until 5) {
                b.add(at(x + i % 3 * 2.4 + i / 3 * 1.2, y + i / 3 * 2.2), if (i == 0) StudioRole.SCOUT else StudioRole.MEMBER, t + 1)
            }
            b.add(at(x + 8.6, y + 0.3), StudioRole.RELAY)
            b.add(at(x + 10.4, y + 2.1), StudioRole.RELAY)
        }
        // Pits: two of each team's crew at work.
        for (t in 0 until teams) repeat(2) { i ->
            b.add(at(pit(t).xM + i * 2.4 - 1.2, pit(t).yM), StudioRole.MEMBER, t + 1, StudioMotion.MILL)
        }
        // Volunteers who stay put: the scoring table and pit admin.
        b.add(at(17.0, 67.5), StudioRole.RELAY)
        b.add(at(20.0, 67.5), StudioRole.RELAY)
        b.add(at(110.0, 35.0), StudioRole.RELAY)

        val drive = StudioPath(
            1, "Drive teams", listOf(at(111.0, 20.0), at(96.0, 21.0), at(78.0, 32.0), at(62.0, 48.0), at(44.0, 57.0)),
            groupSize = 3, speedMps = 1.1, spreadM = 2.0, departure = StudioDeparture.MATCH, groupsPerMatch = 2,
        )
        val crowd = StudioPath(
            2, "Stands to pits", listOf(at(49.0, 86.0), at(68.0, 80.0), at(84.0, 62.0), at(99.0, 40.0), at(112.0, 28.0), at(127.0, 21.0)),
            groupSize = 2, pauseSec = 240, spreadM = 3.0,
        )
        val scouting = StudioPath(
            3, "Pit scouting", listOf(at(111.0, 8.0), at(127.0, 8.0), at(143.0, 9.0), at(144.0, 20.0), at(143.0, 33.0), at(127.0, 33.0), at(111.0, 32.0), at(110.0, 20.0)),
            loop = true, stops = listOf(0.05, 0.2, 0.33, 0.55, 0.68, 0.82), groupSize = 2, speedMps = 1.0, pauseSec = 60, spreadM = 1.0,
        )
        val food = StudioPath(
            4, "Concessions run", listOf(at(26.0, 98.0), at(42.0, 98.5), at(58.0, 96.0), at(71.0, 97.0)),
            groupSize = 3, pauseSec = 150, spreadM = 2.0,
        )
        for (t in 0 until 4) b.onPath(3, drive, StudioRole.MEMBER, t + 1)
        b.onPath(10, crowd)
        b.onPath(2, scouting, StudioRole.MEMBER, 5)
        b.onPath(4, scouting)
        b.onPath(9, food)
        return StudioScene(
            "Regional event", 150.0, 105.0, b.peers, listOf(drive, crowd, scouting, food),
            listOf(
                StudioArea(1, "Field", 10.0, 56.0, 16.5, 8.0),
                StudioArea(2, "Queue", 37.0, 51.0, 13.0, 12.0),
                StudioArea(3, "Stands", 4.0, 79.0, 48.0, 23.0),
                StudioArea(4, "Concessions", 64.0, 90.0, 16.0, 12.0),
                StudioArea(5, "Pits", 107.0, 5.0, 40.0, 32.0),
            ),
        )
    }
}
