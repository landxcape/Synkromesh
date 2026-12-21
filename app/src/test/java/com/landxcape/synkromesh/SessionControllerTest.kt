package com.landxcape.synkromesh

import app.cash.turbine.test
import com.landxcape.synkromesh.data.datasource.audio.FeedbackTone
import com.landxcape.synkromesh.data.datasource.mesh.TransportEvent
import com.landxcape.synkromesh.data.repository.IntercomRepositoryImpl
import com.landxcape.synkromesh.data.session.SessionController
import com.landxcape.synkromesh.domain.model.AudioLevel
import com.landxcape.synkromesh.domain.model.AudioPacket
import com.landxcape.synkromesh.domain.model.AudioRoutingState
import com.landxcape.synkromesh.domain.model.GroupingMode
import com.landxcape.synkromesh.domain.model.HelmetAcousticProfile
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.MeshPeer
import com.landxcape.synkromesh.domain.model.MeshState
import com.landxcape.synkromesh.domain.model.SessionError
import com.landxcape.synkromesh.domain.model.SessionPhase
import com.landxcape.synkromesh.domain.model.TransportMode
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.domain.repository.AudioEngineRepository
import com.landxcape.synkromesh.domain.repository.BluetoothScoRepository
import com.landxcape.synkromesh.domain.repository.MeshNetworkRepository
import com.landxcape.synkromesh.domain.session.DiagnosticsLogger
import com.landxcape.synkromesh.domain.session.FeedbackTonePlayer
import com.landxcape.synkromesh.domain.session.IntercomServiceController
import com.landxcape.synkromesh.domain.session.PreflightGateway
import com.landxcape.synkromesh.util.PreflightStatus
import com.landxcape.synkromesh.util.RideQrData
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionControllerTest {

    private class FakePreferences : AppPreferences {
        private val modeFlow = MutableStateFlow(IntercomMode.PUSH_TO_TALK)
        private val channelFlow = MutableStateFlow(1)
        override val callsignFlow = MutableStateFlow("LeadAlpha")
        override val defaultModeFlow = modeFlow
        override val rideChannelFlow = channelFlow
        override val vadThresholdFlow = MutableStateFlow(0.05f)
        override val opusBitrateFlow = MutableStateFlow(16)
        override val loudspeakerFlow = MutableStateFlow(true)
        override val helmetProfileFlow = MutableStateFlow(HelmetAcousticProfile.STANDARD_FLAT)
        override val speedGainEnabledFlow = MutableStateFlow(true)
        override suspend fun getDeviceId() = "dev12345"
        override suspend fun saveCallsign(callsign: String) = Result.success(Unit)
        override suspend fun saveDefaultMode(mode: IntercomMode): Result<Unit> { modeFlow.value = mode; return Result.success(Unit) }
        override suspend fun saveRideChannel(channel: Int): Result<Unit> { channelFlow.value = channel; return Result.success(Unit) }
        override suspend fun saveVadThreshold(threshold: Float) = Result.success(Unit)
        override suspend fun saveOpusBitrate(bitrate: Int) = Result.success(Unit)
        override suspend fun saveLoudspeaker(enabled: Boolean) = Result.success(Unit)
        override suspend fun saveHelmetProfile(profile: HelmetAcousticProfile) = Result.success(Unit)
        override suspend fun saveSpeedGainEnabled(enabled: Boolean) = Result.success(Unit)
    }

    private class FakeAudioEngine : AudioEngineRepository {
        var shouldFailStart = false
        var started = false
        var stopCalls = 0
        override fun observeMicAudioLevel(): Flow<AudioLevel> = MutableStateFlow(AudioLevel())
        override fun observeIsLoopbackActive(): Flow<Boolean> = MutableStateFlow(false)
        override fun observeIsAudioEngineActive(): Flow<Boolean> = MutableStateFlow(started)
        override fun observeOutgoingPackets(): Flow<AudioPacket> = MutableSharedFlow()
        override fun observeIsSpeakerphoneOn(): Flow<Boolean> = MutableStateFlow(true)
        override suspend fun startAudioEngine(): Result<Unit> {
            return if (shouldFailStart) Result.failure(IllegalStateException("AudioRecord init error"))
            else { started = true; Result.success(Unit) }
        }
        override suspend fun stopAudioEngine(): Result<Unit> {
            started = false
            stopCalls++
            return Result.success(Unit)
        }
        override suspend fun setLoopbackMode(enabled: Boolean) = Result.success(Unit)
        override suspend fun toggleLoopbackMode() = Result.success(false)
        override suspend fun setSpeakerphone(enabled: Boolean) = Result.success(Unit)
        override suspend fun toggleSpeakerphone() = Result.success(true)
        override suspend fun playIncomingPacket(packet: AudioPacket) = Result.success(Unit)
        override fun setMutedPeerIds(peerIds: Set<String>) = Unit
    }

    private class FakeMeshNetwork : MeshNetworkRepository {
        var shouldFailStart = false
        var lastToken: String? = null
        var lastMode: TransportMode? = null
        var lastChannel: Int? = null
        var stopCalls = 0
        var hotspotConnectCalls = 0
        val events = MutableSharedFlow<TransportEvent>(replay = 1, extraBufferCapacity = 8)
        override fun observeMeshState(): Flow<MeshState> = MutableStateFlow(MeshState.DISCONNECTED)
        override fun observePeers(): Flow<List<MeshPeer>> = MutableStateFlow(emptyList())
        override fun observeIncomingAudioPackets(): Flow<AudioPacket> = MutableSharedFlow()
        override fun observeTransportEvents(): Flow<TransportEvent> = events
        override fun observeIsHotspotActive(): Flow<Boolean> = MutableStateFlow(false)
        override fun observeIsHotspotStarting(): Flow<Boolean> = MutableStateFlow(false)
        override fun observeHotspotError(): Flow<String?> = MutableStateFlow(null)
        override fun observeHotspotSsid(): Flow<String?> = MutableStateFlow(null)
        override fun observeHotspotPassword(): Flow<String?> = MutableStateFlow(null)
        override suspend fun startMeshSession(callsign: String, channel: Int, transportMode: TransportMode): Result<Unit> {
            lastMode = transportMode
            lastChannel = channel
            return if (shouldFailStart) Result.failure(IllegalStateException("Nearby failed"))
            else Result.success(Unit)
        }
        override suspend fun stopMeshSession(): Result<Unit> { stopCalls++; return Result.success(Unit) }
        override suspend fun broadcastVoicePacket(packet: AudioPacket) = Result.success(Unit)
        override suspend fun broadcastTelemetry(latitude: Double, longitude: Double, altitude: Double, speedKmh: Float, bearingDegrees: Float, batteryPercent: Int) = Result.success(Unit)
        override suspend fun startLocalHotspot() = Result.success(Unit)
        override suspend fun stopLocalHotspot() = Result.success(Unit)
        override suspend fun toggleLocalHotspot() = Result.success(false)
        override suspend fun connectToLeadHotspot(ssid: String, password: String): Result<Unit> {
            hotspotConnectCalls++
            return Result.success(Unit)
        }
        override suspend fun disconnectLeadHotspot() = Result.success(Unit)
        override fun setPackToken(token: String?) { lastToken = token }
    }

    private class FakeScoRepo : BluetoothScoRepository {
        override fun observeAudioRouting(): Flow<AudioRoutingState> = MutableStateFlow(AudioRoutingState())
        override suspend fun startBluetoothSco() = Result.success(Unit)
        override suspend fun stopBluetoothSco() = Result.success(Unit)
    }

    private class FakePreflight(var ready: Boolean = true) : PreflightGateway {
        private val readyStatus = PreflightStatus(
            hasRecordAudio = true, hasBluetoothConnect = true, hasBluetoothScan = true,
            hasBluetoothAdvertise = true, hasNearbyWifiDevices = true, hasLocation = true,
            hasPostNotifications = true, isBluetoothEnabled = true, isWifiEnabled = true
        )
        private val unreadyStatus = PreflightStatus()
        private val _flow = MutableStateFlow(if (ready) readyStatus else unreadyStatus)
        override val statusFlow: StateFlow<PreflightStatus> = _flow
        override fun refresh() { _flow.value = if (ready) readyStatus else unreadyStatus }
        override fun getRequiredPermissions() = listOf("RECORD_AUDIO")
    }

    private class FakeServiceController : IntercomServiceController {
        var starts = 0
        var stops = 0
        override fun startIntercomService() { starts++ }
        override fun stopIntercomService() { stops++ }
    }

    private class FakeTonePlayer : FeedbackTonePlayer {
        val played = mutableListOf<FeedbackTone>()
        override fun playFeedbackTone(tone: FeedbackTone) { played.add(tone) }
    }

    private class FakeDiagnostics : DiagnosticsLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String, throwable: Throwable?) = Unit
    }

    private fun buildSubject(
        audio: FakeAudioEngine = FakeAudioEngine(),
        mesh: FakeMeshNetwork = FakeMeshNetwork(),
        preflight: FakePreflight = FakePreflight(true),
        svc: FakeServiceController = FakeServiceController()
    ): Triple<SessionController, IntercomRepositoryImpl, FakeServiceController> {
        val intercomRepo = IntercomRepositoryImpl(FakePreferences())
        val controller = SessionController(
            intercomRepository = intercomRepo,
            audioEngineRepository = audio,
            meshNetworkRepository = mesh,
            bluetoothScoRepository = FakeScoRepo(),
            preferences = FakePreferences(),
            preflightGateway = preflight,
            serviceController = svc,
            tonePlayer = FakeTonePlayer(),
            diagnostics = FakeDiagnostics()
        )
        return Triple(controller, intercomRepo, svc)
    }

    @Test
    fun `engageSession transitions Idle Preparing Active Stopping Idle cleanly`() = runTest {
        val (controller, _, svc) = buildSubject()
        controller.sessionPhase.test {
            assertEquals(SessionPhase.Idle, awaitItem())
            assertTrue(controller.engageSession())
            assertTrue(awaitItem() is SessionPhase.Preparing)
            assertTrue(awaitItem() is SessionPhase.Active)
            assertEquals(1, svc.starts)

            controller.standbySession()
            assertEquals(SessionPhase.Stopping, awaitItem())
            assertEquals(SessionPhase.Idle, awaitItem())
            assertEquals(1, svc.stops)
        }
    }

    @Test
    fun `preflight missing permissions blocks engageSession and emits MissingPermissions`() = runTest {
        val (controller, _, svc) = buildSubject(preflight = FakePreflight(ready = false))
        assertFalse(controller.engageSession())
        assertTrue(controller.sessionPhase.value is SessionPhase.Idle)
        assertTrue(controller.lastError.value is SessionError.MissingPermissions)
        assertEquals(0, svc.starts)
    }

    @Test
    fun `transport failure rolls back audio and intercom session cleanly`() = runTest {
        val audio = FakeAudioEngine()
        val mesh = FakeMeshNetwork().apply { shouldFailStart = true }
        val (controller, intercomRepo, svc) = buildSubject(audio = audio, mesh = mesh)

        assertFalse(controller.engageSession())
        assertTrue(controller.sessionPhase.value is SessionPhase.Failed)
        assertTrue(controller.lastError.value is SessionError.TransportFailed)
        assertFalse(audio.started)
        assertEquals(1, audio.stopCalls)
        assertFalse(intercomRepo.observeIsSessionActive().valueOrFalse())
        assertEquals(1, svc.starts)
        assertEquals(1, svc.stops)
    }

    @Test
    fun `QR scan JOIN pack preserves token and engages NEARBY_STAR_FOLLOWER`() = runTest {
        val mesh = FakeMeshNetwork()
        val (controller, _, _) = buildSubject(mesh = mesh)

        val qr = RideQrData(
            channel = 5,
            callsign = "ApexLead",
            ssid = "LeadSoftAp",
            password = "softap-pass",
            packToken = "secret123456",
            protocolVersion = com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2.PROTOCOL_VERSION.toInt()
        )
        assertTrue(controller.applyScannedQr(RideQrData.QrParseResult.Valid(qr)))
        assertEquals(0, mesh.hotspotConnectCalls)
        assertEquals(GroupingMode.JOIN, controller.groupingMode.value)
        assertEquals("secret123456", controller.activePackToken.value)
        assertEquals("ApexLead", controller.joinedLeadCallsign.value)

        assertTrue(controller.engageSession())
        assertEquals(TransportMode.NEARBY_STAR_FOLLOWER, mesh.lastMode)
        assertEquals("secret123456", mesh.lastToken)
        assertEquals(5, mesh.lastChannel)
    }

    @Test
    fun `transport failure event surfaces TransportFailed error`() = runTest {
        val mesh = FakeMeshNetwork()
        val (controller, _, _) = buildSubject(mesh = mesh)
        controller.lastError.test {
            assertEquals(null, awaitItem())
            mesh.events.emit(TransportEvent.TransportFailure("Nearby advertising failed"))
            val err = awaitItem()
            assertNotNull(err)
            assertTrue(err is SessionError.TransportFailed)
            assertEquals("Nearby advertising failed", (err as SessionError.TransportFailed).cause)
        }
    }

    @Test
    fun `protocol version mismatch event surfaces actionable error`() = runTest {
        val mesh = FakeMeshNetwork()
        val (controller, _, _) = buildSubject(mesh = mesh)
        controller.lastError.test {
            assertEquals(null, awaitItem())
            mesh.events.emit(TransportEvent.ProtocolVersionMismatch(remoteVersion = 1, senderId = "oldPeer"))
            val err = awaitItem()
            assertNotNull(err)
            assertTrue(err is SessionError.ProtocolVersionMismatch)
        }
    }

    private suspend fun Flow<Boolean>.valueOrFalse(): Boolean {
        var result = false
        val state = this as? StateFlow<Boolean>
        if (state != null) result = state.value
        return result
    }
}
