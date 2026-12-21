package com.landxcape.synkromesh.data.datasource.audio

import android.os.SystemClock
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.data.datasource.mesh.LocationTelemetryDataSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Dynamic speed-adaptive acoustic volume boost controller that automatically
 * scales helmet audio output (+0 dB to +6 dB) to counteract aerodynamic wind
 * buffeting and high-speed engine noise.
 */
@Singleton
class SpeedAdaptiveGainController @Inject constructor(
    private val locationDataSource: LocationTelemetryDataSource,
    private val preferencesDataSource: AppPreferences
) {
    companion object {
        private const val ALPHA = 0.15f // EMA smoothing factor to suppress GPS jitter
        private const val STALE_SPEED_RESET_MS = 15_000L

        /**
         * Dynamic velocity gain curve:
         * - 0..20 km/h: 1.0x (0 dB, standstill / low speed)
         * - 20..45 km/h: 1.0x .. 1.4x (+3 dB, moderate speed)
         * - 45..70+ km/h: 1.4x .. 2.0x (+6 dB ceiling, open highway wind buffeting)
         */
        fun calculateSpeedGain(speedKmh: Float): Float {
            return when {
                speedKmh <= 20f -> 1.0f
                speedKmh <= 45f -> {
                    val fraction = (speedKmh - 20f) / (45f - 20f)
                    1.0f + (fraction * 0.4f) // Up to 1.4x (+3 dB)
                }
                speedKmh <= 70f -> {
                    val fraction = (speedKmh - 45f) / (70f - 45f)
                    1.4f + (fraction * 0.6f) // Up to 2.0x (+6 dB)
                }
                else -> 2.0f // Max ceiling: +6 dB
            }
        }

        @Deprecated("Use calculateSpeedGain", ReplaceWith("calculateSpeedGain(speedKmh)"))
        fun calculateNepaliGain(speedKmh: Float): Float = calculateSpeedGain(speedKmh)
    }

    private val controllerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val stateLock = Any()
    private val generation = AtomicLong(0L)
    private var trackingJob: Job? = null
    private var staleResetJob: Job? = null

    @Volatile
    private var smoothedSpeedKmh = 0f

    @Volatile
    private var lastFixMonoMs = 0L

    private val _gainFlow = MutableStateFlow(1.0f)
    val gainFlow: StateFlow<Float> = _gainFlow.asStateFlow()

    @Volatile
    var currentGain: Float = 1.0f
        private set

    fun start() {
        synchronized(stateLock) {
            if (trackingJob?.isActive == true) return
            val myGen = generation.incrementAndGet()
            lastFixMonoMs = SystemClock.elapsedRealtime()
            trackingJob = controllerScope.launch {
                combine(
                    locationDataSource.currentLocation,
                    preferencesDataSource.speedGainEnabledFlow
                ) { loc, isEnabled ->
                    Pair(loc, isEnabled)
                }.collect { (loc, isEnabled) ->
                    if (!isActive || generation.get() != myGen) return@collect
                    if (!isEnabled || loc == null) {
                        smoothedSpeedKmh = 0f
                        currentGain = 1.0f
                        _gainFlow.value = 1.0f
                        return@collect
                    }

                    lastFixMonoMs = SystemClock.elapsedRealtime()
                    val rawSpeed = loc.speedKmh.coerceAtLeast(0f)
                    val nextSmoothed = (ALPHA * rawSpeed) + ((1f - ALPHA) * smoothedSpeedKmh)
                    smoothedSpeedKmh = nextSmoothed

                    val calculatedGain = calculateSpeedGain(nextSmoothed)
                    if (generation.get() == myGen) {
                        currentGain = calculatedGain
                        _gainFlow.value = calculatedGain
                    }
                }
            }
            staleResetJob = controllerScope.launch {
                while (isActive && generation.get() == myGen) {
                    delay(5_000L)
                    if (generation.get() != myGen) break
                    if (SystemClock.elapsedRealtime() - lastFixMonoMs > STALE_SPEED_RESET_MS && currentGain > 1.0f) {
                        smoothedSpeedKmh = 0f
                        currentGain = 1.0f
                        _gainFlow.value = 1.0f
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(stateLock) {
            generation.incrementAndGet()
            trackingJob?.cancel()
            trackingJob = null
            staleResetJob?.cancel()
            staleResetJob = null
            smoothedSpeedKmh = 0f
            lastFixMonoMs = 0L
            currentGain = 1.0f
            _gainFlow.value = 1.0f
        }
    }
}
