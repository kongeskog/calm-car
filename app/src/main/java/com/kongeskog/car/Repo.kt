package com.kongeskog.car

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import com.tesla.generated.vcsec.Vcsec
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The one car the app shows, and everything in progress on it. All state changes happen on the main thread. */
object Repo {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var working: kotlinx.coroutines.Job? = null
    private var looking: kotlinx.coroutines.Job? = null
    private lateinit var link: CarLink

    /** True when the demo car was asked for on a phone that is set up with a real one. */
    private var forced = false

    /** True when the made-up car was asked for at launch, for screenshots. Never shown otherwise. */
    var demo by mutableStateOf(false)
        private set

    var car by mutableStateOf<CarState?>(null)
        private set

    /** When [car] was read from the car, in epoch seconds. */
    var fetchedAt by mutableStateOf<Long?>(null)
        private set
    var asleep by mutableStateOf(false)
        private set

    /** Where the car last said it was. Kept through sleep, when Tesla's saved copy has no position. */
    var position by mutableStateOf<Position?>(null)
        private set
    var signedOut by mutableStateOf(false)
        private set

    /** What is happening right now, worded for the status line; null when idle. */
    var busy by mutableStateOf<String?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set

    /** The command on its way to the car, so the control that sent it can show that. */
    var pending by mutableStateOf<Command?>(null)
        private set

    /** Counts finished commands, so a control that was dialled to a new value can fall back if it failed. */
    var settled by mutableStateOf(0)
        private set

    /** True when the car is reached over Bluetooth alone: there is no Tesla account, or its credit is being spared. */
    var nearbyOnly by mutableStateOf(false)
        private set

    /** True while a Tesla account is set up but left alone because the month's credit is nearly used. */
    val sparing get() = nearbyOnly && Store.clientId.isNotBlank()

    /**
     * Bluetooth alone is the way when no Tesla account is set up and a VIN has been typed, and, if asked for,
     * when the account's credit for the month is nearly gone and this phone is a key.
     */
    private fun wantsNearby(): Boolean {
        if (forced || Store.vin.isBlank()) return false
        if (Store.clientId.isBlank()) return true
        return Store.bluetoothAtLimit && Store.bluetoothAdded && Usage.nearLimit
    }

    /** Chooses how the car is reached. What is on the screen stays. */
    private fun pick() {
        nearbyOnly = wantsNearby()
        demo = forced
        unset = !forced && Store.clientId.isBlank() && !nearbyOnly
        link = when {
            // A phone that is not set up has no car to reach; the made-up one stands in and is never read.
            demo || unset -> Demo()
            nearbyOnly -> Nearby(Store.app)
            else -> Fleet(
                BuildConfig.API_BASE,
                Store.commandKey.takeIf { it.isNotBlank() }?.let { runCatching { CommandKey.parse(it) }.getOrNull() },
            )
        }
        // The developer app's own token sees no cars on a personal account, so an owner has to sign in.
        signedOut = !demo && !unset && !nearbyOnly && Store.refreshToken.isBlank()
    }

    /**
     * The units in force. What is chosen in the app comes first. Failing that, the units set in the car, which
     * only Tesla's servers pass on; failing that, the ones usual where the phone's language is from.
     */
    fun units(fromCar: CarState? = null): Triple<Boolean, Boolean, Boolean> {
        val chosen = Store.unitChoices
        val country = java.util.Locale.getDefault().country
        return Triple(
            chosen.miles ?: fromCar?.miles ?: (country in setOf("US", "GB", "LR", "MM")),
            chosen.fahrenheit ?: fromCar?.fahrenheit ?: (country in setOf("US", "LR", "BS", "BZ", "KY", "PW")),
            chosen.psi ?: fromCar?.psi ?: (country in setOf("US", "GB")),
        )
    }

    /** A reading as the screens show it, in the units in force. */
    private fun shown(o: org.json.JSONObject): CarState {
        val read = parseState(o)
        val (miles, fahrenheit, psi) = units(read.takeIf { o.has("gui_settings") })
        return read.copy(miles = miles, fahrenheit = fahrenheit, psi = psi)
    }

    /** Chooses the units in the app and shows the car in them at once. */
    fun chooseUnits(miles: Boolean, fahrenheit: Boolean, psi: Boolean) {
        Store.saveUnits(miles, fahrenheit, psi)
        car = car?.copy(miles = miles, fahrenheit = fahrenheit, psi = psi)
    }

