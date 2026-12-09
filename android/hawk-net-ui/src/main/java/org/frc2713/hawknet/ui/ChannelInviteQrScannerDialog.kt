package org.frc2713.hawknet.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Copies a CameraX Y-plane [ByteBuffer] verbatim (row-stride padding included) into [reuse] when it is
 * large enough, allocating only when the frame grows. Pair with the `rowStride` overload of
 * [ChannelInviteQrCodec.decodeLuminance] to avoid per-row repacking.
 *
 * @return the array holding the plane; valid bytes are `[0, buffer.remaining())`.
 */
internal fun copyLuminancePlane(buffer: ByteBuffer, reuse: ByteArray?): ByteArray {
    val dup = buffer.duplicate()
    dup.rewind()
    val size = dup.remaining()
    val out = if (reuse != null && reuse.size >= size) reuse else ByteArray(size)
    dup.get(out, 0, size)
    return out
}

/** QR modules are large; 640x480 decodes reliably while keeping per-frame CPU/GC low. */
private val QR_ANALYSIS_TARGET_SIZE = Size(640, 480)

/**
 * Drop-in live CameraX QR scanner dialog that decodes `hawknet://v1/channel?...` Channel Invite
 * QR codes using [ChannelInviteQrCodec.decodeLuminance].
 */
@Composable
fun ChannelInviteQrScannerDialog(
    onDismissRequest: () -> Unit,
    onInviteScanned: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        title = { Text("Scan Channel Invite QR") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = "Point the camera at a HawkNet Channel Invite QR code.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (!hasCameraPermission) {
                    Text(
                        text = "Camera permission is required to scan QR codes.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                        Text("Grant Camera Permission")
                    }
                } else {
                    CameraQrPreviewBox(
                        onInviteScanned = onInviteScanned,
                        onError = { cameraError = it },
                    )
                    cameraError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun CameraQrPreviewBox(
    onInviteScanned: (String) -> Unit,
    onError: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val delivered = remember { AtomicBoolean(false) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    DisposableEffect(lifecycleOwner) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        var boundProvider: ProcessCameraProvider? = null
        var boundPreview: Preview? = null
        var boundAnalysis: ImageAnalysis? = null
        var disposed = false

        fun unbindOwned(provider: ProcessCameraProvider? = boundProvider) {
            val owned = listOfNotNull(boundPreview, boundAnalysis)
            if (owned.isNotEmpty()) {
                provider?.unbind(*owned.toTypedArray())
            }
            boundPreview = null
            boundAnalysis = null
        }

        providerFuture.addListener(
            {
                if (disposed) return@addListener
                try {
                    val provider = providerFuture.get()
                    boundProvider = provider

                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setResolutionStrategy(
                                    ResolutionStrategy(
                                        QR_ANALYSIS_TARGET_SIZE,
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                                    ),
                                )
                                .build(),
                        )
                        .build()

                    // Confined to the single-thread analysisExecutor, so the scratch buffer needs no locking.
                    val analyzer = QrFrameAnalyzer(
                        delivered = delivered,
                        onFound = { validUri ->
                            mainExecutor.execute { onInviteScanned(validUri) }
                        },
                    )
                    analysis.setAnalyzer(analysisExecutor, analyzer)

                    val selector = when {
                        provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) ->
                            CameraSelector.DEFAULT_BACK_CAMERA
                        provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) ->
                            CameraSelector.DEFAULT_FRONT_CAMERA
                        else -> {
                            onError("No camera available on this Peer.")
                            return@addListener
                        }
                    }

                    // Only unbind use cases owned by this dialog so host-app CameraX use cases remain intact.
                    unbindOwned(provider)
                    boundPreview = preview
                    boundAnalysis = analysis
                    provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                } catch (e: Exception) {
                    onError("Failed to start camera: ${e.message ?: "unknown error"}")
                }
            },
            mainExecutor,
        )

        onDispose {
            disposed = true
            try {
                unbindOwned()
            } catch (_: Exception) {
            }
            analysisExecutor.shutdown()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize(0.7f)
                .border(2.dp, Color(0xFF2ECC71), RoundedCornerShape(12.dp))
                .padding(8.dp),
        )
    }
}

private class QrFrameAnalyzer(
    private val delivered: AtomicBoolean,
    private val onFound: (String) -> Unit,
) : ImageAnalysis.Analyzer {
    private var scratch: ByteArray? = null

    override fun analyze(imageProxy: ImageProxy) {
        try {
            if (delivered.get()) return
            val plane = imageProxy.planes.firstOrNull() ?: return
            val luminance = copyLuminancePlane(plane.buffer, scratch).also { scratch = it }
            val decoded = ChannelInviteQrCodec.decodeLuminance(
                luminance = luminance,
                width = imageProxy.width,
                height = imageProxy.height,
                rowStride = plane.rowStride,
            )
            if (decoded is ChannelInviteValidationResult.Valid && delivered.compareAndSet(false, true)) {
                onFound(decoded.uri)
            }
        } catch (_: Exception) {
            // Ignore single-frame decode failures and keep scanning.
        } finally {
            imageProxy.close()
        }
    }
}
