package org.frc2713.hawknet.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ChannelInviteValidationResultTest {

    private val validKeyBase64Url: String = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(ByteArray(32) { (it + 1).toByte() })

    @Test
    fun `validates well-formed Channel Invite URI with name and trims whitespace`() {
        val uri = "  hawknet://v1/channel?k=$validKeyBase64Url&name=Team%202713%20Scouting  "

        val result = ChannelInviteValidationResult.of(uri)

        assertTrue(result is ChannelInviteValidationResult.Valid)
        val valid = result as ChannelInviteValidationResult.Valid
        assertEquals(uri.trim(), valid.uri)
        assertEquals("Team 2713 Scouting", valid.channelName)
    }

    @Test
    fun `validates well-formed Channel Invite URI without name`() {
        val uri = "hawknet://v1/channel?k=$validKeyBase64Url"

        val result = ChannelInviteValidationResult.of(uri)

        assertTrue(result is ChannelInviteValidationResult.Valid)
        val valid = result as ChannelInviteValidationResult.Valid
        assertEquals(uri, valid.uri)
        assertEquals(null, valid.channelName)
    }

    @Test
    fun `rejects wrong scheme, version host, path, or short key`() {
        val cases = listOf(
            "",
            "   ",
            "https://v1/channel?k=$validKeyBase64Url",
            "hawknet://v2/channel?k=$validKeyBase64Url",
            "hawknet://v1/room?k=$validKeyBase64Url",
            "hawknet://v1/channel",
            "hawknet://v1/channel?name=NoKey",
            "hawknet://v1/channel?k=not-32-bytes",
            "hawknet://v1/channel?k=!!!invalid-base64!!!",
        )

        for (badUri in cases) {
            val result = ChannelInviteValidationResult.of(badUri)
            assertTrue("Expected Invalid for '$badUri', got $result", result is ChannelInviteValidationResult.Invalid)
        }
    }

    @Test
    fun `valid toString and malformed URI invalid reason redact symmetric key`() {
        val valid = ChannelInviteValidationResult.of("hawknet://v1/channel?k=$validKeyBase64Url&name=Scouts")
            as ChannelInviteValidationResult.Valid
        assertTrue("Valid.toString() must not contain raw key", !valid.toString().contains(validKeyBase64Url))

        val malformed = ChannelInviteValidationResult.of("hawknet://v1/channel?k=$validKeyBase64Url&name=has space")
            as ChannelInviteValidationResult.Invalid
        assertTrue("Invalid.reason must not contain raw key", !malformed.reason.contains(validKeyBase64Url))
    }
}
