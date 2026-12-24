package org.frc2713.hawknet.engine

import org.frc2713.hawknet.RelayBufferConfig
import org.frc2713.hawknet.protocol.AnchorGradient
import org.frc2713.hawknet.protocol.ChannelBucketRequest
import org.frc2713.hawknet.protocol.ChannelBucketUuids
import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol

internal data class LocalManifestSnapshot(
    val manifest: List<ChannelManifest>,
    val uuidsByChannel: Map<String, List<String>>,
) {
    fun uuidsForBucketRequests(requests: List<ChannelBucketRequest>): List<ChannelBucketUuids> {
        val seenChannels = HashSet<String>(requests.size)
        val result = ArrayList<ChannelBucketUuids>(requests.size)
        for (req in requests) {
            if (!seenChannels.add(req.channelIdHex)) continue
            val channelUuids = uuidsByChannel[req.channelIdHex].orEmpty()
            val matching = if (req.bucketBitmask == HawkNetProtocol.ALL_BUCKETS_MASK) {
                channelUuids
            } else {
                channelUuids.filter { uuid ->
                    val bucket = HawkNetProtocol.bucketForUuid(uuid)
                    ((req.bucketBitmask ushr bucket) and 1) != 0
                }
            }
            result.add(
                ChannelBucketUuids(
                    channelIdHex = req.channelIdHex,
                    uuids = matching,
                ),
            )
        }
        return result
    }
}

internal object ManifestReconciler {

    fun isForeignExpired(
        createdAtMs: Long,
        receivedAtMs: Long,
        ttlSec: Int,
        nowMs: Long,
        config: RelayBufferConfig,
    ): Boolean {
        val effectiveTtlSec = minOf(ttlSec, config.foreignTtlSec)
        if (effectiveTtlSec <= 0) return true
        val effectiveTtlMs = effectiveTtlSec.toLong() * 1_000L
        val maxHoldMs = config.foreignTtlSec.toLong() * 1_000L
        return (nowMs - createdAtMs) >= effectiveTtlMs || (nowMs - receivedAtMs) >= maxHoldMs
    }

    /** True when an Envelope at [hopCount] may not travel further under min(Envelope, local) maxHops. */
    fun isHopLimitReached(hopCount: Int, envelopeMaxHops: Int, config: RelayBufferConfig): Boolean =
        hopCount >= minOf(envelopeMaxHops, config.maxHops)

    fun isForwardable(
        envelope: StoredEnvelope,
        nowMs: Long,
        config: RelayBufferConfig,
    ): Boolean {
        if (isHopLimitReached(envelope.hopCount, envelope.maxHops, config)) return false
        if (envelope.isRelayBuffer && isForeignExpired(
                createdAtMs = envelope.createdAtMs,
                receivedAtMs = envelope.receivedAtMs,
                ttlSec = envelope.ttlSec,
                nowMs = nowMs,
                config = config,
            )
        ) {
            return false
        }
        return true
    }

    /**
     * Member Sync (#79): true when a Record the sender holds as a subscriber goes to a remote Peer whose
     * Manifest shows it subscribed to the same Channel, and [RoutingOptions.memberSyncIgnoresHopLimit] is on.
     * Such a hop delivers to a destination, so neither the hop limit nor Focus rules apply.
     */
    fun isMemberSyncServe(
        senderSubscribed: Boolean,
        remoteChannel: ChannelManifest?,
        routing: RoutingOptions,
    ): Boolean = routing.memberSyncIgnoresHopLimit && senderSubscribed && remoteChannel?.isSubscribed == true

    /**
     * True when a receiver must check the hop limit on an incoming Envelope. With
     * [RoutingOptions.memberSyncIgnoresHopLimit] on, a Peer subscribed to the Envelope's Channel skips it.
     */
    fun checksHopLimitOnReceipt(receiverSubscribed: Boolean, routing: RoutingOptions): Boolean =
        !(routing.memberSyncIgnoresHopLimit && receiverSubscribed)

    /**
     * The hop count a Record goes out with. With [RoutingOptions.subscriberHopReset] on, a subscriber sends its
     * Channel's Records with at most the reset value (#80); everything else goes out at its stored hop count.
     */
    fun sendHopCount(storedHopCount: Int, senderSubscribed: Boolean, routing: RoutingOptions): Int {
        val reset = routing.subscriberHopReset
        return if (senderSubscribed && reset != null) minOf(storedHopCount, reset) else storedHopCount
    }

