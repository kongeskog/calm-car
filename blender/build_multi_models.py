#!/usr/bin/env python3
"""
Generate compact pure black-and-white 20-layer opaque-outline vector JSON assets for all 7
Calm Car Tesla vehicle models under `app/src/main/assets/car_models/<id>.json`:

  - model_3          : Model 3 (2017-2023)     [from existing verified model3_layers.json]
  - model_3_highland : Model 3 (2024+ Highland)[from extracted/poppyseed]
  - model_y          : Model Y (2020-2024)     [from extracted/y_high]
  - model_y_juniper  : Model Y (2025+ Juniper) [from extracted/bayberry]
  - model_s          : Model S                 [from extracted/s_palladium]
  - model_x          : Model X (Falcon Wing)   [from extracted/x_palladium]
  - cybertruck       : Cybertruck              [from extracted/cybertruck]

Usage:
  ~/.local/opt/blender/blender --background --python-exit-code 1 \
      --python blender/build_multi_models.py -- [model_id ...]

After updating model JSONs, refresh the GitHub Pages interactive preview (`docs/index.html`) with:
  python3 blender/build_github_pages.py
"""

from __future__ import annotations

import json
import math
import shutil
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Set, Tuple

import bpy
import numpy as np
from mathutils import Euler, Matrix, Quaternion, Vector

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from import_and_setup_blender import (
    RENDER_3Q_SCALE,
    VIEW_3Q_H,
    VIEW_3Q_W,
    _build_polygon,
    _build_polyline_strip,
    _look_at,
    activate_camera,
    apply_visual_style,
    get_or_create_collection,
    link_unique,
    make_flat_material,
)
from build_pages_studio import (
    _trace_mask_compact,
    desc_meshes,
    dilate_mask,
    extract_batched_strokes,
    render_eink_black_mask,
    render_freestyle_raw_svg,
    render_id_mask,
)
import build_pages_studio as studio

ASSETS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "car_models"
EXTRACTED_DIR = SCRIPT_DIR / "extracted"
OUT_DIR = SCRIPT_DIR / "output"


def scale_sw(sw: float) -> float:
    return round(max(0.80, float(sw) * 1.15), 2)


def pack_layers_json(view_w: float, view_h: float, layers: Dict[str, List[dict]]) -> dict:
    """Compact schema consumed directly by CarVisualAssets on Android (opaque outline ops only)."""
    packed: Dict[str, List[dict]] = {}
    for lid, ops in layers.items():
        out_ops: List[dict] = []
        for op in ops:
            kind = op["kind"]
            d = op.get("d", "")
            if not d or kind == "eink_fill":
                continue
            if kind == "bg_white":
                out_ops.append({"k": "bg", "d": d})
            elif kind == "always_fill":
                out_ops.append({"k": "fill", "d": d})
            elif kind in ("ext_stroke", "int_stroke"):
                item = {"k": "s", "d": d, "sw": scale_sw(op["sw"])}
                if op.get("dash"):
                    item["dash"] = op["dash"]
                out_ops.append(item)
        if out_ops:
            packed[lid] = out_ops
    return {"w": round(view_w, 1), "h": round(view_h, 1), "layers": packed}


def export_existing_model3() -> Path:
    """Export existing verified Model 3 layers straight into assets/car_models/model_3.json."""
    src = OUT_DIR / "model3_layers.json"
    if not src.exists():
        raise FileNotFoundError(f"Missing {src}")
    data = json.loads(src.read_text(encoding="utf-8"))
    packed = pack_layers_json(float(data["view_w"]), float(data["view_h"]), data["layers"])
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    out = ASSETS_DIR / "model_3.json"
    out.write_text(json.dumps(packed, separators=(",", ":")), encoding="utf-8")
    print(f"[model_3] Wrote {out} ({out.stat().st_size / 1024:.1f} KB, {len(packed['layers'])} layers)")
    return out


# ---------------------------------------------------------------------------
# Per-Model Configuration
# ---------------------------------------------------------------------------
@dataclass(frozen=True)
class ModelConfig:
    asset_id: str
    folder: str
    glb_name: str
    root_name: str
    # Pivot object names (single or multiple for hinged/falcon-wing/strut assemblies)
    door_fl: Tuple[str, ...]
    door_rl: Tuple[str, ...]
    door_fr: Tuple[str, ...]
    door_rr: Tuple[str, ...]
    mirror_lf: Optional[str]
    mirror_rf: Optional[str]
    win_fl: Optional[str]
    win_rl: Optional[str]
    win_fr: Optional[str]
    win_rr: Optional[str]
    hood: Tuple[str, ...]
    trunk: Tuple[str, ...]
    charge_cap: Optional[str]
    # Exact animation action-name prefixes to prefer when a node has multiple NLA tracks
    action_prefixes: Dict[str, str] = field(default_factory=dict)
    # Extra mesh names included in open frunk/chargeport cutouts
    frunk_extra_meshes: Tuple[str, ...] = ()
    charge_extra_meshes: Tuple[str, ...] = ()
    # Node to attach US NACS charging cable to
    cable_parent_candidates: Tuple[str, ...] = ("ChargePort", "ChargePortMarker", "Chargeport_Marker", "ChargeportMarker")
    # Synthetic charge-cap open rotation (Euler XYZ degrees, local) when glTF animation was omitted
    synthetic_charge_cap_deg: Optional[Tuple[float, float, float]] = None
    # Camera tuning multipliers relative to model bbox
    dist_scale: float = 1.0
    shift_x: float = -0.015
    shift_y: float = -0.040
    # Extra mesh/object name prefixes/exacts to drop (VFX, glow planes, duplicate trim)
    extra_delete: Tuple[str, ...] = ()
    # Wheel mesh prefix(es) for grounding & FS_Wheels
    wheel_prefixes: Tuple[str, ...] = ("Wheel_",)
    # Optional custom cable Euler rotation (degrees) if marker orientation differs
    cable_euler_deg: Tuple[float, float, float] = (0.0, 0.0, 0.0)
    # Optional extra mesh prefixes to hide when trunk opens (e.g., Cybertruck retractable tonneau slats)
    trunk_hide_prefixes: Tuple[str, ...] = ()
    # Nodes to keep even if listed in unreal.json hidden_nodes
    keep_hidden_nodes: Tuple[str, ...] = ()
    # Optional extra Y-range or Z-lift for overlays
    climate_y_frac: Tuple[float, float] = (0.24, 0.36)  # fraction along car length from nose (-Y)
    sentry_y_frac: float = 0.52


