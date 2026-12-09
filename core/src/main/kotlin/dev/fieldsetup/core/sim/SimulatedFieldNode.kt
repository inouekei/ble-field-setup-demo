package dev.fieldsetup.core.sim

import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceInfo
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.FaultCode
import dev.fieldsetup.core.model.OperatingMode
import dev.fieldsetup.core.model.OperatingState
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity
import dev.fieldsetup.core.model.WifiState
import dev.fieldsetup.core.model.WifiStatus
import dev.fieldsetup.core.protocol.ConfigValidator
import dev.fieldsetup.core.protocol.FieldNodeCodec
import dev.fieldsetup.core.protocol.FieldNodeGatt
import dev.fieldsetup.core.protocol.ProtocolException
import dev.fieldsetup.core.protocol.WifiValidator
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random

/**
 * Device-side model of a Field Node: the same behaviour as the ESP32 firmware, at byte level.
 * It answers GATT reads/writes with raw bytes, so the codec is exercised exactly as over the air.
 *
 * The battery model is deliberately simple and runs [timeScale] times faster than real time,
 * so SOC visibly moves during a 30-second demo.
 */
class SimulatedFieldNode(
    val info: DeviceInfo = DeviceInfo("FN-SIM-1", "1.0.0-sim", "SIM000001"),
    private val capacityWh: Double = 10_000.0,
    private val timeScale: Double = 60.0,
    private val random: Random = Random(42),
) {
    var config: DeviceConfig = DeviceConfig.DEFAULT
        private set
    var wifiStatus = WifiStatus(WifiState.NOT_CONFIGURED, null)
        private set
    var lastIdentifyAtMs: Long? = null
        private set

    private var soc = 55.0
    private var state = OperatingState.IDLE
    private var fault = FaultCode.NONE
    private var current = 0.0
    private var voltage = 400.0
    private var uptimeMs = 0L
    private var sequence = 0
    private var pendingWifi: WifiCredentials? = null
    private var wifiTimerMs = 0L

    fun status(): DeviceStatus = DeviceStatus(
        state = state,
        voltage = voltage,
        current = current,
        socPercent = soc.toInt().coerceIn(0, 100),
        temperatureC = (25 + abs(voltage * current) / 800).toInt(),
        errorCode = fault.code,
        uptimeSeconds = uptimeMs / 1000,
        sequence = sequence,
    )

    /** Advance the simulation; returns the Status bytes to notify. */
    fun tick(elapsedMs: Long): ByteArray {
        uptimeMs += elapsedMs
        updateBattery(elapsedMs)
        updateWifi(elapsedMs)
        sequence = (sequence + 1) and 0xFFFF
        return FieldNodeCodec.encodeStatus(status())
    }

    // ---- GATT surface ----------------------------------------------------------------------

    fun read(characteristic: UUID): ByteArray = when (characteristic) {
        FieldNodeGatt.STATUS -> FieldNodeCodec.encodeStatus(status())
        FieldNodeGatt.CONFIG -> FieldNodeCodec.encodeConfig(config)
        FieldNodeGatt.WIFI_STATUS -> FieldNodeCodec.encodeWifiStatus(wifiStatus)
        FieldNodeGatt.MODEL_NUMBER -> info.model.toByteArray()
        FieldNodeGatt.FIRMWARE_REVISION -> info.firmwareVersion.toByteArray()
        FieldNodeGatt.SERIAL_NUMBER -> info.serialNumber.toByteArray()
        else -> throw ProtocolException("Characteristic $characteristic is not readable")
    }

    /** @throws ProtocolException the equivalent of an ATT error response from the device. */
    fun write(characteristic: UUID, value: ByteArray) {
        when (characteristic) {
            FieldNodeGatt.CONFIG -> {
                val newConfig = FieldNodeCodec.decodeConfig(value)
                val errors = ConfigValidator.validate(newConfig)
                if (errors.isNotEmpty()) throw ProtocolException("Config rejected: $errors")
                config = newConfig
            }
            FieldNodeGatt.WIFI_PROVISION -> {
                val creds = FieldNodeCodec.decodeWifiCredentials(value)
                if (WifiValidator.validate(creds).isNotEmpty()) throw ProtocolException("Wi-Fi rejected")
                pendingWifi = creds
                wifiTimerMs = 0
                wifiStatus = WifiStatus(WifiState.CONNECTING, null)
            }
            FieldNodeGatt.COMMAND -> execute(FieldNodeCodec.decodeCommand(value))
            else -> throw ProtocolException("Characteristic $characteristic is not writable")
        }
    }

    // ---- behaviour -------------------------------------------------------------------------

    private fun execute(command: DeviceCommand) {
        when (command) {
            DeviceCommand.ClearFault -> {
                fault = FaultCode.NONE
                if (state == OperatingState.FAULT) state = OperatingState.IDLE
            }
            DeviceCommand.Reboot -> {
                uptimeMs = 0
                sequence = 0
                state = OperatingState.IDLE
                fault = FaultCode.NONE
            }
            DeviceCommand.Identify -> lastIdentifyAtMs = uptimeMs
            is DeviceCommand.SimulateFault -> {
                fault = command.fault
                state = OperatingState.FAULT
            }
        }
    }

    private fun updateBattery(elapsedMs: Long) {
        if (fault != FaultCode.NONE) {
            state = OperatingState.FAULT
            current = 0.0
        } else {
            state = nextState()
            val powerW = when (state) {
                OperatingState.CHARGING -> config.maxPowerWatts.toDouble()
                OperatingState.DISCHARGING -> -config.maxPowerWatts.toDouble()
                else -> 0.0
            }
            val hours = elapsedMs / 3_600_000.0 * timeScale
            soc = (soc + powerW * hours / capacityWh * 100).coerceIn(0.0, 100.0)
            voltage = 360 + 0.8 * soc + random.nextDouble(-0.3, 0.3)
            current = powerW / voltage
        }
    }

    private fun nextState(): OperatingState = when (config.mode) {
        OperatingMode.MAINTENANCE -> OperatingState.IDLE
        OperatingMode.CHARGE_ONLY ->
            if (soc < config.socMaxPercent) OperatingState.CHARGING else OperatingState.IDLE
        OperatingMode.DISCHARGE_ONLY ->
            if (soc > config.socMinPercent) OperatingState.DISCHARGING else OperatingState.IDLE
        OperatingMode.AUTO -> when {
            // Cycle between the SOC window limits so the demo always shows movement.
            state == OperatingState.CHARGING && soc >= config.socMaxPercent -> OperatingState.DISCHARGING
            state == OperatingState.DISCHARGING && soc <= config.socMinPercent -> OperatingState.CHARGING
            state == OperatingState.CHARGING || state == OperatingState.DISCHARGING -> state
            soc < config.socMaxPercent -> OperatingState.CHARGING
            else -> OperatingState.DISCHARGING
        }
    }

    private fun updateWifi(elapsedMs: Long) {
        val creds = pendingWifi ?: return
        wifiTimerMs += elapsedMs
        if (wifiTimerMs < WIFI_JOIN_TIME_MS) return
        pendingWifi = null
        // Demo rule: a passphrase of "wrongpassword" fails, so the error path can be shown.
        wifiStatus = if (creds.security != WifiSecurity.OPEN && creds.passphrase == "wrongpassword") {
            WifiStatus(WifiState.FAILED, null)
        } else {
            WifiStatus(WifiState.CONNECTED, rssi = -48 - random.nextInt(20))
        }
    }

    companion object {
        const val WIFI_JOIN_TIME_MS = 2_500L
    }
}
