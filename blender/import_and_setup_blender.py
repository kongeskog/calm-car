#!/usr/bin/env python3
"""
Import Tesla's official 2017-2023 Model 3 (`3_High.glb` + `cables/US.glb`) extracted from
the user's own Tesla Android bundle into Blender 4.2 LTS, configure dual pure B&W
Freestyle styles (`outline` & `eink`), bake all 16 Calm Car vehicle states using Tesla's
built-in glTF closure animations, and set up the exact Tesla mobile-app 3/4 camera plus
4 orthographic technical blueprint cameras.

Usage:
  ~/.local/opt/blender/blender --background --python-exit-code 1 \
      --python import_and_setup_blender.py
"""

from __future__ import annotations

import json
import math
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

import bmesh
import bpy
from mathutils import Euler, Quaternion, Vector

SCRIPT_DIR = Path(__file__).resolve().parent
EXTRACTED_DIR = SCRIPT_DIR / "extracted" / "model3_high"
GLB_PATH = EXTRACTED_DIR / "3_High.glb"
US_CABLE_GLB = EXTRACTED_DIR / "cables" / "US.glb"
UNREAL_JSON = EXTRACTED_DIR / "unreal.json"
OUT_BLEND = SCRIPT_DIR / "tesla_model3_official_freestyle.blend"

# ---------------------------------------------------------------------------
# Calm Car 16 States & Render Constants
# ---------------------------------------------------------------------------
VIEW_3Q_W = 440
VIEW_3Q_H = 254
RENDER_3Q_SCALE = 3  # 1320 x 762 -> normalized cleanly to 440 x 254 SVG

ORTHO_RESOLUTIONS: Dict[str, Tuple[int, int]] = {
    "Cam_Ortho_Side": (1600, 660),
    "Cam_Ortho_Front": (960, 740),
    "Cam_Ortho_Rear": (960, 740),
    "Cam_Ortho_Top": (1600, 880),
}


@dataclass(frozen=True)
class CarStateSpec:
    slug: str
    title: str
    locked: bool = True
    door_fl: bool = False
    door_rl: bool = False
    door_fr: bool = False
    door_rr: bool = False
    win_fl: bool = False
    win_rl: bool = False
    frunk: bool = False
    trunk: bool = False
    charge_port: bool = False
    charging: bool = False
    climate: bool = False
    sentry: bool = False
    headlights: bool = False


CALM_CAR_STATES: List[CarStateSpec] = [
    CarStateSpec("01-locked", "Locked (mirrors folded)", locked=True),
    CarStateSpec("02-unlocked", "Unlocked (mirrors unfolded)", locked=False),
    CarStateSpec("03-door-front-left", "Front-left (driver) door open", locked=False, door_fl=True),
    CarStateSpec("04-door-rear-left", "Rear-left door open", locked=False, door_rl=True),
    CarStateSpec("05-door-front-right", "Front-right (passenger) door open", locked=False, door_fr=True),
    CarStateSpec("06-door-rear-right", "Rear-right door open", locked=False, door_rr=True),
    CarStateSpec("07-doors-all-open", "All four doors open", locked=False, door_fl=True, door_rl=True, door_fr=True, door_rr=True),
    CarStateSpec("08-windows-vented", "Windows vented / open", locked=False, win_fl=True, win_rl=True),
    CarStateSpec("09-frunk-open", "Frunk open", locked=False, frunk=True),
    CarStateSpec("10-trunk-open", "Trunk open", locked=False, trunk=True),
    CarStateSpec("11-charge-port-open", "Charge port open", locked=True, charge_port=True),
    CarStateSpec("12-charging", "Charging (cable plugged in)", locked=True, charge_port=True, charging=True),
    CarStateSpec("13-climate-on", "Climate active", locked=True, climate=True),
    CarStateSpec("14-sentry-on", "Sentry mode active", locked=True, sentry=True),
    CarStateSpec("15-headlights-on", "Headlights on / flash", locked=False, headlights=True),
    CarStateSpec("16-all-open", "All open showcase", locked=False, door_fl=True, door_rl=True, door_fr=True, door_rr=True, win_fl=True, frunk=True, trunk=True, charge_port=True),
]


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
def get_or_create_collection(name: str, parent: Optional[bpy.types.Collection] = None) -> bpy.types.Collection:
    col = bpy.data.collections.get(name)
    if col is None:
        col = bpy.data.collections.new(name)
        target = parent if parent is not None else bpy.context.scene.collection
        target.children.link(col)
    return col


def link_unique(obj: bpy.types.Object, col: bpy.types.Collection) -> None:
    if obj.name not in col.objects:
        col.objects.link(obj)


def make_flat_material(name: str, rgba: Tuple[float, float, float, float]) -> bpy.types.Material:
    mat = bpy.data.materials.get(name)
    if mat is None:
        mat = bpy.data.materials.new(name=name)
    mat.use_nodes = True
    mat.diffuse_color = rgba
    nt = mat.node_tree
    nt.nodes.clear()
    out = nt.nodes.new("ShaderNodeOutputMaterial")
    emit = nt.nodes.new("ShaderNodeEmission")
    emit.inputs["Color"].default_value = rgba
    emit.inputs["Strength"].default_value = 1.0
    nt.links.new(emit.outputs["Emission"], out.inputs["Surface"])
    return mat


def make_transparent_material(name: str = "EInk_Glass_Transparent") -> bpy.types.Material:
    mat = bpy.data.materials.get(name)
    if mat is None:
        mat = bpy.data.materials.new(name=name)
    mat.use_nodes = True
    mat.diffuse_color = (1.0, 1.0, 1.0, 0.0)
    nt = mat.node_tree
    nt.nodes.clear()
    out = nt.nodes.new("ShaderNodeOutputMaterial")
    transp = nt.nodes.new("ShaderNodeBsdfTransparent")
    transp.inputs["Color"].default_value = (1.0, 1.0, 1.0, 1.0)
    nt.links.new(transp.outputs["BSDF"], out.inputs["Surface"])
    return mat


def _extract_faces_to_new_object(
    src_obj: bpy.types.Object,
    new_name: str,
    face_predicate,
    rename_slots: Optional[Dict[str, str]] = None,
) -> Optional[bpy.types.Object]:
    """Split polygons matching face_predicate(poly, world_center, orig_mat_name) out of src_obj
    into a sibling mesh object (zero Z-fighting, exact parent/transform preserved).
    """
    orig_mats = list(src_obj.get("orig_mats") or [m.name if m else "None" for m in src_obj.data.materials])
    mw = src_obj.matrix_world

    src_bm = bmesh.new()
    src_bm.from_mesh(src_obj.data)
    src_bm.faces.ensure_lookup_table()

    matched_indices = set()
    for f in src_bm.faces:
        wc = mw @ f.calc_center_median()
        mname = orig_mats[f.material_index] if f.material_index < len(orig_mats) else "None"
        if face_predicate(f, wc, mname):
            matched_indices.add(f.index)

    if not matched_indices:
        src_bm.free()
        return None

    # Build extracted mesh from matched faces
    dst_bm = bmesh.new()
    dst_bm.from_mesh(src_obj.data)
    dst_bm.faces.ensure_lookup_table()
    drop_dst = [f for f in dst_bm.faces if f.index not in matched_indices]
    bmesh.ops.delete(dst_bm, geom=drop_dst, context="FACES")

    # Remove matched faces from source mesh so there is zero Z-fighting
    drop_src = [f for f in src_bm.faces if f.index in matched_indices]
    bmesh.ops.delete(src_bm, geom=drop_src, context="FACES")

    src_bm.to_mesh(src_obj.data)
    src_bm.free()
    src_obj.data.update()

    new_mesh = bpy.data.meshes.new(new_name)
    for m in src_obj.data.materials:
        new_mesh.materials.append(m)
    dst_bm.to_mesh(new_mesh)
    dst_bm.free()
    new_mesh.update()

    new_obj = bpy.data.objects.new(new_name, new_mesh)
    new_obj.parent = src_obj.parent
    new_obj.matrix_local = src_obj.matrix_local.copy()
    for col in src_obj.users_collection:
        link_unique(new_obj, col)

    rename_map = rename_slots or {}
    new_obj["orig_mats"] = [rename_map.get(mn, mn) for mn in orig_mats]
    return new_obj


