#!/usr/bin/env python3
"""
Extract a 20-layer painter's-ordered official Tesla Model 3 Freestyle SVG from
`tesla_model3_official_freestyle.blend` and build:
  1. `calm-car/blender/output/model3_layers.json` (reusable vector ops for web & Android Compose)
  2. `calm-car/docs/index.html` (single-file mobile-first interactive preview for GitHub Pages)

Every moving part (doors, windows, mirrors, frunk, trunk, charge port, US NACS cable,
climate waves, sentry eye, headlight beams) is extracted with exact 1-sample Cycles
pixel occlusion masks + clipped Freestyle strokes so ANY combination of the 14 toggles
renders with exact 3D occlusion and instant E-Ink <-> Outline style switching.

Usage:
  ~/.local/opt/blender/blender --background tesla_model3_official_freestyle.blend \
      --python-exit-code 1 --python build_pages_studio.py
"""

from __future__ import annotations

import argparse
import json
import math
import re
import shutil
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

import bpy
import numpy as np
from mathutils import Quaternion, Vector

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from import_and_setup_blender import (
    RENDER_3Q_SCALE,
    VIEW_3Q_H,
    VIEW_3Q_W,
    activate_camera,
    apply_visual_style,
    make_flat_material,
)
from svg_optimize import _parse_simple_path, _rdp, trace_binary_mask_to_svg_d

TMP_DIR = SCRIPT_DIR / "output" / "_studio_tmp"
LAYERS_JSON = SCRIPT_DIR / "output" / "model3_layers.json"
DOCS_HTML = REPO_ROOT / "docs" / "index.html"

PIVOT_NAMES = [
    "Door_LF_Spatial",
    "Door_LR_Spatial",
    "Door_RF_Spatial",
    "Door_RR_Spatial",
    "Door_LF_Mirror_Spatial",
    "Door_RF_Mirror_Spatial",
    "Window_LF_Spatial",
    "Window_LR_Spatial",
    "Window_RF_Spatial",
    "Window_RR_Spatial",
    "Hood_Spatial",
    "Trunk_Spatial",
    "Trunk_Bracket_Main_Spatial",
    "Trunk_Bracket2_Spatial",
    "Charge_Cap_Spatial",
]

# Painter's Z-order (back -> front)
LAYER_ORDER = [
    "door_fr_open",
    "door_rr_open",
    "mirror_right_folded",
    "mirror_right_unfolded",
    "body",
    "door_fr_closed_thru_glass",
    "door_rr_closed_thru_glass",
    "door_fr_thru_glass",
    "door_rr_thru_glass_fr_closed",
    "door_rr_thru_glass_fr_open",
    "trunk_open",
    "climate_on",
    "frunk_open",
    "charge_port_open",
    "charging_cable",
    "win_rl_open",
    "door_rl_open_win_closed",
    "door_rl_open_win_open",
    "win_fl_open",
    "mirror_left_folded",
    "mirror_left_unfolded",
    "door_fl_open_win_closed",
    "door_fl_open_win_open",
    "sentry_on",
    "headlights_on",
]


# ---------------------------------------------------------------------------
# Morphology & Geometry Helpers (Pure NumPy)
# ---------------------------------------------------------------------------
def dilate_mask(mask: np.ndarray, radius: int) -> np.ndarray:
    """Fast binary dilation with Chebyshev/box structuring element of `radius` pixels."""
    if radius <= 0 or not mask.any():
        return mask.copy()
    h, w = mask.shape
    # Separable 1D dilation (horizontal then vertical) — exact & blazing fast!
    pad_h = np.pad(mask, ((0, 0), (radius, radius)), mode="constant", constant_values=False)
    horiz = np.zeros_like(mask, dtype=bool)
    for dx in range(2 * radius + 1):
        horiz |= pad_h[:, dx : dx + w]
    pad_v = np.pad(horiz, ((radius, radius), (0, 0)), mode="constant", constant_values=False)
    out = np.zeros_like(mask, dtype=bool)
    for dy in range(2 * radius + 1):
        out |= pad_v[dy : dy + h, :]
    return out


def desc_meshes(root_name: str) -> Set[str]:
    root = bpy.data.objects.get(root_name)
    if root is None:
        return set()
    out: Set[str] = set()
    stack = [root]
    while stack:
        o = stack.pop()
        if o.type == "MESH":
            out.add(o.name)
        stack.extend(o.children)
    return out


def _format_poly_compact(pts: Sequence[Tuple[float, float]], closed: bool) -> str:
    if len(pts) < 2:
        return ""
    segs = [f"M{pts[0][0]:.1f},{pts[0][1]:.1f}"]
    px, py = round(pts[0][0], 1), round(pts[0][1], 1)
    for x, y in pts[1:]:
        rx, ry = round(x, 1), round(y, 1)
        if rx == px and ry == py:
            continue
        segs.append(f"L{rx:.1f},{ry:.1f}")
        px, py = rx, ry
    if len(segs) < 2:
        return ""
    if closed:
        segs.append("Z")
    return "".join(segs)


def _trace_mask_compact(mask_2d: np.ndarray, rdp_eps: float = 0.28, min_area: float = 0.8) -> str:
    """Vectorize a boolean mask to a compact 0.1px-precision SVG path string (evenodd)."""
    if mask_2d is None or not mask_2d.any():
        return ""
    mh, mw = mask_2d.shape
    raw_d = trace_binary_mask_to_svg_d(
        mask_2d,
        sx=float(VIEW_3Q_W) / float(mw),
        sy=float(VIEW_3Q_H) / float(mh),
        rdp_eps=rdp_eps,
        min_area=min_area,
    )
    if not raw_d:
        return ""
    # Re-format to 0.1px precision to stay lean
    out_parts = []
    for pts, closed in _parse_simple_path(raw_d):
        s = _format_poly_compact(pts, closed)
        if s:
            out_parts.append(s)
    return "".join(out_parts)


def _clip_polyline_to_mask(
    pts: List[Tuple[float, float]],
    closed: bool,
    keep_mask: np.ndarray,
    src_w: float,
    src_h: float,
) -> List[Tuple[List[Tuple[float, float]], bool]]:
    """Clip a polyline in raw SVG pixel space (src_w x src_h) against `keep_mask` (H x W).
    Extends kept runs by 1 boundary vertex across mask entry/exit so seams join cleanly.
    """
    mh, mw = keep_mask.shape
    sx = mw / src_w
    sy = mh / src_h

    def inside(pt: Tuple[float, float]) -> bool:
        cx = int(round(pt[0] * sx))
        cy = int(round(pt[1] * sy))
        if 0 <= cx < mw and 0 <= cy < mh:
            return bool(keep_mask[cy, cx])
        return False

    flags = [inside(p) for p in pts]
    if all(flags):
        return [(pts, closed)]
    if not any(flags):
        return []

    work_pts = list(pts) + ([pts[0]] if closed else [])
    work_flags = list(flags) + ([flags[0]] if closed else [])
    n = len(work_pts)

    runs: List[Tuple[List[Tuple[float, float]], bool]] = []
    i = 0
    while i < n:
        if not work_flags[i]:
            i += 1
            continue
        start = max(0, i - 1)
        j = i
        while j < n and work_flags[j]:
            j += 1
        end = min(n - 1, j)
        seg = work_pts[start : end + 1]
        if len(seg) >= 2:
            runs.append((seg, False))
        i = j
    return runs


