package com.kongeskog.car

import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tesla.generated.universalmessage.UniversalMessage.Domain
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The one car the app shows, and everything in progress on it. All state changes happen on the main thread. */
object Repo {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var link: CarLink

    /** True when the demo car was asked for on a phone that is set up with a real one. */
    private var forced = false

    /** True when the phone has no Tesla credentials, or the demo was asked for, and a made-up car is shown. */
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

    /** Also called when the credentials change in settings. */
    fun init(forceDemo: Boolean = forced) {
        forced = forceDemo
        demo = forced || Store.clientId.isBlank()
        link = if (demo) Demo() else Fleet(
            BuildConfig.API_BASE,
            Store.commandKey.takeIf { it.isNotBlank() }?.let { runCatching { CommandKey.parse(it) }.getOrNull() },
        )
        // The developer app's own token sees no cars on a personal account, so an owner has to sign in.
        signedOut = !demo && Store.refreshToken.isBlank()
        car = null
        fetchedAt = null
        asleep = false
        problem = null
        readAt = 0
        position = if (demo) null else Store.position()
        Usage.init()
        if (!demo) Store.reading()?.let { (o, at) ->
            car = parseState(o)
            fetchedAt = at
        }
    }

    /** Called when the app comes to the front: picks up a login left by the PC, then reads the car. */
    fun resume() {
        if (forced) return refreshDemo()
        // A new month starts the cost count again, even if the app has been open since the last one.
        Usage.init()
        if (Store.takeDelivery()) init()
        if (signedOut) return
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

    /** True when the demo is all there is, because the phone has not been set up. */
    val unset get() = demo && !forced

    /** When the car was last asked, whatever the age of what it answered. */
    private var readAt = 0L

    private suspend fun read() {
        val r = link.state(vin())
        if (r.asleep && !demo) carryOver(r.data, Store.reading()?.first)
        val read = parseState(r.data)
        read.position?.let {
            position = it
            if (!demo) Store.savePosition(it)
        }
        if (!demo) {
            Store.saveReading(r.data, r.at)
            ChargeWatch.follow(Store.app, read)
        }
        // The position lives on its own, so that a reading with and without one still compare equal.
        car = read.copy(position = null)
        fetchedAt = r.at
        asleep = r.asleep
        readAt = nowSeconds()
    }

    private var confirming: kotlinx.coroutines.Job? = null

    /**
     * A few seconds after a command, reads the car once to show what it really did. This happens quietly:
     * the controls are free again as soon as the car has answered the command itself, and a new command or
     * reading simply replaces this one.
     */
    private fun confirmLater() {
        confirming?.cancel()
        confirming = scope.launch {
            delay(4000)
            try {
                read()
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
        scope.launch {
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

    /** Sends [command] straight to the car over Bluetooth. */
    fun runNearby(command: Command) = attempt("Sending over Bluetooth", command) {
        Bluetooth.send(Store.app, Store.vin, command)
        car = car?.after(command)
    }

    /** Puts a message in the status line. */
    fun report(message: String) {
        problem = message
    }

    /** Reads the car. A sleeping car is left asleep unless [wake] is set. */
    fun refresh(wake: Boolean = false) = attempt(if (wake) "Waking the car" else "Reading the car") {
        if (wake) {
            if (!link.wake(vin())) throw CarError("The car did not wake")
            busy = "Reading the car"
        }
        read()
    }

    /** Sends [command], waking the car first if it has to. */
    fun run(command: Command) = attempt("Sending to the car", command) {
        Usage.commanding = true
        try {
            carryOut(command)
        } finally {
            Usage.commanding = false
        }
    }

    /** Whether [e] means the request never left: no name found, nothing listening, or no connection made in time. */
    private fun neverSent(e: IOException) = e is java.net.UnknownHostException || e is java.net.ConnectException ||
        (e is java.net.SocketTimeoutException && e.message?.contains("connect", ignoreCase = true) == true)

    private suspend fun carryOut(command: Command) {
        val vin = vin()
        suspend fun wake() {
            busy = "Waking the car"
            if (!link.wake(vin)) throw CarError("The car did not wake")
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
        } catch (e: java.io.IOException) {
            if (neverSent(e)) {
                // Never reaching Tesla is plain: nothing was sent. If this phone's Bluetooth key is on the car
                // and the command is one the car takes over Bluetooth, that is the way through with no signal.
                if (!nearbyCan(command)) throw e
                busy = "No signal. Trying Bluetooth"
                Bluetooth.send(Store.app, vin, command)
                car = car?.after(command)
                return
            }
            // No answer does not mean nothing happened. Show what the car is really doing, and never resend.
            busy = "Reading the car"
            runCatching { read() }
            throw CarError("No answer. The car may still have acted.")
        }
        asleep = false
        car = car?.after(command)
        confirmLater()
    }
}
