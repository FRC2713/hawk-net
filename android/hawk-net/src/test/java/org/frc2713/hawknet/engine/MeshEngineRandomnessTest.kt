package org.frc2713.hawknet.engine

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.HawkNetEnvelope
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import java.lang.reflect.Modifier
import java.security.SecureRandom
import java.util.Random

class MeshEngineRandomnessTest {

    private class ScriptedRun(val envelopes: List<HawkNetEnvelope>, val digestHex: String, val channelIdHex: String)

    private fun runScript(random: Random): ScriptedRun = runBlocking {
        val identity = PeerIdentity.fromHex("5eed0001")
        val engine = MeshEngine(
            identity = identity,
            store = InMemoryMeshLocalStore(),
            transport = SimulatedMeshBus().registerPeer(identity.peerIdHex),
            clock = { 1_700_000_000_000L },
            random = random,
        )
        try {
            val channel = engine.createChannel(name = "Seeded")
            channel.publish(recordType = RecordTypes.MATCH_REPORT, jsonPayload = """{"match":1,"team":2713}""")
            channel.publish(recordType = RecordTypes.MATCH_REPORT, jsonPayload = """{"match":2,"team":2713}""")
            val envelopes = engine.observeRawEnvelopes().first().sortedBy { it.uuid }
            val expectedDigest = HawkNetProtocol.toHex(HawkNetProtocol.computeStateDigest(envelopes.map { it.uuid }))
            awaitUntil { engine.localDigestHex.value == expectedDigest }
            ScriptedRun(envelopes, engine.localDigestHex.value, channel.channelIdHex)
        } finally {
            engine.close()
        }
    }

    @Test
    fun sameSeedAndScriptProduceByteIdenticalEnvelopesAndStateDigests() {
        val first = runScript(Random(2713L))
        val second = runScript(Random(2713L))

        assertEquals(first.channelIdHex, second.channelIdHex)
        assertEquals(2, first.envelopes.size)
        assertEquals(first.envelopes.map { it.uuid }, second.envelopes.map { it.uuid })
        first.envelopes.zip(second.envelopes).forEach { (a, b) ->
            assertArrayEquals(a.payloadBytes, b.payloadBytes)
        }
        assertEquals(first.digestHex, second.digestHex)
    }

    @Test
    fun defaultConstructionUsesSecureRandomness() {
        val identity = PeerIdentity.fromHex("5eed0002")
        val engine = MeshEngine(
            identity = identity,
            store = InMemoryMeshLocalStore(),
            transport = SimulatedMeshBus().registerPeer(identity.peerIdHex),
        )
        try {
            assertTrue(engine.randomSourceForTest() is SecureRandom)
        } finally {
            engine.close()
        }
    }

    @Test
    fun publicApiCannotSupplyARandomSource() {
        val publicApiClasses = classNamesInPackage("org.frc2713.hawknet")
            .map { Class.forName(it) }
            .filter { Modifier.isPublic(it.modifiers) }
        assertTrue(publicApiClasses.any { it == org.frc2713.hawknet.HawkNetClient::class.java })

        val randomTypes = listOf(Random::class.java, kotlin.random.Random::class.java)
        val offenders = publicApiClasses.flatMap { cls ->
            val members = cls.declaredConstructors.filter { Modifier.isPublic(it.modifiers) }
                .map { it.toString() to it.parameterTypes } +
                cls.declaredMethods.filter { Modifier.isPublic(it.modifiers) }
                    .map { it.toString() to it.parameterTypes }
            members.filter { (_, params) -> params.any { p -> randomTypes.any { it.isAssignableFrom(p) } } }
                .map { it.first }
        }
        assertEquals(emptyList<String>(), offenders)
    }

    /** Lists class names directly in [packageName] (not subpackages) from wherever the main classes were loaded. */
    private fun classNamesInPackage(packageName: String): List<String> {
        val location = File(org.frc2713.hawknet.HawkNetClient::class.java.protectionDomain!!.codeSource.location.toURI())
        val prefix = packageName.replace('.', '/') + "/"
        val entries = if (location.isDirectory) {
            location.resolve(prefix).listFiles()!!.map { prefix + it.name }
        } else {
            ZipFile(location).use { zip -> zip.entries().asSequence().map { it.name }.toList() }
        }
        return entries
            .filter { it.startsWith(prefix) && it.endsWith(".class") && '/' !in it.removePrefix(prefix) }
            .map { it.removeSuffix(".class").replace('/', '.') }
    }
}
