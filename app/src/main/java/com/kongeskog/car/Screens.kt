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

enum class Page { CLIMATE, SEATS, KEEP, OVERHEAT, CHARGING, CONTROLS, MEDIA, LOCATION, CAR, SETTINGS, UNITS, VIN, KEYS, BLUETOOTH, CARS, COST, ACCOUNT }

@Composable
fun HomeScreen(open: (Page) -> Unit) {
    val car = Repo.car
    val idle = Repo.busy == null
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        AppBar(car?.name ?: "Car") {
            // Asking for an update is asking for the car as it is now, so a sleeping car is woken for it.
            if (!Repo.signedOut && !Repo.unset) IconButton(onClick = { Repo.refresh(wake = Repo.asleep) }, enabled = idle) {
                Icon(Icons.Outlined.Refresh, "Update")
            }
            IconButton(onClick = { open(Page.SETTINGS) }) { Icon(Icons.Outlined.Settings, "More") }
        }
        when {
            Repo.unset -> Welcome(onBluetooth = { open(Page.BLUETOOTH) }, onTesla = { open(Page.ACCOUNT) })
            Repo.signedOut -> Note(Login.status ?: "Sign in to your Tesla account to see the car", action = "Sign in") { Login.start(context) }
            // With Bluetooth alone there is nothing to read until this phone is a key on the car.
            Repo.nearbyOnly && car == null && idle && (!Store.bluetoothAdded || !Bluetooth.granted(context)) ->
                Note("Phone key not set up yet", action = "Continue setup") { open(Page.BLUETOOTH) }
            car == null -> when {
                !idle -> Note(Repo.busy.orEmpty())
                Repo.asleep -> Note("The car is asleep", action = "Wake") { Repo.refresh(wake = true) }
                else -> Note(Repo.problem ?: "Could not read the car", action = "Try again") { Repo.refresh() }
            }
            else -> {
                Hero(car) { open(Page.CHARGING) }
                HorizontalDividerMMD(thickness = 1.dp)
                QuickActions(car)
                HorizontalDividerMMD(thickness = 1.dp)
                LineRow("Climate", bold = true, icon = Icons.Outlined.Thermostat, onClick = { open(Page.CLIMATE) }) {
                    Value(if (car.climateOn == true) "On · ${car.degrees(car.setC)}" else "${car.degrees(car.insideC)} inside")
                }
                LineRow("Controls", bold = true, icon = Icons.Outlined.DirectionsCar, onClick = { open(Page.CONTROLS) })
                LineRow("Location", bold = true, icon = Icons.Outlined.Place, onClick = { open(Page.LOCATION) }) {
                    Value(Repo.position?.let { ago(it.at) }.orEmpty())
                }
                Spacer(Modifier.weight(1f))
                StatusLine()
            }
        }
    }
}

/** The four things done most often, one tap each, as on Tesla's own home screen. */
@Composable
private fun QuickActions(car: CarState) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        val tile = Modifier.weight(1f)
        // When the car has not said whether it is locked, the button locks: the one that can do no harm.
        when (car.locked) {
            true -> QuickAction(Icons.Outlined.Lock, "Locked", false, Command.Unlock, tile)
            false -> QuickAction(Icons.Outlined.LockOpen, "Unlocked", true, Command.Lock, tile)
            null -> QuickAction(Icons.Outlined.Lock, "Lock", false, Command.Lock, tile)
        }
        val warm = car.climateOn == true
        // Off, the caption is how warm the cabin is now; on, what it is heading for.
        QuickAction(
            Icons.Outlined.AcUnit, if (warm) "To ${car.degrees(car.setC)}" else car.insideC?.let { "${car.degrees(it)} in" } ?: "Climate",
            warm, Command.Climate(!warm), tile,
        )
        val port = car.portOpen == true
        QuickAction(Icons.Outlined.EvStation, if (port) "Port open" else "Port", port, Command.Port(!port), tile)
        val trunk = car.trunkOpen == true
        QuickAction(Icons.Outlined.Luggage, if (trunk) "Trunk open" else "Trunk", trunk, Command.Trunk, tile)
    }
}

/** A reading older than this says so beside the battery figure. */
private const val STALE_SECONDS = 10 * 60

/**
 * The one thing most often wanted: how much charge, how far, and anything out of the ordinary. Tapping it
 * opens Charging, which is what a battery is tapped for.
 */