    /**
     * [sendHopCount] for a Peer whose first local advertisement was at [firstSeenMs]. With
     * [RoutingOptions.contactHopReset] on, meeting a Peer after the Record arrived restarts Focus, so hops used in
     * one crowd do not strand the Record in the next. Both timestamps come from the sender's clock.
     */
    fun contactHopCount(
        storedHopCount: Int,
        senderSubscribed: Boolean,
        receivedAtMs: Long,
        firstSeenMs: Long?,
        routing: RoutingOptions,
    ): Int {
        val hops = sendHopCount(storedHopCount, senderSubscribed, routing)
        val newContact = routing.contactHopReset && firstSeenMs != null && firstSeenMs > receivedAtMs
        return if (newContact) minOf(hops, HawkNetProtocol.SPRAY_MAX_HOPS + 1) else hops
    }

    /** With [RoutingOptions.skipLastHop] on, true when a non-subscriber would have to discard the Record on arrival. */
    fun isWastedLastHop(sendHopCount: Int, envelopeMaxHops: Int, remoteChannel: ChannelManifest?, routing: RoutingOptions): Boolean =
        routing.skipLastHop && remoteChannel?.isSubscribed != true && sendHopCount + 1 >= envelopeMaxHops

    /** [envelope] as it goes out on the wire: its hop count after [contactHopCount]. */
    fun forSending(envelope: StoredEnvelope, routing: RoutingOptions, firstSeenMs: Long? = null): StoredEnvelope {
        val hops = contactHopCount(envelope.hopCount, !envelope.isRelayBuffer, envelope.receivedAtMs, firstSeenMs, routing)
        return if (hops == envelope.hopCount) envelope else envelope.copy(hopCount = hops)
    }

    fun isForwardableToRemote(
        stored: StoredEnvelope,
        remoteManifest: List<ChannelManifest>?,
        nowMs: Long,
        config: RelayBufferConfig,
        routing: RoutingOptions = RoutingOptions(),
        firstSeenMs: Long? = null,
    ): Boolean {
        val remoteChannel = remoteManifest?.firstOrNull { it.channelIdHex == stored.channelIdHex }
        if (isMemberSyncServe(!stored.isRelayBuffer, remoteChannel, routing)) return true
        val envelope = forSending(stored, routing, firstSeenMs)
        if (!isForwardable(envelope, nowMs, config)) return false
        if (remoteManifest != null && isWastedLastHop(envelope.hopCount, envelope.maxHops, remoteChannel, routing)) return false
        if (routing.copyTickets || envelope.hopCount <= HawkNetProtocol.SPRAY_MAX_HOPS) return true
        if (remoteManifest == null) return true
        if (remoteChannel == null) return false
        return remoteChannel.isSubscribed ||
            remoteChannel.encounterScore > 0 ||
            remoteChannel.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS
    }

