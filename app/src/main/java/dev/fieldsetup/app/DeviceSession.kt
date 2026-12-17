package dev.fieldsetup.app

import dev.fieldsetup.core.FieldNodeClient
import dev.fieldsetup.core.ProtocolEvent
import dev.fieldsetup.core.connection.ConnectionState
import dev.fieldsetup.core.connection.SequenceTracker
import dev.fieldsetup.core.log.CsvExporter
import dev.fieldsetup.core.log.TelemetryLog
import dev.fieldsetup.core.log.TelemetrySample
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceInfo
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.sim.SimulatedFieldNodeClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class LinkQuality(val received: Long, val missed: Long, val lossRate: Double)

/**
 * State of one connected Field Node, independent of whether it is real BLE or the simulator.
 * Lives in the ViewModel's scope so it survives rotation.
 */
class DeviceSession(
    val client: FieldNodeClient,
    val displayName: String,
    /** Owned by this session and cancelled in [stop]; the client should run in it too. */
    private val scope: CoroutineScope,
) {
    val isDemo: Boolean get() = client is SimulatedFieldNodeClient

    val connectionState: StateFlow<ConnectionState> = client.connectionState
    val status: StateFlow<DeviceStatus?> = client.status
    val wifiStatus = client.wifiStatus

    private val _deviceInfo = MutableStateFlow<DeviceInfo?>(null)
    val deviceInfo: StateFlow<DeviceInfo?> = _deviceInfo.asStateFlow()

    /** Config as last confirmed by the device (read back after every write). */
    private val _config = MutableStateFlow<DeviceConfig?>(null)
    val config: StateFlow<DeviceConfig?> = _config.asStateFlow()

    /** Short rolling window for the on-screen chart. */
    private val _history = MutableStateFlow<List<DeviceStatus>>(emptyList())
    val history: StateFlow<List<DeviceStatus>> = _history.asStateFlow()

    private val _linkQuality = MutableStateFlow(LinkQuality(0, 0, 0.0))
    val linkQuality: StateFlow<LinkQuality> = _linkQuality.asStateFlow()

    private val _events = MutableStateFlow<List<ProtocolEvent>>(emptyList())
    val events: StateFlow<List<ProtocolEvent>> = _events.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** One-off user feedback (snackbar). */
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val telemetry = TelemetryLog()
    private val sequenceTracker = SequenceTracker()

    val telemetryCount: Int get() = telemetry.size

    fun start() {
        scope.launch { client.connect() }
        scope.launch {
            client.status.filterNotNull().collect { s ->
                telemetry.add(TelemetrySample(Instant.now(), s))
                sequenceTracker.onPacket(s.sequence)
                _linkQuality.value = LinkQuality(sequenceTracker.received, sequenceTracker.missed, sequenceTracker.lossRate)
                _history.update { (it + s).takeLast(HISTORY_SIZE) }
            }
        }
        scope.launch {
            client.events.collect { e -> _events.update { (it + e).takeLast(MAX_EVENTS) } }
        }
        scope.launch {
            var wasReady = false
            client.connectionState.collect { state ->
                val ready = state is ConnectionState.Ready
                if (ready && !wasReady) {
                    sequenceTracker.reset() // a gap across a reconnect is not packet loss
                    runAction(feedback = null) {
                        _deviceInfo.value = client.readDeviceInfo()
                        _config.value = client.readConfig()
                    }
                }
                wasReady = ready
            }
        }
    }

    suspend fun stop() {
        client.disconnect()
        scope.cancel()
    }

    fun applyConfig(config: DeviceConfig) = runAction("Settings saved and verified") {
        client.writeConfig(config)
        // Read back: a successful write response only means the device received the bytes.
        val confirmed = client.readConfig()
        _config.value = confirmed
        check(confirmed == config) { "Device stored different values than sent" }
    }

    fun provisionWifi(credentials: WifiCredentials) =
        runAction("Wi-Fi credentials sent. Waiting for the device to join…") { client.provisionWifi(credentials) }

    fun send(command: DeviceCommand, feedback: String) = runAction(feedback) { client.sendCommand(command) }

    fun simulateLinkLoss() {
        (client as? SimulatedFieldNodeClient)?.simulateLinkLoss()
    }

    /**
     * Writes the telemetry buffer to the app cache so it can be shared via FileProvider.
     * Earlier exports are deleted first: only the file being shared stays on the phone.
     */
    fun exportCsv(cacheDir: File): File {
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").format(Instant.now().atZone(ZoneId.systemDefault()))
        val serial = deviceInfo.value?.serialNumber ?: "unknown"
        return File(dir, "fieldnode-$serial-$stamp.csv").apply {
            writeText(CsvExporter.export(telemetry.snapshot()))
        }
    }

    private fun runAction(feedback: String?, block: suspend () -> Unit) {
        scope.launch {
            _busy.value = true
            try {
                block()
                feedback?.let { _messages.emit(it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.emit("Failed: ${e.message ?: e::class.simpleName}")
            } finally {
                _busy.value = false
            }
        }
    }

    private companion object {
        const val HISTORY_SIZE = 120
        const val MAX_EVENTS = 300
    }
}
