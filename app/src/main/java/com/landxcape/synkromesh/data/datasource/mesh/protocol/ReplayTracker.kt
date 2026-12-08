package com.landxcape.synkromesh.data.datasource.mesh.protocol

import com.landxcape.synkromesh.data.datasource.mesh.security.ReplayWindow
import java.util.concurrent.ConcurrentHashMap

class ReplayTracker(private val windowSize: Int = 64) {

    data class ReplayKey(
        val senderId: String,
        val sessionId: Int,
        val type: Byte
    )

    private val windows = ConcurrentHashMap<ReplayKey, ReplayWindow>()
    private val latestSessionBySenderType = ConcurrentHashMap<Pair<String, Byte>, Int>()

    fun isAcceptable(senderId: String, sessionId: Int, type: Byte, seq: Long): Boolean {
        val senderTypeKey = senderId to type
        val previousSession = latestSessionBySenderType.put(senderTypeKey, sessionId)
        if (previousSession != null && previousSession != sessionId) {
            windows.remove(ReplayKey(senderId, previousSession, type))
        }
        val key = ReplayKey(senderId, sessionId, type)
        val window = windows.computeIfAbsent(key) { ReplayWindow(windowSize) }
        return window.isPacketAcceptable(seq)
    }

    fun getPacketLossPercent(senderId: String, sessionId: Int, type: Byte): Float {
        return windows[ReplayKey(senderId, sessionId, type)]?.getPacketLossPercentage() ?: 0f
    }

    fun evictSender(senderId: String) {
        windows.keys.removeIf { it.senderId == senderId }
        latestSessionBySenderType.keys.removeIf { it.first == senderId }
    }

    fun clear() {
        windows.clear()
        latestSessionBySenderType.clear()
    }
}
