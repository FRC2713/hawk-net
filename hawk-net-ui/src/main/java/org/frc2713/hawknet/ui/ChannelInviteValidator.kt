package org.frc2713.hawknet.ui

import java.net.URI
import java.net.URLDecoder
import java.util.Base64

/**
 * Result of validating a `hawknet://v1/channel?...` Channel Invite URI.
 */
sealed interface ChannelInviteValidationResult {
    data class Valid(
        val uri: String,
        val channelName: String?,
    ) : ChannelInviteValidationResult

    data class Invalid(
        val reason: String,
    ) : ChannelInviteValidationResult
}

/**
 * Validates and extracts display metadata from `hawknet://v1/channel?k=<base64url-32B-key>&name=<optional-label>`
 * Channel Invite URIs without exposing raw symmetric key bytes to UI code.
 */
object ChannelInviteValidator {
    const val SCHEME = "hawknet"
    const val VERSION_HOST = "v1"
    const val CHANNEL_PATH = "/channel"
    private const val CHANNEL_KEY_BYTES = 32

    fun validate(rawUri: String): ChannelInviteValidationResult {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) {
            return ChannelInviteValidationResult.Invalid("Channel Invite URI is empty")
        }

        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return ChannelInviteValidationResult.Invalid("Malformed URI syntax")
        }

        if (uri.scheme != SCHEME) {
            return ChannelInviteValidationResult.Invalid("Expected '$SCHEME://' Channel Invite URI")
        }
        if (uri.host != VERSION_HOST) {
            return ChannelInviteValidationResult.Invalid("Unsupported protocol version '${uri.host ?: ""}'")
        }
        if (uri.path != CHANNEL_PATH) {
            return ChannelInviteValidationResult.Invalid("Expected '$CHANNEL_PATH' path")
        }

        val rawQuery = uri.rawQuery
        if (rawQuery.isNullOrBlank()) {
            return ChannelInviteValidationResult.Invalid("Missing Channel key parameter")
        }

        val params = LinkedHashMap<String, String>()
        for (pair in rawQuery.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                params[pair.substring(0, idx)] = pair.substring(idx + 1)
            }
        }

        val rawKey = params["k"]
        if (rawKey.isNullOrBlank()) {
            return ChannelInviteValidationResult.Invalid("Missing 'k' key parameter")
        }

        val keyBytes = try {
            Base64.getUrlDecoder().decode(rawKey)
        } catch (_: Exception) {
            return ChannelInviteValidationResult.Invalid("Invalid base64url Channel key")
        }

        if (keyBytes.size != CHANNEL_KEY_BYTES) {
            return ChannelInviteValidationResult.Invalid("Channel key must be 32 bytes")
        }

        val name = try {
            params["name"]
                ?.takeIf { it.isNotBlank() }
                ?.let { URLDecoder.decode(it, Charsets.UTF_8.name()) }
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            return ChannelInviteValidationResult.Invalid("Invalid URL encoding in channel name")
        }

        return ChannelInviteValidationResult.Valid(
            uri = trimmed,
            channelName = name,
        )
    }

    fun isValid(rawUri: String): Boolean = validate(rawUri) is ChannelInviteValidationResult.Valid
}
