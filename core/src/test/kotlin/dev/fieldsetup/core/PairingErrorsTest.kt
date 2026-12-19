package dev.fieldsetup.core

import dev.fieldsetup.core.connection.Recovery
import dev.fieldsetup.core.security.PairingErrors
import dev.fieldsetup.core.security.PairingProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairingErrorsTest {

    @Test
    fun `ordinary GATT errors are not pairing problems`() {
        listOf(0, 3, 13, 133, 0x80).forEach {
            assertNull(PairingErrors.classifyGattFailure(it, phoneHasBond = true))
        }
    }

    @Test
    fun `security error with a bond on the phone means the device forgot us`() {
        listOf(0x05, 0x0F, 0x89).forEach {
            assertEquals(PairingProblem.StaleBond, PairingErrors.classifyGattFailure(it, phoneHasBond = true))
        }
        assertEquals(Recovery.OPEN_BLUETOOTH_SETTINGS, PairingProblem.StaleBond.recovery)
    }

    @Test
    fun `security error without a bond is a failed pairing`() {
        assertEquals(PairingProblem.PairingFailed, PairingErrors.classifyGattFailure(0x05, phoneHasBond = false))
    }
}