def _build_polyline_strip(
    name: str,
    polylines: Sequence[Sequence[Tuple[float, float, float]]],
    col: bpy.types.Collection,
    mat: bpy.types.Material,
    *,
    closed: bool = False,
    strip_width: float = 0.0025,
    strip_offset: Optional[Tuple[float, float, float]] = None,
) -> bpy.types.Object:
    """Create a microscopic quad-ribbon polyline so Blender Freestyle renders it reliably."""
    bm = bmesh.new()
    marked = []
    for pts in polylines:
        if len(pts) < 2:
            continue
        vecs = [Vector(p) for p in pts]
        n = len(vecs)
        front_vs = [bm.verts.new(v) for v in vecs]
        back_vs = []
        for i, v in enumerate(vecs):
            if strip_offset is not None:
                off = Vector(strip_offset)
            else:
                t_prev = vecs[(i - 1) % n] if closed else vecs[max(0, i - 1)]
                t_next = vecs[(i + 1) % n] if closed else vecs[min(n - 1, i + 1)]
                tang = t_next - t_prev
                if tang.length < 1e-6:
                    tang = Vector((0.0, 1.0, 0.0))
                tang.normalize()
                ref = Vector((0.0, 0.0, 1.0)) if abs(tang.z) < 0.85 else Vector((1.0, 0.0, 0.0))
                off = tang.cross(ref).normalized() * strip_width
            back_vs.append(bm.verts.new(v + off))
        cnt = n if closed else n - 1
        for i in range(cnt):
            j = (i + 1) % n
            if front_vs[i] == front_vs[j]:
                continue
            try:
                bm.faces.new((front_vs[i], front_vs[j], back_vs[j], back_vs[i]))
            except ValueError:
                pass
        bm.edges.ensure_lookup_table()
        for i in range(cnt):
            j = (i + 1) % n
            e = bm.edges.get((front_vs[i], front_vs[j]))
            if e is not None:
                marked.append(e)
    bm.normal_update()
    bm.edges.index_update()
    flags = [False] * len(bm.edges)
    for e in marked:
        flags[e.index] = True
    mesh = bpy.data.meshes.new(name)
    bm.to_mesh(mesh)
    bm.free()
    if flags and len(mesh.edges) == len(flags):
        mesh.edges.foreach_set("use_freestyle_mark", flags)
    obj = bpy.data.objects.new(name, mesh)
    col.objects.link(obj)
    obj.data.materials.append(mat)
    return obj


def _build_polygon(
    name: str,
    pts: Sequence[Tuple[float, float, float]],
    col: bpy.types.Collection,
    mat: bpy.types.Material,
    *,
    mark_border: bool = True,
) -> bpy.types.Object:
    bm = bmesh.new()
    vs = [bm.verts.new(p) for p in pts]
    face = bm.faces.new(vs)
    bm.normal_update()
    bm.edges.index_update()
    flags = [mark_border] * len(bm.edges)
    mesh = bpy.data.meshes.new(name)
    bm.to_mesh(mesh)
    bm.free()
    if flags and len(mesh.edges) == len(flags):
        mesh.edges.foreach_set("use_freestyle_mark", flags)
    obj = bpy.data.objects.new(name, mesh)
    col.objects.link(obj)
    obj.data.materials.append(mat)
    return obj


# ---------------------------------------------------------------------------
# Dual E-Ink & Pure Technical Outline Material Switcher (shared with render_freestyle.py!)
# ---------------------------------------------------------------------------
def apply_visual_style(
    scene: bpy.types.Scene,
    style_name: str = "outline",
    line_scale: float = 1.0,
    transparent_glass: bool = False,
) -> None:
    """Switch the imported Tesla Model 3 cleanly between:
      - 'outline' : Pure minimalist white-and-black architectural line art (like tesla_model_3_outline.webp)
      - 'eink'    : Crisp line art + selective solid #000000 e-ink fills (B-pillar, roof dividers, camera
                    notch & mirror, lower grille/trim, open frunk tub, charging plug/bolt, Sentry pupil)
    When `transparent_glass=True`, clear glass panels use Transparent BSDF in Cycles so structural
    roof dividers, front camera notch, B-pillar, and interior contours read crisply through the glass.
    """
    mat_white = make_flat_material("EInk_White", (1.0, 1.0, 1.0, 1.0))
    mat_black = make_flat_material("EInk_Black", (0.0, 0.0, 0.0, 1.0))
    mat_transparent = make_transparent_material("EInk_Glass_Transparent")

    # Light, calm functional black accents when glass is transparent (NO heavy black cowl, roof bars,
    # or thick window surrounds — roof dividers, camera notch, and B-pillar read via crisp linework!)
    light_transparent_black_eink = {
        "Chargeport",
        "Frunk_Carpet",
        "Frunk_Rubber",
        "Cable_Black",
        "Overlay_Black",
    }

    # Structural dark accents for opaque E-Ink mode (clean & restrained: no heavy black B-pillar/roof blocks)
    structural_black_opaque = light_transparent_black_eink | {
        "Exterior",
        "Grille",
        "Grille.001",
    }

    # Cabin upholstery/floor materials (only dark-filled in legacy opaque mode when doors open)
    cabin_dark_opaque_only = {
        "Zero_Black",
        "Plastic_Black",
        "Plastic_Black_Old_Parts",
        "Plastic_Black_Seats",
        "Rubber",
        "Rubber.001",
        "Carpet",
        "Carpet_Old_Parts",
        "InteriorSeats",
        "Leather",
        "Leather.001",
        "Leather.002",
        "Suede",
        "Suede.001",
        "Brakes",
    }

    black_in_eink = (
        set(light_transparent_black_eink)
        if transparent_glass
        else (structural_black_opaque | cabin_dark_opaque_only)
    )

    for obj in bpy.data.objects:
        if obj.type != "MESH":
            continue
        orig_mats = obj.get("orig_mats")
        if orig_mats is None:
            continue

        is_clear_glass = bool(obj.get("is_clear_glass", False))
        for slot_idx, orig_name in enumerate(orig_mats):
            if slot_idx >= len(obj.data.materials):
                continue
            if transparent_glass and is_clear_glass:
                obj.data.materials[slot_idx] = mat_transparent
            elif style_name == "outline":
                # Pure architectural outline: EVERY surface is pure white (except tiny explicit Overlay_Black bolt/pupil)
                if orig_name == "Overlay_Black":
                    obj.data.materials[slot_idx] = mat_black
                else:
                    obj.data.materials[slot_idx] = mat_white
            else:
                # 'eink': selective high-contrast black accents + pure white painted body/wheels/cabin
                if orig_name in black_in_eink:
                    obj.data.materials[slot_idx] = mat_black
                else:
                    obj.data.materials[slot_idx] = mat_white

    # Configure Freestyle LineSets cleanly for the active style
    _configure_freestyle(
        scene,
        style_name=style_name,
        line_scale=line_scale,
        transparent_glass=transparent_glass,
    )


