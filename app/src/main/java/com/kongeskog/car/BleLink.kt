package com.kongeskog.car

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
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.tesla.generated.carserver.server.CarServer
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import com.tesla.generated.vcsec.Vcsec
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * One Bluetooth connection to the car, open for as long as a command takes. Nothing here runs unless a
 * button on the Bluetooth page was tapped: there is no scanning or connection in the background.
 *
 * EXPERIMENTAL. This follows Tesla's published protocol and its Go client, and the parts that can be tested
 * without a car are. The radio side has not been proven against one.
 */
@SuppressLint("MissingPermission") // every entry point goes through Bluetooth.granted first
internal class BleLink(
    private val context: Context, private val vin: String, private val scanMs: Long = SCAN_MS,
    /** The car, when something has just heard it, so it need not be looked for again. */
    private val known: BluetoothDevice? = null,
) {
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)

    /** What the car says that is not an answer to a request of the app's. Closed when the connection goes. */
    val unprompted = Channel<ByteArray>(Channel.UNLIMITED)
    private val frames = BleFrames()
    private val ready = CompletableDeferred<Unit>()
    @Volatile private var wrote: CompletableDeferred<Boolean>? = null
    @Volatile private var discovering = false
    private var gatt: BluetoothGatt? = null
    private var toCar: BluetoothGattCharacteristic? = null
    private var block = 20
    private val wake = context.getSystemService(android.os.PowerManager::class.java)
        ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "car:ble")
        ?.apply { setReferenceCounted(false) }
    private val pendingUnprompted = AtomicInteger(0)

    internal fun letSleep() {
        if (wake?.isHeld == true) runCatching { wake?.release() }
    }

    /** Releases the unprompted-frame wakelock only once every queued unprompted frame has been handled. */
    internal fun finishUnprompted() {
        if (pendingUnprompted.decrementAndGet() <= 0) {
            pendingUnprompted.set(0)
            letSleep()
        }
    }

    /** True from the moment the car can be talked to until the connection goes. */
    @Volatile var alive = false
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                // A larger MTU means fewer writes per message. The car decides what it grants.
                if (!g.requestMtu(517)) g.discoverServices()
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                alive = false
                ready.completeExceptionally(Unsteady("The car dropped the Bluetooth connection"))
                wrote?.complete(false)
                incoming.close()
                unprompted.close()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            block = (if (status == BluetoothGatt.GATT_SUCCESS) mtu.coerceAtMost(BleFrames.LARGEST) else 23) - 3
            // The size can be renegotiated later; the services are only looked up once.
            if (!discovering) {
                discovering = true
                if (!g.discoverServices()) ready.completeExceptionally(Unsteady("Could not connect to the car"))
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.completeExceptionally(Unsteady("Could not connect to the car"))
                return
            }
            val service = g.getService(SERVICE)
            val from = service?.getCharacteristic(FROM_CAR)
            toCar = service?.getCharacteristic(TO_CAR)
            val switch = from?.getDescriptor(CLIENT_CONFIG)
            if (toCar == null || from == null || switch == null) {
                ready.completeExceptionally(CarError("That Bluetooth device is not the car"))
                return
            }
            // The car sends its answers as indications, which have to be switched on.
            g.setCharacteristicNotification(from, true)
            switch.value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            if (!g.writeDescriptor(switch)) ready.completeExceptionally(CarError("Could not listen to the car"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                alive = true
                ready.complete(Unit)
            }
            else ready.completeExceptionally(CarError("Could not listen to the car"))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            wrote?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("the form of this callback that exists on Android 12")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { piece ->
                val ready = frames.take(piece)
                if (ready.isEmpty()) {
                    // Multi-chunk indication still arriving: keep the CPU awake briefly until the rest lands.
                    runCatching { wake?.acquire(2_000) }
                    return
                }
                var woke = false
                ready.forEach { frame ->
                    if (isAnswer(frame)) {
                        incoming.trySend(frame)
                    } else {
                        // Hold a brief wakelock while the CPU wakes to answer a handle pull.
                        runCatching { wake?.acquire(10_000) }
                        woke = true
                        if (unprompted.trySend(frame).isSuccess) pendingUnprompted.incrementAndGet()
                    }
                }
                if (!woke && pendingUnprompted.get() == 0) letSleep()
            }
        }
    }

    private var full = false
    private var scanFailed = false

    /** Looks for the car by the name it advertises. Null if it is not heard within [scanMs]. */
    private suspend fun find(adapter: BluetoothAdapter): BluetoothDevice? {
        val name = bleName(vin)
        val scanner = adapter.bluetoothLeScanner ?: return null
        var listener: ScanCallback? = null
        return try {
            withTimeoutOrNull(scanMs) {
                suspendCancellableCoroutine { found ->
                    val callback = object : ScanCallback() {
                        override fun onScanResult(type: Int, result: ScanResult) {
                            if ((result.scanRecord?.deviceName ?: result.device.name) == name && found.isActive) {
                                runCatching { scanner.stopScan(this) }
                                // The car takes three connections at most, keys and phones together, and says so.
                                full = !result.isConnectable
                                found.resume(result.device)
                            }
                        }

                        override fun onScanFailed(errorCode: Int) {
                            // Mostly Android refusing a fifth scan within half a minute.
                            scanFailed = true
                            if (found.isActive) found.resume(null)
                        }
                    }
                    listener = callback
                    found.invokeOnCancellation { runCatching { scanner.stopScan(callback) } }
                    scanner.startScan(
                        listOf(ScanFilter.Builder().setDeviceName(name).build()),
                        ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                        callback,
                    )
                }
            }
        } finally {
            listener?.let { runCatching { scanner.stopScan(it) } }
        }
    }

    /** Whether the car can be heard from here, without connecting to it. Null if the phone could not tell. */
    suspend fun heard(): Boolean? {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
        if (!adapter.isEnabled) return false
        if (context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == false) return false
        val device = find(adapter)
        return if (device == null && scanFailed) null else device != null
    }

    suspend fun connect() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw CarError("This phone has no Bluetooth")
        if (!adapter.isEnabled) throw CarError("Bluetooth is off")
        // Android delivers no scan results at all while the phone's Location switch is off.
        if (context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == false) {
            throw CarError("Turn on Location so the phone can find the car")
        }
        val device = known ?: find(adapter)
            ?: throw CarError(if (scanFailed) "The phone would not scan. Wait a minute and try again." else "The car is not in Bluetooth range")
        if (full) throw CarError("The car has no free Bluetooth connection just now")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw Unsteady("Could not connect to the car")
        withTimeoutOrNull(CONNECT_MS) { ready.await() } ?: throw Unsteady("Could not connect to the car")
    }

    suspend fun send(message: ByteArray) {
        val g = gatt ?: throw CarError("Not connected to the car")
        val c = toCar ?: throw CarError("Not connected to the car")
        currentCoroutineContext().ensureActive()
        // Once the first chunk is on the wire, finish the rest of the frame so cancelling a caller
        // never leaves a half-sent message on a pinned phone-key connection.
        withContext(NonCancellable) {
            for (chunk in bleChunks(message, block)) {
                val done = CompletableDeferred<Boolean>().also { wrote = it }
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = chunk
                if (!g.writeCharacteristic(c) || withTimeoutOrNull(WRITE_MS) { done.await() } != true) {
                    throw CarError("Could not send to the car")
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    /** The next whole message from the car, or null if none comes in time. Throws if the connection has gone. */
    suspend fun receive(timeoutMs: Long): ByteArray? = withTimeoutOrNull(timeoutMs) {
        incoming.receiveCatching().getOrNull() ?: throw Dropped()
    }

    fun close() {
        alive = false
        pendingUnprompted.set(0)
        ready.completeExceptionally(Dropped())
        wrote?.complete(false)
        incoming.close()
        unprompted.close()
        val g = gatt
        gatt = null
        runCatching { g?.disconnect() }
        runCatching { g?.close() }
        letSleep()
    }

    private companion object {
        val SERVICE: UUID = UUID.fromString("00000211-b2d1-43f0-9b88-960cebf8b91e")
        val TO_CAR: UUID = UUID.fromString("00000212-b2d1-43f0-9b88-960cebf8b91e")
        val FROM_CAR: UUID = UUID.fromString("00000213-b2d1-43f0-9b88-960cebf8b91e")
        val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val SCAN_MS = 12_000L
        const val CONNECT_MS = 15_000L
        const val WRITE_MS = 5_000L
    }
}

/** A connection that failed in a way a second try often cures. */
internal class Unsteady(message: String) : Exception(message)

/** The car was never reached, so nothing was sent to it and another way of sending is safe to try. */
class NotReached(message: String) : Exception(message)

/** The connection went away while waiting for the car. */
internal class Dropped : Exception("The Bluetooth connection dropped")
