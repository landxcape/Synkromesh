package com.landxcape.synkromesh.di

import com.landxcape.synkromesh.data.datasource.audio.AudioToneFeedbackGenerator
import com.landxcape.synkromesh.data.datasource.local.PreferencesDataSource
import com.landxcape.synkromesh.data.repository.AudioEngineRepositoryImpl
import com.landxcape.synkromesh.data.repository.BluetoothScoRepositoryImpl
import com.landxcape.synkromesh.data.repository.IntercomRepositoryImpl
import com.landxcape.synkromesh.data.repository.MeshNetworkRepositoryImpl
import com.landxcape.synkromesh.data.session.AndroidIntercomServiceController
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.domain.repository.AudioEngineRepository
import com.landxcape.synkromesh.domain.repository.BluetoothScoRepository
import com.landxcape.synkromesh.domain.repository.IntercomRepository
import com.landxcape.synkromesh.domain.repository.MeshNetworkRepository
import com.landxcape.synkromesh.domain.session.DiagnosticsLogger
import com.landxcape.synkromesh.domain.session.FeedbackTonePlayer
import com.landxcape.synkromesh.domain.session.IntercomServiceController
import com.landxcape.synkromesh.domain.session.PreflightGateway
import com.landxcape.synkromesh.util.DiagnosticsLogStore
import com.landxcape.synkromesh.util.HardwarePreflightManager
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindAppPreferences(
        impl: PreferencesDataSource
    ): AppPreferences

    @Binds
    @Singleton
    abstract fun bindPreflightGateway(
        impl: HardwarePreflightManager
    ): PreflightGateway

    @Binds
    @Singleton
    abstract fun bindIntercomServiceController(
        impl: AndroidIntercomServiceController
    ): IntercomServiceController

    @Binds
    @Singleton
    abstract fun bindFeedbackTonePlayer(
        impl: AudioToneFeedbackGenerator
    ): FeedbackTonePlayer

    @Binds
    @Singleton
    abstract fun bindDiagnosticsLogger(
        impl: DiagnosticsLogStore
    ): DiagnosticsLogger

    @Binds
    @Singleton
    abstract fun bindIntercomRepository(
        impl: IntercomRepositoryImpl
    ): IntercomRepository

    @Binds
    @Singleton
    abstract fun bindBluetoothScoRepository(
        impl: BluetoothScoRepositoryImpl
    ): BluetoothScoRepository

    @Binds
    @Singleton
    abstract fun bindAudioEngineRepository(
        impl: AudioEngineRepositoryImpl
    ): AudioEngineRepository

    @Binds
    @Singleton
    abstract fun bindMeshNetworkRepository(
        impl: MeshNetworkRepositoryImpl
    ): MeshNetworkRepository
}