MODEL_CONFIGS: Dict[str, ModelConfig] = {
    "model_3_highland": ModelConfig(
        asset_id="model_3_highland",
        folder="poppyseed",
        glb_name="Poppyseed.glb",
        root_name="Poppyseed_Root",
        door_fl=("Door_LF_Spatial",),
        door_rl=("Door_LR_Spatial",),
        door_fr=("Door_RF_Spatial",),
        door_rr=("Door_RR_Spatial",),
        mirror_lf="Door_LF_Mirror_Spatial",
        mirror_rf="Door_RF_Mirror_Spatial",
        win_fl="Window_LF_Spatial",
        win_rl="Window_LR_Spatial",
        win_fr="Window_RF_Spatial",
        win_rr="Window_RR_Spatial",
        hood=("Hood_Spatial",),
        trunk=("Trunk_Spatial", "Trunk_Bracket_Main_Spatial", "Trunk_Bracket2_Spatial"),
        charge_cap="Charge_Cap_Spatial",
        frunk_extra_meshes=("Frunk",),
        charge_extra_meshes=("Chargeport1",),
        dist_scale=1.00,
        shift_y=-0.038,
        climate_y_frac=(0.24, 0.36),
        sentry_y_frac=0.52,
    ),
    "model_y": ModelConfig(
        asset_id="model_y",
        folder="y_high",
        glb_name="Y_High.glb",
        root_name="Y_High_Root",
        door_fl=("Door_LF_Spatial",),
        door_rl=("Door_LR_Spatial",),
        door_fr=("Door_RF_Spatial",),
        door_rr=("Door_RR_Spatial",),
        mirror_lf="Door_LF_Mirror_Spatial",
        mirror_rf="Door_RF_Mirror_Spatial",
        win_fl="Window_LF_Spatial",
        win_rl="Window_LR_Spatial",
        win_fr="Window_RF_Spatial",
        win_rr="Window_RR_Spatial",
        hood=("Hood_Spatial",),
        trunk=("Trunk_Spatial",),
        charge_cap="Charge_Cap_Spatial",
        action_prefixes={"Window_RR_Spatial": "RRWindowAnimation"},
        frunk_extra_meshes=("Interior_Frunk",),
        charge_extra_meshes=("Chargeport_1",),
        synthetic_charge_cap_deg=(-85.0, 0.0, 0.0),
        dist_scale=1.06,
        shift_y=-0.048,
        climate_y_frac=(0.24, 0.36),
        sentry_y_frac=0.52,
    ),
    "model_y_juniper": ModelConfig(
        asset_id="model_y_juniper",
        folder="bayberry",
        glb_name="Bayberry.glb",
        root_name="Bayberry_Root",
        door_fl=("Door_LF_Spatial",),
        door_rl=("Door_LR_Spatial",),
        door_fr=("Door_RF_Spatial",),
        door_rr=("Door_RR_Spatial",),
        mirror_lf=None,
        mirror_rf=None,
        win_fl="Window_FL",
        win_rl="Window_RL",
        win_fr="Window_FR",
        win_rr="Window_RR",
        hood=("Hood_Spatial",),
        trunk=("Trunk_Spatial", "Left_Strut_Higher", "Left_Strut_Lower", "Right_Strut_Higher", "Right_Strut_Lower"),
        charge_cap="Charge_Port_Spatial",
        frunk_extra_meshes=("Underhood_Piece",),
        charge_extra_meshes=("Charge_Port_Cover",),
        wheel_prefixes=("GeminiDark", "Wheel_", "Crossflow", "Helix", "Arachnid", "Machina"),
        extra_delete=("FaceOnGlow", "Headlights_Beam", "Headlights_Beam_Glow_Front"),
        dist_scale=1.08,
        shift_y=-0.060,
        climate_y_frac=(0.24, 0.36),
        sentry_y_frac=0.52,
    ),
    "model_s": ModelConfig(
        asset_id="model_s",
        folder="s_palladium",
        glb_name="S_Palladium.glb",
        root_name="S_Palladium_Root",
        door_fl=("Door_LF_Locator",),
        door_rl=("Door_LR_Locator",),
        door_fr=("Door_RF_Locator",),
        door_rr=("Door_RR_Locator",),
        mirror_lf="Door_LF_Mirror_Locator",
        mirror_rf="Door_RF_Mirror_Locator",
        win_fl="Window_LF_Locator",
        win_rl="Window_LR_Locator",
        win_fr="Window_RF_Locator",
        win_rr="Window_RR_Locator",
        hood=("Hood_locator", "Hood_Hinge_1_Locator", "Hood_Hinge_2_Locator"),
        trunk=("Trunk_Locator",),
        charge_cap="ChargeCap_Locator",
        frunk_extra_meshes=("Interior_Frunk",),
        charge_extra_meshes=("Chargeport1",),
        dist_scale=1.00,
        shift_y=-0.042,
        climate_y_frac=(0.25, 0.37),
        sentry_y_frac=0.53,
    ),
    "model_x": ModelConfig(
        asset_id="model_x",
        folder="x_palladium",
        glb_name="X_Palladium.glb",
        root_name="X_Palladium_Root",
        door_fl=("Door_LF_Locator",),
        door_rl=("Door_Top_LR_Locator", "Door_LR_Locator"),
        door_fr=("Door_RF_Locator",),
        door_rr=("Door_Top_RR_Locator", "Door_RR_Locator"),
        mirror_lf="Door_LF_Mirror_Locator",
        mirror_rf="Door_RF_Mirror_Locator",
        win_fl="Window_LF_Locator",
        win_rl="Window_LR_Locator",
        win_fr="Window_RF_Locator",
        win_rr="Window_RR_Locator",
        hood=("Hood_Locator", "Hood_Hinge_1_Locator", "Hood_Hinge_2_Locator"),
        trunk=("Trunk_Locator",),
        charge_cap="ChargeCap_Locator",
        action_prefixes={
            "Door_Top_LR_Locator": "LRDoorAnimationComplete",
            "Door_LR_Locator": "LRDoorAnimationComplete",
            "Door_Top_RR_Locator": "RRDoorAnimationComplete",
            "Door_RR_Locator": "RRDoorAnimationComplete",
        },
        frunk_extra_meshes=("Interior_Frunk",),
        charge_extra_meshes=("Chargeport1",),
        extra_delete=("Door_Sensor_LR", "Door_Sensor_RR", "Roof_Sensor", "Door_Sensor_LR_Locator", "Door_Sensor_RR_Locator", "Roof_Sensor_Locator"),
        dist_scale=1.10,
        shift_y=-0.075,  # Extra top headroom for upward-opening Falcon Wing doors!
        climate_y_frac=(0.24, 0.36),
        sentry_y_frac=0.52,
    ),
    "cybertruck": ModelConfig(
        asset_id="cybertruck",
        folder="cybertruck",
        glb_name="Cybertruck.glb",
        root_name="Cybertruck_Root",
        door_fl=("Door_LF_Spatial",),
        door_rl=("Door_LR_Spatial",),
        door_fr=("Door_RF_Spatial",),
        door_rr=("Door_RR_Spatial",),
        mirror_lf="Door_LF_Mirror_Spatial",
        mirror_rf="Door_RF_Mirror_Spatial",
        win_fl="Window_LF_Spatial",
        win_rl="Window_LR_Spatial",
        win_fr="Window_RF_Spatial",
        win_rr="Window_RR_Spatial",
        hood=("Hood_Spatial",),
        trunk=("Trunk_Spatial",),
        charge_cap="Charge_Cap_Spatial",
        frunk_extra_meshes=("Frunk2",),
        charge_extra_meshes=("Chargeport2", "ChargeCap2"),
        synthetic_charge_cap_deg=(0.0, 0.0, 85.0),
        extra_delete=("FaceOnGlow", "Headlights_Beam2", "Headlights_Projections2", "Taillights_Projections2", "Lights_Trunk_RWD2"),
        trunk_hide_prefixes=("Tonneau",),
        keep_hidden_nodes=("Tonneau",),
        dist_scale=1.04,
        shift_y=-0.042,
        climate_y_frac=(0.22, 0.35),
        sentry_y_frac=0.50,
    ),
}


