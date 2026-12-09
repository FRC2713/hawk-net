package org.frc2713.hawknet.ui

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.frc2713.hawknet.HawkNetChannelInvite

/**
 * Result of decoding or validating a `hawknet://v1/channel?...` Channel Invite URI. Never carries
 * raw symmetric Channel key bytes.
 */
sealed interface ChannelInviteValidationResult {
    data class Valid(
        val uri: String,
        val channelName: String?,
    ) : ChannelInviteValidationResult {
        override fun toString(): String =
            "Valid(uri=<redacted>, channelName=$channelName)"
    }

    data class Invalid(
        val reason: String,
    ) : ChannelInviteValidationResult

    companion object {
        /** Validates [rawUri] with [HawkNetChannelInvite.parseMetadata] and wraps the outcome. */
        fun of(rawUri: String): ChannelInviteValidationResult = try {
            val metadata = HawkNetChannelInvite.parseMetadata(rawUri)
            Valid(uri = metadata.uri, channelName = metadata.channelName)
        } catch (e: IllegalArgumentException) {
            Invalid(e.message ?: "Invalid Channel Invite URI")
        }
    }
}

/**
 * Square QR code module grid where `true` indicates a dark module.
 */
data class QrMatrix(
    val size: Int,
    val modules: BooleanArray,
) {
    init {
        require(size > 0) { "QR matrix size must be > 0" }
        require(modules.size == size * size) {
            "Expected ${size * size} modules for size $size, got ${modules.size}"
        }
    }

    operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is QrMatrix) return false
        return size == other.size && modules.contentEquals(other.modules)
    }

    override fun hashCode(): Int = 31 * size + modules.contentHashCode()
}

/**
 * Grayscale 8-bit luminance image (compatible with CameraX YUV_420_888 Y-plane buffers).
 */
data class GrayscaleImage(
    val width: Int,
    val height: Int,
    val luminance: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GrayscaleImage) return false
        return width == other.width && height == other.height && luminance.contentEquals(other.luminance)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + luminance.contentHashCode()
        return result
    }
}

/**
 * ARGB_8888 pixel image (compatible with Android `Bitmap.getPixels`).
 */
data class ArgbImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArgbImage) return false
        return width == other.width && height == other.height && pixels.contentEquals(other.pixels)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + pixels.contentHashCode()
        return result
    }
}

/**
 * Pure-JVM QR code encoder and scanner decoder for `hawknet://v1/channel?...` Channel Invite URIs.
 *
 * Host apps can render [QrMatrix] via [ChannelInviteQrCode] and feed CameraX Y-plane luminance
 * buffers into [decodeLuminance] or Android `Bitmap` ARGB pixels into [decodeArgb].
 */
