package com.landxcape.synkromesh.data.datasource.audio

import android.annotation.SuppressLint
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.landxcape.synkromesh.domain.model.AudioRoutingState
import com.landxcape.synkromesh.domain.model.AudioRoutingTarget
import com.landxcape.synkromesh.util.DiagnosticsLogStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudioRouteController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val diagnostics: DiagnosticsLogStore
) {

    companion object {
        private const val TAG = "AudioRouteController"
        private val RETRY_BACKOFF_MS = longArrayOf(1000L, 2000L, 4000L)
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private val routeLock = Any()

    private val _routingState = MutableStateFlow(
        AudioRoutingState(
            activeTarget = AudioRoutingTarget.DEVICE_SPEAKER,
            isScoConnected = false,
            connectedDeviceName = null
        )
    )
    val routingState: StateFlow<AudioRoutingState> = _routingState.asStateFlow()

    private val _isSpeakerphonePreferred = MutableStateFlow(true)
    val isSpeakerphonePreferred: StateFlow<Boolean> = _isSpeakerphonePreferred.asStateFlow()

    private val _volumeMultiplier = MutableStateFlow(1.0f)
    val volumeMultiplier: StateFlow<Float> = _volumeMultiplier.asStateFlow()

    private val _isAudioFocusLost = MutableStateFlow(false)
    val isAudioFocusLost: StateFlow<Boolean> = _isAudioFocusLost.asStateFlow()

    @Volatile
    private var isInCommunicationSession = false

    @Volatile
    private var isScoRequested = false

    @Volatile
    private var activeLegacyHeadsetAddress: String? = null

    private var retryCount = 0
    private var retryJob: Job? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var focusAttributes: AudioAttributes? = null

    private var isLegacyReceiverRegistered = false
    private var deviceExecutor: ExecutorService? = null
    private var modernCommListener: AudioManager.OnCommunicationDeviceChangedListener? = null
    private var audioDeviceCallback: AudioDeviceCallback? = null

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                _isAudioFocusLost.value = false
                _volumeMultiplier.value = 1.0f
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                _volumeMultiplier.value = 0.5f
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                _volumeMultiplier.value = 0.0f
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                _isAudioFocusLost.value = true
                _volumeMultiplier.value = 0.0f
                diagnostics.warn(TAG, "Audio focus lost permanently")
            }
        }
    }

    private val legacyScoReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
            when (intent?.action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val state = intent.getIntExtra(
                        AudioManager.EXTRA_SCO_AUDIO_STATE,
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                    )
                    when (state) {
                        AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                            synchronized(routeLock) {
                                retryCount = 0
                                retryJob?.cancel()
                                @Suppress("DEPRECATION")
                                audioManager.isBluetoothScoOn = true
                                _routingState.value = AudioRoutingState(
                                    activeTarget = AudioRoutingTarget.BLUETOOTH_SCO_HEADSET,
                                    isScoConnected = true,
                                    connectedDeviceName = "Bluetooth Helmet Headset"
                                )
                            }
                            diagnostics.info(TAG, "Legacy SCO connected")
                        }
                        AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                            synchronized(routeLock) {
                                @Suppress("DEPRECATION")
                                audioManager.isBluetoothScoOn = false
                                _routingState.value = AudioRoutingState(
                                    activeTarget = defaultLocalTarget(),
                                    isScoConnected = false,
                                    connectedDeviceName = null
                                )
                                if (isScoRequested) {
                                    scheduleLegacyScoRetryLocked()
                                } else {
                                    applyFallbackRouteIfInSession()
                                }
                            }
                        }
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    val device = getBluetoothDeviceExtra(intent)
                    val isAudioVideo = runCatching {
                        device?.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO
                    }.getOrDefault(false)
                    if (isScoRequested && device != null && isAudioVideo) {
                        synchronized(routeLock) {
                            activeLegacyHeadsetAddress = device.address
                            retryCount = 0
                            runCatching { startScoInternalLocked(resetRetry = true) }
                        }
                    }
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = getBluetoothDeviceExtra(intent)
                    synchronized(routeLock) {
                        val activeAddr = activeLegacyHeadsetAddress
                        if (activeAddr != null && device?.address != null && device.address != activeAddr) {
                            return
                        }
                        if (_routingState.value.isScoConnected) {
                            activeLegacyHeadsetAddress = null
                            _routingState.value = AudioRoutingState(
                                activeTarget = defaultLocalTarget(),
                                isScoConnected = false,
                                connectedDeviceName = null
                            )
                            applyFallbackRouteIfInSession()
                        }
                    }
                }
            }
        }
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            setupModernCallbacks()
        } else {
            registerLegacyReceiver()
        }
    }

    fun enterCommunicationSession(speakerphonePreferred: Boolean) {
        synchronized(routeLock) {
            isInCommunicationSession = true
            _isSpeakerphonePreferred.value = speakerphonePreferred
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            requestCommunicationFocus()
            if (!_routingState.value.isScoConnected && !isScoRequested) {
                applySpeakerphoneOrWiredRoute(speakerphonePreferred)
            }
        }
    }

    fun exitCommunicationSession() {
        synchronized(routeLock) {
            isInCommunicationSession = false
            abandonCommunicationFocus()
            _isAudioFocusLost.value = false
            _volumeMultiplier.value = 1.0f
            if (!isScoRequested && !_routingState.value.isScoConnected) {
                clearNonScoRouteAndResetMode()
            }
        }
    }

    fun reacquireAudioFocus() {
        synchronized(routeLock) {
            if (isInCommunicationSession) {
                requestCommunicationFocus()
            }
        }
    }

    fun setSpeakerphonePreferred(enabled: Boolean) {
        synchronized(routeLock) {
            _isSpeakerphonePreferred.value = enabled
            if (_routingState.value.isScoConnected) {
                return
            }
            if (isInCommunicationSession) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                applySpeakerphoneOrWiredRoute(enabled)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startSco(): Result<Unit> = runCatching {
        synchronized(routeLock) {
            startScoInternalLocked(resetRetry = true)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScoInternalLocked(resetRetry: Boolean) {
        isScoRequested = true
        if (resetRetry) {
            retryCount = 0
        }
        retryJob?.cancel()
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startModernSco()
        } else {
            startLegacySco()
        }
    }

    fun stopSco(): Result<Unit> = runCatching {
        synchronized(routeLock) {
            isScoRequested = false
            retryCount = 0
            retryJob?.cancel()
            activeLegacyHeadsetAddress = null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
            }
            if (isInCommunicationSession) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                applySpeakerphoneOrWiredRoute(_isSpeakerphonePreferred.value)
            } else {
                if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    audioManager.mode = AudioManager.MODE_NORMAL
                }
                _routingState.value = AudioRoutingState(
                    activeTarget = AudioRoutingTarget.DEVICE_SPEAKER,
                    isScoConnected = false,
                    connectedDeviceName = null
                )
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startModernSco() {
        val scoDevice = audioManager.availableCommunicationDevices.firstOrNull { isBluetoothCommDevice(it.type) }
        if (scoDevice == null) {
            isScoRequested = false
            if (isInCommunicationSession) {
                applySpeakerphoneOrWiredRoute(_isSpeakerphonePreferred.value)
            } else if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
            throw IllegalStateException("NO_BLUETOOTH_HEADSET_CONNECTED")
        }

        val accepted = audioManager.setCommunicationDevice(scoDevice)
        if (!accepted) {
            isScoRequested = false
            if (isInCommunicationSession) {
                applySpeakerphoneOrWiredRoute(_isSpeakerphonePreferred.value)
            } else if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
            throw IllegalStateException("Failed to route communication audio to Bluetooth device")
        }

        val currentComm = audioManager.communicationDevice
        val confirmedConnected = currentComm != null && isBluetoothCommDevice(currentComm.type)
        val deviceName = scoDevice.productName?.toString()?.ifBlank { null } ?: "Bluetooth Helmet Headset"
        if (confirmedConnected) {
            _routingState.value = AudioRoutingState(
                activeTarget = AudioRoutingTarget.BLUETOOTH_SCO_HEADSET,
                isScoConnected = true,
                connectedDeviceName = deviceName
            )
        }
        diagnostics.info(TAG, "Modern SCO requested for $deviceName (confirmed=$confirmedConnected)")
    }

    @Suppress("DEPRECATION")
    private fun startLegacySco() {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val hasBt = devices.any { isBluetoothCommDevice(it.type) }
        if (!hasBt) {
            isScoRequested = false
            if (!isInCommunicationSession && audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
            throw IllegalStateException("NO_BLUETOOTH_HEADSET_CONNECTED")
        }
        audioManager.isSpeakerphoneOn = false
        audioManager.startBluetoothSco()
    }

    private fun scheduleLegacyScoRetryLocked() {
        if (retryCount >= RETRY_BACKOFF_MS.size) {
            diagnostics.warn(TAG, "Legacy SCO retry limit reached")
            isScoRequested = false
            applyFallbackRouteIfInSession()
            return
        }
        val waitMs = RETRY_BACKOFF_MS[retryCount]
        retryCount++
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(waitMs)
            synchronized(routeLock) {
                if (isScoRequested && !_routingState.value.isScoConnected) {
                    runCatching { startScoInternalLocked(resetRetry = false) }
                        .onFailure { err ->
                            diagnostics.warn(TAG, "Legacy SCO retry failed: ${err.message}")
                            if (isScoRequested) {
                                scheduleLegacyScoRetryLocked()
                            }
                        }
                }
            }
        }
    }

    private fun applyFallbackRouteIfInSession() {
        if (isInCommunicationSession) {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            applySpeakerphoneOrWiredRoute(_isSpeakerphonePreferred.value)
        }
    }

    private fun applySpeakerphoneOrWiredRoute(speakerphonePreferred: Boolean) {
        val hasWired = hasWiredHeadsetOutput()
        if (hasWired) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val wired = audioManager.availableCommunicationDevices.firstOrNull { isWiredCommDevice(it.type) }
                if (wired != null) {
                    audioManager.setCommunicationDevice(wired)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            _routingState.value = AudioRoutingState(
                activeTarget = AudioRoutingTarget.WIRED_HEADSET,
                isScoConnected = false,
                connectedDeviceName = "Wired Headset"
            )
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (speakerphonePreferred) {
                val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                if (speaker != null) {
                    audioManager.setCommunicationDevice(speaker)
                }
            } else {
                audioManager.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speakerphonePreferred
        }
        _routingState.value = AudioRoutingState(
            activeTarget = AudioRoutingTarget.DEVICE_SPEAKER,
            isScoConnected = false,
            connectedDeviceName = if (!speakerphonePreferred && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "Earpiece" else null
        )
    }

    private fun clearNonScoRouteAndResetMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
        }
        audioManager.mode = AudioManager.MODE_NORMAL
        _routingState.value = AudioRoutingState(
            activeTarget = AudioRoutingTarget.DEVICE_SPEAKER,
            isScoConnected = false,
            connectedDeviceName = null
        )
    }

    private fun requestCommunicationFocus() {
        val attributes = focusAttributes ?: AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
            .also { focusAttributes = it }

        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        audioFocusRequest = request
        val result = audioManager.requestAudioFocus(request)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            _isAudioFocusLost.value = false
            _volumeMultiplier.value = 1.0f
        }
    }

    private fun abandonCommunicationFocus() {
        audioFocusRequest?.let { req ->
            audioManager.abandonAudioFocusRequest(req)
        }
        audioFocusRequest = null
    }

    private fun hasWiredHeadsetOutput(): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { isWiredCommDevice(it.type) }
    }

    private fun defaultLocalTarget(): AudioRoutingTarget {
        return if (hasWiredHeadsetOutput()) AudioRoutingTarget.WIRED_HEADSET else AudioRoutingTarget.DEVICE_SPEAKER
    }

    private fun isBluetoothCommDevice(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_HEARING_AID))
    }

    private fun isWiredCommDevice(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun setupModernCallbacks() {
        val executor = Executors.newSingleThreadExecutor()
        deviceExecutor = executor

        val commListener = AudioManager.OnCommunicationDeviceChangedListener { device ->
            scope.launch {
                synchronized(routeLock) {
                    when {
                        device != null && isBluetoothCommDevice(device.type) -> {
                            _routingState.value = AudioRoutingState(
                                activeTarget = AudioRoutingTarget.BLUETOOTH_SCO_HEADSET,
                                isScoConnected = true,
                                connectedDeviceName = device.productName?.toString()?.ifBlank { null } ?: "Bluetooth Helmet Headset"
                            )
                        }
                        device != null && isWiredCommDevice(device.type) -> {
                            _routingState.value = AudioRoutingState(
                                activeTarget = AudioRoutingTarget.WIRED_HEADSET,
                                isScoConnected = false,
                                connectedDeviceName = device.productName?.toString()?.ifBlank { null } ?: "Wired Headset"
                            )
                        }
                        else -> {
                            _routingState.value = AudioRoutingState(
                                activeTarget = defaultLocalTarget(),
                                isScoConnected = false,
                                connectedDeviceName = null
                            )
                        }
                    }
                }
            }
        }
        modernCommListener = commListener
        audioManager.addOnCommunicationDeviceChangedListener(executor, commListener)

        val devCallback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                val btAdded = addedDevices.firstOrNull { isBluetoothCommDevice(it.type) }
                if (btAdded != null) {
                    scope.launch {
                        synchronized(routeLock) {
                            if (isScoRequested && !_routingState.value.isScoConnected) {
                                runCatching { startScoInternalLocked(resetRetry = true) }
                            }
                        }
                    }
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                val btRemoved = removedDevices.any { isBluetoothCommDevice(it.type) }
                if (btRemoved) {
                    scope.launch {
                        synchronized(routeLock) {
                            if (_routingState.value.isScoConnected) {
                                val stillPresent = audioManager.availableCommunicationDevices.any { isBluetoothCommDevice(it.type) }
                                if (!stillPresent) {
                                    _routingState.value = AudioRoutingState(
                                        activeTarget = defaultLocalTarget(),
                                        isScoConnected = false,
                                        connectedDeviceName = null
                                    )
                                    applyFallbackRouteIfInSession()
                                }
                            }
                        }
                    }
                }
            }
        }
        audioDeviceCallback = devCallback
        audioManager.registerAudioDeviceCallback(devCallback, Handler(Looper.getMainLooper()))
    }

    private fun registerLegacyReceiver() {
        if (isLegacyReceiverRegistered) return
        val filter = IntentFilter().apply {
            @Suppress("DEPRECATION")
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(
            context,
            legacyScoReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        isLegacyReceiverRegistered = true
    }

    private fun getBluetoothDeviceExtra(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    fun release() {
        stopSco()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modernCommListener?.let {
                runCatching { audioManager.removeOnCommunicationDeviceChangedListener(it) }
            }
            modernCommListener = null
            audioDeviceCallback?.let {
                runCatching { audioManager.unregisterAudioDeviceCallback(it) }
            }
            audioDeviceCallback = null
        }
        deviceExecutor?.shutdownNow()
        deviceExecutor = null
        if (isLegacyReceiverRegistered) {
            runCatching { context.unregisterReceiver(legacyScoReceiver) }
            isLegacyReceiverRegistered = false
        }
    }
}
