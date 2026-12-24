package org.frc2713.hawknet.engine

import org.frc2713.hawknet.protocol.ChannelManifest
import org.frc2713.hawknet.protocol.HawkNetProtocol

/**
 * Per-engine Spray budget (#84). Only a publish mints tickets. Missing state (including
 * after a restart) permits Focus but never mints more tickets. Debit before sending:
 * even if a link drops after delivery, the same tickets cannot be sent twice.
 */
internal class CopyTickets {
    private val balances = mutableMapOf<RecordKey, Int>()

    @Synchronized
    fun publish(key: RecordKey) {
        balances[key] = 4
    }

    @Synchronized
    fun received(key: RecordKey, share: Int) {
        if (share > 0) balances[key] = share else balances.remove(key)
    }

    @Synchronized
    fun retain(keys: Set<RecordKey>) {
        balances.keys.retainAll(keys)
    }

    /** Zero means directed delivery, null means skip. A subscriber's own distance zero
     * is not a route to another subscriber. Use the holder's pre-exchange gradients. */
    @Synchronized
    fun outgoing(key: RecordKey, local: ChannelGradient?, remote: ChannelManifest?): Int? {
        val share = preview(key, local, remote) ?: return null
        debit(key, share)
        return share
    }

    @Synchronized
    fun preview(key: RecordKey, local: ChannelGradient?, remote: ChannelManifest?): Int? {
        if (remote?.isSubscribed == true) return 0
        if (remote != null && remote.encounterScore > 0 && remote.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS) {
            return 0
        }
        if (local != null && local.encounterScore > 0 && local.minHopsToSubscriber < HawkNetProtocol.UNKNOWN_HOPS) {
            return null
        }
        val held = balances[key] ?: return null
        if (held <= 1) return null
        return held / 2
    }

    @Synchronized
    fun debit(key: RecordKey, share: Int) {
        if (share == 0) return
        val held = balances.getValue(key)
        check(share > 0 && share == held / 2)
        balances[key] = held - share
    }
}
