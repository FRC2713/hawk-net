package org.frc2713.scouting

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import org.frc2713.hawknet.HawkNetChannel
import org.frc2713.hawknet.HawkNetClient
import org.frc2713.hawknet.RecordTypes
import org.frc2713.hawknet.ui.ChannelInviteJoinDialog
import org.frc2713.hawknet.ui.ChannelInviteQrDialog
import org.frc2713.hawknet.ui.HawkNetInspectorSheet
import org.frc2713.scouting.data.SampleRecordFactory
import org.frc2713.scouting.ui.MeshPocScreen
import java.util.UUID

class MainActivity : ComponentActivity() {
    private lateinit var mesh: HawkNetClient
    @Volatile
    private var defaultChannel: HawkNetChannel? = null

    private var hasBlePermissions by mutableStateOf(false)
    private var displayLabel by mutableStateOf("")

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        hasBlePermissions = results.values.all { it }
        if (hasBlePermissions) {
            mesh.start()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        mesh = (application as ScoutingApplication).mesh
        displayLabel = mesh.displayLabel
        hasBlePermissions = HawkNetClient.hasRequiredPermissions(this)

        lifecycleScope.launch(Dispatchers.IO) {
            defaultChannel = mesh.joinChannel(
                passphrase = DEFAULT_DEMO_PASSPHRASE,
                name = DEFAULT_DEMO_CHANNEL_NAME,
            )
        }

        val colorScheme = darkColorScheme(
            primary = Color(0xFFBA0C2F),
            onPrimary = Color.White,
            secondary = Color(0xFFE05269),
            background = Color(0xFF121214),
            surface = Color(0xFF1C1C20),
            onBackground = Color(0xFFF3F3F5),
            onSurface = Color(0xFFF3F3F5),
        )

        setContent {
            MaterialTheme(colorScheme = colorScheme) {
                val isRunning by mesh.isRunning.collectAsStateWithLifecycle()
                val localDigest by mesh.localDigestHex.collectAsStateWithLifecycle()
                val peers by mesh.peers.collectAsStateWithLifecycle()
                val stats by mesh.stats.collectAsStateWithLifecycle()
                val logs by mesh.logs.collectAsStateWithLifecycle()
                val channels by mesh.joinedChannels.collectAsStateWithLifecycle()
                var selectedChannelId by remember { mutableStateOf<String?>(null) }
                val activeChannel = channels.firstOrNull { it.channelIdHex == selectedChannelId }
                    ?: channels.firstOrNull()
                val recordsFlow = remember(activeChannel?.channelIdHex) {
                    activeChannel?.observeRecords() ?: flowOf(emptyList())
                }
                val records by recordsFlow.collectAsStateWithLifecycle(initialValue = emptyList())

                var showInspectorSheet by remember { mutableStateOf(false) }
                var qrChannel by remember { mutableStateOf<HawkNetChannel?>(null) }
                var showJoinDialog by remember { mutableStateOf(false) }

                MeshPocScreen(
                    peerIdHex = mesh.peerIdHex,
                    displayLabel = displayLabel,
                    localDigestHex = localDigest,
                    activeChannelLabel = activeChannel?.let {
                        "${it.name ?: "Channel"} (${it.channelIdHex.take(8)})"
                    } ?: "Joining...",
                    isRunning = isRunning,
                    hasBlePermissions = hasBlePermissions,
                    peers = peers,
                    stats = stats,
                    records = records,
                    logs = logs,
                    onLabelChanged = { newLabel ->
                        displayLabel = newLabel
                        mesh.displayLabel = newLabel
                    },
                    onRequestPermissions = {
                        permissionLauncher.launch(HawkNetClient.REQUIRED_PERMISSIONS)
                    },
                    onCreateSampleRecord = {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val ch = activeChannel ?: defaultChannel ?: return@launch
                            val (uuid, json) = SampleRecordFactory.createSampleJson(
                                originPeerId = mesh.peerIdHex,
                                scouterLabel = mesh.displayLabel,
                            )
                            ch.publish(
                                recordType = RecordTypes.MATCH_REPORT,
                                jsonPayload = json,
                                uuid = uuid,
                            )
                        }
                    },
                    onClearLocalRecords = {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val ch = activeChannel ?: defaultChannel ?: return@launch
                            ch.clearLocalRecords()
                        }
                    },
                    onOpenInspector = { showInspectorSheet = true },
                    onShareChannelQr = activeChannel?.let { ch -> { qrChannel = ch } },
                    onOpenJoinInvite = { showJoinDialog = true },
                )

                if (showInspectorSheet) {
                    HawkNetInspectorSheet(
                        client = mesh,
                        onDismissRequest = { showInspectorSheet = false },
                        onShareChannel = { ch ->
                            showInspectorSheet = false
                            qrChannel = ch
                        },
                        onJoinChannelClick = {
                            showInspectorSheet = false
                            showJoinDialog = true
                        },
                    )
                }

                qrChannel?.let { ch ->
                    ChannelInviteQrDialog(
                        channel = ch,
                        onDismissRequest = { qrChannel = null },
                    )
                }

                if (showJoinDialog) {
                    ChannelInviteJoinDialog(
                        client = mesh,
                        onDismissRequest = { showJoinDialog = false },
                        onJoined = { joined ->
                            selectedChannelId = joined.channelIdHex
                        },
                    )
                }
            }
        }
    }

    private val benchReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val cmd = intent.getStringExtra("cmd") ?: return
            when (cmd) {
                "clear" -> lifecycleScope.launch(Dispatchers.IO) {
                    val ch = defaultChannel ?: mesh.joinedChannels.value.firstOrNull() ?: return@launch
                    ch.clearLocalRecords()
                    Log.i("HawkNet", "BENCH_CMD cleared local DB for channel ${ch.channelIdHex.take(8)}")
                }
                "seed" -> {
                    val count = intent.getIntExtra("count", 1)
                    val padBytes = intent.getIntExtra("padBytes", 0)
                    val recordType = intent.getStringExtra("recordType") ?: RecordTypes.MATCH_REPORT
                    lifecycleScope.launch(Dispatchers.IO) {
                        val ch = defaultChannel ?: mesh.joinChannel(
                            passphrase = DEFAULT_DEMO_PASSPHRASE,
                            name = DEFAULT_DEMO_CHANNEL_NAME,
                        )
                        val t0 = System.currentTimeMillis()
                        repeat(count) { idx ->
                            val uuid = UUID.randomUUID().toString()
                            val payload = if (recordType != RecordTypes.MATCH_REPORT) {
                                org.json.JSONObject().apply {
                                    put("uuid", uuid)
                                    put("summary", "Lead note #$idx from ${mesh.displayLabel}: watch intake")
                                }.toString()
                            } else {
                                SampleRecordFactory.createSampleJson(
                                    originPeerId = mesh.peerIdHex,
                                    scouterLabel = mesh.displayLabel,
                                    matchNumber = (idx % 100) + 1,
                                    uuid = uuid,
                                    padBytes = padBytes,
                                ).second
                            }
                            ch.publish(
                                recordType = recordType,
                                jsonPayload = payload,
                                uuid = uuid,
                            )
                        }
                        Log.i("HawkNet", "BENCH_CMD seeded count=$count type=$recordType padBytes=$padBytes in ${System.currentTimeMillis() - t0}ms")
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter("org.frc2713.scouting.BENCH")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(benchReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(benchReceiver, filter)
        }
        hasBlePermissions = HawkNetClient.hasRequiredPermissions(this)
        if (hasBlePermissions) {
            mesh.start()
        } else {
            permissionLauncher.launch(HawkNetClient.REQUIRED_PERMISSIONS)
        }
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(benchReceiver)
        } catch (_: Exception) {
        }
        mesh.stop()
    }

    companion object {
        private const val DEFAULT_DEMO_PASSPHRASE = "frc-2713-hawknet-demo"
        private const val DEFAULT_DEMO_CHANNEL_NAME = "Team 2713 Demo"
    }
}