# ---------------------------------------------------------------------------
# Pose Controller (reads exact baked poses from frames 1..15)
# ---------------------------------------------------------------------------
class Model3Rig:
    def __init__(self, scene: bpy.types.Scene) -> None:
        self.scene = scene
        self.poses: Dict[str, Dict[str, Tuple[Vector, Quaternion, Vector]]] = {}

        def snap(frame: int, names: Iterable[str]) -> Dict[str, Tuple[Vector, Quaternion, Vector]]:
            scene.frame_set(frame)
            bpy.context.view_layer.update()
            res = {}
            for nm in names:
                o = bpy.data.objects.get(nm)
                if o is not None:
                    o.rotation_mode = "QUATERNION"
                    res[nm] = (o.location.copy(), o.rotation_quaternion.copy(), o.scale.copy())
            return res

        # Snapshot exact closed/folded/unfolded/vented/open poses from the baked timeline
        p_locked = snap(1, PIVOT_NAMES)
        p_unlocked = snap(2, PIVOT_NAMES)
        p_dfl = snap(3, ["Door_LF_Spatial", "Door_LF_Mirror_Spatial"])
        p_drl = snap(4, ["Door_LR_Spatial"])
        p_dfr = snap(5, ["Door_RF_Spatial", "Door_RF_Mirror_Spatial"])
        p_drr = snap(6, ["Door_RR_Spatial"])
        p_vent = snap(8, ["Window_LF_Spatial", "Window_LR_Spatial"])
        p_frunk = snap(9, ["Hood_Spatial"])
        p_trunk = snap(10, ["Trunk_Spatial", "Trunk_Bracket_Main_Spatial", "Trunk_Bracket2_Spatial"])
        p_cp = snap(11, ["Charge_Cap_Spatial"])

        for nm in PIVOT_NAMES:
            self.poses[nm] = {"closed": p_unlocked[nm]}

        self.poses["Door_LF_Mirror_Spatial"]["folded"] = p_locked["Door_LF_Mirror_Spatial"]
        self.poses["Door_RF_Mirror_Spatial"]["folded"] = p_locked["Door_RF_Mirror_Spatial"]
        self.poses["Door_LF_Spatial"]["open"] = p_dfl["Door_LF_Spatial"]
        self.poses["Door_LR_Spatial"]["open"] = p_drl["Door_LR_Spatial"]
        self.poses["Door_RF_Spatial"]["open"] = p_dfr["Door_RF_Spatial"]
        self.poses["Door_RR_Spatial"]["open"] = p_drr["Door_RR_Spatial"]
        self.poses["Window_LF_Spatial"]["vented"] = p_vent["Window_LF_Spatial"]
        self.poses["Window_LR_Spatial"]["vented"] = p_vent["Window_LR_Spatial"]
        self.poses["Hood_Spatial"]["open"] = p_frunk["Hood_Spatial"]
        for nm in ("Trunk_Spatial", "Trunk_Bracket_Main_Spatial", "Trunk_Bracket2_Spatial"):
            self.poses[nm]["open"] = p_trunk[nm]
        self.poses["Charge_Cap_Spatial"]["open"] = p_cp["Charge_Cap_Spatial"]

        # Clear animation data from all objects so manual pose/visibility updates stick reliably!
        for obj in bpy.data.objects:
            if obj.animation_data:
                obj.animation_data_clear()

        self.cable_objs = [bpy.data.objects[n] for n in desc_meshes("ChargePort")]
        self.overlay_bolt = [o for o in [bpy.data.objects.get("Overlay_ChargingBolt")] if o]
        self.overlay_climate = [o for o in [bpy.data.objects.get("Overlay_ClimateWaves")] if o]
        self.overlay_sentry = [
            o for n in ("Overlay_SentryOuter", "Overlay_SentryPupil", "Overlay_SentryGlint")
            if (o := bpy.data.objects.get(n)) is not None
        ]
        self.overlay_headlights = [o for o in [bpy.data.objects.get("Overlay_HeadlightBeams")] if o]
        self.mirror_lf_objs = [bpy.data.objects[n] for n in desc_meshes("Door_LF_Mirror_Spatial")]
        self.mirror_rf_objs = [bpy.data.objects[n] for n in desc_meshes("Door_RF_Mirror_Spatial")]

    def _set_pivot(self, name: str, key: str) -> None:
        o = bpy.data.objects.get(name)
        if o is None or name not in self.poses or key not in self.poses[name]:
            return
        loc, quat, scl = self.poses[name][key]
        o.rotation_mode = "QUATERNION"
        o.location = loc.copy()
        o.rotation_quaternion = quat.copy()
        o.scale = scl.copy()

    def _set_vis(self, objs: Sequence[bpy.types.Object], visible: bool) -> None:
        for o in objs:
            o.hide_viewport = not visible
            o.hide_render = not visible

    def set_pose(
        self,
        *,
        door_fl: bool = False,
        door_rl: bool = False,
        door_fr: bool = False,
        door_rr: bool = False,
        win_fl: bool = False,
        win_rl: bool = False,
        frunk: bool = False,
        trunk: bool = False,
        charge_port: bool = False,
        charging: bool = False,
        climate: bool = False,
        sentry: bool = False,
        headlights: bool = False,
        show_mirror_lf: bool = False,
        fold_mirror_lf: bool = False,
        show_mirror_rf: bool = False,
        fold_mirror_rf: bool = False,
    ) -> None:
        self._set_pivot("Door_LF_Spatial", "open" if door_fl else "closed")
        self._set_pivot("Door_LR_Spatial", "open" if door_rl else "closed")
        self._set_pivot("Door_RF_Spatial", "open" if door_fr else "closed")
        self._set_pivot("Door_RR_Spatial", "open" if door_rr else "closed")
        self._set_pivot("Door_LF_Mirror_Spatial", "folded" if fold_mirror_lf else "closed")
        self._set_pivot("Door_RF_Mirror_Spatial", "folded" if fold_mirror_rf else "closed")
        self._set_pivot("Window_LF_Spatial", "vented" if win_fl else "closed")
        self._set_pivot("Window_LR_Spatial", "vented" if win_rl else "closed")
        self._set_pivot("Window_RF_Spatial", "closed")
        self._set_pivot("Window_RR_Spatial", "closed")
        self._set_pivot("Hood_Spatial", "open" if frunk else "closed")
        for tn in ("Trunk_Spatial", "Trunk_Bracket_Main_Spatial", "Trunk_Bracket2_Spatial"):
            self._set_pivot(tn, "open" if trunk else "closed")
        self._set_pivot("Charge_Cap_Spatial", "open" if (charge_port or charging) else "closed")

        self._set_vis(self.mirror_lf_objs, show_mirror_lf)
        self._set_vis(self.mirror_rf_objs, show_mirror_rf)
        self._set_vis(self.cable_objs + self.overlay_bolt, charging)
        self._set_vis(self.overlay_climate, climate)
        self._set_vis(self.overlay_sentry, sentry)
        self._set_vis(self.overlay_headlights, headlights)
        bpy.context.view_layer.update()


# ---------------------------------------------------------------------------
# Cycles Flat Mask & Freestyle SVG Pass Runners
# ---------------------------------------------------------------------------
def _set_world_color(scene: bpy.types.Scene, rgba: Tuple[float, float, float, float]) -> None:
    if scene.world is None:
        scene.world = bpy.data.worlds.new("World_Studio")
    scene.world.use_nodes = True
    wnt = scene.world.node_tree
    wnt.nodes.clear()
    wout = wnt.nodes.new("ShaderNodeOutputWorld")
    wbg = wnt.nodes.new("ShaderNodeBackground")
    wbg.inputs["Color"].default_value = rgba
    wbg.inputs["Strength"].default_value = 1.0
    wnt.links.new(wbg.outputs["Background"], wout.inputs["Surface"])


