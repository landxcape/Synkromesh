package com.landxcape.synkromesh.data.datasource.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import com.landxcape.synkromesh.domain.model.AudioLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

@Singleton
class AudioCaptureDriver @Inject constructor() {

    private val captureScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var captureJob: Job? = null
    private var audioRecord: AudioRecord? = null

    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    private val _pcmFrameFlow = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
    val pcmFrameFlow: SharedFlow<ShortArray> = _pcmFrameFlow.asSharedFlow()

    private val _audioLevelFlow = MutableStateFlow(AudioLevel())
    val audioLevelFlow: StateFlow<AudioLevel> = _audioLevelFlow.asStateFlow()

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    @SuppressLint("MissingPermission")
    fun startCapture(): Result<Unit> = runCatching {
        if (_isCapturing.value) return@runCatching

        val minBufferSize = AudioRecord.getMinBufferSize(
            OpusCodecEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferSize <= 0) {
            error("AudioRecord minBufferSize invalid: $minBufferSize")
        }
        val bufferSize = max(minBufferSize, OpusCodecEngine.FRAME_SIZE_SAMPLES * 2 * 4)

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(OpusCodecEngine.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferSize)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            error("AudioRecord failed to initialize")
        }

        val sessionId = record.audioSessionId
        try {
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}

        try {
            if (AutomaticGainControl.isAvailable()) {
                automaticGainControl = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}

        try {
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        } catch (_: Exception) {}

        try {
            record.startRecording()
        } catch (t: Throwable) {
            releaseEffects()
            runCatching { record.release() }
            throw t
        }
        audioRecord = record
        _isCapturing.value = true

        captureJob = captureScope.launch {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val sampleBuffer = ShortArray(OpusCodecEngine.FRAME_SIZE_SAMPLES)
            var consecutiveErrors = 0
            while (isActive && _isCapturing.value) {
                var samplesRead = 0
                while (samplesRead < OpusCodecEngine.FRAME_SIZE_SAMPLES && isActive && _isCapturing.value) {
                    val read = record.read(
                        sampleBuffer,
                        samplesRead,
                        OpusCodecEngine.FRAME_SIZE_SAMPLES - samplesRead
                    )
                    if (read > 0) {
                        samplesRead += read
                        consecutiveErrors = 0
                    } else {
                        consecutiveErrors++
                        break
                    }
                }

                if (consecutiveErrors >= 5) {
                    _isCapturing.value = false
                    break
                }

                if (samplesRead == OpusCodecEngine.FRAME_SIZE_SAMPLES) {
                    val frameCopy = sampleBuffer.copyOf()
                    val level = computeAudioLevel(frameCopy)
                    _audioLevelFlow.value = level
                    _pcmFrameFlow.tryEmit(frameCopy)
                }
            }
        }
    }

    suspend fun stopCapture(): Result<Unit> = runCatching {
        _isCapturing.value = false
        val job = captureJob
        captureJob = null
        job?.cancel()
        if (job != null) {
            withTimeoutOrNull(400L) { job.join() }
        }

        releaseEffects()

        audioRecord?.run {
            runCatching {
                if (recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    stop()
                }
            }
            runCatching { release() }
        }
        audioRecord = null
        _audioLevelFlow.value = AudioLevel()
    }

    private fun releaseEffects() {
        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null
        runCatching { automaticGainControl?.release() }
        automaticGainControl = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
    }

    private fun computeAudioLevel(samples: ShortArray): AudioLevel {
        var sumSquares = 0.0
        for (sample in samples) {
            sumSquares += (sample * sample).toDouble()
        }
        val meanSquare = sumSquares / samples.size
        val rms = sqrt(meanSquare)
        if (rms <= 1.0) {
            return AudioLevel(rmsDb = -96f, normalizedLevel = 0.0f)
        }

        val db = (20.0 * log10(rms / 32767.0)).toFloat()
        // Map speech dynamic range [-55 dB (whisper) to -10 dB (loud)] into [0.0, 1.0]
        val normalized = min(1.0f, max(0.0f, (db + 55f) / 45f))
        return AudioLevel(rmsDb = db, normalizedLevel = normalized)
    }
}
