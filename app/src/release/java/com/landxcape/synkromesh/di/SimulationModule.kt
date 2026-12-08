package com.landxcape.synkromesh.di

import com.landxcape.synkromesh.domain.model.Rider
import com.landxcape.synkromesh.domain.simulation.RideSimulationBridge
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SimulationModule {

    @Provides
    @Singleton
    fun provideRideSimulationBridge(): RideSimulationBridge {
        return object : RideSimulationBridge {
            private val emptyBool = MutableStateFlow(false)
            private val emptyRiders = MutableStateFlow<List<Rider>>(emptyList())
            override val isSimulating: StateFlow<Boolean> = emptyBool.asStateFlow()
            override val simulatedRiders: StateFlow<List<Rider>> = emptyRiders.asStateFlow()
            override fun toggleSimulation() = Unit
            override fun stopSimulation() = Unit
        }
    }
}
