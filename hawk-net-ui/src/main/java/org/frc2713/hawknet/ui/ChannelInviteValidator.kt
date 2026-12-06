package org.frc2713.hawknet.ui

import org.frc2713.hawknet.HawkNetChannelInvite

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
    const val SCHEME: String = HawkNetChannelInvite.SCHEME
    const val VERSION_HOST: String = HawkNetChannelInvite.VERSION_HOST
    const val CHANNEL_PATH: String = HawkNetChannelInvite.CHANNEL_PATH

    fun validate(rawUri: String): ChannelInviteValidationResult {
        return try {
            val metadata = HawkNetChannelInvite.parseMetadata(rawUri)
            ChannelInviteValidationResult.Valid(
                uri = metadata.uri,
                channelName = metadata.channelName,
            )
        } catch (e: IllegalArgumentException) {
            ChannelInviteValidationResult.Invalid(e.message ?: "Invalid Channel Invite URI")
        }
    }

    fun isValid(rawUri: String): Boolean = HawkNetChannelInvite.isValid(rawUri)
}