def _configure_freestyle(
    scene: bpy.types.Scene,
    style_name: str,
    line_scale: float,
    transparent_glass: bool = False,
) -> None:
    scene.render.engine = "CYCLES"
    scene.cycles.device = "CPU"
    scene.cycles.samples = 8
    scene.cycles.use_adaptive_sampling = False
    scene.cycles.use_denoising = False
    scene.cycles.max_bounces = 8 if transparent_glass else 0
    scene.cycles.diffuse_bounces = 0
    scene.cycles.glossy_bounces = 0
    scene.cycles.transmission_bounces = 0
    scene.cycles.transparent_max_bounces = 8 if transparent_glass else 0

    if scene.world is None:
        scene.world = bpy.data.worlds.new("World_White")
    scene.world.use_nodes = True
    wnt = scene.world.node_tree
    wnt.nodes.clear()
    wout = wnt.nodes.new("ShaderNodeOutputWorld")
    wbg = wnt.nodes.new("ShaderNodeBackground")
    wbg.inputs["Color"].default_value = (1.0, 1.0, 1.0, 1.0)
    wbg.inputs["Strength"].default_value = 1.0
    wnt.links.new(wbg.outputs["Background"], wout.inputs["Surface"])

    # Pure linear/Standard transform so #FFF = 255 and #000 = 0
    scene.view_settings.view_transform = "Standard"
    scene.view_settings.look = "None"
    scene.view_settings.exposure = 0.0
    scene.view_settings.gamma = 1.0

    scene.render.image_settings.file_format = "PNG"
    scene.render.image_settings.color_mode = "RGB"
    scene.render.film_transparent = False

    # Enable Freestyle SVG Exporter (strokes-only native export; fills handled cleanly by Z-buffer pass in eink!)
    try:
        bpy.ops.preferences.addon_enable(module="bl_ext.user_default.freestyle_svg_exporter")
    except Exception:
        pass
    if hasattr(scene, "svg_export"):
        scene.svg_export.use_svg_export = True
        scene.svg_export.mode = "FRAME"
        scene.svg_export.split_at_invisible = False
        scene.svg_export.object_fill = False
        scene.svg_export.line_join_type = "ROUND"

    scene.render.use_freestyle = True
    scene.render.line_thickness_mode = "ABSOLUTE"
    scene.render.line_thickness = 1.0

    vl = scene.view_layers[0]
    vl.use_freestyle = True
    fs = vl.freestyle_settings
    fs.mode = "EDITOR"
    # Tuned crease angle for real smooth-shaded Tesla CAD panels (~144 deg captures real character lines, ignores curved facets!)
    fs.crease_angle = math.radians(144.0)
    fs.use_culling = True
    fs.use_smoothness = True

    while len(fs.linesets) > 0:
        fs.linesets.remove(fs.linesets[0])

    def add_ls(
        name: str,
        *,
        thickness: float,
        color: Tuple[float, float, float] = (0.0, 0.0, 0.0),
        silhouette: bool = False,
        external_contour: bool = False,
        border: bool = False,
        crease: bool = False,
        edge_mark: bool = False,
        material_boundary: bool = False,
        col_name: Optional[str] = None,
        visibility: str = "VISIBLE",
        qi_start: int = 0,
        qi_end: int = 0,
        dashed: Optional[Tuple[int, int]] = None,
        show_render: bool = True,
    ) -> None:
        ls = fs.linesets.new(name)
        ls.show_render = show_render
        ls.select_silhouette = silhouette
        ls.select_external_contour = external_contour
        ls.select_border = border
        ls.select_crease = crease
        ls.select_edge_mark = edge_mark
        ls.select_material_boundary = material_boundary
        ls.select_contour = False
        ls.select_suggestive_contour = False
        ls.select_ridge_valley = False

        ls.visibility = visibility
        if visibility == "RANGE":
            ls.qi_start = qi_start
            ls.qi_end = qi_end

        if col_name is not None and bpy.data.collections.get(col_name) is not None:
            ls.select_by_collection = True
            ls.collection = bpy.data.collections[col_name]
            ls.collection_negation = "INCLUSIVE"
        else:
            ls.select_by_collection = False

        st = bpy.data.linestyles.get(f"Style_{name}")
        if st is None:
            st = bpy.data.linestyles.new(f"Style_{name}")
        st.color = color
        st.alpha = 1.0
        st.thickness = thickness * line_scale
        st.thickness_position = "CENTER"
        st.caps = "ROUND"
        st.use_chaining = True
        st.chaining = "PLAIN"
        st.use_same_object = False
        if dashed is not None:
            st.use_dashed_line = True
            st.dash1 = max(1, int(round(dashed[0] * line_scale)))
            st.gap1 = max(1, int(round(dashed[1] * line_scale)))
        else:
            st.use_dashed_line = False
        if hasattr(st, "use_export_fills"):
            st.use_export_fills = False
        if hasattr(st, "use_export_strokes"):
            st.use_export_strokes = True
        ls.linestyle = st

    # 1. Bold outer vehicle silhouette & external contour (Body, Closures, Glass, Wheels)
    add_ls(
        "LS_Outer_Contour",
        thickness=1.60,
        silhouette=True,
        external_contour=True,
        col_name="FS_Exterior",
    )

    # 2. Primary panel shutlines, glass borders, trim/light/handle boundaries!
    # Using Border + Material Boundary + Edge Mark on Tesla's real CAD panels traces EVERY real seam!
    add_ls(
        "LS_Panel_Seams",
        thickness=0.95,
        border=True,
        material_boundary=True,
        edge_mark=True,
        col_name="FS_Exterior",
    )

    # 3. Sculpted CAD creases (hood ridges, bumper intake, fog pockets, mirror caps, wheel arch lip)
    add_ls(
        "LS_Body_Creases",
        thickness=0.68,
        crease=True,
        col_name="FS_Body_Creases",
    )

    # 4. Official 18" Pinwheel Refresh Aero Wheels (clean tire rings + 5 sculpted Aero blades!)
    add_ls(
        "LS_Wheels",
        thickness=0.82,
        silhouette=True,
        crease=True,
        material_boundary=True,
        col_name="FS_Wheels",
    )

    # 5. Headlights & Taillights internal lens contour (visible cleanly through clear Lights_Glass via QI 0..1!)
    add_ls(
        "LS_Lights_Detail",
        thickness=0.68,
        border=True,
        crease=True,
        material_boundary=True,
        col_name="FS_Lights",
        visibility="RANGE",
        qi_start=0,
        qi_end=1,
    )

    # 6. Minimalist interior contours when doors/frunk/trunk open
    #    In opaque 'eink', cabin upholstery is black -> white strokes; in 'outline' or transparent_glass, cabin is white -> black strokes!
    int_color = (1.0, 1.0, 1.0) if (style_name == "eink" and not transparent_glass) else (0.0, 0.0, 0.0)
    add_ls(
        "LS_Interior_Open",
        thickness=0.72,
        color=int_color,
        silhouette=True,
        border=True,
        col_name="FS_Interior",
        visibility="VISIBLE",
    )

    # 7. Official NACS US Charging Cable & Handle
    add_ls(
        "LS_Cable",
        thickness=1.35,
        silhouette=True,
        external_contour=True,
        border=True,
        col_name="FS_Cable",
    )

    # 8. Status Overlays (Climate waves, Sentry roof eye, Charging bolt)
    add_ls(
        "LS_Overlays_Solid",
        thickness=1.35,
        edge_mark=True,
        silhouette=True,
        col_name="FS_Overlays_Solid",
    )

    # 9. Dashed Headlight Flash Beams
    add_ls(
        "LS_Overlays_Headlights",
        thickness=1.25,
        edge_mark=True,
        col_name="FS_Overlays_Headlights",
        dashed=(6, 5),
    )

    # 9b. Clean Surface-Conformed Roof Dividers + Front Autopilot Camera Notch (raycasted edge-to-edge
    #     directly onto Windows_Top so lines meet both A-pillars & roof arches with ZERO gaps or hooks!)
    add_ls(
        "LS_Roof_Dividers_Surface",
        thickness=0.92,
        color=(0.0, 0.0, 0.0),
        edge_mark=True,
        col_name="FS_Roof_Dividers_Surface",
    )

    # 10-14. Pass-B Through-Glass LineSets (disabled in Pass A; toggled ON selectively in Pass B when clear glass is hidden!)
    if transparent_glass:
        add_ls(
            "LS_ThroughGlass_Roof",
            thickness=0.86,
            color=(0.0, 0.0, 0.0),
            silhouette=True,
            border=True,
            material_boundary=True,
            col_name="FS_ThroughGlass_Roof",
            show_render=False,
        )
        add_ls(
            "LS_ThroughGlass_Cabin",
            thickness=0.52,
            color=(0.0, 0.0, 0.0),
            silhouette=True,
            border=True,
            col_name="FS_ThroughGlass_Cabin",
            show_render=False,
        )
        add_ls(
            "LS_ThroughGlass_FarBody",
            thickness=0.62,
            color=(0.0, 0.0, 0.0),
            silhouette=True,
            border=True,
            material_boundary=True,
            col_name="FS_ThroughGlass_FarBody",
            show_render=False,
        )
        add_ls(
            "LS_ThroughGlass_DoorRF",
            thickness=0.62,
            color=(0.0, 0.0, 0.0),
            silhouette=True,
            border=True,
            material_boundary=True,
            col_name="FS_ThroughGlass_DoorRF",
            show_render=False,
        )
        add_ls(
            "LS_ThroughGlass_DoorRR",
            thickness=0.68,
            color=(0.0, 0.0, 0.0),
            silhouette=True,
            border=True,
            material_boundary=True,
            col_name="FS_ThroughGlass_DoorRR",
            show_render=False,
        )


