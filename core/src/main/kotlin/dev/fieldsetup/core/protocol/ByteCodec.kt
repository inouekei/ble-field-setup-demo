package dev.fieldsetup.core.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Thrown when bytes from the device don't match the documented format. */
class ProtocolException(message: String) : Exception(message)

internal fun ByteArray.leBuffer(): ByteBuffer = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

internal fun leBuffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

internal fun ByteBuffer.u8(): Int = get().toInt() and 0xFF
internal fun ByteBuffer.s8(): Int = get().toInt()
internal fun ByteBuffer.u16(): Int = short.toInt() and 0xFFFF
internal fun ByteBuffer.s16(): Int = short.toInt()
internal fun ByteBuffer.u32(): Long = int.toLong() and 0xFFFF_FFFFL

/** Hex dump used in the on-screen protocol log, e.g. "01 02 0A FF". */
fun ByteArray.toHex(): String = joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