# ---------------------------------------------------------------------------
# Animation Evaluator & Generalized Rig
# ---------------------------------------------------------------------------
def _eval_action_at(act: bpy.types.Action, frame: float) -> Tuple[Optional[Vector], Optional[Quaternion], Optional[Vector]]:
    loc = [None, None, None]
    quat = [None, None, None, None]
    scl = [None, None, None]
    for fc in act.fcurves:
        val = fc.evaluate(frame)
        if fc.data_path == "location":
            loc[fc.array_index] = val
        elif fc.data_path == "rotation_quaternion":
            quat[fc.array_index] = val
        elif fc.data_path == "scale":
            scl[fc.array_index] = val
    v_loc = Vector(loc) if all(v is not None for v in loc) else None
    v_quat = Quaternion(quat).normalized() if all(v is not None for v in quat) else None
    v_scl = Vector(scl) if all(v is not None for v in scl) else None
    return (v_loc, v_quat, v_scl)


def _sample_all_poses(cfg: ModelConfig) -> Dict[str, Dict[str, Tuple[Vector, Quaternion, Vector]]]:
    """Read closed/vented/open poses for every animated pivot before clearing NLA tracks."""
    poses: Dict[str, Dict[str, Tuple[Vector, Quaternion, Vector]]] = {}

    for obj in bpy.data.objects:
        if not obj.animation_data or not obj.animation_data.nla_tracks:
            continue
        pref = cfg.action_prefixes.get(obj.name)
        chosen: Optional[bpy.types.Action] = None
        for tr in obj.animation_data.nla_tracks:
            for st in tr.strips:
                if not st.action:
                    continue
                if "SuspensionAnimation" in st.action.name:
                    continue
                if pref is not None:
                    if st.action.name.startswith(pref):
                        chosen = st.action
                        break
                elif chosen is None:
                    chosen = st.action
            if chosen is not None and pref is not None:
                break
        if chosen is None:
            continue

        obj.rotation_mode = "QUATERNION"
        base_loc = obj.location.copy()
        base_quat = obj.rotation_quaternion.copy()
        base_scl = obj.scale.copy()

        f0, f1 = chosen.frame_range

        def merged(frame: float) -> Tuple[Vector, Quaternion, Vector]:
            l, q, s = _eval_action_at(chosen, frame)
            return (l if l is not None else base_loc.copy(),
                    q if q is not None else base_quat.copy(),
                    s if s is not None else base_scl.copy())

        poses[obj.name] = {
            "closed": merged(f0),
            "vented": merged(f0 + (f1 - f0) * 0.34),
            "open": merged(f1),
        }

    # Ensure synthetic charge cap open pose when glTF had no track
    if cfg.charge_cap and cfg.charge_cap not in poses and cfg.synthetic_charge_cap_deg is not None:
        cc = bpy.data.objects.get(cfg.charge_cap)
        if cc is not None:
            cc.rotation_mode = "QUATERNION"
            closed = (cc.location.copy(), cc.rotation_quaternion.copy(), cc.scale.copy())
            rx, ry, rz = (math.radians(a) for a in cfg.synthetic_charge_cap_deg)
            delta = Euler((rx, ry, rz), "XYZ").to_quaternion()
            opened = (cc.location.copy(), (cc.rotation_quaternion @ delta).normalized(), cc.scale.copy())
            poses[cfg.charge_cap] = {"closed": closed, "vented": closed, "open": opened}

    # Clear all animation data so manual poses stick deterministically
    for obj in bpy.data.objects:
        if obj.animation_data:
            obj.animation_data_clear()

    return poses


