package dev.fieldsetup.core.protocol

import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.OperatingMode
import dev.fieldsetup.core.model.OperatingState
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity
import dev.fieldsetup.core.model.WifiState
import dev.fieldsetup.core.model.WifiStatus
import kotlin.math.roundToInt

/**
 * Encodes and decodes every characteristic value. All multi-byte fields are little-endian,
 * matching what the ESP32 (and most BLE SoCs) produce natively.
 *
 * Decoders are strict about length and version so that a firmware/app mismatch fails loudly
 * instead of showing wrong numbers to an installer.
 */
object FieldNodeCodec {

    const val STATUS_SIZE = 16
    const val CONFIG_SIZE = 8

    // ---- Status (read / notify) ------------------------------------------------------------

    fun decodeStatus(bytes: ByteArray): DeviceStatus {
        requireSize("Status", bytes, STATUS_SIZE)
        val b = bytes.leBuffer()
        checkVersion("Status", b.u8())
        return DeviceStatus(
            state = OperatingState.fromCodeOrThrow(b.u8()),
            voltage = b.u16() / 10.0,
            current = b.s16() / 10.0,
            socPercent = b.u8(),
            temperatureC = b.s8(),
            errorCode = b.u16(),
            uptimeSeconds = b.u32(),
            sequence = b.u16(),
        )
    }

    fun encodeStatus(status: DeviceStatus): ByteArray =
        leBuffer(STATUS_SIZE)
            .put(FieldNodeGatt.PROTOCOL_VERSION.toByte())
            .put(status.state.code.toByte())
            .putShort((status.voltage * 10).roundToInt().toShort())
            .putShort((status.current * 10).roundToInt().toShort())
            .put(status.socPercent.toByte())
            .put(status.temperatureC.toByte())
            .putShort(status.errorCode.toShort())
            .putInt(status.uptimeSeconds.toInt())
            .putShort(status.sequence.toShort())
            .array()

    // ---- Config (read / write) -------------------------------------------------------------

    fun decodeConfig(bytes: ByteArray): DeviceConfig {
        requireSize("Config", bytes, CONFIG_SIZE)
        val b = bytes.leBuffer()
        checkVersion("Config", b.u8())
        return DeviceConfig(
            mode = OperatingMode.fromCodeOrThrow(b.u8()),
            maxPowerWatts = b.u16(),
            socMinPercent = b.u8(),
            socMaxPercent = b.u8(),
            reportIntervalMs = b.u16(),
        )
    }

    fun encodeConfig(config: DeviceConfig): ByteArray {
        val errors = ConfigValidator.validate(config)
        require(errors.isEmpty()) { "Refusing to encode invalid config: $errors" }
        return leBuffer(CONFIG_SIZE)
            .put(FieldNodeGatt.PROTOCOL_VERSION.toByte())
            .put(config.mode.code.toByte())
            .putShort(config.maxPowerWatts.toShort())
            .put(config.socMinPercent.toByte())
            .put(config.socMaxPercent.toByte())
            .putShort(config.reportIntervalMs.toShort())
            .array()
    }

    // ---- Wi-Fi provisioning (write, TLV) ---------------------------------------------------

    private const val TLV_SSID = 0x01
    private const val TLV_PASSPHRASE = 0x02
    private const val TLV_SECURITY = 0x03

    /**
     * Type-Length-Value so that fields can be added later without breaking old firmware
     * (unknown types are skipped by the device).
     */
    fun encodeWifiCredentials(credentials: WifiCredentials): ByteArray {
        val errors = WifiValidator.validate(credentials)
        require(errors.isEmpty()) { "Refusing to encode invalid Wi-Fi credentials: $errors" }
        val ssid = credentials.ssid.toByteArray(Charsets.UTF_8)
        val pass = credentials.passphrase.toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        fun tlv(type: Int, value: ByteArray) {
            out.write(type)
            out.write(value.size)
            out.write(value)
        }
        tlv(TLV_SSID, ssid)
        tlv(TLV_PASSPHRASE, pass)
        tlv(TLV_SECURITY, byteArrayOf(credentials.security.code.toByte()))
        return out.toByteArray()
    }