object ChannelInviteQrCodec {
    private val encodeHints: Map<EncodeHintType, Any> = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 0,
        EncodeHintType.CHARACTER_SET to Charsets.UTF_8.name(),
    )

    /** Live camera frames: the next frame is a free retry, so skip ZXing's expensive TRY_HARDER pass. */
    private val liveDecodeHints: Map<DecodeHintType, Any> = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.CHARACTER_SET to Charsets.UTF_8.name(),
    )

    /** Single still images (e.g. a picked Bitmap) get one shot, so search harder. */
    private val stillDecodeHints: Map<DecodeHintType, Any> = liveDecodeHints + (DecodeHintType.TRY_HARDER to true)

    // QRCodeReader holds a reusable Decoder and is not thread-safe; keep one per decoding thread.
    private val readers = ThreadLocal.withInitial { QRCodeReader() }

    /**
     * Validates [inviteUri] as a `hawknet://v1/channel?...` Channel Invite and encodes it into a [QrMatrix].
     *
     * @throws IllegalArgumentException if [inviteUri] is not a valid Channel Invite URI.
     */
    fun encode(inviteUri: String): QrMatrix {
        val validUri = HawkNetChannelInvite.parseMetadata(inviteUri).uri
        val bitMatrix = QRCodeWriter().encode(
            validUri,
            BarcodeFormat.QR_CODE,
            0,
            0,
            encodeHints,
        )
        val size = bitMatrix.width
        val modules = BooleanArray(size * size) { idx ->
            bitMatrix.get(idx % size, idx / size)
        }
        return QrMatrix(size = size, modules = modules)
    }

    /**
     * Renders a [QrMatrix] into an 8-bit grayscale image with white quiet-zone padding.
     */
    fun renderToGrayscale(
        matrix: QrMatrix,
        modulePixels: Int = 4,
        quietZoneModules: Int = 4,
    ): GrayscaleImage {
        val dim = computeRenderDimension(matrix, modulePixels, quietZoneModules)
        val luminance = ByteArray(dim * dim) { 0xFF.toByte() }
        fillDarkModules(matrix, dim, modulePixels, quietZoneModules) { idx ->
            luminance[idx] = 0x00.toByte()
        }
        return GrayscaleImage(width = dim, height = dim, luminance = luminance)
    }

    /**
     * Renders a [QrMatrix] into an ARGB_8888 pixel array with white quiet-zone padding.
     */
    fun renderToArgb(
        matrix: QrMatrix,
        modulePixels: Int = 4,
        quietZoneModules: Int = 4,
        darkArgb: Int = 0xFF000000.toInt(),
        lightArgb: Int = 0xFFFFFFFF.toInt(),
    ): ArgbImage {
        val dim = computeRenderDimension(matrix, modulePixels, quietZoneModules)
        val pixels = IntArray(dim * dim) { lightArgb }
        fillDarkModules(matrix, dim, modulePixels, quietZoneModules) { idx ->
            pixels[idx] = darkArgb
        }
        return ArgbImage(width = dim, height = dim, pixels = pixels)
    }

    private fun computeRenderDimension(
        matrix: QrMatrix,
        modulePixels: Int,
        quietZoneModules: Int,
    ): Int {
        require(modulePixels > 0) { "modulePixels must be > 0" }
        require(quietZoneModules >= 0) { "quietZoneModules must be >= 0" }
        return (matrix.size + quietZoneModules * 2) * modulePixels
    }

    private inline fun fillDarkModules(
        matrix: QrMatrix,
        dim: Int,
        modulePixels: Int,
        quietZoneModules: Int,
        setPixel: (Int) -> Unit,
    ) {
        for (my in 0 until matrix.size) {
            for (mx in 0 until matrix.size) {
                if (!matrix[mx, my]) continue
                val startX = (mx + quietZoneModules) * modulePixels
                val startY = (my + quietZoneModules) * modulePixels
                for (dy in 0 until modulePixels) {
                    val rowOffset = (startY + dy) * dim + startX
                    for (dx in 0 until modulePixels) {
                        setPixel(rowOffset + dx)
                    }
                }
            }
        }
    }

    /**
     * Attempts to decode a QR code from an 8-bit grayscale luminance frame (such as CameraX
     * `ImageProxy.planes[0]` Y-plane) and validates the decoded text as a Channel Invite URI.
     *
     * @return `null` if no QR code was detected in the frame; otherwise a [ChannelInviteValidationResult].
     */
    fun decodeLuminance(
        luminance: ByteArray,
        width: Int,
        height: Int,
    ): ChannelInviteValidationResult? = decodeLuminance(luminance, width, height, rowStride = width)

    /**
     * Zero-copy variant of [decodeLuminance] for padded Y-planes: [luminance] holds `height` rows of
     * [rowStride] bytes (the last row may be truncated to `width`), exactly as CameraX delivers them.
     *
     * @return `null` if no QR code was detected in the frame; otherwise a [ChannelInviteValidationResult].
     */
    fun decodeLuminance(
        luminance: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
    ): ChannelInviteValidationResult? {
        if (width <= 0 || height <= 0 || rowStride < width) return null
        if (luminance.size < rowStride * (height - 1) + width) return null
        // PlanarYUVLuminanceSource validates left+width <= dataWidth and top+height <= dataHeight only,
        // and reads each row at `y * dataWidth`, so a truncated final row is safe.
        val source = PlanarYUVLuminanceSource(
            luminance,
            rowStride,
            height,
            0,
            0,
            width,
            height,
            false,
        )
        return decodeBinaryBitmap(BinaryBitmap(HybridBinarizer(source)), liveDecodeHints)
    }

    /**
     * Attempts to decode a QR code from ARGB_8888 pixel data (such as `Bitmap.getPixels`)
     * and validates the decoded text as a Channel Invite URI.
     *
     * @return `null` if no QR code was detected; otherwise a [ChannelInviteValidationResult].
     */
    fun decodeArgb(
        pixels: IntArray,
        width: Int,
        height: Int,
    ): ChannelInviteValidationResult? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val source = RGBLuminanceSource(width, height, pixels)
        return decodeBinaryBitmap(BinaryBitmap(HybridBinarizer(source)), stillDecodeHints)
    }

    private fun decodeBinaryBitmap(
        bitmap: BinaryBitmap,
        hints: Map<DecodeHintType, Any>,
    ): ChannelInviteValidationResult? {
        val reader = readers.get()
        val rawText = try {
            reader.decode(bitmap, hints).text
        } catch (_: NotFoundException) {
            return null
        } catch (_: Exception) {
            return null
        } finally {
            reader.reset()
        }
        return ChannelInviteValidationResult.of(rawText)
    }
}