# ---------------------------------------------------------------------------
# Official glTF Animation Evaluator & 16-State Keyframe Baker
# ---------------------------------------------------------------------------
def _extract_action_poses() -> Dict[str, Dict[str, Tuple[Optional[Vector], Optional[Quaternion], Optional[Vector]]]]:
    """Sample closed (t=0), vented (t=33%), and open (t=end) transforms from Tesla's glTF Actions."""
    # Map each target object name -> action
    obj_action: Dict[str, bpy.types.Action] = {}
    for obj in bpy.data.objects:
        if obj.animation_data and obj.animation_data.nla_tracks:
            for tr in obj.animation_data.nla_tracks:
                for st in tr.strips:
                    if st.action:
                        obj_action[obj.name] = st.action

    def eval_action_at(act: bpy.types.Action, frame: float):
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

    poses: Dict[str, Dict[str, Tuple[Optional[Vector], Optional[Quaternion], Optional[Vector]]]] = {}
    for obj_name, act in obj_action.items():
        f0, f1 = act.frame_range
        poses[obj_name] = {
            "closed": eval_action_at(act, f0),
            "vented": eval_action_at(act, f0 + (f1 - f0) * 0.34),
            "open": eval_action_at(act, f1),
        }
    return poses


def _clear_nla_and_actions_on_pivots(pivot_names: Iterable[str]) -> None:
    for nm in pivot_names:
        obj = bpy.data.objects.get(nm)
        if obj and obj.animation_data:
            while len(obj.animation_data.nla_tracks) > 0:
                obj.animation_data.nla_tracks.remove(obj.animation_data.nla_tracks[0])
            obj.animation_data.action = None


def _apply_pose_keyframe(
    obj_name: str,
    pose: Tuple[Optional[Vector], Optional[Quaternion], Optional[Vector]],
    frame: int,
) -> None:
    obj = bpy.data.objects.get(obj_name)
    if obj is None:
        return
    loc, quat, scl = pose
    if loc is not None:
        obj.location = loc
        obj.keyframe_insert(data_path="location", frame=frame)
    if quat is not None:
        obj.rotation_mode = "QUATERNION"
        obj.rotation_quaternion = quat
        obj.keyframe_insert(data_path="rotation_quaternion", frame=frame)
    if scl is not None:
        obj.scale = scl
        obj.keyframe_insert(data_path="scale", frame=frame)


def _set_vis_keyframe(objs: Sequence[bpy.types.Object], visible: bool, frame: int) -> None:
    for o in objs:
        o.hide_viewport = not visible
        o.hide_render = not visible
        o.keyframe_insert(data_path="hide_viewport", frame=frame)
        o.keyframe_insert(data_path="hide_render", frame=frame)


# ---------------------------------------------------------------------------
# Cameras (Matched to Official Tesla App `tesla_app_model_3.png` + 4 Ortho Blueprints)
# ---------------------------------------------------------------------------
def _look_at(cam_obj: bpy.types.Object, target: Vector) -> None:
    direction = target - cam_obj.location
    cam_obj.rotation_euler = direction.to_track_quat("-Z", "Y").to_euler()


def _build_cameras(col_cams: bpy.types.Collection, car_height: float) -> None:
    # 1. Cam_CalmCar_3Q — calibrated to Tesla mobile app's exact `parked` preset (unreal.json: fov=40 deg,
    #    elevation ~21.4 deg, azimuth ~41.5 deg off nose toward driver's left +X), tightly framed for 440x254
    #    while leaving headroom for open trunk/frunk/doors and clear top-left for Calm Car's battery status!
    az = math.radians(41.5)
    el = math.radians(21.5)
    dist = 5.45
    target = Vector((0.02, 0.08, 0.72))
    cam_pos = target + Vector((
        dist * math.cos(el) * math.sin(az),
        -dist * math.cos(el) * math.cos(az),
        dist * math.sin(el),
    ))
    c3q_data = bpy.data.cameras.new("Cam_CalmCar_3Q")
    c3q_data.type = "PERSP"
    # 40 deg vertical FOV (matching official Tesla app unreal.json `environment.fov: 40.0`)
    c3q_data.sensor_fit = "VERTICAL"
    c3q_data.sensor_height = 24.0
    c3q_data.lens = 24.0 / (2.0 * math.tan(math.radians(40.0) * 0.5))
    c3q_data.clip_start = 0.1
    c3q_data.clip_end = 100.0
    c3q_data.shift_x = -0.015
    c3q_data.shift_y = -0.035  # Balanced bottom tire cushion + top headroom for open trunk & frunk!
    c3q = bpy.data.objects.new("Cam_CalmCar_3Q", c3q_data)
    c3q.location = cam_pos
    _look_at(c3q, target)
    col_cams.objects.link(c3q)

    # 2. Orthographic Left/Driver Side Elevation (+X looking toward -X, nose on LEFT)
    cs_data = bpy.data.cameras.new("Cam_Ortho_Side")
    cs_data.type = "ORTHO"
    cs_data.ortho_scale = 5.35
    cs = bpy.data.objects.new("Cam_Ortho_Side", cs_data)
    cs.location = Vector((8.0, 0.0, car_height * 0.5))
    _look_at(cs, Vector((0.0, 0.0, car_height * 0.5)))
    col_cams.objects.link(cs)

    # 3. Orthographic Front Elevation (-Y looking toward +Y)
    cf_data = bpy.data.cameras.new("Cam_Ortho_Front")
    cf_data.type = "ORTHO"
    cf_data.ortho_scale = 2.60
    cf = bpy.data.objects.new("Cam_Ortho_Front", cf_data)
    cf.location = Vector((0.0, -8.0, car_height * 0.5))
    _look_at(cf, Vector((0.0, 0.0, car_height * 0.5)))
    col_cams.objects.link(cf)

    # 4. Orthographic Rear Elevation (+Y looking toward -Y)
    cr_data = bpy.data.cameras.new("Cam_Ortho_Rear")
    cr_data.type = "ORTHO"
    cr_data.ortho_scale = 2.60
    cr = bpy.data.objects.new("Cam_Ortho_Rear", cr_data)
    cr.location = Vector((0.0, +8.0, car_height * 0.5))
    _look_at(cr, Vector((0.0, 0.0, car_height * 0.5)))
    col_cams.objects.link(cr)

    # 5. Orthographic Top Plan View (+Z looking down -Z, nose pointing LEFT)
    ct_data = bpy.data.cameras.new("Cam_Ortho_Top")
    ct_data.type = "ORTHO"
    ct_data.ortho_scale = 5.35
    ct = bpy.data.objects.new("Cam_Ortho_Top", ct_data)
    ct.location = Vector((0.0, 0.0, 8.0))
    ct.rotation_euler = Euler((0.0, 0.0, math.radians(+90.0)), "XYZ")
    col_cams.objects.link(ct)


