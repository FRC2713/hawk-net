package org.frc2713.hawknet

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.frc2713.hawknet.ble.AndroidBleTransport
import org.frc2713.hawknet.ble.AndroidDevicePowerMonitor
import org.frc2713.hawknet.data.AesGcmChannelKeyProtector
import org.frc2713.hawknet.data.AndroidKeyStoreChannelKeyProvider
import org.frc2713.hawknet.data.HawkNetDatabase
import org.frc2713.hawknet.data.PeerIdentityStore
import org.frc2713.hawknet.data.RoomMeshLocalStore
import org.frc2713.hawknet.engine.MeshEngine
import org.frc2713.hawknet.engine.MeshEngineConfig

/**
 * Public entry point for the HawkNet v1 encrypted BLE Mesh.
 *
 * Typical usage:
 * 1. Create once (e.g. in Application or Activity) via [HawkNetClient.create].
 * 2. Request [REQUIRED_PERMISSIONS] at runtime before calling [start].
 * 3. Call [start] in `onStart()` and [stop] in `onStop()` for foreground-only syncing.
 * 4. Obtain a [HawkNetChannel] handle via [createChannel], [joinChannel], or [joinFromUri],
 *    then call [HawkNetChannel.publish] and [HawkNetChannel.observeRecords].
 */
class HawkNetClient private constructor(
    private val identityStore: PeerIdentityStore,
    private val engine: MeshEngine,
) {
    val peerIdHex: String
        get() = identityStore.peerIdHex

    var displayLabel: String
        get() = identityStore.displayLabel
        set(value) {
            identityStore.displayLabel = value
        }

    val isRunning: StateFlow<Boolean>
        get() = engine.isRunning

    val localDigestHex: StateFlow<String>
        get() = engine.localDigestHex

    val peers: StateFlow<List<HawkNetPeer>>
        get() = engine.peers

    /**
     * Live, privacy-preserving Mesh telemetry for the local Peer.
     */
    val stats: StateFlow<HawkNetStats>
        get() = engine.stats

    val logs: StateFlow<List<String>>
        get() = engine.logs

    /**
     * Persisted encrypted Channels this Peer is currently subscribed to.
     */
    val joinedChannels: StateFlow<List<HawkNetChannel>>
        get() = engine.joinedChannels

    fun start() = engine.start()

    fun stop() = engine.stop()

    /**
     * Creates a new encrypted Channel backed by a random 256-bit key and persists it locally.
     */
    suspend fun createChannel(name: String? = null): HawkNetChannel =
        engine.createChannel(name = name)

    /**
     * Joins an encrypted Channel whose 256-bit key is deterministically derived from [passphrase]
     * using PBKDF2-HMAC-SHA256 (600,000 iterations), and persists it locally.
     *
     * Prefer [createChannel] + [HawkNetChannel.toInviteUri] / [joinFromUri] (random 256-bit keys
     * shared via QR Channel Invite) whenever possible, as passphrases are vulnerable to offline
     * dictionary attacks against the broadcast opaque `channelId`.
     *
     * @throws IllegalArgumentException if [passphrase] is shorter than 12 characters or lacks character diversity.
     */
    suspend fun joinChannel(passphrase: String, name: String? = null): HawkNetChannel =
        engine.joinChannel(passphrase = passphrase, name = name)

    /**
     * Joins an encrypted Channel using an explicit 32-byte (256-bit) symmetric key and persists it locally.
     */
    suspend fun joinChannel(keyBytes: ByteArray, name: String? = null): HawkNetChannel =
        engine.joinChannel(keyBytes = keyBytes, name = name)

    /**
     * Joins an encrypted Channel from a `hawknet://v1/channel?k=<base64url-32B-key>&name=<optional-label>`
     * Channel Invite URI and persists it locally.
     */
    suspend fun joinFromUri(uri: String): HawkNetChannel =
        engine.joinFromUri(uri = uri)

    /**
     * Looks up a currently joined Channel handle by its 16-char lowercase hex Channel ID.
     */
    fun getChannel(channelIdHex: String): HawkNetChannel? =
        engine.getChannel(channelIdHex)

    /**
     * Observes all raw encrypted [HawkNetEnvelope]s stored locally across both Subscribed
     * Channels and the foreign Relay Buffer without decrypting payloads.
     */
    fun observeRawEnvelopes(): Flow<List<HawkNetEnvelope>> =
        engine.observeRawEnvelopes()

    /**
     * Observes raw encrypted [HawkNetEnvelope]s stored locally for a specific [channelIdHex]
     * (whether subscribed or buffered in the Relay Buffer).
     */
    fun observeRawEnvelopes(channelIdHex: String): Flow<List<HawkNetEnvelope>> =
        engine.observeRawEnvelopes(channelIdHex)

    companion object {
        private const val TAG = "HawkNet"

        val REQUIRED_PERMISSIONS: Array<String> = arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
        )

        fun hasRequiredPermissions(context: Context): Boolean {
            return REQUIRED_PERMISSIONS.all { perm ->
                context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
            }
        }

        fun create(context: Context, config: HawkNetConfig = HawkNetConfig()): HawkNetClient {
            val appContext = context.applicationContext
            val db = HawkNetDatabase.getInstance(appContext, config.databaseName)
            val identityStore = PeerIdentityStore(appContext)
            val keyProtector = AesGcmChannelKeyProtector(
                AndroidKeyStoreChannelKeyProvider.forDatabase(config.databaseName),
            )
            val localStore = RoomMeshLocalStore(db.recordDao(), db.channelDao(), keyProtector)
            val transport = AndroidBleTransport(
                context = appContext,
                serviceUuid = config.serviceUuid,
            )
            val powerMonitor = AndroidDevicePowerMonitor(
                context = appContext,
                isServiceRunning = HawkNetService.isRunning,
            )
            val engine = MeshEngine(
                identity = identityStore.toPeerIdentity(),
                store = localStore,
                transport = transport,
                config = MeshEngineConfig(
                    relayBuffer = config.relayBuffer,
                    powerMode = config.powerMode,
                    relayRole = config.relayRole,
                ),
                onLog = { line -> Log.i(TAG, line) },
                powerStateProvider = powerMonitor,
            )
            return HawkNetClient(identityStore, engine)
        }
    }
}
