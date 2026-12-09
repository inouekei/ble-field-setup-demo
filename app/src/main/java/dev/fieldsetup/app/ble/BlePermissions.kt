package dev.fieldsetup.app.ble

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Bluetooth permissions differ by Android version:
 * - Android 12+ (API 31): BLUETOOTH_SCAN + BLUETOOTH_CONNECT ("Nearby devices"), no location needed.
 * - Android 11 and below: ACCESS_FINE_LOCATION is required for scan results, and the
 *   system location toggle must be ON or scans silently return nothing.
 */
object BlePermissions {
    val required: Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasAll(context: Context): Boolean = required.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }

    /** Only relevant below API 31, where scanning needs location services enabled. */
    val needsLocationServices: Boolean get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
}
