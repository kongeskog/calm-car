package com.kongeskog.car

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.buttons.OutlinedButtonMMD
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.switcher.SwitchMMD
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.top_app_bar.TopAppBarMMD
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** False while the app is in the background, so nothing fetches or redraws off-screen. */
val LocalResumed = compositionLocalOf { true }

/** Compact age such as "3h ago". Computed when a screen draws; it never ticks. */
fun ago(epochSeconds: Long): String {
    val m = ((nowSeconds() - epochSeconds) / 60).coerceAtLeast(0)
    return when {
        m < 1 -> "just now"
        m < 60 -> "${m}m ago"
        m < 1440 -> "${m / 60}h ago"
        else -> "${m / 1440}d ago"
    }
}

fun CarState.degrees(celsius: Double?): String = when {
    celsius == null -> "–"
    fahrenheit -> "${(celsius * 9 / 5 + 32).roundToInt()}°"
    celsius * 2 % 2 == 0.0 -> "${celsius.roundToInt()}°"
    else -> "%.1f°".format(celsius)
}

fun CarState.distance(miles: Double?): String = when {
    miles == null -> "–"
    this.miles -> "%,d mi".format(miles.roundToInt())
    else -> "%,d km".format((miles * 1.609344).roundToInt())
}

fun CarState.range(): String = distance(rangeMiles)

/** Battery level shown on Home and Charging: estimated range when [asRange] is on (falling back to % if range is missing), otherwise percent. */
fun CarState.batteryText(asRange: Boolean): String =
    if (asRange && rangeMiles != null) range() else battery?.let { "$it%" } ?: "–"

/** Two tyres on one axle, such as "40 · 39 psi". */
fun CarState.pressures(first: Int): String {
    fun one(bar: Double?) = when {
        bar == null -> "–"
        psi -> "${(bar * 14.5038).roundToInt()}"
        else -> "%.1f".format(bar)
    }
    return "${one(tiresBar.getOrNull(first))} · ${one(tiresBar.getOrNull(first + 1))} ${if (psi) "psi" else "bar"}"
}

/** A time of day in the phone's zone, in the 12 or 24 hour form the car is set to. */
fun CarState.clock(epochSeconds: Long): String = java.time.format.DateTimeFormatter
    .ofPattern(if (clock24) "H:mm" else "h:mm a", java.util.Locale.US)
    .format(java.time.Instant.ofEpochSecond(epochSeconds).atZone(java.time.ZoneId.systemDefault()))

/** A time of day given as minutes after midnight, in the 12 or 24 hour form the car is set to. */
fun CarState.timeOfDay(minutes: Int): String {
    val h = minutes / 60 % 24
    val m = "%02d".format(minutes % 60)
    return if (clock24) "$h:$m" else "${if (h % 12 == 0) 12 else h % 12}:$m ${if (h < 12) "AM" else "PM"}"
}

/** How long since [epochSeconds], in words: "2 minutes", "1 hour", "3 days". Empty for under a minute. */
fun since(epochSeconds: Long): String {
    val m = ((nowSeconds() - epochSeconds) / 60).coerceAtLeast(0)
    fun count(n: Long, unit: String) = "$n $unit${if (n == 1L) "" else "s"}"
    return when {
        m < 1 -> ""
        m < 60 -> count(m, "minute")
        m < 1440 -> count(m / 60, "hour")
        else -> count(m / 1440, "day")
    }
}

fun duration(minutes: Int) = if (minutes >= 60) "${minutes / 60}h ${minutes % 60}m" else "${minutes}m"

fun CarState.chargingText(): String = when (charging) {
    Charging.CHARGING -> minutesToFull?.takeIf { it > 0 }?.let { "Charging · ${duration(it)} left" } ?: "Charging"
    Charging.STARTING -> "Starting"
    Charging.COMPLETE -> "Charged"
    Charging.STOPPED -> startsAt?.let { "Starts ${clock(it)}" } ?: "Plugged in"
    Charging.NO_POWER -> "No power"
    Charging.DISCONNECTED -> "Not plugged in"
    Charging.UNKNOWN -> "–"
}

