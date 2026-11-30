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
                LineRow("Schedule", bold = true, icon = Icons.Outlined.Timer, onClick = { open(Page.SCHEDULES) }) {
                    Value(Timed.entries.mapNotNull { Store.schedule(it)?.takeIf { s -> s.enabled } }.minByOrNull { it.minutes }?.let { car.timeOfDay(it.minutes) }.orEmpty())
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
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Charging", Modifier.padding(bottom = 12.dp))
        }
        BatteryBar(car.battery ?: 0, car.chargeLimit)
        Spacer(Modifier.height(8.dp))
        // One line for how the car is, as on Tesla's own app: what it is doing, anything out of the ordinary,
        // and how old that is once it is old enough to matter. While it is being read, it says so; a still
        // word, not a spinner, which an e-ink screen cannot draw without smearing.
        val at = Repo.fetchedAt
        val state = car.notices().take(2).joinToString(" · ").ifEmpty { if (car.driving == true) "Driving" else "Parked" }
        val reading = Repo.busy?.takeIf { Repo.pending == null }
        TextMMD(
            when {
                reading != null -> if (reading.startsWith("Waking")) "Waking the car…" else "Updating…"
                // A sleeping car last spoke when it dozed off, so the age of what it said is how long it has slept.
                Repo.asleep && at != null ->
                    listOfNotNull("Asleep ${since(at)}".trim(), car.notices().firstOrNull { it != car.chargingText() }).joinToString(" · ")
                // An old reading's charging time is no longer true, and the line has no room for it anyway.
                at != null && nowSeconds() - at > STALE_SECONDS ->
                    listOfNotNull("Last seen ${ago(at)}", car.notices().firstOrNull { it != car.chargingText() }).joinToString(" · ")
                else -> state
            },
            style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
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
