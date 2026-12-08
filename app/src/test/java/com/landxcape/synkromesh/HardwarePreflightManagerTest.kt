package com.landxcape.synkromesh

import android.Manifest
import com.landxcape.synkromesh.util.HardwarePreflightManager
import com.landxcape.synkromesh.util.PreflightStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwarePreflightManagerTest {

    @Test
    fun `API 31 through 35 includes BLUETOOTH_ADVERTISE SCAN and CONNECT`() {
        for (sdk in listOf(31, 32, 33, 34, 35)) {
            val perms = HardwarePreflightManager.requiredPermissionsForSdk(sdk)
            assertTrue(perms.contains(Manifest.permission.RECORD_AUDIO))
            assertTrue("Missing BLUETOOTH_ADVERTISE on SDK $sdk", perms.contains(Manifest.permission.BLUETOOTH_ADVERTISE))
            assertTrue("Missing BLUETOOTH_SCAN on SDK $sdk", perms.contains(Manifest.permission.BLUETOOTH_SCAN))
            assertTrue("Missing BLUETOOTH_CONNECT on SDK $sdk", perms.contains(Manifest.permission.BLUETOOTH_CONNECT))
        }
    }

    @Test
    fun `API 33 plus includes NEARBY_WIFI_DEVICES and POST_NOTIFICATIONS`() {
        val perms33 = HardwarePreflightManager.requiredPermissionsForSdk(33)
        assertTrue(perms33.contains(Manifest.permission.NEARBY_WIFI_DEVICES))
        assertTrue(perms33.contains(Manifest.permission.POST_NOTIFICATIONS))

        val perms32 = HardwarePreflightManager.requiredPermissionsForSdk(32)
        assertFalse(perms32.contains(Manifest.permission.NEARBY_WIFI_DEVICES))
        assertFalse(perms32.contains(Manifest.permission.POST_NOTIFICATIONS))
    }

    @Test
    fun `API 26 to 32 critical permission gate requires ACCESS_FINE_LOCATION`() {
        val missingLoc = PreflightStatus(
            hasRecordAudio = true,
            hasBluetoothConnect = true,
            hasBluetoothScan = true,
            hasBluetoothAdvertise = true,
            hasNearbyWifiDevices = true,
            hasPostNotifications = true,
            hasLocation = false,
            requiresLocationForDiscovery = true
        )
        assertFalse(missingLoc.areCriticalPermissionsGranted)

        val grantedLoc = missingLoc.copy(hasLocation = true)
        assertTrue(grantedLoc.areCriticalPermissionsGranted)
    }
}