@Composable
private fun Hero(car: CarState, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            TextMMD(car.battery?.let { "$it%" } ?: "–", fontSize = 56.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Spacer(Modifier.width(16.dp))
            TextMMD(
                car.range(), Modifier.weight(1f).padding(bottom = 10.dp), style = MaterialTheme.typography.titleLarge, maxLines = 1,
            )
            // Only when it matters: a reading old enough that the car may no longer be as shown.
            val at = Repo.fetchedAt
            if (at != null && nowSeconds() - at > STALE_SECONDS) {
                TextMMD(ago(at), Modifier.padding(bottom = 12.dp, end = 4.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Charging", Modifier.padding(bottom = 12.dp))
        }
        BatteryBar(car.battery ?: 0, car.chargeLimit)
        Spacer(Modifier.height(8.dp))
        TextMMD(
            car.notices().take(2).joinToString(" · ").ifEmpty { "All closed" },
            style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ClimateScreen(onBack: () -> Unit, open: (Page) -> Unit) = CarScreen("Climate", onBack) { car, idle ->
    var target by dialled(car.setC) { it?.let { c -> Repo.run(Command.Temperature(c)) } }
    fun step(by: Int) {
        val now = target ?: return
        // One degree in the car's own unit: a whole Fahrenheit degree, or half a Celsius one.
        val next = if (car.fahrenheit) ((now * 9 / 5 + 32).roundToInt() + by - 32) * 5 / 9.0 else now + by * 0.5
        target = next.coerceIn(car.minC, car.maxC)
    }
    LineRow("Inside ${car.degrees(car.insideC)}", icon = Icons.Outlined.Thermostat) { Value("Outside ${car.degrees(car.outsideC)}") }
    SwitchRow("Climate", car.climateOn, bold = true, icon = Icons.Outlined.AcUnit) { Command.Climate(it) }
    LineRow("Set to", icon = Icons.Outlined.Tune) { Stepper(car.degrees(target), idle && target != null, { step(-1) }, { step(1) }) }
    SwitchRow("Defrost", car.defrost, icon = Icons.Outlined.Air) { Command.Defrost(it) }
    LineRow("Seats", icon = Icons.Outlined.EventSeat, onClick = { open(Page.SEATS) }) {
        val warm = car.seats.count { it.value > 0 } + if (car.wheelHeat == true) 1 else 0
        Value(if (warm == 0) "Off" else "$warm on")
    }
    LineRow("Keep climate on", icon = Icons.Outlined.Timer, onClick = { open(Page.KEEP) }) { Value(car.keeper?.label ?: "–") }
    LineRow("Overheat protection", icon = Icons.Outlined.WbSunny, onClick = { open(Page.OVERHEAT) }) { Value(car.overheat?.label ?: "–") }
}

@Composable
fun SeatsScreen(onBack: () -> Unit) = CarScreen("Seats", onBack) { car, idle ->
    car.seats.forEach { (seat, level) ->
        var wanted by dialled(level) { Repo.run(Command.SeatHeat(seat, it)) }
        LineRow(car.seatName(seat)) {
            Stepper(if (wanted == 0) "Off" else "$wanted", idle, { wanted = (wanted - 1).coerceAtLeast(0) }, { wanted = (wanted + 1).coerceAtMost(3) })
        }
    }
    if (car.wheelHeat != null) SwitchRow("Steering wheel", car.wheelHeat) { Command.WheelHeat(it) }
}

@Composable
fun KeepScreen(onBack: () -> Unit) = CarScreen("Keep climate on", onBack) { car, _ ->
    Keeper.entries.forEach { mode -> ChoiceRow(mode.label, car.keeper == mode, Command.Keep(mode)) }
}

@Composable
fun OverheatScreen(onBack: () -> Unit) = CarScreen("Overheat protection", onBack) { car, _ ->
    Overheat.entries.forEach { mode -> ChoiceRow(mode.label, car.overheat == mode, Command.OverheatProtection(mode)) }
    if (car.overheatAt != null && car.overheat != Overheat.OFF) {
        LineRow("Turns on at", bold = true)
        OverheatAt.entries.forEach { at -> ChoiceRow(at.label, car.overheatAt == at, Command.OverheatFrom(at)) }
    }
}

@Composable
fun ChargingScreen(onBack: () -> Unit) = CarScreen("Charging", onBack) { car, idle ->
    var limit by dialled(car.chargeLimit) { it?.let { p -> Repo.run(Command.ChargeLimit(p)) } }
    var amps by dialled(car.amps) { it?.let { a -> Repo.run(Command.Amps(a)) } }
    ActionRow(
        car.chargingText(),
        when {
            !car.pluggedIn -> null
            car.isCharging -> "Stop"
            else -> "Start"
        },
        Command.Charge(!car.isCharging), bold = true, icon = Icons.Outlined.Bolt,
    )
    if (car.isCharging) LineRow("${car.powerKw ?: 0} kW", icon = Icons.Outlined.Speed) { Value("%.1f kWh added".format(car.addedKwh ?: 0.0)) }
    LineRow("Limit", icon = Icons.Outlined.BatteryChargingFull) {
        Stepper(limit?.let { "$it%" } ?: "–", idle && limit != null, {
            limit = limit?.let { ((it - 1) / 5 * 5).coerceAtLeast(car.limitMin) }
        }, {
            limit = limit?.let { (it / 5 * 5 + 5).coerceAtMost(car.limitMax) }
        })
    }
    val most = car.ampsMax
    if (most != null) LineRow("Current", icon = Icons.Outlined.ElectricalServices) {
        Stepper(amps?.let { "$it A" } ?: "–", idle && amps != null, {
            amps = amps?.let { (it - 1).coerceAtLeast(5) }
        }, {
            amps = amps?.let { (it + 1).coerceAtMost(most) }
        })
    }
    when (car.portOpen) {
        true -> ActionRow("Port open", "Close", Command.Port(false), icon = Icons.Outlined.EvStation)
        else -> ActionRow("Port closed", "Open", Command.Port(true), icon = Icons.Outlined.EvStation)
    }
}

@Composable
fun ControlsScreen(onBack: () -> Unit, open: (Page) -> Unit) = CarScreen("Controls", onBack) { car, idle ->
    ActionRow(if (car.trunkOpen == true) "Trunk open" else "Trunk", if (car.trunkOpen == true) "Close" else "Open", Command.Trunk, icon = Icons.Outlined.Luggage)
    // The front trunk cannot be closed from here, so opening it asks first.
    ConfirmRow(if (car.frunkOpen == true) "Frunk open" else "Frunk", if (car.frunkOpen == true) null else "Open", "Open the frunk?", Command.Frunk, icon = Icons.Outlined.Inventory2)
    when (car.windowsOpen) {
        true -> ActionRow("Windows open", "Close", Command.Windows(vent = false), icon = Icons.Outlined.Window)
        else -> ActionRow("Windows", "Vent", Command.Windows(vent = true), icon = Icons.Outlined.Window)
    }
    SwitchRow("Sentry", car.sentry, icon = Icons.Outlined.Shield) { Command.Sentry(it) }
    LineRow("Find", icon = Icons.Outlined.Campaign) {
        SmallButton("Flash", idle, busy = Repo.pending == Command.Flash) { Repo.run(Command.Flash) }
        Spacer(Modifier.width(8.dp))
        SmallButton("Honk", idle, busy = Repo.pending == Command.Honk) { Repo.run(Command.Honk) }
    }
    // Anyone at the car could drive it away for the next two minutes.
    ConfirmRow("Remote start", "Start", "Allow driving?", Command.Start, icon = Icons.Outlined.Key)
    LineRow("Media", icon = Icons.Outlined.MusicNote, onClick = { open(Page.MEDIA) }) {
        Value(if (car.mediaPlaying == true) "Playing" else "")
    }
}

@Composable
fun AboutCarScreen(onBack: () -> Unit) = CarScreen("Car", onBack) { car, _ ->
    LineRow("Odometer") { Value(car.distance(car.odometerMiles)) }
    LineRow(if (car.tireWarning) "Front tires low" else "Front tires", bold = car.tireWarning) { Value(car.pressures(0)) }
    LineRow(if (car.tireWarning) "Rear tires low" else "Rear tires", bold = car.tireWarning) { Value(car.pressures(2)) }
    LineRow("Software") { Value(car.version ?: "–") }
    val update = car.update
    if (update != null) {
        // Installing takes the car out of use for a while, so it asks first.
        if (car.updateReady) ConfirmRow("Update $update", "Install", "Install now?", Command.InstallUpdate)
        else LineRow("Update $update") { Value(car.updateProgress) }
    }
}

/**
 * Where the car last said it was. A sleeping car is not woken to ask again unless Update is tapped, and
 * Tesla's saved copy carries no position, so this is the place from the last live reading.
 */
@Composable
fun LocationScreen(onBack: () -> Unit) = CarScreen("Location", onBack) { car, idle ->
    val context = LocalContext.current
    val position = Repo.position
    when {
        // Tesla shares the position only if that was ticked when signing in. Bluetooth needs no such leave.
        !Repo.demo && !Repo.nearbyOnly && !Store.locationAllowed ->
            Guide("", "Location is not shared", "Tesla only shares where the car is if you allow it when signing in. Sign in again and tick the location box.") {
                WideButton("Sign in again", enabled = idle) { Login.start(context) }
            }
        position == null -> LineRow("No position yet") { SmallButton("Update", idle) { Repo.refresh(wake = Repo.asleep) } }
        else -> {
            LineRow("Seen ${ago(position.at)}", bold = true) { SmallButton("Update", idle) { Repo.refresh(wake = Repo.asleep) } }
            LineRow("%.5f, %.5f".format(position.latitude, position.longitude))
            Column(Modifier.padding(16.dp)) {
                WideButton("Open in Maps") { openInMaps(context, position, car.name)?.let(Repo::report) }
            }
        }
    }
}

/** The car's own player. It only answers while the car's screen is awake, which mostly means someone is in it. */
@Composable
fun MediaScreen(onBack: () -> Unit) = CarScreen("Media", onBack) { car, idle ->
    var volume by dialled(car.volume) { it?.let { v -> Repo.run(Command.Volume(v)) } }
    LineRow(car.mediaTitle ?: "Nothing playing", bold = true)
    LineRow(car.mediaArtist.orEmpty())
    Row(
        Modifier.fillMaxWidth().height(RowHeight).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        @Composable
        fun key(icon: androidx.compose.ui.graphics.vector.ImageVector, name: String, command: Command) {
            OutlinedButtonMMD({ Repo.run(command) }, Modifier.weight(1f).height(48.dp), enabled = idle, contentPadding = PaddingValues(0.dp)) {
                if (Repo.pending == command) TextMMD(WAITING, fontWeight = FontWeight.Bold, maxLines = 1) else Icon(icon, name, Modifier.size(28.dp))
            }
        }
        key(Icons.Outlined.SkipPrevious, "Previous", Command.MediaPrevious)
        key(if (car.mediaPlaying == true) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, if (car.mediaPlaying == true) "Pause" else "Play", Command.MediaToggle)
        key(Icons.Outlined.SkipNext, "Next", Command.MediaNext)
    }
    HorizontalDividerMMD(thickness = 1.dp)
    LineRow("Volume") {
        Stepper(volume?.toString() ?: "–", idle && volume != null, {
            volume = volume?.let { (it - 1).coerceAtLeast(0) }
        }, {
            volume = volume?.let { (it + 1).coerceAtMost(car.volumeMax) }
        })
    }
}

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
                "Android also asks for location, because seeing nearby Bluetooth devices can reveal where you are. Car never reads this phone's position.",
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
                if (Store.approach && !always) LineRow("Also right after a restart") {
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
fun AccountScreen(onBack: () -> Unit, onKeys: () -> Unit) {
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
                }
            }
        }
        StatusLine()
    }
}

/** What a phone that is not set up shows: the two ways to reach the car, and what each one takes. */
@Composable
fun Welcome(onBluetooth: () -> Unit, onTesla: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        TextMMD("Connect your Tesla", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        TextMMD("Choose how this phone reaches the car. You can add the other one later.", style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(24.dp))
        OptionCard("Bluetooth", "Works near the car. No account, no cost. You need a key card and a few minutes in the car.", onBluetooth)
        Spacer(Modifier.height(16.dp))
        OptionCard("Tesla account", "Works from anywhere. Needs a one-time setup on a computer.", onTesla)
    }
}

/** Miles or kilometres, Fahrenheit or Celsius, psi or bar. Each row shows what is in force; tapping it changes it. */
@Composable
fun UnitsScreen(onBack: () -> Unit) {
    // Read from the car on screen where there is one, so the page always agrees with the rest of the app.
    val car = Repo.car
    val (miles, fahrenheit, psi) = if (car != null) Triple(car.miles, car.fahrenheit, car.psi) else Repo.units()
    Column(Modifier.fillMaxSize()) {
        AppBar("Units", onBack)
        LineRow("Distance") { SmallButton(if (miles) "Miles" else "Kilometres") { Repo.chooseUnits(!miles, fahrenheit, psi) } }
        LineRow("Temperature") { SmallButton(if (fahrenheit) "°F" else "°C") { Repo.chooseUnits(miles, !fahrenheit, psi) } }
        LineRow("Tire pressure") { SmallButton(if (psi) "psi" else "bar") { Repo.chooseUnits(miles, fahrenheit, !psi) } }
    }
}