    /** Also called when the credentials or the car change in settings. */
    fun init(forceDemo: Boolean = forced) {
        working?.cancel()
        confirming?.cancel()
        looking?.cancel()
        placing?.cancel()
        clearTrunkGuard()
        busy = null
        pending = null
        forced = forceDemo
        Usage.init()
        pick()
        car = null
        fetchedAt = null
        asleep = false
        problem = null
        readAt = 0
        position = if (demo || unset) null else Store.position()
        if (!demo && !unset) Store.reading()?.let { (o, at) ->
            car = shown(o).copy(position = null, trunkMotion = TrunkMotion.NONE)
            fetchedAt = at
        }
    }

    /** Called when the app comes to the front: picks up a login left by the PC, then reads the car. */
    fun resume() {
        if (forced) return refreshDemo()
        // A new month starts the cost count again, even if the app has been open since the last one.
        Usage.init()
        if (Store.takeDelivery()) init()
        // A new month, or the credit running low, can change how the car is reached.
        if (wantsNearby() != nearbyOnly) pick()
        if (unset) return
        // With both ways set up, find out now whether the car is near, before anything is tapped.
        if (!demo && !nearbyOnly && Store.bluetoothAdded && looking?.isActive != true) {
            looking = scope.launch { runCatching { Bluetooth.look(Store.app, Store.vin) } }
        }
        if (signedOut) return
        // Bluetooth alone has nothing to read until this phone is a key and may use Bluetooth.
        if (nearbyOnly && (!Store.bluetoothAdded || !Bluetooth.granted(Store.app))) return
        // Coming back within a minute shows what is already there.
        if (nowSeconds() - readAt < 60) return
        refresh()
    }

    /** A forced demo never touches what the phone has stored. */
    private fun refreshDemo() {
        if (car == null) refresh()
    }

    private suspend fun vin(): String {
        Store.vin.takeIf { it.isNotBlank() && !demo }?.let { return it }
        val all = link.cars()
        if (!demo) {
            Store.vin = all[0].vin
            Store.carCount = all.size
        }
        return all[0].vin
    }

    /** The account's cars, for the page that chooses between them. Empty until [loadCars] has answered. */
    var cars by mutableStateOf(listOf<CarRef>())
        private set

    fun loadCars() = attempt("Reading the account") {
        cars = link.cars()
        if (!demo) Store.carCount = cars.size
    }

    fun choose(car: CarRef) {
        if (busy != null || car.vin == Store.vin) return
        Store.chooseCar(car.vin)
        ChargeWatch.cancel(Store.app)
        init()
        refresh()
    }

    /** Asks Tesla whether the app's key is on the car. Free, and wakes nothing. */
    fun checkPaired() = attempt("Asking Tesla") {
        val fleet = link as? Fleet ?: return@attempt
        if (!fleet.askPaired(vin())) throw CarError("Tesla says the key is not on the car yet")
    }

    /** Forgets the sign-in on this phone. Tesla still lists the app under the account until it is removed there. */
    fun signOut() {
        Store.signIn("")
        ChargeWatch.cancel(Store.app)
        init()
    }

    /** True when the phone has not been set up: no Tesla account and no car for Bluetooth. The welcome page shows. */
    var unset by mutableStateOf(false)
        private set

    /** When the car was last asked, whatever the age of what it answered. */
    private var readAt = 0L

    /**
     * Reads the car. With a Tesla account, a connection that is already open to the car is used instead of
     * Tesla's servers: it is free, it is the car itself answering, and it never wakes anything. If that
     * fails, Tesla is asked as usual.
     */
    private suspend fun state(): Reading {
        val vin = vin()
        if (!demo && !nearbyOnly && Store.bluetoothAdded && Bluetooth.connected(vin)) {
            try {
                return Nearby(Store.app).state(vin).also { Log.i("Car", "reading: over the open Bluetooth connection") }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("Car", "reading over Bluetooth failed, asking Tesla: ${e.message}")
            }
        }
        return link.state(vin)
    }

    private suspend fun read() = take(state())

    private var glancing: kotlinx.coroutines.Job? = null
    private var screenOn = false
    private val glanceNow = Channel<Unit>(Channel.CONFLATED)

    /** Called when the phone key connects to the car: sync right away if the app is on screen. */
    fun bleConnected(vin: String) {
        if (!demo && screenOn && vin == Store.vin) glanceNow.trySend(Unit)
    }

