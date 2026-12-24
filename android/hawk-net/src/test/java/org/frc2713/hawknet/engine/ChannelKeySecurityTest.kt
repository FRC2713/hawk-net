package org.frc2713.hawknet.engine

import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.data.AesGcmChannelKeyProtector
import org.frc2713.hawknet.data.ChannelDao
import org.frc2713.hawknet.data.ChannelEntity
import org.frc2713.hawknet.data.RoomMeshLocalStore
import org.frc2713.hawknet.protocol.HawkNetCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class ChannelKeySecurityTest {

    private fun testKek(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun aesGcmProtectorWrapsAndUnwrapsChannelKeyWithoutStoringPlaintext() {
        val kek = testKek()
        val protector = AesGcmChannelKeyProtector { kek }
        val rawKey = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelIdHex(rawKey)

        val wrapped = protector.wrap(channelId, rawKey)
        assertTrue("Wrapped key must carry wrapped envelope header", protector.isWrapped(wrapped))
        assertFalse("Wrapped bytes must not equal plaintext key", wrapped.contentEquals(rawKey))

        val unwrapped = protector.unwrap(channelId, wrapped)
        assertArrayEquals(rawKey, unwrapped)
    }

    @Test
    fun aesGcmProtectorRejectsTransplantedWrappedKeyForDifferentChannel() {
        val kek = testKek()
        val protector = AesGcmChannelKeyProtector { kek }
        val rawKey = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelIdHex(rawKey)

        val wrapped = protector.wrap(channelId, rawKey)
        try {
            protector.unwrap("ffffffffffffffff", wrapped)
            fail("Unwrapping under wrong channelIdHex AAD must fail")
        } catch (_: Exception) {
            // Expected AEADBadTagException
        }
    }

    @Test
    fun aesGcmProtectorTransparentlyUnwrapsLegacyPlaintextKey() {
        val kek = testKek()
        val protector = AesGcmChannelKeyProtector { kek }
        val rawKey = HawkNetCrypto.generateChannelKey()
        val channelId = HawkNetCrypto.deriveChannelIdHex(rawKey)

        assertFalse(protector.isWrapped(rawKey))
        val unwrapped = protector.unwrap(channelId, rawKey)
        assertArrayEquals(rawKey, unwrapped)
    }

    @Test
    fun leaveChannelRevokesHandleAndBlocksInviteUriExport() = runBlocking {
        val store = InMemoryMeshLocalStore()
        val transport = SimulatedMeshBus().registerPeer("00000001")
        val engine = MeshEngine(
            identity = PeerIdentity.fromHex("00000001"),
            store = store,
            transport = transport,
        )

        val channel = engine.createChannel(name = "Pit Scouts")
        assertTrue(channel.toInviteUri().startsWith("hawknet://v1/channel?k="))

        val invite = channel.toInviteUri()
        val second = engine.joinChannel(
            org.frc2713.hawknet.protocol.ChannelInvite.parseUri(invite).keyBytes, name = "Renamed",
        )
        second.leave()
        assertTrue(runCatching { second.toInviteUri() }.exceptionOrNull() is IllegalStateException)
        assertEquals(invite, engine.joinFromUri(invite).toInviteUri())

        try {
            channel.toInviteUri()
            fail("toInviteUri() must throw after leave()")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun leaveChannelZeroizesStoredKeyBytesInMemory() = runBlocking {
        val capturedChannels = mutableListOf<StoredChannel>()
        val backing = InMemoryMeshLocalStore()
        val spyStore = object : MeshLocalStore by backing {
            override suspend fun upsertChannel(channel: StoredChannel) {
                capturedChannels.add(channel)
                backing.upsertChannel(channel)
            }
        }
        val transport = SimulatedMeshBus().registerPeer("00000001")
        val engine = MeshEngine(
            identity = PeerIdentity.fromHex("00000001"),
            store = spyStore,
            transport = transport,
        )

        val channel = engine.createChannel(name = "Zeroize Test")
        assertEquals(1, capturedChannels.size)
        val storedRef = capturedChannels.single()
        assertTrue("Key bytes should be non-zero while joined", storedRef.keyBytes.any { it != 0.toByte() })

        channel.leave()

        assertTrue(
            "StoredChannel keyBytes must be zeroized on leaveChannel()",
            storedRef.keyBytes.all { it == 0.toByte() },
        )
    }

    @Test
    fun channelInviteErrorsAndMetadataToStringRedactSymmetricKey() {
        val secretKey = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 7).toByte() })
        val malformedUriWithKey = "hawknet://v1/channel?k=$secretKey&name=bad space"

        try {
            org.frc2713.hawknet.HawkNetChannelInvite.parseMetadata(malformedUriWithKey)
            fail("Expected malformed URI to throw IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertFalse("Exception message must not contain symmetric key", e.message.orEmpty().contains(secretKey))
            assertFalse("Exception cause must not leak symmetric key", e.cause?.message.orEmpty().contains(secretKey))
        }

        val validUri = "hawknet://v1/channel?k=$secretKey&name=Pit%20Scouts"
        val metadata = org.frc2713.hawknet.HawkNetChannelInvite.parseMetadata(validUri)
        val rendered = metadata.toString()
        assertFalse("HawkNetChannelInviteMetadata.toString() must redact symmetric key", rendered.contains(secretKey))
        assertTrue("HawkNetChannelInviteMetadata.toString() should retain channelName", rendered.contains("Pit Scouts"))
    }
}
