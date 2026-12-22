package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayWillingness
import org.frc2713.hawknet.protocol.AnchorGradient
import org.frc2713.hawknet.protocol.ChannelManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SharedAnchorTest {
    private val channel = "11".repeat(8)
    private val other = "22".repeat(8)
    private val member = ChannelManifest.fromUuids(channel, true, emptyList())

    private fun PeerTracker.observe(id: String, time: Long, channels: Set<String> = setOf(channel)) {
        onAdvertisement(id, "addr-$id", -55, "remote", RelayWillingness.NORMAL, "local", time)
        recordRemoteSubscriptions(id, "addr-$id", channels)
    }

    private fun PeerTracker.advertised() = member.withAnchors(::anchorOwner, null).anchors!!.single()

    @Test
    fun membersAgreeRegardlessOfArrivalOrderAndReelectWhenOwnerLeaves() {
        val ids = listOf("00000003", "00000002", "00000004")
        val group = ids.associateWith { PeerTracker(it) }
        for ((id, tracker) in group) {
            val others = if (id == ids.first()) ids.reversed() else ids
            others.filterNot { it == id }.forEach { tracker.observe(it, 100) }
        }
        fun checkOwner(owner: String) {
            assertEquals(setOf(AnchorGradient.subscriber(owner, channel)), group.values.map { it.advertised() }.toSet())
        }
        checkOwner("00000002")
        val newcomer = "00000001"
        group.values.forEach { it.observe(newcomer, 101) }
        checkOwner(newcomer)
        val joined = PeerTracker(newcomer)
        ids.forEach { joined.observe(it, 101) }
        assertEquals(group.values.first().advertised(), joined.advertised())

        group.forEach { (id, tracker) ->
            ids.filterNot { it == id }.forEach { tracker.observe(it, 200) }
            tracker.pruneStale(150)
        }
        checkOwner("00000002")
    }

    @Test
    fun unsubscribingChangesOnlyTheAffectedChannelAndRelaysNeverVote() {
        val tracker = PeerTracker("00000003")
        tracker.observe("00000001", 100, emptySet())
        tracker.observe("00000002", 100, setOf(channel, other))
        assertEquals("00000002", tracker.anchorOwner(channel))
        tracker.recordRemoteSubscriptions("00000002", "addr-00000002", setOf(other))
        assertEquals("00000003", tracker.anchorOwner(channel))
        assertEquals("00000002", tracker.anchorOwner(other))
    }

    @Test
    fun anIncomingManifestBeforeTheAdvertisementStillParticipates() {
        val tracker = PeerTracker("00000002")
        tracker.recordRemoteSubscriptions(null, "incoming", setOf(channel))
        assertEquals("00000002", tracker.anchorOwner(channel))
        tracker.onAdvertisement("00000001", "incoming", -55, "remote", RelayWillingness.NORMAL, "local", 100)
        assertEquals("00000001", tracker.anchorOwner(channel))
    }

    @Test
    fun sharedOwnerDoesNotLeakIntoTheOriginalModes() {
        val tracker = PeerTracker("00000002")
        tracker.observe("00000001", 100)
        assertNull(tracker.anchorResolver(RoutingOptions()))
        assertEquals("00000002", tracker.anchorResolver(RoutingOptions(anchors = true))!!(channel))
        assertEquals("00000001", tracker.anchorResolver(RoutingOptions.parse("anchors,shared-anchors"))!!(channel))
    }

    @Test
    fun sharingRequiresExplicitOptInAndPerAnchorRouting() {
        assertFalse(RoutingOptions().sharedAnchors)
        assertFalse(RoutingOptions.parse("anchors").sharedAnchors)
        assertThrows(IllegalArgumentException::class.java) { RoutingOptions.parse("shared-anchors") }
        val enabled = RoutingOptions.parse("shared-anchors,anchors")
        assertEquals("anchors,shared-anchors", enabled.flagNames())
        assertEquals(enabled, RoutingOptions.parse(enabled.flagNames()))
    }
}
