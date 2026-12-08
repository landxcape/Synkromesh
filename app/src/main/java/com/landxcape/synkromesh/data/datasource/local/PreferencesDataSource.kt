package com.landxcape.synkromesh.data.datasource.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import com.landxcape.synkromesh.domain.model.HelmetAcousticProfile
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.repository.AppPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "synkromesh_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

@Singleton
class PreferencesDataSource @Inject constructor(
    @ApplicationContext private val context: Context
) : AppPreferences {
    private val keyDeviceId = stringPreferencesKey("device_unique_id")
    private val keyCallsign = stringPreferencesKey("rider_callsign")
    private val keyDefaultMode = stringPreferencesKey("default_intercom_mode")
    private val keyRideChannel = intPreferencesKey("ride_channel")
    private val keyVadThreshold = floatPreferencesKey("vad_threshold")
    private val keyOpusBitrate = intPreferencesKey("opus_bitrate_kbps")
    private val keyAutoConnect = booleanPreferencesKey("auto_connect_mesh")
    private val keyLoudspeaker = booleanPreferencesKey("loudspeaker_enabled")
    private val keyHelmetProfile = stringPreferencesKey("helmet_acoustic_profile")
    private val keySpeedGainEnabled = booleanPreferencesKey("speed_gain_enabled")

    private val deviceIdMutex = Mutex()

    @Volatile
    private var cachedDeviceId: String? = null

    private val safeData: Flow<Preferences> = context.dataStore.data.catch { err ->
        if (err is IOException) {
            emit(emptyPreferences())
        } else {
            throw err
        }
    }

    override suspend fun getDeviceId(): String {
        cachedDeviceId?.let { return it }
        return deviceIdMutex.withLock {
            cachedDeviceId?.let { return it }
            val existing = safeData.first()[keyDeviceId]
            if (!existing.isNullOrBlank()) {
                cachedDeviceId = existing
                return existing
            }
            val generated = UUID.randomUUID().toString().replace("-", "").take(8)
            context.dataStore.edit { it[keyDeviceId] = generated }
            cachedDeviceId = generated
            generated
        }
    }

    override val callsignFlow: Flow<String> = safeData.map { prefs ->
        PacketProtocolV2.sanitizeCallsign(prefs[keyCallsign] ?: "Rider 1")
    }

    override val defaultModeFlow: Flow<IntercomMode> = safeData.map { prefs ->
        val raw = prefs[keyDefaultMode] ?: IntercomMode.PUSH_TO_TALK.name
        runCatching { IntercomMode.valueOf(raw) }.getOrDefault(IntercomMode.PUSH_TO_TALK)
    }

    override val rideChannelFlow: Flow<Int> = safeData.map { prefs ->
        (prefs[keyRideChannel] ?: 1).coerceIn(1, 16)
    }

    override val vadThresholdFlow: Flow<Float> = safeData.map { prefs ->
        prefs[keyVadThreshold] ?: 0.05f
    }

    override val opusBitrateFlow: Flow<Int> = safeData.map { prefs ->
        prefs[keyOpusBitrate] ?: 16
    }

    val autoConnectFlow: Flow<Boolean> = safeData.map { prefs ->
        prefs[keyAutoConnect] ?: true
    }

    override val loudspeakerFlow: Flow<Boolean> = safeData.map { prefs ->
        prefs[keyLoudspeaker] ?: true
    }

    override val helmetProfileFlow: Flow<HelmetAcousticProfile> = safeData.map { prefs ->
        val raw = prefs[keyHelmetProfile] ?: HelmetAcousticProfile.STANDARD_FLAT.name
        runCatching { HelmetAcousticProfile.valueOf(raw) }.getOrDefault(HelmetAcousticProfile.STANDARD_FLAT)
    }

    override val speedGainEnabledFlow: Flow<Boolean> = safeData.map { prefs ->
        prefs[keySpeedGainEnabled] ?: true
    }

    override suspend fun saveCallsign(callsign: String): Result<Unit> = runCatching {
        val sanitized = PacketProtocolV2.sanitizeCallsign(callsign)
        context.dataStore.edit { prefs ->
            prefs[keyCallsign] = sanitized
        }
    }

    override suspend fun saveDefaultMode(mode: IntercomMode): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyDefaultMode] = mode.name
        }
    }

    override suspend fun saveRideChannel(channel: Int): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyRideChannel] = channel.coerceIn(1, 16)
        }
    }

    override suspend fun saveVadThreshold(threshold: Float): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyVadThreshold] = threshold.coerceIn(0.01f, 0.50f)
        }
    }

    override suspend fun saveOpusBitrate(bitrate: Int): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyOpusBitrate] = bitrate.coerceIn(8, 64)
        }
    }

    suspend fun saveAutoConnect(autoConnect: Boolean): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyAutoConnect] = autoConnect
        }
    }

    override suspend fun saveLoudspeaker(enabled: Boolean): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyLoudspeaker] = enabled
        }
    }

    override suspend fun saveHelmetProfile(profile: HelmetAcousticProfile): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keyHelmetProfile] = profile.name
            prefs[keyVadThreshold] = profile.vadThreshold
            prefs[keyOpusBitrate] = profile.opusBitrateKbps
        }
    }

    override suspend fun saveSpeedGainEnabled(enabled: Boolean): Result<Unit> = runCatching {
        context.dataStore.edit { prefs ->
            prefs[keySpeedGainEnabled] = enabled
        }
    }
}
