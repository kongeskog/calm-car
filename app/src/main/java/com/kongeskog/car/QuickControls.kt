package com.kongeskog.car

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AcUnit
import androidx.compose.material.icons.outlined.Air
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.EvStation
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material.icons.outlined.Luggage
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Support
import androidx.compose.material.icons.outlined.Window
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mudita.mmd.components.buttons.OutlinedButtonMMD
import com.mudita.mmd.components.divider.HorizontalDividerMMD
import com.mudita.mmd.components.text.TextMMD

/**
 * The controls that can sit in the home screen's four quick-action slots.
 * Each knows its icon, active highlight, command, and optional safety confirmation.
 */
enum class QuickControl(val label: String, val shortLabel: String) {
    LOCK("Lock", "Lock"),
    CLIMATE("Climate", "Climate"),
    PORT("Charge port", "Port"),
    TRUNK("Trunk", "Trunk"),
    FRUNK("Open frunk", "Open frunk"),
    DEFROST("Defrost", "Defrost"),
    WINDOWS("Windows", "Windows"),
    SENTRY("Sentry", "Sentry"),
    CHARGE("Charging", "Charge"),
    WHEEL_HEAT("Wheel heat", "Wheel"),
    FLASH("Flash lights", "Flash"),
    HONK("Honk horn", "Honk"),
    START("Remote start", "Start"),
    MEDIA("Play / Pause", "Media");

    fun previewIcon(): ImageVector = when (this) {
        LOCK -> Icons.Outlined.Lock
        CLIMATE -> Icons.Outlined.AcUnit
        PORT -> Icons.Outlined.EvStation
        TRUNK -> Icons.Outlined.Luggage
        FRUNK -> Icons.Outlined.Inventory2
        DEFROST -> Icons.Outlined.Air
        WINDOWS -> Icons.Outlined.Window
        SENTRY -> Icons.Outlined.Shield
        CHARGE -> Icons.Outlined.Bolt
        WHEEL_HEAT -> Icons.Outlined.Support
        FLASH -> Icons.Outlined.LightMode
        HONK -> Icons.Outlined.Campaign
        START -> Icons.Outlined.Key
        MEDIA -> Icons.Outlined.PlayArrow
    }

    fun icon(car: CarState): ImageVector = when (this) {
        LOCK -> if (car.locked == false) Icons.Outlined.LockOpen else Icons.Outlined.Lock
        MEDIA -> if (car.mediaPlaying == true) Icons.Outlined.Pause else Icons.Outlined.PlayArrow
        else -> previewIcon()
    }

    fun active(car: CarState): Boolean = when (this) {
        LOCK -> car.locked == false
        CLIMATE -> car.climateOn == true
        PORT -> car.portOpen == true
        TRUNK -> car.trunkOpen == true || car.trunkMotion != TrunkMotion.NONE
        FRUNK -> car.frunkOpen == true
        DEFROST -> car.defrost == true
        WINDOWS -> car.windowsOpen == true
        SENTRY -> car.sentry == true
        CHARGE -> car.isCharging
        WHEEL_HEAT -> car.wheelHeat == true
        MEDIA -> car.mediaPlaying == true
        FLASH, HONK, START -> false
    }

    fun command(car: CarState): Command = when (this) {
        LOCK -> if (car.locked == true) Command.Unlock else Command.Lock
        CLIMATE -> Command.Climate(car.climateOn != true)
        PORT -> Command.Port(car.portOpen != true)
        TRUNK -> Command.Trunk
        FRUNK -> Command.Frunk
        DEFROST -> Command.Defrost(car.defrost != true)
        WINDOWS -> Command.Windows(vent = car.windowsOpen != true)
        SENTRY -> Command.Sentry(car.sentry != true)
        CHARGE -> Command.Charge(!car.isCharging)
        WHEEL_HEAT -> Command.WheelHeat(car.wheelHeat != true)
        FLASH -> Command.Flash
        HONK -> Command.Honk
        START -> Command.Start
        MEDIA -> Command.MediaToggle
    }

    /** Question and confirm button label for actions that cannot be undone from the phone; null otherwise. */
    fun confirm(): Pair<String, String>? = when (this) {
        FRUNK -> "Open the frunk?" to "Open"
        START -> "Allow driving?" to "Start"
        else -> null
    }

    /** Reason not to send right now without waking or billing the car, or null when ready. */
    fun blocked(car: CarState): String? {
        if (car.inService) return "Car is in service"
        if (car.serviceMode) return "Car is in service mode"
        return when (this) {
            TRUNK -> when (car.trunkMotion) {
                TrunkMotion.OPENING -> "Trunk is opening"
                TrunkMotion.CLOSING -> "Trunk is closing"
                TrunkMotion.NONE -> null
            }
            FRUNK -> if (car.frunkOpen == true) "Frunk is already open" else null
            CHARGE -> if (!car.pluggedIn) "Not plugged in" else null
            else -> null
        }
    }

