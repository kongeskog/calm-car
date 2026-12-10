package com.kongeskog.car

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.material.icons.outlined.DirectionsCar
import androidx.compose.material.icons.outlined.Place
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.activity.compose.BackHandler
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
fun HomeScreen(open: (Page) -> Unit, onCustomizeQuick: (Int?) -> Unit = {}) {
    val car = Repo.car
    val idle = Repo.busy == null
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        if (car == null) {
            AppBar("Car") {
                if (!Repo.signedOut && !Repo.unset) IconButton(onClick = { Repo.refresh(wake = Repo.asleep) }, enabled = idle) {
                    Icon(Icons.Outlined.Refresh, "Update")
                }
                IconButton(onClick = { open(Page.SETTINGS) }) { Icon(Icons.Outlined.Settings, "More") }
            }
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
                // Sized to fill the Kompakt screen edge-to-edge as one non-scrolling page, with
                // balanced padding around the car and quick actions and the four rows anchored flush
                // to the foot. Still scrolls gracefully if the status line is open or text is larger.
                BoxWithConstraints(Modifier.weight(1f)) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column {
                            // Unified Tesla-style top stage: tucks the car comfortably higher beneath
                            // the header while keeping full clearance for longest-case battery/status
                            // text and an unclipped open trunk on the right.
                            Box(Modifier.fillMaxWidth()) {
                                Model3CarVisual(
                                    car.toVisualSpec(headlightsOn = Repo.pending == Command.Flash),
                                    Modifier
                                        .padding(start = 16.dp, end = 16.dp, top = 38.dp)
                                        .clickable { open(if (Repo.demo) Page.CAR_PREVIEW else Page.CONTROLS) },
                                )
                                Hero(car, Modifier.align(Alignment.TopStart).padding(top = 36.dp)) { open(Page.CHARGING) }
                                Row(
                                    Modifier.fillMaxWidth().height(40.dp).padding(start = 16.dp, end = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextMMD(car.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
                                    if (!Repo.signedOut && !Repo.unset) IconButton(onClick = { Repo.refresh(wake = Repo.asleep) }, enabled = idle) {
                                        Icon(Icons.Outlined.Refresh, "Update")
                                    }
                                    IconButton(onClick = { open(Page.SETTINGS) }) { Icon(Icons.Outlined.Settings, "More") }
                                }
                            }
                            QuickActions(car) { slot ->
                                Feedback.touch()
                                onCustomizeQuick(slot)
                            }
                        }
                        Column {
                            HorizontalDividerMMD(thickness = 1.dp)
                            LineRow("Controls", bold = true, icon = Icons.Outlined.DirectionsCar, onClick = { open(Page.CONTROLS) })
                            LineRow("Climate", bold = true, icon = Icons.Outlined.Thermostat, onClick = { open(Page.CLIMATE) }) {
                                Value(if (car.climateOn == true) "On · ${car.degrees(car.setC)}" else "${car.degrees(car.insideC)} inside")
                            }
                            LineRow("Location", bold = true, icon = Icons.Outlined.Place, onClick = { open(Page.LOCATION) }) {
                                // How far away when the phone knows where it is itself; failing that the place. How old the
                                // position is only when it is old enough that the car may have moved since.
                                Value(Repo.position?.let { p ->
                                    Whereabouts.to(p)?.let { car.away(it.first) } ?: p.name
                                        ?: if (nowSeconds() - p.at > STALE_SECONDS) "Last seen ${ago(p.at)}" else ""
                                }.orEmpty())
                            }
                            LineRow("Schedule", bold = true, icon = Icons.Outlined.Timer, onClick = { open(Page.SCHEDULES) }, divider = false) {
                                Value(Timed.entries.mapNotNull { Store.schedule(it)?.takeIf { s -> s.enabled } }.minByOrNull { it.minutes }?.let { car.timeOfDay(it.minutes) }.orEmpty())
                            }
                        }
                    }
                }
                StatusLine()
            }
        }
    }
}

/**
 * The four things done most often, one tap each, as on Tesla's own home screen. Long-press any control to
 * replace or swap it. Actions that cannot be undone from the phone (frunk, remote start) ask in place first.
 */