def _render_flat_r_channel(scene: bpy.types.Scene, tag: str) -> np.ndarray:
    """Fast 1-sample flat Cycles pass returning top-down R channel float array [0..1]."""
    tmp_png = TMP_DIR / f"_flat_{tag}.png"
    prev_fs = scene.render.use_freestyle
    prev_svg = scene.svg_export.use_svg_export
    prev_samples = scene.cycles.samples
    prev_path = scene.render.filepath
    try:
        scene.render.use_freestyle = False
        scene.svg_export.use_svg_export = False
        scene.cycles.samples = 1
        scene.render.filepath = str(tmp_png)
        bpy.ops.render.render(write_still=True)

        img = bpy.data.images.load(str(tmp_png), check_existing=False)
        w, h = img.size[0], img.size[1]
        arr = np.empty(w * h * 4, dtype=np.float32)
        img.pixels.foreach_get(arr)
        bpy.data.images.remove(img)
        return arr.reshape((h, w, 4))[::-1, :, 0]
    finally:
        scene.render.use_freestyle = prev_fs
        scene.svg_export.use_svg_export = prev_svg
        scene.cycles.samples = prev_samples
        scene.render.filepath = prev_path
        if tmp_png.exists():
            tmp_png.unlink()


def render_id_mask(scene: bpy.types.Scene, target_names: Set[str], tag: str) -> np.ndarray:
    """Exact Z-buffered boolean mask (True = visible pixel of any object in `target_names`)."""
    scene.cycles.max_bounces = 0
    scene.cycles.transparent_max_bounces = 0
    mat_white = make_flat_material("_Mask_White", (1.0, 1.0, 1.0, 1.0))
    mat_black = make_flat_material("_Mask_Black", (0.0, 0.0, 0.0, 1.0))
    _set_world_color(scene, (0.0, 0.0, 0.0, 1.0))
    for obj in bpy.data.objects:
        if obj.type != "MESH":
            continue
        m = mat_white if obj.name in target_names else mat_black
        if len(obj.data.materials) == 0:
            obj.data.materials.append(m)
        else:
            for idx in range(len(obj.data.materials)):
                obj.data.materials[idx] = m
    r = _render_flat_r_channel(scene, f"id_{tag}")
    return r > 0.5


def render_eink_black_mask(
    scene: bpy.types.Scene,
    tag: str,
    *,
    transparent_glass: bool = False,
) -> np.ndarray:
    """Exact Z-buffered boolean mask of #000000 e-ink accent regions in the current pose."""
    apply_visual_style(
        scene,
        style_name="eink",
        line_scale=RENDER_3Q_SCALE * 0.90,
        transparent_glass=transparent_glass,
    )
    r = _render_flat_r_channel(scene, f"eink_{tag}")
    return r < 0.5


def _collect_freestyle_svg(tag: str, png_path: Path, prefix: str = "raw") -> Path:
    found = None
    for cand in (
        TMP_DIR / f"_fs_{tag}0001.svg",
        Path(f"{png_path}0001.svg"),
        png_path.with_suffix(".svg"),
    ):
        if cand.exists():
            found = cand
            break
    if found is None:
        svgs = sorted(TMP_DIR.glob(f"_fs_{tag}*.svg"), key=lambda p: p.stat().st_mtime, reverse=True)
        if svgs:
            found = svgs[0]
    if found is None:
        raise FileNotFoundError(f"Freestyle did not emit SVG for {tag}")
    if png_path.exists():
        png_path.unlink()
    out_svg = TMP_DIR / f"{prefix}_{tag}.svg"
    shutil.move(str(found), str(out_svg))
    return out_svg


def render_freestyle_raw_svg(
    scene: bpy.types.Scene,
    tag: str,
    *,
    only_linesets: Optional[Set[str]] = None,
    transparent_glass: bool = False,
    sentinel_interior: bool = True,
) -> Path:
    """Render Pass-A Freestyle vector strokes (optionally tagging LS_Interior_Open in sentinel blue)."""
    apply_visual_style(
        scene,
        style_name="outline",
        line_scale=RENDER_3Q_SCALE * 0.90,
        transparent_glass=transparent_glass,
    )
    vl = scene.view_layers[0]
    for ls in vl.freestyle_settings.linesets:
        if ls.name == "LS_Interior_Open":
            ls.linestyle.color = (0.0, 0.0, 1.0) if sentinel_interior else (0.0, 0.0, 0.0)
        if only_linesets is not None:
            ls.show_render = ls.name in only_linesets
        else:
            # Disable synthetic Roof_Dividers_Surface in both modes (transparent mode uses real Pass B roof geometry;
            # opaque mode stays clean without synthetic drawn-on roof dividers).
            ls.show_render = (not ls.name.startswith("LS_ThroughGlass_")) and (ls.name != "LS_Roof_Dividers_Surface")

    scene.frame_set(1)
    png_path = TMP_DIR / f"_fs_{tag}.png"
    scene.render.filepath = str(png_path)
    bpy.ops.render.render(write_still=True)
    return _collect_freestyle_svg(tag, png_path, prefix="raw")


def render_freestyle_through_glass_svg(
    scene: bpy.types.Scene,
    tag: str,
    *,
    only_tg_linesets: Optional[Set[str]] = None,
    hide_glass_names: Optional[Set[str]] = None,
) -> Path:
    """Render Pass-B Freestyle strokes with clear glass temporarily hidden so roof dividers,
    front Autopilot camera notch, rearview mirror, cabin contours, or open right-side doors
    draw cleanly through glass.
    """
    apply_visual_style(
        scene,
        style_name="outline",
        line_scale=RENDER_3Q_SCALE * 0.90,
        transparent_glass=True,
    )
    vl = scene.view_layers[0]
    if hide_glass_names is not None:
        clear_objs = [o for o in bpy.data.objects if o.type == "MESH" and o.name in hide_glass_names]
    else:
        clear_objs = [o for o in bpy.data.objects if o.type == "MESH" and bool(o.get("is_clear_glass", False))]
    active_ls = (
        only_tg_linesets
        if only_tg_linesets is not None
        else {"LS_ThroughGlass_Roof", "LS_ThroughGlass_Cabin", "LS_ThroughGlass_FarBody"}
    )
    saved_hide = {o.name: o.hide_render for o in clear_objs}
    prev_samples = scene.cycles.samples
    tg_tag = f"tg_{tag}"
    png_path = TMP_DIR / f"_fs_{tg_tag}.png"

    try:
        for o in clear_objs:
            o.hide_render = True
        for ls in vl.freestyle_settings.linesets:
            ls.show_render = ls.name in active_ls
        scene.cycles.samples = 1
        scene.frame_set(1)
        scene.render.filepath = str(png_path)
        bpy.ops.render.render(write_still=True)
        return _collect_freestyle_svg(tg_tag, png_path, prefix="raw")
    finally:
        for o in clear_objs:
            o.hide_render = saved_hide[o.name]
        scene.cycles.samples = prev_samples


