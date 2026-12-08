package com.landxcape.synkromesh.util

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import java.net.URLDecoder
import java.net.URLEncoder

data class RideQrData(
    val channel: Int,
    val callsign: String,
    val ssid: String? = null,
    val password: String? = null,
    val packToken: String? = null,
    val protocolVersion: Int = PacketProtocolV2.PROTOCOL_VERSION.toInt(),
    val appVersion: String? = null
) {
    fun toUriString(): String {
        val safeChannel = channel.coerceIn(1, 16)
        val safeCallsign = PacketProtocolV2.sanitizeCallsign(callsign)
        val params = mutableListOf<String>()
        params.add("v=$protocolVersion")
        params.add("ch=$safeChannel")
        params.add("callsign=${URLEncoder.encode(safeCallsign, "UTF-8")}")
        if (!appVersion.isNullOrBlank()) {
            params.add("app=${URLEncoder.encode(appVersion, "UTF-8")}")
        }
        if (!ssid.isNullOrBlank()) {
            params.add("ssid=${URLEncoder.encode(ssid, "UTF-8")}")
        }
        if (!password.isNullOrBlank()) {
            params.add("pwd=${URLEncoder.encode(password, "UTF-8")}")
        }
        if (!packToken.isNullOrBlank()) {
            params.add("token=${URLEncoder.encode(packToken, "UTF-8")}")
        }
        return "synkromesh://join?" + params.joinToString("&")
    }

    sealed interface QrParseResult {
        data class Valid(val data: RideQrData) : QrParseResult
        data class VersionMismatch(val foundVersion: Int, val remoteAppVersion: String?) : QrParseResult
        data class Invalid(val reason: String) : QrParseResult
    }

    companion object {
        fun parseUri(uriString: String): QrParseResult {
            return try {
                if (!uriString.startsWith("synkromesh://join")) {
                    return QrParseResult.Invalid("Not a Synkromesh QR code")
                }
                val query = uriString.substringAfter("?", "")
                if (query.isBlank()) {
                    return QrParseResult.Invalid("Empty QR payload")
                }
                val map = mutableMapOf<String, String>()
                for (param in query.split("&")) {
                    val eqIdx = param.indexOf('=')
                    if (eqIdx <= 0) continue
                    val key = param.substring(0, eqIdx)
                    val rawVal = param.substring(eqIdx + 1)
                    map[key] = URLDecoder.decode(rawVal, "UTF-8")
                }
                val version = map["v"]?.toIntOrNull() ?: 1
                val appVersion = map["app"]
                if (version != PacketProtocolV2.PROTOCOL_VERSION.toInt()) {
                    return QrParseResult.VersionMismatch(foundVersion = version, remoteAppVersion = appVersion)
                }

                val ch = (map["ch"]?.toIntOrNull() ?: 1).coerceIn(1, 16)
                val callsign = PacketProtocolV2.sanitizeCallsign(map["callsign"] ?: "Rider")
                val ssid = map["ssid"]?.takeIf { it.isNotBlank() }
                val pwd = map["pwd"]?.takeIf { it.isNotBlank() }
                val token = map["token"]?.takeIf { it.isNotBlank() }
                QrParseResult.Valid(
                    RideQrData(
                        channel = ch,
                        callsign = callsign,
                        ssid = ssid,
                        password = pwd,
                        packToken = token,
                        protocolVersion = version,
                        appVersion = appVersion
                    )
                )
            } catch (_: Exception) {
                QrParseResult.Invalid("Malformed Synkromesh QR code")
            }
        }

        fun fromUriString(uriString: String): RideQrData? {
            return (parseUri(uriString) as? QrParseResult.Valid)?.data
        }
    }
}

object RideQrManager {
    fun generateQrBitmap(data: RideQrData, sizePx: Int = 512): Bitmap? {
        return try {
            val writer = QRCodeWriter()
            val bitMatrix = writer.encode(data.toUriString(), BarcodeFormat.QR_CODE, sizePx, sizePx)
            val width = bitMatrix.width
            val height = bitMatrix.height
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
            for (x in 0 until width) {
                for (y in 0 until height) {
                    bitmap.setPixel(x, y, if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bitmap
        } catch (_: Exception) {
            null
        }
    }
}
