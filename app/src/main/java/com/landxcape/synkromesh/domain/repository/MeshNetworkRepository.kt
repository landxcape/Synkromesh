package com.landxcape.synkromesh.domain.repository

import com.landxcape.synkromesh.data.datasource.mesh.TransportEvent
import com.landxcape.synkromesh.domain.model.AudioPacket
import com.landxcape.synkromesh.domain.model.MeshPeer
import com.landxcape.synkromesh.domain.model.MeshState
import com.landxcape.synkromesh.domain.model.TransportMode
import kotlinx.coroutines.flow.Flow

interface MeshNetworkRepository {
    fun observeMeshState(): Flow<MeshState>
    fun observePeers(): Flow<List<MeshPeer>>
    fun observeIncomingAudioPackets(): Flow<AudioPacket>
    fun observeTransportEvents(): Flow<TransportEvent>
    fun observeIsHotspotActive(): Flow<Boolean>
    fun observeIsHotspotStarting(): Flow<Boolean>
    fun observeHotspotError(): Flow<String?>
    fun observeHotspotSsid(): Flow<String?>
    fun observeHotspotPassword(): Flow<String?>

    suspend fun startMeshSession(
        callsign: String,
        channel: Int = 1,
        transportMode: TransportMode = TransportMode.NEARBY_CLUSTER
    ): Result<Unit>
    suspend fun stopMeshSession(): Result<Unit>
    suspend fun broadcastVoicePacket(packet: AudioPacket): Result<Unit>
    suspend fun broadcastTelemetry(
        latitude: Double,
        longitude: Double,
        altitude: Double = 0.0,
        speedKmh: Float = 0f,
        bearingDegrees: Float = 0f,
        batteryPercent: Int = 100
    ): Result<Unit>
    suspend fun startLocalHotspot(): Result<Unit>
    suspend fun stopLocalHotspot(): Result<Unit>
    suspend fun toggleLocalHotspot(): Result<Boolean>
    suspend fun connectToLeadHotspot(ssid: String, password: String): Result<Unit>
    suspend fun disconnectLeadHotspot(): Result<Unit>
    fun setPackToken(token: String?)
}
