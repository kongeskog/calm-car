package com.kongeskog.car

import android.content.Context
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/**
 * Pure black (#000000) and white (#FFFFFF) 20-layer painter's-ordered front-left 3/4 E Ink
 * visualization for each supported Tesla model.
 *
 * Vector geometry is loaded lazily from `assets/car_models/<model>.json` (generated via Blender 4.2
 * LTS Freestyle by `blender/build_multi_models.py`) and compiled once per model into Compose Paths.
 * Fixed 440x254 viewport so lines never shift across state updates or vehicle switches.
 */
data class CarVisualSpec(
    val locked: Boolean = true,
    val frontLeftDoorOpen: Boolean = false,
    val rearLeftDoorOpen: Boolean = false,
    val frontRightDoorOpen: Boolean = false,
    val rearRightDoorOpen: Boolean = false,
    val frontLeftWindowOpen: Boolean = false,
    val rearLeftWindowOpen: Boolean = false,
    val frunkOpen: Boolean = false,
    val trunkOpen: Boolean = false,
    val chargePortOpen: Boolean = false,
    val charging: Boolean = false,
    val climateOn: Boolean = false,
    val sentryOn: Boolean = false,
    val headlightsOn: Boolean = false,
)

fun CarState.toVisualSpec(headlightsOn: Boolean = false): CarVisualSpec = CarVisualSpec(
    locked = locked != false,
    frontLeftDoorOpen = frontLeftDoorOpen,
    rearLeftDoorOpen = rearLeftDoorOpen,
    frontRightDoorOpen = frontRightDoorOpen,
    rearRightDoorOpen = rearRightDoorOpen,
    frontLeftWindowOpen = frontLeftWindowOpen,
    rearLeftWindowOpen = rearLeftWindowOpen,
    frunkOpen = frunkOpen == true,
    trunkOpen = trunkOpen == true,
    chargePortOpen = portOpen == true,
    charging = pluggedIn && portOpen != false,
    climateOn = climateOn == true,
    sentryOn = sentry == true,
    headlightsOn = headlightsOn,
)

private class CompiledOp(
    val path: Path,
    val fill: Color?,
    val stroke: Color?,
    val strokeWidth: Float,
    val dashEffect: PathEffect?,
)

private class CompiledModel(
    val viewW: Float,
    val viewH: Float,
    val layers: Map<String, List<CompiledOp>>,
)

private const val DEFAULT_VIEW_W = 440.0f
private const val DEFAULT_VIEW_H = 254.0f

internal fun visibleCarLayers(s: CarVisualSpec): List<String> = buildList {
    if (s.frontRightDoorOpen) add("door_fr_open")
    if (s.rearRightDoorOpen) add("door_rr_open")
    if (!s.frontRightDoorOpen) add(if (s.locked) "mirror_right_folded" else "mirror_right_unfolded")
    add("body")
    if (s.trunkOpen) add("trunk_open")
    if (s.climateOn) add("climate_on")
    if (s.frunkOpen) add("frunk_open")
    if (s.chargePortOpen || s.charging) add("charge_port_open")
    if (s.charging) add("charging_cable")
    if (s.rearLeftDoorOpen) {
        add("door_rl_open")
        add(if (s.rearLeftWindowOpen) "door_rl_open_win_open" else "door_rl_open_win_closed")
    } else {
        add("door_rl_closed")
        if (s.rearLeftWindowOpen) add("win_rl_open")
    }
    if (s.frontLeftDoorOpen) {
        add("door_fl_open")
        add(if (s.frontLeftWindowOpen) "door_fl_open_win_open" else "door_fl_open_win_closed")
    } else {
        add("door_fl_closed")
        if (s.frontLeftWindowOpen) add("win_fl_open")
        add(if (s.locked) "mirror_left_folded" else "mirror_left_unfolded")
    }
    if (s.sentryOn) add("sentry_on")
    if (s.headlightsOn) add("headlights_on")
}

private object CarVisualAssets {
    private val cache = ConcurrentHashMap<CarModel, CompiledModel>()

    fun load(context: Context, model: CarModel): CompiledModel {
        cache[model]?.let { return it }
        val loaded = parseAsset(context, model)
            ?: (if (model != CarModel.MODEL_3) cache[CarModel.MODEL_3] ?: parseAsset(context, CarModel.MODEL_3) else null)
            ?: CompiledModel(DEFAULT_VIEW_W, DEFAULT_VIEW_H, emptyMap())
        cache[model] = loaded
        return loaded
    }

    private fun parseAsset(context: Context, model: CarModel): CompiledModel? = try {
        val raw = context.assets.open("car_models/${model.id}.json").bufferedReader().use { it.readText() }
        val root = JSONObject(raw)
        val w = root.optDouble("w", DEFAULT_VIEW_W.toDouble()).toFloat()
        val h = root.optDouble("h", DEFAULT_VIEW_H.toDouble()).toFloat()
        val layersObj = root.optJSONObject("layers") ?: JSONObject()
        val layers = HashMap<String, List<CompiledOp>>()
        val keys = layersObj.keys()
        while (keys.hasNext()) {
            val lid = keys.next()
            val arr = layersObj.optJSONArray(lid) ?: continue
            val ops = ArrayList<CompiledOp>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val d = o.optString("d")
                if (d.isEmpty()) continue
                val kind = o.optString("k")
                val path = PathParser().parsePathString(d).toPath()
                when (kind) {
                    "bg" -> {
                        path.fillType = PathFillType.EvenOdd
                        ops += CompiledOp(path, Color.White, null, 0f, null)
                    }
                    "fill" -> {
                        path.fillType = PathFillType.EvenOdd
                        ops += CompiledOp(path, Color.Black, null, 0f, null)
                    }
                    "s" -> {
                        val sw = o.optDouble("sw", 1.0).toFloat()
                        val dashStr = o.optString("dash", "")
                        val dash = if (dashStr.isNotBlank()) {
                            val parts = dashStr.split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
                            if (parts.size >= 2) PathEffect.dashPathEffect(parts, 0f) else null
                        } else null
                        ops += CompiledOp(path, null, Color.Black, sw, dash)
                    }
                }
            }
            if (ops.isNotEmpty()) layers[lid] = ops
        }
        CompiledModel(w, h, layers)
    } catch (e: Exception) {
        Log.e("Car", "could not load car visual asset for ${model.id}: $e")
        null
    }
}

@Composable
fun CarVisual(
    model: CarModel,
    spec: CarVisualSpec,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val compiled = remember(model) { CarVisualAssets.load(context.applicationContext, model) }
    val active = remember(spec) { visibleCarLayers(spec) }
    Canvas(modifier.fillMaxWidth().aspectRatio(compiled.viewW / compiled.viewH)) {
        val scale = minOf(size.width / compiled.viewW, size.height / compiled.viewH)
        val dx = (size.width - compiled.viewW * scale) / 2f
        val dy = (size.height - compiled.viewH * scale) / 2f
        withTransform({
            translate(left = dx, top = dy)
            scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
        }) {
            for (id in active) {
                val ops = compiled.layers[id] ?: continue
                for (op in ops) {
                    op.fill?.let { drawPath(op.path, color = it, style = Fill) }
                    op.stroke?.let { strokeColor ->
                        drawPath(
                            op.path,
                            color = strokeColor,
                            style = Stroke(
                                width = op.strokeWidth,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                                pathEffect = op.dashEffect,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun Model3CarVisual(
    spec: CarVisualSpec,
    modifier: Modifier = Modifier,
) = CarVisual(CarModel.MODEL_3, spec, modifier)
