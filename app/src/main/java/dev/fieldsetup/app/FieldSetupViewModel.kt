package dev.fieldsetup.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.fieldsetup.app.ble.BleFieldNodeClient
import dev.fieldsetup.app.ble.BleScanner
import dev.fieldsetup.app.ble.ScannedDevice
import dev.fieldsetup.core.sim.SimulatedFieldNodeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class FieldSetupViewModel(app: Application) : AndroidViewModel(app) {

    private val scanner = BleScanner(app)

    private val _found = MutableStateFlow<Map<String, ScannedDevice>>(emptyMap())
    val devices: StateFlow<List<ScannedDevice>> = _found
        .map { found -> found.values.sortedByDescending { it.rssi } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _scanError = MutableStateFlow<String?>(null)
    val scanError: StateFlow<String?> = _scanError.asStateFlow()

    private val _session = MutableStateFlow<DeviceSession?>(null)
    val session: StateFlow<DeviceSession?> = _session.asStateFlow()

    val isBluetoothSupported: Boolean get() = scanner.isBluetoothSupported
    val isBluetoothEnabled: Boolean get() = scanner.isBluetoothEnabled

    private var scanJob: Job? = null

    fun startScan() {
        if (scanJob?.isActive == true) return
        _found.value = emptyMap()
        _scanError.value = null
        scanJob = viewModelScope.launch {
            _isScanning.value = true
            // Bounded scan: saves battery and stays clear of Android's scan-frequency throttling.
            withTimeoutOrNull(SCAN_DURATION_MS) {
                scanner.scan()
                    .catch { _scanError.value = it.message }
                    .onCompletion { _isScanning.value = false }
                    .collect { d -> _found.value = _found.value + (d.address to d) }
            }
            _isScanning.value = false
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        _isScanning.value = false
    }

    fun connect(device: ScannedDevice) {
        stopScan()
        val scope = newSessionScope()
        open(
            DeviceSession(
                client = BleFieldNodeClient(getApplication(), device.address, scope),
                displayName = device.name ?: device.address,
                scope = scope,
            ),
        )
    }

    /** Runs the whole app against the in-process simulator. No hardware or permissions needed. */
    fun startDemo() {
        stopScan()
        val scope = newSessionScope()
        open(
            DeviceSession(
                client = SimulatedFieldNodeClient(scope),
                displayName = "FN-DEMO (simulated)",
                scope = scope,
            ),
        )
    }

    fun closeSession() {
        val s = _session.value ?: return
        _session.value = null
        viewModelScope.launch { s.stop() }
    }

    /** Child of viewModelScope, so closing one session cancels only its own coroutines. */
    private fun newSessionScope() =
        CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))

    private fun open(session: DeviceSession) {
        closeSession()
        _session.value = session
        session.start()
    }

    override fun onCleared() {
        // viewModelScope is already cancelled here, so release the GATT connection directly.
        // disconnect() does not actually suspend, so this returns immediately.
        _session.value?.let { s -> runBlocking { s.stop() } }
    }

    private companion object {
        const val SCAN_DURATION_MS = 15_000L
    }
}
