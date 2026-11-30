package com.kongeskog.car

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.outlined.Air
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.ElectricalServices
import androidx.compose.material.icons.outlined.EventSeat
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.EvStation
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import com.mudita.mmd.components.buttons.OutlinedButtonMMD
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Luggage
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Window
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD
import kotlin.math.roundToInt

/**
 * The car straight over Bluetooth, for when there is no signal or no Tesla account. Adding the phone's
 * key takes a key card: ask the car here, tap the card on the console, then check.
 */
@Composable
fun BluetoothScreen(onBack: () -> Unit, onVin: () -> Unit) {
    val context = LocalContext.current
    // With a Tesla account the car is the one chosen there. Without one, its VIN is typed here.
    val typed = Store.clientId.isBlank()
    val vin = Store.vin
    val idle = Repo.busy == null
    var allowed by remember { mutableStateOf(Bluetooth.granted(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = Bluetooth.granted(context) }
    var always by remember { mutableStateOf(PhoneKeyService.always(context)) }
    val askAlways = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        always = PhoneKeyService.always(context)
        PhoneKeyService.sync(context)
    }
    // Setting up is a short sequence, shown one step at a time; a Tesla account already supplies the car.
    val steps = if (typed) 3 else 2
    fun step(n: Int) = "Step ${n + steps - 3} of $steps"
    Column(Modifier.fillMaxSize()) {
        AppBar(if (Store.bluetoothAdded) "Bluetooth" else "Set up Bluetooth", onBack)
        when {
            vin.isBlank() && !typed -> Guide("", "Sign in first", "Sign in to your Tesla account once, so the app knows which car is yours. Then come back here.") {}
            vin.isBlank() -> Guide(step(1), "Which car", "Enter the car's VIN. You can find it on the car's screen under Controls, then Software.") {
                WideButton("Enter VIN", onClick = onVin)
            }
            !allowed -> Guide(
                step(2), "Allow Bluetooth",
                "Android also asks for location, because seeing nearby Bluetooth devices can reveal where you are. Car uses this phone's position only to show how far away the car is, and it never leaves the phone.",
            ) {
                WideButton("Allow", enabled = idle) { ask.launch(Bluetooth.PERMISSIONS) }
            }
            !Store.bluetoothAdded -> Guide(
                step(3), "Add this phone as a key",
                "Sit in the car with a key card.\n\n1. Tap Send request.\n2. Tap the key card on the console, behind the cup holders.\n3. Tap Check.",
            ) {
                // The key card tap is the owner's say-so: the car adds no key without it.
                WideButton("Send request", enabled = idle) {
                    Repo.nearby("Sending the request") {
                        Bluetooth.requestKey(Store.app, Store.vin)
                        Repo.report("Request sent. Tap a key card on the console, then Check.")
                    }
                }
                Spacer(Modifier.height(12.dp))
                WideButton("Check", enabled = idle) {
                    Repo.nearby("Asking the car") {
                        if (!Bluetooth.added(Store.app, Store.vin)) throw CarError("Not added yet. Tap the key card on the console, then Check.")
                        Store.saveBluetoothAdded(true)
                        Repo.keyAdded()
                    }
                }
                if (typed) {
                    Spacer(Modifier.height(12.dp))
                    WideButton("Change VIN", enabled = idle, onClick = onVin)
                }
            }
            else -> {
                LineRow("Phone key on the car") {
                    SmallButton("Forget", idle) {
                        Store.saveBluetoothAdded(false)
                        PhoneKeyService.sync(context)
                    }
                }
                if (typed) LineRow("VIN", onClick = onVin) { Value("…${vin.takeLast(6)}") }
                // Stay connected when near, so the car unlocks when a handle is pulled, as with Tesla's own app.
                SettingRow("Unlock on approach", Store.approach) {
                    Store.saveApproach(it)
                    PhoneKeyService.sync(context)
                }
                // Android only lets a service that came up at boot find the car if location is allowed all the time.
                if (Store.approach && !always) LineRow("Keep working after phone restarts") {
                    SmallButton("Allow") { askAlways.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
                }
                // Against a relayed signal: a phone that has lain still for five minutes does not open a locked car.
                if (Store.approach) SettingRow("Not while phone lies still", Store.approachMoved) { Store.saveApproachMoved(it) }
                // What the service has seen and done, for finding faults.
                if (Store.statusBar && Store.approach) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                        Approach.recent.takeLast(12).reversed().forEach {
                            TextMMD(it, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        StatusLine()
    }
}

/** Which of the account's cars the app shows. Only offered when there is more than one. */
@Composable
fun CarsScreen(onBack: () -> Unit) {
    // Asked once the app is free: a reading may still be under way when the page opens.
    val idle = Repo.busy == null
    LaunchedEffect(idle) { if (idle && Repo.cars.isEmpty()) Repo.loadCars() }
    Column(Modifier.fillMaxSize()) {
        AppBar("Cars", onBack)
        Repo.cars.forEach { car ->
            val chosen = car.vin == Store.vin
            Row(
                Modifier.fillMaxWidth().height(RowHeight).clickable(enabled = Repo.busy == null && !chosen) {
                    Repo.choose(car)
                    onBack()
                }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextMMD(
                    car.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1,
                    fontWeight = if (chosen) FontWeight.Bold else null,
                )
                if (chosen) Icon(Icons.Outlined.Check, "Chosen")
            }
            HorizontalDividerMMD(thickness = 1.dp)
        }
        Spacer(Modifier.weight(1f))
        StatusLine()
    }
}

/** What this phone has asked of Tesla this calendar month, at Tesla's prices, and where the app will stop. */
@Composable
fun CostScreen(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        AppBar("Cost this month", onBack)
        @Composable
        fun line(name: String, kind: Usage.Kind) = LineRow("${Usage.count(kind)} $name") { Value(Usage.cost(kind)) }
        line("live readings", Usage.Kind.READ)
        line("commands", Usage.Kind.COMMAND)
        line("wakes", Usage.Kind.WAKE)
        LineRow("Total", bold = true) { Value(Usage.text()) }
        LineRow("Readings and wakes stop at") { Value("$%.0f".format(Usage.BUDGET - 1)) }
        LineRow("Commands stop at") { Value("$%.0f".format(Usage.BUDGET)) }
        // From the same point on, leave Tesla alone altogether and use Bluetooth until the month turns.
        if (Store.bluetoothAdded) SettingRow("Bluetooth only from $%.0f".format(Usage.BUDGET - 1), Store.bluetoothAtLimit) {
            Store.saveBluetoothAtLimit(it)
            Repo.resume()
        }
        if (Repo.sparing) LineRow("Bluetooth only until next month", bold = true)
    }
}

/**
 * Where the setup with Tesla stands, one line per thing that has to be in place, so that "why does it not
 * work" has an answer on the phone: the developer app, the key that signs commands, the sign-in, the key on
 * the car, and the permission to see where the car is.
 */
@Composable
fun AccountScreen(onBack: () -> Unit, onKeys: () -> Unit, onCost: () -> Unit) {
    val context = LocalContext.current
    val idle = Repo.busy == null
    Column(Modifier.fillMaxSize()) {
        AppBar("Tesla account", onBack)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            // The one part of the app that cannot be done on the phone alone, so it says so before anything else.
            if (Store.clientId.isBlank()) Guide(
                "", "Set up on a computer first",
                "A Tesla account lets the app reach the car from anywhere. Tesla requires a free developer app and a one-time setup from a computer.\n\nThe steps are at github.com/kongeskog/calm-car",
            ) {}
            LineRow("Client ID and secret", onClick = onKeys) { Value(if (Store.clientId.isNotBlank() && Store.hasSecret) "Set" else "Not set") }
            if (!Repo.demo && Store.clientId.isNotBlank()) {
                LineRow("Internet key") { Value(if (Store.hasCommandKey) "On this phone" else "Missing") }
                if (Repo.signedOut) LineRow("Sign-in") { SmallButton("Sign in", idle) { Login.start(context) } }
                else LineRow("Sign-in") { SmallButton("Sign out", idle) { Repo.signOut() } }
                if (!Repo.signedOut) {
                    LineRow(if (Store.paired) "Internet key on the car" else "Internet key not on the car") { SmallButton("Check", idle) { Repo.checkPaired() } }
                    LineRow("Location") { Value(if (Store.locationAllowed) "Allowed" else "Not allowed") }
                    LineRow("Cost this month", onClick = onCost) { Value(Usage.text()) }
                }
            }
        }
        StatusLine()
    }
}

/** Miles or kilometres, percent or range, Fahrenheit or Celsius, psi or bar. Each row shows what is in force; tapping it changes it. */
@Composable
fun UnitsScreen(onBack: () -> Unit) {
    // Read from the car on screen where there is one, so the page always agrees with the rest of the app.
    val car = Repo.car
    val (miles, fahrenheit, psi) = if (car != null) Triple(car.miles, car.fahrenheit, car.psi) else Repo.units()
    Column(Modifier.fillMaxSize()) {
        AppBar("Units", onBack)
        LineRow("Distance") { SmallButton(if (miles) "Miles" else "Kilometres") { Repo.chooseUnits(!miles, fahrenheit, psi) } }
        LineRow("Battery") { SmallButton(if (Store.showRange) (if (miles) "Miles" else "Kilometres") else "Percent") { Store.saveShowRange(!Store.showRange) } }
        LineRow("Temperature") { SmallButton(if (fahrenheit) "°F" else "°C") { Repo.chooseUnits(miles, !fahrenheit, psi) } }
        LineRow("Tire pressure") { SmallButton(if (psi) "psi" else "bar") { Repo.chooseUnits(miles, fahrenheit, !psi) } }
    }
}
