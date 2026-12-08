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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.ArrayDeque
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
    private val intercomRepositoryProvider: Provider<IntercomRepository>
) : AudioEngineRepository {

    companion object {
        private const val VAD_HANGOVER_MS = 300L
        private const val PREBUFFER_FRAMES = 2
        private const val MAX_PEER_JITTER_FRAMES = 6
        private const val MAX_CONSECUTIVE_PLC = 3
        private const val IDLE_PEER_EVICT_MS = 10_000L
        private const val LOCAL_LOOPBACK_KEY = "__local_loopback__"
    }

    private data class PeerBuffer(
        val queue: ArrayDeque<ShortArray> = ArrayDeque(),
        var prebuffering: Boolean = true,
        var consecutivePlc: Int = 0,
        var lastPacketMonoMs: Long = SystemClock.elapsedRealtime()
    )

    private val engineScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lifecycleMutex = Mutex()
    private var processingJob: Job? = null
    private var gatingJob: Job? = null
    private var configJob: Job? = null
    private var mixerJob: Job? = null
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

            mixerJob?.cancel()
            mixerJob = engineScope.launch {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val mixAccumulator = IntArray(OpusCodecEngine.FRAME_SIZE_SAMPLES)
                val mixedFrame = ShortArray(OpusCodecEngine.FRAME_SIZE_SAMPLES)
                val activeFrames = ArrayList<ShortArray>(4)
                var nextTickMs = SystemClock.elapsedRealtime()

                while (isActive && _isEngineActive.value) {
                    val nowMono = SystemClock.elapsedRealtime()
                    activeFrames.clear()

                    val iterator = peerBuffers.entries.iterator()
                    while (iterator.hasNext()) {
                        val (peerId, buf) = iterator.next()
                        val frame = synchronized(buf) {
                            if (nowMono - buf.lastPacketMonoMs > IDLE_PEER_EVICT_MS && buf.queue.isEmpty()) {
                                null to true
                            } else if (buf.prebuffering) {
                                if (buf.queue.size >= PREBUFFER_FRAMES) {
                                    buf.prebuffering = false
                                    buf.consecutivePlc = 0
                                    buf.queue.removeFirst() to false
                                } else {
                                    null to false
                                }
                            } else if (buf.queue.isNotEmpty()) {
                                buf.consecutivePlc = 0
                                buf.queue.removeFirst() to false
                            } else if (peerId != LOCAL_LOOPBACK_KEY && buf.consecutivePlc < MAX_CONSECUTIVE_PLC) {
                                buf.consecutivePlc++
                                codecEngine.decode(peerId, null, useFec = false) to false
                            } else {
                                buf.prebuffering = true
                                null to false
                            }
                        }
                        if (frame.second) {
                            iterator.remove()
                            codecEngine.removeDecoder(peerId)
                        } else if (frame.first != null) {
                            activeFrames.add(frame.first!!)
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
                        delay(sleepMs)
                    }
                }
            }

            processingJob?.cancel()
            processingJob = engineScope.launch {
                captureDriver.pcmFrameFlow.collect { pcmSamples ->
                    if (_isLoopbackActive.value && !isSessionActiveFlag.get()) {
                        val opusBytes = codecEngine.encode(pcmSamples) ?: return@collect
                        val decodedSamples = codecEngine.decode(LOCAL_LOOPBACK_KEY, opusBytes, useFec = false)
                        if (decodedSamples != null) {
                            enqueuePeerFrame(LOCAL_LOOPBACK_KEY, decodedSamples)
                        }
                        return@collect
                    }

                    if (!canTransmit.get()) {
                        return@collect
                    }

                    if (activeMode == IntercomMode.ALWAYS_ON) {
                        val now = System.currentTimeMillis()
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

    private fun enqueuePeerFrame(senderId: String, samples: ShortArray) {
        val buf = peerBuffers.computeIfAbsent(senderId) { PeerBuffer() }
        synchronized(buf) {
            buf.lastPacketMonoMs = SystemClock.elapsedRealtime()
            while (buf.queue.size >= MAX_PEER_JITTER_FRAMES) {
                buf.queue.removeFirst()
            }
            buf.queue.addLast(samples)
        }
    }

    override suspend fun stopAudioEngine(): Result<Unit> = lifecycleMutex.withLock {
        stopEngineInternal()
    }

    private suspend fun stopEngineInternal(): Result<Unit> = runCatching {
        _isEngineActive.value = false
        _isLoopbackActive.value = false
        canTransmit.set(false)
        gatingJob?.cancel()
        gatingJob = null
        configJob?.cancel()
        configJob = null
        mixerJob?.cancel()
        mixerJob = null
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
        val decodedSamples = codecEngine.decode(packet.senderId, packet.payload, useFec = false)
        if (decodedSamples != null) {
            enqueuePeerFrame(packet.senderId, decodedSamples)
        }
    }
}
