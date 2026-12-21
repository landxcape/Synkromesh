package com.landxcape.synkromesh.data.datasource.mesh.protocol

import com.landxcape.synkromesh.data.datasource.mesh.security.PayloadCipher
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

object PacketProtocolV2 {

    const val MAGIC: Short = 0x534D
    const val PROTOCOL_VERSION: Byte = 3
    const val HEADER_SIZE = 26
    const val GCM_TAG_SIZE = 16
    const val SENDER_ID_SIZE = 8

    const val TYPE_AUDIO_BATCH: Byte = 0x01
    const val TYPE_HEARTBEAT_TELEMETRY: Byte = 0x02
    const val TYPE_HELLO: Byte = 0x03
    const val TYPE_RTT_PING: Byte = 0x04
    const val TYPE_RTT_PONG: Byte = 0x05

    const val FLAG_PRIVATE_PACK: Byte = 0x01

    private val secureRandom = SecureRandom()

    fun generateSessionId(): Int = secureRandom.nextInt()

    fun sanitizeCallsign(raw: String): String {
        val cleaned = buildString(raw.length) {
            for (ch in raw) {
                if (ch != '|' && ch.code >= 32) {
                    append(ch)
                }
            }
        }.trim().take(16)
        return cleaned.ifBlank { "Rider" }
    }

    fun encodeSenderIdBytes(senderId: String): ByteArray {
        val bytes = ByteArray(SENDER_ID_SIZE)
        val raw = senderId.toByteArray(Charsets.UTF_8)
        val count = minOf(raw.size, SENDER_ID_SIZE)
        System.arraycopy(raw, 0, bytes, 0, count)
        return bytes
    }

    fun decodeSenderIdBytes(bytes: ByteArray): String {
        var len = bytes.size
        while (len > 0 && bytes[len - 1] == 0.toByte()) {
            len--
        }
        return if (len <= 0) "" else String(bytes, 0, len, Charsets.UTF_8)
    }

    data class PacketHeader(
        val version: Int,
        val type: Byte,
        val ttl: Int,
        val isPrivatePack: Boolean,
        val sessionId: Int,
        val seq: Long,
        val senderId: String
    )

    sealed interface PacketBody {
        data class AudioBatch(val frames: List<ByteArray>) : PacketBody
        data class HeartbeatTelemetry(
            val channel: Int,
            val callsign: String,
            val appVersion: String,
            val lat: Double,
            val lon: Double,
            val alt: Double,
            val speedKmh: Float,
            val bearingDeg: Float,
            val batteryPercent: Int
        ) : PacketBody

        data class Hello(
            val channel: Int,
            val role: Byte,
            val callsign: String,
            val appVersion: String
        ) : PacketBody

        data class RttPing(val pingId: Int, val sendMonoMs: Long) : PacketBody
        data class RttPong(val pingId: Int, val echoMonoMs: Long) : PacketBody
    }

    sealed interface DecodeResult {
        data class Success(val header: PacketHeader, val body: PacketBody) : DecodeResult
        data class VersionMismatch(val remoteVersion: Int, val senderId: String) : DecodeResult
        data object AuthFailed : DecodeResult
        data object Malformed : DecodeResult
    }

    fun encode(
        type: Byte,
        ttl: Int = 1,
        isPrivatePack: Boolean,
        sessionId: Int,
        seq: Long,
        senderId: String,
        key: ByteArray,
        body: PacketBody
    ): ByteArray {
        val bodyBytes = serializeBody(body)
        val header = ByteBuffer.allocate(HEADER_SIZE).apply {
            order(ByteOrder.BIG_ENDIAN)
            putShort(MAGIC)
            put(PROTOCOL_VERSION)
            put(type)
            put(ttl.coerceIn(1, 255).toByte())
            put(if (isPrivatePack) FLAG_PRIVATE_PACK else 0.toByte())
            putInt(sessionId)
            putLong(seq)
            put(encodeSenderIdBytes(senderId))
        }.array()

        val aad = header.copyOf()
        aad[4] = 0

        val nonce = PayloadCipher.buildNonceV2(sessionId, type, seq)
        val senderKey = PayloadCipher.deriveSenderKeyV2(key, senderId)
        val encryptedBody = PayloadCipher.encryptV2(senderKey, nonce, aad, bodyBytes)

        return ByteArray(HEADER_SIZE + encryptedBody.size).apply {
            System.arraycopy(header, 0, this, 0, HEADER_SIZE)
            System.arraycopy(encryptedBody, 0, this, HEADER_SIZE, encryptedBody.size)
        }
    }