    /**
     * While the app is on screen and a Bluetooth connection to the car is open, looks at the car every few
     * seconds, so that what is changed in the car shows here without asking. Only over Bluetooth, which is
     * free; never through Tesla, and never waking a sleeping car. Unchanged readings do not redraw the screen.
     */
    fun onScreen(on: Boolean) {
        screenOn = on
        glancing?.cancel()
        while (glanceNow.tryReceive().isSuccess) {}
        if (!on) return
        glancing = scope.launch {
            var immediate = Bluetooth.connected(Store.vin) && nowSeconds() - readAt >= 2
            while (true) {
                if (!immediate) {
                    withTimeoutOrNull(GLANCE_MS) { glanceNow.receive() }
                }
                immediate = false
                val vin = Store.vin
                if (demo || unset || busy != null || !Store.bluetoothAdded || !Bluetooth.connected(vin)) continue
                val before = settled
                try {
                    val r = Nearby(Store.app).state(vin, whole = false)
                    // A command sent meanwhile knows better than a look that began before it.
                    if (busy == null && settled == before && confirming?.isActive != true) take(r, quiet = true)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.i("Car", "glance failed: ${e.message}")
                }
            }
        }
    }

    private const val GLANCE_MS = 3_000L
    private const val TRUNK_CONFIRM_MS = 8_500L
    private const val TRUNK_GUARD_MS = 10_000L
    private const val TRUNK_MOTION_MAX_MS = 12_000L

    private var trunkGuard: kotlinx.coroutines.Job? = null
    private var guardedTrunkMotion = TrunkMotion.NONE
    private var trunkSawMotion = false

    private fun clearTrunkGuard() {
        trunkGuard?.cancel()
        trunkGuard = null
        guardedTrunkMotion = TrunkMotion.NONE
        trunkSawMotion = false
    }

    private fun startTrunkGuard(timeoutMs: Long, motion: TrunkMotion) {
        trunkGuard?.cancel()
        trunkGuard = scope.launch {
            delay(timeoutMs)
            guardedTrunkMotion = TrunkMotion.NONE
            trunkSawMotion = false
            if (car?.trunkMotion == motion) {
                car = car?.copy(trunkMotion = TrunkMotion.NONE)
            }
        }
    }

    /**
     * Reconciles a reading against the short post-command trunk motion guard so a stale pre-motion frame
     * cannot re-enable the trunk button mid-move, while VCSEC motion or arrival clears the guard cleanly.
     */
    private fun applyTrunkGuard(read: CarState): CarState {
        if (read.trunkMotion != TrunkMotion.NONE) {
            if (guardedTrunkMotion != TrunkMotion.NONE) trunkSawMotion = true
            // Safety fallback so a BLE drop mid-move can never leave the trunk button stuck disabled.
            startTrunkGuard(TRUNK_MOTION_MAX_MS, read.trunkMotion)
            return read
        }
        val guarded = guardedTrunkMotion
        if (guarded == TrunkMotion.NONE) {
            trunkGuard?.cancel()
            trunkGuard = null
            return read
        }
        val reached = (guarded == TrunkMotion.CLOSING && read.trunkOpen == false) ||
            (guarded == TrunkMotion.OPENING && read.trunkOpen == true)
        if (trunkSawMotion || reached) {
            clearTrunkGuard()
            return read
        }
        return read.copy(trunkOpen = true, trunkMotion = guarded)
    }

    private fun afterCommand(command: Command) {
        if (command == Command.Trunk && !demo) {
            val motion = if (car?.trunkOpen == true) TrunkMotion.CLOSING else TrunkMotion.OPENING
            guardedTrunkMotion = motion
            trunkSawMotion = false
            // Keep trunkOpen=true while moving so the visual does not flicker shut-open-shut before VCSEC confirms.
            car = car?.copy(trunkOpen = true, trunkMotion = motion)
            startTrunkGuard(TRUNK_GUARD_MS, motion)
        } else {
            car = car?.after(command)
        }
    }

