package com.landxcape.synkromesh.data.repository

import com.landxcape.synkromesh.BuildConfig
import com.landxcape.synkromesh.data.datasource.audio.TacticalVoiceCueEngine
import com.landxcape.synkromesh.data.datasource.mesh.LocalHotspotDriver
import com.landxcape.synkromesh.data.datasource.mesh.LocationTelemetryDataSource
import com.landxcape.synkromesh.data.datasource.mesh.NearbyMeshDiscoveryDriver
import com.landxcape.synkromesh.data.datasource.mesh.TransportEvent
import com.landxcape.synkromesh.data.datasource.mesh.TransportSessionConfig
import com.landxcape.synkromesh.data.datasource.mesh.UdpMeshSocketDriver
import com.landxcape.synkromesh.data.datasource.mesh.WifiHotspotClientDriver
import com.landxcape.synkromesh.domain.model.AudioPacket
import com.landxcape.synkromesh.domain.model.HotspotClientState
import com.landxcape.synkromesh.domain.model.MeshPeer
import com.landxcape.synkromesh.domain.model.MeshState
import com.landxcape.synkromesh.domain.model.TransportMode
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.domain.repository.AudioEngineRepository
import com.landxcape.synkromesh.domain.repository.MeshNetworkRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class MeshNetworkRepositoryImpl @Inject constructor(
    private val udpDriver: UdpMeshSocketDriver,
    private val nearbyDriver: NearbyMeshDiscoveryDriver,
    private val hotspotDriver: LocalHotspotDriver,
    private val wifiHotspotClientDriver: WifiHotspotClientDriver,
    private val locationDataSource: LocationTelemetryDataSource,
    private val audioEngineRepository: AudioEngineRepository,
    private val preferencesDataSource: AppPreferences,
    private val tacticalVoiceCueEngine: TacticalVoiceCueEngine
) : MeshNetworkRepository {

    private val meshScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val sessionMutex = Mutex()
    private var audioBridgeJob: Job? = null
    private var heartbeatJob: Job? = null
    private var reconnectMonitorJob: Job? = null

    @Volatile
    private var activePackToken: String? = null

    private val _activeTransportMode = MutableStateFlow(TransportMode.NEARBY_CLUSTER)

    override fun setPackToken(token: String?) {
        activePackToken = token
        udpDriver.activePackToken = token
        nearbyDriver.activePackToken = token
    }

    override fun observeMeshState(): Flow<MeshState> = combine(
        nearbyDriver.meshState,
        udpDriver.meshStateOrFallback(),
        _activeTransportMode
    ) { nearbyState, udpActive, mode ->
        when (mode) {
            TransportMode.HOTSPOT_UDP -> udpActive
            TransportMode.NEARBY_CLUSTER,
            TransportMode.NEARBY_STAR_LEAD,
            TransportMode.NEARBY_STAR_FOLLOWER -> nearbyState
        }
    }

    private fun UdpMeshSocketDriver.meshStateOrFallback(): Flow<MeshState> = combine(
        isSocketActive,
        udpPeersFlow
    ) { active, peers ->
        when {
            peers.isNotEmpty() -> MeshState.CONNECTED
            active -> MeshState.SEARCHING
            else -> MeshState.DISCONNECTED
        }
    }

    override fun observePeers(): Flow<List<MeshPeer>> = combine(
        nearbyDriver.peersFlow,
        udpDriver.udpPeersFlow,
        _activeTransportMode
    ) { nearbyPeers, udpPeers, mode ->
        if (mode == TransportMode.HOTSPOT_UDP) {
            udpPeers.distinctBy { it.id }
        } else {
            nearbyPeers.distinctBy { it.id }
        }
    }

    override fun observeIncomingAudioPackets(): Flow<AudioPacket> = merge(
        nearbyDriver.incomingAudioFlow,
        udpDriver.incomingAudioFlow
    )

    override fun observeTransportEvents(): Flow<TransportEvent> = nearbyDriver.eventsFlow

    override fun observeIsHotspotActive(): Flow<Boolean> = hotspotDriver.isHotspotActive
    override fun observeIsHotspotStarting(): Flow<Boolean> = hotspotDriver.isHotspotStarting
    override fun observeHotspotError(): Flow<String?> = hotspotDriver.hotspotError
    override fun observeHotspotSsid(): Flow<String?> = hotspotDriver.hotspotSsid
    override fun observeHotspotPassword(): Flow<String?> = hotspotDriver.hotspotPassword

    override suspend fun startMeshSession(
        callsign: String,
        channel: Int,
        transportMode: TransportMode
    ): Result<Unit> = sessionMutex.withLock {
        runCatching {
        stopActiveJobsOnly()
        _activeTransportMode.value = transportMode
        val deviceId = preferencesDataSource.getDeviceId()

        if (transportMode == TransportMode.HOTSPOT_UDP) {
            udpDriver.localDeviceId = deviceId
            udpDriver.localCallsign = callsign
            udpDriver.activeChannel = channel
            udpDriver.activePackToken = activePackToken

            val hotspotNet = wifiHotspotClientDriver.hotspotNetwork.value
            val subnetBroadcast = wifiHotspotClientDriver.subnetBroadcastIp.value
            udpDriver.setBroadcastTarget(subnetBroadcast)
            udpDriver.startSocket(hotspotNet).getOrThrow()
            locationDataSource.startLocationUpdates()

            audioBridgeJob = meshScope.launch {
                launch {
                    audioEngineRepository.observeOutgoingPackets().collect { outgoingPacket ->
                        udpDriver.sendPacket(outgoingPacket)
                    }
                }
                launch {
                    udpDriver.incomingAudioFlow.collect { incomingPacket ->
                        audioEngineRepository.playIncomingPacket(incomingPacket)
                    }
                }
            }

            heartbeatJob = meshScope.launch {
                while (true) {
                    delay(1500L)
                    val loc = locationDataSource.currentLocation.value
                    if (loc != null) {
                        udpDriver.sendHeartbeat(
                            lat = loc.latitude,
                            lon = loc.longitude,
                            alt = loc.altitude,
                            speedKmh = loc.speedKmh,
                            bearingDegrees = loc.bearingDegrees,
                            batteryPercent = loc.batteryPercent
                        )
                    } else {
                        udpDriver.sendHeartbeat(batteryPercent = locationDataSource.getBatteryPercentage())
                    }
                }
            }

            reconnectMonitorJob = meshScope.launch {
                launch {
                    wifiHotspotClientDriver.subnetBroadcastIp.collect { bcast ->
                        udpDriver.setBroadcastTarget(bcast)
                    }
                }
                launch {
                    wifiHotspotClientDriver.hotspotNetwork.collect { net ->
                        if (net != null) {
                            udpDriver.updateNetworkBinding(net)
                        }
                    }
                }
                launch {
                    var previousState: HotspotClientState? = null
                    wifiHotspotClientDriver.clientState.collect { state ->
                        if (previousState != null && previousState != state) {
                            if (state == HotspotClientState.RECONNECTING) {
                                tacticalVoiceCueEngine.announceMeshDisconnected()
                            } else if (state == HotspotClientState.CONNECTED) {
                                tacticalVoiceCueEngine.announceMeshReconnected()
                            }
                        }
                        previousState = state
                    }
                }
            }
        } else {
            val config = TransportSessionConfig(
                mode = transportMode,
                callsign = callsign,
                deviceId = deviceId,
                channel = channel,
                packToken = activePackToken,
                appVersion = BuildConfig.VERSION_NAME
            )
            nearbyDriver.start(config).getOrThrow()

            audioBridgeJob = meshScope.launch {
                launch {
                    audioEngineRepository.observeOutgoingPackets().collect { outgoingPacket ->
                        nearbyDriver.sendAudioFrame(outgoingPacket)
                    }
                }
                launch {
                    nearbyDriver.incomingAudioFlow.collect { incomingPacket ->
                        audioEngineRepository.playIncomingPacket(incomingPacket)
                    }
                }
            }
        }
    }
    }

    private fun stopActiveJobsOnly() {
        reconnectMonitorJob?.cancel()
        reconnectMonitorJob = null
        audioBridgeJob?.cancel()
        audioBridgeJob = null
        heartbeatJob?.cancel()
        heartbeatJob = null
    }

    override suspend fun stopMeshSession(): Result<Unit> = sessionMutex.withLock {
        runCatching {
            stopActiveJobsOnly()
            locationDataSource.stopLocationUpdates()
            val nearbyResult = runCatching { nearbyDriver.stop().getOrThrow() }
            udpDriver.setBroadcastTarget(null)
            val udpResult = runCatching { udpDriver.stopSocket().getOrThrow() }
            if (_activeTransportMode.value == TransportMode.HOTSPOT_UDP) {
                runCatching { wifiHotspotClientDriver.disconnect() }
                runCatching { hotspotDriver.stopLocalHotspot() }
            }
            nearbyResult.getOrThrow()
            udpResult.getOrThrow()
        }
    }

    override suspend fun connectToLeadHotspot(ssid: String, password: String): Result<Unit> {
        return wifiHotspotClientDriver.connectToHotspot(ssid, password)
    }

    override suspend fun disconnectLeadHotspot(): Result<Unit> {
        return wifiHotspotClientDriver.disconnect()
    }

    override suspend fun broadcastVoicePacket(packet: AudioPacket): Result<Unit> {
        if (_activeTransportMode.value == TransportMode.HOTSPOT_UDP) {
            udpDriver.sendPacket(packet)
        } else {
            nearbyDriver.sendAudioFrame(packet)
        }
        return Result.success(Unit)
    }

    override suspend fun broadcastTelemetry(
        latitude: Double,
        longitude: Double,
        altitude: Double,
        speedKmh: Float,
        bearingDegrees: Float,
        batteryPercent: Int
    ): Result<Unit> {
        if (_activeTransportMode.value == TransportMode.HOTSPOT_UDP) {
            udpDriver.sendHeartbeat(latitude, longitude, altitude, speedKmh, bearingDegrees, batteryPercent)
        } else {
            nearbyDriver.sendTelemetry(latitude, longitude, altitude, speedKmh, bearingDegrees, batteryPercent)
        }
        return Result.success(Unit)
    }

    override suspend fun startLocalHotspot(): Result<Unit> = hotspotDriver.startLocalHotspot()
    override suspend fun stopLocalHotspot(): Result<Unit> = hotspotDriver.stopLocalHotspot()

    override suspend fun toggleLocalHotspot(): Result<Boolean> = runCatching {
        if (hotspotDriver.isHotspotActive.value) {
            hotspotDriver.stopLocalHotspot().getOrThrow()
            false
        } else {
            hotspotDriver.startLocalHotspot().getOrThrow()
            true
        }
    }
}
