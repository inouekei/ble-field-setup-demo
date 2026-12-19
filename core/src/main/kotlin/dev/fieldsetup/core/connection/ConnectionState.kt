package dev.fieldsetup.core.connection

/** UI-facing connection lifecycle. Kept independent of Android types so it can be unit-tested. */
sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    /** Connected at link level; discovering services, negotiating MTU, enabling notifications. */
    data object Initializing : ConnectionState
    /** Waiting for the installer to type the 6-digit code shown on the device into Android's dialog. */
    data object Pairing : ConnectionState
    data class Ready(val mtu: Int) : ConnectionState
    /** Link dropped unexpectedly; the app is retrying on its own. */
    data class Reconnecting(val attempt: Int, val nextRetryMs: Long, val reason: String) : ConnectionState
    /** Gave up, or a non-recoverable error (e.g. Bluetooth turned off, protocol mismatch). */
    data class Failed(val reason: String, val recovery: Recovery = Recovery.NONE) : ConnectionState
}

/** What the installer can do about a [ConnectionState.Failed], so the UI can offer the right button. */
enum class Recovery {
    NONE,
    /** Forget the device in Android's Bluetooth settings (no public API lets an app remove a bond). */
    OPEN_BLUETOOTH_SETTINGS,
}

val ConnectionState.isConnected: Boolean get() = this is ConnectionState.Ready
