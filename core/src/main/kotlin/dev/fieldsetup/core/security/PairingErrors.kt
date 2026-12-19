package dev.fieldsetup.core.security

import dev.fieldsetup.core.connection.Recovery

/**
 * Turns low-level pairing and GATT security failures into what the installer should do next.
 *
 * Pure Kotlin so the decisions are unit-tested; the Android client only reports facts
 * (bond state, GATT status codes) and shows the resulting [PairingProblem].
 */
object PairingErrors {

    // ATT error codes (Bluetooth Core spec Vol 3 Part F 3.4.1.1) as Android reports them in GATT callbacks.
    const val INSUFFICIENT_AUTHENTICATION = 0x05
    const val INSUFFICIENT_ENCRYPTION = 0x0F
    /** Android's GATT_AUTH_FAIL: encryption could not be started with the stored key. */
    const val AUTH_FAIL = 0x89

    /** True if [gattStatus] means "this link is not secure enough for that attribute". */
    fun isSecurityStatus(gattStatus: Int): Boolean =
        gattStatus == INSUFFICIENT_AUTHENTICATION || gattStatus == INSUFFICIENT_ENCRYPTION || gattStatus == AUTH_FAIL

    /**
     * A GATT operation failed with [gattStatus].
     * Returns a problem to show, or null if this is not a security failure (retry as usual).
     */
    fun classifyGattFailure(gattStatus: Int, phoneHasBond: Boolean): PairingProblem? = when {
        !isSecurityStatus(gattStatus) -> null
        // The phone thinks it is paired, but the device rejects its key: the device's pairings were reset.
        phoneHasBond -> PairingProblem.StaleBond
        // Not paired and still refused: the app should have paired first. Treat as a failed pairing.
        else -> PairingProblem.PairingFailed
    }
}

sealed class PairingProblem(val message: String, val recovery: Recovery = Recovery.NONE) {
    /** Wrong code, cancelled dialog, or the device was not in pairing mode. Android can't tell these apart. */
    data object PairingFailed : PairingProblem(
        "Pairing failed. Press the BOOT button on the device (its LED blinks slowly), " +
            "then connect again and type the 6-digit code it shows.",
    )

    data object PairingTimedOut : PairingProblem(
        "No pairing code was entered in time. Connect again when you can see the code on the device.",
    )

    /** The phone keeps a bond the device has forgotten. Only the user can delete it, in system settings. */
    data object StaleBond : PairingProblem(
        "This phone has an old pairing that the device no longer accepts (its pairings were reset). " +
            "Forget the device in Bluetooth settings, then connect again.",
        Recovery.OPEN_BLUETOOTH_SETTINGS,
    )
}
