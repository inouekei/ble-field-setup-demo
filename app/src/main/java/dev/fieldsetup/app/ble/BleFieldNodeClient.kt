package dev.fieldsetup.app.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import dev.fieldsetup.core.FieldNodeClient
import dev.fieldsetup.core.ProtocolEvent
import dev.fieldsetup.core.connection.ConnectionState
import dev.fieldsetup.core.connection.ReconnectPolicy
import dev.fieldsetup.core.connection.Recovery
import dev.fieldsetup.core.model.DeviceCommand
import dev.fieldsetup.core.model.DeviceConfig
import dev.fieldsetup.core.model.DeviceInfo
import dev.fieldsetup.core.model.DeviceStatus
import dev.fieldsetup.core.model.WifiCredentials
import dev.fieldsetup.core.model.WifiStatus
import dev.fieldsetup.core.protocol.FieldNodeCodec
import dev.fieldsetup.core.protocol.FieldNodeGatt
import dev.fieldsetup.core.protocol.ProtocolException
import dev.fieldsetup.core.protocol.toHex
import dev.fieldsetup.core.security.PairingErrors
import dev.fieldsetup.core.security.PairingProblem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Clock
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/** A GATT failure we can retry (link loss, status 133, timeout). [status] is set when the device answered. */
class GattException(message: String, val status: Int? = null) : Exception(message)

/** A failure retrying won't fix (Bluetooth off, wrong device, protocol mismatch, failed pairing). */
class FatalBleException(message: String, val recovery: Recovery = Recovery.NONE) : Exception(message) {
    constructor(problem: PairingProblem) : this(problem.message, problem.recovery)
}

/**
 * [FieldNodeClient] over Android's BluetoothGatt.
 *
 * Android's GATT API is callback-based and allows only ONE outstanding operation per connection:
 * issuing a second read/write before the first callback silently fails. This class turns it into
 * sequential suspend functions:
 *
 *  - every operation goes through [gattOp], serialized by a [Mutex] and bounded by a timeout;
 *  - the callback completes the single in-flight [CompletableDeferred];
 *  - a supervisor coroutine owns the connection and reconnects with [ReconnectPolicy]
 *    until [disconnect] is called.
 *
 * Security: the Field Node service needs an encrypted, authenticated (passkey) link. We pair
 * explicitly with createBond() right after service discovery and wait for the result before
 * touching any protected characteristic. See [ensureBonded].
 */
