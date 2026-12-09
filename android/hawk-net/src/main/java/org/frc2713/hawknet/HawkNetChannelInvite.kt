package org.frc2713.hawknet

import org.frc2713.hawknet.protocol.ChannelInvite

/**
 * Validated, key-redacted metadata extracted from a `hawknet://v1/channel?...` Channel Invite URI.
 */
data class HawkNetChannelInviteMetadata(
    val uri: String,
    val channelName: String?,
) {
    override fun toString(): String =
        "HawkNetChannelInviteMetadata(uri=<redacted>, channelName=$channelName)"
}

/**
 * Public validation helper for `hawknet://v1/channel?...` Channel Invite URIs.
 *
 * Delegates directly to HawkNet's canonical protocol parser without exposing raw symmetric
 * Channel key bytes to UI or host-app validation code.
 */
object HawkNetChannelInvite {
    const val SCHEME: String = ChannelInvite.SCHEME
    const val VERSION_HOST: String = ChannelInvite.VERSION_HOST
    const val CHANNEL_PATH: String = ChannelInvite.CHANNEL_PATH

    /**
     * Validates [rawUri] as a `hawknet://v1/channel?...` Channel Invite URI and returns its
     * normalized URI and optional Channel label.
     *
     * @throws IllegalArgumentException if [rawUri] is malformed or fails key/version validation.
     */
    fun parseMetadata(rawUri: String): HawkNetChannelInviteMetadata {
        val trimmed = rawUri.trim()
        val parsed = ChannelInvite.parseUri(trimmed)
        return HawkNetChannelInviteMetadata(
            uri = trimmed,
            channelName = parsed.name,
        )
    }

    /** Returns `true` if [rawUri] is a valid `hawknet://v1/channel?...` Channel Invite URI. */
    fun isValid(rawUri: String): Boolean = runCatching { parseMetadata(rawUri) }.isSuccess
}
