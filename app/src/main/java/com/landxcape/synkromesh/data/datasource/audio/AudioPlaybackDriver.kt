package com.landxcape.synkromesh.data.datasource.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.max

@Singleton
class AudioPlaybackDriver @Inject constructor(
    private val speedAdaptiveGainController: SpeedAdaptiveGainController,
    private val audioRouteController: AudioRouteController
) {

    private val trackLock = Any()
    private var audioTrack: AudioTrack? = null
    private var pcmGainBuffer = ShortArray(2400)
    private var consecutiveWriteErrors = 0

    @Volatile
    var onPlaybackError: ((String) -> Unit)? = null

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    val isSpeakerphoneOn: StateFlow<Boolean> = audioRouteController.isSpeakerphonePreferred

    fun setSpeakerphone(enabled: Boolean) {
        audioRouteController.setSpeakerphonePreferred(enabled)
    }

    fun startPlayback(): Result<Unit> = runCatching {
        synchronized(trackLock) {
            if (_isPlaying.value) return@runCatching

            val minBufferSize = AudioTrack.getMinBufferSize(
                OpusCodecEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufferSize <= 0) {
                error("AudioTrack minBufferSize invalid: $minBufferSize")
            }
            val bufferSize = max(minBufferSize, OpusCodecEngine.FRAME_SIZE_SAMPLES * 2 * 4)

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(OpusCodecEngine.SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()

            val track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                error("AudioTrack failed to initialize")
            }

            audioRouteController.enterCommunicationSession(isSpeakerphoneOn.value)
            try {
                track.play()
                audioTrack = track
                consecutiveWriteErrors = 0
                _isPlaying.value = true
                speedAdaptiveGainController.start()
            } catch (t: Throwable) {
                runCatching { track.release() }
                audioRouteController.exitCommunicationSession()
                throw t
            }
        }
    }

    fun writePcm(samples: ShortArray): Int {
        synchronized(trackLock) {
            val track = audioTrack ?: return 0
            if (!_isPlaying.value) return 0

            val focusGain = audioRouteController.volumeMultiplier.value
            if (focusGain <= 0.0f) return samples.size

            val combinedGain = speedAdaptiveGainController.currentGain * focusGain
            val samplesToWrite = if (combinedGain < 0.99f || combinedGain > 1.01f) {
                if (pcmGainBuffer.size < samples.size) {
                    pcmGainBuffer = ShortArray(samples.size)
                }
                for (i in samples.indices) {
                    val amplified = (samples[i] * combinedGain).toInt()
                    pcmGainBuffer[i] = amplified.coerceIn(-32768, 32767).toShort()
                }
                pcmGainBuffer
            } else {
                samples
            }
            val written = track.write(samplesToWrite, 0, samples.size, AudioTrack.WRITE_NON_BLOCKING)
            if (written < 0) {
                consecutiveWriteErrors++
                if (written == AudioTrack.ERROR_DEAD_OBJECT || consecutiveWriteErrors >= 10) {
                    _isPlaying.value = false
                    onPlaybackError?.invoke("Audio playback write failed ($written)")
                }
            } else {
                consecutiveWriteErrors = 0
            }
            return written
        }
    }

    fun stopPlayback(): Result<Unit> = runCatching {
        synchronized(trackLock) {
            _isPlaying.value = false
            consecutiveWriteErrors = 0
            speedAdaptiveGainController.stop()
            audioTrack?.let { track ->
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        track.stop()
                    }
                }
                runCatching { track.release() }
            }
            audioTrack = null
            audioRouteController.exitCommunicationSession()
        }
    }
}
