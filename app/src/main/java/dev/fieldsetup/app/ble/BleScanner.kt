package dev.fieldsetup.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import dev.fieldsetup.core.protocol.FieldNodeGatt
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

data class ScannedDevice(
    val address: String,
    val name: String?,
    val rssi: Int,
    val lastSeenElapsedMs: Long,
)

class ScanFailedException(val errorCode: Int) : Exception(describe(errorCode)) {
    private companion object {
        fun describe(code: Int) = when (code) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED -> "Scan already running"
            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> "Bluetooth stack busy, try toggling Bluetooth"
            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED -> "BLE scanning is not supported on this device"
            ScanCallback.SCAN_FAILED_INTERNAL_ERROR -> "Internal Bluetooth error"
            // Android 7+ allows ~5 scan starts per 30 s per app; beyond that scans fail or return nothing.
            6 -> "Scanning too frequently. Wait 30 seconds and try again"
            else -> "Scan failed (error $code)"
        }
    }
}

/**
 * Scans only for devices advertising the Field Node service UUID.
 * Filtering in the controller (instead of in app code) saves battery and keeps
 * scanning working with the screen off on most phones.
 */
@SuppressLint("MissingPermission") // Callers check BlePermissions.hasAll() before collecting.
class BleScanner(context: Context) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter

    val isBluetoothSupported: Boolean get() = adapter != null
    val isBluetoothEnabled: Boolean get() = adapter?.isEnabled == true

    fun scan(): Flow<ScannedDevice> = callbackFlow {
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: throw IllegalStateException("Bluetooth is turned off")

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                trySend(result.toScannedDevice())
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { trySend(it.toScannedDevice()) }
            }

            override fun onScanFailed(errorCode: Int) {
                close(ScanFailedException(errorCode))
            }
        }

        val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(FieldNodeGatt.SERVICE)).build())
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY) // installer is actively looking at the screen
            .build()
        scanner.startScan(filters, settings, callback)

        // stopScan throws if Bluetooth was turned off meanwhile; nothing left to clean up then.
        awaitClose { runCatching { scanner.stopScan(callback) } }
    }

    private fun ScanResult.toScannedDevice() = ScannedDevice(
        address = device.address,
        name = scanRecord?.deviceName ?: device.name,
        rssi = rssi,
        lastSeenElapsedMs = SystemClock.elapsedRealtime(),
    )
}
