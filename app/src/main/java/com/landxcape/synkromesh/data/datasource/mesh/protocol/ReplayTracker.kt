package com.landxcape.synkromesh.data.datasource.mesh.protocol

import com.landxcape.synkromesh.data.datasource.mesh.security.ReplayWindow
import java.util.concurrent.ConcurrentHashMap

class ReplayTracker(
    private val windowSize: Int = 64,
    private val maxTrackedKeys: Int = 256
) {

    data class ReplayKey(
        val senderId: String,
        val sessionId: Int,
        val type: Byte
    )

    private val windows = ConcurrentHashMap<ReplayKey, ReplayWindow>()
    private val recentSessionsBySenderType = ConcurrentHashMap<Pair<String, Byte>, ArrayDeque<Int>>()
    private val lock = Any()

    fun isAcceptable(senderId: String, sessionId: Int, type: Byte, seq: Long): Boolean {
        val window = synchronized(lock) {
            val senderTypeKey = senderId to type
            val recent = recentSessionsBySenderType.getOrPut(senderTypeKey) { ArrayDeque() }
            if (!recent.contains(sessionId)) {
                recent.addLast(sessionId)
                while (recent.size > MAX_RECENT_SESSIONS_PER_STREAM) {
                    val evictedSession = recent.removeFirst()
                    windows.remove(ReplayKey(senderId, evictedSession, type))
                }
            }
            val key = ReplayKey(senderId, sessionId, type)
            if (windows.size >= maxTrackedKeys && !windows.containsKey(key)) {
                val iterator = windows.keys.iterator()
                if (iterator.hasNext()) {
                    val oldest = iterator.next()
                    windows.remove(oldest)
                    recentSessionsBySenderType[oldest.senderId to oldest.type]?.remove(oldest.sessionId)
                }
            }
            windows.computeIfAbsent(key) { ReplayWindow(windowSize) }
        }
        return window.isPacketAcceptable(seq)
    }

    fun getPacketLossPercent(senderId: String, sessionId: Int, type: Byte): Float {
        return windows[ReplayKey(senderId, sessionId, type)]?.getPacketLossPercentage() ?: 0f
    }

    fun evictSender(senderId: String) {
        synchronized(lock) {
            windows.keys.removeIf { it.senderId == senderId }
            recentSessionsBySenderType.keys.removeIf { it.first == senderId }
        }
    }

    fun clear() {
        synchronized(lock) {
            windows.clear()
            recentSessionsBySenderType.clear()
        }
    }

    companion object {
        private const val MAX_RECENT_SESSIONS_PER_STREAM = 2
    }
}
