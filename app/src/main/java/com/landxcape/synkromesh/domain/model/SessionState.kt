package com.landxcape.synkromesh.domain.model

enum class GroupingMode {
    LEAD,
    JOIN,
    OPEN_MESH
}

sealed interface SessionError {
    data class MissingPermissions(val missing: List<String>) : SessionError
    data object RadiosDisabled : SessionError
    data class AudioEngineFailed(val cause: String) : SessionError
    data class TransportFailed(val cause: String) : SessionError
    data class ProtocolVersionMismatch(val remoteVersion: Int, val detail: String) : SessionError
    data class Timeout(val reason: String) : SessionError

    fun toDisplayMessage(): String = when (this) {
        is MissingPermissions -> "Grant required permissions before starting intercom."
        is RadiosDisabled -> "Turn on Bluetooth and Wi-Fi to engage intercom."
        is AudioEngineFailed -> "Audio startup failed: $cause"
        is TransportFailed -> cause
        is ProtocolVersionMismatch -> detail
        is Timeout -> reason
    }
}

sealed interface SessionPhase {
    data object Idle : SessionPhase
    data class Preparing(val step: String) : SessionPhase
    data class Active(
        val channel: Int,
        val callsign: String,
        val groupingMode: GroupingMode,
        val hasPackToken: Boolean,
        val sessionId: Int
    ) : SessionPhase
    data object Stopping : SessionPhase
    data class Failed(val error: SessionError) : SessionPhase
}