def activate_camera(scene: bpy.types.Scene, cam_name: str) -> None:
    scene.camera = bpy.data.objects[cam_name]
    if cam_name == "Cam_CalmCar_3Q":
        scene.render.resolution_x = VIEW_3Q_W * RENDER_3Q_SCALE
        scene.render.resolution_y = VIEW_3Q_H * RENDER_3Q_SCALE
    elif cam_name in ORTHO_RESOLUTIONS:
        w, h = ORTHO_RESOLUTIONS[cam_name]
        scene.render.resolution_x = w
        scene.render.resolution_y = h
    scene.render.resolution_percentage = 100


# ---------------------------------------------------------------------------
# Lightweight Clean Status Overlays (aligned to real Tesla Model 3 coordinates!)
# ---------------------------------------------------------------------------
def _build_status_overlays(
    col_solid: bpy.types.Collection,
    col_hl: bpy.types.Collection,
    mat_white: bpy.types.Material,
    mat_black: bpy.types.Material,
) -> Dict[str, List[bpy.types.Object]]:
    groups: Dict[str, List[bpy.types.Object]] = {"climate": [], "sentry": [], "headlights": [], "charging_bolt": []}

    # 1. Climate airflow waves hugging the exact evaluated Model 3 windshield glass (+1.2 cm flush,
    #    centered cleanly below the front Autopilot camera notch at Y=-0.55 so they never float or collide!)
    bpy.context.view_layer.update()
    dg = bpy.context.evaluated_depsgraph_get()
    scene = bpy.context.scene
    climate_lines = []
    for x0 in (-0.26, 0.0, +0.26):
        wave = []
        last_norm = Vector((0.0, -0.45, 0.89)).normalized()
        for i in range(18):
            t = i / 17.0
            y = -1.10 + 0.50 * t
            x = x0 + 0.042 * math.sin(t * 2.5 * math.pi)
            ok, loc, norm, _, _, _ = scene.ray_cast(dg, Vector((x, y, 2.5)), Vector((0.0, 0.0, -1.0)))
            if ok and norm.z > 0.2:
                pt = loc + norm.normalized() * 0.012
                last_norm = norm.normalized()
            else:
                pt = Vector((x, y, 1.02 + 0.24 * t))
            wave.append((pt.x, pt.y, pt.z))
        climate_lines.append(wave)
        tip = Vector(wave[-1])
        prev = Vector(wave[-2])
        fwd = (tip - prev).normalized()
        side_v = fwd.cross(last_norm).normalized()
        climate_lines.append([
            tuple(tip - fwd * 0.056 + side_v * 0.038),
            tuple(tip),
            tuple(tip - fwd * 0.056 - side_v * 0.038),
        ])
    o_clim = _build_polyline_strip("Overlay_ClimateWaves", climate_lines, col_solid, mat_white, strip_offset=(0.0, 0.0, -0.0020))
    o_clim["orig_mats"] = ["Overlay_White"]
    groups["climate"].append(o_clim)

    # 2. Sentry Mode eye flush & dead-centered in the panoramic glass roof bay (midpoint between first divider
    #    Y=-0.22 and second divider Y=+0.49 -> Y=+0.14), oriented tangent to the roof glass normal!
    sy = +0.140
    ok_s, hit_loc, hit_norm, _, _, _ = scene.ray_cast(dg, Vector((0.0, sy, 2.5)), Vector((0.0, 0.0, -1.0)))
    if ok_s and hit_norm.z > 0.5:
        s_center = hit_loc.copy()
        s_norm = hit_norm.normalized()
    else:
        s_center = Vector((0.0, sy, 1.438))
        s_norm = Vector((0.0, -0.07, 0.997)).normalized()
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

    o_so = roof_ring("Overlay_SentryOuter", 0.115, 0.008, mat_white, True)
    o_sp = roof_ring("Overlay_SentryPupil", 0.062, 0.011, mat_black, True)
    o_sp["orig_mats"] = ["Overlay_Black"]
    o_sg = roof_ring("Overlay_SentryGlint", 0.020, 0.014, mat_white, False)
    o_so["orig_mats"] = ["Overlay_White"]
    o_sg["orig_mats"] = ["Overlay_White"]
    groups["sentry"].extend([o_so, o_sp, o_sg])

    # 3. Headlights Flash Rays (emanating cleanly from the actual Model 3 upper LED headlight lenses!)
    beams = []
    for side in (+1.0, -1.0):
        for (x_off, y0, z0, sx_spread) in [
            (0.55, -2.24, 0.70, -0.05),
            (0.66, -2.19, 0.73, 0.00),
            (0.77, -2.10, 0.77, +0.06),
        ]:
            p0 = (side * x_off, y0, z0)
            p1 = (side * (x_off + sx_spread), y0 - 0.58, z0 - 0.05)
            beams.append([p0, p1])
    o_hl = _build_polyline_strip("Overlay_HeadlightBeams", beams, col_hl, mat_white, strip_offset=(0.0, 0.0, -0.0025))
    o_hl["orig_mats"] = ["Overlay_White"]
    groups["headlights"].append(o_hl)

    # 4. Compact Charging Lightning Bolt hovering cleanly above left-rear ChargePort (+X ~ 0.88, +Y ~ 2.02, Z ~ 1.24)
    u_vec = Vector((0.62, 0.78, 0.0)).normalized()
    v_vec = Vector((0.0, 0.0, 1.0))
    bolt_2d = [
        (0.020, 0.105),
        (-0.050, -0.008),
        (0.004, -0.008),
        (-0.020, -0.105),
        (0.050, 0.008),
        (-0.004, 0.008),
    ]
    center = Vector((0.88, 2.04, 1.24))
    bolt_3d = [tuple(center + u_vec * lx + v_vec * lz) for (lx, lz) in bolt_2d]
    o_bolt = _build_polygon("Overlay_ChargingBolt", bolt_3d, col_solid, mat_black, mark_border=True)
    o_bolt["orig_mats"] = ["Overlay_Black"]
    groups["charging_bolt"].append(o_bolt)

    return groups


