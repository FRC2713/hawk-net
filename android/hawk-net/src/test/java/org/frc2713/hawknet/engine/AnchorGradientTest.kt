package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.AnchorGradient
import org.frc2713.hawknet.protocol.ChannelBucketUuids
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.ManifestCodec
import org.junit.Assert.*
import org.junit.Test

class AnchorGradientTest {
    private val id = "11".repeat(8)
    private val foreign = ChannelManifest.fromUuids(id, false, emptyList())
    private val direct = ChannelManifest.fromUuids(id, true, emptyList()).withAnchors({ "01020304" }, null)

    @Test
    fun flagsAndChannelScopedTags() {
        assertFalse(RoutingOptions().anchors)
        val options = RoutingOptions.parse("focus-ranked,anchors")
        assertTrue(options.anchors)
        assertEquals(options, RoutingOptions.parse(options.flagNames()))
        val tag = direct.anchors!!.single()
        assertEquals(AnchorGradient.subscriber("01020304", id), tag)
        assertNotEquals(tag, AnchorGradient.subscriber("01020304", "22".repeat(8)))
        assertNotEquals(tag, AnchorGradient.subscriber("01020305", id))
    }

    @Test
    fun roundTripZeroToFourAndPreserveBucketResolution() {
        val legacy = ManifestCodec.encode(listOf(foreign))
        assertEquals(listOf(foreign), ManifestCodec.decode(legacy, allowAnchors = true))
        for (size in 0..4) {
            val routes = List(size) { AnchorGradient(65535 - it, it + 1, 255 - it) }
            val inline = foreign.copy(anchors = routes)
            assertEquals(legacy.size + 1 + 4 * size, ManifestCodec.encode(listOf(inline)).size)
            val bucketed = inline.copy(bucketHashes = List(16) { it })
            for (channel in listOf(inline, bucketed)) {
                val list = listOf(channel, direct.copy(channelIdHex = "33".repeat(8)))
                assertEquals(list, ManifestCodec.decode(ManifestCodec.encode(list), allowAnchors = true))
            }
            val resolved = ManifestReconciler.resolveRemoteManifest(
                listOf(bucketed), listOf(ChannelBucketUuids(id, listOf("record"))),
            )
            assertEquals(routes, resolved.single().anchors)
        }
    }

    @Test
    fun rejectBadCountsDuplicateTagsAndTruncation() {
        val bytes = ManifestCodec.encode(listOf(foreign.copy(anchors = listOf(AnchorGradient(3, 1, 120)))))
        for (count in listOf(0, 2, 5, 255)) {
            val bad = bytes.copyOf().apply { this[13] = count.toByte() }
            assertThrows(IllegalArgumentException::class.java) { ManifestCodec.decode(bad, true) }
        }
        assertThrows(IllegalArgumentException::class.java) { ManifestCodec.decode(bytes.copyOf(20), true) }
        assertThrows(IllegalArgumentException::class.java) {
            foreign.copy(anchors = List(2) { AnchorGradient(2, 1, 120) })
        }
    }

    @Test
    fun transitiveRoutesAgeIndependentlyAndStopAtSeven() {
        val table = EncounterTable(perAnchor = true)
        table.recordRemoteManifest(listOf(direct), emptySet(), 0)
        val relay = foreign.copy(anchors = listOf(AnchorGradient(5, 6, 100), AnchorGradient(6, 7, 100)))
        table.recordRemoteManifest(listOf(relay), emptySet(), EncounterTable.HALF_LIFE_MS)
        val routes = table.gradientsSnapshot(EncounterTable.HALF_LIFE_MS).getValue(id).anchors
        assertEquals(2, routes.size)
        assertEquals(96, routes.single { it.minHops == 1 }.score)
        assertEquals(AnchorGradient(5, 7, 50), routes.single { it.tag == 5 })
        assertEquals(1, table.gradientFor(id, 5 * EncounterTable.HALF_LIFE_MS)!!.anchors.size)
        assertNull(table.gradientFor(id, 6 * EncounterTable.HALF_LIFE_MS))
    }

    @Test
    fun fifthAnchorEvictsWeakestAndSubscriptionClearsRoutes() {
        val table = EncounterTable(perAnchor = true)
        for (tag in 1..5) {
            val channel = foreign.copy(anchors = listOf(AnchorGradient(tag, 1, tag * 40)))
            table.recordRemoteManifest(listOf(channel), emptySet(), 0)
        }
        val routes = table.gradientFor(id, 0)!!.anchors
        assertEquals(setOf(2, 3, 4, 5), routes.map { it.tag }.toSet())
        table.recordRemoteManifest(listOf(direct), setOf(id), 0)
        assertEquals(0, table.size(0))
    }

    @Test
    fun closerToPitCountsEvenWhenNearestSubscriberIsFartherAway() {
        fun channel(stands: Int, pit: Int) = foreign.copy(
            minHopsToSubscriber = minOf(stands, pit),
            anchors = listOf(AnchorGradient(1, stands, 100), AnchorGradient(2, pit, 80)),
        )
        val holder = channel(1, 5)
        val receiver = channel(3, 4)
        fun session(a: ChannelManifest, b: ChannelManifest) =
            FocusSession(FocusMode.STRICT, FocusHistory(), "peer", listOf(a), listOf(b))
        assertTrue(session(receiver, holder).pullProgress(holder))
        assertTrue(session(holder, receiver).allow(RecordKey(id, "record"), 3))
        assertFalse(session(holder, channel(3, 5)).allow(RecordKey(id, "record"), 3))
    }
}