    fun decode(raw: ByteArray, key: ByteArray): DecodeResult {
        if (raw.size < HEADER_SIZE + GCM_TAG_SIZE) return DecodeResult.Malformed

        val buf = ByteBuffer.wrap(raw, 0, HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        val magic = buf.short
        if (magic != MAGIC) return DecodeResult.Malformed

        val version = buf.get().toInt() and 0xFF
        val type = buf.get()
        val ttl = buf.get().toInt() and 0xFF
        val flags = buf.get().toInt() and 0xFF
        val sessionId = buf.int
        val seq = buf.long
        val senderBytes = ByteArray(SENDER_ID_SIZE)
        buf.get(senderBytes)
        val senderId = decodeSenderIdBytes(senderBytes)

        if (version != PROTOCOL_VERSION.toInt()) {
            return DecodeResult.VersionMismatch(remoteVersion = version, senderId = senderId)
        }

        val aad = raw.copyOfRange(0, HEADER_SIZE)
        aad[4] = 0

        val ciphertext = raw.copyOfRange(HEADER_SIZE, raw.size)
        val nonce = PayloadCipher.buildNonceV2(sessionId, type, seq)
        val senderKey = PayloadCipher.deriveSenderKeyV2(key, senderId)
        val plaintext = PayloadCipher.decryptV2(senderKey, nonce, aad, ciphertext)
            ?: return DecodeResult.AuthFailed

        val body = deserializeBody(type, plaintext) ?: return DecodeResult.Malformed
        val header = PacketHeader(
            version = version,
            type = type,
            ttl = ttl,
            isPrivatePack = (flags and FLAG_PRIVATE_PACK.toInt()) != 0,
            sessionId = sessionId,
            seq = seq,
            senderId = senderId
        )
        return DecodeResult.Success(header = header, body = body)
    }

    fun decrementTtlForForward(raw: ByteArray): ByteArray? {
        if (raw.size < HEADER_SIZE + GCM_TAG_SIZE) return null
        if (raw[0] != ((MAGIC.toInt() ushr 8).toByte()) || raw[1] != (MAGIC.toInt() and 0xFF).toByte()) {
            return null
        }
        val ttl = raw[4].toInt() and 0xFF
        if (ttl <= 1) return null
        return raw.copyOf().apply {
            this[4] = (ttl - 1).toByte()
        }
    }

    private fun truncateUtf8(input: String, maxBytes: Int): ByteArray {
        val bytes = input.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return bytes
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return bytes.copyOf(end)
    }

    private fun serializeBody(body: PacketBody): ByteArray {
        return when (body) {
            is PacketBody.AudioBatch -> {
                val cappedFrames = body.frames.take(4)
                val totalLen = 1 + cappedFrames.sumOf { 2 + it.size }
                ByteBuffer.allocate(totalLen).apply {
                    order(ByteOrder.BIG_ENDIAN)
                    put(cappedFrames.size.toByte())
                    for (frame in cappedFrames) {
                        putShort(frame.size.coerceIn(0, 65535).toShort())
                        put(frame)
                    }
                }.array()
            }
            is PacketBody.HeartbeatTelemetry -> {
                val csBytes = truncateUtf8(sanitizeCallsign(body.callsign), 24)
                val verBytes = truncateUtf8(body.appVersion, 24)
                ByteBuffer.allocate(1 + 1 + csBytes.size + 1 + verBytes.size + 8 + 8 + 8 + 4 + 4 + 1).apply {
                    order(ByteOrder.BIG_ENDIAN)
                    put(body.channel.coerceIn(1, 16).toByte())
                    put(csBytes.size.toByte())
                    put(csBytes)
                    put(verBytes.size.toByte())
                    put(verBytes)
                    putDouble(body.lat)
                    putDouble(body.lon)
                    putDouble(body.alt)
                    putFloat(body.speedKmh)
                    putFloat(body.bearingDeg)
                    put(body.batteryPercent.coerceIn(0, 100).toByte())
                }.array()
            }
            is PacketBody.Hello -> {
                val csBytes = truncateUtf8(sanitizeCallsign(body.callsign), 24)
                val verBytes = truncateUtf8(body.appVersion, 24)
                ByteBuffer.allocate(1 + 1 + 1 + csBytes.size + 1 + verBytes.size).apply {
                    order(ByteOrder.BIG_ENDIAN)
                    put(body.channel.coerceIn(1, 16).toByte())
                    put(body.role)
                    put(csBytes.size.toByte())
                    put(csBytes)
                    put(verBytes.size.toByte())
                    put(verBytes)
                }.array()
            }
            is PacketBody.RttPing -> {
                ByteBuffer.allocate(12).apply {
                    order(ByteOrder.BIG_ENDIAN)
                    putInt(body.pingId)
                    putLong(body.sendMonoMs)
                }.array()
            }
            is PacketBody.RttPong -> {
                ByteBuffer.allocate(12).apply {
                    order(ByteOrder.BIG_ENDIAN)
                    putInt(body.pingId)
                    putLong(body.echoMonoMs)
                }.array()
            }
        }
    }

    private fun deserializeBody(type: Byte, bytes: ByteArray): PacketBody? {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return try {
            when (type) {
                TYPE_AUDIO_BATCH -> {
                    if (buf.remaining() < 1) return null
                    val count = buf.get().toInt() and 0xFF
                    if (count !in 1..4) return null
                    val frames = ArrayList<ByteArray>(count)
                    for (i in 0 until count) {
                        if (buf.remaining() < 2) return null
                        val len = buf.short.toInt() and 0xFFFF
                        if (len > buf.remaining()) return null
                        val frame = ByteArray(len)
                        buf.get(frame)
                        frames.add(frame)
                    }
                    PacketBody.AudioBatch(frames)
                }
                TYPE_HEARTBEAT_TELEMETRY -> {
                    if (buf.remaining() < 3) return null
                    val channel = buf.get().toInt() and 0xFF
                    val csLen = buf.get().toInt() and 0xFF
                    if (buf.remaining() < csLen + 1) return null
                    val csBytes = ByteArray(csLen)
                    buf.get(csBytes)
                    val verLen = buf.get().toInt() and 0xFF
                    if (buf.remaining() < verLen + 33) return null
                    val verBytes = ByteArray(verLen)
                    buf.get(verBytes)
                    val lat = buf.double
                    val lon = buf.double
                    val alt = buf.double
                    val speed = buf.float
                    val bearing = buf.float
                    val battery = buf.get().toInt() and 0xFF
                    PacketBody.HeartbeatTelemetry(
                        channel = channel.coerceIn(1, 16),
                        callsign = sanitizeCallsign(String(csBytes, Charsets.UTF_8)),
                        appVersion = String(verBytes, Charsets.UTF_8),
                        lat = lat,
                        lon = lon,
                        alt = alt,
                        speedKmh = speed,
                        bearingDeg = bearing,
                        batteryPercent = battery.coerceIn(0, 100)
                    )
                }
                TYPE_HELLO -> {
                    if (buf.remaining() < 4) return null
                    val channel = buf.get().toInt() and 0xFF
                    val role = buf.get()
                    val csLen = buf.get().toInt() and 0xFF
                    if (buf.remaining() < csLen + 1) return null
                    val csBytes = ByteArray(csLen)
                    buf.get(csBytes)
                    val verLen = buf.get().toInt() and 0xFF
                    if (buf.remaining() < verLen) return null
                    val verBytes = ByteArray(verLen)
                    buf.get(verBytes)
                    PacketBody.Hello(
                        channel = channel.coerceIn(1, 16),
                        role = role,
                        callsign = sanitizeCallsign(String(csBytes, Charsets.UTF_8)),
                        appVersion = String(verBytes, Charsets.UTF_8)
                    )
                }
                TYPE_RTT_PING -> {
                    if (buf.remaining() < 12) return null
                    PacketBody.RttPing(pingId = buf.int, sendMonoMs = buf.long)
                }
                TYPE_RTT_PONG -> {
                    if (buf.remaining() < 12) return null
                    PacketBody.RttPong(pingId = buf.int, echoMonoMs = buf.long)
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}
