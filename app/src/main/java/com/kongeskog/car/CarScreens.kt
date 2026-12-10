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
    val primaryBattery = car.batteryText(Store.showRange)
    val secondaryBattery = if (Store.showRange && car.rangeMiles != null) car.battery?.let { "$it%" } ?: "–" else car.range()
    LineRow(primaryBattery, bold = true, icon = Icons.Outlined.BatteryChargingFull) { Value(secondaryBattery) }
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
    when (car.trunkMotion) {
        TrunkMotion.OPENING -> ActionRow("Trunk opening", "Close", Command.Trunk, icon = Icons.Outlined.Luggage, busy = true)
        TrunkMotion.CLOSING -> ActionRow("Trunk closing", "Close", Command.Trunk, icon = Icons.Outlined.Luggage, busy = true)
        TrunkMotion.NONE -> ActionRow(if (car.trunkOpen == true) "Trunk open" else "Trunk", if (car.trunkOpen == true) "Close" else "Open", Command.Trunk, icon = Icons.Outlined.Luggage)
    }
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
fun AboutCarScreen(onBack: () -> Unit, onModel: () -> Unit, onAlerts: () -> Unit) = CarScreen("Car", onBack) { car, _ ->
    if (car.servicing) {
        LineRow("Service", bold = true) { Value(car.serviceDetailStatus()) }
        car.serviceInfo?.etcEpochSeconds?.let { etc ->
            LineRow("Estimated ready") { Value(formatServiceEtc(etc, car.clock24)) }
        }
        car.serviceInfo?.visitNumber?.let { visit ->
            LineRow("Visit") { Value(visit) }
        }
    }
    LineRow("Model", onClick = onModel) { Value(car.model.label) }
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
    if (Repo.demo || (Store.isFleetCar(car.vin) && !Repo.signedOut && !Repo.sparing)) {
        val loaded = Repo.alerts
        LineRow("Alerts", onClick = onAlerts) {
            if (loaded != null) Value(if (loaded.isEmpty()) "None" else "${loaded.size}")
        }
    }
}

/**
 * Recent diagnostic alerts from Tesla's `recent_alerts` endpoint, fetched only when this screen is opened
 * or refreshed. Service-actionable (`service-fix`) alerts are emphasized with bold weight for E Ink.
 */
@Composable
fun AlertsScreen(onBack: () -> Unit) {
    val activeVin = Repo.activeVin()
    val car = Repo.car
    val alerts = Repo.alerts
    val loading = Repo.alertsLoading
    val error = Repo.alertsError
    LaunchedEffect(activeVin) { Repo.loadAlerts() }
    Column(Modifier.fillMaxSize()) {
        AppBar("Alerts", onBack) {
            IconButton(onClick = { Repo.loadAlerts(force = true) }, enabled = !loading) {
                Icon(Icons.Outlined.Refresh, "Refresh alerts")
            }
        }
        when {
            loading && alerts == null -> Note("Reading alerts…")
            error != null && alerts == null -> Note(error, action = "Try again") { Repo.loadAlerts(force = true) }
            alerts.isNullOrEmpty() -> Note("No recent alerts")
            else -> {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    alerts.forEach { alert ->
                        val shortCode = shortAlertCode(alert.code).takeIf { it.isNotBlank() }
                        val timeText = alert.at?.let { at ->
                            car?.alertTime(at) ?: CarState(vin = activeVin, name = "Car").alertTime(at)
                        }
                        val meta = listOfNotNull(
                            if (alert.needsService) "Service" else null,
                            shortCode,
                            timeText,
                        ).joinToString(" · ")
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                            if (meta.isNotEmpty()) {
                                TextMMD(
                                    meta,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = if (alert.needsService) FontWeight.Bold else null,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                            }
                            TextMMD(
                                alert.title,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (alert.needsService) FontWeight.Bold else null,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!alert.detail.isNullOrBlank()) {
                                Spacer(Modifier.height(4.dp))
                                TextMMD(
                                    alert.detail,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        HorizontalDividerMMD(thickness = 1.dp)
                    }
                }
                if (error != null) {
                    HorizontalDividerMMD(thickness = 1.dp)
                    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextMMD(error, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                    }
                }
            }
        }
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
        !Repo.demo && !Repo.nearbyOnly && !Store.locationAllowed && position == null ->
            Guide("", "Location is not shared", "Tesla only shares where the car is if you allow it when signing in. Sign in again and tick the location box.") {
                WideButton("Sign in again", enabled = idle) { Login.start(context) }
            }
        position == null -> LineRow("No position yet") { SmallButton("Update", idle) { Repo.refresh(wake = Repo.asleep) } }
        else -> {
            val away = Whereabouts.to(position)
            LineRow(position.name ?: "%.5f, %.5f".format(position.latitude, position.longitude), bold = true)
            if (away != null) LineRow(car.away(away.first)) { Value(if (away.first > 15) "to the ${compass(away.second)}" else "") }
            // Its age is said only once it is old enough that the car may have moved since.
            LineRow(if (nowSeconds() - position.at > 10 * 60) "Last seen ${ago(position.at)}" else "Where the car is now") {
                SmallButton("Update", idle) { Repo.refresh(wake = Repo.asleep) }
            }
            if (position.name != null) LineRow("%.5f, %.5f".format(position.latitude, position.longitude))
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
