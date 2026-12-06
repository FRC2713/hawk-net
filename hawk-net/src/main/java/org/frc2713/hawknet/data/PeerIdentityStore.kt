package org.frc2713.hawknet.data

import android.content.Context
import org.frc2713.hawknet.engine.PeerIdentity
import org.frc2713.hawknet.protocol.HawkNetProtocol
import java.security.SecureRandom

internal class PeerIdentityStore(context: Context) {
    private val prefs = context.getSharedPreferences("hawk_net_peer_identity", Context.MODE_PRIVATE)

    val peerIdBytes: ByteArray
    val peerIdHex: String

    fun toPeerIdentity(): PeerIdentity = PeerIdentity(peerIdBytes, peerIdHex)

    init {
        val stored = prefs.getString(KEY_PEER_ID, null)
        if (stored != null && stored.length == 8 && stored.all { it in '0'..'9' || it in 'a'..'f' }) {
            peerIdHex = stored
            peerIdBytes = HawkNetProtocol.fromHex(stored)
        } else {
            val bytes = ByteArray(4)
            SecureRandom().nextBytes(bytes)
            peerIdBytes = bytes
            peerIdHex = HawkNetProtocol.toHex(bytes)
            prefs.edit().putString(KEY_PEER_ID, peerIdHex).apply()
        }
    }

    var displayLabel: String
        get() = prefs.getString(KEY_LABEL, null) ?: "Tab-${peerIdHex.take(4)}"
        set(value) {
            val trimmed = value.trim().ifEmpty { "Tab-${peerIdHex.take(4)}" }
            prefs.edit().putString(KEY_LABEL, trimmed).apply()
        }

    companion object {
        private const val KEY_PEER_ID = "peer_id_hex"
        private const val KEY_LABEL = "display_label"
    }
}