    companion object {
        const val SLOTS = 4
        val DEFAULT = listOf(LOCK, CLIMATE, PORT, TRUNK)

        /** Parses a persisted comma-separated list, deduplicating and filling back to [SLOTS]. */
        fun parse(saved: String?): List<QuickControl> {
            val parsed = saved.orEmpty().split(',')
                .mapNotNull { token -> entries.firstOrNull { it.name == token.trim() } }
                .distinct()
                .take(SLOTS)
            if (parsed.size == SLOTS) return parsed
            return (parsed + DEFAULT.filter { it !in parsed }).take(SLOTS)
        }

        fun serialize(controls: List<QuickControl>): String = controls.take(SLOTS).joinToString(",") { it.name }

        /** Places [control] into [slot], swapping if [control] already occupies another slot. */
        fun replace(current: List<QuickControl>, slot: Int, control: QuickControl): List<QuickControl> {
            if (slot !in current.indices) return current
            val next = current.toMutableList()
            val existing = next.indexOf(control)
            if (existing >= 0) next[existing] = next[slot]
            next[slot] = control
            return next
        }

        /** Swaps the controls in [a] and [b]. */
        fun swap(current: List<QuickControl>, a: Int, b: Int): List<QuickControl> {
            if (a !in current.indices || b !in current.indices || a == b) return current
            val next = current.toMutableList()
            val tmp = next[a]
            next[a] = next[b]
            next[b] = tmp
            return next
        }
    }
}

/**
 * Tap-to-replace / tap-to-swap editor for the home screen's four quick controls, inspired by Kalmer's
 * tile reordering: no dragging, no overlays, pure black on white for E Ink.
 */
@Composable
fun QuickControlsScreen(initialSlot: Int?, onBack: () -> Unit) {
    val active = Store.quickControls
    var selectedSlot by remember(initialSlot) { mutableStateOf(initialSlot?.takeIf { it in 0 until QuickControl.SLOTS }) }
    var selectedControl by remember { mutableStateOf<QuickControl?>(null) }

    fun tapSlot(slot: Int) {
        val pickedControl = selectedControl
        val pickedSlot = selectedSlot
        when {
            pickedControl != null -> {
                Store.saveQuickControls(QuickControl.replace(active, slot, pickedControl))
                selectedControl = null
                selectedSlot = null
            }
            pickedSlot == null -> selectedSlot = slot
            pickedSlot == slot -> selectedSlot = null
            else -> {
                Store.saveQuickControls(QuickControl.swap(active, pickedSlot, slot))
                selectedSlot = null
            }
        }
    }

    fun tapControl(control: QuickControl) {
        val pickedSlot = selectedSlot
        when {
            pickedSlot != null -> {
                Store.saveQuickControls(QuickControl.replace(active, pickedSlot, control))
                selectedSlot = null
                selectedControl = null
            }
            selectedControl == control -> selectedControl = null
            else -> selectedControl = control
        }
    }

    val hint = when {
        selectedSlot != null -> "Tap below to replace ${active[selectedSlot!!].shortLabel}, or a slot to swap"
        selectedControl != null -> "Tap a slot above to place ${selectedControl!!.shortLabel}"
        else -> "Tap a slot above to replace or swap"
    }

    Column(Modifier.fillMaxSize()) {
        AppBar("Quick controls", onBack) {
            if (active != QuickControl.DEFAULT) {
                OutlinedButtonMMD(
                    onClick = {
                        Store.saveQuickControls(QuickControl.DEFAULT)
                        selectedSlot = null
                        selectedControl = null
                    },
                    modifier = Modifier.padding(end = 8.dp).height(38.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                ) {
                    TextMMD("Reset", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                }
            }
        }

        // Pinned 4-slot preview mirroring the home screen's quick-action bar.
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            active.forEachIndexed { index, control ->
                val picked = selectedSlot == index
                Column(
                    Modifier.weight(1f).clickable(remember { MutableInteractionSource() }, indication = null) { tapSlot(index) },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    SlotFrame(picked = picked, modifier = Modifier.fillMaxWidth().height(48.dp)) {
                        Icon(control.previewIcon(), control.label, Modifier.size(26.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    TextMMD(
                        control.shortLabel,
                        fontSize = 12.sp,
                        fontWeight = if (picked) FontWeight.Bold else null,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        TextMMD(
            hint,
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        HorizontalDividerMMD(thickness = 1.dp)

        // Unassigned controls only: no duplicates with the four active slots above.
        val available = QuickControl.entries.filter { it !in active }
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            available.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { control ->
                        val picked = selectedControl == control
                        SlotFrame(
                            picked = picked,
                            modifier = Modifier.weight(1f).height(70.dp)
                                .clickable(remember { MutableInteractionSource() }, indication = null) { tapControl(control) },
                        ) {
                            Column(
                                Modifier.align(Alignment.Center).padding(horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(control.previewIcon(), control.label, Modifier.size(24.dp))
                                Spacer(Modifier.height(4.dp))
                                TextMMD(
                                    control.shortLabel,
                                    fontSize = 13.sp,
                                    fontWeight = if (picked) FontWeight.Bold else null,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/**
 * Pure black-and-white tile box. When [picked], wears Kalmer's dashed outer frame so the selected slot or
 * control stands out immediately on E Ink without any dark fill that could ghost.
 */
@Composable
private fun SlotFrame(
    picked: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    Box(modifier) {
        if (picked) {
            Canvas(Modifier.matchParentSize()) {
                val pad = 4.dp.toPx()
                val stroke = 2.dp.toPx()
                val radius = 11.dp.toPx()
                drawRoundRect(
                    Color.Black,
                    Offset(-pad, -pad),
                    Size(size.width + pad * 2, size.height + pad * 2),
                    CornerRadius(radius),
                    Stroke(stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 6f))),
                )
            }
        }
        Box(
            Modifier.matchParentSize()
                .clip(shape)
                .border(if (picked) 2.5.dp else 1.dp, Color.Black, shape),
            contentAlignment = Alignment.Center,
            content = content,
        )
    }
}
