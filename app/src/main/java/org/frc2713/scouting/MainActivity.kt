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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.frc2713.blemesh.BleMeshClient
import org.frc2713.blemesh.RecordTypes
import org.frc2713.scouting.data.SampleRecordFactory
import org.frc2713.scouting.ui.MeshPocScreen
import java.util.UUID

class MainActivity : ComponentActivity() {
    private lateinit var mesh: BleMeshClient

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

        mesh = BleMeshClient.create(this)
        displayLabel = mesh.displayLabel
        hasBlePermissions = BleMeshClient.hasRequiredPermissions(this)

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
                val isRunning by mesh.isRunning.collectAsState()
                val localDigest by mesh.localDigestHex.collectAsState()
                val peers by mesh.peers.collectAsState()
                val logs by mesh.logs.collectAsState()
                val records by mesh.observeRecords().collectAsState(initial = emptyList())

                MeshPocScreen(
                    peerIdHex = mesh.peerIdHex,
                    displayLabel = displayLabel,
                    localDigestHex = localDigest,
                    isRunning = isRunning,
                    hasBlePermissions = hasBlePermissions,
                    peers = peers,
                    records = records,
                    logs = logs,
                    onLabelChanged = { newLabel ->
                        displayLabel = newLabel
                        mesh.displayLabel = newLabel
                    },
                    onRequestPermissions = {
                        permissionLauncher.launch(BleMeshClient.REQUIRED_PERMISSIONS)
                    },
                    onCreateSampleRecord = {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val (uuid, json) = SampleRecordFactory.createSampleJson(
                                originPeerId = mesh.peerIdHex,
                                scouterLabel = mesh.displayLabel,
                            )
                            mesh.publish(
                                recordType = RecordTypes.MATCH_REPORT,
                                jsonPayload = json,
                                uuid = uuid,
                            )
                        }
                    },
                    onClearLocalRecords = {
                        lifecycleScope.launch(Dispatchers.IO) {
                            mesh.clearLocalRecords()
                        }
                    },
                )
            }
        }
    }

    private val benchReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val cmd = intent.getStringExtra("cmd") ?: return
            when (cmd) {
                "clear" -> lifecycleScope.launch(Dispatchers.IO) {
                    mesh.clearLocalRecords()
                    Log.i("BleMesh", "BENCH_CMD cleared local DB")
                }
                "seed" -> {
                    val count = intent.getIntExtra("count", 1)
                    val padBytes = intent.getIntExtra("padBytes", 0)
                    val recordType = intent.getStringExtra("recordType") ?: RecordTypes.MATCH_REPORT
                    lifecycleScope.launch(Dispatchers.IO) {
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
                            mesh.publish(
                                recordType = recordType,
                                jsonPayload = payload,
                                uuid = uuid,
                            )
                        }
                        Log.i("BleMesh", "BENCH_CMD seeded count=$count type=$recordType padBytes=$padBytes in ${System.currentTimeMillis() - t0}ms")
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
        hasBlePermissions = BleMeshClient.hasRequiredPermissions(this)
        if (hasBlePermissions) {
            mesh.start()
        } else {
            permissionLauncher.launch(BleMeshClient.REQUIRED_PERMISSIONS)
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
}
