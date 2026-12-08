package com.landxcape.synkromesh.util

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.landxcape.synkromesh.domain.session.PreflightGateway
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class PreflightStatus(
    val hasRecordAudio: Boolean = false,
    val hasBluetoothConnect: Boolean = false,
    val hasBluetoothScan: Boolean = false,
    val hasBluetoothAdvertise: Boolean = false,
    val hasNearbyWifiDevices: Boolean = false,
    val hasLocation: Boolean = false,
    val requiresLocationForDiscovery: Boolean = false,
    val hasPostNotifications: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val isWifiEnabled: Boolean = false,
    val isLocationEnabled: Boolean = false,
    val isBatteryOptimizationIgnored: Boolean = false
) {
    val areCriticalPermissionsGranted: Boolean
        get() = hasRecordAudio &&
                hasBluetoothConnect &&
                hasBluetoothScan &&
                hasBluetoothAdvertise &&
                hasNearbyWifiDevices &&
                hasPostNotifications &&
                (!requiresLocationForDiscovery || hasLocation)

    val areRadiosEnabled: Boolean
        get() = isBluetoothEnabled && isWifiEnabled

    val isReadyForIntercom: Boolean
        get() = areCriticalPermissionsGranted && areRadiosEnabled
}

@Singleton
class HardwarePreflightManager @Inject constructor(
    @ApplicationContext private val context: Context
) : PreflightGateway {
    companion object {
        fun requiredPermissionsForSdk(sdkInt: Int): List<String> {
            val permissions = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
            if (sdkInt >= Build.VERSION_CODES.S) {
                permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
                permissions.add(Manifest.permission.BLUETOOTH_SCAN)
                permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            return permissions
        }
    }

    private val _statusFlow = MutableStateFlow(computeStatus())
    override val statusFlow: StateFlow<PreflightStatus> = _statusFlow.asStateFlow()

    override fun refresh() {
        _statusFlow.value = computeStatus()
    }

    override fun getRequiredPermissions(): List<String> = requiredPermissionsForSdk(Build.VERSION.SDK_INT)

    private fun isPermissionGranted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun computeStatus(): PreflightStatus {
        val hasRecordAudio = isPermissionGranted(Manifest.permission.RECORD_AUDIO)
        val isSOrAbove = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val isTiramisuOrAbove = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        val hasBluetoothConnect = if (isSOrAbove) isPermissionGranted(Manifest.permission.BLUETOOTH_CONNECT) else true
        val hasBluetoothScan = if (isSOrAbove) isPermissionGranted(Manifest.permission.BLUETOOTH_SCAN) else true
        val hasBluetoothAdvertise = if (isSOrAbove) isPermissionGranted(Manifest.permission.BLUETOOTH_ADVERTISE) else true
        val hasNearbyWifi = if (isTiramisuOrAbove) isPermissionGranted(Manifest.permission.NEARBY_WIFI_DEVICES) else true
        val hasLocation = isPermissionGranted(Manifest.permission.ACCESS_FINE_LOCATION)
        val hasPostNotifications = if (isTiramisuOrAbove) isPermissionGranted(Manifest.permission.POST_NOTIFICATIONS) else true

        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val bluetoothAdapter = bluetoothManager?.adapter
        val isBluetoothEnabled = bluetoothAdapter?.isEnabled == true

        val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val isWifiEnabled = wifiManager?.isWifiEnabled == true

        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val isLocationEnabled = locationManager?.let { LocationManagerCompat.isLocationEnabled(it) } == true

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isBatteryOptimizationIgnored = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true

        return PreflightStatus(
            hasRecordAudio = hasRecordAudio,
            hasBluetoothConnect = hasBluetoothConnect,
            hasBluetoothScan = hasBluetoothScan,
            hasBluetoothAdvertise = hasBluetoothAdvertise,
            hasNearbyWifiDevices = hasNearbyWifi,
            hasLocation = hasLocation,
            requiresLocationForDiscovery = !isTiramisuOrAbove,
            hasPostNotifications = hasPostNotifications,
            isBluetoothEnabled = isBluetoothEnabled,
            isWifiEnabled = isWifiEnabled,
            isLocationEnabled = isLocationEnabled,
            isBatteryOptimizationIgnored = isBatteryOptimizationIgnored
        )
    }
}
