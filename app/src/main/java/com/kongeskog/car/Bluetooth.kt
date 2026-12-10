package com.kongeskog.car

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import com.tesla.generated.carserver.server.CarServer
import com.tesla.generated.carserver.vehicle.Vehicle
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.universalmessage.UniversalMessage.MessageFault_E
import com.tesla.generated.universalmessage.UniversalMessage.RoutableMessage
import com.tesla.generated.vcsec.Vcsec
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What the car said about itself over Bluetooth. [data] is null when the car is asleep and was left so. */
class NearReading(val status: Vcsec.VehicleStatus, val data: Vehicle.VehicleData?)

/**
 * Reading and commanding Teslas straight from phone to car, with no internet and no Tesla server in
 * between. Uses one ECDSA P-256 key made on this phone and added to each car as a driver's key with a tap
 * of its key card; each vehicle gets its own independent GATT channel, ECDH session, and away timer so
 * multiple vehicles (including two parked side-by-side in a garage) can stay connected simultaneously.
 */
object Bluetooth {
    /**
     * Location is in the list because Android only shows an app the car's Bluetooth announcement, which has
     * the form of a beacon, if the app may use scans for location. The phone's own position is only used on
     * the phone, to say how far away the car is.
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

    /** How long an unpinned connection is kept after use, so a wake, command and confirmation read share one. */
    private const val HOLD_MS = 20_000L

    /** Minimum spacing between foreground [look] scans for the same VIN, preventing rapid switch scan bursts. */
    private const val LOOK_COOLDOWN_MS = 20_000L

    /** How long [PhoneKeyService] must have been scanning for a VIN before we assume it is out of range. */
    private const val PASSIVE_AWAY_MS = 10_000L

    private class CarChannel {
        val gate = Mutex()
        @Volatile var held: BleLink? = null
        @Volatile var pinned = false
        var letGo: Job? = null
        @Volatile var awayUntil = 0L
        @Volatile var lookedAt = 0L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val channels = ConcurrentHashMap<String, CarChannel>()

    /** Serializes initial GATT connect + service discovery handshakes so Android 12 BLE avoids GATT 133 races. */
    private val connectGate = Mutex()

    private fun channel(vin: String): CarChannel = channels.computeIfAbsent(vin) { CarChannel() }

    /** True for a few minutes after [vin] was looked for and not heard. */
    fun away(vin: String): Boolean {
        val ch = channels[vin] ?: return false
        return android.os.SystemClock.elapsedRealtime() < ch.awayUntil
    }

    private fun heard(vin: String, yes: Boolean) {
        channel(vin).awayUntil = if (yes) 0 else android.os.SystemClock.elapsedRealtime() + AWAY_MS
    }

    /**
     * Listens briefly for [vin] without connecting, so that by the time something is tapped the app knows
     * whether Bluetooth is worth trying first. Run when the app comes to the front.
     *
     * Skips launching a duplicate scan when [PhoneKeyService] is already actively scanning for [vin]
     * (marking [vin] away if the background scan has heard nothing for [PASSIVE_AWAY_MS]), and spaces
     * repeated scans for the same VIN by [LOOK_COOLDOWN_MS] to avoid scan bursts when switching cars.
     */
    suspend fun look(context: Context, vin: String) {
        if (!granted(context) || vin.isBlank() || connected(vin)) return
        PhoneKeyService.scanningForMs(vin)?.let { elapsed ->
            if (elapsed >= PASSIVE_AWAY_MS) heard(vin, false)
            return
        }
        val ch = channel(vin)
        val now = android.os.SystemClock.elapsedRealtime()
        if (ch.lookedAt != 0L && now - ch.lookedAt < LOOK_COOLDOWN_MS) return
        ch.lookedAt = now
        BleLink(context, vin, QUICK_SCAN_MS).heard()?.let { heard(vin, it) }
    }

    /** Whether a live Bluetooth connection to [vin] is open right now. */
    fun connected(vin: String) = vin.isNotBlank() && channels[vin]?.held?.alive == true