    /**
     * Builds per-Channel Manifests tagged with Subscribed vs. Relaying status, 2-byte PRoPHET gradient,
     * and inline vs. bucketed mode, alongside the newest-first UUID snapshot per Channel for answering
     * Round 2 bucket requests.
     */
    fun buildLocalManifestSnapshot(
        subscribedChannelIds: Set<String>,
        envelopes: List<StoredEnvelope>,
        nowMs: Long,
        config: RelayBufferConfig,
        inlineThreshold: Int = HawkNetProtocol.MANIFEST_INLINE_THRESHOLD,
        foreignGradients: Map<String, ChannelGradient> = emptyMap(),
        anchorOwner: ((String) -> String)? = null,
    ): LocalManifestSnapshot {
        val grouped = HashMap<String, MutableList<StoredEnvelope>>()
        for (env in envelopes) {
            val isSubscribed = env.channelIdHex in subscribedChannelIds
            if (!isSubscribed) {
                if (!isForwardable(env, nowMs, config)) continue
            }
            grouped.getOrPut(env.channelIdHex) { ArrayList() }.add(env)
        }

        val maxForeignCreatedAtMs = nowMs + RelayBufferManager.MAX_FUTURE_CLOCK_SKEW_MS
        val newestFirst = compareByDescending<StoredEnvelope> { it.createdAtMs }
            .thenByDescending { it.receivedAtMs }
            .thenBy { it.uuid }
        val foreignNewestFirst = compareByDescending<StoredEnvelope> {
            minOf(it.createdAtMs, maxForeignCreatedAtMs)
        }
            .thenByDescending { it.receivedAtMs }
            .thenBy { it.uuid }

        val uuidsByChannel = HashMap<String, List<String>>()

        val subscribedManifests = subscribedChannelIds.sorted().map { channelId ->
            val uuids = grouped[channelId]?.sortedWith(newestFirst)?.map { it.uuid }.orEmpty()
            uuidsByChannel[channelId] = uuids
            ChannelManifest.fromUuids(
                channelIdHex = channelId,
                isSubscribed = true,
                uuids = uuids,
                inlineThreshold = inlineThreshold,
                minHopsToSubscriber = 0,
                encounterScore = HawkNetProtocol.MAX_ENCOUNTER_SCORE,
            )
        }

        val foreignChannelIds = HashSet<String>()
        for (channelId in grouped.keys) {
            if (channelId !in subscribedChannelIds) foreignChannelIds.add(channelId)
        }
        for ((channelId, gradient) in foreignGradients) {
            if (channelId !in subscribedChannelIds && gradient.encounterScore >= EncounterTable.MANIFEST_INCLUSION_THRESHOLD) {
                foreignChannelIds.add(channelId)
            }
        }

        val relayingManifests = foreignChannelIds
            .sorted()
            .mapNotNull { channelId ->
                val uuids = grouped[channelId]?.sortedWith(foreignNewestFirst)?.map { it.uuid }.orEmpty()
                val gradient = foreignGradients[channelId]
                val hasEncounterEntry = gradient != null &&
                    gradient.encounterScore >= EncounterTable.MANIFEST_INCLUSION_THRESHOLD
                if (uuids.isEmpty() && !hasEncounterEntry) {
                    null
                } else {
                    if (uuids.isNotEmpty()) {
                        uuidsByChannel[channelId] = uuids
                    }
                    ChannelManifest.fromUuids(
                        channelIdHex = channelId,
                        isSubscribed = false,
                        uuids = uuids,
                        inlineThreshold = inlineThreshold,
                        minHopsToSubscriber = gradient?.minHopsToSubscriber ?: HawkNetProtocol.UNKNOWN_HOPS,
                        encounterScore = gradient?.encounterScore ?: 0,
                    )
                }
            }

        return LocalManifestSnapshot(
            manifest = if (anchorOwner == null) subscribedManifests + relayingManifests else {
                (subscribedManifests + relayingManifests).map { channel ->
                    channel.withAnchors(anchorOwner, foreignGradients[channel.channelIdHex])
                }
            },
            uuidsByChannel = uuidsByChannel,
        )
    }

    fun buildLocalManifest(
        subscribedChannelIds: Set<String>,
        envelopes: List<StoredEnvelope>,
        nowMs: Long,
        config: RelayBufferConfig,
    ): List<ChannelManifest> = buildLocalManifestSnapshot(
        subscribedChannelIds = subscribedChannelIds,
        envelopes = envelopes,
        nowMs = nowMs,
        config = config,
    ).manifest

    /**
     * Computes Round 2 bucket requests for any remote bucketed Channel whose [ChannelManifest.channelDigestHex]
     * differs from the local Channel. Returns an empty list when Round 2 can be skipped completely.
     */
    fun computeBucketRequests(
        localSnapshot: LocalManifestSnapshot,
        remoteManifest: List<ChannelManifest>,
    ): List<ChannelBucketRequest> {
        val localByChannel = localSnapshot.manifest.associateBy { it.channelIdHex }
        val requests = ArrayList<ChannelBucketRequest>()
        for (remote in remoteManifest) {
            if (!remote.isBucketed) continue
            val local = localByChannel[remote.channelIdHex]
            if (local != null && local.channelDigestHex == remote.channelDigestHex) {
                continue
            }
            val localUuids = localSnapshot.uuidsByChannel[remote.channelIdHex]
            val mask = if (local == null || localUuids.isNullOrEmpty()) {
                HawkNetProtocol.ALL_BUCKETS_MASK
            } else {
                val localBuckets = if (local.isBucketed) {
                    local.bucketHashes
                } else {
                    HawkNetProtocol.computeBucketHashes(localUuids)
                }
                var m = 0
                for (i in 0 until HawkNetProtocol.MANIFEST_BUCKET_COUNT) {
                    if (localBuckets[i] != remote.bucketHashes[i]) {
                        m = m or (1 shl i)
                    }
                }
                if (m == 0) HawkNetProtocol.ALL_BUCKETS_MASK else m
            }
            requests.add(ChannelBucketRequest(remote.channelIdHex, mask))
        }
        return requests
    }

