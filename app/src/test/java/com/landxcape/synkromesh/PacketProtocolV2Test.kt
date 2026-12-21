package com.landxcape.synkromesh

import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import com.landxcape.synkromesh.data.datasource.mesh.security.PayloadCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketProtocolV2Test {

    private val key = PayloadCipher.derivePackKeyV2("pack-secret-alpha")
    private val wrongKey = PayloadCipher.derivePackKeyV2("pack-secret-beta")

    @Test
    fun `round trip audio batch with 1 to 4 frames`() {
        val frames = listOf(
            byteArrayOf(1, 2, 3, 4),
            byteArrayOf(5, 6, 7, 8, 9),
            byteArrayOf(10, 11)
        )
        val raw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_AUDIO_BATCH,
            ttl = 2,
            isPrivatePack = true,
            sessionId = 4242,
            seq = 17L,
            senderId = "dev12345",
            key = key,
            body = PacketProtocolV2.PacketBody.AudioBatch(frames)
        )
        val decoded = PacketProtocolV2.decode(raw, key)
        assertTrue(decoded is PacketProtocolV2.DecodeResult.Success)
        val success = decoded as PacketProtocolV2.DecodeResult.Success
        assertEquals(2, success.header.ttl)
        assertEquals("dev12345", success.header.senderId)
        assertEquals(17L, success.header.seq)
        val body = success.body as PacketProtocolV2.PacketBody.AudioBatch
        assertEquals(3, body.frames.size)
        for (i in frames.indices) {
            assertArrayEquals(frames[i], body.frames[i])
        }
    }

    @Test
    fun `round trip heartbeat hello ping and pong`() {
        val hbRaw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY,
            ttl = 1,
            isPrivatePack = false,
            sessionId = 99,
            seq = 1L,
            senderId = "nodeA",
            key = key,
            body = PacketProtocolV2.PacketBody.HeartbeatTelemetry(
                channel = 7,
                callsign = "Rider|Pipe",
                appVersion = "0.2.0",
                lat = 27.7172,
                lon = 85.3240,
                alt = 1400.0,
                speedKmh = 54.5f,
                bearingDeg = 123.0f,
                batteryPercent = 82
            )
        )
        val hbRes = PacketProtocolV2.decode(hbRaw, key) as PacketProtocolV2.DecodeResult.Success
        val hbBody = hbRes.body as PacketProtocolV2.PacketBody.HeartbeatTelemetry
        assertEquals(7, hbBody.channel)
        assertEquals("RiderPipe", hbBody.callsign)
        assertEquals(82, hbBody.batteryPercent)

        val helloRaw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_HELLO,
            ttl = 1,
            isPrivatePack = true,
            sessionId = 99,
            seq = 1L,
            senderId = "nodeA",
            key = key,
            body = PacketProtocolV2.PacketBody.Hello(5, 1, "Apex", "0.2.0")
        )
        val helloRes = PacketProtocolV2.decode(helloRaw, key) as PacketProtocolV2.DecodeResult.Success
        assertEquals("Apex", (helloRes.body as PacketProtocolV2.PacketBody.Hello).callsign)

        val pingRaw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_RTT_PING,
            ttl = 1,
            isPrivatePack = true,
            sessionId = 99,
            seq = 1L,
            senderId = "nodeA",
            key = key,
            body = PacketProtocolV2.PacketBody.RttPing(77, 123456L)
        )
        val pingRes = PacketProtocolV2.decode(pingRaw, key) as PacketProtocolV2.DecodeResult.Success
        assertEquals(77, (pingRes.body as PacketProtocolV2.PacketBody.RttPing).pingId)

        val pongRaw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_RTT_PONG,
            ttl = 1,
            isPrivatePack = true,
            sessionId = 99,
            seq = 1L,
            senderId = "nodeB",
            key = key,
            body = PacketProtocolV2.PacketBody.RttPong(77, 123456L)
        )
        val pongRes = PacketProtocolV2.decode(pongRaw, key) as PacketProtocolV2.DecodeResult.Success
        assertEquals(123456L, (pongRes.body as PacketProtocolV2.PacketBody.RttPong).echoMonoMs)
    }

    @Test
    fun `version mismatch is reported before decryption`() {
        val raw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_RTT_PING,
            ttl = 1,
            isPrivatePack = true,
            sessionId = 10,
            seq = 1L,
            senderId = "oldNode",
            key = key,
            body = PacketProtocolV2.PacketBody.RttPing(1, 50L)
        )
        val v2Raw = raw.copyOf().apply { this[2] = 2 }
        val res2 = PacketProtocolV2.decode(v2Raw, wrongKey)
        assertTrue(res2 is PacketProtocolV2.DecodeResult.VersionMismatch)
        assertEquals(2, (res2 as PacketProtocolV2.DecodeResult.VersionMismatch).remoteVersion)

        val v4Raw = raw.copyOf().apply { this[2] = 4 }
        val res4 = PacketProtocolV2.decode(v4Raw, wrongKey)
        assertTrue(res4 is PacketProtocolV2.DecodeResult.VersionMismatch)
        assertEquals(4, (res4 as PacketProtocolV2.DecodeResult.VersionMismatch).remoteVersion)
    }

    @Test
    fun `tampered header or wrong key fails GCM auth and empty payload cannot bypass GCM`() {
        val raw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_RTT_PING,
            ttl = 1,
            isPrivatePack = true,
            sessionId = 10,
            seq = 1L,
            senderId = "node1",
            key = key,
            body = PacketProtocolV2.PacketBody.RttPing(1, 2L)
        )
        assertEquals(PacketProtocolV2.DecodeResult.AuthFailed, PacketProtocolV2.decode(raw, wrongKey))

        val tamperedSeq = raw.copyOf().apply { this[17] = (this[17].toInt() xor 0xFF).toByte() }
        assertEquals(PacketProtocolV2.DecodeResult.AuthFailed, PacketProtocolV2.decode(tamperedSeq, key))

        val emptyGcm = PayloadCipher.encryptV2(key, PayloadCipher.buildNonceV2(1, 1, 1L), ByteArray(0), ByteArray(0))
        assertEquals(16, emptyGcm.size)
        val decryptedEmpty = PayloadCipher.decryptV2(key, PayloadCipher.buildNonceV2(1, 1, 1L), ByteArray(0), emptyGcm)
        assertNotNull(decryptedEmpty)
        assertEquals(0, decryptedEmpty!!.size)

        val headerOnlyNoTag = raw.copyOfRange(0, PacketProtocolV2.HEADER_SIZE)
        assertEquals(PacketProtocolV2.DecodeResult.Malformed, PacketProtocolV2.decode(headerOnlyNoTag, key))
    }

    @Test
    fun `decrementTtlForForward preserves GCM validity`() {
        val raw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_AUDIO_BATCH,
            ttl = 2,
            isPrivatePack = true,
            sessionId = 55,
            seq = 3L,
            senderId = "spoke1",
            key = key,
            body = PacketProtocolV2.PacketBody.AudioBatch(listOf(byteArrayOf(7, 8, 9)))
        )
        val forwarded = PacketProtocolV2.decrementTtlForForward(raw)
        assertNotNull(forwarded)
        val decoded = PacketProtocolV2.decode(forwarded!!, key) as PacketProtocolV2.DecodeResult.Success
        assertEquals(1, decoded.header.ttl)
        assertEquals(null, PacketProtocolV2.decrementTtlForForward(forwarded))
    }

    @Test
    fun `nonces are unique across packet types and sessions`() {
        val n1 = PayloadCipher.buildNonceV2(100, PacketProtocolV2.TYPE_AUDIO_BATCH, 1L)
        val n2 = PayloadCipher.buildNonceV2(100, PacketProtocolV2.TYPE_HEARTBEAT_TELEMETRY, 1L)
        val n3 = PayloadCipher.buildNonceV2(101, PacketProtocolV2.TYPE_AUDIO_BATCH, 1L)
        assertFalse(n1.contentEquals(n2))
        assertFalse(n1.contentEquals(n3))
    }

    @Test
    fun `sanitizeCallsign removes pipe and control chars`() {
        assertEquals("RiderAB", PacketProtocolV2.sanitizeCallsign("  Rider|A\nB  "))
        assertEquals("Rider", PacketProtocolV2.sanitizeCallsign("|||   "))
    }

    @Test
    fun `per-sender derived keys and service discovery tag are domain separated`() {
        val k1 = PayloadCipher.deriveSenderKeyV2(key, "peerA")
        val k2 = PayloadCipher.deriveSenderKeyV2(key, "peerB")
        assertFalse(k1.contentEquals(k2))
        assertFalse(k1.contentEquals(key))

        val serviceTag = PayloadCipher.deriveServiceTagV2("pack-secret-alpha")
        val keyPrefixHex = key.take(6).joinToString("") { "%02x".format(it) }
        assertEquals(12, serviceTag.length)
        assertFalse(serviceTag.equals(keyPrefixHex, ignoreCase = true))
    }

    @Test
    fun `utf8 multi-byte callsign survives serialization without corrupted tail bytes`() {
        val raw = PacketProtocolV2.encode(
            type = PacketProtocolV2.TYPE_HELLO,
            ttl = 1,
            isPrivatePack = true,
            sessionId = 7,
            seq = 1L,
            senderId = "utf8node",
            key = key,
            body = PacketProtocolV2.PacketBody.Hello(1, 0, "रोडर🛵रोडर🛵", "0.2.1")
        )
        val res = PacketProtocolV2.decode(raw, key) as PacketProtocolV2.DecodeResult.Success
        val cs = (res.body as PacketProtocolV2.PacketBody.Hello).callsign
        assertFalse(cs.contains('\uFFFD'))
    }
}
