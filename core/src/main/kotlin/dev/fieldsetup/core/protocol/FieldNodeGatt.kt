package dev.fieldsetup.core.protocol

import java.util.UUID

/**
 * GATT layout of a "Field Node": a mock EV charger / home battery used by this demo.
 * The same table is implemented by the ESP32 firmware in `firmware/` and documented in `docs/gatt-spec.md`.
 */
object FieldNodeGatt {
    const val PROTOCOL_VERSION = 1

    /** Advertised name prefix, e.g. "FN-1A2B". */
    const val NAME_PREFIX = "FN-"

    private const val BASE = "-10c6-4b96-84a6-cfcf3cde2279"
    private fun custom(short: String) = UUID.fromString("bf7d$short$BASE")

    val SERVICE: UUID = custom("0001")
    val STATUS: UUID = custom("0002")
    val CONFIG: UUID = custom("0003")
    val WIFI_PROVISION: UUID = custom("0004")
    val WIFI_STATUS: UUID = custom("0005")
    val COMMAND: UUID = custom("0006")

    // Bluetooth SIG standard UUIDs
    val DEVICE_INFO_SERVICE: UUID = sig(0x180A)
    val MODEL_NUMBER: UUID = sig(0x2A24)
    val SERIAL_NUMBER: UUID = sig(0x2A25)
    val FIRMWARE_REVISION: UUID = sig(0x2A26)

    /** Client Characteristic Configuration Descriptor, written to enable notifications. */
    val CCCD: UUID = sig(0x2902)

    /** Status (16 B) fits the default ATT MTU of 23, but Wi-Fi provisioning payloads do not. */
    const val PREFERRED_MTU = 185

    private fun sig(short: Int): UUID =
        UUID.fromString(String.format("0000%04x-0000-1000-8000-00805f9b34fb", short))
}
