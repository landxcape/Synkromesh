package com.landxcape.synkromesh

import com.landxcape.synkromesh.data.repository.IntercomRepositoryImpl
import com.landxcape.synkromesh.domain.model.HelmetAcousticProfile
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.TransmissionState
import com.landxcape.synkromesh.domain.repository.AppPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IntercomRepositoryImplTest {

    private class FakeAppPreferences : AppPreferences {
        private val modeFlow = MutableStateFlow(IntercomMode.PUSH_TO_TALK)
        override val callsignFlow: Flow<String> = MutableStateFlow("Tester")
        override val defaultModeFlow: Flow<IntercomMode> = modeFlow
        override val rideChannelFlow: Flow<Int> = MutableStateFlow(1)
        override val vadThresholdFlow: Flow<Float> = MutableStateFlow(0.05f)
        override val opusBitrateFlow: Flow<Int> = MutableStateFlow(16)
        override val loudspeakerFlow: Flow<Boolean> = MutableStateFlow(true)
        override val helmetProfileFlow: Flow<HelmetAcousticProfile> = MutableStateFlow(HelmetAcousticProfile.STANDARD_FLAT)
        override val speedGainEnabledFlow: Flow<Boolean> = MutableStateFlow(true)
        override suspend fun getDeviceId(): String = "testdev1"
        override suspend fun saveCallsign(callsign: String) = Result.success(Unit)
        override suspend fun saveDefaultMode(mode: IntercomMode): Result<Unit> {
            modeFlow.value = mode
            return Result.success(Unit)
        }
        override suspend fun saveRideChannel(channel: Int) = Result.success(Unit)
        override suspend fun saveVadThreshold(threshold: Float) = Result.success(Unit)
        override suspend fun saveOpusBitrate(bitrate: Int) = Result.success(Unit)
        override suspend fun saveLoudspeaker(enabled: Boolean) = Result.success(Unit)
        override suspend fun saveHelmetProfile(profile: HelmetAcousticProfile) = Result.success(Unit)
        override suspend fun saveSpeedGainEnabled(enabled: Boolean) = Result.success(Unit)
    }

    @Test
    fun `inactive session ignores PTT and never transmits`() = runTest {
        val repo = IntercomRepositoryImpl(FakeAppPreferences())
        repo.handlePttPress(true)
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())
    }

    @Test
    fun `mute in PTT then switch to TOGGLE recovers cleanly on toggle press`() = runTest {
        val repo = IntercomRepositoryImpl(FakeAppPreferences())
        repo.startIntercomSession()
        repo.setIntercomMode(IntercomMode.PUSH_TO_TALK)

        // Mute in PTT
        val muted = repo.toggleMicrophoneMute().getOrThrow()
        assertTrue(muted)
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())

        // Switch to TOGGLE while muted
        repo.setIntercomMode(IntercomMode.TOGGLE)
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())

        // Pressing toggle clears mute and latches ON instead of trapping the user muted
        val afterToggleMute = repo.toggleMicrophoneMute().getOrThrow()
        assertFalse(afterToggleMute)
        assertFalse(repo.observeIsMuted().first())
        assertEquals(TransmissionState.TRANSMITTING, repo.observeTransmissionState().first())
    }

    @Test
    fun `switching down from ALWAYS_ON or TOGGLE to PTT immediately stops transmission`() = runTest {
        val repo = IntercomRepositoryImpl(FakeAppPreferences())
        repo.startIntercomSession()

        repo.setIntercomMode(IntercomMode.ALWAYS_ON)
        assertEquals(TransmissionState.TRANSMITTING, repo.observeTransmissionState().first())

        repo.setIntercomMode(IntercomMode.PUSH_TO_TALK)
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())

        repo.setIntercomMode(IntercomMode.TOGGLE)
        repo.toggleMicrophoneMute()
        assertEquals(TransmissionState.TRANSMITTING, repo.observeTransmissionState().first())

        repo.setIntercomMode(IntercomMode.PUSH_TO_TALK)
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())

        repo.setIntercomMode(IntercomMode.TOGGLE)
        repo.handlePttPress(true)
        assertEquals(TransmissionState.TRANSMITTING, repo.observeTransmissionState().first())

        repo.setIntercomMode(IntercomMode.PUSH_TO_TALK)
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())
    }

    @Test
    fun `stopIntercomSession clears muted latch and PTT flags`() = runTest {
        val repo = IntercomRepositoryImpl(FakeAppPreferences())
        repo.startIntercomSession()
        repo.toggleMicrophoneMute()
        assertTrue(repo.observeIsMuted().first())

        repo.stopIntercomSession()
        assertFalse(repo.observeIsSessionActive().first())
        assertFalse(repo.observeIsMuted().first())
        assertEquals(TransmissionState.IDLE, repo.observeTransmissionState().first())
    }
}
