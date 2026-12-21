package com.landxcape.synkromesh.data.repository

import android.os.Process
import android.os.SystemClock
import com.landxcape.synkromesh.data.datasource.audio.AudioCaptureDriver
import com.landxcape.synkromesh.data.datasource.audio.AudioPlaybackDriver
import com.landxcape.synkromesh.data.datasource.audio.OpusCodecEngine
import com.landxcape.synkromesh.domain.model.AudioLevel
import com.landxcape.synkromesh.domain.model.AudioPacket
import com.landxcape.synkromesh.domain.model.IntercomMode
import com.landxcape.synkromesh.domain.model.TransmissionState
import com.landxcape.synkromesh.domain.repository.AppPreferences
import com.landxcape.synkromesh.domain.repository.AudioEngineRepository
import com.landxcape.synkromesh.domain.repository.IntercomRepository
import com.landxcape.synkromesh.util.DiagnosticsLogStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.math.sqrt

@Singleton
class AudioEngineRepositoryImpl @Inject constructor(
    private val captureDriver: AudioCaptureDriver,
    private val playbackDriver: AudioPlaybackDriver,
    private val codecEngine: OpusCodecEngine,
    private val preferencesDataSource: AppPreferences,
    private val intercomRepositoryProvider: Provider<IntercomRepository>,
    private val diagnostics: DiagnosticsLogStore
) : AudioEngineRepository {

    companion object {
        private const val TAG = "AudioEngine"
        private const val VAD_HANGOVER_MS = 300L
        private const val PREBUFFER_FRAMES = 2
        private const val MAX_PEER_JITTER_FRAMES = 6
        private const val MAX_CONSECUTIVE_PLC = 3
        private const val IDLE_PEER_EVICT_MS = 10_000L
        private const val LOCAL_LOOPBACK_KEY = "__local_loopback__"
    }

    private data class QueuedFrame(
        val seq: Long,
        val opusPayload: ByteArray
    )

    private data class PeerBuffer(
        val queue: ArrayList<QueuedFrame> = ArrayList(MAX_PEER_JITTER_FRAMES + 1),
        var prebuffering: Boolean = true,
        var consecutivePlc: Int = 0,
        var expectedNextSeq: Long? = null,
        var lastPacketMonoMs: Long = SystemClock.elapsedRealtime()
    )

    private val engineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycleMutex = Mutex()
    private var processingJob: Job? = null
    private var gatingJob: Job? = null
    private var configJob: Job? = null
    @Volatile
    private var mixerThread: Thread? = null
    private val sequenceCounter = AtomicLong(0)
    private val peerBuffers = ConcurrentHashMap<String, PeerBuffer>()
    private val canTransmit = AtomicBoolean(false)
    private val isSessionActiveFlag = AtomicBoolean(false)

    @Volatile
    private var vadThreshold: Float = 0.05f
    @Volatile
    private var activeMode: IntercomMode = IntercomMode.PUSH_TO_TALK
    @Volatile
    private var lastVoiceActivityMs: Long = 0L
    @Volatile
    private var mutedPeerIds: Set<String> = emptySet()

    private val _isLoopbackActive = MutableStateFlow(false)
    private val _isEngineActive = MutableStateFlow(false)
    private val _outgoingPackets = MutableSharedFlow<AudioPacket>(extraBufferCapacity = 32)

    @Volatile
    private var localDeviceIdCache: String = ""

    override fun observeMicAudioLevel(): Flow<AudioLevel> = captureDriver.audioLevelFlow
    override fun observeIsLoopbackActive(): Flow<Boolean> = _isLoopbackActive.asStateFlow()
    override fun observeIsAudioEngineActive(): Flow<Boolean> = _isEngineActive.asStateFlow()
    override fun observeOutgoingPackets(): Flow<AudioPacket> = _outgoingPackets.asSharedFlow()
    override fun observeIsSpeakerphoneOn(): Flow<Boolean> = playbackDriver.isSpeakerphoneOn

    override fun setMutedPeerIds(peerIds: Set<String>) {
        mutedPeerIds = peerIds
        for (mutedId in peerIds) {
            peerBuffers[mutedId]?.let { buf ->
                synchronized(buf) {
                    buf.queue.clear()
                    buf.prebuffering = true
                    buf.expectedNextSeq = null
                    buf.consecutivePlc = 0
                }
            }
        }
    }

    override suspend fun startAudioEngine(): Result<Unit> = lifecycleMutex.withLock {
        runCatching {
            if (_isEngineActive.value) return@runCatching

            localDeviceIdCache = preferencesDataSource.getDeviceId()
            val loudspeaker = preferencesDataSource.loudspeakerFlow.first()
            playbackDriver.setSpeakerphone(loudspeaker)
            captureDriver.onCaptureError = { msg -> diagnostics.warn(TAG, msg) }
            playbackDriver.onPlaybackError = { msg -> diagnostics.warn(TAG, msg) }

            playbackDriver.startPlayback().getOrThrow()
            try {
                captureDriver.startCapture().getOrThrow()
            } catch (t: Throwable) {
                playbackDriver.stopPlayback()
                throw t
            }
            _isEngineActive.value = true

            val intercomRepo = intercomRepositoryProvider.get()
            gatingJob?.cancel()
            gatingJob = engineScope.launch {
                combine(
                    intercomRepo.observeTransmissionState(),
                    intercomRepo.observeIsMuted(),
                    intercomRepo.observeIsSessionActive(),
                    intercomRepo.observeIntercomMode()
                ) { txState, isMuted, isSessionActive, mode ->
                    activeMode = mode
                    isSessionActiveFlag.set(isSessionActive)
                    if (isSessionActive && _isLoopbackActive.value) {
                        _isLoopbackActive.value = false
                    }
                    isSessionActive && txState == TransmissionState.TRANSMITTING && !isMuted
                }.collect { allowed ->
                    canTransmit.set(allowed)
                }
            }

            configJob?.cancel()
            configJob = engineScope.launch {
                launch {
                    preferencesDataSource.vadThresholdFlow.collect { threshold ->
                        vadThreshold = threshold
                    }
                }
                launch {
                    preferencesDataSource.opusBitrateFlow.collect { bitrateKbps ->
                        codecEngine.setBitrate(bitrateKbps * 1000)
                    }
                }
            }

            startMixerThread()

            processingJob?.cancel()
            processingJob = engineScope.launch {
                captureDriver.pcmFrameFlow.collect { pcmSamples ->
                    if (_isLoopbackActive.value && !isSessionActiveFlag.get()) {
                        val opusBytes = codecEngine.encode(pcmSamples) ?: return@collect
                        enqueuePeerFrame(LOCAL_LOOPBACK_KEY, sequenceCounter.incrementAndGet(), opusBytes)
                        return@collect
                    }

                    if (!canTransmit.get()) {
                        return@collect
                    }

                    if (activeMode == IntercomMode.ALWAYS_ON) {
                        val now = SystemClock.elapsedRealtime()
                        val level = captureDriver.audioLevelFlow.value.normalizedLevel
                        if (level >= vadThreshold) {
                            lastVoiceActivityMs = now
                        } else if (now - lastVoiceActivityMs > VAD_HANGOVER_MS) {
                            return@collect
                        }
                    }

                    val opusBytes = codecEngine.encode(pcmSamples) ?: return@collect

                    val packet = AudioPacket(
                        sequenceNumber = sequenceCounter.incrementAndGet(),
                        senderId = localDeviceIdCache,
                        timestampMs = System.currentTimeMillis(),
                        payload = opusBytes
                    )

                    _outgoingPackets.tryEmit(packet)
                }
            }
        }
    }

    private fun startMixerThread() {
        mixerThread?.interrupt()
        val worker = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            val mixAccumulator = IntArray(OpusCodecEngine.FRAME_SIZE_SAMPLES)
            val mixedFrame = ShortArray(OpusCodecEngine.FRAME_SIZE_SAMPLES)
            val activeFrames = ArrayList<ShortArray>(4)
            var nextTickMs = SystemClock.elapsedRealtime()

            while (_isEngineActive.value && !Thread.currentThread().isInterrupted) {
                val nowMono = SystemClock.elapsedRealtime()
                activeFrames.clear()

                val iterator = peerBuffers.entries.iterator()
                while (iterator.hasNext()) {
                    val (peerId, buf) = iterator.next()
                    var evict = false
                    var payloadToDecode: ByteArray? = null
                    var useFec = false
                    var usePlc = false

                    synchronized(buf) {
                        if (nowMono - buf.lastPacketMonoMs > IDLE_PEER_EVICT_MS && buf.queue.isEmpty()) {
                            evict = true
                        } else if (buf.prebuffering) {
                            if (buf.queue.size >= PREBUFFER_FRAMES) {
                                buf.prebuffering = false
                                buf.consecutivePlc = 0
                                val head = buf.queue.removeAt(0)
                                payloadToDecode = head.opusPayload
                                buf.expectedNextSeq = head.seq + 1L
                            }
                        } else if (buf.queue.isNotEmpty()) {
                            val head = buf.queue[0]
                            val expected = buf.expectedNextSeq
                            if (expected != null && head.seq == expected + 1L && peerId != LOCAL_LOOPBACK_KEY) {
                                // Single lost frame right before head: recover it using Opus in-band FEC.
                                payloadToDecode = head.opusPayload
                                useFec = true
                                buf.expectedNextSeq = head.seq
                                buf.consecutivePlc = 0
                            } else {
                                buf.queue.removeAt(0)
                                payloadToDecode = head.opusPayload
                                buf.expectedNextSeq = head.seq + 1L
                                buf.consecutivePlc = 0
                            }
                        } else if (peerId != LOCAL_LOOPBACK_KEY && buf.consecutivePlc < MAX_CONSECUTIVE_PLC) {
                            buf.consecutivePlc++
                            usePlc = true
                        } else {
                            buf.prebuffering = true
                            buf.expectedNextSeq = null
                        }
                    }

                    if (evict) {
                        iterator.remove()
                        codecEngine.removeDecoder(peerId)
                    } else if (payloadToDecode != null) {
                        codecEngine.decode(peerId, payloadToDecode, useFec = useFec)?.let {
                            activeFrames.add(it)
                        }
                    } else if (usePlc) {
                        codecEngine.decode(peerId, null, useFec = false)?.let {
                            activeFrames.add(it)
                        }
                    }
                }

                when (activeFrames.size) {
                    0 -> Unit
                    1 -> playbackDriver.writePcm(activeFrames[0])
                    else -> {
                        mixAccumulator.fill(0)
                        for (frame in activeFrames) {
                            val len = minOf(frame.size, mixAccumulator.size)
                            for (i in 0 until len) {
                                mixAccumulator[i] += frame[i].toInt()
                            }
                        }
                        val headroomScale = 1.0f / sqrt(activeFrames.size.toFloat())
                        for (i in mixedFrame.indices) {
                            mixedFrame[i] = (mixAccumulator[i] * headroomScale)
                                .toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                .toShort()
                        }
                        playbackDriver.writePcm(mixedFrame)
                    }
                }

                nextTickMs += OpusCodecEngine.FRAME_SIZE_MS
                val afterWork = SystemClock.elapsedRealtime()
                if (afterWork - nextTickMs > 100L) {
                    nextTickMs = afterWork
                }
                val sleepMs = nextTickMs - afterWork
                if (sleepMs > 0L) {
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "SynkromeshAudioMixer").apply {
            isDaemon = true
        }
        mixerThread = worker
        worker.start()
    }

    private fun enqueuePeerFrame(senderId: String, seq: Long, opusPayload: ByteArray) {
        val buf = peerBuffers.computeIfAbsent(senderId) { PeerBuffer() }
        synchronized(buf) {
            if (senderId != LOCAL_LOOPBACK_KEY && mutedPeerIds.contains(senderId)) {
                return
            }
            val expected = buf.expectedNextSeq
            if (expected != null && seq < expected) {
                // Late frame already played/concealed
                return
            }
            if (buf.queue.any { it.seq == seq }) {
                // Duplicate frame
                return
            }
            buf.lastPacketMonoMs = SystemClock.elapsedRealtime()
            val frame = QueuedFrame(seq = seq, opusPayload = opusPayload)
            val insertIdx = buf.queue.indexOfFirst { it.seq > seq }
            if (insertIdx == -1) {
                buf.queue.add(frame)
            } else {
                buf.queue.add(insertIdx, frame)
            }
            while (buf.queue.size > MAX_PEER_JITTER_FRAMES) {
                val dropped = buf.queue.removeAt(0)
                buf.expectedNextSeq = dropped.seq + 1L
            }
        }
    }

    override suspend fun stopAudioEngine(): Result<Unit> = lifecycleMutex.withLock {
        stopEngineInternal()
    }

    private suspend fun stopEngineInternal(): Result<Unit> = runCatching {
        _isEngineActive.value = false
        _isLoopbackActive.value = false
        canTransmit.set(false)
        captureDriver.onCaptureError = null
        playbackDriver.onPlaybackError = null
        gatingJob?.cancel()
        gatingJob = null
        configJob?.cancel()
        configJob = null
        mixerThread?.interrupt()
        mixerThread?.join(500L)
        mixerThread = null
        processingJob?.cancel()
        processingJob = null
        peerBuffers.clear()
        codecEngine.clearDecoders()

        val captureRes = captureDriver.stopCapture()
        val playbackRes = playbackDriver.stopPlayback()
        captureRes.getOrThrow()
        playbackRes.getOrThrow()
    }

    override suspend fun setLoopbackMode(enabled: Boolean): Result<Unit> {
        _isLoopbackActive.value = enabled
        return if (enabled) {
            if (!_isEngineActive.value) {
                startAudioEngine()
            } else {
                Result.success(Unit)
            }
        } else {
            peerBuffers.remove(LOCAL_LOOPBACK_KEY)
            codecEngine.removeDecoder(LOCAL_LOOPBACK_KEY)
            if (!isSessionActiveFlag.get() && _isEngineActive.value) {
                stopAudioEngine()
            } else {
                Result.success(Unit)
            }
        }
    }

    override suspend fun toggleLoopbackMode(): Result<Boolean> = runCatching {
        val next = !_isLoopbackActive.value
        setLoopbackMode(next).getOrThrow()
        next
    }

    override suspend fun setSpeakerphone(enabled: Boolean): Result<Unit> = runCatching {
        playbackDriver.setSpeakerphone(enabled)
        preferencesDataSource.saveLoudspeaker(enabled).getOrThrow()
    }

    override suspend fun toggleSpeakerphone(): Result<Boolean> = runCatching {
        val next = !playbackDriver.isSpeakerphoneOn.value
        setSpeakerphone(next).getOrThrow()
        next
    }

    override suspend fun playIncomingPacket(packet: AudioPacket): Result<Unit> = runCatching {
        if (!_isEngineActive.value) return@runCatching
        if (packet.senderId == localDeviceIdCache && localDeviceIdCache.isNotBlank()) {
            return@runCatching
        }
        if (mutedPeerIds.contains(packet.senderId)) {
            return@runCatching
        }
        enqueuePeerFrame(packet.senderId, packet.sequenceNumber, packet.payload)
    }
}
