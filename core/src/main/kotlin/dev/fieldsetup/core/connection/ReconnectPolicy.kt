package dev.fieldsetup.core.connection

import kotlin.math.min
import kotlin.random.Random

/**
 * Exponential backoff with jitter for automatic reconnection.
 *
 * Field conditions (metal enclosures, installers walking away from the unit, phone BT stacks
 * that return GATT error 133) make drops normal. Retrying immediately in a tight loop tends to
 * make Android's stack worse, so delays grow: 1 s, 2 s, 4 s, ... capped at [maxDelayMs].
 */
class ReconnectPolicy(
    private val initialDelayMs: Long = 1_000,
    private val maxDelayMs: Long = 15_000,
    private val multiplier: Double = 2.0,
    /** Fraction of the delay randomised, so many phones don't retry in lock-step. */
    private val jitter: Double = 0.2,
    val maxAttempts: Int = 8,
    private val random: Random = Random.Default,
) {
    init {
        require(initialDelayMs > 0) { "initialDelayMs must be > 0" }
        require(maxDelayMs >= initialDelayMs) { "maxDelayMs must be >= initialDelayMs" }
        require(multiplier >= 1.0) { "multiplier must be >= 1" }
        require(jitter in 0.0..1.0) { "jitter must be within 0..1" }
        require(maxAttempts > 0) { "maxAttempts must be > 0" }
    }

    /** @param attempt 1-based attempt number. @return delay in ms, or null when we should give up. */
    fun delayFor(attempt: Int): Long? {
        require(attempt >= 1) { "attempt is 1-based" }
        if (attempt > maxAttempts) return null
        var base = initialDelayMs.toDouble()
        repeat(attempt - 1) { base = min(base * multiplier, maxDelayMs.toDouble()) }
        val spread = base * jitter
        val jittered = base + random.nextDouble(-spread, spread.coerceAtLeast(Double.MIN_VALUE))
        return jittered.toLong().coerceIn(1, maxDelayMs)
    }
}
