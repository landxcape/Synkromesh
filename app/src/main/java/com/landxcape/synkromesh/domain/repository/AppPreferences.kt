package com.landxcape.synkromesh.domain.repository

import com.landxcape.synkromesh.domain.model.HelmetAcousticProfile
import com.landxcape.synkromesh.domain.model.IntercomMode
import kotlinx.coroutines.flow.Flow

interface AppPreferences {
    val callsignFlow: Flow<String>
    val defaultModeFlow: Flow<IntercomMode>
    val rideChannelFlow: Flow<Int>
    val vadThresholdFlow: Flow<Float>
    val opusBitrateFlow: Flow<Int>
    val loudspeakerFlow: Flow<Boolean>
    val helmetProfileFlow: Flow<HelmetAcousticProfile>
    val speedGainEnabledFlow: Flow<Boolean>

    suspend fun getDeviceId(): String
    suspend fun saveCallsign(callsign: String): Result<Unit>
    suspend fun saveDefaultMode(mode: IntercomMode): Result<Unit>
    suspend fun saveRideChannel(channel: Int): Result<Unit>
    suspend fun saveVadThreshold(threshold: Float): Result<Unit>
    suspend fun saveOpusBitrate(bitrate: Int): Result<Unit>
    suspend fun saveLoudspeaker(enabled: Boolean): Result<Unit>
    suspend fun saveHelmetProfile(profile: HelmetAcousticProfile): Result<Unit>
    suspend fun saveSpeedGainEnabled(enabled: Boolean): Result<Unit>
}
