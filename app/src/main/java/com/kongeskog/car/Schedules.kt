package com.kongeskog.car

import com.mudita.mmd.components.switcher.SwitchMMD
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

private fun CarState.summary(s: Schedule?) = when {
    s == null || !s.enabled -> "Off"
    else -> "${timeOfDay(s.minutes)} · ${if (s.days == Schedule.WEEKDAYS) "weekdays" else "daily"}"
}

/** The two things the car can do at a set time. Each is one schedule, set from this phone. */
@Composable
fun SchedulesScreen(onBack: () -> Unit, open: (Page) -> Unit) = CarScreen("Schedule", onBack) { car, _ ->
    val vin = Repo.activeVin()
    LineRow(Timed.WARM.label, icon = Icons.Outlined.Thermostat, onClick = { open(Page.WARM_AT) }) { Value(car.summary(Store.schedule(Timed.WARM, vin))) }
    LineRow(Timed.CHARGE.label, icon = Icons.Outlined.Bolt, onClick = { open(Page.CHARGE_AT) }) { Value(car.summary(Store.schedule(Timed.CHARGE, vin))) }
}

/**
 * One schedule: on or off, a time, and which days. Nothing goes to the car until Save, so the time can be
 * stepped to without a command for every tap. The page shows what was last set from this phone; a schedule
 * made in the car itself is not read back.
 */
@Composable
fun ScheduleScreen(kind: Timed, onBack: () -> Unit) = CarScreen(kind.label, onBack) { car, idle ->
    val saved = Store.schedule(kind, Repo.activeVin())
    var on by remember(car.vin) { mutableStateOf(saved?.enabled ?: true) }
    var minutes by remember(car.vin) { mutableStateOf(saved?.minutes ?: if (kind == Timed.WARM) 7 * 60 + 30 else 23 * 60) }
    var days by remember(car.vin) { mutableStateOf(saved?.days ?: Schedule.EVERY_DAY) }
    val wanted = Schedule(saved?.id ?: nowSeconds(), minutes, days, on)
    LineRow("On", bold = true) { SwitchMMD(checked = on, onCheckedChange = { on = it }, enabled = idle) }
    LineRow("Time") {
        Stepper(car.timeOfDay(minutes), idle, { minutes = (minutes - 15 + 1440) % 1440 }, { minutes = (minutes + 15) % 1440 })
    }
    LineRow("Days") {
        SmallButton(if (days == Schedule.WEEKDAYS) "Weekdays" else "Every day", idle) {
            days = if (days == Schedule.WEEKDAYS) Schedule.EVERY_DAY else Schedule.WEEKDAYS
        }
    }
    LineRow("Applies where the car is parked now")
    Column(Modifier.padding(16.dp)) {
        WideButton(if (Repo.pending is Command.Plan) WAITING else if (wanted == saved) "Saved" else "Save", enabled = idle && wanted != saved) { Repo.plan(kind, wanted) }
    }
}
