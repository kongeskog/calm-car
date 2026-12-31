package com.kongeskog.car

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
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
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD

/**
 * The active car straight over Bluetooth, for when there is no signal or no Tesla account. Adding the phone's
 * key takes a key card: ask the car here, tap the card on the console, then check. Each vehicle can be paired
 * independently with this phone's key and has its own Unlock on approach toggle.
 */
@Composable
fun BluetoothScreen(onBack: () -> Unit, onAddCar: () -> Unit) {
    val context = LocalContext.current
    val resumed = LocalResumed.current
    val vin = Store.vin
    val activeCar = Store.savedCar(vin)
    val fleetCar = Store.isFleetCar(vin)
    val added = Store.bluetoothAdded(vin)
    val approachOn = Store.approachEnabled(vin)
    val idle = Repo.busy == null
    var allowed by remember(context, resumed) { mutableStateOf(Bluetooth.granted(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { allowed = Bluetooth.granted(context) }
    var always by remember(context, resumed) { mutableStateOf(PhoneKeyService.always(context)) }
    val askAlways = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        always = PhoneKeyService.always(context)
        PhoneKeyService.sync(context, fromForeground = true)
    }
    val restricted = remember(context, resumed) { PhoneKeyService.backgroundRestricted(context) }
    // Setting up is a short sequence, shown one step at a time; a Fleet car already supplies the VIN.
    val steps = if (fleetCar) 2 else 3
    fun step(n: Int) = "Step ${n + steps - 3} of $steps"
    Column(Modifier.fillMaxSize()) {
        AppBar(if (added) "Bluetooth" else "Set up Bluetooth", onBack)
        if (Store.savedCars.size > 1 && activeCar != null) {
            LineRow("Car") { Value(activeCar.displayName) }
        }
        when {
            vin.isBlank() && Store.clientId.isNotBlank() -> Guide(
                "", "Sign in first",
                "Sign in to your Tesla account once, or add a car by VIN to pair over Bluetooth.",
            ) {
                WideButton("Add car by VIN", onClick = onAddCar)
            }
            vin.isBlank() -> Guide(step(1), "Which car", "Enter the car's VIN. You can find it on the car's screen under Controls, then Software.") {
                WideButton("Enter VIN", onClick = onAddCar)
            }
            !allowed -> Guide(
                step(2), "Allow Bluetooth",
                "Android also asks for location, because seeing nearby Bluetooth devices can reveal where you are. Car uses this phone's position only to show how far away the car is, and it never leaves the phone.",
            ) {
                WideButton("Allow", enabled = idle) { ask.launch(Bluetooth.PERMISSIONS) }
            }
            !added -> Guide(
                step(3), "Add this phone as a key",
                "Sit in the car with a key card.\n\n1. Tap Send request.\n2. Tap the key card on the console, behind the cup holders.\n3. Tap Check.",
            ) {
                // The key card tap is the owner's say-so: the car adds no key without it.
                WideButton("Send request", enabled = idle) {
                    Repo.nearby("Sending the request") {
                        Bluetooth.requestKey(Store.app, vin)
                        Repo.report("Request sent. Tap a key card on the console, then Check.")
                    }
                }
                Spacer(Modifier.height(12.dp))
                WideButton("Check", enabled = idle) {
                    Repo.nearby("Asking the car") {
                        if (!Bluetooth.added(Store.app, vin)) throw CarError("Not added yet. Tap the key card on the console, then Check.")
                        Store.setBluetoothAdded(vin, true)
                        Repo.keyAdded()
                    }
                }
            }
            else -> {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    LineRow("Phone key on the car") {
                        SmallButton("Forget", idle) {
                            Store.setBluetoothAdded(vin, false)
                            Bluetooth.drop(vin)
                            PhoneKeyService.sync(context, fromForeground = true)
                        }
                    }
                    if (!fleetCar) LineRow("VIN") { Value("…${vin.takeLast(6)}") }
                    // Stay connected when near, so this car unlocks when a handle is pulled.
                    SettingRow("Unlock on approach", approachOn) {
                        Store.setApproach(vin, it)
                        if (!it) Bluetooth.drop(vin)
                        PhoneKeyService.sync(context, fromForeground = true)
                    }
                    // Restricted battery mode kills PhoneKeyService ~60s after closing Car, breaking both
                    // unlock on approach and walk-away lock until the user sets Battery to Unrestricted.
                    if (Store.approachVins.isNotEmpty() && restricted) {
                        LineRow("Allow background activity", bold = true) {
                            SmallButton("Settings") { openAppSettings(context) }
                        }
                        TextMMD(
                            "Android is restricting Car in the background, so unlock on approach and walk-away lock stop a minute after closing the app. Open Settings → Battery → Unrestricted.",
                            Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        HorizontalDividerMMD(thickness = 1.dp)
                    }
                    // Android only lets a service that came up at boot find cars if location is allowed all the time.
                    if (Store.approachVins.isNotEmpty() && !always) LineRow("Keep working after phone restarts") {
                        SmallButton("Allow") { askAlways.launch(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) }
                    }
                    // Against a relayed signal: a phone that has lain still for five minutes does not open a locked car.
                    if (Store.approachVins.isNotEmpty()) SettingRow("Not while phone lies still", Store.approachMoved) { Store.saveApproachMoved(it) }
                    // What the service has seen and done, for finding faults.
                    if (Store.statusBar && Store.approachVins.isNotEmpty()) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Approach.recent.takeLast(12).reversed().forEach {
                                TextMMD(it, style = MaterialTheme.typography.bodySmall, maxLines = 4)
                            }
                        }
                    }
                }
            }
        }
        if (!added) Spacer(Modifier.weight(1f))
        StatusLine()
    }
}

