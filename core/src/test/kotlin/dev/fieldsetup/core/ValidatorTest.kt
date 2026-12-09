package dev.fieldsetup.core

import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiSecurity
import dev.fieldsetup.core.protocol.ConfigValidator
import dev.fieldsetup.core.protocol.WifiValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ValidatorTest {
    @Test
    fun `default config is valid`() = assertTrue(ConfigValidator.validate(DeviceConfig.DEFAULT).isEmpty())

    @Test
    fun `each bad field is reported against its own input`() {
        val errors = ConfigValidator.validate(
            DeviceConfig.DEFAULT.copy(maxPowerWatts = 30_000, reportIntervalMs = 50),
        )
        assertEquals(setOf("maxPowerWatts", "reportIntervalMs"), errors.map { it.field }.toSet())
    }

    @Test
    fun `soc window must be ordered`() {
        val errors = ConfigValidator.validate(DeviceConfig.DEFAULT.copy(socMinPercent = 50, socMaxPercent = 50))
        assertEquals(listOf("socMaxPercent"), errors.map { it.field })
    }

    @Test
    fun `wpa passphrase length follows the 802_11 rule`() {
        fun errs(pass: String) = WifiValidator.validate(WifiCredentials("site", pass, WifiSecurity.WPA2_PSK))
        assertEquals(1, errs("short").size)
        assertTrue(errs("12345678").isEmpty())
        assertEquals(1, errs("x".repeat(64)).size)
    }

    @Test
    fun `ssid limit is 32 bytes not 32 characters`() {
        // 11 Japanese characters = 33 UTF-8 bytes
        val errors = WifiValidator.validate(WifiCredentials("あ".repeat(11), "", WifiSecurity.OPEN))
        assertEquals(listOf("ssid"), errors.map { it.field })
    }
}
