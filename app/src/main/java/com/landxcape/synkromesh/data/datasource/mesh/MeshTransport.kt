package com.landxcape.synkromesh.data.datasource.mesh

import com.landxcape.synkromesh.domain.model.AudioPacket
import com.landxcape.synkromesh.domain.model.MeshPeer
import com.landxcape.synkromesh.domain.model.MeshState
import com.landxcape.synkromesh.domain.model.TransportMode
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class TransportSessionConfig(
    val mode: TransportMode,
    val callsign: String,
    val deviceId: String,
    val channel: Int,
    val packToken: String?,
    val appVersion: String
)

sealed interface TransportEvent {
    data class ProtocolVersionMismatch(val remoteVersion: Int, val senderId: String) : TransportEvent
    data class TransportFailure(val reason: String) : TransportEvent
    data class BandwidthChanged(val peerId: String, val quality: String) : TransportEvent
}

interface MeshTransport {
    val meshState: StateFlow<MeshState>
    val peersFlow: StateFlow<List<MeshPeer>>
    val incomingAudioFlow: SharedFlow<AudioPacket>
    val eventsFlow: SharedFlow<TransportEvent>

    suspend fun start(config: TransportSessionConfig): Result<Unit>
    suspend fun stop(): Result<Unit>
    fun sendAudioFrame(packet: AudioPacket)
    fun sendTelemetry(
        lat: Double,
        lon: Double,
        alt: Double,
        speedKmh: Float,
        bearingDegrees: Float,
        batteryPercent: Int
    )
}
