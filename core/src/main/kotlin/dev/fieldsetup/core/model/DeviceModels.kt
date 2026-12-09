package dev.fieldsetup.core.model

/** What the simulated charger / battery is doing right now. */
enum class OperatingState(val code: Int) {
    IDLE(0),
    CHARGING(1),
    DISCHARGING(2),
    FAULT(3),
    ;

    companion object {
        fun fromCode(code: Int): OperatingState =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown operating state: $code")
    }
}

/** How the device decides between charging and discharging. */
enum class OperatingMode(val code: Int) {
    AUTO(0),
    CHARGE_ONLY(1),
    DISCHARGE_ONLY(2),
    MAINTENANCE(3),
    ;

    companion object {
        fun fromCode(code: Int): OperatingMode =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown operating mode: $code")
    }
}

/**
 * Fault codes reported in [DeviceStatus.errorCode].
 * The high byte groups faults by subsystem, which is a common pattern in real device specs.
 */
enum class FaultCode(val code: Int, val description: String) {
    NONE(0x0000, "No fault"),
    OVER_VOLTAGE(0x0101, "DC bus over-voltage"),
    UNDER_VOLTAGE(0x0102, "DC bus under-voltage"),
    OVER_TEMPERATURE(0x0201, "Over-temperature"),
    GROUND_FAULT(0x0301, "Ground fault detected"),
    COMM_TIMEOUT(0x0401, "Upstream communication timeout"),
    ;

    companion object {
        /** Unknown codes are not an error: newer firmware may add codes the app doesn't know yet. */
        fun fromCode(code: Int): FaultCode? = entries.firstOrNull { it.code == code }
    }
}

/** Live telemetry, decoded from the Status characteristic. */
data class DeviceStatus(
    val state: OperatingState,
    /** Volts. */
    val voltage: Double,
    /** Amps. Positive while charging, negative while discharging. */
    val current: Double,
    /** State of charge, 0–100 %. */
    val socPercent: Int,
    /** Degrees Celsius. */
    val temperatureC: Int,
    val errorCode: Int,
    val uptimeSeconds: Long,
    /** Increments on every notification; used to detect dropped packets. */
    val sequence: Int,
) {
    val powerWatts: Double get() = voltage * current
    val fault: FaultCode? get() = FaultCode.fromCode(errorCode)
}

/** Writable installer settings, encoded to/from the Config characteristic. */
data class DeviceConfig(
    val mode: OperatingMode,
    val maxPowerWatts: Int,
    val socMinPercent: Int,
    val socMaxPercent: Int,
    val reportIntervalMs: Int,
) {
    companion object {
        const val MAX_POWER_LIMIT_W = 22_000
        const val MIN_REPORT_INTERVAL_MS = 200
        const val MAX_REPORT_INTERVAL_MS = 10_000

        val DEFAULT = DeviceConfig(
            mode = OperatingMode.AUTO,
            maxPowerWatts = 7_400,
            socMinPercent = 10,
            socMaxPercent = 90,
            reportIntervalMs = 1_000,
        )
    }
}

enum class WifiSecurity(val code: Int) {
    OPEN(0),
    WPA2_PSK(1),
    WPA3_SAE(2),
    ;

    companion object {
        fun fromCode(code: Int): WifiSecurity =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown Wi-Fi security: $code")
    }
}

data class WifiCredentials(
    val ssid: String,
    val passphrase: String,
    val security: WifiSecurity,
) {
    /** Never print the passphrase in logs. */
    override fun toString(): String = "WifiCredentials(ssid=$ssid, security=$security, passphrase=***)"
}

enum class WifiState(val code: Int) {
    NOT_CONFIGURED(0),
    CONNECTING(1),
    CONNECTED(2),
    FAILED(3),
    ;

    companion object {
        fun fromCode(code: Int): WifiState =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown Wi-Fi state: $code")
    }
}

data class WifiStatus(
    val state: WifiState,
    /** dBm, or null when not connected. */
    val rssi: Int?,
)

/** One-shot commands written to the Command characteristic. */
sealed class DeviceCommand {
    data object ClearFault : DeviceCommand()
    data object Reboot : DeviceCommand()
    /** Blink the device LED so the installer can find the right unit on a wall of chargers. */
    data object Identify : DeviceCommand()
    /** Demo only: make the device raise a fault so the error UI can be shown. */
    data class SimulateFault(val fault: FaultCode) : DeviceCommand()
}

/** Static information from the standard Device Information Service (0x180A). */
data class DeviceInfo(
    val model: String,
    val firmwareVersion: String,
    val serialNumber: String,
)
