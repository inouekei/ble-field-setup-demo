package dev.fieldsetup.core

import dev.fieldsetup.core.connection.ConnectionState
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceInfo
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiStatus
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/**
 * Everything the UI needs from one Field Node. Implemented over real BLE in the app module
 * and by [dev.fieldsetup.core.sim.SimulatedFieldNodeClient] for demos and tests,
 * so screens and view models never touch Android Bluetooth APIs directly.
 */
interface FieldNodeClient {
    val connectionState: StateFlow<ConnectionState>
    val status: StateFlow<DeviceStatus?>
    val wifiStatus: StateFlow<WifiStatus?>
    /** Human-readable protocol trace (TX/RX bytes, state changes) for the debug panel. */
    val events: SharedFlow<ProtocolEvent>

    /** Connects and keeps the link alive (auto-reconnect) until [disconnect] is called. */
    suspend fun connect()
    suspend fun disconnect()

    suspend fun readDeviceInfo(): DeviceInfo
    suspend fun readConfig(): DeviceConfig
    suspend fun writeConfig(config: DeviceConfig)
    suspend fun provisionWifi(credentials: WifiCredentials)
    suspend fun sendCommand(command: DeviceCommand)
}

data class ProtocolEvent(
    val timestamp: Instant,
    val kind: Kind,
    val message: String,
) {
    enum class Kind { TX, RX, INFO, ERROR }
}
