package org.frc2713.hawknet.protocol

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

internal data class ParsedChannelInvite(
    val keyBytes: ByteArray,
    val name: String?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ParsedChannelInvite) return false
        return keyBytes.contentEquals(other.keyBytes) && name == other.name
    }

    override fun hashCode(): Int = 31 * keyBytes.contentHashCode() + (name?.hashCode() ?: 0)

    override fun toString(): String = "ParsedChannelInvite(keyBytes=<redacted>, name=$name)"
}

internal object ChannelInvite {
    const val SCHEME = "hawknet"
    const val VERSION_HOST = "v1"
    const val CHANNEL_PATH = "/channel"

    fun encodeUri(keyBytes: ByteArray, name: String? = null): String {
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must be ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes"
        }
        val encodedKey = Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes)
        val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }
        return if (cleanName != null) {
            val encodedName = URLEncoder.encode(cleanName, Charsets.UTF_8.name()).replace("+", "%20")
            "$SCHEME://$VERSION_HOST$CHANNEL_PATH?k=$encodedKey&name=$encodedName"
        } else {
            "$SCHEME://$VERSION_HOST$CHANNEL_PATH?k=$encodedKey"
        }
    }

    fun parseUri(uriString: String): ParsedChannelInvite {
        val trimmed = uriString.trim()
        require(trimmed.isNotEmpty()) { "Channel Invite URI is empty" }
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid Channel Invite URI")
        }
        require(uri.scheme == SCHEME) { "Expected scheme '$SCHEME', got '${uri.scheme}'" }
        require(uri.host == VERSION_HOST) { "Expected host '$VERSION_HOST', got '${uri.host}'" }
        require(uri.path == CHANNEL_PATH) { "Expected path '$CHANNEL_PATH', got '${uri.path}'" }

        val rawQuery = uri.rawQuery
        require(!rawQuery.isNullOrBlank()) { "Channel Invite URI missing query parameters" }

        val params = LinkedHashMap<String, String>()
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = pair.substring(0, idx)
                val v = pair.substring(idx + 1)
                params[k] = v
            }
        }

        val rawKey = params["k"]
        require(!rawKey.isNullOrBlank()) { "Channel Invite URI missing 'k' parameter" }
        val keyBytes = try {
            Base64.getUrlDecoder().decode(rawKey)
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid base64url key in Channel Invite URI", e)
        }
        require(keyBytes.size == HawkNetProtocol.CHANNEL_KEY_BYTES) {
            "Channel key must decode to ${HawkNetProtocol.CHANNEL_KEY_BYTES} bytes, got ${keyBytes.size}"
        }

        val name = params["name"]
            ?.takeIf { it.isNotBlank() }
            ?.let { URLDecoder.decode(it, Charsets.UTF_8.name()) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        return ParsedChannelInvite(keyBytes = keyBytes, name = name)
    }
}
