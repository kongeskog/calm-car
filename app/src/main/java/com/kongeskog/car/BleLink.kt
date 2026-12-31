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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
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
    private val context: Context,
    private val vin: String,
    private val scanMs: Long = SCAN_MS,
    /** The car, when something has just heard it, so it need not be looked for again. */
    private val known: BluetoothDevice? = null,
    private val connectMs: Long = CONNECT_MS,
) {
    /** What the car says that is not an answer to a request of the app's. Closed when the connection goes. */
    val unprompted = Channel<ByteArray>(Channel.UNLIMITED)
    private val frames = BleFrames()
    private val ready = CompletableDeferred<Unit>()
    private val mtuPending = CompletableDeferred<Unit>()
    @Volatile private var wrote: CompletableDeferred<Boolean>? = null
    private val discovering = AtomicBoolean(false)
    private var gatt: BluetoothGatt? = null
    private var toCar: BluetoothGattCharacteristic? = null
    private var block = 20
    private val sendGate = Mutex()
    private val mailboxLock = Any()
    private val mailboxes = HashMap<String, Channel<RoutableMessage>>()
    private var closed = false
    private val wake = context.getSystemService(android.os.PowerManager::class.java)
        ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "car:ble")
        ?.apply { setReferenceCounted(false) }
    @Volatile private var connecting = false
    @Volatile private var graceUntil = 0L
    private val activeOps = AtomicInteger(0)
    private val pendingUnprompted = AtomicInteger(0)

    private fun keepAwake(ms: Long) {
        runCatching { wake?.acquire(ms) }
    }

    private fun forceSleep() {
        if (wake?.isHeld == true) runCatching { wake?.release() }
    }

    internal fun letSleep() {
        if (!connecting && activeOps.get() <= 0 && pendingUnprompted.get() <= 0 &&
            android.os.SystemClock.elapsedRealtime() >= graceUntil
        ) {
            forceSleep()
        }
    }

    internal fun beginOp(timeoutMs: Long) {
        activeOps.incrementAndGet()
        keepAwake((timeoutMs + 2_000L).coerceAtMost(20_000L))
    }

    internal fun endOp() {
        if (activeOps.decrementAndGet() < 0) activeOps.set(0)
        letSleep()
    }

    /** Releases the unprompted-frame wakelock only once every queued unprompted frame has been handled. */
    internal fun finishUnprompted() {
        if (pendingUnprompted.decrementAndGet() <= 0) {
            pendingUnprompted.set(0)
            graceUntil = 0L
            letSleep()
        }
    }

    /** Registers a dedicated reply channel keyed by [address] so VCSEC and Infotainment replies never interfere. */
    internal fun openMailbox(address: ByteArray): Channel<RoutableMessage> {
        val key = address.hexString()
        val ch = Channel<RoutableMessage>(Channel.UNLIMITED)
        synchronized(mailboxLock) {
            if (closed || !alive) {
                ch.close()
            } else {
                mailboxes[key] = ch
            }
        }
        return ch
    }

    internal fun closeMailbox(address: ByteArray, ch: Channel<RoutableMessage>) {
        val key = address.hexString()
        synchronized(mailboxLock) {
            if (mailboxes[key] === ch) mailboxes.remove(key)
        }
        ch.close()
    }

    private fun closeAllMailboxes() {
        val all = synchronized(mailboxLock) {
            closed = true
            val copy = mailboxes.values.toList()
            mailboxes.clear()
            copy
        }
        all.forEach { it.close() }
    }

    /** True from the moment the car can be talked to until the connection goes. */
    @Volatile var alive = false
        private set

    /**
     * Switches BLE connection interval between high priority (11.25–15ms, 0 slave latency — fast GATT setup
     * and real-time VCSEC RSSI tracking while walking up to a locked car) and balanced (normal power once unlocked).
     */
    internal fun setHighPriority(high: Boolean) {
        val g = gatt ?: return
        if (!alive) return
        runCatching {
            g.requestConnectionPriority(
                if (high) BluetoothGatt.CONNECTION_PRIORITY_HIGH
                else BluetoothGatt.CONNECTION_PRIORITY_BALANCED,
            )
        }
    }

    private fun startDiscovery(g: BluetoothGatt) {
        if (!discovering.compareAndSet(false, true)) return
        if (!g.discoverServices()) ready.completeExceptionally(Unsteady("Could not connect to the car"))
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED) {
                // Request a fast connection interval right away so GATT discovery, auth, and walk-up RSSI
                // filtering do not lag behind a slow default/idle interval.
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                // A larger MTU means fewer writes per message. The car decides what it grants.
                if (!g.requestMtu(517)) {
                    startDiscovery(g)
                } else {
                    mtuPending.complete(Unit)
                }
            } else if (state == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                alive = false
                ready.completeExceptionally(Unsteady("The car dropped the Bluetooth connection", gattStatus = status))
                wrote?.complete(false)
                closeAllMailboxes()
                unprompted.close()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            block = (if (status == BluetoothGatt.GATT_SUCCESS) mtu.coerceAtMost(BleFrames.LARGEST) else 23) - 3
            // The size can be renegotiated later; the services are only looked up once.
            startDiscovery(g)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.completeExceptionally(Unsteady("Could not connect to the car", gattStatus = status))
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
            if (!g.writeDescriptor(switch)) ready.completeExceptionally(Unsteady("Could not listen to the car"))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                alive = true
                // Android resets its temporary service-discovery priority boost when discovery finishes;
                // re-assert HIGH immediately before initial status/identification frames go out.
                runCatching { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                ready.complete(Unit)
            } else {
                ready.completeExceptionally(Unsteady("Could not listen to the car", gattStatus = status))
            }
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
                    keepAwake(2_000)
                    return
                }
                var woke = false
                ready.forEach { frame ->
                    val answer = parseAnswer(frame)
                    if (answer != null) {
                        val key = answer.toDestination.routingAddress.toByteArray().hexString()
                        val box = synchronized(mailboxLock) { mailboxes[key] }
                        box?.trySend(answer)
                    } else {
                        // Hold a brief wakelock while the CPU wakes to answer a handle pull.
                        keepAwake(10_000)
                        woke = true
                        if (unprompted.trySend(frame).isSuccess) pendingUnprompted.incrementAndGet()
                    }
                }
                if (!woke) letSleep()
            }
        }
    }

    private var full = false
    private var scanFailed = false
    private var foundRssi: Int? = null

    /** Looks for the car by the name it advertises. Null if it is not heard within [scanMs]. */
    private suspend fun find(adapter: BluetoothAdapter): BluetoothDevice? {
        val name = bleName(vin)
        val scanner = adapter.bluetoothLeScanner ?: return null
        val nameToVin = mapOf(name to vin)
        val pending = listOf(vin)
        var listener: ScanCallback? = null
        return try {
            withTimeoutOrNull(scanMs) {
                suspendCancellableCoroutine { found ->
                    val settled = AtomicBoolean(false)
                    fun deliver(device: BluetoothDevice?) {
                        if (settled.compareAndSet(false, true) && found.isActive) found.resume(device)
                    }
                    val callback = object : ScanCallback() {
                        override fun onScanResult(type: Int, result: ScanResult) {
                            val matched = resolveScannedVin(
                                pending = pending,
                                nameToVin = nameToVin,
                                advertisedName = result.scanRecord?.deviceName,
                                cachedName = result.device.name,
                            )
                            if (matched == vin) {
                                runCatching { scanner.stopScan(this) }
                                // The car takes three connections at most, keys and phones together, and says so.
                                full = !result.isConnectable
                                foundRssi = result.rssi
                                deliver(result.device)
                            }
                        }

                        override fun onScanFailed(errorCode: Int) {
                            // Mostly Android refusing a fifth scan within half a minute.
                            scanFailed = true
                            deliver(null)
                        }
                    }
                    listener = callback
                    found.invokeOnCancellation { runCatching { scanner.stopScan(callback) } }
                    bleScanLimiter.recordStart(android.os.SystemClock.elapsedRealtime())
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

    /** Result of a brief foreground scan: heard (with device if connectable), not heard, or scan refused. */
    sealed interface Spot {
        data class Near(val device: BluetoothDevice, val connectable: Boolean, val rssi: Int?) : Spot
        data object Away : Spot
        data object Unknown : Spot
    }

    /** Listens briefly for the car without connecting. */
    suspend fun spot(): Spot {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: return Spot.Away
        if (!adapter.isEnabled) return Spot.Away
        if (context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == false) return Spot.Away
        val device = find(adapter)
        return when {
            device != null -> Spot.Near(device, connectable = !full, rssi = foundRssi)
            scanFailed -> Spot.Unknown
            else -> Spot.Away
        }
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
        connecting = true
        keepAwake(connectMs + 3_000L)
        var succeeded = false
        try {
            coroutineScope {
                val mtuGuard = launch {
                    mtuPending.await()
                    delay(MTU_FALLBACK_MS)
                    if (!ready.isCompleted) gatt?.let { startDiscovery(it) }
                }
                try {
                    gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                        ?: throw Unsteady("Could not connect to the car")
                    withTimeoutOrNull(connectMs) { ready.await() } ?: throw Unsteady("Could not connect to the car")
                    succeeded = true
                    // Keep the CPU awake briefly across the immediate post-connect status and identification exchange.
                    graceUntil = android.os.SystemClock.elapsedRealtime() + 3_000L
                    keepAwake(3_500L)
                } finally {
                    mtuGuard.cancel()
                }
            }
        } finally {
            connecting = false
            if (!succeeded) letSleep()
        }
    }

    suspend fun send(message: ByteArray) {
        val g = gatt ?: throw CarError("Not connected to the car")
        val c = toCar ?: throw CarError("Not connected to the car")
        currentCoroutineContext().ensureActive()
        sendGate.withLock {
            // Once the first chunk is on the wire, finish the rest of the frame so cancelling a caller
            // never leaves a half-sent message on a pinned phone-key connection.
            withContext(NonCancellable) {
                beginOp(WRITE_MS)
                try {
                    for (chunk in bleChunks(message, block)) {
                        if (!alive) throw Dropped()
                        val done = CompletableDeferred<Boolean>().also { wrote = it }
                        try {
                            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                            c.value = chunk
                            if (!g.writeCharacteristic(c) || withTimeoutOrNull(WRITE_MS) { done.await() } != true) {
                                if (!alive) throw Dropped()
                                throw CarError("Could not send to the car")
                            }
                        } finally {
                            if (wrote === done) wrote = null
                        }
                    }
                } finally {
                    endOp()
                }
            }
        }
        currentCoroutineContext().ensureActive()
    }

    /** The next reply on [mailbox], or null if none comes in time. Throws if the connection has gone. */
    suspend fun receive(mailbox: Channel<RoutableMessage>, timeoutMs: Long): RoutableMessage? = withTimeoutOrNull(timeoutMs) {
        mailbox.receiveCatching().getOrNull() ?: throw Dropped()
    }

    fun close() {
        alive = false
        connecting = false
        graceUntil = 0L
        activeOps.set(0)
        pendingUnprompted.set(0)
        ready.completeExceptionally(Dropped())
        mtuPending.cancel()
        wrote?.complete(false)
        closeAllMailboxes()
        unprompted.close()
        val g = gatt
        gatt = null
        runCatching { g?.disconnect() }
        runCatching { g?.close() }
        forceSleep()
    }

    internal companion object {
        val SERVICE: UUID = UUID.fromString("00000211-b2d1-43f0-9b88-960cebf8b91e")
        val TO_CAR: UUID = UUID.fromString("00000212-b2d1-43f0-9b88-960cebf8b91e")
        val FROM_CAR: UUID = UUID.fromString("00000213-b2d1-43f0-9b88-960cebf8b91e")
        val CLIENT_CONFIG: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val SCAN_MS = 12_000L
        const val CONNECT_MS = 15_000L
        const val PASSIVE_CONNECT_MS = 6_000L
        const val MTU_FALLBACK_MS = 1_500L
        const val WRITE_MS = 5_000L
    }
}

/** A connection that failed in a way a second try often cures. */
internal class Unsteady(message: String, val gattStatus: Int? = null) : Exception(message)

/** The car was never reached, so nothing was sent to it and another way of sending is safe to try. */
class NotReached(message: String) : Exception(message)

/** The connection went away while waiting for the car. */
internal class Dropped : Exception("The Bluetooth connection dropped")