    /**
     * Merges Round 2 bucket UUID responses into the Round 1 remote Manifest so [computeWantedUuids]
     * can run its standard Subscribed-first reconciliation across inline and resolved bucketed Channels.
     */
    fun resolveRemoteManifest(
        remoteManifest: List<ChannelManifest>,
        bucketUuids: List<ChannelBucketUuids>,
    ): List<ChannelManifest> {
        if (bucketUuids.isEmpty()) return remoteManifest
        val byChannel = bucketUuids.associateBy { it.channelIdHex }
        return remoteManifest.map { ch ->
            val resolved = byChannel[ch.channelIdHex]
            if (resolved != null) {
                ChannelManifest(
                    channelIdHex = ch.channelIdHex,
                    isSubscribed = ch.isSubscribed,
                    channelDigestHex = ch.channelDigestHex,
                    anchors = ch.anchors,
                    uuids = resolved.uuids,
                    minHopsToSubscriber = ch.minHopsToSubscriber,
                    encounterScore = ch.encounterScore,
                )
            } else {
                ch
            }
        }
    }

    /**
     * Computes the ordered list of missing Record UUIDs to request from a remote Peer:
     * 1. Mutually Subscribed Channels (uncapped, newest-first)
     * 2. Locally Subscribed Channels that the remote Peer is Relaying (uncapped, newest-first)
     * 3. Foreign Channels for our Relay Buffer, ranked by descending local PRoPHET `encounterScore`
     *    (round-robin newest-first within the same score tier), capped at [maxForeignPullPerSession].
     */
    fun computeWantedUuids(
        localSubscribedChannelIds: Set<String>,
        localKnownSubscribedKeys: Set<RecordKey>,
        localKnownAllKeys: Set<RecordKey>,
        remoteManifest: List<ChannelManifest>,
        maxForeignPullPerSession: Int,
        foreignEncounterScores: Map<String, Int> = emptyMap(),
        focus: FocusSession? = null,
    ): List<String> {
        val wanted = ArrayList<String>()
        val seen = HashSet<String>()

        fun addSubscribedUnique(channelIdHex: String, uuid: String) {
            if (RecordKey(channelIdHex, uuid) !in localKnownSubscribedKeys && seen.add(uuid)) {
                wanted.add(uuid)
            }
        }

        // Tier 1: Mutually Subscribed Channels
        for (ch in remoteManifest) {
            if (ch.channelIdHex in localSubscribedChannelIds && ch.isSubscribed) {
                for (uuid in ch.uuids) addSubscribedUnique(ch.channelIdHex, uuid)
            }
        }

        // Tier 2: Locally Subscribed Channels relayed by remote Peer
        for (ch in remoteManifest) {
            if (ch.channelIdHex in localSubscribedChannelIds && !ch.isSubscribed) {
                for (uuid in ch.uuids) addSubscribedUnique(ch.channelIdHex, uuid)
            }
        }

        // Tier 3: Foreign Channels (capped at maxForeignPullPerSession, ranked by descending encounterScore,
        // round-robin newest-first within each score tier)
        if (maxForeignPullPerSession > 0) {
            val foreignByScore = remoteManifest
                .asSequence()
                .filter { it.channelIdHex !in localSubscribedChannelIds }
                .mapNotNull { ch ->
                    val queue = ArrayDeque(
                        ch.uuids.filter { RecordKey(ch.channelIdHex, it) !in localKnownAllKeys && it !in seen },
                    )
                    if (queue.isEmpty()) {
                        null
                    } else {
                        val score = foreignEncounterScores[ch.channelIdHex] ?: 0
                        // Keep score tiers disjoint so even the weakest progress wins before the pull cap.
                        val bonus = if (focus?.pullProgress(ch) == true) HawkNetProtocol.MAX_ENCOUNTER_SCORE + 1 else 0
                        (score + bonus) to queue
                    }
                }
                .groupBy({ it.first }, { it.second })

            val sortedScores = foreignByScore.keys.sortedDescending()
            var pulledForeign = 0
            for (score in sortedScores) {
                val tierQueues = foreignByScore[score].orEmpty()
                while (pulledForeign < maxForeignPullPerSession) {
                    var progressed = false
                    for (queue in tierQueues) {
                        while (queue.isNotEmpty()) {
                            val candidate = queue.removeFirst()
                            if (seen.add(candidate)) {
                                wanted.add(candidate)
                                pulledForeign++
                                progressed = true
                                break
                            }
                        }
                        if (pulledForeign >= maxForeignPullPerSession) break
                    }
                    if (!progressed) break
                }
                if (pulledForeign >= maxForeignPullPerSession) break
            }
        }

        return wanted
    }
}

internal fun ChannelManifest.withAnchors(owner: (String) -> String, gradient: ChannelGradient?): ChannelManifest =
    copy(anchors = if (isSubscribed) listOf(AnchorGradient.subscriber(owner(channelIdHex), channelIdHex)) else gradient?.anchors.orEmpty())