    private fun take(r: Reading, quiet: Boolean = false) {
        if (!demo && !quiet) {
            // What was and was not in the reading, never the values: enough to see why something shows as a dash.
            fun has(o: org.json.JSONObject?) = "vin=${o?.has("vin")} odometer=${o?.optJSONObject("vehicle_state")?.has("odometer")} blocks=${o?.keys()?.asSequence()?.filter { o.optJSONObject(it) != null }?.joinToString(",")}"
            Log.i("Car", "reading: asleep=${r.asleep} new[${has(r.data)}] stored[${has(Store.reading()?.first)}]")
        }
        if (r.asleep && !demo) carryOver(r.data, Store.reading()?.first)
        val read = shown(r.data)
        read.position?.let { place(it) }
        val next = applyTrunkGuard(read.copy(position = null))
        val unchanged = quiet && next == car && r.asleep == asleep && fetchedAt != null && r.at - fetchedAt!! < 60
        readAt = nowSeconds()
        if (unchanged) return
        if (!demo) {
            Store.saveReading(r.data, r.at)
            ChargeWatch.follow(Store.app, read)
        }
        // The position lives on its own, so that a reading with and without one still compare equal.
        car = next
        fetchedAt = r.at
        asleep = r.asleep
    }

    private var confirming: kotlinx.coroutines.Job? = null

    /**
     * A few seconds after a command, reads the car once to show what it really did. This happens quietly:
     * the controls are free again as soon as the car has answered the command itself, and a new command or
     * reading simply replaces this one.
     */
    private fun confirmLater(delayMs: Long = 4_000) {
        confirming?.cancel()
        confirming = scope.launch {
            if (delayMs > 0) delay(delayMs)
            val free = demo || nearbyOnly || Bluetooth.connected(Store.vin)
            // Near the monthly budget, a Fleet read would only return Tesla's old cached copy.
            if (!free && !Usage.allows(Usage.Kind.READ)) return@launch
            try {
                val r = state()
                // Never overwrite what an awake car just reported with an older cached snapshot.
                if (!r.asleep || free) take(r)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("Car", "reading after a command failed: $e")
            }
        }
    }

    private fun attempt(label: String, command: Command? = null, work: suspend () -> Unit) {
        if (busy != null) return
        confirming?.cancel()
        busy = label
        pending = command
        problem = null
        working = scope.launch {
            // A command ends in a buzz either way; readings are silent.
            var failed = true
            try {
                work()
                failed = false
            } catch (e: Asleep) {
                asleep = true
            } catch (e: SignedOut) {
                signedOut = true
            } catch (e: CarError) {
                problem = e.message
            } catch (e: IOException) {
                problem = "No connection"
            } catch (e: Exception) {
                Log.e("Car", "unexpected", e)
                problem = "Something went wrong"
            } finally {
                busy = null
                pending = null
                if (!forced && wantsNearby() != nearbyOnly) pick()
                if (command != null) {
                    settled++
                    if (!demo) if (failed) Feedback.failed() else Feedback.done()
                }
            }
        }
    }

    /** Whether [command] could go over Bluetooth from this phone: locks, trunks and starting, once the key is on the car. */
    private fun nearbyCan(command: Command) = !demo && Store.bluetoothAdded && Bluetooth.granted(Store.app) &&
        command.encode().domain == Domain.DOMAIN_VEHICLE_SECURITY

    /** Something done over Bluetooth, shown in the status line like everything else. */
    fun nearby(label: String, command: Command? = null, work: suspend () -> Unit) = attempt(label, command, work)

    /** Called when the car has just taken this phone's key: with Bluetooth alone, that is when there is first something to read. */
    fun keyAdded() {
        if (wantsNearby() != nearbyOnly) pick()
        if (nearbyOnly) confirmLater()
    }

    /**
     * The car's own word on its locks and doors, heard over Bluetooth while the phone key is connected. It
     * goes over the last reading, so the lock on the screen follows the car when a handle unlocks it. May
     * arrive when the app has no screen open, in which case only the stored reading changes.
     */
    fun heard(vin: String, status: Vcsec.VehicleStatus) {
        if (demo || vin != Store.vin) return
        val earlier = Store.reading() ?: return
        val before = car ?: shown(earlier.first).copy(position = null)
        val json = nearJson(vin, status, null, earlier.first)
        val next = applyTrunkGuard(shown(json).copy(position = null))
        val changed = next != before
        if (changed) {
            Store.saveReading(json, earlier.second)
            if (car != null) car = next
        }
        val nowAsleep = status.vehicleSleepStatus == Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_ASLEEP
        val nowAwake = status.vehicleSleepStatus == Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_AWAKE
        if (nowAsleep) asleep = true
        // When the car wakes or changes state while the app is open, read infotainment right away.
        if (screenOn && nowAwake && (asleep || changed)) glanceNow.trySend(Unit)
        // Only ask for GPS when the car is awake and something actually changed (or we have no position yet);
        // asking while asleep or on repeated locked ticks wastes GATT traffic during walk-up.
        if (nowAwake && (changed || position == null)) notePlace(vin)
    }