    /** Whether the phone key service is holding a live connection to [vin]. */
    fun pinned(vin: String) = vin.isNotBlank() && channels[vin]?.let { it.pinned && it.held?.alive == true } == true

    /** Closes and unpins any open connection for [vin] (e.g., when its key is forgotten or the car is removed). */
    fun drop(vin: String) {
        if (vin.isBlank()) return
        val ch = channels[vin] ?: return
        scope.launch {
            ch.gate.withLock {
                ch.letGo?.cancel()
                ch.letGo = null
                ch.pinned = false
                ch.held?.close()
                ch.held = null
                ch.awayUntil = 0L
                ch.lookedAt = 0L
            }
        }
    }

    private suspend fun connect(context: Context, vin: String, quick: Boolean, known: BluetoothDevice? = null): BleLink =
        connectGate.withLock {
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
                heard(vin, false)
                if (quick) throw NotReached(e.message ?: "The car is not in Bluetooth range")
                throw e
            } catch (e: Throwable) {
                link.close()
                throw e
            }
            heard(vin, true)
            link
        }

    /**
     * Runs [work] on a connection to [vin], reusing the open channel if one exists. Until the connection is up
     * nothing has gone to the car, and a failure is a [NotReached] when [quick] is set so the caller can fall
     * back to Tesla's servers.
     */
    private suspend fun <T> near(
        context: Context, vin: String, quick: Boolean = false, known: BluetoothDevice? = null, work: suspend (BleLink) -> T,
    ): T {
        if (!granted(context)) throw CarError("Bluetooth is not allowed")
        if (vin.isBlank()) throw CarError("The app does not know which car yet")
        val ch = channel(vin)
        return ch.gate.withLock {
            ch.letGo?.cancel()
            var link = ch.held?.takeIf { it.alive }
            if (link == null) {
                ch.held?.close()
                ch.held = null
                link = connect(context, vin, quick, known)
            }
            try {
                val result = work(link)
                keep(ch, link)
                result
            } catch (e: Asleep) {
                // Nothing went wrong with the connection, and the wake that follows wants it.
                keep(ch, link)
                throw e
            } catch (e: Refused) {
                // An application-level refusal from the car does not mean the Bluetooth link is broken.
                if (link.alive) keep(ch, link) else {
                    link.close()
                    ch.held = null
                }
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancelling a background read or position check must never tear down the pinned phone-key link.
                if (ch.pinned && link.alive) keep(ch, link) else {
                    link.close()
                    ch.held = null
                }
                throw e
            } catch (e: Throwable) {
                if (ch.pinned && link.alive && e is CarError) {
                    keep(ch, link)
                } else {
                    link.close()
                    ch.held = null
                }
                throw e
            }
        }
    }

    private fun keep(ch: CarChannel, link: BleLink) {
        ch.held = link
        if (ch.pinned) return
        ch.letGo = scope.launch {
            delay(HOLD_MS)
            ch.gate.withLock {
                if (ch.held === link && !ch.pinned) {
                    link.close()
                    ch.held = null
                }
            }
        }
    }

    /** Asks [vin] to add this phone's key. It does so when a key card is then tapped on the console. */
    suspend fun requestKey(context: Context, vin: String) = near(context, vin) { link ->
        link.send(addKeyRequest(key().publicBytes))
        // Give the request time to leave before the connection closes.
        delay(1000)
    }

