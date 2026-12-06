package org.frc2713.hawknet.data

import android.content.Context
import org.frc2713.hawknet.engine.PeerIdentity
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
            peerIdBytes = hexToBytes(stored)
        } else {
            val bytes = ByteArray(4)
            SecureRandom().nextBytes(bytes)
            peerIdBytes = bytes
            peerIdHex = bytes.joinToString("") { "%02x".format(it) }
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

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}