class GenericRig:
    def __init__(
        self,
        cfg: ModelConfig,
        poses: Dict[str, Dict[str, Tuple[Vector, Quaternion, Vector]]],
        cable_objs: List[bpy.types.Object],
        overlays: Dict[str, List[bpy.types.Object]],
    ) -> None:
        self.cfg = cfg
        self.poses = poses
        self.cable_objs = cable_objs
        self.overlay_bolt = overlays["charging_bolt"]
        self.overlay_climate = overlays["climate"]
        self.overlay_sentry = overlays["sentry"]
        self.overlay_headlights = overlays["headlights"]
        self.mirror_lf_objs = [bpy.data.objects[n] for n in desc_meshes(cfg.mirror_lf)] if cfg.mirror_lf else []
        self.mirror_rf_objs = [bpy.data.objects[n] for n in desc_meshes(cfg.mirror_rf)] if cfg.mirror_rf else []
        self.trunk_hide_objs = [
            o for o in bpy.data.objects
            if o.type == "MESH" and cfg.trunk_hide_prefixes and o.name.startswith(cfg.trunk_hide_prefixes)
            and "Button" not in o.name
        ]

    def _apply(self, names: Iterable[str], key: str) -> None:
        for nm in names:
            o = bpy.data.objects.get(nm)
            if o is None or nm not in self.poses or key not in self.poses[nm]:
                continue
            loc, quat, scl = self.poses[nm][key]
            o.rotation_mode = "QUATERNION"
            o.location = loc.copy()
            o.rotation_quaternion = quat.copy()
            o.scale = scl.copy()

    def _vis(self, objs: Sequence[bpy.types.Object], visible: bool) -> None:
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
        c = self.cfg
        self._apply(c.door_fl, "open" if door_fl else "closed")
        self._apply(c.door_rl, "open" if door_rl else "closed")
        self._apply(c.door_fr, "open" if door_fr else "closed")
        self._apply(c.door_rr, "open" if door_rr else "closed")
        if c.mirror_lf:
            self._apply((c.mirror_lf,), "open" if fold_mirror_lf else "closed")
        if c.mirror_rf:
            self._apply((c.mirror_rf,), "open" if fold_mirror_rf else "closed")
        if c.win_fl:
            self._apply((c.win_fl,), "vented" if win_fl else "closed")
        if c.win_rl:
            self._apply((c.win_rl,), "vented" if win_rl else "closed")
        if c.win_fr:
            self._apply((c.win_fr,), "closed")
        if c.win_rr:
            self._apply((c.win_rr,), "closed")
        self._apply(c.hood, "open" if frunk else "closed")
        self._apply(c.trunk, "open" if trunk else "closed")
        if c.charge_cap:
            self._apply((c.charge_cap,), "open" if (charge_port or charging) else "closed")

        if self.mirror_lf_objs:
            self._vis(self.mirror_lf_objs, show_mirror_lf)
        if self.mirror_rf_objs:
            self._vis(self.mirror_rf_objs, show_mirror_rf)
        if self.trunk_hide_objs:
            self._vis(self.trunk_hide_objs, not trunk)
        self._vis(self.cable_objs + self.overlay_bolt, charging)
        self._vis(self.overlay_climate, climate)
        self._vis(self.overlay_sentry, sentry)
        self._vis(self.overlay_headlights, headlights)
        bpy.context.view_layer.update()


# ---------------------------------------------------------------------------
# Auto-Framing Camera & Dynamic Status Overlays
# ---------------------------------------------------------------------------
def _measure_bbox(objs: Iterable[bpy.types.Object]) -> Tuple[Vector, Vector]:
    dg = bpy.context.evaluated_depsgraph_get()
    xs, ys, zs = [], [], []
    for o in objs:
        if o.type != "MESH" or o.hide_render:
            continue
        eo = o.evaluated_get(dg)
        m = eo.to_mesh()
        mat = eo.matrix_world
        for v in m.vertices:
            w = mat @ v.co
            xs.append(w.x)
            ys.append(w.y)
            zs.append(w.z)
        eo.to_mesh_clear()
    return Vector((min(xs), min(ys), min(zs))), Vector((max(xs), max(ys), max(zs)))


def _build_camera_for_bbox(cfg: ModelConfig, col_cams: bpy.types.Collection, bmin: Vector, bmax: Vector) -> None:
    # Model 3 baseline: length 4.694 m, width 1.85 m, height 1.44 m -> dist=5.45, target=(0.02, 0.08, 0.72)
    length = bmax.y - bmin.y
    height = bmax.z - bmin.z
    center_y = 0.5 * (bmin.y + bmax.y)
    center_z = 0.5 * (bmin.z + bmax.z)
    # Scale camera distance proportionally to vehicle diagonal length & height so every model fills the 440x254 stage cohesively
    size_factor = max(length / 4.694, height / 1.443 * 0.92)
    dist = 5.45 * size_factor * cfg.dist_scale
    az = math.radians(41.5)
    el = math.radians(21.5)
    target = Vector((0.02, center_y + 0.08, center_z))
    cam_pos = target + Vector((
        dist * math.cos(el) * math.sin(az),
        -dist * math.cos(el) * math.cos(az),
        dist * math.sin(el),
    ))
    c3q_data = bpy.data.cameras.new("Cam_CalmCar_3Q")
    c3q_data.type = "PERSP"
    c3q_data.sensor_fit = "VERTICAL"
    c3q_data.sensor_height = 24.0
    c3q_data.lens = 24.0 / (2.0 * math.tan(math.radians(40.0) * 0.5))
    c3q_data.clip_start = 0.1
    c3q_data.clip_end = 100.0
    c3q_data.shift_x = cfg.shift_x
    c3q_data.shift_y = cfg.shift_y
    c3q = bpy.data.objects.new("Cam_CalmCar_3Q", c3q_data)
    c3q.location = cam_pos
    _look_at(c3q, target)
    col_cams.objects.link(c3q)


