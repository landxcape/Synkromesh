package com.landxcape.synkromesh

import com.landxcape.synkromesh.data.datasource.mesh.protocol.PacketProtocolV2
import com.landxcape.synkromesh.util.RideQrData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RideQrV2Test {

    @Test
    fun `v3 QR round trip preserves packToken and clamps channel`() {
        val currentVersion = PacketProtocolV2.PROTOCOL_VERSION.toInt()
        val original = RideQrData(
            channel = 19,
            callsign = "Apex|Lead",
            packToken = "tok_987654321",
            protocolVersion = currentVersion,
            appVersion = "0.2.1"
        )
        val uri = original.toUriString()
        val res = RideQrData.parseUri(uri)
        assertTrue(res is RideQrData.QrParseResult.Valid)
        val valid = (res as RideQrData.QrParseResult.Valid).data
        assertEquals(16, valid.channel)
        assertEquals("ApexLead", valid.callsign)
        assertEquals("tok_987654321", valid.packToken)
        assertEquals(currentVersion, valid.protocolVersion)
    }

    @Test
    fun `legacy v1 QR without v param returns VersionMismatch`() {
        val legacyUri = "synkromesh://join?ch=3&callsign=OldLead&token=abc"
        val res = RideQrData.parseUri(legacyUri)
        assertTrue(res is RideQrData.QrParseResult.VersionMismatch)
        assertEquals(1, (res as RideQrData.QrParseResult.VersionMismatch).foundVersion)
    }

    @Test
    fun `future v99 QR returns VersionMismatch with remote app version`() {
        val futureUri = "synkromesh://join?v=99&ch=2&callsign=NewLead&app=0.9.0"
        val res = RideQrData.parseUri(futureUri)
        assertTrue(res is RideQrData.QrParseResult.VersionMismatch)
        val mismatch = res as RideQrData.QrParseResult.VersionMismatch
        assertEquals(99, mismatch.foundVersion)
        assertEquals("0.9.0", mismatch.remoteAppVersion)
    }
}
