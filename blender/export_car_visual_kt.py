#!/usr/bin/env python3
"""
Generate `app/src/main/java/com/kongeskog/car/CarVisual.kt` from the exact same
20-layer official Tesla Model 3 Blender Freestyle geometry (`model3_layers.json`)
used in `docs/index.html`.
"""

from __future__ import annotations

import json
import re
from pathlib import Path
from typing import List

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
LAYERS_JSON = SCRIPT_DIR / "output" / "model3_layers.json"
OUT_KT = REPO_ROOT / "app" / "src" / "main" / "java" / "com" / "kongeskog" / "car" / "CarVisual.kt"


def _split_stroke_d(d: str, max_chars: int = 8000) -> List[str]:
    """Split a batched stroke `d` string cleanly on 'M' boundaries to keep Kotlin string literals compact."""
    if len(d) <= max_chars:
        return [d]
    subpaths = re.findall(r"M[^M]+", d)
    chunks: List[str] = []
    cur: List[str] = []
    cur_len = 0
    for sp in subpaths:
        if cur and cur_len + len(sp) > max_chars:
            chunks.append("".join(cur))
            cur = [sp]
            cur_len = len(sp)
        else:
            cur.append(sp)
            cur_len += len(sp)
    if cur:
        chunks.append("".join(cur))
    return chunks


def _kt_str(s: str) -> str:
    return '"' + s.replace("\\", "\\\\").replace('"', '\\"') + '"'