def _build_dynamic_overlays(
    cfg: ModelConfig,
    bmin: Vector,
    bmax: Vector,
    cp_world: Vector,
    col_solid: bpy.types.Collection,
    col_hl: bpy.types.Collection,
    mat_white: bpy.types.Material,
    mat_black: bpy.types.Material,
) -> Dict[str, List[bpy.types.Object]]:
    groups: Dict[str, List[bpy.types.Object]] = {"climate": [], "sentry": [], "headlights": [], "charging_bolt": []}
    bpy.context.view_layer.update()
    dg = bpy.context.evaluated_depsgraph_get()
    scene = bpy.context.scene
    length = bmax.y - bmin.y
    half_w = 0.5 * (bmax.x - bmin.x)
    height = bmax.z - bmin.z

    # 1. Climate airflow waves raycasted directly onto windshield
    y0 = bmin.y + length * cfg.climate_y_frac[0]
    y1 = bmin.y + length * cfg.climate_y_frac[1]
    climate_lines = []
    for x0 in (-0.26, 0.0, +0.26):
        wave = []
        last_norm = Vector((0.0, -0.45, 0.89)).normalized()
        for i in range(18):
            t = i / 17.0
            y = y0 + (y1 - y0) * t
            x = x0 + 0.042 * math.sin(t * 2.5 * math.pi)
            ok, loc, norm, _, _, _ = scene.ray_cast(dg, Vector((x, y, bmax.z + 1.0)), Vector((0.0, 0.0, -1.0)))
            if ok and norm.z > 0.15:
                pt = loc + norm.normalized() * 0.015
                last_norm = norm.normalized()
            else:
                pt = Vector((x, y, bmin.z + height * (0.72 + 0.16 * t)))
            wave.append((pt.x, pt.y, pt.z))
        climate_lines.append(wave)
        tip = Vector(wave[-1])
        prev = Vector(wave[-2])
        fwd = (tip - prev).normalized()
        side_v = fwd.cross(last_norm).normalized()
        climate_lines.append([
            tuple(tip - fwd * 0.058 + side_v * 0.040),
            tuple(tip),
            tuple(tip - fwd * 0.058 - side_v * 0.040),
        ])
    o_clim = _build_polyline_strip("Overlay_ClimateWaves", climate_lines, col_solid, mat_white, strip_offset=(0.0, 0.0, -0.0020))
    o_clim["orig_mats"] = ["Overlay_White"]
    groups["climate"].append(o_clim)

    # 2. Sentry Mode eye centered on roof via top-down raycast
    sy = bmin.y + length * cfg.sentry_y_frac
    ok_s, hit_loc, hit_norm, _, _, _ = scene.ray_cast(dg, Vector((0.0, sy, bmax.z + 1.0)), Vector((0.0, 0.0, -1.0)))
    if ok_s and hit_norm.z > 0.4:
        s_center = hit_loc.copy()
        s_norm = hit_norm.normalized()
    else:
        s_center = Vector((0.0, sy, bmax.z))
        s_norm = Vector((0.0, 0.0, 1.0))
    s_u = Vector((1.0, 0.0, 0.0))
    s_u = (s_u - s_norm * s_u.dot(s_norm)).normalized()
    s_v = s_norm.cross(s_u).normalized()

    def roof_ring(name: str, r: float, lift: float, mat: bpy.types.Material, mark: bool) -> bpy.types.Object:
        base = s_center + s_norm * lift
        pts = [
            tuple(base + s_u * (r * math.cos(2 * math.pi * i / 32)) + s_v * (r * math.sin(2 * math.pi * i / 32)))
            for i in range(32)
        ]
        return _build_polygon(name, pts, col_solid, mat, mark_border=mark)

    scale_r = max(1.0, length / 4.7)
    o_so = roof_ring("Overlay_SentryOuter", 0.115 * scale_r, 0.010, mat_white, True)
    o_sp = roof_ring("Overlay_SentryPupil", 0.062 * scale_r, 0.014, mat_black, True)
    o_sp["orig_mats"] = ["Overlay_Black"]
    o_sg = roof_ring("Overlay_SentryGlint", 0.020 * scale_r, 0.018, mat_white, False)
    o_so["orig_mats"] = ["Overlay_White"]
    o_sg["orig_mats"] = ["Overlay_White"]
    groups["sentry"].extend([o_so, o_sp, o_sg])

    # 3. Headlight Flash Rays placed cleanly at front bumper headlight corners
    hl_z = bmin.z + height * (0.50 if cfg.asset_id != "cybertruck" else 0.56)
    hl_y = bmin.y + 0.12
    beams = []
    for side in (+1.0, -1.0):
        for (xf, dy, dz, sx_spread) in [
            (0.58, 0.00, -0.02, -0.05),
            (0.70, 0.06, +0.01, 0.00),
            (0.82, 0.14, +0.04, +0.06),
        ]:
            x = half_w * xf
            p0 = (side * x, hl_y + dy, hl_z + dz)
            p1 = (side * (x + sx_spread), hl_y + dy - 0.62, hl_z + dz - 0.05)
            beams.append([p0, p1])
    o_hl = _build_polyline_strip("Overlay_HeadlightBeams", beams, col_hl, mat_white, strip_offset=(0.0, 0.0, -0.0025))
    o_hl["orig_mats"] = ["Overlay_White"]
    groups["headlights"].append(o_hl)

    # 4. Compact Charging Lightning Bolt hovering cleanly above the model's exact ChargePort world position
    u_vec = Vector((0.62, 0.78, 0.0)).normalized()
    v_vec = Vector((0.0, 0.0, 1.0))
    bolt_2d = [
        (0.022, 0.115),
        (-0.054, -0.009),
        (0.004, -0.009),
        (-0.022, -0.115),
        (0.054, 0.009),
        (-0.004, 0.009),
    ]
    center = Vector((cp_world.x + 0.11, cp_world.y + 0.08, cp_world.z + 0.24))
    bolt_3d = [tuple(center + u_vec * lx + v_vec * lz) for (lx, lz) in bolt_2d]
    o_bolt = _build_polygon("Overlay_ChargingBolt", bolt_3d, col_solid, mat_black, mark_border=True)
    o_bolt["orig_mats"] = ["Overlay_Black"]
    groups["charging_bolt"].append(o_bolt)

    return groups


