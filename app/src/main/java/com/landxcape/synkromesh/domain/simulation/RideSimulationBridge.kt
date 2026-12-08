package com.landxcape.synkromesh.domain.simulation

import com.landxcape.synkromesh.domain.model.Rider
import kotlinx.coroutines.flow.StateFlow

interface RideSimulationBridge {
    val isSimulating: StateFlow<Boolean>
    val simulatedRiders: StateFlow<List<Rider>>
    fun toggleSimulation()
    fun stopSimulation()
}