def _build_roof_dividers_on_glass(
    col_roof: bpy.types.Collection,
    mat_white: bpy.types.Material,
) -> bpy.types.Object:
    """Raycast crisp, edge-to-edge 3D ceiling divider lines + trapezoidal front Autopilot camera notch
    directly onto the exact curved `Windows_Top` glass mesh, terminating cleanly into the left/right
    metal A-pillars & roof arches (zero floating gaps, hooks, or jagged interior mesh edges).
    """
    bpy.context.view_layer.update()
    dg = bpy.context.evaluated_depsgraph_get()
    wt = bpy.data.objects["Windows_Top"]
    wt_eval = wt.evaluated_get(dg)
    mw = wt_eval.matrix_world
    mw_inv = mw.inverted()
    mw_rot = mw.to_3x3()

    def hit_wt(x: float, y: float) -> Optional[Tuple[Vector, Vector]]:
        orig = mw_inv @ Vector((x, y, 2.5))
        d_loc = (mw_inv @ Vector((x, y, 1.5))) - orig
        ok, loc_l, norm_l, _ = wt_eval.ray_cast(orig, d_loc.normalized())
        if not ok:
            return None
        loc_w = mw @ loc_l
        norm_w = (mw_rot @ norm_l).normalized()
        if norm_w.z < 0:
            norm_w = -norm_w
        return loc_w, norm_w

    def glass_half_width(y: float) -> float:
        # Binary-search exact +X edge of Windows_Top at given Y
        lo, hi = 0.0, 0.90
        for _ in range(18):
            mid = 0.5 * (lo + hi)
            if hit_wt(mid, y) is not None:
                lo = mid
            else:
                hi = mid
        return lo

    def sample_glass_pt(x: float, y: float, lift: float = 0.0025) -> Optional[Tuple[float, float, float]]:
        res = hit_wt(x, y)
        if res is None:
            return None
        loc, norm = res
        p = loc + norm * lift
        return (p.x, p.y, p.z)

    def sample_curve(xy_pts: Sequence[Tuple[float, float]], lift: float = 0.0025) -> List[Tuple[float, float, float]]:
        out: List[Tuple[float, float, float]] = []
        for x, y in xy_pts:
            p = sample_glass_pt(x, y, lift=lift)
            if p is not None:
                out.append(p)
        return out

    lines: List[List[Tuple[float, float, float]]] = []

    # 1. Front roof divider lower edge (Y = -0.345) + exact trapezoidal front Autopilot camera notch
    #    (Rear edge of 1st divider is already drawn edge-to-edge by Windows_Top's own glass seam at Y = -0.22!)
    y_div1 = -0.345
    hw1 = glass_half_width(y_div1) - 0.002
    nx_top = 0.145   # notch top half-width at divider
    nx_bot = 0.105   # notch bottom half-width (trapezoidal taper!)
    y_notch = -0.515 # notch forward reach down windshield

    # Left segment (passenger A-pillar -> notch left)
    xy_1: List[Tuple[float, float]] = []
    for i in range(14):
        t = i / 13.0
        xy_1.append((-hw1 + (hw1 - nx_top) * t, y_div1))
    # Notch left sloped edge
    for i in range(1, 7):
        t = i / 6.0
        xy_1.append((-nx_top + (nx_top - nx_bot) * t, y_div1 + (y_notch - y_div1) * t))
    # Notch bottom flat edge
    for i in range(1, 9):
        t = i / 8.0
        xy_1.append((-nx_bot + (2.0 * nx_bot) * t, y_notch))
    # Notch right sloped edge
    for i in range(1, 7):
        t = i / 6.0
        xy_1.append((nx_bot + (nx_top - nx_bot) * t, y_notch + (y_div1 - y_notch) * t))
    # Right segment (notch right -> driver A-pillar)
    for i in range(1, 14):
        t = i / 13.0
        xy_1.append((nx_top + (hw1 - nx_top) * t, y_div1))

    c1 = sample_curve(xy_1, lift=0.0025)
    if len(c1) >= 2:
        lines.append(c1)

    # 2. Second (center panoramic) ceiling roof divider: crisp 115mm full-width double bar (Y = +0.49 & +0.605)
    for y_bar in (+0.490, +0.605):
        hw = glass_half_width(y_bar) - 0.002
        xy_bar = [(-hw + (2.0 * hw) * (i / 28.0), y_bar) for i in range(29)]
        cb = sample_curve(xy_bar, lift=0.0025)
        if len(cb) >= 2:
            lines.append(cb)

    obj = _build_polyline_strip(
        "Roof_Dividers_Surface",
        lines,
        col_roof,
        mat_white,
        strip_offset=(0.0, 0.0, -0.0020),
    )
    obj["orig_mats"] = ["Overlay_White"]
    obj["is_clear_glass"] = False
    return obj


