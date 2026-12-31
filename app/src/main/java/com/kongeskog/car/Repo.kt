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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The active vehicle the app shows, and everything in progress on it. All state changes happen on the main thread. */
object Repo {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var working: Job? = null
    private var looking: Job? = null
    private var fleetSyncJob: Job? = null
    private var alertsJob: Job? = null
    private lateinit var link: CarLink

    /** True when the demo cars were asked for at launch on a phone that is set up with real ones. */
    private var forced = false

    /** True when the made-up demo cars were asked for at launch, for screenshots. Never shown otherwise. */
    var demo by mutableStateOf(false)
        private set

    /** Active demo VIN while [demo] is true; never touches [Store]. */
    var demoVin by mutableStateOf(Demo.VIN_3)
        private set

    private val demoModelOverrides = mutableMapOf<String, CarModel>()

    var car by mutableStateOf<CarState?>(null)
        private set

    /** When [car] was read from the car, in epoch seconds. */
    var fetchedAt by mutableStateOf<Long?>(null)
        private set
    var asleep by mutableStateOf(false)
        private set

    /** Where the active car last said it was. Kept through sleep, when Tesla's saved copy has no position. */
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

    /** In-memory cache of `recent_alerts` per VIN so revisiting the Alerts page does not re-bill. */
    private val alertsCache = mutableMapOf<String, List<VehicleAlert>>()

    /** Loaded alerts for the active car; null until fetched on demand. */
    var alerts by mutableStateOf<List<VehicleAlert>?>(null)
        private set
    var alertsLoading by mutableStateOf(false)
        private set
    var alertsError by mutableStateOf<String?>(null)
        private set

    /** True when the active car is reached over Bluetooth alone: no Fleet access for this VIN, or credit is spared. */
    var nearbyOnly by mutableStateOf(false)
        private set

    /** True while the active car is a Fleet car that is being left alone because the month's credit is nearly used. */
    val sparing get() = nearbyOnly && Store.isFleetCar(activeVin())

    /** The VIN currently shown on screen (demo VIN in demo mode, otherwise [Store.vin]). */
    fun activeVin(): String = if (demo) demoVin else Store.vin

    /**
     * Bluetooth alone is used when the active vehicle is not on a configured Tesla Fleet account (either no
     * account is set up, or this vehicle was added manually by VIN in a hybrid setup), or when the account's
     * monthly credit is nearly gone and this phone is a key for the car.
     */
    private fun wantsNearby(vin: String = activeVin()): Boolean {
        if (forced || vin.isBlank()) return false
        if (!Store.isFleetCar(vin)) return true
        return Store.bluetoothAtLimit && Store.bluetoothAdded(vin) && Usage.nearLimit
    }

    private fun fleetClient(): Fleet = Fleet(
        BuildConfig.API_BASE,
        Store.commandKey.takeIf { it.isNotBlank() }?.let { runCatching { CommandKey.parse(it) }.getOrNull() },
        onVehicleAccessError = {
            fleetSyncedAt = 0L
            scope.launch { syncFleetCarsQuietly() }
        },
    )

