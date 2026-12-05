package app.remotetv.android.gadget

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID

/** Runtime permissions the gadget setup needs (Android 12+: "Nearby devices"). */
val BLE_PERMISSIONS = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)

fun hasBlePermissions(context: Context): Boolean = BLE_PERMISSIONS.all {
    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
}

private fun adapter(context: Context): BluetoothAdapter {
    val a = context.getSystemService(BluetoothManager::class.java)?.adapter
        ?: throw BleUnavailable("This phone has no Bluetooth LE.")
    if (!hasBlePermissions(context)) throw BleUnavailable("Allow \"Nearby devices\" for Remote TV to set up the gadget.")
    if (!a.isEnabled) throw BleUnavailable("Turn on Bluetooth to set up the gadget.")
    return a
}

/** Scans for gadgets advertising [GadgetBle.SERVICE] (only inside their setup window). */
class AndroidGadgetScanner(private val context: Context) : GadgetScanner {
    @SuppressLint("MissingPermission")   // checked in adapter()
    override fun scan(): Flow<FoundGadget> = callbackFlow {
        val scanner = adapter(context).bluetoothLeScanner ?: throw BleUnavailable("Turn on Bluetooth to set up the gadget.")
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull() ?: "RemoteTV gadget"
                trySend(FoundGadget(r.device.address, name, r.rssi))
            }
            override fun onScanFailed(errorCode: Int) {
                close(BleUnavailable("Bluetooth scan failed (code $errorCode). Turn Bluetooth off and on, then retry."))
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(GadgetBle.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, cb)
        awaitClose { runCatching { scanner.stopScan(cb) } }
    }
}

/**
 * [GadgetGatt] over [BluetoothGatt]. Android allows one GATT operation at a time, so every call
 * holds [ops] and waits for its callback. Bonding: the gadget asks for security as soon as the
 * link is up (LE Secure Connections, static passkey), so Android shows its PIN prompt; [connect]
 * waits until the bond exists before it touches the protected characteristics.
 */
@SuppressLint("MissingPermission")   // checked in adapter() before any call
class AndroidGadgetGatt(private val context: Context, private val address: String) : GadgetGatt {
    private val ops = Mutex()
    private var gatt: BluetoothGatt? = null
    private var pending: CompletableDeferred<ByteArray>? = null
    private val linkUp = CompletableDeferred<Unit>()
    private val bond = MutableStateFlow(BluetoothDevice.BOND_NONE)
    private var chars: Map<UUID, BluetoothGattCharacteristic> = emptyMap()
    private val _events = MutableSharedFlow<GattEvent>(extraBufferCapacity = 64)
    private var receiver: BroadcastReceiver? = null
    @Volatile private var closed = false

    override val events: Flow<GattEvent> = _events
    override val characteristics: Set<UUID> get() = chars.keys

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> linkUp.complete(Unit)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    val e = GattException("disconnected (status $status)", status)
                    linkUp.completeExceptionally(e)
                    pending?.completeExceptionally(e)
                    if (!closed) _events.tryEmit(GattEvent.Disconnected("status $status"))
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = done(status, ByteArray(0))
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = done(status, ByteArray(0))
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = done(status, ByteArray(0))
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = done(status, ByteArray(0))

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) =
            done(status, value)

        @Deprecated("API < 33")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < 33) @Suppress("DEPRECATION") done(status, c.value ?: ByteArray(0))
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            _events.tryEmit(GattEvent.Notified(c.uuid, value))
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) @Suppress("DEPRECATION") _events.tryEmit(GattEvent.Notified(c.uuid, c.value ?: ByteArray(0)))
        }

        private fun done(status: Int, value: ByteArray) {
            val p = pending ?: return
            if (status == BluetoothGatt.GATT_SUCCESS) p.complete(value) else p.completeExceptionally(GattException("GATT status $status", status))
        }
    }

    override suspend fun connect() {
        val device = adapter(context).getRemoteDevice(address)
        watchBond(device)
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw GattException("could not start a Bluetooth connection")
        withTimeout(OP_MS) { linkUp.await() }
        ensureBonded(device)
        // Bigger MTU so `status` notifications (~80 bytes) are not cut at 20 bytes; failure is fine (reads fall back).
        runCatching { op { gatt!!.requestMtu(GadgetBle.MTU) } }
        op { gatt!!.discoverServices() }
        val service = gatt!!.getService(GadgetBle.SERVICE) ?: throw GattException("not a RemoteTV gadget")
        chars = service.characteristics.associateBy { it.uuid }
    }

    override suspend fun read(uuid: UUID): ByteArray = op { gatt!!.readCharacteristic(char(uuid)) }

    override suspend fun write(uuid: UUID, value: ByteArray) {
        op {
            val c = char(uuid)
            if (Build.VERSION.SDK_INT >= 33) {
                gatt!!.writeCharacteristic(c, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = value; gatt!!.writeCharacteristic(c) }
            }
        }
    }

    override suspend fun subscribe(uuid: UUID) {
        val c = char(uuid)
        if (!gatt!!.setCharacteristicNotification(c, true)) throw GattException("notifications refused")
        val d = c.getDescriptor(GadgetBle.CCCD) ?: throw GattException("no notification descriptor")
        val on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        op {
            if (Build.VERSION.SDK_INT >= 33) gatt!!.writeDescriptor(d, on) == BluetoothStatusCodes.SUCCESS
            else @Suppress("DEPRECATION") run { d.value = on; gatt!!.writeDescriptor(d) }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        pending?.completeExceptionally(GattException("closed"))
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
        gatt = null
        receiver?.let { runCatching { context.unregisterReceiver(it) } }
        receiver = null
    }

    private fun char(uuid: UUID) = chars[uuid] ?: throw GattException("characteristic $uuid missing")

    /** Starts one GATT operation and waits for its callback. */
    private suspend fun op(start: () -> Boolean): ByteArray = ops.withLock {
        if (closed) throw GattException("closed")
        val d = CompletableDeferred<ByteArray>()
        pending = d
        try {
            if (!start()) throw GattException("Bluetooth is busy")
            withTimeout(OP_MS) { d.await() }
        } catch (e: TimeoutCancellationException) {
            throw GattException("the gadget did not answer")
        } finally {
            pending = null
        }
    }

    private fun watchBond(device: BluetoothDevice) {
        bond.value = device.bondState
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val d = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                    else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                if (d?.address == address) bond.value = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
            }
        }
        ContextCompat.registerReceiver(context, r, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        receiver = r
    }

    /** The gadget starts pairing itself; if nothing has started shortly, ask for it. Waits for the owner's PIN. */
    private suspend fun ensureBonded(device: BluetoothDevice) {
        if (bond.value == BluetoothDevice.BOND_BONDED) return
        delay(BOND_START_GRACE_MS)
        if (bond.value == BluetoothDevice.BOND_NONE && !device.createBond()) throw GattException("pairing could not start", 137)
        var sawBonding = bond.value == BluetoothDevice.BOND_BONDING
        val end = bond.first { s ->
            if (s == BluetoothDevice.BOND_BONDING) sawBonding = true
            s == BluetoothDevice.BOND_BONDED || (sawBonding && s == BluetoothDevice.BOND_NONE)
        }
        if (end != BluetoothDevice.BOND_BONDED) throw GattException("pairing failed", 137)
    }

    private companion object {
        const val OP_MS = 15_000L
        const val BOND_START_GRACE_MS = 1_500L
    }
}
