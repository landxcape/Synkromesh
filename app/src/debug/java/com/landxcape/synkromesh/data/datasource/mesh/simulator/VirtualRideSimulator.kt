package com.landxcape.synkromesh.data.datasource.mesh.simulator

import com.landxcape.synkromesh.domain.model.Rider
import com.landxcape.synkromesh.domain.simulation.RideSimulationBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.cos
import kotlin.math.sin

@Singleton
class VirtualRideSimulator @Inject constructor() : RideSimulationBridge {

    private val simScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var simJob: Job? = null

    private val _isSimulating = MutableStateFlow(false)
    override val isSimulating: StateFlow<Boolean> = _isSimulating.asStateFlow()

    private val _simulatedRiders = MutableStateFlow<List<Rider>>(emptyList())
    override val simulatedRiders: StateFlow<List<Rider>> = _simulatedRiders.asStateFlow()

    @Volatile
    private var step = 0

    override fun toggleSimulation() {
        if (_isSimulating.value) {
            stopSimulation()
        } else {
            startSimulation()
        }
    }

    fun startSimulation() {
        if (_isSimulating.value) return
        _isSimulating.value = true
        simJob = simScope.launch {
            var baseLat = 27.7172
            var baseLon = 85.3240
            var baseAlt = 1400.0

            while (isActive && _isSimulating.value) {
                step++

                val speedKmh = 25f + ((sin(step * 0.2) + 1.0) * 20.0).toFloat()

                baseLat += 0.00015 * cos(Math.toRadians(45.0))
                baseLon += 0.00015 * sin(Math.toRadians(45.0))
                baseAlt += (sin(step * 0.1) * 2.0)

                val apexLat = baseLat + 0.00040
                val apexLon = baseLon + 0.00035
                val isApexTalking = (step % 8 == 0 || step % 8 == 1)

                val apexLead = Rider(
                    id = "sim_apex_lead",
                    callsign = "Apex Lead",
                    isLocalUser = false,
                    isTransmitting = isApexTalking,
                    signalStrengthDbm = -58,
                    latencyMs = 18L,
                    estimatedDistanceMeters = 48f,
                    relativePosition = "Ahead • 12°",
                    relativeBearingDegrees = 12f,
                    altitudeMeters = baseAlt + 12.0,
                    speedKmh = speedKmh + 4f,
                    batteryPercent = 84,
                    packetLossPercent = 0.5f,
                    latitude = apexLat,
                    longitude = apexLon,
                    hopCount = 1
                )

                val midLat = baseLat + 0.00095
                val midLon = baseLon + 0.00085
                val midRelay = Rider(
                    id = "sim_mid_relay",
                    callsign = "Mid Relay",
                    isLocalUser = false,
                    isTransmitting = false,
                    signalStrengthDbm = -72,
                    latencyMs = 28L,
                    estimatedDistanceMeters = 112f,
                    relativePosition = "Ahead • 8°",
                    relativeBearingDegrees = 8f,
                    altitudeMeters = baseAlt + 6.0,
                    speedKmh = speedKmh + 1f,
                    batteryPercent = 71,
                    packetLossPercent = 1.2f,
                    latitude = midLat,
                    longitude = midLon,
                    hopCount = 1
                )

                val sweeperLat = baseLat - 0.00280
                val sweeperLon = baseLon - 0.00240
                val sweeperTail = Rider(
                    id = "sim_sweeper_tail",
                    callsign = "Sweeper Tail",
                    isLocalUser = false,
                    isTransmitting = false,
                    signalStrengthDbm = -88,
                    latencyMs = 45L,
                    estimatedDistanceMeters = 345f,
                    relativePosition = "Behind • 175°",
                    relativeBearingDegrees = 175f,
                    altitudeMeters = baseAlt - 15.0,
                    speedKmh = speedKmh - 3f,
                    batteryPercent = 38,
                    packetLossPercent = 3.5f,
                    latitude = sweeperLat,
                    longitude = sweeperLon,
                    hopCount = 2
                )

                _simulatedRiders.value = listOf(apexLead, midRelay, sweeperTail)
                delay(1500L)
            }
        }
    }

    override fun stopSimulation() {
        _isSimulating.value = false
        simJob?.cancel()
        simJob = null
        _simulatedRiders.value = emptyList()
        step = 0
    }
}
