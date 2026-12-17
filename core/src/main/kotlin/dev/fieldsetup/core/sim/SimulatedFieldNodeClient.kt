package dev.fieldsetup.core.sim

import dev.fieldsetup.core.FieldNodeClient
import dev.fieldsetup.core.ProtocolEvent
import dev.fieldsetup.core.connection.ConnectionState
import dev.fieldsetup.core.connection.ReconnectPolicy
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceInfo
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiStatus
import dev.fieldsetup.core.protocol.FieldNodeCodec
import dev.fieldsetup.core.protocol.FieldNodeGatt
import dev.fieldsetup.core.protocol.toHex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Clock
import java.util.UUID

/**
 * [FieldNodeClient] backed by an in-process [SimulatedFieldNode].
 *
 * Lets anyone try the app without hardware, and lets the UI be demoed through the
 * awkward cases too: call [simulateLinkLoss] to watch the auto-reconnect flow.
 */
class SimulatedFieldNodeClient(
    private val scope: CoroutineScope,
    val device: SimulatedFieldNode = SimulatedFieldNode(),
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(maxAttempts = 3),
    private val latencyMs: Long = 60,
    private val clock: Clock = Clock.systemUTC(),
    /** How many reconnect attempts fail after [simulateLinkLoss] before one succeeds. */
    var failedReconnectAttempts: Int = 1,
) : FieldNodeClient {

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _status = MutableStateFlow<DeviceStatus?>(null)
    override val status: StateFlow<DeviceStatus?> = _status.asStateFlow()

    private val _wifiStatus = MutableStateFlow<WifiStatus?>(null)
    override val wifiStatus: StateFlow<WifiStatus?> = _wifiStatus.asStateFlow()

    private val _events = MutableSharedFlow<ProtocolEvent>(replay = 50, extraBufferCapacity = 200)
    override val events = _events.asSharedFlow()

    private var linkJob: Job? = null

    /** Like a real phone, the simulator pairs once per session and reconnects with the stored bond. */
    private var bonded = false

    override suspend fun connect() {
        if (linkJob?.isActive == true) return
        linkJob = scope.launch { runLink() }
    }

    override suspend fun disconnect() {
        linkJob?.cancel()
        linkJob = null
        _connectionState.value = ConnectionState.Disconnected
        log(ProtocolEvent.Kind.INFO, "Disconnected by user")
    }

    /** Pretend the installer walked out of range. */
    fun simulateLinkLoss() {
        val job = linkJob ?: return
        job.cancel()
        linkJob = scope.launch { reconnectLoop("Link lost (simulated: GATT status 8, supervision timeout)") }
    }

    private suspend fun runLink() {
        _connectionState.value = ConnectionState.Connecting
        log(ProtocolEvent.Kind.INFO, "Connecting to ${device.info.model}")
        delay(latencyMs * 5)
        if (!bonded) {
            _connectionState.value = ConnectionState.Pairing
            log(ProtocolEvent.Kind.INFO, "Not paired yet: pairing (simulated passkey entry)")
            delay(latencyMs * 5)
            bonded = true
            log(ProtocolEvent.Kind.INFO, "Paired: link is encrypted and authenticated")
        }
        establish()
        streamNotifications()
    }

    private suspend fun establish() {
        _connectionState.value = ConnectionState.Initializing
        log(ProtocolEvent.Kind.INFO, "Services discovered, MTU ${FieldNodeGatt.PREFERRED_MTU}")
        _wifiStatus.value = FieldNodeCodec.decodeWifiStatus(rx("WifiStatus", FieldNodeGatt.WIFI_STATUS))
        _connectionState.value = ConnectionState.Ready(FieldNodeGatt.PREFERRED_MTU)
    }

    private suspend fun streamNotifications() {
        while (true) { // exits by cancellation inside delay()
            val interval = device.config.reportIntervalMs.toLong()
            delay(interval)
            val bytes = device.tick(interval)
            log(ProtocolEvent.Kind.RX, "Status ⇐ ${bytes.toHex()}")
            _status.value = FieldNodeCodec.decodeStatus(bytes)
            val wifi = device.wifiStatus
            if (wifi != _wifiStatus.value) {
                _wifiStatus.value = wifi
                log(ProtocolEvent.Kind.RX, "WifiStatus ⇐ ${FieldNodeCodec.encodeWifiStatus(wifi).toHex()}")
            }
        }
    }

    private suspend fun reconnectLoop(reason: String) {
        log(ProtocolEvent.Kind.ERROR, reason)
        var attempt = 1
        while (true) {
            val wait = reconnectPolicy.delayFor(attempt)
            if (wait == null) {
                _connectionState.value = ConnectionState.Failed("Could not reconnect after ${attempt - 1} attempts")
                return
            }
            _connectionState.value = ConnectionState.Reconnecting(attempt, wait, reason)
            delay(wait)
            _connectionState.value = ConnectionState.Connecting
            delay(latencyMs * 5)
            if (attempt <= failedReconnectAttempts) {
                log(ProtocolEvent.Kind.ERROR, "Reconnect attempt $attempt failed (GATT status 133)")
                attempt++
                continue
            }
            log(ProtocolEvent.Kind.INFO, "Reconnected on attempt $attempt")
            establish()
            streamNotifications()
            return
        }
    }

    override suspend fun readDeviceInfo(): DeviceInfo = DeviceInfo(
        model = rx("Model", FieldNodeGatt.MODEL_NUMBER).decodeToString(),
        firmwareVersion = rx("Firmware", FieldNodeGatt.FIRMWARE_REVISION).decodeToString(),
        serialNumber = rx("Serial", FieldNodeGatt.SERIAL_NUMBER).decodeToString(),
    )

    override suspend fun readConfig(): DeviceConfig = FieldNodeCodec.decodeConfig(rx("Config", FieldNodeGatt.CONFIG))

    override suspend fun writeConfig(config: DeviceConfig) =
        tx("Config", FieldNodeGatt.CONFIG, FieldNodeCodec.encodeConfig(config))

    override suspend fun provisionWifi(credentials: WifiCredentials) {
        val bytes = FieldNodeCodec.encodeWifiCredentials(credentials)
        requireReady()
        delay(latencyMs)
        // Don't put the passphrase in the trace, even as hex.
        log(ProtocolEvent.Kind.TX, "WifiProvision ⇒ ${bytes.size} bytes (ssid=${credentials.ssid})")
        device.write(FieldNodeGatt.WIFI_PROVISION, bytes)
        _wifiStatus.value = device.wifiStatus
    }

    override suspend fun sendCommand(command: DeviceCommand) =
        tx("Command", FieldNodeGatt.COMMAND, FieldNodeCodec.encodeCommand(command))

    private suspend fun rx(name: String, uuid: UUID): ByteArray {
        requireReady(allowInitializing = true)
        delay(latencyMs)
        return device.read(uuid).also { log(ProtocolEvent.Kind.RX, "$name ⇐ ${it.toHex()}") }
    }

    private suspend fun tx(name: String, uuid: UUID, bytes: ByteArray) {
        requireReady()
        delay(latencyMs)
        log(ProtocolEvent.Kind.TX, "$name ⇒ ${bytes.toHex()}")
        device.write(uuid, bytes)
    }

    private fun requireReady(allowInitializing: Boolean = false) {
        val s = _connectionState.value
        val ok = s is ConnectionState.Ready || (allowInitializing && s is ConnectionState.Initializing)
        check(ok) { "Not connected (state: $s)" }
    }

    private fun log(kind: ProtocolEvent.Kind, message: String) {
        _events.tryEmit(ProtocolEvent(clock.instant(), kind, message))
    }
}
