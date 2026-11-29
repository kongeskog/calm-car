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
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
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
private class BleLink(private val context: Context, private val vin: String) {
    private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
    private val frames = BleFrames()
    private val ready = CompletableDeferred<Unit>()
    @Volatile private var wrote: CompletableDeferred<Boolean>? = null
    @Volatile private var discovering = false
    private var gatt: BluetoothGatt? = null
    private var toCar: BluetoothGattCharacteristic? = null
    private var block = 20

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) {
                // A larger MTU means fewer writes per message. The car decides what it grants.
                if (!g.requestMtu(517)) g.discoverServices()
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                ready.completeExceptionally(Unsteady("The car dropped the Bluetooth connection"))
                wrote?.complete(false)
                incoming.close()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            block = (if (status == BluetoothGatt.GATT_SUCCESS) mtu.coerceAtMost(BleFrames.LARGEST) else 23) - 3
            // The size can be renegotiated later; the services are only looked up once.
            if (!discovering) {
                discovering = true
                g.discoverServices()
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
            if (status == BluetoothGatt.GATT_SUCCESS) ready.complete(Unit)
            else ready.completeExceptionally(CarError("Could not listen to the car"))
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            wrote?.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("the form of this callback that exists on Android 12")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            c.value?.let { piece -> frames.take(piece).forEach { incoming.trySend(it) } }
        }
    }

    private var full = false
    private var scanFailed = false

    /** Looks for the car by the name it advertises. Null if it is not heard within [SCAN_MS]. */
    private suspend fun find(adapter: BluetoothAdapter): BluetoothDevice? {
        val name = bleName(vin)
        val scanner = adapter.bluetoothLeScanner ?: return null
        return withTimeoutOrNull(SCAN_MS) {
            suspendCancellableCoroutine { found ->
                val listener = object : ScanCallback() {
                    override fun onScanResult(type: Int, result: ScanResult) {
                        if ((result.scanRecord?.deviceName ?: result.device.name) == name && found.isActive) {
                            scanner.stopScan(this)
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
                scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), listener)
                found.invokeOnCancellation { runCatching { scanner.stopScan(listener) } }
            }
        }
    }

    suspend fun connect() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw CarError("This phone has no Bluetooth")
        if (!adapter.isEnabled) throw CarError("Bluetooth is off")
        // Android delivers no scan results at all while the phone's Location switch is off.
        if (context.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == false) {
            throw CarError("Turn on Location so the phone can find the car")
        }
        val device = find(adapter)
            ?: throw CarError(if (scanFailed) "The phone would not scan. Wait a minute and try again." else "The car is not in Bluetooth range")
        if (full) throw CarError("The car has no free Bluetooth connection just now")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        withTimeoutOrNull(CONNECT_MS) { ready.await() } ?: throw Unsteady("Could not connect to the car")
    }

    suspend fun send(message: ByteArray) {
        val g = gatt ?: throw CarError("Not connected to the car")
        val c = toCar ?: throw CarError("Not connected to the car")
        for (chunk in bleChunks(message, block)) {
            val done = CompletableDeferred<Boolean>().also { wrote = it }
            c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = chunk
            if (!g.writeCharacteristic(c) || withTimeoutOrNull(WRITE_MS) { done.await() } != true) {
                throw CarError("Could not send to the car")
            }
        }
    }

    /** The next whole message from the car, or null if none comes in time. Throws if the connection has gone. */
    suspend fun receive(timeoutMs: Long): ByteArray? = withTimeoutOrNull(timeoutMs) {
        incoming.receiveCatching().getOrNull() ?: throw Dropped()
    }

    fun close() {
        runCatching { gatt?.disconnect() }
        runCatching { gatt?.close() }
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
private class Unsteady(message: String) : Exception(message)

/** The connection went away while waiting for the car. */
private class Dropped : Exception("The Bluetooth connection dropped")

/**
 * Locking, unlocking and the trunks straight from phone to car, with no internet and no Tesla server in
 * between. It uses a key of its own, made on this phone and added to the car as a driver's key with a tap
 * of a key card, so it works whether or not the app is signed in to Tesla.
 */
object Bluetooth {
    /**
     * Location is in the list because Android only shows an app the car's Bluetooth announcement, which has
     * the form of a beacon, if the app may use scans for location. The app never reads the phone's position.
     */
    val PERMISSIONS = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION,
    )

    /** Offset for where Bluetooth sessions are stored, so they never mix with the ones through Tesla. */
    private const val SLOT = 100
    private const val LIFETIME = 10
    private const val ANSWER_MS = 8_000L

    /** The rejections Tesla's own client sends again after. */
    private val AGAIN = setOf(
        MessageFault_E.MESSAGEFAULT_ERROR_BUSY, MessageFault_E.MESSAGEFAULT_ERROR_TIMEOUT,
        MessageFault_E.MESSAGEFAULT_ERROR_INVALID_SIGNATURE, MessageFault_E.MESSAGEFAULT_ERROR_INVALID_TOKEN_OR_COUNTER,
        MessageFault_E.MESSAGEFAULT_ERROR_INTERNAL, MessageFault_E.MESSAGEFAULT_ERROR_INCORRECT_EPOCH,
        MessageFault_E.MESSAGEFAULT_ERROR_TIME_EXPIRED, MessageFault_E.MESSAGEFAULT_ERROR_TIME_TO_LIVE_TOO_LONG,
    )

    fun granted(context: Context) = PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun key(): CommandKey {
        if (Store.bluetoothKey.isBlank()) Store.saveBluetoothKey(CommandKey.generate())
        return CommandKey.parse(Store.bluetoothKey)
    }

    private suspend fun <T> near(context: Context, vin: String, work: suspend (BleLink) -> T): T {
        if (!granted(context)) throw CarError("Bluetooth is not allowed")
        if (vin.isBlank()) throw CarError("Sign in once first, so the app knows which car")
        var link = BleLink(context, vin)
        try {
            // Android's first try at a device often fails outright, and a later one works. Tesla's own client
            // keeps trying for twenty seconds; three goes is about that.
            for (go in 1..3) {
                try {
                    link.connect()
                    break
                } catch (e: Unsteady) {
                    link.close()
                    if (go == 3) throw CarError(e.message ?: "Could not connect to the car")
                    delay(500)
                    link = BleLink(context, vin)
                }
            }
            return work(link)
        } finally {
            link.close()
        }
    }

    /** Asks the car to add this phone's key. It does so when a key card is then tapped on the console. */
    suspend fun requestKey(context: Context, vin: String) = near(context, vin) { link ->
        link.send(addKeyRequest(key().publicBytes))
        // Give the request time to leave before the connection closes.
        delay(1000)
    }

    /** The car's next answer to [sent], skipping what it says unprompted or to others. */
    private suspend fun answer(link: BleLink, sent: Outgoing, timeoutMs: Long): RoutableMessage? {
        val until = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = until - System.currentTimeMillis()
            if (left <= 0) return null
            val raw = link.receive(left) ?: return null
            val message = runCatching { RoutableMessage.parseFrom(raw) }.getOrNull() ?: continue
            if (message.toDestination.routingAddress.toByteArray().contentEquals(sent.address)) return message
        }
    }

    /**
     * Agrees a session with the car. The request is sent again every two seconds until answered, as Tesla's
     * own client does: it changes nothing in the car, so repeating it is safe, and the first one is
     * sometimes lost.
     */
    private suspend fun handshake(link: BleLink, session: Session) {
        repeat(4) {
            val hello = session.hello()
            link.send(hello.message.toByteArray())
            val reply = answer(link, hello, 2_000) ?: return@repeat
            if (!session.accept(hello, reply)) {
                val fault = reply.signedMessageStatus.signedMessageFault
                throw if (fault != MessageFault_E.MESSAGEFAULT_ERROR_NONE) Fault(fault) else Untrusted("no session info")
            }
            return
        }
        throw CarError("The car did not answer")
    }

    /** Whether the car has this phone's key yet. */
    suspend fun added(context: Context, vin: String): Boolean = near(context, vin) { link ->
        try {
            handshake(link, Session(key(), vin, Domain.DOMAIN_VEHICLE_SECURITY, ::nowSeconds, direct = true))
            true
        } catch (e: Fault) {
            if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID) false else throw CarError("The car answered: ${words(e.code.name)}")
        } catch (e: Dropped) {
            throw CarError("The connection dropped")
        }
    }

    /** Sends [command] over Bluetooth. Only what the car's security system handles: locks, trunks and starting. */
    suspend fun send(context: Context, vin: String, command: Command) {
        val encoded = command.encode()
        if (encoded.domain != Domain.DOMAIN_VEHICLE_SECURITY) throw CarError("Only locks and trunks work over Bluetooth")
        near(context, vin) { link ->
            val slot = encoded.domain.number + SLOT
            val session = Session(key(), vin, encoded.domain, ::nowSeconds, Store.session(vin, slot), direct = true)
            fun save() = Store.saveSession(vin, slot, session.export())
            var last: Exception = CarError("The car did not answer")
            repeat(3) { attempt ->
                if (attempt > 0) delay(700)
                var resynced = false
                try {
                    if (!session.ready) handshake(link, session)
                    val out = session.authorize(encoded.payload, LIFETIME)
                    save()
                    link.send(out.message.toByteArray())
                    var failing = false
                    while (true) {
                        // Only an empty answer means done. Silence after an acknowledgement proves nothing.
                        val reply = answer(link, out, ANSWER_MS) ?: throw CarError(
                            if (failing) "The car could not do that" else "Sent, but the car did not confirm",
                        )
                        resynced = session.accept(out, reply)
                        if (resynced) save()
                        when (readBleAnswer(session.open(out, reply))) {
                            BleAnswer.DONE -> return@near
                            BleAnswer.MORE -> {}
                            BleAnswer.FAILING -> failing = true
                            BleAnswer.BUSY -> throw Busy()
                        }
                    }
                } catch (e: Fault) {
                    if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID) {
                        Store.saveBluetoothAdded(false)
                        throw CarError("This phone's key is not on the car")
                    }
                    val said = "The car rejected the command (${words(e.code.name.removePrefix("MESSAGEFAULT_ERROR_"))})"
                    // The car got the request but could not fit its answer: it may well have acted.
                    if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_RESPONSE_MTU_EXCEEDED) throw CarError("Sent, but the car did not confirm")
                    // Only what Tesla's client retries: rejections where the car did nothing and a second try can differ.
                    if (e.code !in AGAIN) throw CarError(said)
                    // The car sends its current session with these; only without one is it worth starting over.
                    if (!resynced) {
                        session.forget()
                        save()
                    }
                    last = CarError(said)
                } catch (e: Busy) {
                    last = CarError("The car is busy. Try again.")
                } catch (e: Untrusted) {
                    Log.w("Car", "bluetooth: ${e.message}")
                    throw CarError("The car's reply could not be verified. It may still have acted.")
                } catch (e: Dropped) {
                    throw CarError("The connection dropped. The car may still have acted.")
                } catch (e: com.google.protobuf.InvalidProtocolBufferException) {
                    throw CarError("The car's reply made no sense. It may still have acted.")
                }
            }
            throw last
        }
    }
}
