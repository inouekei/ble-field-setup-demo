package dev.fieldsetup.core.connection

/**
 * Counts notifications that never arrived, using the 16-bit sequence number in each Status packet.
 * BLE notifications are unacknowledged, so on a weak link they can silently disappear;
 * surfacing the loss rate helps an installer decide whether the phone is too far away.
 */
class SequenceTracker {
    private var last: Int? = null

    var received: Long = 0
        private set
    var missed: Long = 0
        private set

    /** Fraction of packets lost since [reset], 0.0–1.0. */
    val lossRate: Double
        get() = if (received + missed == 0L) 0.0 else missed.toDouble() / (received + missed)

    fun onPacket(sequence: Int) {
        val seq = sequence and 0xFFFF
        val prev = last
        if (prev != null) {
            val gap = (seq - prev - 1) and 0xFFFF // handles 0xFFFF -> 0x0000 wrap-around
            // A huge "gap" means the device rebooted (counter reset), not 60k lost packets.
            if (gap in 1 until 1_000) missed += gap
        }
        last = seq
        received++
    }

    /** Call after a reconnect: the gap across a disconnection is not packet loss. */
    fun reset() {
        last = null
        received = 0
        missed = 0
    }
}
