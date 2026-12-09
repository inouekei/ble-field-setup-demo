package dev.fieldsetup.core

import dev.fieldsetup.core.connection.ReconnectPolicy
import dev.fieldsetup.core.connection.SequenceTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class ConnectionLogicTest {

    @Test
    fun `backoff doubles and is capped`() {
        val policy = ReconnectPolicy(initialDelayMs = 1_000, maxDelayMs = 8_000, jitter = 0.0, maxAttempts = 6)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L, 8_000L), (1..6).map { policy.delayFor(it) })
        assertNull(policy.delayFor(7))
    }

    @Test
    fun `jitter stays within bounds`() {
        val policy = ReconnectPolicy(initialDelayMs = 1_000, jitter = 0.2, random = Random(1))
        repeat(100) { assertTrue(policy.delayFor(1)!! in 800L..1_200L) }
    }

    @Test
    fun `sequence tracker counts gaps across wrap-around`() {
        val t = SequenceTracker()
        listOf(0xFFFD, 0xFFFE, 0x0001, 0x0002).forEach(t::onPacket) // 0xFFFF and 0x0000 lost
        assertEquals(4, t.received)
        assertEquals(2, t.missed)
        assertEquals(2.0 / 6, t.lossRate, 1e-9)
    }

    @Test
    fun `device reboot is not counted as loss`() {
        val t = SequenceTracker()
        listOf(5000, 5001, 0, 1).forEach(t::onPacket)
        assertEquals(0, t.missed)
    }
}
