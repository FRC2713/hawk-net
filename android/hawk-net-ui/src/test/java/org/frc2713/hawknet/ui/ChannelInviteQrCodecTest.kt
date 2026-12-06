package org.frc2713.hawknet.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ChannelInviteQrCodecTest {

    private val validKeyBase64Url: String = Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(ByteArray(32) { (0xA0 + it).toByte() })

    @Test
    fun `encodes Channel Invite URI and round-trips through grayscale luminance decode`() {
        val uri = "hawknet://v1/channel?k=$validKeyBase64Url&name=Team%202713"

        val matrix = ChannelInviteQrCodec.encode(uri)
        assertTrue("QR matrix size should be >= 21", matrix.size >= 21)
        assertEquals(matrix.size * matrix.size, matrix.modules.size)

        val image = ChannelInviteQrCodec.renderToGrayscale(matrix, modulePixels = 4, quietZoneModules = 4)
        val decoded = ChannelInviteQrCodec.decodeLuminance(image.luminance, image.width, image.height)

        assertTrue("Expected Valid result, got $decoded", decoded is ChannelInviteValidationResult.Valid)
        val valid = decoded as ChannelInviteValidationResult.Valid
        assertEquals(uri, valid.uri)
        assertEquals("Team 2713", valid.channelName)
    }

    @Test
    fun `encodes Channel Invite URI and round-trips through ARGB pixel decode`() {
        val uri = "hawknet://v1/channel?k=$validKeyBase64Url"

        val matrix = ChannelInviteQrCodec.encode(uri)
        val argb = ChannelInviteQrCodec.renderToArgb(matrix, modulePixels = 4, quietZoneModules = 4)
        val decoded = ChannelInviteQrCodec.decodeArgb(argb.pixels, argb.width, argb.height)

        assertTrue("Expected Valid result, got $decoded", decoded is ChannelInviteValidationResult.Valid)
        val valid = decoded as ChannelInviteValidationResult.Valid
        assertEquals(uri, valid.uri)
        assertNull(valid.channelName)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `encode rejects non-Channel-Invite URI`() {
        ChannelInviteQrCodec.encode("https://example.com/not-a-channel")
    }

    @Test
    fun `decodeLuminance returns null for blank image`() {
        val blank = ByteArray(100 * 100) { 0xFF.toByte() }
        assertNull(ChannelInviteQrCodec.decodeLuminance(blank, 100, 100))
    }

    @Test
    fun `decodeLuminance returns Invalid for QR code containing non-HawkNet URI`() {
        val bitMatrix = QRCodeWriter().encode("https://example.com", BarcodeFormat.QR_CODE, 0, 0)
        val size = bitMatrix.width
        val modules = BooleanArray(size * size) { idx ->
            bitMatrix.get(idx % size, idx / size)
        }
        val image = ChannelInviteQrCodec.renderToGrayscale(
            QrMatrix(size = size, modules = modules),
            modulePixels = 4,
            quietZoneModules = 4,
        )

        val decoded = ChannelInviteQrCodec.decodeLuminance(image.luminance, image.width, image.height)
        assertTrue("Expected Invalid result, got $decoded", decoded is ChannelInviteValidationResult.Invalid)
    }

    @Test
    fun `decodeLuminance reads padded rowStride plane in place without repacking`() {
        val uri = "hawknet://v1/channel?k=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA&name=Playoffs"
        val matrix = ChannelInviteQrCodec.encode(uri)
        val image = ChannelInviteQrCodec.renderToGrayscale(matrix, modulePixels = 4, quietZoneModules = 4)
        val rowStride = image.width + 16
        // CameraX planes may omit the padding after the final row.
        val padded = ByteArray(rowStride * (image.height - 1) + image.width) { 0x55 }
        for (y in 0 until image.height) {
            System.arraycopy(image.luminance, y * image.width, padded, y * rowStride, image.width)
        }

        val copied = copyLuminancePlane(java.nio.ByteBuffer.wrap(padded), reuse = null)
        val decoded = ChannelInviteQrCodec.decodeLuminance(copied, image.width, image.height, rowStride)

        assertTrue("Expected Valid result, got $decoded", decoded is ChannelInviteValidationResult.Valid)
        val valid = decoded as ChannelInviteValidationResult.Valid
        assertEquals(uri, valid.uri)
        assertEquals("Playoffs", valid.channelName)
    }

    @Test
    fun `copyLuminancePlane reuses a large enough scratch buffer`() {
        val scratch = ByteArray(64)
        val plane = ByteArray(48) { it.toByte() }
        val out = copyLuminancePlane(java.nio.ByteBuffer.wrap(plane), reuse = scratch)
        assertSame(scratch, out)
        assertArrayEquals(plane, out.copyOf(plane.size))

        val grown = copyLuminancePlane(java.nio.ByteBuffer.wrap(ByteArray(128)), reuse = scratch)
        assertEquals(128, grown.size)
    }

    @Test
    fun `decodeLuminance rejects rowStride narrower than width or truncated planes`() {
        assertNull(ChannelInviteQrCodec.decodeLuminance(ByteArray(100), width = 10, height = 10, rowStride = 9))
        assertNull(ChannelInviteQrCodec.decodeLuminance(ByteArray(100), width = 10, height = 10, rowStride = 12))
    }
}