    /** The car's next answer to [sent], skipping what it says unprompted or to others. */
    private suspend fun answer(link: BleLink, sent: Outgoing, timeoutMs: Long): RoutableMessage? {
        val until = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            val left = until - android.os.SystemClock.elapsedRealtime()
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

    /** Whether [vin] has this phone's key yet. */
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
        attempts: Int = 3, timeoutMs: Long = ANSWER_MS,
        silence: () -> String = { "The car did not answer" }, read: (ByteArray) -> T?,
    ): T {
        val slot = encoded.domain.number + SLOT
        val session = Session(key(), vin, encoded.domain, ::nowSeconds, Store.session(vin, slot), direct = true)
        fun save() = Store.saveSession(vin, slot, session.export())
        val unsure = if (asking) "" else " The car may still have acted."
        var last: Exception = CarError("The car did not answer")
        repeat(attempts) { attempt ->
            if (attempt > 0) delay(700)
            var resynced = false
            try {
                if (!session.ready) handshake(link, session)
                val out = session.authorize(encoded.payload, LIFETIME)
                save()
                link.send(out.message.toByteArray())
                while (true) {
                    // Silence after an acknowledgement proves nothing.
                    val reply = answer(link, out, timeoutMs) ?: throw CarError(silence())
                    resynced = session.accept(out, reply)
                    if (resynced) save()
                    read(session.open(out, reply))?.let { return it }
                }
            } catch (e: Fault) {
                if (e.code == MessageFault_E.MESSAGEFAULT_ERROR_UNKNOWN_KEY_ID) {
                    Store.setBluetoothAdded(vin, false)
                    PhoneKeyService.sync(Store.app)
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
    private suspend fun status(
        link: BleLink, vin: String, quick: Boolean = false, attempts: Int = 3, timeoutMs: Long = ANSWER_MS,
    ): Vcsec.VehicleStatus {
        val ask = Vcsec.UnsignedMessage.newBuilder().setInformationRequest(
            Vcsec.InformationRequest.newBuilder().setInformationRequestType(Vcsec.InformationRequestType.INFORMATION_REQUEST_TYPE_GET_STATUS),
        ).build().toByteArray()
        return transact(link, vin, Encoded(Domain.DOMAIN_VEHICLE_SECURITY, ask), quick, asking = true, attempts = attempts, timeoutMs = timeoutMs) { reply ->
            val m = Vcsec.FromVCSECMessage.parseFrom(reply)
            if (m.hasNominalError()) throw CarError("The car refused: ${words(m.nominalError.genericError.name.removePrefix("GENERICERROR_"))}")
            if (m.hasVehicleStatus()) m.vehicleStatus else null
        }
    }

    private fun Vcsec.VehicleStatus.asleep() = vehicleSleepStatus == Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_ASLEEP

    /** One kind of data from the car's main computer, which has to be awake. */
    private suspend fun data(
        link: BleLink, vin: String, attempts: Int = 3, timeoutMs: Long = ANSWER_MS,
        ask: CarServer.GetVehicleData.Builder.() -> Unit,
    ): Vehicle.VehicleData {
        val action = CarServer.Action.newBuilder().setVehicleAction(
            CarServer.VehicleAction.newBuilder().setGetVehicleData(CarServer.GetVehicleData.newBuilder().apply(ask)),
        ).build().toByteArray()
        return transact(link, vin, Encoded(Domain.DOMAIN_INFOTAINMENT, action), quick = false, asking = true, attempts = attempts, timeoutMs = timeoutMs) { reply ->
            val response = CarServer.Response.parseFrom(reply)
            if (response.actionStatus.result == CarServer.OperationStatus_E.OPERATIONSTATUS_ERROR) {
                throw CarError("The car refused: ${response.actionStatus.resultReason.plainText.ifBlank { "no reason given" }}")
            }
            if (response.hasVehicleData()) response.vehicleData else null
        }
    }

    /**
     * Reads [vin] without waking it. Tesla's own client asks for one kind of data at a time, so this does
     * too. The battery, climate and doors are the reading; the rest is added if the car gives it.
     */
    suspend fun read(context: Context, vin: String, quick: Boolean = false, whole: Boolean = true): NearReading = near(context, vin, quick) { link ->
        val status = status(link, vin, quick)
        if (status.asleep()) return@near NearReading(status, null)
        val all = Vehicle.VehicleData.newBuilder()
        val core = listOf<Pair<String, CarServer.GetVehicleData.Builder.() -> Unit>>(
            "charge" to { setGetChargeState(CarServer.GetChargeState.getDefaultInstance()) },
            "climate" to { setGetClimateState(CarServer.GetClimateState.getDefaultInstance()) },
            "closures" to { setGetClosuresState(CarServer.GetClosuresState.getDefaultInstance()) },
        )
        var got = 0
        var lastError: CarError? = null
        for ((name, ask) in core) {
            if (!link.alive) break
            try {
                all.mergeFrom(data(link, vin, ask = ask))
                got++
            } catch (e: CarError) {
                lastError = e
                Log.i("Car", "bluetooth: $name missing: ${e.message}")
            }
        }
        if (got == 0) throw lastError ?: CarError("The car did not answer")
        if (all.hasClosuresState()) {
            val c = all.closuresState
            val hasAll = c.hasWindowOpenDriverFront() && c.hasWindowOpenPassengerFront() &&
                c.hasWindowOpenDriverRear() && c.hasWindowOpenPassengerRear()
            val anyOpen = c.windowOpenDriverFront || c.windowOpenPassengerFront ||
                c.windowOpenDriverRear || c.windowOpenPassengerRear
            if (whole || !hasAll || anyOpen) {
                Log.i(
                    "Car",
                    "bluetooth: closures win has=(fd=${c.hasWindowOpenDriverFront()},fp=${c.hasWindowOpenPassengerFront()},rd=${c.hasWindowOpenDriverRear()},rp=${c.hasWindowOpenPassengerRear()})" +
                        " open=(fd=${c.windowOpenDriverFront},fp=${c.windowOpenPassengerFront},rd=${c.windowOpenDriverRear},rp=${c.windowOpenPassengerRear})",
                )
            }
        }
        val extras = listOf<CarServer.GetVehicleData.Builder.() -> Unit>(
            { setGetLocationState(CarServer.GetLocationState.getDefaultInstance()) },
            { setGetDriveState(CarServer.GetDriveState.getDefaultInstance()) },
            { setGetTirePressureState(CarServer.GetTirePressureState.getDefaultInstance()) },
            { setGetMediaState(CarServer.GetMediaState.getDefaultInstance()) },
            { setGetSoftwareUpdateState(CarServer.GetSoftwareUpdateState.getDefaultInstance()) },
        )
        // A glance leaves these out: they change slowly, and the last full reading still has them.
        if (whole) for (extra in extras) {
            if (!link.alive) break
            try {
                all.mergeFrom(data(link, vin, ask = extra))
            } catch (e: CarError) {
                Log.i("Car", "bluetooth: part of the reading is missing: ${e.message}")
            }
        }
        NearReading(status, all.build())
    }

    /**
     * Where [vin] is, asked of the car itself over an already-open Bluetooth connection. Null if not
     * connected, asleep (which it is left), or it does not answer quickly. Holds a brief wakelock so a
     * background status tick never suspends mid-request while holding this car's gate against a handle pull.
     */
    suspend fun position(context: Context, vin: String): Position? {
        if (!connected(vin)) return null
        val wake = context.getSystemService(android.os.PowerManager::class.java)
            ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "car:ble_pos")
            ?.apply { setReferenceCounted(false) }
        runCatching { wake?.acquire(8_000) }
        return try {
            near(context, vin) { link ->
                if (!link.alive || status(link, vin, attempts = 1, timeoutMs = 3_000L).asleep()) return@near null
                positionOf(data(link, vin, attempts = 1, timeoutMs = 4_000L) { setGetLocationState(CarServer.GetLocationState.getDefaultInstance()) })
            }
        } finally {
            if (wake?.isHeld == true) runCatching { wake.release() }
        }
    }

    /** Wakes [vin]'s main computer and waits for it. True once it is up. */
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
     * Sends [command] to [vin] over Bluetooth. Throws [Asleep] if it is for the car's main computer and that is asleep.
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
     * Stays connected to [vin] and answers when it asks the phone key to prove it is there, which is what
     * lets a pulled handle unlock the car. Runs independently per vehicle so multiple paired vehicles can be
     * attended simultaneously.
     */
    suspend fun attend(
        context: Context, vin: String, car: BluetoothDevice?, still: () -> Boolean,
        onConnected: () -> Unit = {},
        onStatus: (Vcsec.VehicleStatus) -> Unit, note: (String) -> Unit,
    ) {
        val ch = channel(vin)
        val slot = Domain.DOMAIN_VEHICLE_SECURITY.number + SLOT
        fun session() = Session(key(), vin, Domain.DOMAIN_VEHICLE_SECURITY, ::nowSeconds, Store.session(vin, slot), direct = true)
        var locked = true
        val link = try {
            near(context, vin, known = car) { link ->
                // A check of the car's state proves the session works before anything depends on it.
                val status = status(link, vin)
                locked = status.vehicleLockState == Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_LOCKED
                onStatus(status)
                note("connected, car ${if (status.asleep()) "asleep" else "awake"}, ${words(status.vehicleLockState.name.removePrefix("VEHICLELOCKSTATE_"))}")
                ch.pinned = true
                link
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            note("could not connect: ${e.message}")
            return
        }
        onConnected()
        // The car sends each request twice, once bare and once in a routable message. One answer is enough.
        var answered: com.google.protobuf.ByteString? = null
        try {
            for (frame in link.unprompted) {
                try {
                    val request = readPassive(frame)
                    if (request == null) {
                        val status = readStatus(frame)
                        if (status == null) {
                            note("car said ${frame.hexString()}")
                        } else {
                            locked = status.vehicleLockState == Vcsec.VehicleLockState_E.VEHICLELOCKSTATE_LOCKED
                            onStatus(status)
                            note("car is ${words(status.vehicleLockState.name.removePrefix("VEHICLELOCKSTATE_"))}")
                        }
                        continue
                    }
                    if (request.sessionInfo.token == answered) continue
                    val refuse = locked && still()
                    note(
                        "asked for ${words(request.requestedLevel.name.removePrefix("AUTHENTICATION_LEVEL_"))}" +
                            " because ${request.reasonsForAuthList.joinToString { words(it.name.removePrefix("AUTHENTICATIONREASON_")) }.ifBlank { "nothing given" }}" +
                            if (refuse) "; refusing, the phone has not moved" else "; answering yes",
                    )
                    try {
                        ch.gate.withLock {
                            val session = session()
                            val payload = passiveAnswer(request, refuse)
                            for (attempt in 1..2) {
                                if (!session.ready) handshake(link, session)
                                val out = session.authorize(payload, LIFETIME)
                                Store.saveSession(vin, slot, session.export())
                                link.send(out.message.toByteArray())
                                val back = answer(link, out, 2_000)
                                if (back == null) {
                                    note("no answer to the reply")
                                    break
                                }
                                val resynced = runCatching { session.accept(out, back) }.getOrDefault(false)
                                if (resynced) Store.saveSession(vin, slot, session.export())
                                val fault = back.signedMessageStatus.signedMessageFault
                                if (fault == MessageFault_E.MESSAGEFAULT_ERROR_NONE) {
                                    answered = request.sessionInfo.token
                                    note("car took the reply")
                                    break
                                }
                                note("car rejected the reply: ${words(fault.name.removePrefix("MESSAGEFAULT_ERROR_"))}")
                                if (fault !in AGAIN || attempt == 2) break
                                if (!resynced) {
                                    session.forget()
                                    Store.saveSession(vin, slot, null)
                                }
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        note("reply failed: ${e.message ?: e.javaClass.simpleName}")
                    }
                } finally {
                    link.finishUnprompted()
                }
            }
        } finally {
            note("connection ended")
            // Must happen even when the wait itself is being called off, or the next connection is never let go.
            withContext(NonCancellable) {
                ch.gate.withLock {
                    ch.pinned = false
                    if (ch.held === link) ch.held = null
                    link.close()
                }
            }
        }
    }
}