# ---------------------------------------------------------------------------
# SVG Stroke Parsing, Mask Clipping & Batching
# ---------------------------------------------------------------------------
def extract_batched_strokes(
    raw_svg_path: Path,
    keep_mask: Optional[np.ndarray],
    rdp_eps: float = 0.28,
    min_sw: float = 0.65,
) -> List[dict]:
    """Parse raw Blender Freestyle SVG, optionally clip polylines to `keep_mask`,
    simplify with RDP, scale to 440x254, and batch identical styles into compact ops.

    Returns list of dicts:
      {"kind": "ext_stroke" | "int_stroke", "d": "...", "sw": 1.3, "dash": "5.4,4.5" | None}
    """
    tree = ET.parse(raw_svg_path)
    root = tree.getroot()

    def _num(s: str | None, default: float) -> float:
        if not s:
            return default
        m = re.search(r"[\d.]+", s)
        return float(m.group(0)) if m else default

    src_w = _num(root.attrib.get("width"), float(VIEW_3Q_W * RENDER_3Q_SCALE))
    src_h = _num(root.attrib.get("height"), float(VIEW_3Q_H * RENDER_3Q_SCALE))
    if "viewBox" in root.attrib:
        parts = [float(x) for x in root.attrib["viewBox"].replace(",", " ").split()]
        if len(parts) == 4:
            src_w, src_h = parts[2], parts[3]

    sx = float(VIEW_3Q_W) / src_w
    sy = float(VIEW_3Q_H) / src_h
    stroke_scale = 0.5 * (sx + sy)

    # Group by (kind, rounded_sw, dash_str) preserving render order of buckets
    buckets: Dict[Tuple[str, float, Optional[str]], List[str]] = defaultdict(list)

    for el in root.iter():
        if el.tag.split("}")[-1] != "path":
            continue
        d_str = el.attrib.get("d", "")
        if not d_str:
            continue

        style_map: Dict[str, str] = {}
        if "style" in el.attrib:
            for item in el.attrib["style"].split(";"):
                if ":" in item:
                    k, v = item.split(":", 1)
                    style_map[k.strip()] = v.strip()

        stroke_raw = el.attrib.get("stroke", style_map.get("stroke", "none")).strip().lower()
        if not stroke_raw or stroke_raw == "none":
            continue

        # Detect sentinel blue for LS_Interior_Open
        is_interior = False
        if stroke_raw in ("#0000ff", "blue", "rgb(0,0,255)", "rgb(0, 0, 255)"):
            is_interior = True
        else:
            m = re.match(r"rgb\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*\)", stroke_raw)
            if m and int(m.group(3)) > 200 and int(m.group(1)) < 50 and int(m.group(2)) < 50:
                is_interior = True
            elif stroke_raw.startswith("#") and len(stroke_raw) == 7:
                r_c, g_c, b_c = int(stroke_raw[1:3], 16), int(stroke_raw[3:5], 16), int(stroke_raw[5:7], 16)
                if b_c > 200 and r_c < 50 and g_c < 50:
                    is_interior = True

        kind = "int_stroke" if is_interior else "ext_stroke"
        sw_raw = el.attrib.get("stroke-width", style_map.get("stroke-width"))
        dash_raw = el.attrib.get("stroke-dasharray", style_map.get("stroke-dasharray"))

        sw = round(max(min_sw, _num(sw_raw, 1.4) * stroke_scale), 2)
        dash_str = None
        if dash_raw and dash_raw != "none":
            dvals = [f"{float(v) * stroke_scale:.1f}" for v in re.findall(r"[\d.]+", dash_raw)]
            if dvals:
                dash_str = ",".join(dvals)

        for pts, closed in _parse_simple_path(d_str):
            if keep_mask is not None:
                clipped_runs = _clip_polyline_to_mask(pts, closed, keep_mask, src_w, src_h)
            else:
                clipped_runs = [(pts, closed)]

            for run_pts, run_closed in clipped_runs:
                scaled = [(x * sx, y * sy) for (x, y) in run_pts]
                if len(scaled) < 2:
                    continue
                simp = _rdp(scaled, rdp_eps) if not run_closed else _rdp(scaled, rdp_eps * 0.75)
                if len(simp) < 2:
                    continue
                if not run_closed and len(simp) == 2:
                    if math.hypot(simp[1][0] - simp[0][0], simp[1][1] - simp[0][1]) < 0.7:
                        continue
                seg = _format_poly_compact(simp, run_closed)
                if seg:
                    buckets[(kind, sw, dash_str)].append(seg)

    # Order: interior strokes first (over cabin cavity fill), then exterior strokes sorted thin -> bold!
    ops: List[dict] = []
    ordered_keys = sorted(buckets.keys(), key=lambda k: (0 if k[0] == "int_stroke" else 1, k[1], k[2] or ""))
    for kind, sw, dash_str in ordered_keys:
        segs = buckets[(kind, sw, dash_str)]
        if segs:
            ops.append({"kind": kind, "d": "".join(segs), "sw": sw, "dash": dash_str})
    return ops


