package com.landxcape.synkromesh

import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import com.landxcape.synkromesh.data.datasource.mesh.protocol.ReplayTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplayTrackerTest {

    @Test
    fun `concurrent audio heartbeats and pings on independent sequences never drop each other`() {
        val tracker = ReplayTracker()
        for (i in 1L..20L) {
            assertTrue(tracker.isAcceptable("peerA", 1001, PacketProtocolV2.TYPE_AUDIO_BATCH, i))
            assertTrue(tracker.isAcceptable("peerA", 1001, PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY, i))
            assertTrue(tracker.isAcceptable("peerA", 1001, PacketProtocolV2.TYPE_RTT_PING, i))
        }
        assertFalse(tracker.isAcceptable("peerA", 1001, PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY, 5L))
    }

    @Test
    fun `peer restart with new sessionId resets replay state even when prior stream had fewer than 64 frames`() {
        val tracker = ReplayTracker()
        assertTrue(tracker.isAcceptable("peerA", 100, PacketProtocolV2.TYPE_AUDIO_BATCH, 1L))
        assertTrue(tracker.isAcceptable("peerA", 100, PacketProtocolV2.TYPE_AUDIO_BATCH, 2L))
        assertTrue(tracker.isAcceptable("peerA", 100, PacketProtocolV2.TYPE_AUDIO_BATCH, 3L))

        assertTrue(tracker.isAcceptable("peerA", 200, PacketProtocolV2.TYPE_AUDIO_BATCH, 1L))
        assertTrue(tracker.isAcceptable("peerA", 200, PacketProtocolV2.TYPE_AUDIO_BATCH, 2L))
    }

    @Test
    fun `mid-stream join at seq 500 reports zero percent phantom loss`() {
        val tracker = ReplayTracker()
        assertTrue(tracker.isAcceptable("peerA", 77, PacketProtocolV2.TYPE_AUDIO_BATCH, 500L))
        assertEquals(0f, tracker.getPacketLossPercent("peerA", 77, PacketProtocolV2.TYPE_AUDIO_BATCH), 0.001f)
        assertTrue(tracker.isAcceptable("peerA", 77, PacketProtocolV2.TYPE_AUDIO_BATCH, 501L))
        assertEquals(0f, tracker.getPacketLossPercent("peerA", 77, PacketProtocolV2.TYPE_AUDIO_BATCH), 0.001f)
    }

    @Test
    fun `evictSender clears state allowing full re-entry`() {
        val tracker = ReplayTracker()
        assertTrue(tracker.isAcceptable("peerA", 55, PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY, 10L))
        assertFalse(tracker.isAcceptable("peerA", 55, PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY, 10L))
        tracker.evictSender("peerA")
        assertTrue(tracker.isAcceptable("peerA", 55, PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY, 10L))
    }
}