/**
 * Vehicle switcher and manager: switch active vehicle in one tap, refresh vehicles from a signed-in Tesla
 * account, edit a vehicle's nickname/model, or add a Bluetooth-only vehicle by VIN.
 */
@Composable
fun CarsScreen(
    onBack: () -> Unit,
    onPicked: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (String) -> Unit,
) {
    val activeVin = Repo.activeVin()
    val idle = Repo.busy == null
    val canSyncFleet = !Repo.demo && Store.clientId.isNotBlank() && Store.refreshToken.isNotBlank()
    Column(Modifier.fillMaxSize()) {
        AppBar("Cars", onBack) {
            if (canSyncFleet) {
                IconButton(onClick = { Repo.loadCars() }, enabled = idle) {
                    Icon(Icons.Outlined.Refresh, "Refresh cars")
                }
            }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (Repo.demo) {
                Repo.cars.forEach { car ->
                    val chosen = car.vin == activeVin
                    val model = if (car.vin == Demo.VIN_Y) CarModel.MODEL_Y else CarModel.MODEL_3
                    val battery = if (car.vin == Demo.VIN_Y) "54%" else "72%"
                    CarListRow(
                        title = car.name,
                        subtitle = "${model.shortLabel} · $battery",
                        chosen = chosen,
                        enabled = Repo.pending == null,
                        onSelect = {
                            if (!chosen) Repo.choose(car.vin)
                            onPicked()
                        },
                        onEdit = null,
                    )
                }
            } else {
                Store.savedCars.forEach { saved ->
                    val chosen = saved.vin == activeVin
                    val battery = Store.cachedBattery(saved.vin)?.let { "$it%" }
                    val statusTag = when {
                        saved.inService -> "In service"
                        saved.loaner && !saved.displayName.contains("loaner", ignoreCase = true) -> "Loaner"
                        else -> null
                    }
                    val keyTag = when {
                        Store.bluetoothAdded(saved.vin) && Store.approachEnabled(saved.vin) -> "Approach"
                        Store.bluetoothAdded(saved.vin) -> "Phone key"
                        !saved.fromFleet -> "Bluetooth"
                        else -> null
                    }
                    val subtitle = listOfNotNull(saved.resolvedModel().shortLabel, battery, statusTag, keyTag).joinToString(" · ")
                    CarListRow(
                        title = saved.displayName,
                        subtitle = subtitle,
                        chosen = chosen,
                        enabled = Repo.pending == null,
                        onSelect = {
                            if (!chosen) Repo.choose(saved.vin)
                            onPicked()
                        },
                        onEdit = { onEdit(saved.vin) },
                    )
                }
                Column(Modifier.padding(16.dp)) {
                    WideButton("Add car", enabled = idle, onClick = onAdd)
                }
            }
        }
        StatusLine()
    }
}

@Composable
private fun CarListRow(
    title: String,
    subtitle: String,
    chosen: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onEdit: (() -> Unit)?,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clickable(enabled = enabled, onClick = onSelect)
            .padding(start = 16.dp, end = if (onEdit != null) 4.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            TextMMD(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (chosen) FontWeight.Bold else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                TextMMD(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (chosen) {
            Icon(Icons.Outlined.Check, "Chosen", Modifier.size(24.dp))
            if (onEdit != null) Spacer(Modifier.width(4.dp))
        }
        if (onEdit != null) {
            IconButton(onClick = onEdit) {
                Icon(Icons.Outlined.Edit, "Edit car")
            }
        }
    }
    HorizontalDividerMMD(thickness = 1.dp)
}

/** What this phone has asked of Tesla this calendar month, at Tesla's prices, and where the app will stop. */
@Composable
fun CostScreen(onBack: () -> Unit) {
    val activeVin = Repo.activeVin()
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
        if (Store.bluetoothAdded(activeVin) || Store.bluetoothCars.isNotEmpty()) SettingRow("Bluetooth only from $%.0f".format(Usage.BUDGET - 1), Store.bluetoothAtLimit) {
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
    val activeVin = Store.vin
    val fleetActive = Store.isFleetCar(activeVin)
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
                if (!Store.hasRefreshToken) LineRow("Sign-in", bold = Store.accountNeedsSignIn) { SmallButton("Sign in", idle) { Login.start(context) } }
                else LineRow("Sign-in") { SmallButton("Sign out", idle) { Repo.signOut() } }
                if (Store.hasRefreshToken) {
                    if (fleetActive) {
                        val paired = Store.paired(activeVin)
                        LineRow(if (paired) "Internet key on the car" else "Internet key not on the car") { SmallButton("Check", idle) { Repo.checkPaired() } }
                    }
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

private fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { context.startActivity(intent) }
}