# ---------------------------------------------------------------------------
# Build & Extract One Model
# ---------------------------------------------------------------------------
def build_one_model(cfg: ModelConfig) -> Path:
    model_dir = EXTRACTED_DIR / cfg.folder
    glb_path = model_dir / cfg.glb_name
    unreal_path = model_dir / "unreal.json"
    cable_path = model_dir / "cables" / "US.glb"
    if not glb_path.exists():
        raise FileNotFoundError(f"Missing {glb_path}")

    print(f"\n================ Building {cfg.asset_id} ({cfg.folder}) ================")
    meta = json.loads(unreal_path.read_text(encoding="utf-8"))
    hidden_nodes = set(meta.get("hidden_nodes", []))
    ground_nodes = set(meta.get("ground_nodes", []))

    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.unit_settings.system = "METRIC"
    scene.unit_settings.scale_length = 1.0

    bpy.ops.import_scene.gltf(filepath=str(glb_path))
    root = bpy.data.objects.get(cfg.root_name) or next((o for o in bpy.data.objects if o.parent is None), None)
    assert root is not None, f"No root object in {glb_path}"

    # Rotate 180 deg around Z so -Y = nose, +X = driver's left, +Z = up
    root.rotation_mode = "XYZ"
    root.rotation_euler = (0.0, 0.0, math.pi)
    bpy.context.view_layer.update()

    # Delete hidden, ground, VFX, brake calipers/rotors, global light/charge duplicates
    common_delete = ({
        "Floor", "GroundPlane", "Ground_Shadow", "Ground_Shadow2",
        "Headlights_Projections", "Headlights_Projections2",
        "Stoplights_Projections", "Taillights_Projection", "Taillights_Projections2",
        "Defrost_Front", "Defrost_Rear",
        "Plate_US", "Plate_US2", "Plate_EU", "Plate_EU2",
        "Spoiler", "Spoiler1", "Spoiler_Perf", "Foglights_Cover",
    } | set(cfg.extra_delete) | hidden_nodes | ground_nodes) - set(cfg.keep_hidden_nodes)

    def should_delete(o: bpy.types.Object) -> bool:
        nm = o.name
        if nm in common_delete:
            return True
        low = nm.lower()
        if low.endswith("_global") or "_global_" in low or "_global." in low:
            return True
        if nm.startswith(("Caliper_", "Rotor_")):
            return True
        if "projection" in low or "beam_glow" in low or "defrost_" in low or "sensor_" in low:
            return True
        return False

    # Also remove descendants of deleted VFX containers (e.g., Headlights_Beam)
    to_drop: Set[str] = set()
    for o in bpy.data.objects:
        if should_delete(o):
            stack = [o]
            while stack:
                cur = stack.pop()
                to_drop.add(cur.name)
                stack.extend(cur.children)
    for nm in list(to_drop):
        o = bpy.data.objects.get(nm)
        if o is not None:
            bpy.data.objects.remove(o, do_unlink=True)

    # Import US NACS charging cable and attach to ChargePort node
    cable_objs: List[bpy.types.Object] = []
    cp_node = next((bpy.data.objects.get(c) for c in cfg.cable_parent_candidates if bpy.data.objects.get(c) is not None), None)
    if cable_path.exists() and cp_node is not None:
        before = set(bpy.data.objects)
        bpy.ops.import_scene.gltf(filepath=str(cable_path))
        new_objs = [o for o in bpy.data.objects if o not in before]
        cable_root = next((o for o in new_objs if o.parent is None), None)
        if cable_root is not None:
            cable_root.parent = cp_node
            cable_root.location = (0.0, 0.0, 0.0)
            cable_root.rotation_mode = "XYZ"
            cable_root.rotation_euler = tuple(math.radians(a) for a in cfg.cable_euler_deg)
        for o in new_objs:
            if o.name == "Charging_Animation_Geo":
                bpy.data.objects.remove(o, do_unlink=True)
                continue
            if o.type == "MESH":
                o["orig_mats"] = ["Cable_Black"] * max(1, len(o.data.materials))
                cable_objs.append(o)

    bpy.context.view_layer.update()

    # Sample official glTF animation poses and clear NLA tracks
    poses = _sample_all_poses(cfg)

    # Apply closed pose to ground tires cleanly to Z = 0
    for nm, pdict in poses.items():
        o = bpy.data.objects.get(nm)
        if o is not None:
            loc, quat, scl = pdict["closed"]
            o.rotation_mode = "QUATERNION"
            o.location = loc.copy()
            o.rotation_quaternion = quat.copy()
            o.scale = scl.copy()
    bpy.context.view_layer.update()

    # Identify wheels & ground vehicle so lowest tire vertex sits at Z = 0
    wheel_objs = [
        o for o in bpy.data.objects
        if o.type == "MESH" and o.name.startswith(cfg.wheel_prefixes) and "Steering_Wheel" not in o.name
    ]
    if wheel_objs:
        deps = bpy.context.evaluated_depsgraph_get()
        min_z = min((o.evaluated_get(deps).matrix_world @ v.co).z for o in wheel_objs for v in o.data.vertices)
        root.location.z -= min_z
        bpy.context.view_layer.update()

    # Classify meshes into Freestyle semantic collections
    col_fs = get_or_create_collection("Freestyle_Groups")
    col_ext = get_or_create_collection("FS_Exterior", col_fs)
    col_creases = get_or_create_collection("FS_Body_Creases", col_fs)
    col_wheels = get_or_create_collection("FS_Wheels", col_fs)
    col_lights = get_or_create_collection("FS_Lights", col_fs)
    col_interior = get_or_create_collection("FS_Interior", col_fs)
    col_cable = get_or_create_collection("FS_Cable", col_fs)
    col_ov_solid = get_or_create_collection("FS_Overlays_Solid", col_fs)
    col_ov_hl = get_or_create_collection("FS_Overlays_Headlights", col_fs)
    col_cams = get_or_create_collection("Cameras")

    cable_set = set(cable_objs)
    wheel_set = set(wheel_objs)

    def is_interior_mesh(name: str) -> bool:
        low = name.lower()
        return any(tok in low for tok in (
            "interior", "seat", "dashboard", "console", "doorcard", "screen_",
            "display", "steering_wheel", "stalk", "trunk_card", "underhood", "frunk",
            "lhd", "rhd", "carpet",
        ))

    def is_glass_mesh(name: str) -> bool:
        low = name.lower()
        return ("window" in low or "lights_glass" in low or "glass" in low) and "door" not in low

    def is_light_detail(name: str) -> bool:
        low = name.lower()
        return low in (
            "lights", "lights_trunk", "lights_front", "lights_rear", "lights2",
            "lights_trunk2", "lights_hood2", "light_spoiler", "brake_lights_off",
        )

    for o in bpy.data.objects:
        if o.type != "MESH":
            continue
        if o.get("orig_mats") is None:
            o["orig_mats"] = [m.name if m else "None" for m in o.data.materials]
        o["is_clear_glass"] = False

        if o in cable_set:
            link_unique(o, col_cable)
        elif o in wheel_set:
            link_unique(o, col_ext)
            link_unique(o, col_wheels)
        elif is_light_detail(o.name):
            link_unique(o, col_lights)
        elif is_interior_mesh(o.name):
            link_unique(o, col_interior)
        elif is_glass_mesh(o.name):
            link_unique(o, col_ext)
        else:
            link_unique(o, col_ext)
            link_unique(o, col_creases)

    # Measure vehicle exterior bounding box (excluding cable)
    ext_for_bbox = [o for o in col_ext.objects if "Mirror" not in o.name and o not in cable_set]
    bmin, bmax = _measure_bbox(ext_for_bbox)
    cp_world = cp_node.matrix_world.translation.copy() if cp_node is not None else Vector((bmax.x, bmax.y * 0.78, bmin.z + (bmax.z - bmin.z) * 0.65))
    print(f"  BBox: L={(bmax.y - bmin.y):.3f}m W={(bmax.x - bmin.x):.3f}m H={(bmax.z - bmin.z):.3f}m  ChargePort={tuple(round(x, 2) for x in cp_world)}")

    mat_white = make_flat_material("EInk_White", (1.0, 1.0, 1.0, 1.0))
    mat_black = make_flat_material("EInk_Black", (0.0, 0.0, 0.0, 1.0))
    overlays = _build_dynamic_overlays(cfg, bmin, bmax, cp_world, col_ov_solid, col_ov_hl, mat_white, mat_black)
    _build_camera_for_bbox(cfg, col_cams, bmin, bmax)

    activate_camera(scene, "Cam_CalmCar_3Q")
    apply_visual_style(scene, style_name="outline", line_scale=RENDER_3Q_SCALE * 0.90)

    # Set up studio tmp dir per model
    tmp_dir = OUT_DIR / f"_tmp_{cfg.asset_id}"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    studio.TMP_DIR = tmp_dir

    rig = GenericRig(cfg, poses, cable_objs, overlays)

    def multi_desc(names: Iterable[str]) -> Set[str]:
        out: Set[str] = set()
        for nm in names:
            out |= desc_meshes(nm)
        return out

    m_hood = multi_desc(cfg.hood)
    m_frunk_open = m_hood | {nm for nm in cfg.frunk_extra_meshes if bpy.data.objects.get(nm)}
    m_trunk = multi_desc(cfg.trunk)
    m_trunk_closed_extra = {o.name for o in rig.trunk_hide_objs}
    m_trunk_open_extra = {"Truck_Bed2"} if (cfg.asset_id == "cybertruck" and bpy.data.objects.get("Truck_Bed2")) else set()
    m_cp_closed = desc_meshes(cfg.charge_cap) if cfg.charge_cap else set()
    m_cp_open = m_cp_closed | {nm for nm in cfg.charge_extra_meshes if bpy.data.objects.get(nm)}
    m_cable = {o.name for o in cable_objs} | {o.name for o in overlays["charging_bolt"]}
    m_win_rl = desc_meshes(cfg.win_rl) if cfg.win_rl else set()
    m_door_rl = multi_desc(cfg.door_rl)
    m_win_fl = desc_meshes(cfg.win_fl) if cfg.win_fl else set()
    m_mirror_lf = desc_meshes(cfg.mirror_lf) if cfg.mirror_lf else set()
    m_mirror_rf = desc_meshes(cfg.mirror_rf) if cfg.mirror_rf else set()
    m_door_fl_no_mir = multi_desc(cfg.door_fl) - m_mirror_lf
    m_door_fl_with_mir = multi_desc(cfg.door_fl)
    m_door_fr = multi_desc(cfg.door_fr)
    m_door_rr = multi_desc(cfg.door_rr)

    layers: Dict[str, List[dict]] = {}

    # 1. Core closed body & closed cutout masks
    print(f"  [1/19] body...")
    rig.set_pose()
    all_visible_body = {o.name for o in bpy.data.objects if o.type == "MESH" and not o.hide_render}
    mask_body = render_id_mask(scene, all_visible_body, "body")
    closed_trunk = render_id_mask(scene, m_trunk | m_trunk_closed_extra, "closed_trunk") if (m_trunk or m_trunk_closed_extra) else np.zeros_like(mask_body)
    closed_hood = render_id_mask(scene, m_hood, "closed_hood") if m_hood else np.zeros_like(mask_body)
    closed_cp = render_id_mask(scene, m_cp_closed, "closed_cp") if m_cp_closed else np.zeros_like(mask_body)
    closed_win_rl = render_id_mask(scene, m_win_rl, "closed_win_rl") if m_win_rl else np.zeros_like(mask_body)
    closed_door_rl = render_id_mask(scene, m_door_rl, "closed_door_rl") if m_door_rl else np.zeros_like(mask_body)
    closed_win_fl = render_id_mask(scene, m_win_fl, "closed_win_fl") if m_win_fl else np.zeros_like(mask_body)
    closed_door_fl = render_id_mask(scene, m_door_fl_no_mir, "closed_door_fl") if m_door_fl_no_mir else np.zeros_like(mask_body)

    svg_body = render_freestyle_raw_svg(scene, "body", transparent_glass=False, sentinel_interior=False)
    body_ops: List[dict] = []
    d_body_bg = _trace_mask_compact(mask_body, rdp_eps=0.35, min_area=10.0)
    if d_body_bg:
        body_ops.append({"kind": "bg_white", "d": d_body_bg})
    body_ops.extend(extract_batched_strokes(svg_body, keep_mask=None, rdp_eps=0.28))
    layers["body"] = body_ops

    def extract_patch(
        layer_id: str,
        pose_kwargs: dict,
        open_mask_objs: Set[str],
        *,
        closed_cutout: Optional[np.ndarray] = None,
        cutout_dilate: int = 2,
        open_dilate: int = 1,
        stroke_dilate: int = 4,
        always_fill: bool = False,
        include_white_bg: bool = True,
        only_linesets: Optional[Set[str]] = None,
    ) -> List[dict]:
        rig.set_pose(**pose_kwargs)
        m_open = render_id_mask(scene, open_mask_objs, layer_id) if open_mask_objs else np.zeros_like(mask_body)
        if closed_cutout is not None and closed_cutout.any():
            m_erase = dilate_mask(closed_cutout, cutout_dilate) | dilate_mask(m_open, open_dilate)
        else:
            m_erase = dilate_mask(m_open, open_dilate)

        ops: List[dict] = []
        if include_white_bg and m_erase.any():
            d_bg = _trace_mask_compact(m_erase, rdp_eps=0.30, min_area=1.5)
            if d_bg:
                ops.append({"kind": "bg_white", "d": d_bg})

        if always_fill and m_erase.any():
            eink_m = render_eink_black_mask(scene, layer_id, transparent_glass=False)
            d_fill = _trace_mask_compact(eink_m & dilate_mask(m_erase, 1), rdp_eps=0.28, min_area=0.9)
            if d_fill:
                ops.append({"kind": "always_fill", "d": d_fill})

        keep_strokes = None if only_linesets is not None else dilate_mask(m_erase, stroke_dilate)
        raw_svg = render_freestyle_raw_svg(
            scene,
            layer_id,
            only_linesets=only_linesets,
            transparent_glass=False,
            sentinel_interior=False,
        )
        ops.extend(extract_batched_strokes(raw_svg, keep_mask=keep_strokes, rdp_eps=0.28))
        return ops

    print("  [2..5/19] far doors & right mirror...")
    layers["door_fr_open"] = extract_patch("door_fr_open", dict(door_fr=True, show_mirror_rf=True), m_door_fr, stroke_dilate=5)
    layers["door_rr_open"] = extract_patch("door_rr_open", dict(door_rr=True), m_door_rr, stroke_dilate=5)
    if m_mirror_rf:
        layers["mirror_right_folded"] = extract_patch("mirror_right_folded", dict(show_mirror_rf=True, fold_mirror_rf=True), m_mirror_rf, stroke_dilate=5)
        layers["mirror_right_unfolded"] = extract_patch("mirror_right_unfolded", dict(show_mirror_rf=True, fold_mirror_rf=False), m_mirror_rf, stroke_dilate=5)

    print("  [6..9/19] trunk, frunk, charge port, cable...")
    layers["trunk_open"] = extract_patch("trunk_open", dict(trunk=True), m_trunk | m_trunk_open_extra, closed_cutout=closed_trunk)
    layers["frunk_open"] = extract_patch("frunk_open", dict(frunk=True), m_frunk_open, closed_cutout=closed_hood)
    if m_cp_open:
        layers["charge_port_open"] = extract_patch("charge_port_open", dict(charge_port=True), m_cp_open, closed_cutout=closed_cp, cutout_dilate=3, stroke_dilate=5)
    if m_cable:
        layers["charging_cable"] = extract_patch("charging_cable", dict(charge_port=True, charging=True), m_cable, always_fill=True, stroke_dilate=5)

    print("  [10..16/19] near windows, near doors, left mirror...")
    if m_win_rl:
        layers["win_rl_open"] = extract_patch("win_rl_open", dict(win_rl=True), set(), closed_cutout=closed_win_rl, cutout_dilate=1, open_dilate=0)
    layers["door_rl_open_win_closed"] = extract_patch("door_rl_open_win_closed", dict(door_rl=True, win_rl=False), m_door_rl, closed_cutout=closed_door_rl)
    layers["door_rl_open_win_open"] = extract_patch("door_rl_open_win_open", dict(door_rl=True, win_rl=True), m_door_rl, closed_cutout=closed_door_rl)
    if m_win_fl:
        layers["win_fl_open"] = extract_patch("win_fl_open", dict(win_fl=True), set(), closed_cutout=closed_win_fl, cutout_dilate=1, open_dilate=0)
    if m_mirror_lf:
        layers["mirror_left_folded"] = extract_patch("mirror_left_folded", dict(show_mirror_lf=True, fold_mirror_lf=True), m_mirror_lf)
        layers["mirror_left_unfolded"] = extract_patch("mirror_left_unfolded", dict(show_mirror_lf=True, fold_mirror_lf=False), m_mirror_lf)
    layers["door_fl_open_win_closed"] = extract_patch("door_fl_open_win_closed", dict(door_fl=True, win_fl=False, show_mirror_lf=True), m_door_fl_with_mir, closed_cutout=closed_door_fl)
    layers["door_fl_open_win_open"] = extract_patch("door_fl_open_win_open", dict(door_fl=True, win_fl=True, show_mirror_lf=True), m_door_fl_with_mir, closed_cutout=closed_door_fl)

    print("  [17..19/19] climate, sentry, headlights...")
    layers["climate_on"] = extract_patch("climate_on", dict(climate=True), set(), include_white_bg=False, only_linesets={"LS_Overlays_Solid"})
    layers["sentry_on"] = extract_patch(
        "sentry_on", dict(sentry=True),
        {"Overlay_SentryOuter", "Overlay_SentryPupil", "Overlay_SentryGlint"},
        open_dilate=0, always_fill=True, include_white_bg=True, only_linesets={"LS_Overlays_Solid"},
    )
    layers["headlights_on"] = extract_patch("headlights_on", dict(headlights=True), set(), include_white_bg=False, only_linesets={"LS_Overlays_Headlights"})

    shutil.rmtree(tmp_dir, ignore_errors=True)

    packed = pack_layers_json(float(VIEW_3Q_W), float(VIEW_3Q_H), layers)
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    out = ASSETS_DIR / f"{cfg.asset_id}.json"
    out.write_text(json.dumps(packed, separators=(",", ":")), encoding="utf-8")
    print(f"[{cfg.asset_id}] Wrote {out} ({out.stat().st_size / 1024:.1f} KB, {len(packed['layers'])} layers)")
    return out


def main() -> None:
    argv = sys.argv[sys.argv.index("--") + 1:] if "--" in sys.argv else []
    targets = argv if argv else ["model_3", *MODEL_CONFIGS.keys()]
    for t in targets:
        if t == "model_3":
            export_existing_model3()
        elif t in MODEL_CONFIGS:
            build_one_model(MODEL_CONFIGS[t])
        else:
            raise SystemExit(f"Unknown model id: {t}")


if __name__ == "__main__":
    main()
