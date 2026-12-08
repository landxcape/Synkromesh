package com.landxcape.synkromesh.di

import com.landxcape.synkromesh.data.datasource.mesh.simulator.VirtualRideSimulator
import com.landxcape.synkromesh.domain.simulation.RideSimulationBridge
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SimulationModule {

    @Binds
    @Singleton
    abstract fun bindRideSimulationBridge(
        impl: VirtualRideSimulator
    ): RideSimulationBridge
}