    fun decodeWifiCredentials(bytes: ByteArray): WifiCredentials {
        var ssid: String? = null
        var pass = ""
        var security = WifiSecurity.WPA2_PSK
        var i = 0
        while (i < bytes.size) {
            if (i + 2 > bytes.size) throw ProtocolException("Truncated TLV header at offset $i")
            val type = bytes[i].toInt() and 0xFF
            val len = bytes[i + 1].toInt() and 0xFF
            val start = i + 2
            val end = start + len
            if (end > bytes.size) throw ProtocolException("TLV type $type overruns payload")
            val value = bytes.copyOfRange(start, end)
            when (type) {
                TLV_SSID -> ssid = value.toString(Charsets.UTF_8)
                TLV_PASSPHRASE -> pass = value.toString(Charsets.UTF_8)
                TLV_SECURITY -> security = WifiSecurity.fromCode(value.firstOrNull()?.toInt() ?: 0)
                else -> Unit // forward compatible: ignore unknown fields
            }
            i = end
        }
        return WifiCredentials(ssid ?: throw ProtocolException("Missing SSID"), pass, security)
    }

    // ---- Wi-Fi status (read / notify) ------------------------------------------------------

    /** Sentinel for "no RSSI" because 0 dBm is a (theoretically) valid reading. */
    private const val RSSI_NONE: Byte = 0x7F

    fun decodeWifiStatus(bytes: ByteArray): WifiStatus {
        requireSize("WifiStatus", bytes, 2)
        val state = WifiState.entries.firstOrNull { it.code == (bytes[0].toInt() and 0xFF) }
            ?: throw ProtocolException("Unknown Wi-Fi state ${bytes[0]}")
        return WifiStatus(state, rssi = bytes[1].takeIf { it != RSSI_NONE }?.toInt())
    }

    fun encodeWifiStatus(status: WifiStatus): ByteArray =
        byteArrayOf(status.state.code.toByte(), status.rssi?.toByte() ?: RSSI_NONE)

    // ---- Command (write) -------------------------------------------------------------------

    object Opcode {
        const val CLEAR_FAULT = 0x01
        const val REBOOT = 0x02
        const val IDENTIFY = 0x03
        const val SIMULATE_FAULT = 0x10
    }

    fun encodeCommand(command: DeviceCommand): ByteArray = when (command) {
        DeviceCommand.ClearFault -> byteArrayOf(Opcode.CLEAR_FAULT.toByte())
        DeviceCommand.Reboot -> byteArrayOf(Opcode.REBOOT.toByte())
        DeviceCommand.Identify -> byteArrayOf(Opcode.IDENTIFY.toByte())
        is DeviceCommand.SimulateFault ->
            leBuffer(3).put(Opcode.SIMULATE_FAULT.toByte()).putShort(command.fault.code.toShort()).array()
    }

    fun decodeCommand(bytes: ByteArray): DeviceCommand {
        if (bytes.isEmpty()) throw ProtocolException("Empty command")
        return when (bytes[0].toInt() and 0xFF) {
            Opcode.CLEAR_FAULT -> DeviceCommand.ClearFault
            Opcode.REBOOT -> DeviceCommand.Reboot
            Opcode.IDENTIFY -> DeviceCommand.Identify
            Opcode.SIMULATE_FAULT -> {
                requireSize("SimulateFault", bytes, 3)
                val code = bytes.leBuffer().apply { get() }.u16()
                val fault = dev.fieldsetup.core.model.FaultCode.fromCode(code)
                    ?: throw ProtocolException("Unknown fault code 0x%04X".format(code))
                DeviceCommand.SimulateFault(fault)
            }
            else -> throw ProtocolException("Unknown opcode 0x%02X".format(bytes[0]))
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private fun requireSize(name: String, bytes: ByteArray, expected: Int) {
        if (bytes.size != expected) {
            throw ProtocolException("$name: expected $expected bytes, got ${bytes.size} (${bytes.toHex()})")
        }
    }

    private fun checkVersion(name: String, version: Int) {
        if (version != FieldNodeGatt.PROTOCOL_VERSION) {
            throw ProtocolException(
                "$name: protocol v$version is not supported (app speaks v${FieldNodeGatt.PROTOCOL_VERSION}). " +
                    "Update the app or the device firmware.",
            )
        }
    }

    private fun OperatingState.Companion.fromCodeOrThrow(code: Int) =
        OperatingState.entries.firstOrNull { it.code == code } ?: throw ProtocolException("Unknown state $code")

    private fun OperatingMode.Companion.fromCodeOrThrow(code: Int) =
        OperatingMode.entries.firstOrNull { it.code == code } ?: throw ProtocolException("Unknown mode $code")
}
