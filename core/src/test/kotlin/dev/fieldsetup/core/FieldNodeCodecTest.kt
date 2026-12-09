package dev.fieldsetup.core

import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.FaultCode
import dev.fieldsetup.core.model.OperatingMode
import dev.fieldsetup.core.model.OperatingState
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity
import dev.fieldsetup.core.model.WifiState
import dev.fieldsetup.core.model.WifiStatus
import dev.fieldsetup.core.protocol.FieldNodeCodec
import dev.fieldsetup.core.protocol.ProtocolException
import dev.fieldsetup.core.protocol.toHex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldNodeCodecTest {

    private val status = DeviceStatus(
        state = OperatingState.DISCHARGING,
        voltage = 402.5,
        current = -18.3,
        socPercent = 76,
        temperatureC = -5,
        errorCode = 0,
        uptimeSeconds = 86_400,
        sequence = 0xFFFE,
    )

    @Test
    fun `status round-trips including negative and unsigned fields`() {
        val bytes = FieldNodeCodec.encodeStatus(status)
        assertEquals(FieldNodeCodec.STATUS_SIZE, bytes.size)
        assertEquals(status, FieldNodeCodec.decodeStatus(bytes))
    }

    @Test
    fun `status matches the documented byte layout`() {
        // Same vector as docs/gatt-spec.md, so firmware and app can be checked against one source.
        val bytes = FieldNodeCodec.encodeStatus(status)
        assertEquals("01 02 B9 0F 49 FF 4C FB 00 00 80 51 01 00 FE FF", bytes.toHex())
    }

    @Test
    fun `status with wrong length is rejected`() {
        assertThrows(ProtocolException::class.java) { FieldNodeCodec.decodeStatus(ByteArray(15)) }
    }

    @Test
    fun `status from newer protocol version is rejected with a clear message`() {
        val bytes = FieldNodeCodec.encodeStatus(status).also { it[0] = 2 }
        val e = assertThrows(ProtocolException::class.java) { FieldNodeCodec.decodeStatus(bytes) }
        assertTrue(e.message!!.contains("v2"))
    }

    @Test
    fun `unknown fault code still decodes`() {
        val decoded = FieldNodeCodec.decodeStatus(FieldNodeCodec.encodeStatus(status.copy(errorCode = 0x0999)))
        assertEquals(0x0999, decoded.errorCode)
        assertNull(decoded.fault)
    }

    @Test
    fun `config round-trips`() {
        val config = DeviceConfig(OperatingMode.CHARGE_ONLY, 22_000, 5, 95, 500)
        assertEquals(config, FieldNodeCodec.decodeConfig(FieldNodeCodec.encodeConfig(config)))
    }

    @Test
    fun `invalid config is never encoded`() {
        val bad = DeviceConfig.DEFAULT.copy(socMinPercent = 90, socMaxPercent = 10)
        assertThrows(IllegalArgumentException::class.java) { FieldNodeCodec.encodeConfig(bad) }
    }

    @Test
    fun `wifi credentials round-trip with multibyte ssid`() {
        val creds = WifiCredentials("現場Wi-Fi", "correct horse", WifiSecurity.WPA3_SAE)
        assertEquals(creds, FieldNodeCodec.decodeWifiCredentials(FieldNodeCodec.encodeWifiCredentials(creds)))
    }

    @Test
    fun `wifi TLV decoder skips unknown fields`() {
        val known = FieldNodeCodec.encodeWifiCredentials(WifiCredentials("site", "", WifiSecurity.OPEN))
        val withExtra = byteArrayOf(0x7E, 2, 1, 2) + known
        assertEquals("site", FieldNodeCodec.decodeWifiCredentials(withExtra).ssid)
    }

    @Test
    fun `truncated wifi TLV is rejected`() {
        assertThrows(ProtocolException::class.java) {
            FieldNodeCodec.decodeWifiCredentials(byteArrayOf(0x01, 10, 'a'.code.toByte()))
        }
    }

    @Test
    fun `wifi credentials toString hides passphrase`() {
        val s = WifiCredentials("site", "supersecret", WifiSecurity.WPA2_PSK).toString()
        assertTrue(!s.contains("supersecret"))
    }

    @Test
    fun `wifi status distinguishes missing rssi`() {
        listOf(WifiStatus(WifiState.CONNECTED, -61), WifiStatus(WifiState.FAILED, null)).forEach {
            assertEquals(it, FieldNodeCodec.decodeWifiStatus(FieldNodeCodec.encodeWifiStatus(it)))
        }
    }

    @Test
    fun `commands round-trip`() {
        listOf(
            DeviceCommand.ClearFault,
            DeviceCommand.Reboot,
            DeviceCommand.Identify,
            DeviceCommand.SimulateFault(FaultCode.OVER_TEMPERATURE),
        ).forEach { assertEquals(it, FieldNodeCodec.decodeCommand(FieldNodeCodec.encodeCommand(it))) }
        assertEquals("10 01 02", FieldNodeCodec.encodeCommand(DeviceCommand.SimulateFault(FaultCode.OVER_TEMPERATURE)).toHex())
    }
}