    /**
     * Takes a new position. If nothing says what the place is called, and the car has not moved, the name
     * found before is kept; otherwise the phone's own address lookup is asked, where the phone has one.
     */
    private fun place(found: Position) {
        val before = position
        val same = before != null && Math.abs(before.latitude - found.latitude) < 0.0003 && Math.abs(before.longitude - found.longitude) < 0.0003
        val named = if (found.name == null && same) found.copy(name = before?.name) else found
        position = named
        if (!demo) Store.savePosition(named)
        if (named.name != null || demo || !android.location.Geocoder.isPresent()) return
        scope.launch {
            val name = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    @Suppress("DEPRECATION")
                    android.location.Geocoder(Store.app).getFromLocation(named.latitude, named.longitude, 1)?.firstOrNull()
                        ?.let { a -> listOfNotNull(a.featureName?.takeIf { it != a.subThoroughfare }, a.thoroughfare, a.locality).distinct().take(2).joinToString(", ") }
                }.getOrNull()
            }
            if (!name.isNullOrBlank() && position == named) {
                position = named.copy(name = name)
                Store.savePosition(named.copy(name = name))
            }
        }
    }

    private var placing: kotlinx.coroutines.Job? = null
    private var placedAt = 0L

    /**
     * Asks the car where it is, over Bluetooth, a moment after it reports a lock or a door changing: that is
     * when someone is arriving or leaving, so the answer is where the car is parked. It costs nothing and
     * needs no Tesla account. A position from Tesla, when there is one, is kept in the same place; whichever
     * is newer shows.
     */
    private fun notePlace(vin: String) {
        // Let an already-pending position check finish instead of cancelling it on the next status frame.
        if (placing?.isActive == true) return
        if (nowSeconds() - placedAt < 30) return
        placing = scope.launch {
            // Let the doors finish, and do not ask more than a couple of times a minute.
            delay(3_000)
            if (nowSeconds() - placedAt < 30 || !Bluetooth.connected(vin)) return@launch
            try {
                val at = Bluetooth.position(Store.app, vin) ?: return@launch
                placedAt = nowSeconds()
                if (position?.let { it.at > at.at } == true) return@launch
                place(at)
                Log.i("Car", "position: read over Bluetooth")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("Car", "position over Bluetooth failed: ${e.message}")
            }
        }
    }

    /**
     * Sets the app's schedule of [kind] in the car and remembers it. The car ties a schedule to a place, so it
     * needs to be known where the car is; that is the only thing a position is ever sent anywhere for, and it
     * goes to the car itself.
     */
    fun plan(kind: Timed, schedule: Schedule) {
        val at = position
        if (at == null) {
            report("Open Location and update it first: the car ties a schedule to where it is parked")
            return
        }
        val command = Command.Plan(kind, schedule, at.latitude, at.longitude)
        attempt("Sending to the car", command) {
            Usage.commanding = true
            try {
                carryOut(command)
                if (!demo) Store.saveSchedule(kind, schedule)
            } finally {
                Usage.commanding = false
            }
        }
    }

    /** Puts a message in the status line. */
    fun report(message: String) {
        problem = message
    }

    /** Reads the car. A sleeping car is left asleep unless [wake] is set. */
    fun refresh(wake: Boolean = false) = attempt(if (wake) "Waking the car" else "Reading the car") {
        clearTrunkGuard()
        if (wake) {
            if (!link.wake(vin())) throw CarError("The car did not wake")
            busy = "Reading the car"
        }
        read()
    }

    /** Sends [command], waking the car first if it has to. */
    fun run(command: Command) {
        if (command == Command.Trunk && car?.trunkMotion != null && car?.trunkMotion != TrunkMotion.NONE) return
        attempt("Sending to the car", command) {
            Usage.commanding = true
            try {
                carryOut(command)
            } finally {
                Usage.commanding = false
            }
        }
    }

    /** Whether [e] means the request never left: no name found, nothing listening, or no connection made in time. */
    private fun neverSent(e: IOException) = e is java.net.UnknownHostException || e is java.net.ConnectException ||
        (e is java.net.SocketTimeoutException && e.message?.contains("connect", ignoreCase = true) == true)

    /**
     * Handles a refusal from the car itself. Returns true when the refusal means the car is already in the
     * requested state (such as `"already closed"` after a stale cached reading), updating the screen immediately
     * instead of getting stuck. Either way, an awake car is quietly re-read so stale state clears.
     */
    private fun handleRefused(command: Command, security: Boolean, e: Refused): Boolean {
        if (!security) asleep = false
        if (command.alreadySo(e.reason)) {
            car = car?.after(command)
            confirmLater(1_500)
            return true
        }
        if (!asleep || nearbyOnly || Bluetooth.connected(Store.vin)) confirmLater(1_500)
        return false
    }

    private suspend fun carryOut(command: Command) {
        val vin = vin()
        // Bluetooth first where the car takes it: it is free, needs no signal and does not wake anything at
        // Tesla. Only a car that was never reached is then tried through Tesla, so nothing is ever sent twice.
        // Not when the car was just looked for and not heard: then the wait would be for nothing.
        // What the car's security system handles (locks, trunks, starting) is tried whenever the car may be
        // near. Everything else goes to its main computer, and only over a connection that is already open.
        val security = command.encode().domain == Domain.DOMAIN_VEHICLE_SECURITY
        val triedNearby = !nearbyOnly && !demo && Store.bluetoothAdded && Bluetooth.granted(Store.app) &&
            if (security) !Bluetooth.away else Bluetooth.connected(vin)
        if (triedNearby) {
            busy = "Trying Bluetooth"
            try {
                try {
                    Bluetooth.send(Store.app, vin, command, quick = true)
                } catch (e: Asleep) {
                    // Waking over Bluetooth costs nothing, unlike a wake through Tesla.
                    busy = "Waking the car"
                    if (!Bluetooth.wake(Store.app, vin)) throw CarError("The car did not wake")
                    asleep = false
                    busy = "Sending to the car"
                    Bluetooth.send(Store.app, vin, command, quick = true)
                }
                asleep = false
                afterCommand(command)
                // The connection is open now, so the look afterwards is free too.
                if (command != Command.Flash && command != Command.Honk && command != Command.Start) confirmLater()
                return
            } catch (e: NotReached) {
                Log.i("Car", "bluetooth first: ${e.message}")
                busy = "Sending to the car"
            } catch (e: Refused) {
                if (handleRefused(command, security, e)) return
                throw e
            } catch (e: CarError) {
                // A command that only sets a value can safely go through Tesla as well. One that flips or
                // steps what is there cannot, as the car may have acted on the first.
                if (security || !command.repeatable) throw e
                Log.i("Car", "bluetooth first failed, sending through Tesla: ${e.message}")
                busy = "Sending to the car"
            }
        }
        suspend fun wake() {
            busy = "Waking the car"
            if (!link.wake(vin)) throw CarError("The car did not wake")
            asleep = false
            busy = "Sending to the car"
        }
        try {
            // A command to a sleeping car is refused and still billed, so a car known to be asleep is woken first.
            if (asleep) wake()
            try {
                link.send(vin, command)
            } catch (e: Asleep) {
                wake()
                link.send(vin, command)
            }
        } catch (e: Refused) {
            if (handleRefused(command, security, e)) return
            throw e
        } catch (e: java.io.IOException) {
            if (neverSent(e)) {
                // Never reaching Tesla is plain: nothing was sent. If this phone's Bluetooth key is on the car
                // and the command is one the car takes over Bluetooth, that is the way through with no signal.
                if (triedNearby || nearbyOnly || !nearbyCan(command)) throw e
                busy = "No signal. Trying Bluetooth"
                try {
                    Bluetooth.send(Store.app, vin, command)
                } catch (r: Refused) {
                    if (handleRefused(command, security, r)) return
                    throw r
                }
                afterCommand(command)
                return
            }
            // No answer does not mean nothing happened. Show what the car is really doing, and never resend.
            busy = "Reading the car"
            runCatching { read() }
            throw CarError("No answer. The car may still have acted.")
        }
        asleep = false
        afterCommand(command)
        val confirmMs = if (command == Command.Trunk && !demo && !Bluetooth.connected(vin)) TRUNK_CONFIRM_MS else 4_000L
        if (command != Command.Flash && command != Command.Honk && command != Command.Start) confirmLater(confirmMs)
    }
}