@SuppressLint("MissingPermission") // The UI only creates this client after BlePermissions.hasAll().
class BleFieldNodeClient(
    private val context: Context,
    private val address: String,
    private val scope: CoroutineScope,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val clock: Clock = Clock.systemUTC(),
) : FieldNodeClient {

    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _status = MutableStateFlow<DeviceStatus?>(null)
    override val status: StateFlow<DeviceStatus?> = _status.asStateFlow()

    private val _wifiStatus = MutableStateFlow<WifiStatus?>(null)
    override val wifiStatus: StateFlow<WifiStatus?> = _wifiStatus.asStateFlow()

    private val _events = MutableSharedFlow<ProtocolEvent>(replay = 50, extraBufferCapacity = 200)
    override val events = _events.asSharedFlow()

    private val opMutex = Mutex()

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var negotiatedMtu = DEFAULT_MTU
    private val pendingOp = AtomicReference<CompletableDeferred<Any?>?>(null)
    @Volatile private var connected: CompletableDeferred<Unit>? = null
    @Volatile private var linkLost: CompletableDeferred<String>? = null
    private var supervisor: Job? = null

    // ---- connection lifecycle --------------------------------------------------------------

    override suspend fun connect() {
        if (supervisor?.isActive == true) return
        supervisor = scope.launch { superviseLink() }
    }

    override suspend fun disconnect() {
        supervisor?.cancel()
        supervisor = null
        releaseGatt()
        _connectionState.value = ConnectionState.Disconnected
        log(ProtocolEvent.Kind.INFO, "Disconnected by user")
    }

    private suspend fun superviseLink() {
        var attempt = 0
        while (true) {
            val reason: String = try {
                connectAndInitialize()
                attempt = 0
                // Suspend here for as long as the link is healthy.
                linkLost!!.await()
            } catch (e: FatalBleException) {
                releaseGatt()
                log(ProtocolEvent.Kind.ERROR, e.message ?: "Fatal error")
                _connectionState.value = ConnectionState.Failed(e.message ?: "Fatal error", e.recovery)
                return
            } catch (e: TimeoutCancellationException) {
                "Timed out"
            } catch (e: GattException) {
                // "Insufficient authentication" won't go away by retrying: stop and tell the installer why.
                val problem = e.status?.let { PairingErrors.classifyGattFailure(it, phoneHasBond = isBonded()) }
                if (problem != null) {
                    releaseGatt()
                    log(ProtocolEvent.Kind.ERROR, "${e.message} → ${problem.message}")
                    _connectionState.value = ConnectionState.Failed(problem.message, problem.recovery)
                    return
                }
                e.message ?: "GATT error"
            } catch (e: ProtocolException) {
                // Firmware sent bytes we can't decode. Retrying will get the same bytes.
                releaseGatt()
                log(ProtocolEvent.Kind.ERROR, "Protocol error: ${e.message}")
                _connectionState.value = ConnectionState.Failed("Protocol error: ${e.message}")
                return
            }

            // Always close before reconnecting; reusing a BluetoothGatt after an error is a
            // frequent cause of the infamous status 133 on many phones.
            releaseGatt()
            log(ProtocolEvent.Kind.ERROR, "Link lost: $reason")
            attempt++
            val wait = reconnectPolicy.delayFor(attempt)
            if (wait == null) {
                // A device that has forgotten our bond often just drops the link when encryption fails,
                // with no clear status code. If we hold a bond, point at the likely fix.
                _connectionState.value = if (isBonded()) {
                    ConnectionState.Failed(
                        "Gave up after ${attempt - 1} attempts: $reason. If the device's pairings were reset, " +
                            "forget it in Bluetooth settings and connect again.",
                        Recovery.OPEN_BLUETOOTH_SETTINGS,
                    )
                } else {
                    ConnectionState.Failed("Gave up after ${attempt - 1} attempts: $reason")
                }
                return
            }
            _connectionState.value = ConnectionState.Reconnecting(attempt, wait, reason)
            delay(wait)
        }
    }

    private suspend fun connectAndInitialize() {
        val adapter = adapter ?: throw FatalBleException("This device has no Bluetooth")
        if (!adapter.isEnabled) throw FatalBleException("Bluetooth is turned off")

        _connectionState.value = ConnectionState.Connecting
        log(ProtocolEvent.Kind.INFO, "Connecting to $address")
        val connectedSignal = CompletableDeferred<Unit>().also { connected = it }
        linkLost = CompletableDeferred()
        negotiatedMtu = DEFAULT_MTU

        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        // autoConnect=false: fail fast while the installer is standing next to the unit.
        // TRANSPORT_LE: avoid dual-mode phones trying BR/EDR first.
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw GattException("connectGatt returned null")
        withTimeout(CONNECT_TIMEOUT_MS) { connectedSignal.await() }

        _connectionState.value = ConnectionState.Initializing
        gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

        gattOp<Unit>("discoverServices", timeoutMs = 10_000) { it.discoverServices() }
        val service = gatt?.getService(FieldNodeGatt.SERVICE)
            ?: throw FatalBleException("Field Node service not found. Is this the right device?")
        log(ProtocolEvent.Kind.INFO, "Services discovered (${service.characteristics.size} characteristics)")

        // Larger MTU so Wi-Fi provisioning fits one packet. Not all phones grant it: carry on with 23.
        negotiatedMtu = runCatching {
            gattOp<Int>("requestMtu") { it.requestMtu(FieldNodeGatt.PREFERRED_MTU) }
        }.getOrElse {
            log(ProtocolEvent.Kind.INFO, "MTU request failed, using default $DEFAULT_MTU")
            DEFAULT_MTU
        }
        log(ProtocolEvent.Kind.INFO, "MTU $negotiatedMtu")

        // Everything above used only unprotected attributes. Pair before touching the rest.
        ensureBonded(device)
        _connectionState.value = ConnectionState.Initializing

        enableNotifications(FieldNodeGatt.STATUS)
        enableNotifications(FieldNodeGatt.WIFI_STATUS)
        _wifiStatus.value = FieldNodeCodec.decodeWifiStatus(read("WifiStatus", FieldNodeGatt.WIFI_STATUS))
        _status.value = FieldNodeCodec.decodeStatus(read("Status", FieldNodeGatt.STATUS))

        _connectionState.value = ConnectionState.Ready(negotiatedMtu)
    }

    private fun isBonded(): Boolean =
        adapter?.getRemoteDevice(address)?.bondState == BluetoothDevice.BOND_BONDED

    /**
     * Makes sure the phone and the device share a bond (long-term key), creating one if needed.
     *
     * Why explicitly: if we simply read a protected characteristic, Android starts pairing by itself,
     * but the read that triggered it may fail or hang depending on the phone, and any GATT call made
     * while bonding is in progress can be dropped. Pairing first, then waiting for the result, is
     * predictable on every Android version.
     *
     * Android shows its own passkey dialog; the app never sees the code.
     */
    private suspend fun ensureBonded(device: BluetoothDevice) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            // Android re-encrypts with the stored key automatically on the first protected access.
            log(ProtocolEvent.Kind.INFO, "Already paired with this device")
            return
        }
        _connectionState.value = ConnectionState.Pairing
        log(ProtocolEvent.Kind.INFO, "Not paired yet: requesting pairing (enter the code shown on the device)")

        val result = CompletableDeferred<Int>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val d = IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                if (d?.address != address) return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                val previous = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                when {
                    state == BluetoothDevice.BOND_BONDED -> result.complete(state)
                    // BONDING → NONE: wrong code, dialog cancelled, or the device refused (not in pairing mode).
                    state == BluetoothDevice.BOND_NONE && previous == BluetoothDevice.BOND_BONDING -> result.complete(state)
                }
            }
        }
        // Since Android 13 the Bluetooth stack runs as its own app (a Mainline module), not as part of the
        // system server, so a RECEIVER_NOT_EXPORTED receiver may never get this broadcast (seen on a Pixel:
        // the dialog finished but the app sat in "Pairing"). ACTION_BOND_STATE_CHANGED is a protected
        // broadcast that other apps can't send, so exporting the receiver is safe.
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        try {
            when (device.bondState) {
                BluetoothDevice.BOND_BONDED -> return // finished between the check above and registering
                BluetoothDevice.BOND_BONDING -> Unit // Android already started it; just wait
                else -> if (!device.createBond()) throw GattException("createBond was rejected by the Bluetooth stack")
            }
            // The broadcast is the fast path. Polling bondState as well covers phones where the broadcast
            // doesn't reach us, and devices with a private address that the broadcast reports under a
            // different (identity) address than the one we filter on.
            val outcome = withTimeoutOrNull(PAIRING_TIMEOUT_MS) {
                var sawBonding = false
                while (!result.isCompleted) {
                    when (device.bondState) {
                        BluetoothDevice.BOND_BONDED -> result.complete(BluetoothDevice.BOND_BONDED)
                        BluetoothDevice.BOND_BONDING -> sawBonding = true
                        BluetoothDevice.BOND_NONE -> if (sawBonding) result.complete(BluetoothDevice.BOND_NONE)
                    }
                    if (!result.isCompleted) delay(BOND_POLL_MS)
                }
                result.await()
            }
            when (outcome) {
                BluetoothDevice.BOND_BONDED -> log(ProtocolEvent.Kind.INFO, "Paired: link is encrypted and authenticated")
                null -> throw FatalBleException(PairingProblem.PairingTimedOut)
                else -> throw FatalBleException(PairingProblem.PairingFailed)
            }
        } finally {
            context.unregisterReceiver(receiver)
        }
    }

    private fun releaseGatt() {
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        pendingOp.getAndSet(null)?.completeExceptionally(GattException("Connection closed"))
    }

    // ---- public operations -----------------------------------------------------------------

    override suspend fun readDeviceInfo(): DeviceInfo = DeviceInfo(
        model = read("Model", FieldNodeGatt.MODEL_NUMBER, FieldNodeGatt.DEVICE_INFO_SERVICE).decodeToString(),
        firmwareVersion = read("Firmware", FieldNodeGatt.FIRMWARE_REVISION, FieldNodeGatt.DEVICE_INFO_SERVICE)
            .decodeToString(),
        serialNumber = read("Serial", FieldNodeGatt.SERIAL_NUMBER, FieldNodeGatt.DEVICE_INFO_SERVICE)
            .decodeToString(),
    )

    override suspend fun readConfig(): DeviceConfig =
        FieldNodeCodec.decodeConfig(read("Config", FieldNodeGatt.CONFIG))

    override suspend fun writeConfig(config: DeviceConfig) =
        write("Config", FieldNodeGatt.CONFIG, FieldNodeCodec.encodeConfig(config))

    override suspend fun provisionWifi(credentials: WifiCredentials) =
        write(
            "WifiProvision",
            FieldNodeGatt.WIFI_PROVISION,
            FieldNodeCodec.encodeWifiCredentials(credentials),
            redactedLog = "ssid=${credentials.ssid}",
        )

    override suspend fun sendCommand(command: DeviceCommand) =
        write("Command", FieldNodeGatt.COMMAND, FieldNodeCodec.encodeCommand(command))

    // ---- GATT primitives -------------------------------------------------------------------

    private fun characteristic(uuid: UUID, service: UUID = FieldNodeGatt.SERVICE): BluetoothGattCharacteristic =
        gatt?.getService(service)?.getCharacteristic(uuid)
            ?: throw GattException("Characteristic $uuid not available")

    private suspend fun read(name: String, uuid: UUID, service: UUID = FieldNodeGatt.SERVICE): ByteArray {
        val bytes = gattOp<ByteArray>("read $name") { it.readCharacteristic(characteristic(uuid, service)) }
        log(ProtocolEvent.Kind.RX, "$name ⇐ ${bytes.toHex()}")
        return bytes
    }

    /**
     * Write-with-response, so we learn whether the device accepted the value.
     * Payloads larger than MTU-3 are sent by Android as a "long write" (Prepare/Execute Write).
     */
    @Suppress("DEPRECATION") // pre-API-33 branch
    private suspend fun write(name: String, uuid: UUID, value: ByteArray, redactedLog: String? = null) {
        log(ProtocolEvent.Kind.TX, "$name ⇒ ${redactedLog ?: value.toHex()}")
        gattOp<Unit>("write $name") { g ->
            val c = characteristic(uuid)
            val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = type
                c.value = value
                g.writeCharacteristic(c)
            }
        }
    }

    @Suppress("DEPRECATION") // pre-API-33 branch
    private suspend fun enableNotifications(uuid: UUID) {
        val c = characteristic(uuid)
        // Step 1: tell the local stack to forward notifications to us...
        if (gatt?.setCharacteristicNotification(c, true) != true) {
            throw GattException("setCharacteristicNotification failed for $uuid")
        }
        // Step 2: ...and tell the device to send them, by writing its CCCD.
        val cccd = c.getDescriptor(FieldNodeGatt.CCCD) ?: throw GattException("No CCCD on $uuid")
        val enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        gattOp<Unit>("enable notifications") { g ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(cccd, enable) == BluetoothStatusCodes.SUCCESS
            } else {
                cccd.value = enable
                g.writeDescriptor(cccd)
            }
        }
    }

    /**
     * Runs exactly one GATT operation at a time. [start] issues the call and returns whether
     * Android accepted it; the matching callback completes [pendingOp].
     */
    @Suppress("UNCHECKED_CAST")
    private suspend fun <T> gattOp(
        name: String,
        timeoutMs: Long = OP_TIMEOUT_MS,
        start: (BluetoothGatt) -> Boolean,
    ): T = opMutex.withLock {
        val g = gatt ?: throw GattException("Not connected")
        val deferred = CompletableDeferred<Any?>()
        pendingOp.set(deferred)
        try {
            if (!start(g)) throw GattException("$name was rejected by the Bluetooth stack")
            withTimeout(timeoutMs) { deferred.await() } as T
        } catch (e: TimeoutCancellationException) {
            // Most often the link died without a disconnect callback. Treat as link loss.
            linkLost?.complete("$name timed out")
            throw GattException("$name timed out")
        } finally {
            pendingOp.compareAndSet(deferred, null)
        }
    }

    private fun completeOp(status: Int, value: Any?) {
        val op = pendingOp.get() ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            op.complete(value)
        } else {
            op.completeExceptionally(GattException("GATT error ${describeStatus(status)}", status))
        }
    }

    private fun onNotification(uuid: UUID, value: ByteArray) {
        try {
            when (uuid) {
                FieldNodeGatt.STATUS -> _status.value = FieldNodeCodec.decodeStatus(value)
                FieldNodeGatt.WIFI_STATUS -> {
                    log(ProtocolEvent.Kind.RX, "WifiStatus ⇐ ${value.toHex()}")
                    _wifiStatus.value = FieldNodeCodec.decodeWifiStatus(value)
                }
            }
        } catch (e: ProtocolException) {
            log(ProtocolEvent.Kind.ERROR, "Bad notification: ${e.message}")
        }
    }

    // ---- callback (runs on a Binder thread) ------------------------------------------------

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g != gatt) return // late callback from a GATT we already closed
            when {
                status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED ->
                    connected?.complete(Unit)

                else -> {
                    val reason = "Disconnected (${describeStatus(status)})"
                    connected?.completeExceptionally(GattException(reason))
                    linkLost?.complete(reason)
                    pendingOp.get()?.completeExceptionally(GattException(reason))
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = completeOp(status, Unit)

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = completeOp(status, mtu)

        // API 33+
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) = completeOp(status, value)

        // API 26–32
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            completeOp(status, c.value?.copyOf() ?: ByteArray(0))

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            completeOp(status, Unit)

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            completeOp(status, Unit)

        // API 33+
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            onNotification(c.uuid, value)

        // API 26–32. Copy immediately: the stack may reuse the array for the next notification.
        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) =
            onNotification(c.uuid, c.value?.copyOf() ?: ByteArray(0))
    }

    private fun log(kind: ProtocolEvent.Kind, message: String) {
        _events.tryEmit(ProtocolEvent(clock.instant(), kind, message))
    }

    private companion object {
        const val DEFAULT_MTU = 23
        const val CONNECT_TIMEOUT_MS = 15_000L
        const val OP_TIMEOUT_MS = 5_000L
        /** Matches how long the firmware keeps the code on its display. */
        const val PAIRING_TIMEOUT_MS = 60_000L
        const val BOND_POLL_MS = 500L

        fun describeStatus(status: Int): String = when (status) {
            BluetoothGatt.GATT_SUCCESS -> "success"
            8 -> "8: supervision timeout, device out of range"
            19 -> "19: device closed the connection"
            22 -> "22: phone closed the connection"
            62 -> "62: connection failed to establish"
            133 -> "133: GATT_ERROR, generic Android stack failure"
            BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION -> "5: insufficient authentication"
            BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION -> "15: insufficient encryption"
            PairingErrors.AUTH_FAIL -> "137: authentication failed (stored key rejected)"
            BluetoothGatt.GATT_WRITE_NOT_PERMITTED -> "3: write not permitted"
            BluetoothGatt.GATT_INVALID_ATTRIBUTE_LENGTH -> "13: invalid length"
            0x80 -> "128: rejected by device (value out of range)"
            else -> "$status"
        }
    }
}