    /** Chooses how the active car is reached. What is on the screen stays. */
    private fun pick() {
        demo = forced
        val vin = if (forced) demoVin else Store.vin
        nearbyOnly = wantsNearby(vin)
        unset = !forced && Store.clientId.isBlank() && Store.savedCars.isEmpty()
        link = when {
            // A phone that is not set up has no car to reach; the made-up one stands in and is never read.
            demo || unset -> if (::link.isInitialized && link is Demo && demo) link else Demo()
            nearbyOnly -> Nearby(Store.app)
            else -> fleetClient()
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

    /** A reading as the screens show it, with resolved display name, model, and units in force. */
    private fun shown(o: org.json.JSONObject): CarState {
        val read = parseState(o)
        val (miles, fahrenheit, psi) = units(read.takeIf { o.has("gui_settings") })
        val v = read.vin.ifBlank { activeVin() }
        val hasRawName = !o.optJSONObject("vehicle_state")?.optString("vehicle_name").isNullOrBlank() ||
            !o.optString("display_name").isNullOrBlank()
        val resolvedName = if (demo) {
            read.name
        } else {
            val saved = Store.savedCar(v)
            saved?.customName?.takeIf { it.isNotBlank() }
                ?: (if (hasRawName) read.name else null)
                ?: saved?.displayName
                ?: "Car"
        }
        val resolvedModel = if (demo) {
            demoModelOverrides[v] ?: read.model
        } else {
            Store.savedCar(v)?.resolvedModel(read.model) ?: read.model
        }
        val resolvedInService = if (o.has("in_service")) read.inService else (!demo && Store.savedCar(v)?.inService == true)
        return read.copy(
            name = resolvedName,
            model = resolvedModel,
            inService = resolvedInService,
            miles = miles,
            fahrenheit = fahrenheit,
            psi = psi,
        )
    }

    /** Updates on-screen display name/model immediately after an edit, with no network or BLE traffic. */
    fun refreshDisplay() {
        val v = activeVin()
        if (demo) {
            car = car?.let { c -> c.copy(model = demoModelOverrides[v] ?: c.model) }
            return
        }
        val saved = Store.savedCar(v)
        val stored = Store.reading(v)
        if (stored != null) {
            val updated = shown(stored.first).copy(position = null, trunkMotion = car?.trunkMotion ?: TrunkMotion.NONE)
            car = updated
        } else if (car != null && saved != null) {
            car = car?.copy(name = saved.displayName, model = saved.resolvedModel(car?.model), inService = saved.inService)
        }
    }

    /** Current temporary model override for [vin] in demo mode, or null for Auto. */
    fun demoModelOverride(vin: String): CarModel? = demoModelOverrides[vin]

    /** Sets or clears a temporary model override in demo mode (for previewing all 7 models). Never touches [Store]. */
    fun setDemoModel(vin: String, model: CarModel?, fallback: CarModel) {
        if (!demo) return
        if (model == null) demoModelOverrides.remove(vin) else demoModelOverrides[vin] = model
        if (vin == demoVin) car = car?.copy(model = model ?: fallback)
    }

    /** Chooses the units in the app and shows the car in them at once. */
    fun chooseUnits(miles: Boolean, fahrenheit: Boolean, psi: Boolean) {
        Store.saveUnits(miles, fahrenheit, psi)
        car = car?.copy(miles = miles, fahrenheit = fahrenheit, psi = psi)
    }

    /** Also called when the credentials or the active car change in settings. */
    fun init(forceDemo: Boolean = forced) {
        working?.cancel()
        confirming?.cancel()
        looking?.cancel()
        alertsJob?.cancel()
        clearTrunkGuard()
        busy = null
        pending = null
        alertsLoading = false
        alertsError = null
        val wasDemo = forced
        forced = forceDemo
        if (forceDemo && !wasDemo) {
            demoVin = Demo.VIN_3
            demoModelOverrides.clear()
        }
        Usage.init()
        pick()
        car = null
        fetchedAt = null
        asleep = false
        problem = null
        val vin = activeVin()
        position = if (demo || unset) null else Store.position(vin)
        alerts = alertsCache[vin]
        if (demo) {
            cars = listOf(CarRef(Demo.VIN_3, "Demo"), CarRef(Demo.VIN_Y, "Demo Y"))
        } else {
            cars = Store.savedCars.map { CarRef(it.vin, it.displayName, it.inService, it.loaner) }
        }
        if (!demo && !unset) Store.reading(vin)?.let { (o, at) ->
            car = shown(o).copy(position = null, trunkMotion = TrunkMotion.NONE)
            fetchedAt = at
        }
    }

    /** When the Tesla account's vehicle list was last synced, in epoch seconds. */
    @Volatile private var fleetSyncedAt = 0L

    /** Called after a fresh in-app Tesla sign-in so the vehicle list is synced right away. */
    fun onSignedIn() {
        fleetSyncedAt = 0L
        init()
        resume()
    }

    /** Reconciles [Repo] after [Store.syncFleetCars] runs, handling removed active cars and Bluetooth->Fleet promotion. */
    private fun afterFleetSync(beforeVin: String, beforeNearby: Boolean, inAttempt: Boolean) {
        cars = Store.savedCars.map { CarRef(it.vin, it.displayName, it.inService, it.loaner) }
        val vinChanged = Store.vin != beforeVin
        val modeChanged = wantsNearby() != beforeNearby
        when {
            vinChanged -> {
                val apply = {
                    init()
                    if (screenOn) onScreen(true)
                    resume()
                }
                if (inAttempt) scope.launch { apply() } else apply()
            }
            modeChanged -> {
                pick()
                refreshDisplay()
                if (!nearbyOnly && !signedOut && pending == null) {
                    if (inAttempt) {
                        scope.launch { refresh() }
                    } else {
                        working?.cancel()
                        busy = null
                        refresh()
                    }
                }
            }
            else -> refreshDisplay()
        }
    }

    /** Quietly syncs the Tesla account's vehicle list (GET /api/1/vehicles is free) so new cars and loaners appear automatically. */
    private fun syncFleetCarsQuietly() {
        if (demo || Store.clientId.isBlank() || Store.refreshToken.isBlank()) return
        if (fleetSyncJob?.isActive == true) return
        val interval = if (Store.savedCars.any { it.inService || it.loaner }) 600L else 3600L
        if (nowSeconds() - fleetSyncedAt < interval && Store.hasFleetCars) return
        fleetSyncJob = scope.launch {
            try {
                val all = fleetClient().cars()
                fleetSyncedAt = nowSeconds()
                val beforeVin = Store.vin
                val beforeNearby = nearbyOnly
                Store.syncFleetCars(all)
                afterFleetSync(beforeVin, beforeNearby, inAttempt = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("Car", "background fleet car list sync skipped: ${e.message}")
            }
        }
    }

    /** Called when the app comes to the front: picks up a login left by the PC, then reads the active car. */
    fun resume() {
        if (forced) return refreshDemo()
        // A new month starts the cost count again, even if the app has been open since the last one.
        Usage.init()
        if (Store.takeDelivery()) {
            fleetSyncedAt = 0L
            init()
        }
        // A new month, credit running low, or recovered credentials can change how the car is reached.
        if (wantsNearby() != nearbyOnly || (signedOut && Store.refreshToken.isNotBlank())) pick()
        if (unset) return
        val vin = Store.vin
        // Keep the Tesla account's car list fresh in the background (free API call).
        // Skip when no VIN is chosen yet: refresh() -> vin() is about to call link.cars() itself.
        if (vin.isNotBlank() && !signedOut && Store.clientId.isNotBlank() && Store.refreshToken.isNotBlank()) {
            syncFleetCarsQuietly()
        }
        // With both ways set up, find out now whether the active car is near, before anything is tapped.
        if (!demo && !nearbyOnly && Store.bluetoothAdded(vin) && looking?.isActive != true) {
            looking = scope.launch { runCatching { Bluetooth.look(Store.app, vin) } }
        }
        if (signedOut) return
        // Bluetooth alone has nothing to read until this phone is a key and may use Bluetooth.
        if (nearbyOnly && (!Store.bluetoothAdded(vin) || !Bluetooth.granted(Store.app))) return
        // Coming back to the same car within a minute shows what is already there.
        if (nowSeconds() - (readAt[vin] ?: 0L) < 60 && car != null) return
        refresh()
    }

    /** A forced demo never touches what the phone has stored. */
    private fun refreshDemo() {
        if (car == null) refresh()
    }

    private suspend fun vin(): String {
        if (demo) return demoVin
        Store.vin.takeIf { it.isNotBlank() }?.let { return it }
        val all = link.cars()
        if (link is Fleet) {
            fleetSyncedAt = nowSeconds()
            Store.syncFleetCars(all)
            cars = Store.savedCars.map { CarRef(it.vin, it.displayName, it.inService, it.loaner) }
            return Store.vin.ifBlank { all[0].vin }
        }
        return all.firstOrNull()?.vin ?: throw CarError("No car configured yet")
    }

    /** Vehicles shown in the Cars switcher (demo cars in demo mode; kept synced with [Store.savedCars] otherwise). */
    var cars by mutableStateOf(listOf<CarRef>())
        private set

    /** Refreshes the Tesla account's vehicle list (always free) and merges it into [Store.savedCars]. */
    fun loadCars() = attempt("Reading the account") {
        if (demo) {
            cars = link.cars()
            return@attempt
        }
        if (Store.clientId.isNotBlank() && Store.refreshToken.isNotBlank()) {
            val all = fleetClient().cars()
            fleetSyncedAt = nowSeconds()
            val beforeVin = Store.vin
            val beforeNearby = nearbyOnly
            Store.syncFleetCars(all)
            afterFleetSync(beforeVin, beforeNearby, inAttempt = true)
        } else {
            cars = Store.savedCars.map { CarRef(it.vin, it.displayName, it.inService, it.loaner) }
        }
    }

    /** Switches the active vehicle. Cancels any in-flight read, never wipes other cars' cached state or alarms. */
    fun choose(vin: String) {
        if (pending != null) return
        val clean = vin.trim().uppercase()
        if (clean.isBlank() || clean == activeVin()) return
        if (demo) {
            working?.cancel()
            confirming?.cancel()
            alertsJob?.cancel()
            clearTrunkGuard()
            busy = null
            problem = null
            alertsLoading = false
            alertsError = null
            demoVin = clean
            car = null
            fetchedAt = null
            asleep = false
            position = null
            alerts = alertsCache[clean]
            refresh()
            return
        }
        Store.chooseCar(clean)
        init()
        if (screenOn) onScreen(true)
        resume()
    }

    fun choose(car: CarRef) = choose(car.vin)

    /** Asks Tesla whether the app's key is on the active car. Free, and wakes nothing. */
    fun checkPaired() = attempt("Asking Tesla") {
        val fleet = (link as? Fleet) ?: if (Store.isFleetCar(activeVin())) fleetClient() else return@attempt
        if (!fleet.askPaired(vin())) throw CarError("Tesla says the key is not on the car yet")
    }

    /** Forgets the sign-in on this phone. Manual and Bluetooth-paired vehicles remain available over Bluetooth. */
    fun signOut() {
        fleetSyncJob?.cancel()
        alertsJob?.cancel()
        alertsCache.clear()
        fleetSyncedAt = 0L
        Store.savedCars.filter { it.fromFleet }.forEach { ChargeWatch.cancel(Store.app, it.vin) }
        Store.signIn("", byUser = true)
        init()
        PhoneKeyService.sync(Store.app)
    }

    /** Loads recent diagnostic alerts for the active car on demand (never in background or on Home). */
    fun loadAlerts(force: Boolean = false) {
        val targetVin = activeVin()
        if (targetVin.isBlank()) return
        if (!force && targetVin in alertsCache) {
            alerts = alertsCache[targetVin]
            alertsError = null
            return
        }
        if (alertsLoading) return
        alertsJob?.cancel()
        alertsLoading = true
        alertsError = null
        alertsJob = scope.launch {
            try {
                val list = when {
                    demo -> link.alerts(targetVin)
                    Store.isFleetCar(targetVin) -> fleetClient().alerts(targetVin)
                    else -> emptyList()
                }
                alertsCache[targetVin] = list
                if (targetVin == activeVin()) {
                    alerts = list
                    alertsError = null
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: SignedOut) {
                signedOut = true
                if (targetVin == activeVin()) alertsError = "Sign in to your Tesla account"
            } catch (e: CarError) {
                if (targetVin == activeVin()) alertsError = e.message
            } catch (e: IOException) {
                if (targetVin == activeVin()) alertsError = "No connection"
            } catch (e: Exception) {
                Log.e("Car", "alerts failed", e)
                if (targetVin == activeVin()) alertsError = "Could not load alerts"
            } finally {
                if (targetVin == activeVin()) alertsLoading = false
            }
        }
    }

    /** True when the phone has not been set up: no Tesla account and no saved vehicles. The welcome page shows. */
    var unset by mutableStateOf(false)
        private set

    /** When each car was last read, in epoch seconds, keyed by VIN. */
    private val readAt = mutableMapOf<String, Long>()

    /**
     * Reads the active car. With a Tesla account, a connection that is already open to the car is used instead of
     * Tesla's servers: it is free, it is the car itself answering, and it never wakes anything. If that
     * fails, Tesla is asked as usual.
     */
    private suspend fun state(): Reading {
        val vin = vin()
        val servicing = car?.inService == true || Store.savedCar(vin)?.inService == true
        // When Tesla marks the car in service, check Fleet so clearing service status is picked up promptly.
        if (!demo && !nearbyOnly && !servicing && Store.bluetoothAdded(vin) && Bluetooth.connected(vin)) {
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

    private var glancing: Job? = null
    private var screenOn = false
    private val glanceNow = Channel<Unit>(Channel.CONFLATED)

    /** Called when the phone key connects to [vin]: sync right away if the app is on screen showing [vin]. */
    fun bleConnected(vin: String) {
        if (!demo && screenOn && vin == Store.vin) glanceNow.trySend(Unit)
    }

    /**
     * While the app is on screen and a Bluetooth connection to the active car is open, looks at the car every few
     * seconds, so that what is changed in the car shows here without asking. Only over Bluetooth, which is
     * free; never through Tesla, and never waking a sleeping car. Unchanged readings do not redraw the screen.
     */
    fun onScreen(on: Boolean) {
        screenOn = on
        glancing?.cancel()
        while (glanceNow.tryReceive().isSuccess) {}
        if (!on) return
        glancing = scope.launch {
            val initialVin = Store.vin
            var immediate = !demo && Bluetooth.connected(initialVin) && nowSeconds() - (readAt[initialVin] ?: 0L) >= 2
            while (true) {
                if (!immediate) {
                    val waitMs = if (car?.locked == true && confirming?.isActive != true) GLANCE_LOCKED_MS else GLANCE_MS
                    withTimeoutOrNull(waitMs) { glanceNow.receive() }
                }
                immediate = false
                val vin = Store.vin
                if (demo || unset || busy != null || !Store.bluetoothAdded(vin) || !Bluetooth.connected(vin)) continue
                val before = settled
                try {
                    val r = Nearby(Store.app).state(vin, whole = false)
                    // A command sent meanwhile, or a car switch meanwhile, knows better than an earlier look.
                    if (vin == Store.vin && busy == null && settled == before && confirming?.isActive != true) take(r, quiet = true)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.i("Car", "glance failed: ${e.message}")
                }
            }
        }
    }

    private const val GLANCE_MS = 3_000L
    private const val GLANCE_LOCKED_MS = 12_000L
    private const val TRUNK_CONFIRM_MS = 8_500L
    private const val TRUNK_GUARD_MS = 10_000L
    private const val TRUNK_MOTION_MAX_MS = 12_000L

    private var trunkGuard: Job? = null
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
        val rVin = r.data.optString("vin").ifBlank { activeVin() }
        // Ignore stale in-flight reading if the user already switched to another vehicle.
        if (rVin != activeVin()) return
        if (!demo && !quiet) {
            // What was and was not in the reading, never the values: enough to see why something shows as a dash.
            fun has(o: org.json.JSONObject?) = "vin=${o?.has("vin")} odometer=${o?.optJSONObject("vehicle_state")?.has("odometer")} blocks=${o?.keys()?.asSequence()?.filter { o.optJSONObject(it) != null }?.joinToString(",")}"
            Log.i("Car", "reading: asleep=${r.asleep} new[${has(r.data)}] stored[${has(Store.reading(rVin)?.first)}]")
        }
        if (r.asleep && !demo) carryOver(r.data, Store.reading(rVin)?.first)
        val read = shown(r.data)
        read.position?.let { place(rVin, it) }
        val next = applyTrunkGuard(read.copy(position = null))
        val unchanged = quiet && next == car && r.asleep == asleep && fetchedAt != null && r.at - fetchedAt!! < 60
        readAt[rVin] = nowSeconds()
        if (unchanged) return
        if (!demo) {
            Store.saveReading(rVin, r.data, r.at)
            if (r.data.has("in_service")) Store.setInService(rVin, read.inService)
            ChargeWatch.follow(Store.app, read)
        }
        // The position lives on its own, so that a reading with and without one still compare equal.
        car = next
        fetchedAt = r.at
        asleep = r.asleep
    }

    private var confirming: Job? = null

    /**
     * A few seconds after a command, reads the car once to show what it really did. This happens quietly:
     * the controls are free again as soon as the car has answered the command itself, and a new command or
     * reading simply replaces this one.
     */
    private fun confirmLater(delayMs: Long = 4_000) {
        val targetVin = activeVin()
        confirming?.cancel()
        confirming = scope.launch {
            if (delayMs > 0) delay(delayMs)
            if (targetVin != activeVin()) return@launch
            val free = demo || nearbyOnly || Bluetooth.connected(targetVin)
            // Near the monthly budget, a Fleet read would only return Tesla's old cached copy.
            if (!free && !Usage.allows(Usage.Kind.READ)) return@launch
            try {
                val r = state()
                // Never overwrite what an awake car just reported with an older cached snapshot.
                if ((!r.asleep || free) && targetVin == activeVin()) take(r)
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
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Asleep) {
                asleep = true
            } catch (e: SignedOut) {
                if (!forced && wantsNearby() != nearbyOnly) pick()
                if (nearbyOnly) problem = "Tesla account signed out" else signedOut = true
            } catch (e: CarError) {
                val msg = e.message
                problem = if (
                    !demo && nearbyOnly && Store.accountNeedsSignIn &&
                    msg != null && msg.contains("not in Bluetooth range", ignoreCase = true)
                ) {
                    "Tesla account signed out · car not in Bluetooth range"
                } else {
                    msg
                }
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

    /** Whether [command] could go over Bluetooth from this phone to [vin]: locks, trunks and starting, once paired. */
    private fun nearbyCan(vin: String, command: Command) = !demo && Store.bluetoothAdded(vin) && Bluetooth.granted(Store.app) &&
        command.encode().domain == Domain.DOMAIN_VEHICLE_SECURITY

    /** Something done over Bluetooth, shown in the status line like everything else. */
    fun nearby(label: String, command: Command? = null, work: suspend () -> Unit) = attempt(label, command, work)

    /** Called when the car has just taken this phone's key: with Bluetooth alone, that is when there is first something to read. */
    fun keyAdded() {
        if (wantsNearby() != nearbyOnly) pick()
        if (nearbyOnly) confirmLater()
    }

    /**
     * A vehicle's own word on its locks and doors, heard over Bluetooth while the phone key is connected.
     * Updates that vehicle's stored reading even when another vehicle is shown on screen; if [vin] is the
     * active vehicle, updates the live screen too.
     */
    fun heard(vin: String, status: Vcsec.VehicleStatus) {
        if (demo || vin.isBlank()) return
        val isActive = vin == Store.vin
        val earlier = Store.reading(vin)
        val nowAsleep = status.vehicleSleepStatus == Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_ASLEEP
        val nowAwake = status.vehicleSleepStatus == Vcsec.VehicleSleepStatus_E.VEHICLE_SLEEP_STATUS_AWAKE

        var changed = false
        if (earlier != null) {
            val json = nearJson(vin, status, null, earlier.first)
            if (isActive) {
                val before = car ?: shown(earlier.first).copy(position = null)
                val next = applyTrunkGuard(shown(json).copy(position = null))
                changed = next != before
                if (changed) {
                    Store.saveReading(vin, json, earlier.second)
                    if (car != null) car = next
                }
            } else {
                val before = parseState(earlier.first).copy(position = null)
                val next = parseState(json).copy(position = null)
                changed = next != before
                if (changed) Store.saveReading(vin, json, earlier.second)
            }
        }

        if (isActive) {
            if (nowAsleep) asleep = true
            // When the car wakes or changes state while the app is open, read infotainment right away.
            if (screenOn && nowAwake && (asleep || changed)) glanceNow.trySend(Unit)
        }
        // Only ask for GPS when the car is awake and something actually changed (or we have no position yet);
        // asking while asleep or on repeated locked ticks wastes GATT traffic during walk-up.
        val knownPos = if (isActive) position else Store.position(vin)
        if (nowAwake && (changed || knownPos == null)) notePlace(vin)
    }

    /**
     * Takes a new position for [vin]. If nothing says what the place is called, and the car has not moved,
     * the name found before is kept; otherwise the phone's own address lookup is asked, where the phone has one.
     */
    private fun place(vin: String, found: Position) {
        val isActive = vin == activeVin()
        val before = if (isActive) position else Store.position(vin)
        val same = before != null && Math.abs(before.latitude - found.latitude) < 0.0003 && Math.abs(before.longitude - found.longitude) < 0.0003
        val named = if (found.name == null && same) found.copy(name = before?.name) else found
        if (isActive) position = named
        if (!demo) Store.savePosition(vin, named)
        if (named.name != null || demo || !android.location.Geocoder.isPresent()) return
        scope.launch {
            val name = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    @Suppress("DEPRECATION")
                    android.location.Geocoder(Store.app).getFromLocation(named.latitude, named.longitude, 1)?.firstOrNull()
                        ?.let { a -> listOfNotNull(a.featureName?.takeIf { it != a.subThoroughfare }, a.thoroughfare, a.locality).distinct().take(2).joinToString(", ") }
                }.getOrNull()
            }
            if (!name.isNullOrBlank()) {
                val withName = named.copy(name = name)
                if (Store.position(vin) == named) Store.savePosition(vin, withName)
                if (vin == activeVin() && position == named) position = withName
            }
        }
    }

    private val placing = mutableMapOf<String, Job>()
    private val placedAt = mutableMapOf<String, Long>()

    /**
     * Asks [vin] where it is, over Bluetooth, a moment after it reports a lock or a door changing: that is
     * when someone is arriving or leaving, so the answer is where the car is parked. It costs nothing and
     * needs no Tesla account.
     */
    private fun notePlace(vin: String) {
        if (placing[vin]?.isActive == true) return
        if (nowSeconds() - (placedAt[vin] ?: 0L) < 30) return
        placing[vin] = scope.launch {
            delay(3_000)
            if (nowSeconds() - (placedAt[vin] ?: 0L) < 30 || !Bluetooth.connected(vin)) return@launch
            placedAt[vin] = nowSeconds()
            try {
                val at = Bluetooth.position(Store.app, vin) ?: return@launch
                val existing = if (vin == Store.vin) position else Store.position(vin)
                if (existing?.let { it.at > at.at } == true) return@launch
                place(vin, at)
                Log.i("Car", "position [$vin]: read over Bluetooth")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.i("Car", "position over Bluetooth failed [$vin]: ${e.message}")
            }
        }
    }

    /**
     * Sets the app's schedule of [kind] in the active car and remembers it. The car ties a schedule to a place,
     * so it needs to be known where the car is; that is the only thing a position is ever sent anywhere for,
     * and it goes to the car itself.
     */
    fun plan(kind: Timed, schedule: Schedule) {
        serviceBlockReason()?.let { reason ->
            problem = reason
            settled++
            if (!demo) Feedback.failed()
            return
        }
        val at = position
        if (at == null) {
            report("Open Location and update it first: the car ties a schedule to where it is parked")
            return
        }
        val targetVin = activeVin()
        val command = Command.Plan(kind, schedule, at.latitude, at.longitude)
        attempt("Sending to the car", command) {
            Usage.commanding = true
            try {
                carryOut(command)
                if (!demo) Store.saveSchedule(kind, schedule, targetVin)
            } finally {
                Usage.commanding = false
            }
        }
    }

    /** Reason commands are blocked while a car is in service or diagnostic Service Mode, or null when allowed. */
    private fun serviceBlockReason(): String? = when {
        car?.inService == true || (!demo && Store.savedCar(activeVin())?.inService == true) -> "Car is in service"
        car?.serviceMode == true -> "Car is in service mode"
        else -> null
    }

    /** Puts a message in the status line. */
    fun report(message: String) {
        problem = message
    }

    /** Reads the active car. A sleeping car is left asleep unless [wake] is set; an in-service car is never woken. */
    fun refresh(wake: Boolean = false) {
        val shouldWake = wake && car?.inService != true && (demo || Store.savedCar(activeVin())?.inService != true)
        attempt(if (shouldWake) "Waking the car" else "Reading the car") {
            clearTrunkGuard()
            if (shouldWake) {
                if (!link.wake(vin())) throw CarError("The car did not wake")
                busy = "Reading the car"
            }
            read()
        }
    }

    /** Sends [command] to the active car, waking it first if it has to. Refuses while the car is in service. */
    fun run(command: Command) {
        if (command == Command.Trunk && car?.trunkMotion != null && car?.trunkMotion != TrunkMotion.NONE) return
        serviceBlockReason()?.let { reason ->
            problem = reason
            settled++
            if (!demo) Feedback.failed()
            return
        }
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
    private fun handleRefused(vin: String, command: Command, security: Boolean, e: Refused): Boolean {
        if (!security) asleep = false
        if (command.alreadySo(e.reason)) {
            car = car?.after(command)
            confirmLater(1_500)
            return true
        }
        if (!asleep || nearbyOnly || Bluetooth.connected(vin)) confirmLater(1_500)
        return false
    }

    private suspend fun carryOut(command: Command) {
        val vin = vin()
        // Bluetooth first where the car takes it: it is free, needs no signal and does not wake anything at
        // Tesla. Only a car that was never reached is then tried through Tesla, so nothing is ever sent twice.
        val security = command.encode().domain == Domain.DOMAIN_VEHICLE_SECURITY
        val triedNearby = !nearbyOnly && !demo && Store.bluetoothAdded(vin) && Bluetooth.granted(Store.app) &&
            if (security) !Bluetooth.away(vin) else Bluetooth.connected(vin)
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
                if (handleRefused(vin, command, security, e)) return
                throw e
            } catch (e: CarError) {
                // Commands that only set a value (including Lock/Unlock) can safely fall back to Tesla.
                // Toggles, steps, and irreversible/timed actions (Trunk, Frunk, Start, Media) never do.
                if (!command.repeatable) throw e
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
            if (handleRefused(vin, command, security, e)) return
            throw e
        } catch (e: java.io.IOException) {
            if (neverSent(e)) {
                // Never reaching Tesla is plain: nothing was sent. If this phone's Bluetooth key is on the car
                // and the command is one the car takes over Bluetooth, that is the way through with no signal.
                if (triedNearby || nearbyOnly || !nearbyCan(vin, command)) throw e
                busy = "No signal. Trying Bluetooth"
                try {
                    Bluetooth.send(Store.app, vin, command)
                } catch (r: Refused) {
                    if (handleRefused(vin, command, security, r)) return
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
