package org.frc2713.hawknet.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException

class HawkNetCryptoTest {

    @Test
    fun generates256BitKeysAndDeterministicOpaque8ByteChannelIds() {
        val key1 = HawkNetCrypto.generateChannelKey()
        val key2 = HawkNetCrypto.generateChannelKey()
        assertEquals(32, key1.size)
        assertEquals(32, key2.size)
        assertNotEquals(HawkNetProtocol.toHex(key1), HawkNetProtocol.toHex(key2))

        val id1a = HawkNetCrypto.deriveChannelId(key1)
        val id1b = HawkNetCrypto.deriveChannelId(key1)
        val id2 = HawkNetCrypto.deriveChannelId(key2)
        assertEquals(8, id1a.size)
        assertArrayEquals(id1a, id1b)
        assertNotEquals(HawkNetProtocol.toHex(id1a), HawkNetProtocol.toHex(id2))
    }

    @Test
    fun passphraseKeyDerivationIsDeterministicAndSeparatesDistinctPassphrases() {
        val keyA1 = HawkNetCrypto.deriveKeyFromPassphrase("red-hawks-2713")
        val keyA2 = HawkNetCrypto.deriveKeyFromPassphrase("red-hawks-2713")
        val keyB = HawkNetCrypto.deriveKeyFromPassphrase("other-team-9999")

        assertEquals(32, keyA1.size)
        assertArrayEquals(keyA1, keyA2)
        assertNotEquals(HawkNetProtocol.toHex(keyA1), HawkNetProtocol.toHex(keyB))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankPassphraseIsRejected() {
        HawkNetCrypto.deriveKeyFromPassphrase("   ")
    }

    @Test
    fun channelInviteUriRoundTripsWithAndWithoutLabel() {
        val key = HawkNetCrypto.generateChannelKey()

        val uriWithName = ChannelInvite.encodeUri(key, "Team 2713 Scouting & Pits")
        assertTrue(uriWithName.startsWith("hawknet://v1/channel?k="))
        val parsedWithName = ChannelInvite.parseUri(uriWithName)
        assertArrayEquals(key, parsedWithName.keyBytes)
        assertEquals("Team 2713 Scouting & Pits", parsedWithName.name)

        val uriWithoutName = ChannelInvite.encodeUri(key, null)
        assertTrue(uriWithoutName.startsWith("hawknet://v1/channel?k="))
        assertTrue(!uriWithoutName.contains("name="))
        val parsedWithoutName = ChannelInvite.parseUri(uriWithoutName)
        assertArrayEquals(key, parsedWithoutName.keyBytes)
        assertNull(parsedWithoutName.name)
    }

    @Test
    fun malformedChannelInviteUrisAreRejected() {
        val badUris = listOf(
            "https://v1/channel?k=AAAA",
            "hawknet://v2/channel?k=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "hawknet://v1/other?k=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "hawknet://v1/channel",
            "hawknet://v1/channel?k=not-32-bytes",
            "hawknet://v1/channel?k=!!!invalid-base64!!!",
        )
        for (bad in badUris) {
            val failed = runCatching { ChannelInvite.parseUri(bad) }.isFailure
            assertTrue("Expected failure for URI: $bad", failed)
        }
    }

    @Test
    fun encryptDecryptRoundTripAndAllowsHopCountIncrement() {
        val key = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelId(key)
        val plaintext = RecordPlaintext(
            recordType = "match_report",
            originPeerId = "a1b2c3d4",
            jsonPayload = """{"match":42,"team":2713,"auto":18}""",
        )

        val envelope = HawkNetCrypto.sealEnvelope(
            keyBytes = key,
            uuid = "11111111-2222-3333-4444-555555555555",
            channelId = channelId,
            createdAtMs = 1764730000000L,
            ttlSec = HawkNetProtocol.DEFAULT_TTL_SEC,
            maxHops = HawkNetProtocol.DEFAULT_MAX_HOPS,
            plaintext = plaintext,
        )

        assertEquals(HawkNetProtocol.PROTOCOL_VERSION, envelope.protocolVersion)
        assertEquals(0, envelope.hopCount)
        assertArrayEquals(channelId, envelope.channelId)
        // Ciphertext must not contain plaintext recordType or payload in cleartext
        val wireStr = String(envelope.payloadBytes, Charsets.ISO_8859_1)
        assertTrue(!wireStr.contains("match_report"))
        assertTrue(!wireStr.contains("2713"))

        // Decrypt directly
        val opened = HawkNetCrypto.openEnvelope(key, envelope)
        assertEquals(plaintext, opened)

        // Increment hopCount (relaying across Peers) must still decrypt cleanly
        val relayed = envelope.copy(hopCount = envelope.hopCount + 3)
        assertEquals(plaintext, HawkNetCrypto.openEnvelope(key, relayed))
    }

    @Test
    fun aeadRejectsTamperedCiphertextWrongKeyAndTamperedEnvelopeAadFields() {
        val key = HawkNetCrypto.generateChannelKey()
        val otherKey = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelId(key)
        val otherChannelId = HawkNetCrypto.deriveChannelId(otherKey)

        val envelope = HawkNetCrypto.sealEnvelope(
            keyBytes = key,
            uuid = "11111111-2222-3333-4444-555555555555",
            channelId = channelId,
            createdAtMs = 1764730000000L,
            ttlSec = 7200,
            maxHops = 8,
            plaintext = RecordPlaintext("match_report", "a1b2c3d4", """{"score":100}"""),
        )

        // Wrong key
        assertAeadFailure { HawkNetCrypto.openEnvelope(otherKey, envelope) }

        // Tampered ciphertext byte
        val badCiphertext = envelope.payloadBytes.copyOf()
        badCiphertext[badCiphertext.lastIndex] = (badCiphertext[badCiphertext.lastIndex].toInt() xor 0xFF).toByte()
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(payloadBytes = badCiphertext)) }

        // Tampered immutable AAD fields
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(uuid = "99999999-2222-3333-4444-555555555555")) }
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(channelId = otherChannelId)) }
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(createdAtMs = envelope.createdAtMs + 1)) }
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(ttlSec = envelope.ttlSec + 60)) }
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(maxHops = envelope.maxHops + 1)) }
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(flags = 1)) }
        assertAeadFailure { HawkNetCrypto.openEnvelope(key, envelope.copy(protocolVersion = 2)) }
    }

    private fun assertAeadFailure(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected AEADBadTagException")
        } catch (_: AEADBadTagException) {
            // expected
        }
    }
}