# ---------------------------------------------------------------------------
# Main 20-Layer Extraction Pipeline
# ---------------------------------------------------------------------------
def extract_all_layers(transparent_glass: bool = False) -> Dict[str, List[dict]]:
    scene = bpy.context.scene
    activate_camera(scene, "Cam_CalmCar_3Q")
    TMP_DIR.mkdir(parents=True, exist_ok=True)

    rig = Model3Rig(scene)

    # Descendant mesh sets for every closure
    m_hood = desc_meshes("Hood_Spatial")
    m_frunk_open = m_hood | {"Interior_Frunk"}
    m_trunk_closed = desc_meshes("Trunk_Spatial")
    m_trunk_open = desc_meshes("Trunk_Bracket_Main_Spatial") | desc_meshes("Trunk_Bracket2_Spatial")
    m_cp_closed = desc_meshes("Charge_Cap_Spatial")
    m_cp_open = m_cp_closed | {"Chargeport_1"}
    m_cable = desc_meshes("ChargePort") | {"Overlay_ChargingBolt"}
    m_win_rl = desc_meshes("Window_LR_Spatial")
    m_door_rl = desc_meshes("Door_LR_Spatial")
    m_win_fl = desc_meshes("Window_LF_Spatial")
    m_mirror_lf = desc_meshes("Door_LF_Mirror_Spatial")
    m_mirror_rf = desc_meshes("Door_RF_Mirror_Spatial")
    m_door_fl_no_mir = desc_meshes("Door_LF_Spatial") - m_mirror_lf
    m_door_fl_with_mir = desc_meshes("Door_LF_Spatial")
    m_door_fr = desc_meshes("Door_RF_Spatial")
    m_door_rr = desc_meshes("Door_RR_Spatial")

    layers: Dict[str, List[dict]] = {}

    # --- 1. Base closed car (mirrors hidden) + closed closure cutout masks ---
    mode_tag = "transparent-glass" if transparent_glass else "opaque"
    print(f"[1/20] Extracting core `body` ({mode_tag}) & closed cutout masks...")
    rig.set_pose()  # all closed, both mirrors hidden, overlays hidden
    all_visible_body_meshes = {o.name for o in bpy.data.objects if o.type == "MESH" and not o.hide_render}

    mask_body = render_id_mask(scene, all_visible_body_meshes, "body")
    near_glass_names = {"Windows_Top", "Window_LF", "Window_LR"}
    mask_near_glass = render_id_mask(scene, near_glass_names, "near_glass") if transparent_glass else np.zeros_like(mask_body)
    closed_trunk = render_id_mask(scene, m_trunk_closed, "closed_trunk")
    closed_hood = render_id_mask(scene, m_hood, "closed_hood")
    closed_cp = render_id_mask(scene, m_cp_closed, "closed_cp")
    closed_win_rl = render_id_mask(scene, m_win_rl, "closed_win_rl")
    closed_door_rl = render_id_mask(scene, m_door_rl, "closed_door_rl")
    closed_win_fl = render_id_mask(scene, m_win_fl, "closed_win_fl")
    closed_door_fl = render_id_mask(scene, m_door_fl_no_mir, "closed_door_fl")

    eink_body = render_eink_black_mask(scene, "body", transparent_glass=transparent_glass)
    svg_body_tg = render_freestyle_through_glass_svg(scene, "body") if transparent_glass else None
    svg_body = render_freestyle_raw_svg(
        scene,
        "body",
        transparent_glass=transparent_glass,
        sentinel_interior=(not transparent_glass),
    )

    body_ops: List[dict] = []
    d_body_bg = _trace_mask_compact(mask_body, rdp_eps=0.35, min_area=10.0)
    if d_body_bg:
        body_ops.append({"kind": "bg_white", "d": d_body_bg})
    d_body_eink = _trace_mask_compact(eink_body & mask_body, rdp_eps=0.30, min_area=1.0)
    if d_body_eink:
        body_ops.append({"kind": "eink_fill", "d": d_body_eink})
    if svg_body_tg is not None:
        body_ops.extend(
            extract_batched_strokes(
                svg_body_tg,
                keep_mask=dilate_mask(mask_near_glass, 3),
                rdp_eps=0.28,
                min_sw=0.45,
            )
        )
    body_ops.extend(extract_batched_strokes(svg_body, keep_mask=None, rdp_eps=0.28))
    layers["body"] = body_ops

    def extract_patch_layer(
        layer_id: str,
        pose_kwargs: dict,
        open_mask_objs: Set[str],
        *,
        closed_cutout: Optional[np.ndarray] = None,
        cutout_dilate: int = 2,
        open_dilate: int = 0,
        stroke_dilate: int = 4,
        fill_kind: str = "eink_fill",
        include_white_bg: bool = True,
        only_linesets: Optional[Set[str]] = None,
        sentinel_interior: Optional[bool] = None,
    ) -> List[dict]:
        rig.set_pose(**pose_kwargs)
        m_open = render_id_mask(scene, open_mask_objs, layer_id) if open_mask_objs else np.zeros_like(mask_body)
        if closed_cutout is not None:
            m_erase = dilate_mask(closed_cutout, cutout_dilate) | dilate_mask(m_open, open_dilate)
        else:
            m_erase = dilate_mask(m_open, open_dilate)

        ops: List[dict] = []
        if include_white_bg and m_erase.any():
            d_bg = _trace_mask_compact(m_erase, rdp_eps=0.30, min_area=1.5)
            if d_bg:
                ops.append({"kind": "bg_white", "d": d_bg})

        if fill_kind != "none" and m_erase.any():
            eink_m = render_eink_black_mask(scene, layer_id, transparent_glass=transparent_glass)
            fill_mask = eink_m & dilate_mask(m_erase, 1)
            d_fill = _trace_mask_compact(fill_mask, rdp_eps=0.28, min_area=0.9)
            if d_fill:
                ops.append({"kind": fill_kind, "d": d_fill})

        keep_strokes = None if only_linesets is not None else dilate_mask(m_erase, stroke_dilate)
        if transparent_glass and only_linesets is None and m_erase.any():
            tg_svg = render_freestyle_through_glass_svg(scene, layer_id)
            ops.extend(extract_batched_strokes(tg_svg, keep_mask=keep_strokes, rdp_eps=0.28, min_sw=0.45))

        use_sentinel = (not transparent_glass) if sentinel_interior is None else sentinel_interior
        raw_svg = render_freestyle_raw_svg(
            scene,
            layer_id,
            only_linesets=only_linesets,
            transparent_glass=transparent_glass,
            sentinel_interior=use_sentinel,
        )
        ops.extend(extract_batched_strokes(raw_svg, keep_mask=keep_strokes, rdp_eps=0.28))
        return ops

    # --- 2..5. Back layers (drawn BEFORE body) ---
    print("[2/20] Extracting `door_fr_open`...")
    layers["door_fr_open"] = extract_patch_layer(
        "door_fr_open",
        dict(door_fr=True, show_mirror_rf=True, fold_mirror_rf=False),
        m_door_fr,
        open_dilate=1,
        stroke_dilate=5,
    )

    print("[3/20] Extracting `door_rr_open`...")
    layers["door_rr_open"] = extract_patch_layer(
        "door_rr_open",
        dict(door_rr=True),
        m_door_rr,
        open_dilate=1,
        stroke_dilate=5,
    )

    def extract_right_door_thru_glass(
        layer_id: str,
        pose_kwargs: dict,
        door_objs: Set[str],
        lineset_name: str,
        *,
        keep_own_window: Optional[str] = None,
        min_sw: float = 0.56,
    ) -> List[dict]:
        if not transparent_glass:
            return []
        rig.set_pose(**pose_kwargs)
        all_clear = {"Windows_Top", "Window_LF", "Window_LR", "Window_RF", "Window_RR"}
        hide_glass = all_clear - ({keep_own_window} if keep_own_window else set())
        hide_objs = [o for o in bpy.data.objects if o.type == "MESH" and o.name in hide_glass]
        saved = {o.name: o.hide_render for o in hide_objs}
        try:
            for o in hide_objs:
                o.hide_render = True
            m_vis = render_id_mask(scene, door_objs, f"tg_{layer_id}") & mask_near_glass
        finally:
            for o in hide_objs:
                o.hide_render = saved[o.name]
        print(f"    {layer_id}: {int(m_vis.sum())} px visible through transparent glass")
        if not m_vis.any():
            return []
        tg_svg = render_freestyle_through_glass_svg(
            scene,
            layer_id,
            only_tg_linesets={lineset_name},
            hide_glass_names=hide_glass,
        )
        return extract_batched_strokes(tg_svg, keep_mask=dilate_mask(m_vis, 4), rdp_eps=0.28, min_sw=min_sw)

    print("[3b/20] Extracting closed & open right-door through-glass layers...")
    layers["door_fr_closed_thru_glass"] = extract_right_door_thru_glass(
        "door_fr_closed_thru_glass",
        dict(),
        m_door_fr - {"Window_RF"},
        "LS_ThroughGlass_DoorRF",
        keep_own_window=None,
        min_sw=0.54,
    )
    layers["door_rr_closed_thru_glass"] = extract_right_door_thru_glass(
        "door_rr_closed_thru_glass",
        dict(),
        m_door_rr - {"Window_RR"},
        "LS_ThroughGlass_DoorRR",
        keep_own_window=None,
        min_sw=0.54,
    )
    layers["door_fr_thru_glass"] = extract_right_door_thru_glass(
        "door_fr_thru_glass",
        dict(door_fr=True, show_mirror_rf=True, fold_mirror_rf=False),
        m_door_fr,
        "LS_ThroughGlass_DoorRF",
        keep_own_window="Window_RF",
        min_sw=0.62,
    )
    layers["door_rr_thru_glass_fr_closed"] = extract_right_door_thru_glass(
        "door_rr_thru_glass_fr_closed",
        dict(door_rr=True),
        m_door_rr,
        "LS_ThroughGlass_DoorRR",
        keep_own_window="Window_RR",
        min_sw=0.64,
    )
    layers["door_rr_thru_glass_fr_open"] = extract_right_door_thru_glass(
        "door_rr_thru_glass_fr_open",
        dict(door_fr=True, door_rr=True, show_mirror_rf=True, fold_mirror_rf=False),
        m_door_rr,
        "LS_ThroughGlass_DoorRR",
        keep_own_window="Window_RR",
        min_sw=0.64,
    )

    print("[4/20] Extracting `mirror_right_folded`...")
    layers["mirror_right_folded"] = extract_patch_layer(
        "mirror_right_folded",
        dict(show_mirror_rf=True, fold_mirror_rf=True),
        m_mirror_rf,
        open_dilate=1,
        stroke_dilate=5,
    )

    print("[5/20] Extracting `mirror_right_unfolded`...")
    layers["mirror_right_unfolded"] = extract_patch_layer(
        "mirror_right_unfolded",
        dict(show_mirror_rf=True, fold_mirror_rf=False),
        m_mirror_rf,
        open_dilate=1,
        stroke_dilate=5,
    )

    # --- 6..17. Foreground closure layers (drawn AFTER body) ---
    print("[6/20] Extracting `trunk_open`...")
    layers["trunk_open"] = extract_patch_layer(
        "trunk_open",
        dict(trunk=True),
        m_trunk_open,
        closed_cutout=closed_trunk,
        cutout_dilate=2,
        open_dilate=1,
        stroke_dilate=4,
    )

    print("[7/20] Extracting `frunk_open`...")
    layers["frunk_open"] = extract_patch_layer(
        "frunk_open",
        dict(frunk=True),
        m_frunk_open,
        closed_cutout=closed_hood,
        cutout_dilate=2,
        open_dilate=1,
        stroke_dilate=4,
        sentinel_interior=True,
    )

    print("[8/20] Extracting `charge_port_open`...")
    layers["charge_port_open"] = extract_patch_layer(
        "charge_port_open",
        dict(charge_port=True),
        m_cp_open,
        closed_cutout=closed_cp,
        cutout_dilate=3,
        open_dilate=1,
        stroke_dilate=5,
    )

    print("[9/20] Extracting `charging_cable`...")
    layers["charging_cable"] = extract_patch_layer(
        "charging_cable",
        dict(charge_port=True, charging=True),
        m_cable,
        closed_cutout=None,
        open_dilate=1,
        stroke_dilate=5,
        fill_kind="always_fill",
    )

    print("[10/20] Extracting `win_rl_open`...")
    layers["win_rl_open"] = extract_patch_layer(
        "win_rl_open",
        dict(win_rl=True),
        set(),
        closed_cutout=closed_win_rl,
        cutout_dilate=1,
        stroke_dilate=4,
    )

    print("[11/20] Extracting `door_rl_open_win_closed`...")
    layers["door_rl_open_win_closed"] = extract_patch_layer(
        "door_rl_open_win_closed",
        dict(door_rl=True, win_rl=False),
        m_door_rl,
        closed_cutout=closed_door_rl,
        cutout_dilate=2,
        open_dilate=1,
        stroke_dilate=4,
    )

    print("[12/20] Extracting `door_rl_open_win_open`...")
    layers["door_rl_open_win_open"] = extract_patch_layer(
        "door_rl_open_win_open",
        dict(door_rl=True, win_rl=True),
        m_door_rl,
        closed_cutout=closed_door_rl,
        cutout_dilate=2,
        open_dilate=1,
        stroke_dilate=4,
    )

    print("[13/20] Extracting `win_fl_open`...")
    layers["win_fl_open"] = extract_patch_layer(
        "win_fl_open",
        dict(win_fl=True),
        set(),
        closed_cutout=closed_win_fl,
        cutout_dilate=1,
        stroke_dilate=4,
    )

    print("[14/20] Extracting `mirror_left_folded`...")
    layers["mirror_left_folded"] = extract_patch_layer(
        "mirror_left_folded",
        dict(show_mirror_lf=True, fold_mirror_lf=True),
        m_mirror_lf,
        open_dilate=1,
        stroke_dilate=4,
    )

    print("[15/20] Extracting `mirror_left_unfolded`...")
    layers["mirror_left_unfolded"] = extract_patch_layer(
        "mirror_left_unfolded",
        dict(show_mirror_lf=True, fold_mirror_lf=False),
        m_mirror_lf,
        open_dilate=1,
        stroke_dilate=4,
    )

    print("[16/20] Extracting `door_fl_open_win_closed`...")
    layers["door_fl_open_win_closed"] = extract_patch_layer(
        "door_fl_open_win_closed",
        dict(door_fl=True, win_fl=False, show_mirror_lf=True, fold_mirror_lf=False),
        m_door_fl_with_mir,
        closed_cutout=closed_door_fl,
        cutout_dilate=2,
        open_dilate=1,
        stroke_dilate=4,
    )

    print("[17/20] Extracting `door_fl_open_win_open`...")
    layers["door_fl_open_win_open"] = extract_patch_layer(
        "door_fl_open_win_open",
        dict(door_fl=True, win_fl=True, show_mirror_lf=True, fold_mirror_lf=False),
        m_door_fl_with_mir,
        closed_cutout=closed_door_fl,
        cutout_dilate=2,
        open_dilate=1,
        stroke_dilate=4,
    )

    # --- 18..20. Pure Status Overlays ---
    print("[18/20] Extracting `climate_on`...")
    layers["climate_on"] = extract_patch_layer(
        "climate_on",
        dict(climate=True),
        set(),
        fill_kind="none",
        include_white_bg=False,
        only_linesets={"LS_Overlays_Solid"},
    )

    print("[19/20] Extracting `sentry_on`...")
    layers["sentry_on"] = extract_patch_layer(
        "sentry_on",
        dict(sentry=True),
        {"Overlay_SentryOuter", "Overlay_SentryPupil", "Overlay_SentryGlint"},
        open_dilate=0,
        fill_kind="always_fill",
        include_white_bg=True,
        only_linesets={"LS_Overlays_Solid"},
    )

    print("[20/20] Extracting `headlights_on`...")
    layers["headlights_on"] = extract_patch_layer(
        "headlights_on",
        dict(headlights=True),
        set(),
        fill_kind="none",
        include_white_bg=False,
        only_linesets={"LS_Overlays_Headlights"},
    )

    # Clean up temporary scratch dir
    shutil.rmtree(TMP_DIR, ignore_errors=True)
    return layers