def generate_car_visual_kt() -> None:
    data = json.loads(LAYERS_JSON.read_text(encoding="utf-8"))
    view_w = float(data["view_w"])
    view_h = float(data["view_h"])
    layer_order: List[str] = data["layer_order"]
    layers: dict = data["layers"]

    # Slight 1.15x stroke weight boost (min 0.80f) so fine CAD lines stay razor-sharp at 213 dpi e-ink
    def scale_sw(sw: float) -> float:
        return round(max(0.80, sw * 1.15), 2)

    map_entries: List[str] = []
    for lid in layer_order:
        ops = layers.get(lid, [])
        if not ops:
            continue
        kt_ops: List[str] = []
        for op in ops:
            kind = op["kind"]
            d = op["d"]
            if kind == "bg_white":
                assert len(d) < 60000, f"bg_white too long in {lid}: {len(d)}"
                kt_ops.append(f"        VectorOp({_kt_str(d)}, Color.White, null, 0f, evenOdd = true),")
            elif kind == "eink_fill":
                assert len(d) < 60000, f"eink_fill too long in {lid}: {len(d)}"
                kt_ops.append(f"        VectorOp({_kt_str(d)}, Color.Black, null, 0f, evenOdd = true, einkOnly = true),")
            elif kind == "always_fill":
                assert len(d) < 60000, f"always_fill too long in {lid}: {len(d)}"
                kt_ops.append(f"        VectorOp({_kt_str(d)}, Color.Black, null, 0f, evenOdd = true),")
            elif kind in ("ext_stroke", "int_stroke"):
                sw = scale_sw(float(op["sw"]))
                dash_raw = op.get("dash")
                dash_arg = "null"
                if dash_raw:
                    vals = ", ".join(f"{float(v):.1f}f" for v in dash_raw.split(","))
                    dash_arg = f"floatArrayOf({vals})"
                is_int = kind == "int_stroke"
                stroke_col = "Color.White" if is_int else "Color.Black"
                extra = ", interior = true" if is_int else ""
                for chunk in _split_stroke_d(d):
                    if dash_arg == "null" and not extra:
                        kt_ops.append(f"        VectorOp({_kt_str(chunk)}, null, {stroke_col}, {sw}f),")
                    elif dash_arg == "null":
                        kt_ops.append(f"        VectorOp({_kt_str(chunk)}, null, {stroke_col}, {sw}f{extra}),")
                    else:
                        kt_ops.append(f"        VectorOp({_kt_str(chunk)}, null, {stroke_col}, {sw}f, {dash_arg}{extra}),")
        if kt_ops:
            map_entries.append(f'    "{lid}" to listOf(\n' + "\n".join(kt_ops) + "\n    ),")

    kt_source = f"""package com.kongeskog.car

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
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

/**
 * Official 2017-2023 Tesla Model 3 (2021 Refresh) front-left 3/4 e-ink visualization.
 * Extracted via Blender 4.2 LTS Freestyle (`blender/build_pages_studio.py` + `blender/export_car_visual_kt.py`)
 * from the exact same 20-layer painter's-ordered vector geometry as `docs/index.html`.
 *
 * Pure black (#000000) and white (#FFFFFF), zero animation, fixed 440x254 viewport so lines never shift.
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

private data class VectorOp(
    val d: String,
    val fill: Color?,
    val stroke: Color?,
    val strokeWidth: Float,
    val dash: FloatArray? = null,
    val evenOdd: Boolean = false,
    val einkOnly: Boolean = false,
    val interior: Boolean = false,
)

private class CompiledOp(
    val path: Path,
    val fill: Color?,
    val stroke: Color?,
    val strokeWidth: Float,
    val dashEffect: PathEffect?,
    val einkOnly: Boolean,
    val interior: Boolean,
)

private fun compile(ops: List<VectorOp>): List<CompiledOp> = ops.map {{ op ->
    CompiledOp(
        path = PathParser().parsePathString(op.d).toPath().apply {{
            if (op.evenOdd) fillType = PathFillType.EvenOdd
        }},
        fill = op.fill,
        stroke = op.stroke,
        strokeWidth = op.strokeWidth,
        dashEffect = op.dash?.let {{ PathEffect.dashPathEffect(it, 0f) }},
        einkOnly = op.einkOnly,
        interior = op.interior,
    )
}}

private const val CAR_VIEW_W = {view_w:.1f}f
private const val CAR_VIEW_H = {view_h:.1f}f

internal fun visibleCarLayers(s: CarVisualSpec): List<String> = buildList {{
    if (s.frontRightDoorOpen) add("door_fr_open")
    if (s.rearRightDoorOpen) add("door_rr_open")
    if (!s.frontRightDoorOpen) add(if (s.locked) "mirror_right_folded" else "mirror_right_unfolded")
    add("body")
    if (s.trunkOpen) add("trunk_open")
    if (s.climateOn) add("climate_on")
    if (s.frunkOpen) add("frunk_open")
    if (s.chargePortOpen || s.charging) add("charge_port_open")
    if (s.charging) add("charging_cable")
    if (s.rearLeftDoorOpen) {{
        add("door_rl_open")
        add(if (s.rearLeftWindowOpen) "door_rl_open_win_open" else "door_rl_open_win_closed")
    }} else {{
        add("door_rl_closed")
        if (s.rearLeftWindowOpen) add("win_rl_open")
    }}
    if (s.frontLeftDoorOpen) {{
        add("door_fl_open")
        add(if (s.frontLeftWindowOpen) "door_fl_open_win_open" else "door_fl_open_win_closed")
    }} else {{
        add("door_fl_closed")
        if (s.frontLeftWindowOpen) add("win_fl_open")
        add(if (s.locked) "mirror_left_folded" else "mirror_left_unfolded")
    }}
    if (s.sentryOn) add("sentry_on")
    if (s.headlightsOn) add("headlights_on")
}}

@Composable
fun Model3CarVisual(
    spec: CarVisualSpec,
    modifier: Modifier = Modifier,
    outlineOnly: Boolean = true,
) {{
    val compiled = remember {{ MODEL3_LAYERS.mapValues {{ compile(it.value) }} }}
    val active = remember(spec) {{ visibleCarLayers(spec) }}
    Canvas(modifier.fillMaxWidth().aspectRatio(CAR_VIEW_W / CAR_VIEW_H)) {{
        val scale = minOf(size.width / CAR_VIEW_W, size.height / CAR_VIEW_H)
        val dx = (size.width - CAR_VIEW_W * scale) / 2f
        val dy = (size.height - CAR_VIEW_H * scale) / 2f
        withTransform({{
            translate(left = dx, top = dy)
            scale(scaleX = scale, scaleY = scale, pivot = androidx.compose.ui.geometry.Offset.Zero)
        }}) {{
            for (id in active) {{
                val ops = compiled[id] ?: continue
                for (op in ops) {{
                    if (outlineOnly && op.einkOnly) continue
                    op.fill?.let {{ drawPath(op.path, color = it, style = Fill) }}
                    op.stroke?.let {{ baseStroke ->
                        val strokeColor = if (outlineOnly && op.interior) Color.Black else baseStroke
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
                    }}
                }}
            }}
        }}
    }}
}}

private val MODEL3_LAYERS: Map<String, List<VectorOp>> = mapOf(
{chr(10).join(map_entries)}
)
"""
    OUT_KT.write_text(kt_source, encoding="utf-8")
    print(f"Wrote {OUT_KT} ({OUT_KT.stat().st_size / 1024:.1f} KB, {len(map_entries)} layers)")


if __name__ == "__main__":
    generate_car_visual_kt()
