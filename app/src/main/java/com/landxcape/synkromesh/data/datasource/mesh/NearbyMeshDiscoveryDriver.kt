package com.landxcape.synkromesh.data.datasource.mesh

import android.content.Context
import android.os.SystemClock
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.BandwidthInfo
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.landxcape.synkromesh.BuildConfig
import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import com.landxcape.synkromesh.data.datasource.mesh.protocol.ReplayTracker
import com.landxcape.synkromesh.data.datasource.mesh.security.PayloadCipher
import com.landxcape.synkromesh.domain.model.AudioPacket
import com.landxcape.synkromesh.domain.model.MeshPeer
import com.landxcape.synkromesh.domain.model.MeshState
import com.landxcape.synkromesh.domain.model.TransportMode
import com.landxcape.synkromesh.util.DiagnosticsLogStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class NearbyMeshDiscoveryDriver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val locationDataSource: LocationTelemetryDataSource,
    private val diagnostics: DiagnosticsLogStore
) : MeshTransport {

    companion object {
        private const val TAG = "NearbyMesh"
        private const val SERVICE_PREFIX = "com.landxcape.synkromesh.v2"
        private const val AUDIO_BATCH_MAX_FRAMES = 2
        private const val AUDIO_BATCH_FLUSH_MS = 45L
        private const val HEARTBEAT_INTERVAL_MS = 2000L
        private const val RTT_PING_INTERVAL_MS = 3000L
        private const val RTT_PING_TTL_MS = 15_000L
        private const val SPEAKING_HOLD_MS = 450L
        private const val PEER_STALE_TIMEOUT_MS = 12_000L
        private val BACKOFF_STEPS_MS = longArrayOf(1000L, 2000L, 4000L, 8000L, 15000L)

        internal fun isDirectNeighborBindingPacket(
            mode: TransportMode,
            existingMappedDeviceId: String?,
            headerTtl: Int,
            body: PacketProtocolV2.PacketBody
        ): Boolean = when (mode) {
            TransportMode.NEARBY_CLUSTER -> true
            TransportMode.NEARBY_STAR_LEAD -> headerTtl == 2
            TransportMode.NEARBY_STAR_FOLLOWER ->
                existingMappedDeviceId?.startsWith("ep_") == true &&
                    body is PacketProtocolV2.PacketBody.Hello &&
                    body.role == TransportMode.NEARBY_STAR_LEAD.ordinal.toByte()
            TransportMode.HOTSPOT_UDP -> false
        }

        internal fun resolveHopCount(
            mode: TransportMode,
            directNeighborDeviceId: String?,
            senderId: String,
            body: PacketProtocolV2.PacketBody
        ): Int {
            if (mode != TransportMode.NEARBY_STAR_FOLLOWER) return 1
            if (directNeighborDeviceId != null && !directNeighborDeviceId.startsWith("ep_")) {
                return if (senderId == directNeighborDeviceId) 1 else 2
            }
            return if (body is PacketProtocolV2.PacketBody.Hello &&
                body.role == TransportMode.NEARBY_STAR_LEAD.ordinal.toByte()
            ) 1 else 2
        }

        internal fun makePingId(sessionId: Int, counter: Int): Int =
            (sessionId and 0xFFFF0000.toInt()) or (counter and 0xFFFF)

        internal fun matchSentPingRttMs(
            sentPings: Map<Int, Long>,
            pingId: Int,
            echoMonoMs: Long,
            nowMonoMs: Long
        ): Int? {
            val expectedSendMono = sentPings[pingId] ?: return null
            if (expectedSendMono != echoMonoMs) return null
            return (nowMonoMs - expectedSendMono).toInt().coerceIn(1, 10_000)
        }
    }

    private val client: ConnectionsClient by lazy {
        Nearby.getConnectionsClient(context)
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val payloadDispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SynkromeshNearbyRx").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val payloadScope = CoroutineScope(payloadDispatcher + SupervisorJob())
    private val lifecycleMutex = Mutex()
    private val batchLock = Any()
    private val audioDispatchLock = Any()

    private val _meshState = MutableStateFlow(MeshState.DISCONNECTED)
    override val meshState: StateFlow<MeshState> = _meshState.asStateFlow()

    private val _peersMap = ConcurrentHashMap<String, MeshPeer>()
    private val _peersFlow = MutableStateFlow<List<MeshPeer>>(emptyList())
    override val peersFlow: StateFlow<List<MeshPeer>> = _peersFlow.asStateFlow()

    private val _incomingAudioFlow = MutableSharedFlow<AudioPacket>(extraBufferCapacity = 64)
    override val incomingAudioFlow: SharedFlow<AudioPacket> = _incomingAudioFlow.asSharedFlow()

    private val _eventsFlow = MutableSharedFlow<TransportEvent>(extraBufferCapacity = 16)
    override val eventsFlow: SharedFlow<TransportEvent> = _eventsFlow.asSharedFlow()

    private val discoveredEndpoints = ConcurrentHashMap<String, DiscoveredEndpointInfo>()
    private val pendingEndpoints = ConcurrentHashMap.newKeySet<String>()
    private val initiatingDeviceIds = ConcurrentHashMap<String, String>()
    private val endpointRetryCounts = ConcurrentHashMap<String, Int>()
    private val connectedEndpoints = ConcurrentHashMap<String, String>()
    private val deviceToEndpoint = ConcurrentHashMap<String, String>()
    private val endpointCallsigns = ConcurrentHashMap<String, String>()
    private val lastAudioRxMono = ConcurrentHashMap<String, Long>()
    private val peerSessionIds = ConcurrentHashMap<String, Int>()
    private val sentPings = ConcurrentHashMap<Int, Long>()
    private val replayTracker = ReplayTracker()

    private val audioSeq = AtomicLong(0L)
    private val heartbeatSeq = AtomicLong(0L)
    private val helloSeq = AtomicLong(0L)
    private val pingSeq = AtomicLong(0L)
    private val pongSeq = AtomicLong(0L)
    private val pingCounter = AtomicInteger(0)

    private val outgoingBatch = ArrayList<ByteArray>(AUDIO_BATCH_MAX_FRAMES)
    private var batchFlushJob: Job? = null
    private var periodicJob: Job? = null
    private var reconnectJob: Job? = null

    @Volatile
    private var isRunning = false

    @Volatile
    private var currentConfig: TransportSessionConfig? = null

    @Volatile
    private var activeSessionId: Int = 0

    @Volatile
    private var activeKey: ByteArray? = null

    @Volatile
    private var activeServiceId: String = ""

    @Volatile
    private var activeStrategy: Strategy = Strategy.P2P_CLUSTER

    @Volatile
    private var reconnectAttempt = 0

    @Volatile
    var activePackToken: String? = null

    private val connectionLifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val rawName = info.endpointName
            val callsign = PacketProtocolV2.sanitizeCallsign(rawName.substringBefore("|"))
            val directDeviceId = rawName.substringAfter("|", "")
            endpointCallsigns[endpointId] = callsign
            if (directDeviceId.isNotBlank()) {
                initiatingDeviceIds[endpointId] = directDeviceId
            }

            client.acceptConnection(endpointId, payloadCallback)
                .addOnFailureListener { err ->
                    diagnostics.warn(TAG, "acceptConnection failed for $endpointId: ${err.message}")
                    pendingEndpoints.remove(endpointId)
                    initiatingDeviceIds.remove(endpointId)
                }
        }

        override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
            pendingEndpoints.remove(endpointId)
            val initiatedDeviceId = initiatingDeviceIds.remove(endpointId)
            if (resolution.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                reconnectAttempt = 0
                endpointRetryCounts.remove(endpointId)
                reconnectJob?.cancel()
                val resolvedId = initiatedDeviceId ?: "ep_$endpointId"
                connectedEndpoints[endpointId] = resolvedId
                if (initiatedDeviceId != null) {
                    deviceToEndpoint[initiatedDeviceId] = endpointId
                }
                _meshState.value = MeshState.CONNECTED
                diagnostics.info(TAG, "Connected to endpoint $endpointId (${endpointCallsigns[endpointId] ?: "unknown"})")
                sendHelloToEndpoint(endpointId)
            } else {
                diagnostics.warn(TAG, "Connection to $endpointId failed status=${resolution.status.statusCode}")
                if (isRunning && connectedEndpoints.isEmpty()) {
                    scheduleReconnect()
                } else if (isRunning && discoveredEndpoints.containsKey(endpointId)) {
                    scheduleEndpointRetry(endpointId)
                }
            }
        }

        override fun onDisconnected(endpointId: String) {
            pendingEndpoints.remove(endpointId)
            val deviceId = connectedEndpoints.remove(endpointId)
            endpointCallsigns.remove(endpointId)
            if (currentConfig?.mode == TransportMode.NEARBY_STAR_FOLLOWER) {
                if (connectedEndpoints.isEmpty()) {
                    connectedEndpoints.clear()
                    deviceToEndpoint.clear()
                    _peersMap.clear()
                    lastAudioRxMono.clear()
                    peerSessionIds.clear()
                    replayTracker.clear()
                }
            } else if (deviceId != null && deviceToEndpoint[deviceId] == endpointId) {
                deviceToEndpoint.remove(deviceId)
                _peersMap.remove(deviceId)
                lastAudioRxMono.remove(deviceId)
                peerSessionIds.remove(deviceId)
                replayTracker.evictSender(deviceId)
            }
            updatePeersList()
            diagnostics.warn(TAG, "Disconnected endpoint=$endpointId deviceId=$deviceId")
            if (isRunning && connectedEndpoints.isEmpty()) {
                sentPings.clear()
                _meshState.value = MeshState.SEARCHING
                scheduleReconnect()
            } else if (connectedEndpoints.isEmpty()) {
                sentPings.clear()
            }
        }

        override fun onBandwidthChanged(endpointId: String, bandwidthInfo: BandwidthInfo) {
            val qualityLabel = when (bandwidthInfo.quality) {
                BandwidthInfo.Quality.HIGH -> "HIGH"
                BandwidthInfo.Quality.MEDIUM -> "MEDIUM"
                BandwidthInfo.Quality.LOW -> "LOW"
                else -> "UNKNOWN"
            }
            val peerId = connectedEndpoints[endpointId] ?: endpointId
            diagnostics.info(TAG, "Bandwidth $peerId -> $qualityLabel")
            _eventsFlow.tryEmit(TransportEvent.BandwidthChanged(peerId, qualityLabel))
        }
    }

    private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            discoveredEndpoints[endpointId] = info
            if (!isRunning) return

            val cfg = currentConfig ?: return
            val rawName = info.endpointName
            val callsign = PacketProtocolV2.sanitizeCallsign(rawName.substringBefore("|"))
            val peerDeviceId = rawName.substringAfter("|", "")
            endpointCallsigns[endpointId] = callsign

            if (connectedEndpoints.containsKey(endpointId) || !pendingEndpoints.add(endpointId)) {
                return
            }

            val shouldInitiate = shouldInitiateFor(cfg, peerDeviceId)

            if (!shouldInitiate) {
                pendingEndpoints.remove(endpointId)
                return
            }

            val advertisedName = "${PacketProtocolV2.sanitizeCallsign(cfg.callsign)}|${cfg.deviceId}"
            client.requestConnection(advertisedName, endpointId, connectionLifecycleCallback)
                .addOnFailureListener { err ->
                    pendingEndpoints.remove(endpointId)
                    diagnostics.warn(TAG, "requestConnection failed for $endpointId: ${err.message}")
                    if (isRunning && connectedEndpoints.isEmpty()) {
                        scheduleReconnect()
                    } else if (isRunning && discoveredEndpoints.containsKey(endpointId)) {
                        scheduleEndpointRetry(endpointId)
                    }
                }
        }

        override fun onEndpointLost(endpointId: String) {
            discoveredEndpoints.remove(endpointId)
            pendingEndpoints.remove(endpointId)
            endpointRetryCounts.remove(endpointId)
        }
    }

    private fun shouldInitiateFor(cfg: TransportSessionConfig, peerDeviceId: String): Boolean {
        return when (cfg.mode) {
            TransportMode.NEARBY_STAR_FOLLOWER -> true
            TransportMode.NEARBY_STAR_LEAD -> false
            TransportMode.NEARBY_CLUSTER -> {
                if (peerDeviceId.isNotBlank() && cfg.deviceId.isNotBlank()) {
                    cfg.deviceId > peerDeviceId
                } else {
                    true
                }
            }
            TransportMode.HOTSPOT_UDP -> false
        }
    }

    private fun scheduleEndpointRetry(endpointId: String) {
        val count = endpointRetryCounts[endpointId] ?: 0
        if (count >= 3) return
        endpointRetryCounts[endpointId] = count + 1
        scope.launch {
            delay(2000L)
            if (!isRunning) return@launch
            val info = discoveredEndpoints[endpointId] ?: return@launch
            val cfg = currentConfig ?: return@launch
            val peerDeviceId = info.endpointName.substringAfter("|", "")
            if (!shouldInitiateFor(cfg, peerDeviceId)) return@launch
            if (connectedEndpoints.containsKey(endpointId) || !pendingEndpoints.add(endpointId)) return@launch
            val advertisedName = "${PacketProtocolV2.sanitizeCallsign(cfg.callsign)}|${cfg.deviceId}"
            client.requestConnection(advertisedName, endpointId, connectionLifecycleCallback)
                .addOnFailureListener { err ->
                    pendingEndpoints.remove(endpointId)
                    diagnostics.warn(TAG, "Retry requestConnection failed for $endpointId: ${err.message}")
                }
        }
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            if (payload.type != Payload.Type.BYTES) return
            val bytes = payload.asBytes() ?: return
            payloadScope.launch {
                handleIncomingBytes(endpointId, bytes)
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {}
    }

    override suspend fun start(config: TransportSessionConfig): Result<Unit> = lifecycleMutex.withLock {
        runCatching {
            stopInternal()
            currentConfig = config
            activePackToken = config.packToken
            activeSessionId = PacketProtocolV2.generateSessionId()
            audioSeq.set(0L)
            heartbeatSeq.set(0L)
            helloSeq.set(0L)
            pingSeq.set(0L)
            pongSeq.set(0L)
            reconnectAttempt = 0

            val isStarPrivate = config.mode == TransportMode.NEARBY_STAR_LEAD ||
                    config.mode == TransportMode.NEARBY_STAR_FOLLOWER
            val token = config.packToken

            activeStrategy = if (isStarPrivate) Strategy.P2P_STAR else Strategy.P2P_CLUSTER
            activeKey = if (isStarPrivate && !token.isNullOrBlank()) {
                PayloadCipher.derivePackKeyV2(token)
            } else {
                PayloadCipher.deriveOpenChannelKeyV2(config.channel)
            }
            activeServiceId = if (isStarPrivate && !token.isNullOrBlank()) {
                val shortHash = PayloadCipher.deriveServiceTagV2(token)
                "$SERVICE_PREFIX.pack.$shortHash"
            } else {
                "$SERVICE_PREFIX.open.ch${config.channel}"
            }

            isRunning = true
            _meshState.value = MeshState.SEARCHING
            startRadioEndpoints(config)
            locationDataSource.startLocationUpdates()
            startPeriodicJobs(config)
            diagnostics.info(TAG, "Started Nearby mode=${config.mode} service=$activeServiceId")
        }
    }

    private fun startRadioEndpoints(config: TransportSessionConfig) {
        val advertisedName = "${PacketProtocolV2.sanitizeCallsign(config.callsign)}|${config.deviceId}"
        val shouldAdvertise = config.mode == TransportMode.NEARBY_CLUSTER ||
                config.mode == TransportMode.NEARBY_STAR_LEAD
        val shouldDiscover = config.mode == TransportMode.NEARBY_CLUSTER ||
                config.mode == TransportMode.NEARBY_STAR_FOLLOWER

        if (shouldAdvertise) {
            val advOptions = AdvertisingOptions.Builder()
                .setStrategy(activeStrategy)
                .build()
            client.startAdvertising(advertisedName, activeServiceId, connectionLifecycleCallback, advOptions)
                .addOnFailureListener { err ->
                    diagnostics.error(TAG, "startAdvertising failed: ${err.message}", err)
                    _eventsFlow.tryEmit(TransportEvent.TransportFailure("Nearby advertising failed: ${err.message}"))
                    scheduleReconnect()
                }
        }

        if (shouldDiscover) {
            val discOptions = DiscoveryOptions.Builder()
                .setStrategy(activeStrategy)
                .build()
            client.startDiscovery(activeServiceId, endpointDiscoveryCallback, discOptions)
                .addOnFailureListener { err ->
                    diagnostics.error(TAG, "startDiscovery failed: ${err.message}", err)
                    _eventsFlow.tryEmit(TransportEvent.TransportFailure("Nearby discovery failed: ${err.message}"))
                    scheduleReconnect()
                }
        }
    }

    private fun scheduleReconnect() {
        val cfg = currentConfig ?: return
        if (!isRunning) return
        if (reconnectJob?.isActive == true) return
        val delayMs = BACKOFF_STEPS_MS[reconnectAttempt.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)]
        reconnectAttempt++
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!isRunning || connectedEndpoints.isNotEmpty()) return@launch
            diagnostics.info(TAG, "Attempting Nearby reconnect (attempt=$reconnectAttempt)")
            pendingEndpoints.clear()
            endpointRetryCounts.clear()
            if (cfg.mode == TransportMode.NEARBY_CLUSTER || cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER) {
                runCatching { client.stopDiscovery() }
            }
            if (cfg.mode == TransportMode.NEARBY_CLUSTER || cfg.mode == TransportMode.NEARBY_STAR_LEAD) {
                runCatching { client.stopAdvertising() }
            }
            delay(200L)
            if (isRunning && connectedEndpoints.isEmpty()) {
                startRadioEndpoints(cfg)
            }
        }
    }

    private fun startPeriodicJobs(config: TransportSessionConfig) {
        periodicJob?.cancel()
        periodicJob = scope.launch {
            launch {
                while (isActive && isRunning) {
                    delay(HEARTBEAT_INTERVAL_MS)
                    if (connectedEndpoints.isNotEmpty()) {
                        val loc = locationDataSource.currentLocation.value
                        val bat = loc?.batteryPercent ?: locationDataSource.getBatteryPercentage()
                        sendTelemetry(
                            lat = loc?.latitude ?: 0.0,
                            lon = loc?.longitude ?: 0.0,
                            alt = loc?.altitude ?: 0.0,
                            speedKmh = loc?.speedKmh ?: 0f,
                            bearingDegrees = loc?.bearingDegrees ?: 0f,
                            batteryPercent = bat
                        )
                    }
                    refreshSpeakingIdleFlags()
                }
            }
            launch {
                while (isActive && isRunning) {
                    delay(RTT_PING_INTERVAL_MS)
                    if (connectedEndpoints.isNotEmpty()) {
                        val key = activeKey ?: continue
                        val isPrivate = config.mode == TransportMode.NEARBY_STAR_LEAD ||
                                config.mode == TransportMode.NEARBY_STAR_FOLLOWER
                        val ttl = if (config.mode == TransportMode.NEARBY_STAR_FOLLOWER) 2 else 1
                        val pingId = makePingId(activeSessionId, pingCounter.incrementAndGet())
                        val sendMonoMs = SystemClock.elapsedRealtime()
                        sentPings[pingId] = sendMonoMs
                        sentPings.entries.removeIf { sendMonoMs - it.value > RTT_PING_TTL_MS }
                        val bytes = PacketProtocolV2.encode(
                            type = PacketProtocolV2.TYPE_RTT_PING,
                            ttl = ttl,
                            isPrivatePack = isPrivate,
                            sessionId = activeSessionId,
                            seq = pingSeq.incrementAndGet(),
                            senderId = config.deviceId,
                            key = key,
                            body = PacketProtocolV2.PacketBody.RttPing(pingId, sendMonoMs)
                        )
                        sendBytesToAllConnected(bytes)
                    }
                }
            }
        }
    }

    private fun refreshSpeakingIdleFlags() {
        val nowMono = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        var changed = false
        val iterator = _peersMap.entries.iterator()
        while (iterator.hasNext()) {
            val (deviceId, peer) = iterator.next()
            if (nowWall - peer.lastSeenTimestampMs > PEER_STALE_TIMEOUT_MS) {
                iterator.remove()
                lastAudioRxMono.remove(deviceId)
                peerSessionIds.remove(deviceId)
                replayTracker.evictSender(deviceId)
                changed = true
                continue
            }
            if (peer.isTransmitting) {
                val lastRx = lastAudioRxMono[deviceId] ?: 0L
                if (nowMono - lastRx > SPEAKING_HOLD_MS) {
                    _peersMap.computeIfPresent(deviceId) { _, current ->
                        current.copy(isTransmitting = false)
                    }
                    changed = true
                }
            }
        }
        if (changed) {
            updatePeersList()
        }
    }

    override fun sendAudioFrame(packet: AudioPacket) {
        val batchToSend: List<ByteArray>?
        synchronized(batchLock) {
            if (!isRunning || connectedEndpoints.isEmpty()) return
            outgoingBatch.add(packet.payload)
            if (outgoingBatch.size >= AUDIO_BATCH_MAX_FRAMES) {
                batchToSend = outgoingBatch.toList()
                outgoingBatch.clear()
                batchFlushJob?.cancel()
                batchFlushJob = null
            } else {
                batchToSend = null
                if (batchFlushJob?.isActive != true) {
                    batchFlushJob = scope.launch {
                        delay(AUDIO_BATCH_FLUSH_MS)
                        flushAudioBatch()
                    }
                }
            }
        }
        if (batchToSend != null) {
            dispatchAudioBatch(batchToSend)
        }
    }

    private fun flushAudioBatch() {
        val batchToSend = synchronized(batchLock) {
            if (!isRunning || outgoingBatch.isEmpty()) return
            val copy = outgoingBatch.toList()
            outgoingBatch.clear()
            copy
        }
        dispatchAudioBatch(batchToSend)
    }

    private fun dispatchAudioBatch(frames: List<ByteArray>) {
        synchronized(audioDispatchLock) {
            val cfg = currentConfig ?: return
            val key = activeKey ?: return
            if (!isRunning || connectedEndpoints.isEmpty()) return

            val isPrivate = cfg.mode == TransportMode.NEARBY_STAR_LEAD ||
                    cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER
            val ttl = if (cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER) 2 else 1

            val bytes = PacketProtocolV2.encode(
                type = PacketProtocolV2.TYPE_AUDIO_BATCH,
                ttl = ttl,
                isPrivatePack = isPrivate,
                sessionId = activeSessionId,
                seq = audioSeq.incrementAndGet(),
                senderId = cfg.deviceId,
                key = key,
                body = PacketProtocolV2.PacketBody.AudioBatch(frames)
            )
            sendBytesToAllConnected(bytes)
        }
    }

    override fun sendTelemetry(
        lat: Double,
        lon: Double,
        alt: Double,
        speedKmh: Float,
        bearingDegrees: Float,
        batteryPercent: Int
    ) {
        val cfg = currentConfig ?: return
        val key = activeKey ?: return
        if (!isRunning || connectedEndpoints.isEmpty()) return

        val isPrivate = cfg.mode == TransportMode.NEARBY_STAR_LEAD ||
                cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER
        val ttl = if (cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER) 2 else 1

        val bytes = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY,
            ttl = ttl,
            isPrivatePack = isPrivate,
            sessionId = activeSessionId,
            seq = heartbeatSeq.incrementAndGet(),
            senderId = cfg.deviceId,
            key = key,
            body = PacketProtocolV2.PacketBody.HeartbeatTelemetry(
                channel = cfg.channel,
                callsign = cfg.callsign,
                appVersion = cfg.appVersion.ifBlank { BuildConfig.VERSION_NAME },
                lat = lat,
                lon = lon,
                alt = alt,
                speedKmh = speedKmh,
                bearingDeg = bearingDegrees,
                batteryPercent = batteryPercent
            )
        )
        sendBytesToAllConnected(bytes)
    }

    private fun sendHelloToEndpoint(endpointId: String) {
        val cfg = currentConfig ?: return
        val key = activeKey ?: return
        val isPrivate = cfg.mode == TransportMode.NEARBY_STAR_LEAD ||
                cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER
        val ttl = if (cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER) 2 else 1

        val bytes = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_HELLO,
            ttl = ttl,
            isPrivatePack = isPrivate,
            sessionId = activeSessionId,
            seq = helloSeq.incrementAndGet(),
            senderId = cfg.deviceId,
            key = key,
            body = PacketProtocolV2.PacketBody.Hello(
                channel = cfg.channel,
                role = cfg.mode.ordinal.toByte(),
                callsign = cfg.callsign,
                appVersion = cfg.appVersion.ifBlank { BuildConfig.VERSION_NAME }
            )
        )
        client.sendPayload(endpointId, Payload.fromBytes(bytes))
            .addOnFailureListener { err ->
                diagnostics.warn(TAG, "sendHello failed to $endpointId: ${err.message}")
            }
    }

    private fun sendBytesToAllConnected(bytes: ByteArray) {
        val targets = connectedEndpoints.keys.toList()
        if (targets.isEmpty()) return
        client.sendPayload(targets, Payload.fromBytes(bytes))
            .addOnFailureListener { err ->
                diagnostics.warn(TAG, "sendPayload broadcast failed (${targets.size} targets): ${err.message}")
            }
    }

    private fun handleIncomingBytes(sourceEndpointId: String, rawBytes: ByteArray) {
        val cfg = currentConfig ?: return
        val key = activeKey ?: return

        when (val decoded = PacketProtocolV2.decode(rawBytes, key)) {
            is PacketProtocolV2.DecodeResult.VersionMismatch -> {
                diagnostics.warn(TAG, "Version mismatch from ${decoded.senderId}: v${decoded.remoteVersion}")
                _eventsFlow.tryEmit(TransportEvent.ProtocolVersionMismatch(decoded.remoteVersion, decoded.senderId))
                return
            }
            PacketProtocolV2.DecodeResult.AuthFailed, PacketProtocolV2.DecodeResult.Malformed -> {
                return
            }
            is PacketProtocolV2.DecodeResult.Success -> {
                val header = decoded.header
                val body = decoded.body
                val senderId = header.senderId
                if (senderId.isBlank() || senderId == cfg.deviceId) return

                if (!replayTracker.isAcceptable(senderId, header.sessionId, header.type, header.seq)) {
                    return
                }

                // Only update direct neighbor mapping; forwarded follower packets on a Follower must not overwrite Lead's endpointId
                val isDirectNeighborPacket = isDirectNeighborBindingPacket(
                    mode = cfg.mode,
                    existingMappedDeviceId = connectedEndpoints[sourceEndpointId],
                    headerTtl = header.ttl,
                    body = body
                )
                if (isDirectNeighborPacket) {
                    val prevDevice = connectedEndpoints[sourceEndpointId]
                    if (prevDevice != null && prevDevice != senderId && prevDevice.startsWith("ep_")) {
                        _peersMap.remove(prevDevice)
                    }
                    connectedEndpoints[sourceEndpointId] = senderId
                    deviceToEndpoint[senderId] = sourceEndpointId
                }

                peerSessionIds[senderId] = header.sessionId

                // P2P_STAR Lead Hub Fan-Out: forward verified follower packets to all other followers
                if (cfg.mode == TransportMode.NEARBY_STAR_LEAD) {
                    val forwarded = PacketProtocolV2.decrementTtlForForward(rawBytes)
                    if (forwarded != null) {
                        val otherEndpoints = connectedEndpoints.keys.filter { it != sourceEndpointId }
                        if (otherEndpoints.isNotEmpty()) {
                            client.sendPayload(otherEndpoints, Payload.fromBytes(forwarded))
                        }
                    }
                }

                val hopCount = resolveHopCount(
                    mode = cfg.mode,
                    directNeighborDeviceId = connectedEndpoints[sourceEndpointId],
                    senderId = senderId,
                    body = body
                )

                when (body) {
                    is PacketProtocolV2.PacketBody.AudioBatch -> {
                        val nowMs = System.currentTimeMillis()
                        lastAudioRxMono[senderId] = SystemClock.elapsedRealtime()
                        for ((idx, frame) in body.frames.withIndex()) {
                            _incomingAudioFlow.tryEmit(
                                AudioPacket(
                                    sequenceNumber = (header.seq * AUDIO_BATCH_MAX_FRAMES) + idx,
                                    senderId = senderId,
                                    timestampMs = nowMs,
                                    payload = frame
                                )
                            )
                        }
                        _peersMap.compute(senderId) { _, existing ->
                            (existing ?: MeshPeer(
                                id = senderId,
                                callsign = if (hopCount == 1) {
                                    endpointCallsigns[sourceEndpointId] ?: "Rider $senderId"
                                } else {
                                    "Rider $senderId"
                                }
                            )).copy(
                                isTransmitting = true,
                                hopCount = hopCount,
                                lastSeenTimestampMs = nowMs
                            )
                        }
                        updatePeersList()
                    }

                    is PacketProtocolV2.PacketBody.Hello -> {
                        if (body.channel != cfg.channel && cfg.mode == TransportMode.NEARBY_CLUSTER) return
                        val nowMs = System.currentTimeMillis()
                        _peersMap.compute(senderId) { _, existing ->
                            (existing ?: MeshPeer(id = senderId, callsign = body.callsign)).copy(
                                callsign = body.callsign,
                                hopCount = hopCount,
                                lastSeenTimestampMs = nowMs
                            )
                        }
                        updatePeersList()
                    }

                    is PacketProtocolV2.PacketBody.HeartbeatTelemetry -> {
                        if (body.channel != cfg.channel && cfg.mode == TransportMode.NEARBY_CLUSTER) return
                        val myLoc = locationDataSource.currentLocation.value
                        val hasPeerGps = body.lat != 0.0 || body.lon != 0.0
                        val (dist, relBearing) = if (myLoc != null && hasPeerGps) {
                            val d = LocationTelemetryDataSource.calculateHaversineDistanceMeters(
                                myLoc.latitude, myLoc.longitude, body.lat, body.lon
                            )
                            val peerBrg = LocationTelemetryDataSource.calculateBearingDegrees(
                                myLoc.latitude, myLoc.longitude, body.lat, body.lon
                            )
                            val rel = LocationTelemetryDataSource.calculateRelativeBearing(
                                myLoc.bearingDegrees, peerBrg
                            )
                            d to rel
                        } else {
                            null to null
                        }
                        val audioSid = peerSessionIds[senderId] ?: header.sessionId
                        val lossPct = replayTracker.getPacketLossPercent(
                            senderId,
                            audioSid,
                            PacketProtocolV2.TYPE_AUDIO_BATCH
                        )
                        val nowMono = SystemClock.elapsedRealtime()
                        val stillSpeaking = (nowMono - (lastAudioRxMono[senderId] ?: 0L)) <= SPEAKING_HOLD_MS
                        val nowMs = System.currentTimeMillis()
                        _peersMap.compute(senderId) { _, existing ->
                            (existing ?: MeshPeer(id = senderId, callsign = body.callsign)).copy(
                                callsign = body.callsign,
                                isTransmitting = stillSpeaking,
                                latitude = if (hasPeerGps) body.lat else existing?.latitude,
                                longitude = if (hasPeerGps) body.lon else existing?.longitude,
                                altitudeMeters = if (hasPeerGps) body.alt else existing?.altitudeMeters,
                                speedKmh = if (hasPeerGps) body.speedKmh else existing?.speedKmh,
                                bearingDegrees = if (hasPeerGps) body.bearingDeg else existing?.bearingDegrees,
                                batteryPercent = body.batteryPercent,
                                estimatedDistanceMeters = dist ?: existing?.estimatedDistanceMeters,
                                relativeBearingDegrees = relBearing ?: existing?.relativeBearingDegrees,
                                packetLossPercent = lossPct,
                                hopCount = hopCount,
                                lastSeenTimestampMs = nowMs
                            )
                        }
                        updatePeersList()
                    }

                    is PacketProtocolV2.PacketBody.RttPing -> {
                        val isPrivate = cfg.mode == TransportMode.NEARBY_STAR_LEAD ||
                                cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER
                        val pongTtl = if (cfg.mode == TransportMode.NEARBY_STAR_FOLLOWER && hopCount > 1) 2 else 1
                        val pong = PacketProtocolV2.encode(
                            type = PacketProtocolV2.TYPE_RTT_PONG,
                            ttl = pongTtl,
                            isPrivatePack = isPrivate,
                            sessionId = activeSessionId,
                            seq = pongSeq.incrementAndGet(),
                            senderId = cfg.deviceId,
                            key = key,
                            body = PacketProtocolV2.PacketBody.RttPong(
                                pingId = body.pingId,
                                echoMonoMs = body.sendMonoMs
                            )
                        )
                        client.sendPayload(sourceEndpointId, Payload.fromBytes(pong))
                    }

                    is PacketProtocolV2.PacketBody.RttPong -> {
                        val rtt = matchSentPingRttMs(
                            sentPings = sentPings,
                            pingId = body.pingId,
                            echoMonoMs = body.echoMonoMs,
                            nowMonoMs = SystemClock.elapsedRealtime()
                        ) ?: return
                        val nowMs = System.currentTimeMillis()
                        val updated = _peersMap.computeIfPresent(senderId) { _, existing ->
                            existing.copy(
                                rttMs = rtt,
                                lastSeenTimestampMs = nowMs
                            )
                        }
                        if (updated != null) {
                            updatePeersList()
                        }
                    }
                }
            }
        }
    }

    override suspend fun stop(): Result<Unit> = lifecycleMutex.withLock {
        runCatching {
            stopInternal()
        }
    }

    private fun stopInternal() {
        isRunning = false
        reconnectJob?.cancel()
        reconnectJob = null
        periodicJob?.cancel()
        periodicJob = null
        batchFlushJob?.cancel()
        batchFlushJob = null
        synchronized(batchLock) {
            outgoingBatch.clear()
        }
        locationDataSource.stopLocationUpdates()
        runCatching { client.stopAdvertising() }
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAllEndpoints() }
        discoveredEndpoints.clear()
        pendingEndpoints.clear()
        initiatingDeviceIds.clear()
        endpointRetryCounts.clear()
        connectedEndpoints.clear()
        deviceToEndpoint.clear()
        endpointCallsigns.clear()
        lastAudioRxMono.clear()
        peerSessionIds.clear()
        sentPings.clear()
        replayTracker.clear()
        _peersMap.clear()
        _peersFlow.value = emptyList()
        currentConfig = null
        activeKey = null
        _meshState.value = MeshState.DISCONNECTED
    }

    private fun updatePeersList() {
        _peersFlow.value = _peersMap.values.toList()
    }
}