# ---------------------------------------------------------------------------
# SVG & Clean Interactive Mobile-First HTML Preview Writer (Zero Manipulation)
# ---------------------------------------------------------------------------
def build_inline_svg(
    layers: Dict[str, List[dict]],
    *,
    svg_id: str = "car-svg",
    layer_id_prefix: str = "",
    hidden: bool = False,
    default_style: str = "outline",
) -> str:
    hide_attr = ' style="display:none"' if hidden else ""
    lines = [
        f'<svg id="{svg_id}" class="car-svg mode-{default_style}" xmlns="http://www.w3.org/2000/svg" '
        f'viewBox="0 0 {VIEW_3Q_W} {VIEW_3Q_H}" width="{VIEW_3Q_W}" height="{VIEW_3Q_H}" '
        f'stroke-linecap="round" stroke-linejoin="round"{hide_attr}>',
        f'  <rect width="{VIEW_3Q_W}" height="{VIEW_3Q_H}" fill="#FFFFFF"/>',
    ]
    for lid in LAYER_ORDER:
        ops = layers.get(lid, [])
        disp = (
            ""
            if lid in ("body", "mirror_right_folded", "mirror_left_folded", "door_fr_closed_thru_glass", "door_rr_closed_thru_glass")
            else ' style="display:none"'
        )
        lines.append(f'  <g id="{layer_id_prefix}{lid}" data-layer="{lid}"{disp}>')
        for op in ops:
            k = op["kind"]
            d = op["d"]
            if k == "bg_white":
                lines.append(f'    <path class="bg-white" d="{d}" fill="#FFFFFF" fill-rule="evenodd"/>')
            elif k == "eink_fill":
                lines.append(f'    <path class="eink-fill" d="{d}" fill="#000000" fill-rule="evenodd"/>')
            elif k == "always_fill":
                lines.append(f'    <path class="always-fill" d="{d}" fill="#000000" fill-rule="evenodd"/>')
            elif k == "int_stroke":
                dash = f' stroke-dasharray="{op["dash"]}"' if op.get("dash") else ""
                lines.append(f'    <path class="interior-stroke" d="{d}" fill="none" stroke-width="{op["sw"]}"{dash}/>')
            elif k == "ext_stroke":
                dash = f' stroke-dasharray="{op["dash"]}"' if op.get("dash") else ""
                lines.append(f'    <path d="{d}" fill="none" stroke="#000000" stroke-width="{op["sw"]}"{dash}/>')
        lines.append("  </g>")
    lines.append("</svg>")
    return "\n".join(lines)


def build_docs_html(
    svg_markup: str,
    *,
    opaque_svg_markup: Optional[str] = None,
    local_preview: bool = False,
    default_style: str = "outline",
) -> str:
    has_compare = opaque_svg_markup is not None
    stage_svgs = f"{svg_markup}\n{opaque_svg_markup}" if has_compare else svg_markup
    glass_seg = (
        """        <div class="seg" role="group" aria-label="Windows">
          <button id="btn-glass-trans" class="on" type="button" onclick="setGlass('transparent')">Transparent</button>
          <button id="btn-glass-opaque" type="button" onclick="setGlass('opaque')">Opaque</button>
        </div>"""
        if has_compare
        else ""
    )
    subtitle = (
        'Local Model 3 preview — opaque glass, roof dividers + camera notch, transparent headlights, centered Climate &amp; Sentry. '
        '<a href="viewer3d.html">Open 3D Viewer &rarr;</a>'
        if local_preview
        else 'Official Model 3 geometry rendered via Blender Freestyle for Mudita Kompakt e-ink. '
        '<a href="https://github.com/kongeskog/calm-car">GitHub &rarr;</a>'
    )
    title = (
        "Calm Car — Local Model 3 Preview"
        if local_preview
        else "Calm Car — Tesla Model 3 Interactive Preview"
    )
    h1 = (
        "Calm Car — Local Model 3 SVG Preview"
        if local_preview
        else "Calm Car — Tesla Model 3 Preview"
    )
    outline_on = ' class="on"' if default_style == "outline" else ""
    eink_on = ' class="on"' if default_style == "eink" else ""
    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"/>
