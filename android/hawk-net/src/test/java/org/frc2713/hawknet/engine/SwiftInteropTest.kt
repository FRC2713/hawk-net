package org.frc2713.hawknet.engine

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.frc2713.hawknet.protocol.HawkNetProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Two real engines, with the GATT frame boundary replaced by stdin/stdout on macOS. */
class SwiftInteropTest {
    @Test(timeout = 45000)
    fun exchangeBucketedChannels() = runBlocking {
        val bundle = System.getenv("HAWKNET_XCTEST")
        assumeNotNull(bundle)
        val id = PeerIdentity.fromHex("01020304")
        val transport = SimulatedMeshBus().registerPeer(id.peerIdHex, address = "SIM:ANDROID")
        val engine = MeshEngine(id, InMemoryMeshLocalStore(), transport)
        val channel = engine.joinFromUri("hawknet://v1/channel?k=" + "A".repeat(43))
        repeat(35) { channel.publish("match_report", """{"android":$it}""") }
        val process = ProcessBuilder("xcrun", "xctest", "-XCTest", "HawkNetTests.PeerTests/testAndroidPipe", bundle)
            .apply { environment()["HAWKNET_PIPE"] = "1" }
            .redirectErrorStream(true).start()
        try {
            engine.start()
            val input = Channel<ByteArray>(Channel.UNLIMITED)
            val writer = process.outputStream.bufferedWriter()
            transport.deliverIncomingConnection(object : MeshConnection {
                override val remoteAddress = "SIM:SWIFT"
                override val mtu = 185
                override val incomingFrames = input
                override suspend fun sendFrame(frame: ByteArray) {
                    writer.write(HawkNetProtocol.toHex(frame))
                    writer.newLine()
                    writer.flush()
                }
                override fun close() { input.close() }
            })
            val log = StringBuilder()
            val reader = kotlin.concurrent.thread(isDaemon = true) {
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (line.startsWith("FRAME ")) {
                        input.trySend(HawkNetProtocol.fromHex(line.removePrefix("FRAME ")))
                    } else {
                        log.appendLine(line)
                    }
                }
            }
            assertTrue("Swift session stalled", process.waitFor(30, TimeUnit.SECONDS))
            reader.join(2000)
            assertEquals(log.toString(), 0, process.exitValue())
            awaitUntil(timeoutMs = 5000) { channel.observeRecords().first().size == 70 }
            assertTrue(channel.observeRecords().first().any { it.jsonPayload == """{"swift":34}""" })
        } finally {
            process.destroyForcibly()
            engine.stop()
        }
    }
}
