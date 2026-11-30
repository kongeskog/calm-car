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
import com.tesla.generated.carserver.server.CarServer
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import com.tesla.generated.vcsec.Vcsec
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
private class BleLink(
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
            c.value?.let { piece -> frames.take(piece).forEach { (if (isAnswer(it)) incoming else unprompted).trySend(it) } }
        }
    }

    private var full = false
    private var scanFailed = false

    /** Looks for the car by the name it advertises. Null if it is not heard within [scanMs]. */
    private suspend fun find(adapter: BluetoothAdapter): BluetoothDevice? {
        val name = bleName(vin)
        val scanner = adapter.bluetoothLeScanner ?: return null
        return withTimeoutOrNull(scanMs) {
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
        alive = false
        unprompted.close()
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

/** The car was never reached, so nothing was sent to it and another way of sending is safe to try. */
class NotReached(message: String) : Exception(message)

/** The connection went away while waiting for the car. */
private class Dropped : Exception("The Bluetooth connection dropped")

/** What the car said about itself over Bluetooth. [data] is null when the car is asleep and was left so. */
class NearReading(val status: Vcsec.VehicleStatus, val data: Vehicle.VehicleData?)

/**
 * Reading and commanding the car straight from phone to car, with no internet and no Tesla server in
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

    /** How long a command that could also go through Tesla looks for the car before going that way instead. */
    private const val QUICK_SCAN_MS = 4_000L

    /** How long a car that was not heard is taken to be out of reach, so commands go straight through Tesla. */
    private const val AWAY_MS = 3 * 60_000L

    @Volatile private var awayUntil = 0L

    /** True for a few minutes after the car was looked for and not heard. */
    val away get() = android.os.SystemClock.elapsedRealtime() < awayUntil

    private fun heard(yes: Boolean) {
        awayUntil = if (yes) 0 else android.os.SystemClock.elapsedRealtime() + AWAY_MS
    }

    /**
     * Listens briefly for the car without connecting, so that by the time something is tapped the app knows
     * whether Bluetooth is worth trying first. Run when the app comes to the front.
     */
    suspend fun look(context: Context, vin: String) {
        if (!granted(context) || vin.isBlank() || held?.alive == true) return
        BleLink(context, vin, QUICK_SCAN_MS).heard()?.let(::heard)
    }

    /** How long a connection is kept after use, so a wake, a command and the reading after it share one. */
    private const val HOLD_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** One conversation with the car at a time. */
    private val gate = Mutex()
    private var held: BleLink? = null
    private var heldVin = ""
    private var letGo: Job? = null

    /** True while the phone key service owns the connection, which then stays up for as long as the car is near. */
    private var pinned = false

    private suspend fun connect(context: Context, vin: String, quick: Boolean, known: BluetoothDevice? = null): BleLink {
        fun fresh() = if (quick) BleLink(context, vin, QUICK_SCAN_MS, known) else BleLink(context, vin, known = known)
        var link = fresh()
        // Android's first try at a device often fails outright, and a later one works. Tesla's own client
        // keeps trying for twenty seconds; three goes is about that.
        try {
            for (go in 1..3) {
                try {
                    link.connect()
                    break
                } catch (e: Unsteady) {
                    link.close()
                    if (go == 3) throw CarError(e.message ?: "Could not connect to the car")
                    delay(500)
                    link = fresh()
                }
            }
        } catch (e: CarError) {
            link.close()
            heard(false)
            if (quick) throw NotReached(e.message ?: "The car is not in Bluetooth range")
            throw e
        } catch (e: Throwable) {
            link.close()
            throw e
        }
        heard(true)
        return link
    }

    /**
     * Runs [work] on a connection to the car, the one still open from a moment ago if there is one. Until the
     * connection is up nothing has gone to the car, and a failure is a [NotReached] when [quick] is set, so
     * the caller can send another way. A quick try also looks for less long.
     */
    private suspend fun <T> near(
        context: Context, vin: String, quick: Boolean = false, known: BluetoothDevice? = null, work: suspend (BleLink) -> T,
    ): T {
        if (!granted(context)) throw CarError("Bluetooth is not allowed")
        if (vin.isBlank()) throw CarError("The app does not know which car yet")
        return gate.withLock {
            letGo?.cancel()
            var link = held?.takeIf { heldVin == vin && it.alive }
            if (link == null) {
                held?.close()
                held = null
                link = connect(context, vin, quick, known)
            }
            try {
                val result = work(link)
                keep(link, vin)
                result
            } catch (e: Asleep) {
                // Nothing went wrong with the connection, and the wake that follows wants it.
                keep(link, vin)
                throw e
            } catch (e: Throwable) {
                link.close()
                held = null
                throw e
            }
        }
    }

    private fun keep(link: BleLink, vin: String) {
        held = link
        heldVin = vin
        if (pinned) return
        letGo = scope.launch {
            delay(HOLD_MS)
            gate.withLock {
                if (held === link) {
                    link.close()
                    held = null
                }
            }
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

    /**
     * Sends [encoded] to the system it is for and hands each decrypted answer to [read] until that returns
     * something. [asking] is for requests that change nothing in the car, where a lost answer is only that.
     * With [quick], a car that turns out not to know this phone's key is a [NotReached]: it did nothing.
     */
    private suspend fun <T : Any> transact(
        link: BleLink, vin: String, encoded: Encoded, quick: Boolean, asking: Boolean,
        silence: () -> String = { "The car did not answer" }, read: (ByteArray) -> T?,
    ): T {
        val slot = encoded.domain.number + SLOT
        val session = Session(key(), vin, encoded.domain, ::nowSeconds, Store.session(vin, slot), direct = true)
        fun save() = Store.saveSession(vin, slot, session.export())
        val unsure = if (asking) "" else " The car may still have acted."
        var last: Exception = CarError("The car did not answer")
        repeat(3) { attempt ->
            if (attempt > 0) delay(700)
            var resynced = false
            try {
                if (!session.ready) handshake(link, session)
                val out = session.authorize(encoded.payload, LIFETIME)
                save()
                link.send(out.message.toByteArray())
                while (true) {
                    // Silence after an acknowledgement proves nothing.
                    val reply = answer(link, out, ANSWER_MS) ?: throw CarError(silence())
                    resynced = session.accept(out, reply)
                    if (resynced) save()
                    read(session.open(out, reply))?.let { return it }
                }
            } catch (e: Fault) {
                if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID) {
                    Store.saveBluetoothAdded(false)
                    // The car refused before doing anything, so sending through Tesla is still safe.
                    if (quick) throw NotReached("This phone's key is not on the car")
                    throw CarError("This phone's key is not on the car")
                }
                val said = "The car rejected the request (${words(e.code.name.removePrefix("MESSAGEFAULT_ERROR_"))})"
                // The car got the request but could not fit its answer: it may well have acted.
                if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_RESPONSE_MTU_EXCEEDED) {
                    throw CarError(if (asking) "The car's answer was too long to send" else "Sent, but the car did not confirm")
                }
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
                throw CarError("The car's reply could not be verified.$unsure")
            } catch (e: Dropped) {
                throw CarError("The connection dropped.$unsure")
            } catch (e: com.google.protobuf.InvalidProtocolBufferException) {
                throw CarError("The car's reply made no sense.$unsure")
            }
        }
        throw last
    }

    /** Carries out a command on an open connection. */
    private suspend fun perform(link: BleLink, vin: String, encoded: Encoded, quick: Boolean) {
        if (encoded.domain == Domain.DOMAIN_VEHICLE_SECURITY) {
            var failing = false
            // Only an empty answer means done.
            transact(link, vin, encoded, quick, asking = false, silence = {
                if (failing) "The car could not do that" else "Sent, but the car did not confirm"
            }) { reply ->
                when (readBleAnswer(reply)) {
                    BleAnswer.DONE -> Unit
                    BleAnswer.MORE -> null
                    BleAnswer.FAILING -> {
                        failing = true
                        null
                    }
                    BleAnswer.BUSY -> throw Busy()
                }
            }
        } else {
            transact(link, vin, encoded, quick, asking = false, silence = { "Sent, but the car did not confirm" }) { reply ->
                checkReply(encoded.domain, reply)
            }
        }
    }

    /** What the car's security system knows: locks, doors, and whether the rest of the car is asleep. It never sleeps itself. */
    private suspend fun status(link: BleLink, vin: String, quick: Boolean = false): Vcsec.VehicleStatus {
        val ask = Vcsec.UnsignedMessage.newBuilder().setInformationRequest(
            Vcsec.InformationRequest.newBuilder().setInformationRequestType(Vcsec.InformationRequestType.INFORMATION_REQUEST_TYPE_GET_STATUS),
        ).build().toByteArray()
        return transact(link, vin, Encoded(Domain.DOMAIN_VEHICLE_SECURITY, ask), quick, asking = true) { reply ->
            val m = Vcsec.FromVCSECMessage.parseFrom(reply)
            if (m.hasNominalError()) throw CarError("The car refused: ${words(m.nominalError.genericError.name.removePrefix("GENERICERROR_"))}")
            if (m.hasVehicleStatus()) m.vehicleStatus else null
        }
    }

    private fun Vcsec.VehicleStatus.asleep() = vehicleSleepStatus == Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_ASLEEP

    /** One kind of data from the car's main computer, which has to be awake. */
    private suspend fun data(link: BleLink, vin: String, ask: CarServer.GetVehicleData.Builder.() -> Unit): Vehicle.VehicleData {
        val action = CarServer.Action.newBuilder().setVehicleAction(
            CarServer.VehicleAction.newBuilder().setGetVehicleData(CarServer.GetVehicleData.newBuilder().apply(ask)),
        ).build().toByteArray()
        return transact(link, vin, Encoded(Domain.DOMAIN_INFOTAINMENT, action), quick = false, asking = true) { reply ->
            val response = CarServer.Response.parseFrom(reply)
            if (response.actionStatus.result == CarServer.OperationStatus_E.OPERATIONSTATUS_ERROR) {
                throw CarError("The car refused: ${response.actionStatus.resultReason.plainText.ifBlank { "no reason given" }}")
            }
            response.vehicleData
        }
    }

    /**
     * Reads the car without waking it. Tesla's own client asks for one kind of data at a time, so this does
     * too. The battery, climate and doors are the reading; the rest is added if the car gives it.
     */
    suspend fun read(context: Context, vin: String, quick: Boolean = false): NearReading = near(context, vin, quick) { link ->
        val status = status(link, vin, quick)
        if (status.asleep()) return@near NearReading(status, null)
        val all = Vehicle.VehicleData.newBuilder()
        all.mergeFrom(data(link, vin) { setGetChargeState(CarServer.GetChargeState.getDefaultInstance()) })
        all.mergeFrom(data(link, vin) { setGetClimateState(CarServer.GetClimateState.getDefaultInstance()) })
        all.mergeFrom(data(link, vin) { setGetClosuresState(CarServer.GetClosuresState.getDefaultInstance()) })
        val extras = listOf<CarServer.GetVehicleData.Builder.() -> Unit>(
            { setGetLocationState(CarServer.GetLocationState.getDefaultInstance()) },
            { setGetDriveState(CarServer.GetDriveState.getDefaultInstance()) },
            { setGetTirePressureState(CarServer.GetTirePressureState.getDefaultInstance()) },
            { setGetMediaState(CarServer.GetMediaState.getDefaultInstance()) },
            { setGetSoftwareUpdateState(CarServer.GetSoftwareUpdateState.getDefaultInstance()) },
        )
        for (extra in extras) {
            if (!link.alive) break
            try {
                all.mergeFrom(data(link, vin, extra))
            } catch (e: CarError) {
                Log.i("Car", "bluetooth: part of the reading is missing: ${e.message}")
            }
        }
        NearReading(status, all.build())
    }

    /** Wakes the car's main computer and waits for it. True once it is up. */
    suspend fun wake(context: Context, vin: String): Boolean = near(context, vin) { link ->
        if (!status(link, vin).asleep()) return@near true
        val wake = Vcsec.UnsignedMessage.newBuilder().setRKEAction(Vcsec.RKEAction_E.RKE_ACTION_WAKE_VEHICLE).build().toByteArray()
        perform(link, vin, Encoded(Domain.DOMAIN_VEHICLE_SECURITY, wake), quick = false)
        repeat(20) {
            delay(1500)
            if (!status(link, vin).asleep()) {
                // The main computer says it is awake a little before it answers.
                delay(1500)
                return@near true
            }
        }
        false
    }

    /**
     * Sends [command] over Bluetooth. Throws [Asleep] if it is for the car's main computer and that is asleep.
     * With [quick] it gives up early with [NotReached] if the car is not there, having sent nothing.
     */
    suspend fun send(context: Context, vin: String, command: Command, quick: Boolean = false) {
        val encoded = command.encode()
        near(context, vin, quick) { link ->
            if (encoded.domain != Domain.DOMAIN_VEHICLE_SECURITY && status(link, vin, quick).asleep()) throw Asleep()
            perform(link, vin, encoded, quick)
        }
    }

    /**
     * Stays connected to the car and answers when it asks the phone key to prove it is there, which is what
     * lets a pulled handle unlock the car. Returns when the connection has gone. Everything the car says
     * unprompted is passed to [note], because this exchange is not documented and has to be learned from it.
     */
    suspend fun attend(
        context: Context, vin: String, car: BluetoothDevice?, reply: () -> Reply,
        onStatus: (Vcsec.VehicleStatus) -> Unit, note: (String) -> Unit,
    ) {
        val slot = Domain.DOMAIN_VEHICLE_SECURITY.number + SLOT
        fun session() = Session(key(), vin, Domain.DOMAIN_VEHICLE_SECURITY, ::nowSeconds, Store.session(vin, slot), direct = true)
        val link = try {
            near(context, vin, known = car) { link ->
                // A check of the car's state proves the session works before anything depends on it.
                val status = status(link, vin)
                onStatus(status)
                note("connected, car ${if (status.asleep()) "asleep" else "awake"}, ${words(status.vehicleLockState.name.removePrefix("VEHICLELOCKSTATE_"))}")
                pinned = true
                link
            }
        } catch (e: Exception) {
            note("could not connect: ${e.message}")
            return
        }
        // The car sends each request twice, once bare and once in a routable message. One answer is enough.
        var answered: com.google.protobuf.ByteString? = null
        try {
            for (frame in link.unprompted) {
                val request = readPassive(frame)
                if (request == null) {
                    val status = readStatus(frame)
                    if (status == null) {
                        note("car said ${frame.hexString()}")
                    } else {
                        onStatus(status)
                        note("car is ${words(status.vehicleLockState.name.removePrefix("VEHICLELOCKSTATE_"))}")
                    }
                    continue
                }
                if (request.sessionInfo.token == answered) continue
                answered = request.sessionInfo.token
                val how = reply()
                note(
                    "asked for ${words(request.requestedLevel.name.removePrefix("AUTHENTICATION_LEVEL_"))}" +
                        " because ${request.reasonsForAuthList.joinToString { words(it.name.removePrefix("AUTHENTICATIONREASON_")) }.ifBlank { "nothing given" }}" +
                        ", token ${request.sessionInfo.token.toByteArray().hexString()}, raw ${frame.hexString()}; answering: ${how.label}",
                )
                if (how == Reply.LISTEN) continue
                try {
                    gate.withLock {
                        val session = session()
                        if (!session.ready) handshake(link, session)
                        when (how) {
                            Reply.SESSION -> {
                                val out = session.authorize(passiveAnswer(request), LIFETIME)
                                Store.saveSession(vin, slot, session.export())
                                link.send(out.message.toByteArray())
                                val back = answer(link, out, 2_000)
                                note(
                                    when {
                                        back == null -> "no answer to the reply"
                                        back.signedMessageStatus.signedMessageFault != MessageFault_E.MESSAGEFAULT_ERROR_NONE ->
                                            "car rejected the reply: ${words(back.signedMessageStatus.signedMessageFault.name)}"
                                        else -> "car answered ${runCatching { session.open(out, back).hexString() }.getOrElse { "something unreadable (${it.message})" }.ifEmpty { "ok (empty)" }}"
                                    },
                                )
                            }
                            else -> {
                                val counter = Store.nextLegacyCounter()
                                link.send(legacyReply(request, key().publicBytes, counter, how == Reply.LEGACY_TOKEN, session::sealLegacy))
                                note("sent legacy reply, counter $counter")
                            }
                        }
                    }
                } catch (e: Exception) {
                    note("reply failed: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } finally {
            note("connection ended")
            // Must happen even when the wait itself is being called off, or the next connection is never let go.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                gate.withLock {
                    pinned = false
                    if (held === link) held = null
                    link.close()
                }
            }
        }
    }
}