/** One-line service status for the Home summary, or null when the car is not in service. */
fun CarState.serviceSummary(
    nowEpochSeconds: Long = nowSeconds(),
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): String? = when {
    inService -> {
        val etc = serviceInfo?.etcEpochSeconds?.let { formatServiceEtc(it, clock24, nowEpochSeconds, zone) }
        val stage = serviceInfo?.status?.let(::formatServiceStatus)?.takeIf { !it.equals("In service", ignoreCase = true) }
        when {
            etc != null -> "In service · $etc"
            stage != null -> stage
            else -> "In service"
        }
    }
    serviceMode -> "Service mode"
    else -> null
}

/** Label for the Service row on the Car details page. */
fun CarState.serviceDetailStatus(): String = when {
    inService -> serviceInfo?.status?.let(::formatServiceStatus) ?: "In service"
    serviceMode -> "Service mode"
    else -> "–"
}

/** Compact timestamp for an alert row: relative under 24 hours, date + time older. */
fun CarState.alertTime(
    epochSeconds: Long,
    nowEpochSeconds: Long = nowSeconds(),
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): String {
    val age = (nowEpochSeconds - epochSeconds).coerceAtLeast(0)
    if (age < 24 * 3600) {
        val m = age / 60
        return when {
            m < 1 -> "just now"
            m < 60 -> "${m}m ago"
            else -> "${m / 60}h ago"
        }
    }
    val target = java.time.Instant.ofEpochSecond(epochSeconds).atZone(zone)
    val date = java.time.format.DateTimeFormatter.ofPattern("MMM d", java.util.Locale.US).format(target)
    val time = java.time.format.DateTimeFormatter.ofPattern(if (clock24) "H:mm" else "h:mm a", java.util.Locale.US).format(target)
    return "$date, $time"
}

/** What deserves a glance on the home screen, most pressing first. */
fun CarState.notices(): List<String> = buildList {
    if (battery != null && battery <= 20 && !isCharging) add("Low battery")
    when (doorsOpen.size) {
        0 -> {}
        1 -> add("${doorsOpen[0]} open")
        else -> add("${doorsOpen.size} doors open")
    }
    when {
        trunkMotion == TrunkMotion.OPENING -> add("Trunk opening")
        trunkMotion == TrunkMotion.CLOSING -> add("Trunk closing")
        trunkOpen == true -> add("Trunk open")
    }
    if (frunkOpen == true) add("Frunk open")
    if (windowsOpen == true) add("Windows open")
    if (tireWarning) add("Check tires")
    if (pluggedIn) add(chargingText())
    if (sentry == true) add("Sentry on")
}

fun CarState.seatName(seat: Seat): String = when (seat) {
    Seat.FRONT_LEFT -> if (rightHandDrive) "Passenger" else "Driver"
    Seat.FRONT_RIGHT -> if (rightHandDrive) "Driver" else "Passenger"
    Seat.REAR_LEFT -> "Rear left"
    Seat.REAR_MIDDLE -> "Rear middle"
    Seat.REAR_RIGHT -> "Rear right"
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun AppBar(title: String, onBack: (() -> Unit)? = null, actions: @Composable () -> Unit = {}) {
    TopAppBarMMD(
        title = { TextMMD(title, style = MaterialTheme.typography.titleLarge, maxLines = 1) },
        navigationIcon = {
            if (onBack != null) IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back")
            }
        },
        actions = { actions() },
    )
}

/**
 * One step of setting something up: where it stands in the sequence, what it is, why, and what to tap.
 * Explanations belong here and on the welcome page; everywhere else the app keeps to labels.
 */
@Composable
fun Guide(step: String, title: String, body: String, modifier: Modifier = Modifier, actions: @Composable () -> Unit) {
    Column(modifier.fillMaxWidth().padding(16.dp)) {
        if (step.isNotEmpty()) {
            TextMMD(step, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(4.dp))
        }
        TextMMD(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        TextMMD(body, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(24.dp))
        actions()
    }
}

/** A choice on the welcome page: what it is, and what it takes. */
@Composable
fun OptionCard(title: String, body: String, onClick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .border(2.dp, MaterialTheme.colorScheme.onBackground, androidx.compose.foundation.shape.RoundedCornerShape(12.dp))
            .clickable(onClick = onClick).padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextMMD(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null)
        }
        Spacer(Modifier.height(8.dp))
        TextMMD(body, style = MaterialTheme.typography.bodyLarge)
    }
}

