package com.landxcape.synkromesh.data.repository

import com.landxcape.synkromesh.data.datasource.audio.AudioRouteController
import com.landxcape.synkromesh.domain.model.AudioRoutingState
import com.landxcape.synkromesh.domain.repository.BluetoothScoRepository
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BluetoothScoRepositoryImpl @Inject constructor(
    private val audioRouteController: AudioRouteController
) : BluetoothScoRepository {

    override fun observeAudioRouting(): Flow<AudioRoutingState> = audioRouteController.routingState

    override suspend fun startBluetoothSco(): Result<Unit> {
        return audioRouteController.startSco()
    }

    override suspend fun stopBluetoothSco(): Result<Unit> {
        return audioRouteController.stopSco()
    }
}