# ---------------------------------------------------------------------------
# Main Import & Setup Pipeline
# ---------------------------------------------------------------------------
def build_official_blend() -> None:
    if not GLB_PATH.exists():
        raise FileNotFoundError(f"Missing extracted Tesla GLB: {GLB_PATH}\nRun extract_tesla_model.sh first.")

    meta = json.loads(UNREAL_JSON.read_text(encoding="utf-8"))
    hidden_nodes = set(meta.get("hidden_nodes", []))
    ground_nodes = set(meta.get("ground_nodes", []))

    bpy.ops.wm.read_factory_settings(use_empty=True)
    scene = bpy.context.scene
    scene.unit_settings.system = "METRIC"
    scene.unit_settings.scale_length = 1.0
    scene.unit_settings.length_unit = "MILLIMETERS"

    # 1. Import official Tesla 2017-2023 Model 3 GLB!
    bpy.ops.import_scene.gltf(filepath=str(GLB_PATH))
    root = bpy.data.objects.get("3_High_Root")
    assert root is not None, "Expected 3_High_Root in imported 3_High.glb"

    # Rotate 180 deg around Z so -Y = nose (front), +X = left (driver), +Z = up!
    root.rotation_mode = "XYZ"
    root.rotation_euler = (0.0, 0.0, math.pi)
    bpy.context.view_layer.update()

    # Delete non-geometric VFX / hidden / ground / duplicate variant meshes cleanly
    # Also delete internal brake rotors/calipers (invisible behind 18" Aero covers) & Plate_US if bare quad
    extra_delete = {
        "Floor",
        "Headlights_Projections",
        "Stoplights_Projections",
        "Defrost_Front",
        "Defrost_Rear",
        "Plate_US",
        "Spoiler1",
        "Foglights_Cover",
    }
    to_remove_names = hidden_nodes | ground_nodes | extra_delete
    # Also hide GLOBAL duplicate light meshes (US model already has Lights, Lights_Trunk, Charge_Cap!)
    for obj in list(bpy.data.objects):
        if obj.name in to_remove_names or obj.name.endswith("_GLOBAL") or obj.name.startswith(("Caliper_", "Rotor_")):
            bpy.data.objects.remove(obj, do_unlink=True)

    # 2. Import official US NACS Charging Cable GLB and attach to Tesla's ChargePort pivot!
    cable_objs: List[bpy.types.Object] = []
    if US_CABLE_GLB.exists():
        before = set(bpy.data.objects)
        bpy.ops.import_scene.gltf(filepath=str(US_CABLE_GLB))
        new_objs = [o for o in bpy.data.objects if o not in before]
        cp_node = bpy.data.objects.get("ChargePort")
        cable_root = next((o for o in new_objs if o.parent is None), None)
        if cable_root is not None and cp_node is not None:
            cable_root.parent = cp_node
            cable_root.location = (0.0, 0.0, 0.0)
            cable_root.rotation_mode = "XYZ"
            cable_root.rotation_euler = (0.0, 0.0, 0.0)
        for o in new_objs:
            if o.name == "Charging_Animation_Geo":
                bpy.data.objects.remove(o, do_unlink=True)
                continue
            if o.type == "MESH":
                o["orig_mats"] = ["Cable_Black"] * max(1, len(o.data.materials))
                cable_objs.append(o)

    bpy.context.view_layer.update()

    # 3. Sample all 13 official Tesla glTF animations BEFORE clearing NLA tracks
    poses = _extract_action_poses()
    _clear_nla_and_actions_on_pivots(poses.keys())

    # Apply closed/unfolded pose to measure exact factory grounding and normalize Z_min = 0.000 m!
    for piv_nm, pdict in poses.items():
        _apply_pose_keyframe(piv_nm, pdict["closed"], frame=1)
    bpy.context.view_layer.update()

    # Ground tires to exact Z = 0.0000 m
    deps = bpy.context.evaluated_depsgraph_get()
    wheel_objs = [o for o in bpy.data.objects if o.type == "MESH" and o.name.startswith("Wheel_Pinwheel")]
    min_z = min(
        (o.evaluated_get(deps).matrix_world @ v.co).z
        for o in wheel_objs
        for v in o.data.vertices
    )
    root.location.z -= min_z
    bpy.context.view_layer.update()

    # 4. Preserve original material slot names, then split semantic B-pillar & ceiling divider meshes
    for obj in list(bpy.data.objects):
        if obj.type == "MESH" and obj.get("orig_mats") is None:
            obj["orig_mats"] = [m.name if m else "None" for m in obj.data.materials]

    # 4a. Split gloss-black center B-pillar column out of Windows_Top so it stays solid black & opaque
    #     even when clear glass panels become transparent!
    wt_obj = bpy.data.objects.get("Windows_Top")
    if wt_obj is not None:
        bpillar_obj = _extract_faces_to_new_object(
            wt_obj,
            "Windows_Top_BPillar",
            lambda _f, wc, mn: mn == "GlassTintedSkybox" and wc.y < 0.75,
            rename_slots={"GlassTintedSkybox": "B_Pillar_Glass"},
        )
        if bpillar_obj is not None:
            print(f"Split center B-pillar column -> Windows_Top_BPillar ({len(bpillar_obj.data.polygons)} faces)")

    # 4b. Split ceiling roof dividers (front header + center panoramic bow), front Autopilot camera notch,
    #     and interior rearview mirror out of Interior_Body so they render razor-sharp & black through glass!
    ib_obj = bpy.data.objects.get("Interior_Body")
    if ib_obj is not None:
        roof_struct_obj = _extract_faces_to_new_object(
            ib_obj,
            "Interior_Roof_Structure",
            lambda _f, wc, mn: (
                mn in ("PlasticBlackFade", "MirrorFade")
                or (
                    mn == "Plastic_White_Fade"
                    and wc.z > 1.24
                    and ((-0.58 <= wc.y <= -0.14) or (0.45 <= wc.y <= 0.70))
                )
            ),
            rename_slots={"Plastic_White_Fade": "Roof_Crossbar"},
        )
        if roof_struct_obj is not None:
            print(f"Split ceiling dividers + camera notch -> Interior_Roof_Structure ({len(roof_struct_obj.data.polygons)} faces)")

        # 4b2. Split interior A/B/C pillars and side roof rails out of Interior_Body so the
        #      far (right) side pillars draw cleanly through transparent glass instead of
        #      acting as blank white occluders in front of Body / Windows_Top_BPillar!
        pillars_obj = _extract_faces_to_new_object(
            ib_obj,
            "Interior_Pillars",
            lambda _f, wc, mn: (
                mn in ("Plastic_White", "Plastic_White_Fade")
                or (
                    mn == "Plastic_Black"
                    and 0.10 <= wc.y <= 0.44
                    and wc.z >= 0.65
                    and abs(wc.x) >= 0.55
                )
            ),
        )
        if pillars_obj is not None:
            print(f"Split interior A/B/C pillars + roof rails -> Interior_Pillars ({len(pillars_obj.data.polygons)} faces)")

    # 4c. Split Body's under-glass ceiling dividers + center front Autopilot camera notch (ExteriorFade)
    #     into Body_Roof_Frame — keeping ONLY the two transverse roof dividers and the center camera notch,
    #     excluding the stubby A-pillar / C-pillar side flanges that stop halfway down the glass!
    body_obj = bpy.data.objects.get("Body")
    if body_obj is not None:
        roof_frame_obj = _extract_faces_to_new_object(
            body_obj,
            "Body_Roof_Frame",
            lambda _f, wc, mn: mn == "ExteriorFade" and (
                (-0.37 <= wc.y <= -0.17)
                or (-0.58 <= wc.y < -0.37 and abs(wc.x) < 0.25)
                or (0.47 <= wc.y <= 0.65)
            ),
        )
        if roof_frame_obj is not None:
            print(f"Split ceiling dividers + camera notch -> Body_Roof_Frame ({len(roof_frame_obj.data.polygons)} faces)")

    bpy.context.view_layer.update()

    # 4d. Classify every mesh into semantic Freestyle collections
    col_fs = get_or_create_collection("Freestyle_Groups")
    col_ext = get_or_create_collection("FS_Exterior", col_fs)
    col_creases = get_or_create_collection("FS_Body_Creases", col_fs)
    col_wheels = get_or_create_collection("FS_Wheels", col_fs)
    col_lights = get_or_create_collection("FS_Lights", col_fs)
    col_interior = get_or_create_collection("FS_Interior", col_fs)
    col_tg_roof = get_or_create_collection("FS_ThroughGlass_Roof", col_fs)
    col_roof_surface = get_or_create_collection("FS_Roof_Dividers_Surface", col_fs)
    col_tg_cabin = get_or_create_collection("FS_ThroughGlass_Cabin", col_fs)
    col_tg_farbody = get_or_create_collection("FS_ThroughGlass_FarBody", col_fs)
    col_tg_door_rf = get_or_create_collection("FS_ThroughGlass_DoorRF", col_fs)
    col_tg_door_rr = get_or_create_collection("FS_ThroughGlass_DoorRR", col_fs)
    col_cable = get_or_create_collection("FS_Cable", col_fs)
    col_ov_solid = get_or_create_collection("FS_Overlays_Solid", col_fs)
    col_ov_hl = get_or_create_collection("FS_Overlays_Headlights", col_fs)
    col_cams = get_or_create_collection("Cameras")

    exterior_body_names = {
        "Body", "Hood", "Trunk", "Trunk_Bracket1", "Trunk_Bracket2",
        "Door_LF", "Door_LR", "Door_RF", "Door_RR",
        "Door_LF_Mirror", "Door_RF_Mirror",
        "Charge_Cap", "Charge_Cap_Right", "Chargeport_1",
        "Windows_Top_BPillar",
    }
    clear_glass_names = {
        "Windows_Top", "Window_LF", "Window_LR", "Window_RF", "Window_RR",
    }
    exterior_glass_names = clear_glass_names | {"Lights_Glass", "Lights_Trunk_Glass"}
    light_detail_names = {"Lights", "Lights_Trunk"}
    interior_clean_names = {
        "Dashboard", "Dashboard_Decor", "Screen_Front", "Steering_Wheel_Standard",
        "Seat_Top_LF_Color", "Seat_Top_RF_Color", "Seat_R_Color",
        "Doorcard_LF", "Doorcard_LR", "Doorcard_RF", "Doorcard_RR",
        "Interior_Frunk", "Trunk_Card",
    }
    through_glass_cabin_names = {
        "Dashboard", "Dashboard_Decor", "Screen_Front", "Steering_Wheel_Standard",
        "Seat_Top_LF_Color", "Seat_Top_RF_Color", "Seat_R_Color",
        "Center_Console",
    }
    through_glass_farbody_names = {
        "Body", "Windows_Top_BPillar", "Interior_Pillars",
    }
    through_glass_door_rf_names = {
        "Door_RF", "Doorcard_RF", "Window_RF",
    }
    through_glass_door_rr_names = {
        "Door_RR", "Doorcard_RR", "Window_RR",
    }

    for obj in bpy.data.objects:
        if obj.type != "MESH":
            continue
        if obj.get("orig_mats") is None:
            obj["orig_mats"] = [m.name if m else "None" for m in obj.data.materials]
        obj["is_clear_glass"] = obj.name in clear_glass_names

        if obj in cable_objs:
            link_unique(obj, col_cable)
        elif obj.name.startswith("Wheel_Pinwheel"):
            link_unique(obj, col_ext)
            link_unique(obj, col_wheels)
        elif obj.name in exterior_body_names:
            link_unique(obj, col_ext)
            link_unique(obj, col_creases)
        elif obj.name in exterior_glass_names:
            link_unique(obj, col_ext)
            # Tag outer glass perimeter neatly without interior crease noise
        elif obj.name in light_detail_names:
            link_unique(obj, col_lights)
        elif obj.name in ("Interior_Roof_Structure", "Body_Roof_Frame"):
            link_unique(obj, col_tg_roof)
        elif obj.name in interior_clean_names:
            link_unique(obj, col_interior)

        if obj.name in through_glass_cabin_names:
            link_unique(obj, col_tg_cabin)
        if obj.name in through_glass_farbody_names:
            link_unique(obj, col_tg_farbody)
        if obj.name in through_glass_door_rf_names:
            link_unique(obj, col_tg_door_rf)
        if obj.name in through_glass_door_rr_names:
            link_unique(obj, col_tg_door_rr)

    # 5. Build clean toggleable status overlays (climate, sentry, headlights, charging bolt)
    #    plus edge-to-edge surface-conformed ceiling roof dividers & front camera notch on Windows_Top!
    mat_white = make_flat_material("EInk_White", (1.0, 1.0, 1.0, 1.0))
    mat_black = make_flat_material("EInk_Black", (0.0, 0.0, 0.0, 1.0))
    _build_roof_dividers_on_glass(col_roof_surface, mat_white)
    overlay_groups = _build_status_overlays(col_ov_solid, col_ov_hl, mat_white, mat_black)

    # 6. Bake ALL 16 Calm Car States onto timeline frames 1..16 using Tesla's exact factory Actions!
    scene.frame_start = 1
    scene.frame_end = len(CALM_CAR_STATES)

    for frame_idx, st in enumerate(CALM_CAR_STATES, start=1):
        scene.frame_set(frame_idx)

        # Doors
        _apply_pose_keyframe("Door_LF_Spatial", poses["Door_LF_Spatial"]["open" if st.door_fl else "closed"], frame_idx)
        _apply_pose_keyframe("Door_LR_Spatial", poses["Door_LR_Spatial"]["open" if st.door_rl else "closed"], frame_idx)
        _apply_pose_keyframe("Door_RF_Spatial", poses["Door_RF_Spatial"]["open" if st.door_fr else "closed"], frame_idx)
        _apply_pose_keyframe("Door_RR_Spatial", poses["Door_RR_Spatial"]["open" if st.door_rr else "closed"], frame_idx)

        # Mirrors (Tesla's exact factory fold animation: open = folded, closed = unfolded!)
        fold_lf = st.locked and not st.door_fl
        fold_rf = st.locked and not st.door_fr
        _apply_pose_keyframe("Door_LF_Mirror_Spatial", poses["Door_LF_Mirror_Spatial"]["open" if fold_lf else "closed"], frame_idx)
        _apply_pose_keyframe("Door_RF_Mirror_Spatial", poses["Door_RF_Mirror_Spatial"]["open" if fold_rf else "closed"], frame_idx)

        # Frameless Windows (closed vs 34% vented!)
        _apply_pose_keyframe("Window_LF_Spatial", poses["Window_LF_Spatial"]["vented" if st.win_fl else "closed"], frame_idx)
        _apply_pose_keyframe("Window_LR_Spatial", poses["Window_LR_Spatial"]["vented" if st.win_rl else "closed"], frame_idx)
        _apply_pose_keyframe("Window_RF_Spatial", poses["Window_RF_Spatial"]["closed"], frame_idx)
        _apply_pose_keyframe("Window_RR_Spatial", poses["Window_RR_Spatial"]["closed"], frame_idx)

        # Frunk Hood
        _apply_pose_keyframe("Hood_Spatial", poses["Hood_Spatial"]["open" if st.frunk else "closed"], frame_idx)

        # Trunk + Dual Gooseneck Brackets
        trunk_key = "open" if st.trunk else "closed"
        for tnode in ("Trunk_Spatial", "Trunk_Bracket_Main_Spatial", "Trunk_Bracket2_Spatial"):
            if tnode in poses:
                _apply_pose_keyframe(tnode, poses[tnode][trunk_key], frame_idx)

        # Charge Port Flap
        cp_open = st.charge_port or st.charging
        _apply_pose_keyframe("Charge_Cap_Spatial", poses["Charge_Cap_Spatial"]["open" if cp_open else "closed"], frame_idx)

        # Cable & Status Overlays visibility
        _set_vis_keyframe(cable_objs + overlay_groups["charging_bolt"], st.charging, frame_idx)
        _set_vis_keyframe(overlay_groups["climate"], st.climate, frame_idx)
        _set_vis_keyframe(overlay_groups["sentry"], st.sentry, frame_idx)
        _set_vis_keyframe(overlay_groups["headlights"], st.headlights, frame_idx)

    # Set CONSTANT interpolation so scrubbing frames 1..16 snaps cleanly between Calm Car states!
    for obj in bpy.data.objects:
        if obj.animation_data and obj.animation_data.action:
            for fc in obj.animation_data.action.fcurves:
                for kp in fc.keyframe_points:
                    kp.interpolation = "CONSTANT"

    # 7. Measure & Print Exact Factory Dimensions (Frame 2 = Unlocked, Frame 1 = Locked)
    def measure_bbox(objs: Iterable[bpy.types.Object]) -> Tuple[Vector, Vector]:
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
                xs.append(w.x); ys.append(w.y); zs.append(w.z)
            eo.to_mesh_clear()
        return Vector((min(xs), min(ys), min(zs))), Vector((max(xs), max(ys), max(zs)))

    scene.frame_set(2)
    bpy.context.view_layer.update()
    ext_all = [o for o in col_ext.objects]
    ext_no_mir = [o for o in ext_all if "Mirror" not in o.name]
    b_min, b_max = measure_bbox(ext_no_mir)
    m_un_min, m_un_max = measure_bbox(ext_all)

    scene.frame_set(1)
    bpy.context.view_layer.update()
    m_fo_min, m_fo_max = measure_bbox(ext_all)

    wlf = bpy.data.objects["Wheel_LF_Spatial"].matrix_world.translation
    wlr = bpy.data.objects["Wheel_LR_Spatial"].matrix_world.translation
    wrf = bpy.data.objects["Wheel_RF_Spatial"].matrix_world.translation

    car_h = b_max.z - b_min.z
    print("\n" + "=" * 78)
    print("OFFICIAL TESLA MODEL 3 (2017-2023 / 3_High.glb) MEASURED FACTORY DIMENSIONS")
    print("=" * 78)
    print(f"  Overall Length                    : {(b_max.y - b_min.y)*1000:8.2f} mm  (Y: {b_min.y:.4f} .. {b_max.y:.4f})")
    print(f"  Overall Width (excl. mirrors)     : {(b_max.x - b_min.x)*1000:8.2f} mm")
    print(f"  Overall Width (mirrors unfolded)  : {(m_un_max.x - m_un_min.x)*1000:8.2f} mm")
    print(f"  Overall Width (mirrors folded)    : {(m_fo_max.x - m_fo_min.x)*1000:8.2f} mm")
    print(f"  Overall Height                    : {car_h*1000:8.2f} mm  (Z: {b_min.z:.4f} .. {b_max.z:.4f})")
    print(f"  Wheelbase (LF -> LR)              : {abs(wlr.y - wlf.y)*1000:8.2f} mm")
    print(f"  Front Overhang                    : {abs(wlf.y - b_min.y)*1000:8.2f} mm")
    print(f"  Rear Overhang                     : {abs(b_max.y - wlr.y)*1000:8.2f} mm")
    print(f"  Wheel Pivot Track (LF <-> RF)     : {abs(wlf.x - wrf.x)*1000:8.2f} mm")
    print(f"  Baked Official Closure Pivots     : {len(poses)} animated nodes across Frames 1..{len(CALM_CAR_STATES)}")
    print("=" * 78 + "\n")

    # 8. Cameras + Default `outline` Freestyle Style
    _build_cameras(col_cams, car_h)
    activate_camera(scene, "Cam_CalmCar_3Q")
    apply_visual_style(scene, style_name="outline", line_scale=RENDER_3Q_SCALE * 0.90)

    # Leave Frame 1 active and save .blend!
    scene.frame_set(1)
    bpy.ops.wm.save_as_mainfile(filepath=str(OUT_BLEND))
    print(f"Saved official Blender Freestyle asset: {OUT_BLEND}")


if __name__ == "__main__":
    build_official_blend()
