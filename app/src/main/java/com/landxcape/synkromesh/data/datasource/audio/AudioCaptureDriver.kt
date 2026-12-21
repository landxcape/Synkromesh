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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

@Singleton
class AudioCaptureDriver @Inject constructor() {

    private val captureLock = Any()
    @Volatile
    private var captureThread: Thread? = null
    private var audioRecord: AudioRecord? = null

    private var noiseSuppressor: NoiseSuppressor? = null
    private var automaticGainControl: AutomaticGainControl? = null
    private var echoCanceler: AcousticEchoCanceler? = null

    @Volatile
    var onCaptureError: ((String) -> Unit)? = null

    private val _pcmFrameFlow = MutableSharedFlow<ShortArray>(extraBufferCapacity = 8)
    val pcmFrameFlow: SharedFlow<ShortArray> = _pcmFrameFlow.asSharedFlow()

    private val _audioLevelFlow = MutableStateFlow(AudioLevel())
    val audioLevelFlow: StateFlow<AudioLevel> = _audioLevelFlow.asStateFlow()

    private val _isCapturing = MutableStateFlow(false)
    val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

    @SuppressLint("MissingPermission")
    fun startCapture(): Result<Unit> = runCatching {
        synchronized(captureLock) {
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
                releaseEffectsLocked()
                runCatching { record.release() }
                throw t
            }
            audioRecord = record
            _isCapturing.value = true

            val worker = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val sampleBuffer = ShortArray(OpusCodecEngine.FRAME_SIZE_SAMPLES)
                var consecutiveErrors = 0
                var samplesRead = 0
                while (_isCapturing.value && !Thread.currentThread().isInterrupted) {
                    val remaining = OpusCodecEngine.FRAME_SIZE_SAMPLES - samplesRead
                    val read = record.read(sampleBuffer, samplesRead, remaining)
                    if (read > 0) {
                        samplesRead += read
                        consecutiveErrors = 0
                        if (samplesRead == OpusCodecEngine.FRAME_SIZE_SAMPLES) {
                            val frameCopy = sampleBuffer.copyOf()
                            samplesRead = 0
                            _audioLevelFlow.value = computeAudioLevel(frameCopy)
                            _pcmFrameFlow.tryEmit(frameCopy)
                        }
                    } else {
                        consecutiveErrors++
                        if (consecutiveErrors >= 5) {
                            val stillExpected = _isCapturing.value
                            _isCapturing.value = false
                            if (stillExpected) {
                                onCaptureError?.invoke("Audio capture read failed ($read)")
                            }
                            break
                        }
                        runCatching { Thread.sleep(10L) }
                    }
                }
            }, "SynkromeshAudioCapture").apply {
                isDaemon = true
            }
            captureThread = worker
            worker.start()
        }
    }

    suspend fun stopCapture(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val threadToJoin: Thread?
            val recordToStop: AudioRecord?
            synchronized(captureLock) {
                _isCapturing.value = false
                threadToJoin = captureThread
                captureThread = null
                recordToStop = audioRecord
                audioRecord = null
            }

            // Stop AudioRecord first to unblock any blocking read() on a disconnecting BT SCO link.
            recordToStop?.let { record ->
                runCatching {
                    if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        record.stop()
                    }
                }
            }
            threadToJoin?.interrupt()
            threadToJoin?.join(1200L)

            synchronized(captureLock) {
                releaseEffectsLocked()
            }
            recordToStop?.let { record ->
                runCatching { record.release() }
            }
            _audioLevelFlow.value = AudioLevel()
        }
    }

    private fun releaseEffectsLocked() {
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