@Composable
private fun QuickActions(car: CarState, onCustomize: (Int) -> Unit) {
    var confirming by remember { mutableStateOf<QuickControl?>(null) }
    BackHandler(confirming != null) { confirming = null }
    val pendingConfirm = confirming
    if (pendingConfirm != null) {
        val (question, action) = pendingConfirm.confirm() ?: ("" to "")
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp).height(48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextMMD(question, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, maxLines = 1)
            SmallButton("No") { confirming = null }
            Spacer(Modifier.width(8.dp))
            SmallButton(action, Repo.busy == null) {
                val command = pendingConfirm.command(car)
                confirming = null
                Repo.run(command)
            }
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Store.quickControls.forEachIndexed { index, control ->
            val command = control.command(car)
            val movingTrunk = control == QuickControl.TRUNK && car.trunkMotion != TrunkMotion.NONE
            QuickAction(
                icon = control.icon(car),
                caption = control.label,
                active = control.active(car),
                pending = Repo.pending == command || movingTrunk,
                enabled = Repo.busy == null && !movingTrunk,
                onLongClick = { onCustomize(index) },
                modifier = Modifier.weight(1f),
            ) {
                val blocked = control.blocked(car)
                when {
                    blocked != null -> Repo.report(blocked)
                    control.confirm() != null -> confirming = control
                    else -> Repo.run(command)
                }
            }
        }
    }
}

/** A reading older than this says so beside the battery figure. */
private const val STALE_SECONDS = 10 * 60

/**
 * Compact Tesla-style battery and status badge anchored in the empty top-left corner above the car's nose.
 * Tapping it opens Charging.
 */
@Composable
private fun Hero(car: CarState, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.widthIn(max = 220.dp).clickable(onClick = onClick).padding(start = 16.dp, top = 2.dp, end = 12.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BatteryBar(car.battery ?: 0, car.chargeLimit)
            Spacer(Modifier.width(8.dp))
            TextMMD(car.batteryText(Store.showRange), fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
        StatusSummary(car)
    }
}

@Composable
private fun StatusSummary(car: CarState) {
    val at = Repo.fetchedAt
    val state = car.notices().take(1).joinToString(" · ").ifEmpty { if (car.driving == true) "Driving" else "Parked" }
    val reading = Repo.busy?.takeIf { Repo.pending == null }
    TextMMD(
        when {
            reading != null -> if (reading.startsWith("Waking")) "Waking the car…" else "Updating…"
            Repo.asleep && at != null -> "Asleep ${since(at)}".trim()
            at != null && nowSeconds() - at > STALE_SECONDS -> "Last seen ${ago(at)}"
            else -> state
        },
        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/**
 * Interactive preview of every Model 3 visual state on e-ink. Only reachable in `--ez demo true` mode,
 * by tapping the car on Home.
 */
@Composable
fun CarPreviewScreen(onBack: () -> Unit) {
    var spec by remember { mutableStateOf(Repo.car?.toVisualSpec() ?: CarVisualSpec()) }
    Column(Modifier.fillMaxSize()) {
        AppBar("Car preview", onBack)
        Model3CarVisual(spec, Modifier.padding(horizontal = 22.dp, vertical = 2.dp))
        HorizontalDividerMMD(thickness = 1.dp)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SettingRow("Locked (mirrors folded)", spec.locked) { spec = spec.copy(locked = it) }
            SettingRow("Front left door", spec.frontLeftDoorOpen) { spec = spec.copy(frontLeftDoorOpen = it) }
            SettingRow("Rear left door", spec.rearLeftDoorOpen) { spec = spec.copy(rearLeftDoorOpen = it) }
            SettingRow("Front right door", spec.frontRightDoorOpen) { spec = spec.copy(frontRightDoorOpen = it) }
            SettingRow("Rear right door", spec.rearRightDoorOpen) { spec = spec.copy(rearRightDoorOpen = it) }
            SettingRow("Windows vented", spec.frontLeftWindowOpen || spec.rearLeftWindowOpen) {
                spec = spec.copy(frontLeftWindowOpen = it, rearLeftWindowOpen = it)
            }
            SettingRow("Frunk open", spec.frunkOpen) { spec = spec.copy(frunkOpen = it) }
            SettingRow("Trunk open", spec.trunkOpen) { spec = spec.copy(trunkOpen = it) }
            SettingRow("Charge port open", spec.chargePortOpen) {
                spec = spec.copy(chargePortOpen = it, charging = if (!it) false else spec.charging)
            }
            SettingRow("Charging cable", spec.charging) {
                spec = spec.copy(charging = it, chargePortOpen = if (it) true else spec.chargePortOpen)
            }
            SettingRow("Climate airflow", spec.climateOn) { spec = spec.copy(climateOn = it) }
            SettingRow("Sentry mode", spec.sentryOn) { spec = spec.copy(sentryOn = it) }
            SettingRow("Headlights", spec.headlightsOn) { spec = spec.copy(headlightsOn = it) }
            Column(Modifier.padding(16.dp)) {
                WideButton("Reset to locked") { spec = CarVisualSpec() }
            }
        }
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
