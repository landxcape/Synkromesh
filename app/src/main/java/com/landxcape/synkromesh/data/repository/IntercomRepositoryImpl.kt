package com.landxcape.synkromesh.data.repository

import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.Rider
import com.landxcape.synkromesh.domain.model.TransmissionState
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.domain.repository.IntercomRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class IntercomRepositoryImpl @Inject constructor(
    private val preferencesDataSource: AppPreferences
) : IntercomRepository {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val stateMutex = Mutex()

    private val _transmissionState = MutableStateFlow(TransmissionState.IDLE)
    private val _intercomMode = MutableStateFlow(IntercomMode.PUSH_TO_TALK)
    private val _isMuted = MutableStateFlow(false)
    private val _isSessionActive = MutableStateFlow(false)
    private val _connectedRiders = MutableStateFlow<List<Rider>>(emptyList())

    @Volatile
    private var isToggleLatched = false

    @Volatile
    private var isPttPressed = false

    @Volatile
    private var hasExplicitModeSelection = false

    init {
        scope.launch {
            preferencesDataSource.defaultModeFlow.collect { savedMode ->
                stateMutex.withLock {
                    if (!hasExplicitModeSelection) {
                        _intercomMode.value = savedMode
                        updateTransmissionState()
                    }
                }
            }
        }
    }

    override fun observeTransmissionState(): Flow<TransmissionState> = _transmissionState.asStateFlow()
    override fun observeIntercomMode(): Flow<IntercomMode> = _intercomMode.asStateFlow()
    override fun observeConnectedRiders(): Flow<List<Rider>> = _connectedRiders.asStateFlow()
    override fun observeIsMuted(): Flow<Boolean> = _isMuted.asStateFlow()
    override fun observeIsSessionActive(): Flow<Boolean> = _isSessionActive.asStateFlow()

    override suspend fun setIntercomMode(mode: IntercomMode): Result<Unit> = runCatching {
        stateMutex.withLock {
            hasExplicitModeSelection = true
            val previousMode = _intercomMode.value
            _intercomMode.value = mode

            if (!_isSessionActive.value) {
                isToggleLatched = false
                _transmissionState.value = TransmissionState.IDLE
            } else {
                when (mode) {
                    IntercomMode.ALWAYS_ON -> {
                        _transmissionState.value = if (_isMuted.value) TransmissionState.IDLE else TransmissionState.TRANSMITTING
                    }
                    IntercomMode.TOGGLE -> {
                        if (previousMode == IntercomMode.PUSH_TO_TALK && isPttPressed && !_isMuted.value) {
                            isToggleLatched = true
                            _transmissionState.value = TransmissionState.TRANSMITTING
                        } else {
                            isToggleLatched = false
                            _transmissionState.value = TransmissionState.IDLE
                        }
                    }
                    IntercomMode.PUSH_TO_TALK -> {
                        isToggleLatched = false
                        isPttPressed = false
                        _transmissionState.value = TransmissionState.IDLE
                    }
                }
            }
        }
        preferencesDataSource.saveDefaultMode(mode).getOrThrow()
    }

    override suspend fun setMicrophoneMute(muted: Boolean): Result<Unit> = runCatching {
        stateMutex.withLock {
            _isMuted.value = muted
            if (muted && _intercomMode.value == IntercomMode.TOGGLE) {
                isToggleLatched = false
            }
            updateTransmissionState()
        }
    }

    override suspend fun toggleMicrophoneMute(): Result<Boolean> = runCatching {
        stateMutex.withLock {
            if (!_isSessionActive.value) {
                val next = !_isMuted.value
                _isMuted.value = next
                _transmissionState.value = TransmissionState.IDLE
                return@withLock next
            }

            if (_intercomMode.value == IntercomMode.TOGGLE) {
                if (_isMuted.value) {
                    _isMuted.value = false
                    isToggleLatched = true
                    _transmissionState.value = TransmissionState.TRANSMITTING
                    false
                } else {
                    isToggleLatched = !isToggleLatched
                    _transmissionState.value = if (isToggleLatched) TransmissionState.TRANSMITTING else TransmissionState.IDLE
                    !isToggleLatched
                }
            } else {
                val next = !_isMuted.value
                _isMuted.value = next
                updateTransmissionState()
                next
            }
        }
    }

    override suspend fun handlePttPress(isPressed: Boolean): Result<Unit> = runCatching {
        stateMutex.withLock {
            isPttPressed = isPressed
            if (!_isSessionActive.value) {
                _transmissionState.value = TransmissionState.IDLE
                return@withLock
            }
            when (_intercomMode.value) {
                IntercomMode.PUSH_TO_TALK -> {
                    _transmissionState.value = if (isPressed && !_isMuted.value) TransmissionState.TRANSMITTING else TransmissionState.IDLE
                }
                IntercomMode.TOGGLE -> {
                    if (isPressed) {
                        if (_isMuted.value) {
                            _isMuted.value = false
                            isToggleLatched = true
                        } else {
                            isToggleLatched = !isToggleLatched
                        }
                        _transmissionState.value = if (isToggleLatched) TransmissionState.TRANSMITTING else TransmissionState.IDLE
                    }
                }
                IntercomMode.ALWAYS_ON -> Unit
            }
        }
    }

    override suspend fun startIntercomSession(): Result<Unit> = runCatching {
        stateMutex.withLock {
            _isSessionActive.value = true
            isToggleLatched = false
            isPttPressed = false
            updateTransmissionState()
        }
    }

    override suspend fun stopIntercomSession(): Result<Unit> = runCatching {
        stateMutex.withLock {
            _isSessionActive.value = false
            _isMuted.value = false
            isToggleLatched = false
            isPttPressed = false
            _transmissionState.value = TransmissionState.IDLE
        }
    }

    private fun updateTransmissionState() {
        if (!_isSessionActive.value) {
            _transmissionState.value = TransmissionState.IDLE
            return
        }
        when (_intercomMode.value) {
            IntercomMode.ALWAYS_ON -> {
                _transmissionState.value = if (_isMuted.value) TransmissionState.IDLE else TransmissionState.TRANSMITTING
            }
            IntercomMode.TOGGLE -> {
                _transmissionState.value = if (isToggleLatched && !_isMuted.value) TransmissionState.TRANSMITTING else TransmissionState.IDLE
            }
            IntercomMode.PUSH_TO_TALK -> {
                _transmissionState.value = if (isPttPressed && !_isMuted.value) TransmissionState.TRANSMITTING else TransmissionState.IDLE
            }
        }
    }
}
