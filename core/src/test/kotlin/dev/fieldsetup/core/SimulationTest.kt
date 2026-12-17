package dev.fieldsetup.core

import dev.fieldsetup.core.connection.ConnectionState
import dev.fieldsetup.core.connection.ReconnectPolicy
import dev.fieldsetup.core.log.CsvExporter
import dev.fieldsetup.core.log.TelemetryLog
import dev.fieldsetup.core.log.TelemetrySample
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.FaultCode
import dev.fieldsetup.core.model.OperatingMode
import dev.fieldsetup.core.model.OperatingState
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity
import dev.fieldsetup.core.model.WifiState
import dev.fieldsetup.core.protocol.FieldNodeCodec
import dev.fieldsetup.core.protocol.FieldNodeGatt
import dev.fieldsetup.core.protocol.ProtocolException
import dev.fieldsetup.core.sim.SimulatedFieldNode
import dev.fieldsetup.core.sim.SimulatedFieldNodeClient
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class SimulationTest {

    @Test
    fun `charge only mode raises soc and stops at the limit`() {
        val node = SimulatedFieldNode()
        node.write(
            FieldNodeGatt.CONFIG,
            FieldNodeCodec.encodeConfig(DeviceConfig.DEFAULT.copy(mode = OperatingMode.CHARGE_ONLY, socMaxPercent = 60)),
        )
        val first = FieldNodeCodec.decodeStatus(node.tick(1_000))
        assertEquals(OperatingState.CHARGING, first.state)
        repeat(600) { node.tick(1_000) }
        val later = node.status()
        assertEquals(OperatingState.IDLE, later.state)
        assertTrue(later.socPercent in 60..61)
    }

    @Test
    fun `device rejects an invalid config written by a misbehaving client`() {
        val node = SimulatedFieldNode()
        // Hand-crafted bytes: min SOC 90 > max SOC 10 (bypasses the app-side encoder check)
        val bytes = byteArrayOf(1, 0, 0x10, 0x27, 90, 10, 0xE8.toByte(), 0x03)
        assertThrows(ProtocolException::class.java) { node.write(FieldNodeGatt.CONFIG, bytes) }
        assertEquals(DeviceConfig.DEFAULT, node.config)
    }

    @Test
    fun `fault can be raised and cleared`() {
        val node = SimulatedFieldNode()
        node.write(FieldNodeGatt.COMMAND, FieldNodeCodec.encodeCommand(DeviceCommand.SimulateFault(FaultCode.GROUND_FAULT)))
        val faulted = FieldNodeCodec.decodeStatus(node.tick(1_000))
        assertEquals(OperatingState.FAULT, faulted.state)
        assertEquals(FaultCode.GROUND_FAULT, faulted.fault)
        assertEquals(0.0, faulted.current, 0.0)
        node.write(FieldNodeGatt.COMMAND, FieldNodeCodec.encodeCommand(DeviceCommand.ClearFault))
        assertTrue(FieldNodeCodec.decodeStatus(node.tick(1_000)).state != OperatingState.FAULT)
    }

    @Test
    fun `wifi provisioning reports connecting then connected`() {
        val node = SimulatedFieldNode()
        node.write(
            FieldNodeGatt.WIFI_PROVISION,
            FieldNodeCodec.encodeWifiCredentials(WifiCredentials("site", "password123", WifiSecurity.WPA2_PSK)),
        )
        assertEquals(WifiState.CONNECTING, node.wifiStatus.state)
        repeat(3) { node.tick(1_000) }
        assertEquals(WifiState.CONNECTED, node.wifiStatus.state)
    }

    @Test
    fun `client streams status and recovers from link loss`() = runTest {
        val client = SimulatedFieldNodeClient(
            scope = backgroundScope,
            reconnectPolicy = ReconnectPolicy(initialDelayMs = 1_000, jitter = 0.0, maxAttempts = 3),
            failedReconnectAttempts = 1,
        )
        client.connect()
        advanceTimeBy(2_000)
        assertTrue(client.connectionState.value is ConnectionState.Ready)
        assertTrue(client.status.value != null)

        client.simulateLinkLoss()
        advanceTimeBy(10)
        assertEquals(1, (client.connectionState.value as ConnectionState.Reconnecting).attempt)
        advanceTimeBy(1_400) // attempt 1 fails
        assertEquals(2, (client.connectionState.value as ConnectionState.Reconnecting).attempt)
        advanceTimeBy(2_400) // attempt 2 succeeds
        assertTrue(client.connectionState.value is ConnectionState.Ready)

        client.writeConfig(DeviceConfig.DEFAULT.copy(maxPowerWatts = 3_000))
        assertEquals(3_000, client.readConfig().maxPowerWatts)
        client.disconnect()
        assertEquals(ConnectionState.Disconnected, client.connectionState.value)
    }

    @Test
    fun `client pairs on first connect only`() = runTest {
        val client = SimulatedFieldNodeClient(
            scope = backgroundScope,
            reconnectPolicy = ReconnectPolicy(initialDelayMs = 100, jitter = 0.0, maxAttempts = 3),
            failedReconnectAttempts = 0,
        )
        client.connect()
        advanceTimeBy(400)
        assertEquals(ConnectionState.Pairing, client.connectionState.value)
        advanceTimeBy(2_000)
        assertTrue(client.connectionState.value is ConnectionState.Ready)

        // A reconnect reuses the bond: no second pairing.
        val seen = mutableListOf<ConnectionState>()
        backgroundScope.launch { client.connectionState.collect { seen += it } }
        client.simulateLinkLoss()
        advanceTimeBy(2_000)
        assertTrue(client.connectionState.value is ConnectionState.Ready)
        assertTrue(ConnectionState.Pairing !in seen)
    }

    @Test
    fun `client gives up after max attempts`() = runTest {
        val client = SimulatedFieldNodeClient(
            scope = backgroundScope,
            reconnectPolicy = ReconnectPolicy(initialDelayMs = 100, maxDelayMs = 100, jitter = 0.0, maxAttempts = 2),
            failedReconnectAttempts = 99,
        )
        client.connect()
        advanceTimeBy(1_000)
        client.simulateLinkLoss()
        advanceTimeBy(5_000)
        assertTrue(client.connectionState.value is ConnectionState.Failed)
    }

    @Test
    fun `csv export has header and one row per sample`() {
        val log = TelemetryLog(capacity = 2)
        val node = SimulatedFieldNode()
        repeat(3) { i ->
            log.add(TelemetrySample(Instant.ofEpochSecond(1_700_000_000L + i), FieldNodeCodec.decodeStatus(node.tick(1_000))))
        }
        val lines = CsvExporter.export(log.snapshot(), ZoneOffset.UTC).trim().lines()
        assertEquals(CsvExporter.HEADER, lines[0])
        assertEquals(3, lines.size) // capacity 2 → oldest sample dropped
        assertTrue(lines[1].startsWith("2023-11-14T22:13:21Z,"))
        assertEquals(CsvExporter.HEADER.split(',').size, lines[1].split(',').size)
    }
}
