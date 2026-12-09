package dev.fieldsetup.core.protocol

import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity

/** A field-level validation error the UI can show next to the right input. */
data class FieldError(val field: String, val message: String)

/**
 * Validated on the phone before writing, so an installer gets an instant, specific message
 * instead of a generic GATT write error. The firmware re-validates (never trust the client).
 */
object ConfigValidator {
    fun validate(c: DeviceConfig): List<FieldError> = buildList {
        if (c.maxPowerWatts !in 0..DeviceConfig.MAX_POWER_LIMIT_W) {
            add(FieldError("maxPowerWatts", "Must be 0–${DeviceConfig.MAX_POWER_LIMIT_W} W"))
        }
        if (c.socMinPercent !in 0..100) add(FieldError("socMinPercent", "Must be 0–100 %"))
        if (c.socMaxPercent !in 0..100) add(FieldError("socMaxPercent", "Must be 0–100 %"))
        if (c.socMinPercent >= c.socMaxPercent) {
            add(FieldError("socMaxPercent", "Max SOC must be greater than min SOC"))
        }
        if (c.reportIntervalMs !in DeviceConfig.MIN_REPORT_INTERVAL_MS..DeviceConfig.MAX_REPORT_INTERVAL_MS) {
            add(
                FieldError(
                    "reportIntervalMs",
                    "Must be ${DeviceConfig.MIN_REPORT_INTERVAL_MS}–${DeviceConfig.MAX_REPORT_INTERVAL_MS} ms",
                ),
            )
        }
    }
}

object WifiValidator {
    fun validate(w: WifiCredentials): List<FieldError> = buildList {
        val ssidBytes = w.ssid.toByteArray(Charsets.UTF_8).size
        if (ssidBytes !in 1..32) add(FieldError("ssid", "SSID must be 1–32 bytes"))
        val passLen = w.passphrase.toByteArray(Charsets.UTF_8).size
        when (w.security) {
            WifiSecurity.OPEN ->
                if (passLen != 0) add(FieldError("passphrase", "Open networks have no passphrase"))
            WifiSecurity.WPA2_PSK, WifiSecurity.WPA3_SAE ->
                if (passLen !in 8..63) add(FieldError("passphrase", "Passphrase must be 8–63 characters"))
        }
    }
}
