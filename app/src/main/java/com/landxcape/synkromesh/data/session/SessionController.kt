package com.landxcape.synkromesh.data.session

import com.landxcape.synkromesh.BuildConfig
import com.landxcape.synkromesh.data.datasource.audio.FeedbackTone
import com.landxcape.synkromesh.data.datasource.mesh.TransportEvent
import com.landxcape.synkromesh.domain.model.GroupingMode
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.SessionError
import com.landxcape.synkromesh.domain.model.SessionPhase
import com.landxcape.synkromesh.domain.model.TransportMode
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.domain.repository.AudioEngineRepository
import com.landxcape.synkromesh.domain.repository.BluetoothScoRepository
import com.landxcape.synkromesh.domain.repository.IntercomRepository
import com.landxcape.synkromesh.domain.repository.MeshNetworkRepository
import com.landxcape.synkromesh.domain.session.DiagnosticsLogger
import com.landxcape.synkromesh.domain.session.FeedbackTonePlayer
import com.landxcape.synkromesh.domain.session.IntercomServiceController
import com.landxcape.synkromesh.domain.session.PreflightGateway
import com.landxcape.synkromesh.util.RideQrData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionController @Inject constructor(
    private val intercomRepository: IntercomRepository,
    private val audioEngineRepository: AudioEngineRepository,
    private val meshNetworkRepository: MeshNetworkRepository,
    private val bluetoothScoRepository: BluetoothScoRepository,
    private val preferences: AppPreferences,
    private val preflightGateway: PreflightGateway,
    private val serviceController: IntercomServiceController,
    private val tonePlayer: FeedbackTonePlayer,
    private val diagnostics: DiagnosticsLogger
) {
    companion object {
        private const val TAG = "SessionController"
    }

    private val controllerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val commandMutex = Mutex()
    private val random = SecureRandom()

    private val _sessionPhase = MutableStateFlow<SessionPhase>(SessionPhase.Idle)
    val sessionPhase: StateFlow<SessionPhase> = _sessionPhase.asStateFlow()

    private val _groupingMode = MutableStateFlow(GroupingMode.OPEN_MESH)
    val groupingMode: StateFlow<GroupingMode> = _groupingMode.asStateFlow()

    private val _leadPackToken = MutableStateFlow<String?>(null)
    val leadPackToken: StateFlow<String?> = _leadPackToken.asStateFlow()

    private val _joinedPackToken = MutableStateFlow<String?>(null)
    val joinedPackToken: StateFlow<String?> = _joinedPackToken.asStateFlow()

    private val _joinedLeadCallsign = MutableStateFlow<String?>(null)
    val joinedLeadCallsign: StateFlow<String?> = _joinedLeadCallsign.asStateFlow()

    private val _activePackToken = MutableStateFlow<String?>(null)
    val activePackToken: StateFlow<String?> = _activePackToken.asStateFlow()

    private val _lastError = MutableStateFlow<SessionError?>(null)
    val lastError: StateFlow<SessionError?> = _lastError.asStateFlow()

    init {
        controllerScope.launch {
            meshNetworkRepository.observeTransportEvents().collect { event ->
                when (event) {
                    is TransportEvent.ProtocolVersionMismatch -> {
                        val err = SessionError.ProtocolVersionMismatch(
                            remoteVersion = event.remoteVersion,
                            detail = "Peer ${event.senderId} is on protocol v${event.remoteVersion}; update both phones to v${BuildConfig.VERSION_NAME}."
                        )
                        _lastError.value = err
                    }
                    is TransportEvent.TransportFailure -> {
                        diagnostics.warn(TAG, "Transport failure event: ${event.reason}")
                        _lastError.value = SessionError.TransportFailed(event.reason)
                    }
                    is TransportEvent.BandwidthChanged -> Unit
                }
            }
        }
    }

    fun clearError() {
        _lastError.value = null
    }

    suspend fun selectGroupingMode(mode: GroupingMode) {
        commandMutex.withLock {
            _groupingMode.value = mode
            if (mode == GroupingMode.LEAD && _leadPackToken.value == null) {
                _leadPackToken.value = generatePackToken()
            }
            syncTokenToRepoLocked(mode)
        }
    }

    suspend fun regenerateLeadPackToken() {
        commandMutex.withLock {
            _leadPackToken.value = generatePackToken()
            if (_groupingMode.value == GroupingMode.LEAD) {
                syncTokenToRepoLocked(GroupingMode.LEAD)
            }
        }
    }

    suspend fun clearJoinedPack() {
        commandMutex.withLock {
            _joinedPackToken.value = null
            _joinedLeadCallsign.value = null
            if (_groupingMode.value == GroupingMode.JOIN) {
                syncTokenToRepoLocked(GroupingMode.JOIN)
            }
        }
    }

    suspend fun applyScannedQr(parseResult: RideQrData.QrParseResult): Boolean {
        return commandMutex.withLock {
            when (parseResult) {
                is RideQrData.QrParseResult.VersionMismatch -> {
                    _lastError.value = SessionError.ProtocolVersionMismatch(
                        remoteVersion = parseResult.foundVersion,
                        detail = "Incompatible QR (v${parseResult.foundVersion}). Update both phones to v${BuildConfig.VERSION_NAME}."
                    )
                    false
                }
                is RideQrData.QrParseResult.Invalid -> {
                    _lastError.value = SessionError.TransportFailed(parseResult.reason)
                    false
                }
                is RideQrData.QrParseResult.Valid -> {
                    val data = parseResult.data
                    preferences.saveRideChannel(data.channel)
                    if (!data.packToken.isNullOrBlank()) {
                        _joinedPackToken.value = data.packToken
                        _joinedLeadCallsign.value = data.callsign
                        _groupingMode.value = GroupingMode.JOIN
                    } else {
                        _joinedPackToken.value = null
                        _joinedLeadCallsign.value = data.callsign
                        _groupingMode.value = GroupingMode.OPEN_MESH
                    }
                    syncTokenToRepoLocked(_groupingMode.value)
                    true
                }
            }
        }
    }

    suspend fun engageSession(): Boolean = commandMutex.withLock {
        if (_sessionPhase.value is SessionPhase.Active || _sessionPhase.value is SessionPhase.Preparing) {
            return@withLock true
        }

        preflightGateway.refresh()
        val preflight = preflightGateway.statusFlow.value
        if (!preflight.areCriticalPermissionsGranted) {
            _lastError.value = SessionError.MissingPermissions(preflightGateway.getRequiredPermissions())
            return@withLock false
        }
        if (!preflight.areRadiosEnabled) {
            _lastError.value = SessionError.RadiosDisabled
            return@withLock false
        }

        val mode = _groupingMode.value
        if (mode == GroupingMode.JOIN && _joinedPackToken.value.isNullOrBlank()) {
            _lastError.value = SessionError.TransportFailed("Scan the Lead Rider's QR code before starting.")
            return@withLock false
        }

        syncTokenToRepoLocked(mode)
        _sessionPhase.value = SessionPhase.Preparing("Starting audio & mesh...")

        val callsign = preferences.callsignFlow.first()
        val channel = preferences.rideChannelFlow.first()
        val transportMode = mode.toTransportMode()
        val sessionId = random.nextInt()

        try {
            serviceController.startIntercomService()
        } catch (t: Throwable) {
            diagnostics.error(TAG, "Failed to start foreground service", t)
            val sessionErr = SessionError.TransportFailed("Unable to start background service: ${t.message}")
            _lastError.value = sessionErr
            _sessionPhase.value = SessionPhase.Failed(sessionErr)
            return@withLock false
        }

        var audioStarted = false
        try {
            intercomRepository.startIntercomSession().getOrThrow()
            audioEngineRepository.startAudioEngine().getOrThrow()
            audioStarted = true
            meshNetworkRepository.startMeshSession(callsign, channel, transportMode).getOrThrow()
        } catch (t: Throwable) {
            diagnostics.error(TAG, "engageSession failed; rolling back", t)
            withContext(NonCancellable) {
                runCatching { meshNetworkRepository.stopMeshSession() }
                runCatching { audioEngineRepository.stopAudioEngine() }
                runCatching { bluetoothScoRepository.stopBluetoothSco() }
                runCatching { intercomRepository.stopIntercomSession() }
                serviceController.stopIntercomService()
            }
            val sessionErr = if (audioStarted) {
                SessionError.TransportFailed(t.message ?: "Mesh startup failure")
            } else {
                SessionError.AudioEngineFailed(t.message ?: "Audio startup failure")
            }
            _lastError.value = sessionErr
            _sessionPhase.value = SessionPhase.Failed(sessionErr)
            return@withLock false
        }

        val talkMode = intercomRepository.observeIntercomMode().first()
        if (talkMode == IntercomMode.ALWAYS_ON) {
            tonePlayer.playFeedbackTone(FeedbackTone.MIC_OPEN)
        }
        _sessionPhase.value = SessionPhase.Active(
            channel = channel,
            callsign = callsign,
            groupingMode = mode,
            hasPackToken = _activePackToken.value != null,
            sessionId = sessionId
        )
        diagnostics.info(TAG, "Session active mode=$mode ch=$channel")
        true
    }

    suspend fun standbySession() {
        commandMutex.withLock {
            if (_sessionPhase.value is SessionPhase.Idle || _sessionPhase.value is SessionPhase.Stopping) {
                serviceController.stopIntercomService()
                return@withLock
            }
            _sessionPhase.value = SessionPhase.Stopping
            withContext(NonCancellable) {
                runCatching { meshNetworkRepository.stopMeshSession() }
                runCatching { audioEngineRepository.stopAudioEngine() }
                runCatching { bluetoothScoRepository.stopBluetoothSco() }
                runCatching { intercomRepository.stopIntercomSession() }
                serviceController.stopIntercomService()
            }
            _sessionPhase.value = SessionPhase.Idle
            diagnostics.info(TAG, "Session stopped (Idle)")
        }
    }

    suspend fun updateChannel(channel: Int) {
        commandMutex.withLock {
            val coerced = channel.coerceIn(1, 16)
            preferences.saveRideChannel(coerced)
            val currentPhase = _sessionPhase.value
            if (currentPhase is SessionPhase.Active && currentPhase.channel != coerced) {
                val callsign = preferences.callsignFlow.first()
                val mode = _groupingMode.value
                syncTokenToRepoLocked(mode)
                runCatching { meshNetworkRepository.stopMeshSession() }
                meshNetworkRepository.startMeshSession(callsign, coerced, mode.toTransportMode())
                    .onSuccess {
                        _sessionPhase.value = currentPhase.copy(channel = coerced, callsign = callsign)
                    }
                    .onFailure { err ->
                        val sessionErr = SessionError.TransportFailed("Channel switch failed: ${err.message}")
                        _lastError.value = sessionErr
                        _sessionPhase.value = SessionPhase.Failed(sessionErr)
                    }
            }
        }
    }

    private fun syncTokenToRepoLocked(mode: GroupingMode) {
        val token = when (mode) {
            GroupingMode.LEAD -> _leadPackToken.value
            GroupingMode.JOIN -> _joinedPackToken.value
            GroupingMode.OPEN_MESH -> null
        }
        _activePackToken.value = token
        meshNetworkRepository.setPackToken(token)
    }

    private fun generatePackToken(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun GroupingMode.toTransportMode(): TransportMode = when (this) {
        GroupingMode.OPEN_MESH -> TransportMode.NEARBY_CLUSTER
        GroupingMode.LEAD -> TransportMode.NEARBY_STAR_LEAD
        GroupingMode.JOIN -> TransportMode.NEARBY_STAR_FOLLOWER
    }
}
