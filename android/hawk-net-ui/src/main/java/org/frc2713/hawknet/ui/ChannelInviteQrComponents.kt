package org.frc2713.hawknet.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetClient

/**
 * Vector-crisp Jetpack Compose QR code renderer for a validated `hawknet://v1/channel?...`
 * Channel Invite URI.
 */
@Composable
fun ChannelInviteQrCode(
    inviteUri: String,
    modifier: Modifier = Modifier,
    foregroundColor: Color = Color.Black,
    backgroundColor: Color = Color.White,
) {
    val matrix = remember(inviteUri) {
        runCatching { ChannelInviteQrCodec.encode(inviteUri) }.getOrNull()
    }

    if (matrix == null) {
        Box(
            modifier = modifier
                .aspectRatio(1f)
                .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(12.dp))
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "Invalid Channel Invite URI",
                color = MaterialTheme.colorScheme.onErrorContainer,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        return
    }

    Spacer(
        modifier = modifier
            .aspectRatio(1f)
            .background(backgroundColor, RoundedCornerShape(12.dp))
            .padding(12.dp)
            .drawWithCache {
                // Build one Path of all dark modules per (matrix, size) instead of ~1-2k drawRect calls per frame.
                val cellWidth = size.width / matrix.size.toFloat()
                val cellHeight = size.height / matrix.size.toFloat()
                val modulesPath = Path()
                for (y in 0 until matrix.size) {
                    for (x in 0 until matrix.size) {
                        if (matrix[x, y]) {
                            modulesPath.addRect(
                                Rect(
                                    offset = Offset(x * cellWidth, y * cellHeight),
                                    size = Size(cellWidth + 0.5f, cellHeight + 0.5f),
                                ),
                            )
                        }
                    }
                }
                onDrawBehind {
                    drawRect(color = backgroundColor)
                    drawPath(modulesPath, color = foregroundColor)
                }
            },
    )
}

/**
 * Displays a scannable QR code and copyable URI for a `hawknet://v1/channel?...` Channel Invite.
 */
@Composable
fun ChannelInviteQrCard(
    inviteUri: String,
    channelName: String? = null,
    modifier: Modifier = Modifier,
    onCopyUri: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    var copied by remember(inviteUri) { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = channelName ?: "Encrypted Channel",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = "Scan this code on another HawkNet Peer to join this Channel.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChannelInviteQrCode(
            inviteUri = inviteUri,
            modifier = Modifier.size(220.dp),
        )
        Text(
            text = inviteUri,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedButton(
            onClick = {
                if (onCopyUri != null) {
                    onCopyUri(inviteUri)
                } else {
                    val clip = ClipData.newPlainText("HawkNet Channel Invite", inviteUri).apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                    }
                    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                }
                copied = true
            },
        ) {
            Text(if (copied) "Copied Invite URI" else "Copy Invite URI")
        }
    }
}

/**
 * Drop-in dialog that displays the QR Channel Invite for an active [HawkNetChannel].
 */
@Composable
fun ChannelInviteQrDialog(
    channel: HawkNetChannel,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    onCopyUri: ((String) -> Unit)? = null,
) {
    val inviteUri = remember(channel.channelIdHex, channel.name) {
        channel.toInviteUri()
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        title = { Text("Share Channel Invite") },
        text = {
            ChannelInviteQrCard(
                inviteUri = inviteUri,
                channelName = channel.name,
                onCopyUri = onCopyUri,
            )
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text("Done")
            }
        },
    )
}

/**
 * Drop-in dialog for joining an encrypted Channel via a scanned or pasted
 * `hawknet://v1/channel?...` Channel Invite URI.
 *
 * By default ([enableBuiltInQrScanner] = `true`), tapping "Scan QR Code" opens the built-in
 * [ChannelInviteQrScannerDialog]. Host apps that prefer a custom scanner can pass [onScanQrClick].
 */
@Composable
fun ChannelInviteJoinDialog(
    onDismissRequest: () -> Unit,
    onJoinUri: (String) -> Unit,
    modifier: Modifier = Modifier,
    initialUri: String = "",
    onScanQrClick: (() -> Unit)? = null,
    enableBuiltInQrScanner: Boolean = true,
    errorMessage: String? = null,
) {
    var uriText by remember(initialUri) { mutableStateOf(initialUri) }
    var showBuiltInScanner by remember { mutableStateOf(false) }
    val validation = remember(uriText) { ChannelInviteValidationResult.of(uriText) }
    val isValid = validation is ChannelInviteValidationResult.Valid

    if (showBuiltInScanner) {
        ChannelInviteQrScannerDialog(
            onDismissRequest = { showBuiltInScanner = false },
            onInviteScanned = { scannedUri ->
                showBuiltInScanner = false
                uriText = scannedUri
                onJoinUri(scannedUri)
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        title = { Text("Join Channel Invite") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Scan a team QR code or paste a hawknet://v1/channel?... Channel Invite URI.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = uriText,
                    onValueChange = { uriText = it },
                    label = { Text("Channel Invite URI") },
                    placeholder = { Text("hawknet://v1/channel?k=...") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                when (validation) {
                    is ChannelInviteValidationResult.Valid -> {
                        Text(
                            text = "Valid Channel Invite" +
                                (validation.channelName?.let { ": $it" } ?: ""),
                            color = Color(0xFF2ECC71),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }

                    is ChannelInviteValidationResult.Invalid -> {
                        if (uriText.isNotBlank()) {
                            Text(
                                text = validation.reason,
                                color = MaterialTheme.colorScheme.error,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
                if (!errorMessage.isNullOrBlank()) {
                    Text(
                        text = errorMessage,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 12.sp,
                    )
                }
                val scanHandler: (() -> Unit)? = onScanQrClick ?: if (enableBuiltInQrScanner) {
                    { showBuiltInScanner = true }
                } else {
                    null
                }
                if (scanHandler != null) {
                    Spacer(Modifier.height(2.dp))
                    OutlinedButton(
                        onClick = scanHandler,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Scan QR Code")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = isValid,
                onClick = {
                    val valid = validation as? ChannelInviteValidationResult.Valid ?: return@Button
                    onJoinUri(valid.uri)
                },
            ) {
                Text("Join Channel")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text("Cancel")
            }
        },
    )
}

/**
 * Convenience overload of [ChannelInviteJoinDialog] that joins directly via [HawkNetClient.joinFromUri].
 */
@Composable
fun ChannelInviteJoinDialog(
    client: HawkNetClient,
    onDismissRequest: () -> Unit,
    onJoined: (HawkNetChannel) -> Unit = {},
    modifier: Modifier = Modifier,
    initialUri: String = "",
    onScanQrClick: (() -> Unit)? = null,
    enableBuiltInQrScanner: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var joinError by remember { mutableStateOf<String?>(null) }

    ChannelInviteJoinDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        initialUri = initialUri,
        onScanQrClick = onScanQrClick,
        enableBuiltInQrScanner = enableBuiltInQrScanner,
        errorMessage = joinError,
        onJoinUri = { validUri ->
            joinError = null
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { client.joinFromUri(validUri) }
                }
                result.onSuccess { channel ->
                    onJoined(channel)
                    onDismissRequest()
                }.onFailure { err ->
                    joinError = err.message ?: "Couldn't join Channel"
                }
            }
        },
    )
}
