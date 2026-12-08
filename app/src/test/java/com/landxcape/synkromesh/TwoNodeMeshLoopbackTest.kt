package com.landxcape.synkromesh

import com.landxcape.synkromesh.data.datasource.mesh.NearbyMeshDiscoveryDriver
import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import com.landxcape.synkromesh.data.datasource.mesh.protocol.ReplayTracker
import com.landxcape.synkromesh.data.datasource.mesh.security.PayloadCipher
import com.landxcape.synkromesh.domain.model.TransportMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwoNodeMeshLoopbackTest {

    @Test
    fun `three-node P2P_STAR forwarding delivers follower A encrypted audio batch to follower B`() {
        val packToken = "convoy-star-secret"
        val key = PayloadCipher.derivePackKeyV2(packToken)

        val leadTracker = ReplayTracker()
        val followerBTracker = ReplayTracker()

        val followerASessionId = 777
        val opusFrame1 = byteArrayOf(0x11, 0x22, 0x33)
        val opusFrame2 = byteArrayOf(0x44, 0x55, 0x66)

        val wireFromA = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_AUDIO_BATCH,
            ttl = 2,
            isPrivatePack = true,
            sessionId = followerASessionId,
            seq = 1L,
            senderId = "followA1",
            key = key,
            body = PacketProtocolV2.PacketBody.AudioBatch(listOf(opusFrame1, opusFrame2))
        )

        // Lead verifies, accepts into its replay tracker, decrements TTL, and forwards to Follower B
        val leadDecode = PacketProtocolV2.decode(wireFromA, key) as PacketProtocolV2.DecodeResult.Success
        assertTrue(leadTracker.isAcceptable(leadDecode.header.senderId, leadDecode.header.sessionId, leadDecode.header.type, leadDecode.header.seq))
        val forwardedToB = PacketProtocolV2.decrementTtlForForward(wireFromA)!!

        // Follower B decodes forwarded packet and accepts into its replay tracker
        val bDecode = PacketProtocolV2.decode(forwardedToB, key) as PacketProtocolV2.DecodeResult.Success
        assertTrue(followerBTracker.isAcceptable(bDecode.header.senderId, bDecode.header.sessionId, bDecode.header.type, bDecode.header.seq))
        assertEquals(1, bDecode.header.ttl)
        assertEquals("followA1", bDecode.header.senderId)

        val batch = bDecode.body as PacketProtocolV2.PacketBody.AudioBatch
        assertEquals(2, batch.frames.size)
        assertArrayEquals(opusFrame1, batch.frames[0])
        assertArrayEquals(opusFrame2, batch.frames[1])
    }

    @Test
    fun `two-node heartbeat and RTT ping pong loop preserves telemetry and zero replay collision`() {
        val key = PayloadCipher.deriveOpenChannelKeyV2(4)
        val nodeATracker = ReplayTracker()
        val nodeBTracker = ReplayTracker()

        val hbBytes = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY,
            ttl = 1,
            isPrivatePack = false,
            sessionId = 301,
            seq = 1L,
            senderId = "nodeA001",
            key = key,
            body = PacketProtocolV2.PacketBody.HeartbeatTelemetry(
                channel = 4,
                callsign = "RiderA",
                appVersion = "0.2.0",
                lat = 27.7,
                lon = 85.3,
                alt = 1350.0,
                speedKmh = 48f,
                bearingDeg = 90f,
                batteryPercent = 75
            )
        )
        val hbDecoded = PacketProtocolV2.decode(hbBytes, key) as PacketProtocolV2.DecodeResult.Success
        assertTrue(nodeBTracker.isAcceptable(hbDecoded.header.senderId, hbDecoded.header.sessionId, hbDecoded.header.type, hbDecoded.header.seq))
        assertEquals(75, (hbDecoded.body as PacketProtocolV2.PacketBody.HeartbeatTelemetry).batteryPercent)

        val pingBytes = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_RTT_PING,
            ttl = 1,
            isPrivatePack = false,
            sessionId = 301,
            seq = 1L,
            senderId = "nodeA001",
            key = key,
            body = PacketProtocolV2.PacketBody.RttPing(pingId = 9, sendMonoMs = 1000L)
        )
        val pingDecoded = PacketProtocolV2.decode(pingBytes, key) as PacketProtocolV2.DecodeResult.Success
        assertTrue(nodeBTracker.isAcceptable(pingDecoded.header.senderId, pingDecoded.header.sessionId, pingDecoded.header.type, pingDecoded.header.seq))

        val pongBytes = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_RTT_PONG,
            ttl = 1,
            isPrivatePack = false,
            sessionId = 402,
            seq = 1L,
            senderId = "nodeB002",
            key = key,
            body = PacketProtocolV2.PacketBody.RttPong(
                pingId = (pingDecoded.body as PacketProtocolV2.PacketBody.RttPing).pingId,
                echoMonoMs = 1000L
            )
        )
        val pongDecoded = PacketProtocolV2.decode(pongBytes, key) as PacketProtocolV2.DecodeResult.Success
        assertTrue(nodeATracker.isAcceptable(pongDecoded.header.senderId, pongDecoded.header.sessionId, pongDecoded.header.type, pongDecoded.header.seq))
        assertEquals(9, (pongDecoded.body as PacketProtocolV2.PacketBody.RttPong).pingId)
    }

    @Test
    fun `P2P_STAR follower hop count and endpoint binding distinguish Lead direct vs forwarded peers`() {
        val leadHello = PacketProtocolV2.PacketBody.Hello(
            channel = 1,
            role = TransportMode.NEARBY_STAR_LEAD.ordinal.toByte(),
            callsign = "LeadRider",
            appVersion = "0.2.0"
        )
        val followerAudio = PacketProtocolV2.PacketBody.AudioBatch(listOf(byteArrayOf(0x01, 0x02)))

        // Forwarded follower audio arriving before Lead's Hello must NOT bind Lead's endpoint fallback
        assertFalse(
            NearbyMeshDiscoveryDriver.isDirectNeighborBindingPacket(
                mode = TransportMode.NEARBY_STAR_FOLLOWER,
                existingMappedDeviceId = "ep_ABCD",
                headerTtl = 1,
                body = followerAudio
            )
        )
        assertTrue(
            NearbyMeshDiscoveryDriver.isDirectNeighborBindingPacket(
                mode = TransportMode.NEARBY_STAR_FOLLOWER,
                existingMappedDeviceId = "ep_ABCD",
                headerTtl = 1,
                body = leadHello
            )
        )

        // Lead direct packets (ttl == 1) resolve to 1 hop; forwarded Follower B packets resolve to 2 hops
        assertEquals(
            1,
            NearbyMeshDiscoveryDriver.resolveHopCount(
                mode = TransportMode.NEARBY_STAR_FOLLOWER,
                directNeighborDeviceId = "lead0001",
                senderId = "lead0001",
                body = followerAudio
            )
        )
        assertEquals(
            2,
            NearbyMeshDiscoveryDriver.resolveHopCount(
                mode = TransportMode.NEARBY_STAR_FOLLOWER,
                directNeighborDeviceId = "lead0001",
                senderId = "followB2",
                body = followerAudio
            )
        )
        assertEquals(
            1,
            NearbyMeshDiscoveryDriver.resolveHopCount(
                mode = TransportMode.NEARBY_STAR_FOLLOWER,
                directNeighborDeviceId = "ep_ABCD",
                senderId = "lead0001",
                body = leadHello
            )
        )
    }

    @Test
    fun `matchSentPingRttMs accepts local pings and ignores forwarded stranger pongs`() {
        val localPingId = NearbyMeshDiscoveryDriver.makePingId(sessionId = 0x12340000, counter = 7)
        val foreignPingId = NearbyMeshDiscoveryDriver.makePingId(sessionId = 0x56780000, counter = 7)
        val sentPings = mapOf(localPingId to 10_000L)

        assertEquals(
            42,
            NearbyMeshDiscoveryDriver.matchSentPingRttMs(
                sentPings = sentPings,
                pingId = localPingId,
                echoMonoMs = 10_000L,
                nowMonoMs = 10_042L
            )
        )
        assertNull(
            NearbyMeshDiscoveryDriver.matchSentPingRttMs(
                sentPings = sentPings,
                pingId = foreignPingId,
                echoMonoMs = 9_500L,
                nowMonoMs = 10_042L
            )
        )
        assertNull(
            NearbyMeshDiscoveryDriver.matchSentPingRttMs(
                sentPings = sentPings,
                pingId = localPingId,
                echoMonoMs = 9_999L,
                nowMonoMs = 10_042L
            )
        )
    }
}