/** Static centred message, with an optional way forward. */
@Composable
fun Note(text: String, modifier: Modifier = Modifier, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        TextMMD(text, Modifier.fillMaxWidth(), textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        if (action != null) {
            Spacer(Modifier.height(16.dp))
            WideButton(action, onClick = onAction)
        }
    }
}

/** Outlined: a full-width black fill is slow to draw on e-ink and leaves a ghost behind. */
@Composable
fun WideButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButtonMMD(onClick, modifier.fillMaxWidth().height(56.dp), enabled = enabled) {
        TextMMD(text, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

/** The mark a control wears while its command is on the way. Still, not spinning: e-ink redraws cost. */
const val WAITING = "· · ·"

/** With [busy] the label gives way to [WAITING] without the button changing size. */
@Composable
fun SmallButton(text: String, enabled: Boolean = true, busy: Boolean = false, onClick: () -> Unit) {
    OutlinedButtonMMD(onClick, Modifier.height(48.dp), enabled = enabled, contentPadding = PaddingValues(horizontal = 16.dp)) {
        Box(contentAlignment = Alignment.Center) {
            TextMMD(text, Modifier.alpha(if (busy) 0f else 1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1)
            if (busy) TextMMD(WAITING, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

/** Every row is this tall, so the lines between them land in the same places on every screen. */
val RowHeight = 64.dp

/**
 * One line of a screen: an optional icon, a label, and whatever sits at its right edge. With [onClick] the
 * whole row is the target and gets a chevron.
 */
@Composable
fun LineRow(
    label: String,
    bold: Boolean = false,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
    divider: Boolean = true,
    trailing: @Composable () -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().height(RowHeight).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(24.dp))
            Spacer(Modifier.width(16.dp))
        }
        TextMMD(
            label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1,
            overflow = TextOverflow.Ellipsis, fontWeight = if (bold) FontWeight.Bold else null,
        )
        trailing()
        if (onClick != null) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null)
    }
    if (divider) HorizontalDividerMMD(thickness = 1.dp)
}

@Composable
fun Value(text: String) = TextMMD(text, style = MaterialTheme.typography.bodyLarge, maxLines = 1)

/**
 * A state with the one button that changes it, such as "Trunk" with "Open". One tap sends [command]; the
 * button shows that it is on its way, and every other control waits until the car has answered.
 */
@Composable
fun ActionRow(label: String, action: String?, command: Command, bold: Boolean = false, icon: ImageVector? = null, busy: Boolean = false) {
    LineRow(label, bold, icon) {
        if (action != null) SmallButton(action, Repo.busy == null && !busy, busy = busy || Repo.pending == command) { Repo.run(command) }
    }
}

/**
 * Something that is simply on or off. The switch moves the moment it is tapped and falls back if the car
 * refuses. [on] is what the car reports; null when it has not said.
 */
@Composable
fun SwitchRow(label: String, on: Boolean?, bold: Boolean = false, icon: ImageVector? = null, command: (Boolean) -> Command) {
    val wanted = listOf(true, false).firstOrNull { command(it) == Repo.pending }
    LineRow(label, bold, icon) {
        if (wanted != null) {
            TextMMD(WAITING, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, maxLines = 1)
            Spacer(Modifier.width(16.dp))
        }
        SwitchMMD(
            checked = wanted ?: (on == true), onCheckedChange = { Repo.run(command(it)) },
            enabled = Repo.busy == null && on != null,
        )
    }
}

/** A setting of the app itself, kept on the phone: nothing is sent to the car. */
@Composable
fun SettingRow(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    LineRow(label) { SwitchMMD(checked = on, onCheckedChange = onChange) }
}

/**
 * Like [ActionRow], for the few things that cannot be undone from the phone: the button turns the row into
 * a question first.
 */
@Composable
fun ConfirmRow(label: String, action: String?, question: String, command: Command, bold: Boolean = false, icon: ImageVector? = null) {
    var asking by remember { mutableStateOf(false) }
    if (asking && action != null) {
        LineRow(question, bold = true) {
            SmallButton("No") { asking = false }
            Spacer(Modifier.width(8.dp))
            SmallButton(action, Repo.busy == null) {
                asking = false
                Repo.run(command)
            }
        }
    } else {
        LineRow(label, bold, icon) {
            if (action != null) SmallButton(action, Repo.busy == null, busy = Repo.pending == command) { asking = true }
        }
    }
}

/**
 * One of the home screen's quick actions: an icon-only button, as in Tesla's own app.
 * The icon is the state (a closed or an open lock), and a heavier border marks something that is on or open.
 * One tap sends the command; a long press opens the quick-controls editor.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun QuickAction(
    icon: ImageVector,
    caption: String,
    active: Boolean,
    pending: Boolean,
    enabled: Boolean = Repo.busy == null,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(
        modifier
            .height(48.dp)
            .clip(shape)
            .border(if (active) 3.dp else 1.dp, Color.Black, shape)
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                onLongClick = onLongClick,
                onClick = onClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (pending) {
            TextMMD(WAITING, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, maxLines = 1)
        } else {
            Icon(icon, caption, Modifier.size(26.dp))
        }
    }
}

/** One of a set of choices. The chosen one is bold with a tick; tapping another sends [command]. */
@Composable
fun ChoiceRow(label: String, chosen: Boolean, command: Command) {
    val sending = Repo.pending == command
    Row(
        Modifier.fillMaxWidth().height(RowHeight).clickable(enabled = Repo.busy == null && !chosen) { Repo.run(command) }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextMMD(
            label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1,
            fontWeight = if (chosen || sending) FontWeight.Bold else null,
        )
        when {
            sending -> TextMMD(WAITING, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, maxLines = 1)
            chosen -> Icon(Icons.Outlined.Check, "Chosen")
        }
    }
    HorizontalDividerMMD(thickness = 1.dp)
}

/** Minus, the value, plus. The value keeps a fixed width so the buttons never move. */
@Composable
fun Stepper(value: String, enabled: Boolean, onLess: () -> Unit, onMore: () -> Unit) {
    val padding = PaddingValues(0.dp)
    OutlinedButtonMMD(onLess, Modifier.size(48.dp), enabled = enabled, contentPadding = padding) {
        Icon(Icons.Outlined.Remove, "Less")
    }
    TextMMD(
        value, Modifier.width(80.dp), textAlign = TextAlign.Center, maxLines = 1,
        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
    )
    OutlinedButtonMMD(onMore, Modifier.size(48.dp), enabled = enabled, contentPadding = padding) {
        Icon(Icons.Outlined.Add, "More")
    }
}

/**
 * A value being dialled in with a [Stepper]. Read and write it like a variable; writing marks it as waiting
 * to be sent.
 */
class Dial<T>(initial: T) {
    var value by mutableStateOf(initial)
        internal set

    /** True from a tap until what was dialled has been handed over, or turned out to need no sending. */
    internal var waiting by mutableStateOf(false)

    operator fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T = value

    operator fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, new: T) {
        value = new
        waiting = true
    }
}

/**
 * A value dialled in with a [Stepper]. It shows what the car has ([actual]) until tapped. Once the taps stop
 * for a moment, [send] goes out once with where they ended, so five taps are one command.
 *
 * Only a tap ever causes a send. When the car's own value changes, or a command fails, the dial follows the
 * car again; it never sends to "correct" the car. Leaving the page before the pause is up sends what was
 * dialled, once.
 */
@Composable
fun <T> dialled(actual: T, send: (T) -> Unit): Dial<T> {
    val dial = remember { Dial(actual) }
    val car = rememberUpdatedState(actual)
    val sender = rememberUpdatedState(send)
    // With nothing waiting, the dial is simply the car's value, including after a command that failed.
    LaunchedEffect(actual, Repo.settled) { if (!dial.waiting) dial.value = actual }
    LaunchedEffect(dial.value, dial.waiting) {
        if (!dial.waiting) return@LaunchedEffect
        delay(1500)
        // One thing at a time: a value dialled while another command is on its way goes when that is over.
        snapshotFlow { Repo.busy }.first { it == null }
        dial.waiting = false
        if (dial.value != car.value) sender.value(dial.value)
    }
    DisposableEffect(Unit) {
        onDispose {
            if (dial.waiting && dial.value != car.value) sender.value(dial.value)
            dial.waiting = false
        }
    }
    return dial
}

/**
 * Compact Tesla-style battery glyph with charge fill and a subtle tick where charging will stop.
 * Small on purpose: fits inline beside the percentage and range, and minimizes e-ink redraw area.
 */
@Composable
fun BatteryBar(percent: Int, limit: Int?, modifier: Modifier = Modifier) {
    Canvas(modifier.width(38.dp).height(16.dp)) {
        val line = 1.6.dp.toPx()
        val capW = 3.dp.toPx()
        val capGap = 1.5.dp.toPx()
        val bodyW = size.width - capW - capGap
        val corner = CornerRadius(3.dp.toPx())
        drawRoundRect(Color.Black, Offset(line / 2, line / 2), Size(bodyW - line, size.height - line), corner, Stroke(line))
        // Battery positive terminal nub on the right.
        val capH = size.height * 0.46f
        drawRoundRect(
            Color.Black,
            Offset(bodyW + capGap, (size.height - capH) / 2f),
            Size(capW, capH),
            CornerRadius(1.dp.toPx()),
        )
        val pad = line * 1.8f
        val innerW = (bodyW - 2 * pad).coerceAtLeast(0f)
        val innerH = (size.height - 2 * pad).coerceAtLeast(0f)
        drawRect(Color.Black, Offset(pad, pad), Size(innerW * percent.coerceIn(0, 100) / 100f, innerH))
        if (limit != null && limit in 1..99) {
            val x = pad + innerW * limit / 100f
            drawLine(Color.White, Offset(x, line), Offset(x, size.height - line), 2.4f * line)
            drawLine(Color.Black, Offset(x, 0f), Offset(x, size.height), line)
        }
    }
}

/**
 * One quiet line at the foot of every screen: what is happening, what went wrong, or how old the reading
 * is. A sleeping car is never woken just to look at it, so waking it is a button here.
 */
@Composable
fun StatusLine(extra: @Composable () -> Unit = {}) {
    val busy = Repo.busy
    // Normally the line is only there when something went wrong.
    // Progress and the age of the reading are for finding faults, and are a setting.
    if (!Store.statusBar && Repo.problem == null) return
    // Whether the car is asleep is not the person's concern: a command wakes it, and so does asking for an update.
    val text = if (Store.statusBar) busy ?: Repo.problem ?: Repo.fetchedAt?.let { "Updated ${ago(it)}" }.orEmpty()
    else Repo.problem.orEmpty()
    HorizontalDividerMMD(thickness = 1.dp)
    // 52dp: with the title bar and seven rows this is exactly what the Kompakt's screen holds.
    Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        TextMMD(
            if (Repo.demo) "Demo · $text" else text, Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, maxLines = 2,
        )
        extra()
    }
}

/**
 * Shows [position] in a maps app, and returns what to tell the person, if anything.
 *
 * A maps app that takes the standard `geo:` link opens right on the spot. Mudita's own Maps takes no link
 * of any kind (every form was tried on the phone), but its search understands coordinates, so for it the
 * coordinates are put on the clipboard and Maps is opened to paste them into.
 */
fun openInMaps(context: Context, position: Position, name: String): String? {
    val at = "%.5f, %.5f".format(java.util.Locale.US, position.latitude, position.longitude)
    try {
        val link = "geo:${position.latitude},${position.longitude}?q=${position.latitude},${position.longitude}(${Uri.encode(name)})"
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return null
    } catch (e: Exception) {
        // No maps app that takes links: fall through to Mudita's.
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Car", at))
    val maps = context.packageManager.getLaunchIntentForPackage("com.mudita.maps") ?: return "Copied. No maps app found."
    context.startActivity(maps.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    return "Copied. Paste into the Maps search."
}

/** The frame every screen about the car shares: a title, rows, and the status line pinned to the foot. */
@Composable
fun CarScreen(title: String, onBack: () -> Unit, rows: @Composable (car: CarState, idle: Boolean) -> Unit) {
    val car = Repo.car
    Column(Modifier.fillMaxSize()) {
        AppBar(title, onBack)
        if (car == null) {
            Note("Nothing to show")
        } else {
            // Every page is laid out to fit the Kompakt without scrolling. On a shorter screen or with larger
            // text the rows scroll, so the status line is never pushed off the bottom.
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { rows(car, Repo.busy == null) }
            StatusLine()
        }
    }
}