<link rel="icon" href="icon.svg" type="image/svg+xml"/>
<title>{title}</title>
<style>
  :root {{ --ink: #000; --paper: #fff; }}
  * {{ box-sizing: border-box; -webkit-tap-highlight-color: transparent; }}
  html, body {{ margin: 0; padding: 0; background: var(--paper); color: var(--ink); }}
  body {{
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    padding: 18px 20px 32px;
    max-width: 1080px;
    margin: 0 auto;
  }}
  header {{ display: flex; justify-content: space-between; align-items: baseline; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }}
  h1 {{ margin: 0; font-size: 20px; line-height: 1.2; }}
  .sub {{ margin: 4px 0 0; font-size: 13px; }}
  .sub a {{ color: var(--ink); font-weight: 600; }}

  .studio {{
    display: grid;
    grid-template-columns: minmax(320px, 520px) 1fr;
    gap: 20px;
    align-items: start;
  }}
  .stage-box {{
    border: 2px solid var(--ink);
    border-radius: 10px;
    padding: 12px;
    background: var(--paper);
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 10px;
  }}
  .stage-wrap {{
    width: 100%;
    display: flex;
    justify-content: center;
  }}
  .car-svg {{ display: block; width: 100%; height: auto; max-height: 300px; }}
  .stage-box.kompakt .car-svg {{ width: 320px; max-width: 100%; border: 1px dashed var(--ink); }}

  /* Live E-Ink <-> Outline style switching */
  .car-svg.mode-eink .eink-fill {{ display: inline; }}
  .car-svg.mode-eink .interior-stroke {{ stroke: #FFFFFF; }}
  .car-svg.mode-outline .eink-fill {{ display: none; }}
  .car-svg.mode-outline .interior-stroke {{ stroke: #000000; }}

  .toolbar {{
    width: 100%;
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 6px;
  }}
  .seg {{
    display: inline-flex;
    border: 2px solid var(--ink);
    border-radius: 8px;
    overflow: hidden;
  }}
  .seg button {{
    appearance: none;
    background: var(--paper);
    color: var(--ink);
    border: 0;
    padding: 7px 12px;
    font-size: 13px;
    font-weight: 700;
    cursor: pointer;
    touch-action: manipulation;
  }}
  .seg button + button {{ border-left: 2px solid var(--ink); }}
  .seg button.on {{ background: var(--ink); color: var(--paper); }}

  .controls {{
    border: 2px solid var(--ink);
    border-radius: 10px;
    padding: 14px;
    display: flex;
    flex-direction: column;
    gap: 14px;
  }}
  .group-title {{
    font-size: 11px;
    font-weight: 700;
    text-transform: uppercase;
    letter-spacing: 0.06em;
    margin-bottom: 6px;
  }}
  .toggles {{ display: flex; flex-wrap: wrap; gap: 8px; }}
  button.tog {{
    appearance: none;
    background: var(--paper);
    color: var(--ink);
    border: 2px solid var(--ink);
    border-radius: 8px;
    padding: 8px 12px;
    min-height: 40px;
    font-size: 13px;
    font-weight: 600;
    cursor: pointer;
    touch-action: manipulation;
    user-select: none;
  }}
  button.tog.sm {{ min-height: 34px; padding: 6px 10px; font-size: 12px; }}
  button.tog.on {{ background: var(--ink); color: var(--paper); }}
  .actions {{
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    padding-top: 10px;
    border-top: 1.5px solid var(--ink);
  }}

  @media (max-width: 860px) {{
    body {{ padding: 0 0 28px; }}
    header {{ padding: 12px 14px 8px; margin-bottom: 0; }}
    h1 {{ font-size: 17px; }}
    .studio {{ grid-template-columns: 1fr; gap: 12px; }}
    .stage-box {{
      position: sticky;
      top: 0;
      z-index: 20;
      border-left: 0;
      border-right: 0;
      border-top: 2px solid var(--ink);
      border-bottom: 2px solid var(--ink);
      border-radius: 0;
      padding: 8px 10px 10px;
      gap: 8px;
    }}
    .car-svg {{ max-height: 36vh; }}
    .controls {{
      margin: 0 12px;
      padding: 12px;
      gap: 12px;
    }}
    button.tog {{ min-height: 44px; padding: 10px 12px; font-size: 14px; }}
    button.tog.sm {{ min-height: 36px; padding: 6px 10px; font-size: 12px; }}
  }}
</style>
</head>
<body>
  <header>
    <div>
      <h1>{h1}</h1>
      <p class="sub">{subtitle}</p>
    </div>
  </header>

  <div class="studio">
    <div id="stage" class="stage-box">
      <div class="stage-wrap">
{stage_svgs}
      </div>
      <div class="toolbar">
        <div class="seg" role="group" aria-label="Style">
          <button id="btn-outline"{outline_on} type="button" onclick="setStyle('outline')">Outline</button>
          <button id="btn-eink"{eink_on} type="button" onclick="setStyle('eink')">E-Ink</button>
        </div>
{glass_seg}
        <button class="tog sm" id="btn-scale" type="button" onclick="toggleScale()">Kompakt 1:1</button>
        <button class="tog sm" type="button" onclick="downloadCurrent()">Download SVG</button>
      </div>
    </div>

    <div class="controls">
      <div>
        <div class="group-title">Lock &amp; Mirrors</div>
        <div class="toggles">
          <button class="tog on" type="button" data-k="locked">Locked (Mirrors Folded)</button>
        </div>
      </div>

      <div>
        <div class="group-title">Closures</div>
        <div class="toggles">
          <button class="tog" type="button" data-k="frunk">Frunk</button>
          <button class="tog" type="button" data-k="trunk">Trunk</button>
          <button class="tog" type="button" data-k="charge_port">Charge Port</button>
          <button class="tog" type="button" data-k="charging">Charging Cable</button>
        </div>
      </div>

      <div>
        <div class="group-title">Doors</div>
        <div class="toggles">
          <button class="tog" type="button" data-k="door_fl">Front Left</button>
          <button class="tog" type="button" data-k="door_rl">Rear Left</button>
          <button class="tog" type="button" data-k="door_fr">Front Right</button>
          <button class="tog" type="button" data-k="door_rr">Rear Right</button>
        </div>
      </div>

      <div>
        <div class="group-title">Windows</div>
        <div class="toggles">
          <button class="tog" type="button" data-k="win_fl">Front Left Window</button>
          <button class="tog" type="button" data-k="win_rl">Rear Left Window</button>
        </div>
      </div>

      <div>
        <div class="group-title">Status Overlays</div>
        <div class="toggles">
          <button class="tog" type="button" data-k="climate">Climate</button>
          <button class="tog" type="button" data-k="sentry">Sentry</button>
          <button class="tog" type="button" data-k="headlights">Headlights</button>
        </div>
      </div>

      <div>
        <div class="group-title">Presets</div>
        <div class="actions" style="border-top:0;padding-top:0">
          <button class="tog" type="button" onclick="applyPreset({{locked:true}})">Locked</button>
          <button class="tog" type="button" onclick="applyPreset({{locked:false}})">Unlocked</button>
          <button class="tog" type="button" onclick="applyPreset({{locked:false,win_fl:true,win_rl:true}})">Vent</button>
          <button class="tog" type="button" onclick="applyPreset({{locked:true,charge_port:true,charging:true}})">Charging</button>
          <button class="tog" type="button" onclick="applyPreset({{locked:false,door_fl:true,door_rl:true,door_fr:true,door_rr:true,win_fl:true,frunk:true,trunk:true,charge_port:true}})">Open All</button>
        </div>
      </div>
    </div>
  </div>

<script>
const state = {{
  locked: true,
  door_fl: false, door_rl: false, door_fr: false, door_rr: false,
  win_fl: false, win_rl: false,
  frunk: false, trunk: false,
  charge_port: false, charging: false,
  climate: false, sentry: false, headlights: false,
}};
let activeStyle = '{default_style}';
let activeGlass = 'transparent';
const hasCompare = {'true' if has_compare else 'false'};

function getActiveSvg() {{
  if (hasCompare) {{
    return document.getElementById(activeGlass === 'opaque' ? 'car-svg-opaque' : 'car-svg');
  }}
  return document.getElementById('car-svg');
}}

function computeVisible(s) {{
  const v = new Set(['body']);
  if (s.door_fr) {{
    v.add('door_fr_open');
    v.add('door_fr_thru_glass');
  }} else {{
    v.add('door_fr_closed_thru_glass');
  }}
  if (s.door_rr) {{
    v.add('door_rr_open');
    v.add(s.door_fr ? 'door_rr_thru_glass_fr_open' : 'door_rr_thru_glass_fr_closed');
  }} else {{
    v.add('door_rr_closed_thru_glass');
  }}
  if (!s.door_fr) v.add(s.locked ? 'mirror_right_folded' : 'mirror_right_unfolded');
  if (s.trunk) v.add('trunk_open');
  if (s.climate) v.add('climate_on');
  if (s.frunk) v.add('frunk_open');
  if (s.charge_port || s.charging) v.add('charge_port_open');
  if (s.charging) v.add('charging_cable');
  if (s.door_rl) {{
    v.add(s.win_rl ? 'door_rl_open_win_open' : 'door_rl_open_win_closed');
  }} else if (s.win_rl) {{
    v.add('win_rl_open');
  }}
  if (s.door_fl) {{
    v.add(s.win_fl ? 'door_fl_open_win_open' : 'door_fl_open_win_closed');
  }} else {{
    if (s.win_fl) v.add('win_fl_open');
    v.add(s.locked ? 'mirror_left_folded' : 'mirror_left_unfolded');
  }}
  if (s.sentry) v.add('sentry_on');
  if (s.headlights) v.add('headlights_on');
  return v;
}}

function sync() {{
  const vis = computeVisible(state);
  document.querySelectorAll('svg.car-svg').forEach(svg => {{
    svg.classList.toggle('mode-eink', activeStyle === 'eink');
    svg.classList.toggle('mode-outline', activeStyle === 'outline');
    svg.querySelectorAll('g[data-layer]').forEach(g => {{
      g.style.display = vis.has(g.dataset.layer) ? '' : 'none';
    }});
  }});
  if (hasCompare) {{
    document.getElementById('car-svg').style.display = activeGlass === 'transparent' ? 'block' : 'none';
    document.getElementById('car-svg-opaque').style.display = activeGlass === 'opaque' ? 'block' : 'none';
    document.getElementById('btn-glass-trans').classList.toggle('on', activeGlass === 'transparent');
    document.getElementById('btn-glass-opaque').classList.toggle('on', activeGlass === 'opaque');
  }}
  document.querySelectorAll('button.tog[data-k]').forEach(btn => {{
    const k = btn.dataset.k;
    btn.classList.toggle('on', !!state[k]);
    if (k === 'locked') {{
      btn.textContent = state.locked ? 'Locked (Mirrors Folded)' : 'Unlocked (Mirrors Out)';
    }}
  }});
  document.getElementById('btn-eink').classList.toggle('on', activeStyle === 'eink');
  document.getElementById('btn-outline').classList.toggle('on', activeStyle === 'outline');
}}

document.querySelectorAll('button.tog[data-k]').forEach(btn => {{
  btn.addEventListener('click', () => {{
    const k = btn.dataset.k;
    state[k] = !state[k];
    if (k === 'charging' && state.charging) state.charge_port = true;
    if (k === 'charge_port' && !state.charge_port) state.charging = false;
    sync();
  }});
}});

function setStyle(style) {{
  activeStyle = style;
  sync();
}}

function setGlass(glass) {{
  activeGlass = glass;
  sync();
}}

function applyPreset(p) {{
  Object.keys(state).forEach(k => {{ state[k] = !!p[k]; }});
  sync();
}}

function toggleScale() {{
  const el = document.getElementById('stage');
  el.classList.toggle('kompakt');
  document.getElementById('btn-scale').classList.toggle('on', el.classList.contains('kompakt'));
}}

function downloadCurrent() {{
  const clone = getActiveSvg().cloneNode(true);
  clone.removeAttribute('id');
  clone.removeAttribute('class');
  clone.removeAttribute('style');
  clone.querySelectorAll('g[data-layer]').forEach(g => {{
    if (g.style.display === 'none') {{
      g.remove();
    }} else {{
      g.setAttribute('id', g.dataset.layer);
      g.removeAttribute('data-layer');
      g.removeAttribute('style');
    }}
  }});
  if (activeStyle === 'outline') {{
    clone.querySelectorAll('.eink-fill').forEach(p => p.remove());
    clone.querySelectorAll('.interior-stroke').forEach(p => p.setAttribute('stroke', '#000000'));
  }} else {{
    clone.querySelectorAll('.interior-stroke').forEach(p => p.setAttribute('stroke', '#FFFFFF'));
  }}
  clone.querySelectorAll('[class]').forEach(el => el.removeAttribute('class'));
  const blob = new Blob([new XMLSerializer().serializeToString(clone)], {{type: 'image/svg+xml'}});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  const tag = hasCompare ? activeGlass + '-' : '';
  a.download = 'model3-' + tag + activeStyle + '-custom.svg';
  a.click();
}}

sync();
</script>
</body>
</html>
"""


def main() -> None:
    argv = sys.argv[sys.argv.index("--") + 1 :] if "--" in sys.argv else []
    p = argparse.ArgumentParser()
    p.add_argument("--html-only", action="store_true")
    p.add_argument("--transparent-glass", action="store_true")
    p.add_argument("--out-json", default=str(LAYERS_JSON))
    p.add_argument("--out-html", default=str(DOCS_HTML))
    p.add_argument("--compare-opaque-json", default="")
    p.add_argument("--default-style", default="outline", choices=["outline", "eink"])
    args = p.parse_args(argv)

    out_json = Path(args.out_json)
    out_html = Path(args.out_html)

    if args.html_only:
        layers = json.loads(out_json.read_text(encoding="utf-8"))["layers"]
    else:
        layers = extract_all_layers(transparent_glass=args.transparent_glass)
        out_json.parent.mkdir(parents=True, exist_ok=True)
        out_json.write_text(
            json.dumps({"view_w": VIEW_3Q_W, "view_h": VIEW_3Q_H, "layer_order": LAYER_ORDER, "layers": layers}, separators=(",", ":")),
            encoding="utf-8",
        )
        print(f"Wrote {out_json} ({out_json.stat().st_size / 1024:.1f} KB)")

    svg_markup = build_inline_svg(layers, svg_id="car-svg", layer_id_prefix="", default_style=args.default_style)
    opaque_markup = None
    if args.compare_opaque_json:
        op_path = Path(args.compare_opaque_json)
        if op_path.exists():
            op_layers = json.loads(op_path.read_text(encoding="utf-8"))["layers"]
            opaque_markup = build_inline_svg(
                op_layers,
                svg_id="car-svg-opaque",
                layer_id_prefix="op-",
                hidden=True,
                default_style=args.default_style,
            )

    local_preview = out_html.resolve() != DOCS_HTML.resolve()
    out_html.parent.mkdir(parents=True, exist_ok=True)
    out_html.write_text(
        build_docs_html(
            svg_markup,
            opaque_svg_markup=opaque_markup,
            local_preview=local_preview,
            default_style=args.default_style,
        ),
        encoding="utf-8",
    )
    print(f"Wrote {out_html} ({out_html.stat().st_size / 1024:.1f} KB)")


if __name__ == "__main__":
    main()
