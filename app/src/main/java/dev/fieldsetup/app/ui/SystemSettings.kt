package dev.fieldsetup.app.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Opens Android's Bluetooth settings, where the user can "Forget" a paired device.
 * Apps have no public API to delete a bond (BluetoothDevice.removeBond is hidden), so this is
 * the supported way to recover from a stale pairing.
 */
fun openBluetoothSettings(context: Context) {
    runCatching {
        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
