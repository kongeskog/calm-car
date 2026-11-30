#!/usr/bin/env python3
"""
2024+ Tesla Model 3 Highland (Tesla mobile app front-left 3/4 view) SVG generator,
calibrated pixel-for-pixel to official Tesla mobile app screenshots (closed & open trunk)
and optimized for pure black-and-white e-ink displays (Mudita Kompakt).

Single source of truth for:
  - assets/model3/model3-highland-master.svg          (layered master SVG with toggleable <g id="...">)
  - assets/model3/variants/*.svg                      (16 standalone per-state SVGs)
  - assets/model3/preview.html                        (interactive preview studio + gallery)
  - app/src/main/java/com/kongeskog/car/CarVisual.kt  (Jetpack Compose Canvas renderer)
"""

import math
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

Vec2 = Tuple[float, float]

# Tight 440x254 viewBox: accommodates the tall real arched Model 3 open trunk (top-right)
# while keeping top-left completely clear for the Home battery/status overlay!
VIEW_W = 440
VIEW_H = 254


# ---------------------------------------------------------------------------
# Smooth Cubic Bezier & Ellipse Helpers
# ---------------------------------------------------------------------------
def smooth(pts: Sequence[Vec2], closed: bool = False, tension: float = 0.45) -> str:
    n = len(pts)
    if n < 2:
        return ""
    if n == 2:
        s = f"M{pts[0][0]:.1f},{pts[0][1]:.1f}L{pts[1][0]:.1f},{pts[1][1]:.1f}"
        return s + ("Z" if closed else "")

    def get(i: int) -> Vec2:
        if closed:
            return pts[i % n]
        if i < 0:
            return (2 * pts[0][0] - pts[1][0], 2 * pts[0][1] - pts[1][1])
        if i >= n:
            return (2 * pts[-1][0] - pts[-2][0], 2 * pts[-1][1] - pts[-2][1])
        return pts[i]

    segs = [f"M{pts[0][0]:.1f},{pts[0][1]:.1f}"]
    count = n if closed else n - 1
    k = tension / 3.0
    for i in range(count):
        p0, p1, p2, p3 = get(i - 1), get(i), get(i + 1), get(i + 2)
        c1x = p1[0] + (p2[0] - p0[0]) * k
        c1y = p1[1] + (p2[1] - p0[1]) * k
        c2x = p2[0] - (p3[0] - p1[0]) * k
        c2y = p2[1] - (p3[1] - p1[1]) * k
        segs.append(f"C{c1x:.1f},{c1y:.1f} {c2x:.1f},{c2y:.1f} {p2[0]:.1f},{p2[1]:.1f}")
    if closed:
        segs.append("Z")
    return "".join(segs)


def poly(pts: Sequence[Vec2], closed: bool = False) -> str:
    if not pts:
        return ""
    segs = [f"M{pts[0][0]:.1f},{pts[0][1]:.1f}"]
    for p in pts[1:]:
        segs.append(f"L{p[0]:.1f},{p[1]:.1f}")
    if closed:
        segs.append("Z")
    return "".join(segs)


def ellipse_pt(cx: float, cy: float, rx: float, ry: float, rot_deg: float, angle_deg: float) -> Vec2:
    r = math.radians(rot_deg)
    a = math.radians(angle_deg)
    cr, sr = math.cos(r), math.sin(r)
    lx, ly = rx * math.cos(a), ry * math.sin(a)
    return (cx + lx * cr - ly * sr, cy + lx * sr + ly * cr)


def ellipse_pts(cx: float, cy: float, rx: float, ry: float, rot_deg: float,
                steps: int = 32, start_deg: float = 0.0, end_deg: float = 360.0) -> List[Vec2]:
    return [
        ellipse_pt(cx, cy, rx, ry, rot_deg, start_deg + (end_deg - start_deg) * (i / steps))
        for i in range(steps + 1)
    ]


# ---------------------------------------------------------------------------
# Rigid-Body Cowl Hinge Lift for Open Frunk (Zero Bending / Warping!)
# ---------------------------------------------------------------------------
def lift_about_hinge(p: Vec2, h0: Vec2, h1: Vec2, lift_y: float = 0.72, pullback_x: float = 0.14) -> Vec2:
    """Rigidly lift a point p upward around cowl hinge line h0->h1.
    Points on the hinge stay pinned; points farther forward lift linearly & rigidly (flat stamped hood!).
    """
    hx, hy = h1[0] - h0[0], h1[1] - h0[1]
    hlen = math.hypot(hx, hy)
    # Unit normal pointing forward-down away from windshield toward nose
    nx, ny = -hy / hlen, hx / hlen
    d = (p[0] - h0[0]) * nx + (p[1] - h0[1]) * ny
    if d <= 0:
        return p
    return (p[0] + pullback_x * d, p[1] - lift_y * d)


# ---------------------------------------------------------------------------
# SVG Drawing primitives
# ---------------------------------------------------------------------------
@dataclass
class DrawOp:
    d: str
    fill: str = "none"
    stroke: str = "none"
    stroke_width: float = 1.8
    dash: str = ""


@dataclass
class Layer:
    id: str
    ops: List[DrawOp] = field(default_factory=list)
    default_visible: bool = True

    def add(self, d: str, fill: str = "none", stroke: str = "#000000", sw: float = 1.8, dash: str = ""):
        self.ops.append(DrawOp(d=d, fill=fill, stroke=stroke, stroke_width=sw, dash=dash))


# ---------------------------------------------------------------------------
# Iconic Model 3 18" Aero Wheel — Clean 5-Blade Turbine Geometry (E-Ink Ready!)
# ---------------------------------------------------------------------------
def add_model3_aero_wheel(
    layer: Layer,
    cx: float,
    cy: float,
    rx: float,
    ry: float,
    rot_deg: float,
    tread_dx: float,
    tread_dy: float,
    sw_scale: float = 1.0,
):
    # Clean dark tire tread depth on inner/front edge (3/4 perspective!)
    barrel_angles = list(range(92, 256, 12))
    outer_arc = [ellipse_pt(cx, cy, rx, ry, rot_deg, a) for a in barrel_angles]
    inner_arc = [ellipse_pt(cx + tread_dx, cy + tread_dy, rx * 0.96, ry * 0.96, rot_deg, a) for a in reversed(barrel_angles)]
    layer.add(poly(outer_arc + inner_arc, closed=True), fill="#000000", stroke="#000000", sw=0.9 * sw_scale)

    # Outer tire sidewall ellipse (crisp bold black ring, clean white interior so it never muddies on e-ink)
    tire_outer = ellipse_pts(cx, cy, rx, ry, rot_deg, steps=32)[:-1]
    layer.add(smooth(tire_outer, closed=True, tension=0.4), fill="#FFFFFF", stroke="#000000", sw=2.5 * sw_scale)

    # Inner rim ring (18" Aero cover proportion ~76% of tire diameter)
    rim_rx, rim_ry = rx * 0.76, ry * 0.76
    rim_cx, rim_cy = cx + 0.8 * sw_scale, cy
    rim_pts = ellipse_pts(rim_cx, rim_cy, rim_rx, rim_ry, rot_deg, steps=28)[:-1]
    layer.add(smooth(rim_pts, closed=True, tension=0.4), fill="#FFFFFF", stroke="#000000", sw=1.35 * sw_scale)

    # 5 clean asymmetric turbine aero blades matching the real Model 3 18" Aero wheel
    for i in range(5):
        a = i * 72.0 - 18.0
        p0 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.27, rim_ry * 0.27, rot_deg, a - 5)
        p1 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.93, rim_ry * 0.93, rot_deg, a - 17)
        p2 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.93, rim_ry * 0.93, rot_deg, a + 15)
        p3 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.56, rim_ry * 0.56, rot_deg, a + 19)
        p4 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.27, rim_ry * 0.27, rot_deg, a + 12)
        layer.add(poly([p0, p1, p2, p3, p4], closed=True), fill="#000000", stroke="none", sw=0.0)

    # Clean center lug cap
    hub_pts = ellipse_pts(rim_cx, rim_cy, rim_rx * 0.23, rim_ry * 0.23, rot_deg, steps=16)[:-1]
    layer.add(smooth(hub_pts, closed=True, tension=0.4), fill="#FFFFFF", stroke="#000000", sw=1.3 * sw_scale)


# ---------------------------------------------------------------------------
# Tesla Model 3 Master Geometry — Pixel-Calibrated to Official Tesla App Views
# ---------------------------------------------------------------------------
def build_model3_layers() -> List[Layer]:
    # Coordinates calibrated pixel-for-pixel to ref_grid_closed.png & ref_grid_trunk.png.
    # Global DY = -1.5 centers the full open-trunk-to-front-tire span cleanly inside 440x254.
    DY = -1.5

    def pt(x: float, y: float) -> Vec2:
        return (x, y + DY)

    def pts(seq: Sequence[Vec2]) -> List[Vec2]:
        return [(x, y + DY) for (x, y) in seq]

    layers: List[Layer] = []

    def new_layer(lid: str, default_visible: bool = True) -> Layer:
        lyr = Layer(id=lid, default_visible=default_visible)
        layers.append(lyr)
        return lyr

    # -----------------------------------------------------------------------
    # 1. FAR-SIDE OPEN DOORS & OPEN TRUNK ARCH (rendered behind main body/roof)
    # -----------------------------------------------------------------------
    # Front-right (passenger) door swung open ~74 deg on far side (true 3D pinhole projection
    # anchored at right cowl hinge (121, 130)). Shows painted exterior skin, sleek raked
    # frameless passenger glass, flush handle, and compact swung-out right mirror.
    g_fr_open = new_layer("door_fr_open", False)
    fr_glass_top = pts([(92.5, 71.5), (102.0, 72.5), (110.5, 79.5), (116.5, 92.5), (119.5, 109.5), (121.0, 127.0)])
    fr_glass_d = (
        f"M{121.0:.1f},{127.0+DY:.1f}L{77.5:.1f},{98.5+DY:.1f}L{92.5:.1f},{71.5+DY:.1f}"
        + smooth(fr_glass_top, closed=False, tension=0.35)[len(f"M{92.5:.1f},{71.5+DY:.1f}"):]
        + "Z"
    )
    fr_door_panel = pts([(121.0, 127.0), (77.5, 98.5), (76.8, 148.5), (120.0, 174.0)])
    # Crisp frameless passenger window glass + tiny dark front mirror-sail gusset
    g_fr_open.add(fr_glass_d, fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_fr_open.add(poly(pts([(121.0, 127.0), (114.0, 122.4), (119.5, 112.5)]), closed=True),
                  fill="#000000", stroke="#000000", sw=0.35)
    # Painted exterior passenger door skin + crisp beltline molding + flush exterior handle
    g_fr_open.add(poly(fr_door_panel, closed=True), fill="#FFFFFF", stroke="#000000", sw=1.9)
    g_fr_open.add(poly(pts([(77.5, 98.5), (121.0, 127.0)])), stroke="#000000", sw=2.1)
    g_fr_open.add(poly(pts([(82.0, 108.5), (89.5, 113.5), (89.3, 115.8), (81.8, 110.8)]), closed=True),
                  fill="#000000", stroke="#000000", sw=0.35)
    # Subtle lower fender sculpting line on open passenger door
    g_fr_open.add(smooth(pts([(80.5, 136.0), (96.0, 144.5)]), closed=False, tension=0.3), stroke="#000000", sw=0.9)
    # Compact passenger side mirror mounted cleanly near the front cowl hinge (clear of handle!)
    g_fr_open.add(poly(pts([(118.5, 125.0), (111.5, 124.2), (111.2, 121.8), (118.2, 122.6)]), closed=True),
                  fill="#000000", stroke="#000000", sw=0.4)
    fr_mir_cap = pts([(117.5, 124.0), (107.0, 123.5), (105.0, 119.5), (107.0, 116.0), (115.5, 116.5), (118.5, 120.0)])
    g_fr_open.add(smooth(fr_mir_cap, closed=True, tension=0.36), fill="#FFFFFF", stroke="#000000", sw=1.5)

    # Rear-right door swung open ~74 deg on far side (true 3D pinhole projection anchored at
    # right B-pillar (198, 71.5)): stays cleanly at roof crown height (never sticking above roof!)
    # and exposes a crisp painted upper door band + flush handle + curved fastback frameless glass!
    g_rr_open = new_layer("door_rr_open", False)
    rr_glass_top = pts([(149.0, 76.5), (164.0, 63.5), (181.5, 62.0), (198.0, 67.6)])
    rr_glass_d = (
        smooth(rr_glass_top, closed=False, tension=0.36)
        + f"L{180.5:.1f},{99.5+DY:.1f}Z"
    )
    rr_door_panel = pts([(180.5, 99.5), (149.0, 76.5), (143.5, 92.5), (147.0, 112.0), (179.0, 122.0)])
    g_rr_open.add(rr_glass_d, fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_rr_open.add(smooth(rr_door_panel, closed=True, tension=0.14), fill="#FFFFFF", stroke="#000000", sw=1.85)
    g_rr_open.add(poly(pts([(149.0, 76.5), (180.5, 99.5)])), stroke="#000000", sw=2.0)
    g_rr_open.add(poly(pts([(149.5, 84.5), (155.5, 88.9), (155.3, 91.0), (149.3, 86.6)]), closed=True),
                  fill="#000000", stroke="#000000", sw=0.35)

    # TRUNK OPEN — CALIBRATED PIXEL-FOR-PIXEL TO OFFICIAL TESLA APP OPEN-TRUNK SCREENSHOT!
    g_trunk_open = new_layer("trunk_open", False)
    trunk_arch = pts([
        # Far-left slim hinge arm emerging cleanly behind rear roof
        (282, 62),
        (286.5, 40),
        (289.5, 25),
        # Smooth upper-left shoulder & broad curved trunk lid arch
        (295, 14),
        (311, 6),
        (329, 3.5),
        (349, 6),
        (368, 13),
        (381, 21),
        # Sleek outer near-side raised rear fascia corner (no zig-zag notch!)
        (373, 32),
        (376, 40),
        (368, 48),
        # Near-right hinge arm curving cleanly down into rear decklid
        (363, 61),
        (359, 79),
        (353, 78),
        # Tall open underside arch cutout (clean white sky visible through trunk opening!)
        (354, 58),
        (348, 46),
        (333, 35.5),
        (314, 32.5),
        (297, 35),
        (290.5, 44),
        (286, 62),
    ])
    g_trunk_open.add(smooth(trunk_arch, closed=True, tension=0.28), fill="#FFFFFF", stroke="#000000", sw=2.05)
    # Crisp ducktail/spoiler crease sweeping across raised trunk upper band
    g_trunk_open.add(smooth(pts([(293, 18), (316, 10), (342, 13), (364, 24), (375, 36)]), closed=False, tension=0.35),
                     stroke="#000000", sw=1.2)
    # Subtle inner trunk deck lip contour above arch cutout
    g_trunk_open.add(smooth(pts([(293, 27), (316, 22), (342, 26), (362, 39)]), closed=False, tension=0.35),
                     stroke="#000000", sw=0.85)
    # Inner trunk-mounted taillight lens accent hugging upper-right fascia corner
    g_trunk_open.add(smooth(pts([(360, 14), (377, 22), (373, 28), (359, 20)]), closed=True, tension=0.2),
                     fill="#000000", stroke="#000000", sw=0.45)

    # -----------------------------------------------------------------------
    # 2. FAR-SIDE (PASSENGER) MIRROR: unfolded (unlocked) vs folded (locked)
    # -----------------------------------------------------------------------
    g_mir_r_unfolded = new_layer("mirror_right_unfolded", False)
    mir_r_out = pts([(135, 121), (129, 118), (129, 110), (134, 107), (138, 111), (137, 120)])
    g_mir_r_unfolded.add(smooth(mir_r_out, closed=True, tension=0.35), fill="#FFFFFF", stroke="#000000", sw=1.65)

    g_mir_r_folded = new_layer("mirror_right_folded", True)
    g_mir_r_folded.add(smooth(pts([(136, 120), (132, 117), (133, 111), (137, 109), (138, 118)]), closed=True, tension=0.35),
                       fill="#FFFFFF", stroke="#000000", sw=1.35)

    # -----------------------------------------------------------------------
    # 3. MAIN BODY SHELL — SUB-PIXEL LOCKED MODEL 3 SILHOUETTE
    # -----------------------------------------------------------------------
    g_body = new_layer("body", True)

    body_sil = pts([
        # Lower front bumper (meets front tire cleanly -> smooth chin -> sleek right bumper cheek)
        (173, 245), (149, 246), (122, 243), (92, 235), (70, 224), (61, 213),
        (59.5, 200), (60, 184), (62.5, 171), (72, 155),
        # Right front fender shoulder sweeping smoothly back to right A-pillar
        (86, 144), (104, 134), (121, 128),
        # Right A-pillar -> flowing Model 3 panoramic glass roof crown -> fastback decklid
        (142, 109), (168, 87), (198, 71.5), (234, 63.5), (274, 62), (314, 67.5), (348, 74.5),
        # Rear spoiler lip -> taillight corner -> rear bumper
        (366, 79.5), (378, 87.5), (384, 96), (385.5, 108), (385.5, 124), (381.5, 140), (375.5, 155),
        # Rear wheel arch lower edge -> crisp elevated rocker sill -> behind front wheel
        (369, 164), (354, 177), (338, 174),
        (286, 197), (240, 218), (220, 228),
        # Front wheel lower contour
        (205, 248), (185, 248), (175, 241),
    ])
    g_body.add(smooth(body_sil, closed=True, tension=0.36), fill="#FFFFFF", stroke="#000000", sw=2.2)

    # -----------------------------------------------------------------------
    # 4. AUTHENTIC MODEL 3 FRONT FASCIA — LOWER GRILLE, FOG POCKET & HEADLIGHTS
    # -----------------------------------------------------------------------
    # Slim recessed lower chin intake grille (pixel-locked to ref_grid_closed.png)
    lower_intake = pts([
        (65, 214), (86, 224), (114, 232), (141, 235.5),
        (139, 239.5), (112, 237.5), (84, 229.5), (64, 219),
    ])
    g_body.add(smooth(lower_intake, closed=True, tension=0.28), fill="#000000", stroke="#000000", sw=0.7)

    # Signature Model 3 front-left horizontal fog-light / side air-curtain pocket
    g_body.add(smooth(pts([(134, 227.5), (150, 228.5), (165, 227.5)]), closed=False, tension=0.3), stroke="#000000", sw=1.4)
    g_body.add(smooth(pts([(138, 231.5), (152, 231.5), (163, 230.5)]), closed=False, tension=0.3), stroke="#000000", sw=0.95)
    g_body.add(smooth(pts([(165, 227.5), (163, 234.5), (160, 240.5)]), closed=False, tension=0.25), stroke="#000000", sw=1.15)
    g_body.add(smooth(pts([(122, 241), (144, 242), (160, 240.5)]), closed=False, tension=0.35), stroke="#000000", sw=1.0)

    # Near (Left) sculpted Model 3 headlight with smoked inner projector + crisp white DRL eyebrow
    hl_left = pts([
        (130, 204), (142, 208), (158, 207), (169, 201), (179, 187), (178, 184), (164, 188), (146, 196),
    ])
    g_body.add(smooth(hl_left, closed=True, tension=0.24), fill="#FFFFFF", stroke="#000000", sw=1.8)
    # Compact smoked upper-outer projector pocket (gives authentic Model 3 headlight depth on e-ink!)
    g_body.add(smooth(pts([(155, 196), (173, 187.5), (169, 195), (156, 199.5)]), closed=True, tension=0.25),
               fill="#000000", stroke="#000000", sw=0.4)
    g_body.add(smooth(pts([(134, 202), (151, 198), (167, 193), (176, 186)]), closed=False, tension=0.28), stroke="#000000", sw=1.15)
    g_body.add(smooth(pts([(137, 205), (152, 205), (166, 199), (173, 192)]), closed=False, tension=0.28), stroke="#000000", sw=0.9)

    # Far (Right) sculpted Model 3 headlight sitting flush on right fender curve
    hl_right = pts([
        (69, 182), (63.5, 178), (62, 170), (66, 160), (74.5, 152), (79.5, 150.5), (75.5, 161), (72, 172), (72, 180),
    ])
    g_body.add(smooth(hl_right, closed=True, tension=0.28), fill="#FFFFFF", stroke="#000000", sw=1.55)
    g_body.add(smooth(pts([(65.5, 177), (65.5, 168), (70.5, 159), (76.5, 153.5)]), closed=False, tension=0.3), stroke="#000000", sw=1.05)

    # -----------------------------------------------------------------------
    # 5. BODY SCULPTING, SIDE REPEATER, TAILLIGHT, WHEEL ARCHES & AERO WHEELS
    # -----------------------------------------------------------------------
    g_body.add(smooth(pts([(174, 183), (200, 170), (226, 159)]), closed=False, tension=0.4), stroke="#000000", sw=1.0)
    # Authentic Model 3 front-fender side repeater camera badge
    g_body.add(poly(pts([(219, 181), (227, 176), (225, 181), (221, 184)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    # Crisp lower rocker side-skirt sculpting crease
    g_body.add(smooth(pts([(227, 215), (285, 188), (335, 165)]), closed=False, tension=0.4), stroke="#000000", sw=1.15)
    # Subtle rear quarter shoulder line flowing into taillight
    g_body.add(smooth(pts([(348, 113), (366, 105), (377, 101)]), closed=False, tension=0.4), stroke="#000000", sw=1.0)

    # Rear-left wrap-around Model 3 taillight
    tl_outer = pts([(383, 94), (376, 98), (378, 104), (385, 107), (386, 100)])
    g_body.add(smooth(tl_outer, closed=True, tension=0.22), fill="#FFFFFF", stroke="#000000", sw=1.5)
    g_body.add(poly(pts([(383, 96), (378, 99), (379, 103), (385, 105)]), closed=False), stroke="#000000", sw=1.1)

    # Front-left wheel arch & dark wheel-well gap (tightly aligned to photo ellipse!)
    fl_arch = ellipse_pts(196.8, 219.5 + DY, 24.4, 31.8, 11.0, steps=24, start_deg=174, end_deg=356)
    g_body.add(smooth(fl_arch, closed=False, tension=0.38), stroke="#000000", sw=1.7)
    fl_well = (
        ellipse_pts(196.8, 218.5 + DY, 23.4, 30.8, 11.0, steps=16, start_deg=190, end_deg=354)
        + list(reversed(ellipse_pts(197.2, 221.5 + DY, 20.0, 27.6, 11.0, steps=16, start_deg=190, end_deg=354)))
    )
    g_body.add(poly(fl_well, closed=True), fill="#000000", stroke="none", sw=0.0)

    # Rear-left wheel arch & dark wheel-well gap (tightly aligned inside rear fender!)
    rl_arch = ellipse_pts(357.5, 152.0 + DY, 19.2, 27.8, 10.5, steps=22, start_deg=174, end_deg=356)
    g_body.add(smooth(rl_arch, closed=False, tension=0.38), stroke="#000000", sw=1.6)
    rl_well = (
        ellipse_pts(357.5, 151.0 + DY, 18.4, 26.8, 10.5, steps=14, start_deg=192, end_deg=354)
        + list(reversed(ellipse_pts(358.0, 153.5 + DY, 15.6, 24.0, 10.5, steps=14, start_deg=192, end_deg=354)))
    )
    g_body.add(poly(rl_well, closed=True), fill="#000000", stroke="none", sw=0.0)

    # Iconic 18" Aero Wheels (pixel-locked to ref_grid_closed.png!)
    add_model3_aero_wheel(g_body, cx=197.2, cy=221.5 + DY, rx=20.2, ry=27.8, rot_deg=11.0, tread_dx=-8.2, tread_dy=-1.2, sw_scale=1.0)
    add_model3_aero_wheel(g_body, cx=358.0, cy=153.5 + DY, rx=16.0, ry=24.2, rot_deg=10.5, tread_dx=-6.8, tread_dy=-1.0, sw_scale=0.88)

    # -----------------------------------------------------------------------
    # 6. GREENHOUSE — UNBROKEN PAINTED WHITE ROOF RAIL & SLEEK ALMOND WINDOWS
    # -----------------------------------------------------------------------
    g_glass = new_layer("greenhouse", True)

    canopy_outline = pts([
        (121, 130),  # right cowl corner
        (142, 109),  # right A-pillar mid
        (168, 87),   # right windshield upper
        (198, 71.5), # right header corner
        (234, 63.5), # roof crown front
        (274, 62),   # roof crown mid
        (314, 67.5), # rear glass upper slope
        (346, 74),   # rear glass upper-back
        (356, 78.5), # rear glass trailing corner (meets trunk seam!)
        (340, 77),   # left edge of rear glass (preserves sleek unbroken white roof rail!)
        (306, 76.5), # left edge of panoramic roof over rear door
        (280, 84.5), # left edge of panoramic roof over B-pillar
        (255, 99),   # left edge over front door
        (234, 123),  # left A-pillar inner glass edge
        (212, 159),  # left cowl corner
        (176, 154),  # cowl center
        (144, 144),  # cowl right
    ])
    g_glass.add(smooth(canopy_outline, closed=True, tension=0.35), fill="#FFFFFF", stroke="#000000", sw=1.7)

    # Sleek lightweight windshield header bar (parallel to cowl & pixel-calibrated to zoom_windshield_ref.png!)
    g_glass.add(smooth(pts([(179.0, 80.5), (202.0, 88.0), (227.5, 95.4), (253.0, 101.3)]), closed=False, tension=0.35),
                stroke="#000000", sw=1.45)
    g_glass.add(smooth(pts([(175.5, 83.2), (199.5, 91.0), (225.5, 98.5), (250.2, 104.5)]), closed=False, tension=0.35),
                stroke="#000000", sw=0.95)
    # Lightweight outlined rearview mirror / forward camera housing tucked seamlessly under header bar
    g_glass.add(smooth(pts([(198.5, 90.8), (209.0, 94.0), (207.6, 98.4), (197.4, 95.3)]), closed=True, tension=0.22),
                fill="#FFFFFF", stroke="#000000", sw=1.0)

    # Authentic B-pillar panoramic glass roof cross-seam (parallel to windshield header, meets B-pillar top!)
    g_glass.add(smooth(pts([(236.0, 63.5), (266.0, 70.5), (292.0, 80.3)]), closed=False, tension=0.38), stroke="#000000", sw=1.05)

    # Minimal clean interior hints inside windshield (dashboard + sleek angled steering wheel top arc)
    g_glass.add(smooth(pts([(130, 133), (168, 147), (209, 156)]), closed=False, tension=0.38), stroke="#000000", sw=0.95)
    g_glass.add(smooth(pts([(183, 151), (189, 143.5), (200, 144.5), (204, 153)]), closed=False, tension=0.45), stroke="#000000", sw=1.0)

    # Sleek exact-calibrated Model 3 almond side window arch
    side_window_arch = pts([
        (231, 156), (247, 129), (268, 105), (292, 90), (318, 81.5), (342, 81), (354, 84),
        (352, 92), (342, 104), (320, 118), (292, 133), (260, 147),
    ])
    g_glass.add(smooth(side_window_arch, closed=True, tension=0.32), fill="#FFFFFF", stroke="#000000", sw=1.8)

    # Fixed C-pillar rear quarter vent glass divider — flows cleanly into rear door shutline at (342, 104)!
    g_glass.add(smooth(pts([(336, 81.5), (340, 93), (342, 104)]), closed=False, tension=0.25), stroke="#000000", sw=1.15)

    # Fixed B-pillar matte-black structural divider
    bpillar = pts([(293, 90), (298, 88), (301, 128), (296, 131)])
    g_glass.add(poly(bpillar, closed=True), fill="#000000", stroke="#000000", sw=0.5)

    # -----------------------------------------------------------------------
    # 7. FRUNK / CLAMSHELL HOOD — CLOSED vs NATURAL 35-DEG RIGID OPEN HOOD!
    # -----------------------------------------------------------------------
    HOOD_H0 = (121.0, 130.0)
    HOOD_H1 = (212.0, 159.0)
    hood_raw = [
        HOOD_H0,       # right cowl corner (pinned!)
        (98.0, 140.0), # right hood side edge
        (81.0, 153.0), # curves cleanly inside far headlight
        (74.0, 174.0), # front-right hood curve
        (77.0, 187.0), # front-right U corner
        (94.0, 196.0), # smooth U-shaped front shutline
        (118.0, 200.0),# center-left U-shutline
        (132.0, 196.0),# passes cleanly above near headlight
        (162.0, 180.0),# sweeps up along left fender
        (190.0, 168.0),
        HOOD_H1,       # left cowl corner (pinned!)
    ]
    crease_l_raw = [(116.0, 191.0), (150.0, 172.0), (180.0, 157.0)]
    crease_r_raw = [(86.0, 171.0), (105.0, 152.0), (126.0, 137.0)]
    emblem_top_raw = [(94.0, 185.5), (98.0, 187.0), (102.0, 187.2)]
    emblem_stem_raw = [(98.0, 187.0), (96.5, 192.5)]

    g_frunk_closed = new_layer("frunk_closed", True)
    g_frunk_closed.add(smooth(pts(hood_raw), closed=False, tension=0.34), stroke="#000000", sw=1.35)
    g_frunk_closed.add(smooth(pts(crease_l_raw), closed=False, tension=0.4), stroke="#000000", sw=0.95)
    g_frunk_closed.add(smooth(pts(crease_r_raw), closed=False, tension=0.4), stroke="#000000", sw=0.95)
    g_frunk_closed.add(smooth(pts(emblem_top_raw), closed=False, tension=0.4), stroke="#000000", sw=1.2)
    g_frunk_closed.add(poly(pts(emblem_stem_raw)), stroke="#000000", sw=1.1)

    # FRUNK OPEN: crisp architectural recessed frunk tub + rigid ~35-deg open aluminum hood!
    g_frunk_open = new_layer("frunk_open", False)
    frunk_bay_raw = hood_raw + [(176.0, 153.0), (144.0, 143.0)]
    g_frunk_open.add(smooth(pts(frunk_bay_raw), closed=True, tension=0.33), fill="#FFFFFF", stroke="#000000", sw=1.6)
    # Clean inner fender weatherstrip rim
    frunk_rim = pts([
        (122, 135), (100, 144), (84, 157), (79, 176), (84, 187),
        (100, 194), (120, 196), (134, 191), (164, 176), (202, 160), (172, 154), (142, 144),
    ])
    g_frunk_open.add(smooth(frunk_rim, closed=True, tension=0.32), fill="#FFFFFF", stroke="#000000", sw=1.2)
    # Sleek tapered interior depth shadow seamlessly meeting the recessed cargo tub wall
    frunk_shadow = pts([
        (122, 136), (100, 145), (85, 158), (82, 172), (94, 169), (102, 157), (118, 149), (136, 144),
    ])
    g_frunk_open.add(smooth(frunk_shadow, closed=True, tension=0.3), fill="#000000", stroke="none", sw=0.0)
    # Clean white inner cargo tub basin + floor contour + center latch striker
    frunk_tub = pts([
        (124, 149), (106, 156), (95, 168), (97, 180), (116, 186),
        (138, 181), (166, 169), (186, 161), (158, 155),
    ])
    g_frunk_open.add(smooth(frunk_tub, closed=True, tension=0.32), fill="#FFFFFF", stroke="#000000", sw=1.15)
    g_frunk_open.add(smooth(pts([(104, 176), (122, 180), (148, 172)]), closed=False, tension=0.35), stroke="#000000", sw=0.85)
    g_frunk_open.add(poly(pts([(98, 191), (105, 193), (104, 195), (97, 193)]), closed=True), fill="#000000", stroke="#000000", sw=0.4)

    # Rigid ~35-deg hinge lift: shows sleek top surface of hood + lifted T emblem + crisp open bay below!
    def lift(p: Vec2) -> Vec2:
        return lift_about_hinge(p, HOOD_H0, HOOD_H1, lift_y=0.60, pullback_x=0.11)

    hood_open_raw = [lift(p) for p in hood_raw]
    hood_open_full = hood_open_raw + [(176.0, 150.0), (144.0, 140.0)]
    cl_open = [lift(p) for p in crease_l_raw]
    cr_open = [lift(p) for p in crease_r_raw]
    em_top_open = [lift(p) for p in emblem_top_raw]
    em_stem_open = [lift(p) for p in emblem_stem_raw]

    # Dual straight hydraulic lift struts connecting fender bay walls straight up to underside of open hood
    s_l_top = lift((162.0, 180.0))
    s_r_top = lift((98.0, 140.0))
    g_frunk_open.add(poly(pts([(177.0, 170.0), (s_l_top[0] + 5, s_l_top[1] + 2)])), stroke="#000000", sw=1.65)
    g_frunk_open.add(poly(pts([(105.0, 145.0), (s_r_top[0] + 3, s_r_top[1] + 2)])), stroke="#000000", sw=1.4)

    # Crisp thin underside bevel lip along raised front U-edge
    lip_pts = hood_open_raw[3:8]
    lip_under = [(p[0], p[1] + 2.8) for p in reversed(lip_pts)]
    g_frunk_open.add(poly(pts(lip_pts + lip_under), closed=True), fill="#000000", stroke="#000000", sw=0.5)

    # Rigid white open hood skin + twin creases + lifted Tesla "T" emblem!
    g_frunk_open.add(smooth(pts(hood_open_full), closed=True, tension=0.33), fill="#FFFFFF", stroke="#000000", sw=2.0)
    g_frunk_open.add(smooth(pts(cl_open), closed=False, tension=0.4), stroke="#000000", sw=0.95)
    g_frunk_open.add(smooth(pts(cr_open), closed=False, tension=0.4), stroke="#000000", sw=0.95)
    g_frunk_open.add(smooth(pts(em_top_open), closed=False, tension=0.4), stroke="#000000", sw=1.15)
    g_frunk_open.add(poly(pts(em_stem_open)), stroke="#000000", sw=1.05)

    # -----------------------------------------------------------------------
    # 8. TRUNK CLOSED SEAM (single crisp shutline — zero duplicate deck lines!)
    # -----------------------------------------------------------------------
    g_trunk_closed = new_layer("trunk_closed", True)
    g_trunk_closed.add(smooth(pts([(355, 78), (370, 84), (382, 94)]), closed=False, tension=0.35), stroke="#000000", sw=1.15)

    # -----------------------------------------------------------------------
    # 9. NEAR-SIDE REAR DOOR (dr) — EXACT SEAM & HANDLE, TRUE-PERSPECTIVE OPEN
    # -----------------------------------------------------------------------
    g_rl_closed = new_layer("door_rl_closed", True)
    g_rl_closed.add(smooth(pts([(342, 104), (348, 123), (341, 150), (336, 174)]), closed=False, tension=0.32), stroke="#000000", sw=1.3)
    g_rl_closed.add(poly(pts([(335, 121), (345, 115), (346, 117.5), (336, 123.5)]), closed=True), fill="#000000", stroke="#000000", sw=0.4)

    g_win_rl_closed = new_layer("win_rl_closed", True)

    # Realistic ~28% vented window gap along top of rear side window
    g_win_rl_open = new_layer("win_rl_open", False)
    rl_win_gap = pts([
        (298, 89), (318, 81.5), (336, 81.5), (338, 93), (318, 94), (299, 101),
    ])
    g_win_rl_open.add(smooth(rl_win_gap, closed=True, tension=0.2), fill="#000000", stroke="#000000", sw=1.0)
    g_win_rl_open.add(smooth(pts([(299, 101), (318, 94), (338, 93)]), closed=False, tension=0.3), stroke="#000000", sw=2.0)

    # Rear-left door OPEN — true 3D ~68 deg hinge swing (full length, curved rear-arch dogleg, clears charge port!)
    g_rl_open = new_layer("door_rl_open", False)
    rl_cavity = pts([
        (298, 89), (324, 81.5), (336, 81.5), (340, 104), (342, 104), (348, 123), (341, 150), (336, 174), (294, 191), (299, 159), (296, 131),
    ])
    g_rl_open.add(smooth(rl_cavity, closed=True, tension=0.2), fill="#000000", stroke="#000000", sw=1.35)
    # Clean rear headrest positioned cleanly inside visible cavity when vented (no clipped sliver when closed!)
    g_rl_open.add(smooth(pts([(315, 96), (328, 97), (329, 113), (314, 114)]), closed=True, tension=0.35), stroke="#FFFFFF", sw=1.05)

    # Frameless rear window with authentic subtle tumblehome tilt & smooth fastback roof arc
    rl_top_c = pts([(305.5, 92.5), (336.5, 98.5), (362.0, 110.0)])
    rl_glass_c_d = (
        f"M{297.5:.1f},{131.0+DY:.1f}L{305.5:.1f},{92.5+DY:.1f}"
        + smooth(rl_top_c, closed=False, tension=0.34)[len(f"M{305.5:.1f},{92.5+DY:.1f}"):]
        + f"L{368.0:.1f},{131.0+DY:.1f}Z"
    )
    rl_top_v = pts([(303.0, 105.0), (335.0, 110.5), (362.0, 120.5)])
    rl_glass_v_d = (
        f"M{297.5:.1f},{131.0+DY:.1f}L{303.0:.1f},{105.0+DY:.1f}"
        + smooth(rl_top_v, closed=False, tension=0.34)[len(f"M{303.0:.1f},{105.0+DY:.1f}"):]
        + f"L{368.0:.1f},{131.0+DY:.1f}Z"
    )
    rl_open_panel = pts([
        (296.0, 131.0), (368.0, 131.0), (373.5, 153.5), (361.5, 177.0), (349.5, 196.5), (294.0, 191.0), (299.0, 159.0),
    ])

    g_rl_open_win_c = new_layer("door_rl_open_win_closed", False)
    g_rl_open_win_c.add(rl_glass_c_d, fill="#FFFFFF", stroke="#000000", sw=1.75)

    g_rl_open_win_o = new_layer("door_rl_open_win_open", False)
    g_rl_open_win_o.add(rl_glass_v_d, fill="#FFFFFF", stroke="#000000", sw=1.75)

    g_rl_open_skin = new_layer("door_rl_open_skin", False)
    # Crisp smoothed 3D trailing door-jamb edge thickness along rear dogleg contour
    rl_thick_pts = pts([
        (368.0, 131.0), (371.3, 130.0), (377.0, 152.5), (365.0, 176.0),
        (353.0, 195.5), (349.5, 196.5), (361.5, 177.0), (373.5, 153.5),
    ])
    g_rl_open_skin.add(smooth(rl_thick_pts, closed=True, tension=0.10), fill="#000000", stroke="#000000", sw=0.45)
    g_rl_open_skin.add(smooth(rl_open_panel, closed=True, tension=0.10), fill="#FFFFFF", stroke="#000000", sw=2.0)
    # Sleek black beltline weatherstrip + lower rocker crease + flush exterior door handle
    g_rl_open_skin.add(poly(pts([(296.0, 131.0), (368.0, 131.0)])), stroke="#000000", sw=2.1)
    g_rl_open_skin.add(smooth(pts([(300.0, 181.5), (324.0, 183.5), (347.0, 186.0)]), closed=False, tension=0.3), stroke="#000000", sw=1.0)
    g_rl_open_skin.add(poly(pts([(347.5, 141.5), (360.5, 142.0), (360.5, 144.5), (347.5, 144.0)]), closed=True), fill="#000000", stroke="#000000", sw=0.4)

    # -----------------------------------------------------------------------
    # 10. NEAR-SIDE FRONT DOOR (df) — EXACT SEAMS, MIRRORS & TRUE-PERSPECTIVE OPEN
    # -----------------------------------------------------------------------
    mir_sail_tri = pts([(231, 156), (243, 138), (245, 151)])

    g_fl_closed = new_layer("door_fl_closed", True)
    g_fl_closed.add(smooth(pts([(229, 158), (233, 187), (226, 222)]), closed=False, tension=0.35), stroke="#000000", sw=1.3)
    g_fl_closed.add(smooth(pts([(296, 131), (299, 159), (294, 191)]), closed=False, tension=0.35), stroke="#000000", sw=1.3)
    g_fl_closed.add(poly(pts([(281, 147), (292, 141), (293, 143.5), (282, 149.5)]), closed=True), fill="#000000", stroke="#000000", sw=0.4)

    g_win_fl_closed = new_layer("win_fl_closed", True)
    g_win_fl_closed.add(poly(mir_sail_tri, closed=True), fill="#000000", stroke="#000000", sw=0.4)

    # Realistic ~28% vented window gap along top of front side window
    g_win_fl_open = new_layer("win_fl_open", False)
    fl_win_gap = pts([
        (241, 141), (255, 119), (273, 101), (293, 90), (294, 104), (276, 113), (258, 129), (245, 146),
    ])
    g_win_fl_open.add(smooth(fl_win_gap, closed=True, tension=0.2), fill="#000000", stroke="#000000", sw=1.0)
    g_win_fl_open.add(smooth(pts([(245, 146), (258, 129), (276, 113), (294, 104)]), closed=False, tension=0.3), stroke="#000000", sw=2.0)
    g_win_fl_open.add(poly(mir_sail_tri, closed=True), fill="#000000", stroke="#000000", sw=0.4)

    # Left Mirror — UNLOCKED (exact photo contour) vs LOCKED (sleek horizontal fold!)
    g_mir_l_unfolded = new_layer("mirror_left_unfolded", False)
    g_mir_l_unfolded.add(poly(pts([(234, 155), (250, 152), (250, 156), (234, 158)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    mir_l_cap = pts([
        (245, 153), (250, 143), (260, 143), (268, 149), (267, 154), (255, 155), (245, 155),
    ])
    g_mir_l_unfolded.add(smooth(mir_l_cap, closed=True, tension=0.35), fill="#FFFFFF", stroke="#000000", sw=1.75)
    g_mir_l_unfolded.add(smooth(pts([(247, 154), (258, 154), (266, 152)]), closed=False, tension=0.35), stroke="#000000", sw=0.9)

    g_mir_l_folded = new_layer("mirror_left_folded", True)
    mir_l_fold_cap = pts([
        (234, 154), (239, 145), (250, 141), (255, 144), (252, 150), (241, 154),
    ])
    g_mir_l_folded.add(smooth(mir_l_fold_cap, closed=True, tension=0.35), fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_mir_l_folded.add(smooth(pts([(237, 152), (246, 149), (253, 145)]), closed=False, tension=0.35), stroke="#000000", sw=0.95)

    # Front-left door OPEN — true 3D ~68 deg hinge swing (full ~103px length, clears closed rear handle, authentic tumblehome glass!)
    g_fl_open = new_layer("door_fl_open", False)
    fl_cavity = pts([
        (229, 158), (247, 129), (268, 105), (293, 90), (296, 131), (294, 191), (226, 222), (233, 187),
    ])
    g_fl_open.add(smooth(fl_cavity, closed=True, tension=0.2), fill="#000000", stroke="#000000", sw=1.4)
    # Clean minimalist white interior hints inside open cabin: driver headrest + bucket seat shoulder + steering wheel rim
    g_fl_open.add(smooth(pts([(266, 108), (281, 108), (283, 127), (265, 128)]), closed=True, tension=0.36), stroke="#FFFFFF", sw=1.1)
    g_fl_open.add(smooth(pts([(258, 138), (266, 131), (282, 130), (289, 135)]), closed=False, tension=0.35), stroke="#FFFFFF", sw=1.0)
    g_fl_open.add(smooth(pts([(239, 153), (245, 143), (255, 146), (254, 156)]), closed=False, tension=0.45), stroke="#FFFFFF", sw=1.15)

    # Smooth raked frameless front glass with authentic subtle outward tumblehome lean (clears rear door handle cleanly!)
    fl_top_c = pts([(231.5, 158.0), (265.0, 138.0), (298.5, 127.0), (336.0, 126.5)])
    fl_glass_c_d = smooth(fl_top_c, closed=False, tension=0.32) + f"L{331.0:.1f},{169.0+DY:.1f}Z"
    fl_top_v = pts([(241.0, 159.0), (271.5, 147.0), (301.5, 139.0), (334.5, 139.0)])
    fl_glass_v_d = smooth(fl_top_v, closed=False, tension=0.32) + f"L{331.0:.1f},{169.0+DY:.1f}Z"
    fl_open_panel = pts([
        (229.0, 158.0), (331.0, 169.0), (326.5, 235.0), (226.0, 222.0), (233.0, 187.0),
    ])

    g_fl_open_win_c = new_layer("door_fl_open_win_closed", False)
    g_fl_open_win_c.add(fl_glass_c_d, fill="#FFFFFF", stroke="#000000", sw=1.75)

    g_fl_open_win_o = new_layer("door_fl_open_win_open", False)
    g_fl_open_win_o.add(fl_glass_v_d, fill="#FFFFFF", stroke="#000000", sw=1.75)

    g_fl_open_skin = new_layer("door_fl_open_skin", False)
    # Compact mirror sail gusset triangle at front corner of frameless glass
    g_fl_open_skin.add(poly(pts([(231.5, 158.0), (244.5, 148.5), (247.5, 159.5)]), closed=True), fill="#000000", stroke="#000000", sw=0.4)
    # Crisp 3D trailing door-jamb edge thickness along right latch edge
    g_fl_open_skin.add(poly(pts([(331.0, 169.0), (334.8, 167.5), (330.3, 233.5), (326.5, 235.0)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    g_fl_open_skin.add(smooth(fl_open_panel, closed=True, tension=0.08), fill="#FFFFFF", stroke="#000000", sw=2.0)
    # Sleek black beltline weatherstrip + lower rocker crease + flush exterior door handle
    g_fl_open_skin.add(poly(pts([(229.0, 158.0), (331.0, 169.0)])), stroke="#000000", sw=2.15)
    g_fl_open_skin.add(smooth(pts([(234.0, 211.5), (279.0, 217.5), (320.5, 223.0)]), closed=False, tension=0.3), stroke="#000000", sw=1.05)
    g_fl_open_skin.add(poly(pts([(305.0, 176.5), (320.5, 178.0), (320.5, 180.7), (305.0, 179.2)]), closed=True), fill="#000000", stroke="#000000", sw=0.4)
    # Side mirror swung cleanly outward with open front-left door
    g_fl_open_skin.add(poly(pts([(236.0, 158.5), (248.0, 160.2), (247.0, 163.5), (235.0, 161.8)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    g_fl_open_skin.add(smooth(pts([(239.0, 159.0), (245.5, 151.2), (257.0, 152.8), (260.5, 159.2), (254.0, 164.5), (241.5, 163.5)]), closed=True, tension=0.35),
                       fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_fl_open_skin.add(smooth(pts([(242.5, 161.5), (250.5, 162.2), (258.0, 159.8)]), closed=False, tension=0.35), stroke="#000000", sw=0.85)

    # -----------------------------------------------------------------------
    # 11. LEFT-REAR CHARGE PORT — COMPACT FLAP & CHARGING CABLE
    # -----------------------------------------------------------------------
    g_cp_open = new_layer("charge_port_open", False)
    cp_recess = pts([(384, 95), (376, 98), (378, 106), (385, 108)])
    g_cp_open.add(poly(cp_recess, closed=True), fill="#000000", stroke="#000000", sw=1.1)
    cp_ring = ellipse_pts(380.8, 101.5 + DY, 2.3, 3.3, 8.0, steps=12)[:-1]
    g_cp_open.add(smooth(cp_ring, closed=True, tension=0.4), stroke="#FFFFFF", sw=1.05)
    # Compact charge port flap flipped crisply upward above NACS socket (clears plugged handle!)
    cp_flap = pts([(377, 97.5), (384, 94.5), (394, 88), (388, 95.5)])
    cp_flap_edge = pts([(394, 88), (388, 95.5), (388, 97.8), (394, 90.3)])
    g_cp_open.add(poly(cp_flap_edge, closed=True), fill="#000000", stroke="#000000", sw=0.45)
    g_cp_open.add(poly(cp_flap, closed=True), fill="#FFFFFF", stroke="#000000", sw=1.55)

    # CHARGING / PLUGGED IN
    g_charging = new_layer("charging_cable", False)
    plug = pts([(381, 99.5), (397, 104.5), (395, 111.5), (379, 106.5)])
    g_charging.add(poly(plug, closed=True), fill="#000000", stroke="#000000", sw=0.95)
    g_charging.add(poly(pts([(384, 102.5), (394, 106.5)])), stroke="#FFFFFF", sw=1.05)
    cable = pts([(396, 108.5), (409, 130), (410, 160), (397, 186)])
    g_charging.add(smooth(cable, closed=False, tension=0.45), stroke="#000000", sw=2.35)
    bx, by = pt(399, 74)
    bolt = f"M{bx+2.4:.1f},{by-10:.1f}L{bx-5.0:.1f},{by+1.2:.1f}H{bx+0.2:.1f}L{bx-2.0:.1f},{by+10:.1f}L{bx+5.2:.1f},{by-1.2:.1f}H{bx+0.1:.1f}Z"
    g_charging.add(bolt, fill="#000000", stroke="#000000", sw=0.4)

    # -----------------------------------------------------------------------
    # 12. CLIMATE AIRFLOW (graceful monochrome waves across windshield, clear of Sentry eye!)
    # -----------------------------------------------------------------------
    g_climate = new_layer("climate_on", False)
    for (x0, y0) in [(146, 136), (171, 142), (196, 146)]:
        wpts = pts([(x0, y0), (x0 + 9, y0 - 11), (x0 + 11, y0 - 22), (x0 + 19, y0 - 32)])
        g_climate.add(smooth(wpts, closed=False, tension=0.5), stroke="#000000", sw=1.6)
        tx, ty = wpts[-1]
        g_climate.add(f"M{tx-5:.1f},{ty+1:.1f}L{tx+1:.1f},{ty-1:.1f}L{tx-1:.1f},{ty+5:.1f}", stroke="#000000", sw=1.4)

    # -----------------------------------------------------------------------
    # 13. SENTRY MODE INDICATOR (centered cleanly in panoramic roof glass, clear of header bar & climate!)
    # -----------------------------------------------------------------------
    g_sentry = new_layer("sentry_on", False)
    sx, sy = pt(234.0, 80.0)
    g_sentry.add(f"M{sx-7.5:.1f},{sy:.1f}A7.5,7.5 0 1,0 {sx+7.5:.1f},{sy:.1f}A7.5,7.5 0 1,0 {sx-7.5:.1f},{sy:.1f}Z",
                 fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_sentry.add(f"M{sx-4.0:.1f},{sy:.1f}A4.0,4.0 0 1,0 {sx+4.0:.1f},{sy:.1f}A4.0,4.0 0 1,0 {sx-4.0:.1f},{sy:.1f}Z",
                 fill="#000000", stroke="none", sw=0.0)
    g_sentry.add(f"M{sx-1.4:.1f},{sy:.1f}A1.4,1.4 0 1,0 {sx+1.4:.1f},{sy:.1f}A1.4,1.4 0 1,0 {sx-1.4:.1f},{sy:.1f}Z",
                 fill="#FFFFFF", stroke="none", sw=0.0)

    # -----------------------------------------------------------------------
    # 14. HEADLIGHTS ON / FLASH (parallel 3D forward-axis beams from both lenses!)
    # -----------------------------------------------------------------------
    g_lights = new_layer("headlights_on", False)
    # Car forward axis vector in 3/4 view is approx (-42, +22) — both headlights shine cleanly along it!
    beam_pairs = [
        # Near (left) headlight beams fanning gently around forward axis
        ((126, 205), (78, 227)),
        ((139, 209), (94, 237)),
        ((152, 209), (108, 243)),
        # Far (right) headlight beams along the exact same forward axis into open white space
        ((61, 160), (20, 176)),
        ((58, 171), (16, 191)),
        ((60, 181), (22, 203)),
    ]
    for p0, p1 in beam_pairs:
        g_lights.add(poly(pts([p0, p1])), stroke="#FFFFFF", sw=2.6)
    for p0, p1 in beam_pairs:
        g_lights.add(poly(pts([p0, p1])), stroke="#000000", sw=1.55, dash="5,4")

    return layers


# ---------------------------------------------------------------------------
# State Resolution -> Active Layer Visibility
# ---------------------------------------------------------------------------
@dataclass
class CarVisualState:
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


def visible_layer_ids(st: CarVisualState) -> set:
    vis = {"body", "greenhouse"}

    if st.door_fr:
        vis.add("door_fr_open")
    if st.door_rr:
        vis.add("door_rr_open")

    if not st.door_fr:
        vis.add("mirror_right_folded" if st.locked else "mirror_right_unfolded")

    vis.add("frunk_open" if st.frunk else "frunk_closed")
    vis.add("trunk_open" if st.trunk else "trunk_closed")

    if st.door_rl:
        vis.add("door_rl_open")
        vis.add("door_rl_open_win_open" if st.win_rl else "door_rl_open_win_closed")
        vis.add("door_rl_open_skin")
    else:
        vis.add("door_rl_closed")
        vis.add("win_rl_open" if st.win_rl else "win_rl_closed")

    if st.door_fl:
        vis.add("door_fl_open")
        vis.add("door_fl_open_win_open" if st.win_fl else "door_fl_open_win_closed")
        vis.add("door_fl_open_skin")
    else:
        vis.add("door_fl_closed")
        vis.add("win_fl_open" if st.win_fl else "win_fl_closed")
        vis.add("mirror_left_folded" if st.locked else "mirror_left_unfolded")

    if st.charge_port or st.charging:
        vis.add("charge_port_open")
    if st.charging:
        vis.add("charging_cable")

    if st.climate:
        vis.add("climate_on")
    if st.sentry:
        vis.add("sentry_on")
    if st.headlights:
        vis.add("headlights_on")

    return vis


def render_svg(layers: List[Layer], active_ids: Optional[set] = None,
               include_hidden: bool = False, bg: bool = True) -> str:
    lines = [
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {VIEW_W} {VIEW_H}" '
        f'width="{VIEW_W}" height="{VIEW_H}" stroke-linecap="round" stroke-linejoin="round">'
    ]
    if bg:
        lines.append(f'  <rect width="{VIEW_W}" height="{VIEW_H}" fill="#FFFFFF"/>')

    for lyr in layers:
        is_vis = (lyr.id in active_ids) if active_ids is not None else lyr.default_visible
        if not is_vis and not include_hidden:
            continue
        disp = "" if is_vis else ' style="display:none"'
        lines.append(f'  <g id="{lyr.id}"{disp}>')
        for op in lyr.ops:
            attrs = [f'd="{op.d}"', f'fill="{op.fill}"']
            if op.stroke != "none":
                attrs.append(f'stroke="{op.stroke}"')
                attrs.append(f'stroke-width="{op.stroke_width:g}"')
                if op.dash:
                    attrs.append(f'stroke-dasharray="{op.dash}"')
            lines.append(f'    <path {" ".join(attrs)}/>')
        lines.append("  </g>")
    lines.append("</svg>")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# Export Suite: Master SVG, 16 Standalone Variant SVGs, Interactive HTML, Kotlin
# ---------------------------------------------------------------------------
STANDALONE_VARIANTS: List[Tuple[str, str, CarVisualState]] = [
    ("01-locked", "Locked (mirrors folded)", CarVisualState(locked=True)),
    ("02-unlocked", "Unlocked (mirrors unfolded)", CarVisualState(locked=False)),
    ("03-door-front-left", "Front-left (driver) door open", CarVisualState(locked=False, door_fl=True)),
    ("04-door-rear-left", "Rear-left door open", CarVisualState(locked=False, door_rl=True)),
    ("05-door-front-right", "Front-right (passenger) door open", CarVisualState(locked=False, door_fr=True)),
    ("06-door-rear-right", "Rear-right door open", CarVisualState(locked=False, door_rr=True)),
    ("07-doors-all-open", "All four doors open", CarVisualState(locked=False, door_fl=True, door_rl=True, door_fr=True, door_rr=True)),
    ("08-windows-vented", "Windows vented / open", CarVisualState(locked=False, win_fl=True, win_rl=True)),
    ("09-frunk-open", "Frunk open", CarVisualState(locked=False, frunk=True)),
    ("10-trunk-open", "Trunk open", CarVisualState(locked=False, trunk=True)),
    ("11-charge-port-open", "Charge port open", CarVisualState(locked=True, charge_port=True)),
    ("12-charging", "Charging (cable plugged in)", CarVisualState(locked=True, charge_port=True, charging=True)),
    ("13-climate-on", "Climate active", CarVisualState(locked=True, climate=True)),
    ("14-sentry-on", "Sentry mode active", CarVisualState(locked=True, sentry=True)),
    ("15-headlights-on", "Headlights on / flash", CarVisualState(locked=False, headlights=True)),
    ("16-all-open", "All open showcase", CarVisualState(locked=False, door_fl=True, door_rl=True, door_fr=True, door_rr=True, win_fl=True, frunk=True, trunk=True, charge_port=True)),
]


def export_all_svgs_and_preview(layers: List[Layer], out_dir: Path, pages_dir: Optional[Path] = None):
    variants_dir = out_dir / "variants"
    variants_dir.mkdir(parents=True, exist_ok=True)

    master_svg = render_svg(layers, active_ids=visible_layer_ids(CarVisualState(locked=True)), include_hidden=True, bg=True)
    (out_dir / "model3-highland-master.svg").write_text(master_svg, encoding="utf-8")

    for slug, _title, st in STANDALONE_VARIANTS:
        svg_text = render_svg(layers, active_ids=visible_layer_ids(st), include_hidden=False, bg=True)
        (variants_dir / f"{slug}.svg").write_text(svg_text, encoding="utf-8")

    inline_master = render_svg(layers, active_ids=visible_layer_ids(CarVisualState(locked=True)), include_hidden=True, bg=True)
    inline_master_id = inline_master.replace("<svg ", '<svg id="car-svg" ', 1)

    cards_html = []
    for slug, title, st in STANDALONE_VARIANTS:
        mini_svg = render_svg(layers, active_ids=visible_layer_ids(st), include_hidden=False, bg=True)
        cards_html.append(f"""
        <div class="card">
          <div class="card-head">
            <span class="card-title">{title}</span>
            <button type="button" class="dl" onclick="downloadCard(this, '{slug}.svg')">SVG</button>
          </div>
          <div class="card-art">{mini_svg}</div>
        </div>""")

    def build_html(favicon: str = "") -> str:
        fav_tag = f'\n<link rel="icon" href="{favicon}" type="image/svg+xml"/>' if favicon else ""
        return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>{fav_tag}
<title>Calm Car — Tesla Model 3 E-Ink SVG Studio</title>
<style>
  :root {{ --ink: #000; --paper: #fff; }}
  * {{ box-sizing: border-box; }}
  body {{
    margin: 0; padding: 24px; background: var(--paper); color: var(--ink);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  }}
  h1 {{ margin: 0 0 6px; font-size: 24px; }}
  p.sub {{ margin: 0 0 20px; font-size: 14px; }}
  p.sub a {{ color: var(--ink); font-weight: 600; }}
  .studio {{
    display: grid; grid-template-columns: minmax(320px, 520px) 1fr; gap: 24px;
    align-items: start; margin-bottom: 36px;
  }}
  @media (max-width: 860px) {{ .studio {{ grid-template-columns: 1fr; }} }}
  .stage-box {{
    border: 2px solid var(--ink); border-radius: 10px; padding: 16px;
    display: flex; flex-direction: column; align-items: center; gap: 12px;
  }}
  .stage-box.kompakt #car-svg {{ width: 320px; height: auto; border: 1px dashed var(--ink); }}
  .stage-box:not(.kompakt) #car-svg {{ width: 100%; height: auto; }}
  .controls {{
    border: 2px solid var(--ink); border-radius: 10px; padding: 16px;
    display: flex; flex-direction: column; gap: 14px;
  }}
  .group-title {{ font-size: 12px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.06em; margin-bottom: 6px; }}
  .toggles {{ display: flex; flex-wrap: wrap; gap: 8px; }}
  button.tog {{
    appearance: none; background: var(--paper); color: var(--ink);
    border: 2px solid var(--ink); border-radius: 8px; padding: 8px 12px;
    font-size: 14px; font-weight: 600; cursor: pointer;
  }}
  button.tog.on {{ background: var(--ink); color: var(--paper); }}
  .actions {{ display: flex; flex-wrap: wrap; gap: 8px; padding-top: 8px; border-top: 1px solid var(--ink); }}
  .gallery-title {{ margin: 0 0 14px; font-size: 20px; }}
  .grid {{ display: grid; grid-template-columns: repeat(auto-fill, minmax(290px, 1fr)); gap: 16px; }}
  .card {{ border: 2px solid var(--ink); border-radius: 8px; overflow: hidden; }}
  .card-head {{
    display: flex; justify-content: space-between; align-items: center;
    padding: 8px 12px; border-bottom: 1px solid var(--ink); font-size: 13px; font-weight: 700;
  }}
  .card-art svg {{ display: block; width: 100%; height: auto; }}
  .dl {{
    appearance: none; background: var(--paper); color: var(--ink); text-decoration: none;
    border: 1.5px solid var(--ink); border-radius: 5px; padding: 2px 7px; font-size: 11px;
    font-weight: 600; cursor: pointer;
  }}
  .dl:hover {{ background: var(--ink); color: var(--paper); }}
</style>
</head>
<body>
  <h1>Calm Car — Tesla Model 3 E-Ink Visualization</h1>
  <p class="sub">Pure black &amp; white (#000 / #FFF) layered front-left 3/4 vector calibrated to the Tesla mobile app for Mudita Kompakt (480&times;800 e-ink). <a href="https://github.com/kongeskog/calm-car">GitHub &rarr;</a></p>

  <div class="studio">
    <div id="stage" class="stage-box">
      {inline_master_id}
      <div style="display:flex;gap:8px;flex-wrap:wrap;justify-content:center">
        <button class="tog" id="btn-scale" onclick="toggleScale()">Kompakt 1:1 Width</button>
        <button class="tog" onclick="downloadCurrent()">Download Current Combo SVG</button>
      </div>
    </div>

    <div class="controls">
      <div>
        <div class="group-title">Lock &amp; Mirrors</div>
        <div class="toggles">
          <button class="tog on" data-k="locked">Locked (Mirrors Folded)</button>
        </div>
      </div>
      <div>
        <div class="group-title">Closures</div>
        <div class="toggles">
          <button class="tog" data-k="frunk">Frunk Open</button>
          <button class="tog" data-k="trunk">Trunk Open</button>
          <button class="tog" data-k="charge_port">Charge Port Open</button>
          <button class="tog" data-k="charging">Charging Cable</button>
        </div>
      </div>
      <div>
        <div class="group-title">Doors</div>
        <div class="toggles">
          <button class="tog" data-k="door_fl">Front Left (Driver)</button>
          <button class="tog" data-k="door_rl">Rear Left</button>
          <button class="tog" data-k="door_fr">Front Right</button>
          <button class="tog" data-k="door_rr">Rear Right</button>
        </div>
      </div>
      <div>
        <div class="group-title">Windows</div>
        <div class="toggles">
          <button class="tog" data-k="win_fl">Front Left Window</button>
          <button class="tog" data-k="win_rl">Rear Left Window</button>
        </div>
      </div>
      <div>
        <div class="group-title">Status Overlays</div>
        <div class="toggles">
          <button class="tog" data-k="climate">Climate Airflow</button>
          <button class="tog" data-k="sentry">Sentry Mode</button>
          <button class="tog" data-k="headlights">Headlights / Flash</button>
        </div>
      </div>
      <div class="actions">
        <button class="tog" onclick="applyPreset({{locked:true}})">Reset Locked</button>
        <button class="tog" onclick="applyPreset({{locked:false}})">Unlocked</button>
        <button class="tog" onclick="applyPreset({{locked:false,win_fl:true,win_rl:true}})">Vent Windows</button>
        <button class="tog" onclick="applyPreset({{locked:false,door_fl:true,door_rl:true,door_fr:true,door_rr:true,frunk:true,trunk:true,charge_port:true}})">Open Everything</button>
      </div>
    </div>
  </div>

  <h2 class="gallery-title">Standalone State Variants ({len(STANDALONE_VARIANTS)} SVGs)</h2>
  <div class="grid">
    {''.join(cards_html)}
  </div>

<script>
const state = {{
  locked: true, door_fl: false, door_rl: false, door_fr: false, door_rr: false,
  win_fl: false, win_rl: false, frunk: false, trunk: false,
  charge_port: false, charging: false, climate: false, sentry: false, headlights: false
}};

function computeVisible(s) {{
  const v = new Set(['body', 'greenhouse']);
  if (s.door_fr) v.add('door_fr_open');
  if (s.door_rr) v.add('door_rr_open');
  if (s.trunk) v.add('trunk_open'); else v.add('trunk_closed');
  if (!s.door_fr) v.add(s.locked ? 'mirror_right_folded' : 'mirror_right_unfolded');
  v.add(s.frunk ? 'frunk_open' : 'frunk_closed');
  if (s.door_rl) {{
    v.add('door_rl_open');
    v.add(s.win_rl ? 'door_rl_open_win_open' : 'door_rl_open_win_closed');
    v.add('door_rl_open_skin');
  }} else {{
    v.add('door_rl_closed');
    v.add(s.win_rl ? 'win_rl_open' : 'win_rl_closed');
  }}
  if (s.door_fl) {{
    v.add('door_fl_open');
    v.add(s.win_fl ? 'door_fl_open_win_open' : 'door_fl_open_win_closed');
    v.add('door_fl_open_skin');
  }} else {{
    v.add('door_fl_closed');
    v.add(s.win_fl ? 'win_fl_open' : 'win_fl_closed');
    v.add(s.locked ? 'mirror_left_folded' : 'mirror_left_unfolded');
  }}
  if (s.charge_port || s.charging) v.add('charge_port_open');
  if (s.charging) v.add('charging_cable');
  if (s.climate) v.add('climate_on');
  if (s.sentry) v.add('sentry_on');
  if (s.headlights) v.add('headlights_on');
  return v;
}}

function sync() {{
  const vis = computeVisible(state);
  document.querySelectorAll('#car-svg g[id]').forEach(g => {{
    g.style.display = vis.has(g.id) ? '' : 'none';
  }});
  document.querySelectorAll('button.tog[data-k]').forEach(btn => {{
    const k = btn.dataset.k;
    btn.classList.toggle('on', !!state[k]);
    if (k === 'locked') btn.textContent = state.locked ? 'Locked (Mirrors Folded)' : 'Unlocked (Mirrors Out)';
  }});
}}

document.querySelectorAll('button.tog[data-k]').forEach(btn => {{
  btn.addEventListener('click', () => {{
    const k = btn.dataset.k;
    state[k] = !state[k];
    if (k === 'charging' && state.charging) state.charge_port = true;
    sync();
  }});
}});

function applyPreset(p) {{
  Object.keys(state).forEach(k => state[k] = !!p[k]);
  sync();
}}

function toggleScale() {{
  const el = document.getElementById('stage');
  el.classList.toggle('kompakt');
  document.getElementById('btn-scale').classList.toggle('on', el.classList.contains('kompakt'));
}}

function downloadSvgNode(node, filename) {{
  const blob = new Blob([new XMLSerializer().serializeToString(node)], {{type: 'image/svg+xml'}});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = filename;
  a.click();
}}

function downloadCurrent() {{
  const clone = document.getElementById('car-svg').cloneNode(true);
  clone.removeAttribute('id');
  clone.querySelectorAll('g[id]').forEach(g => {{ if (g.style.display === 'none') g.remove(); }});
  downloadSvgNode(clone, 'model3-custom.svg');
}}

function downloadCard(btn, filename) {{
  const svg = btn.closest('.card').querySelector('.card-art svg');
  if (svg) downloadSvgNode(svg.cloneNode(true), filename);
}}

sync();
</script>
</body>
</html>
"""

    (out_dir / "preview.html").write_text(build_html(), encoding="utf-8")
    if pages_dir is not None:
        pages_dir.mkdir(parents=True, exist_ok=True)
        (pages_dir / "index.html").write_text(build_html(favicon="icon.svg"), encoding="utf-8")
        (pages_dir / ".nojekyll").write_text("", encoding="utf-8")
    print(f"Exported master SVG, {len(STANDALONE_VARIANTS)} variant SVGs, preview.html, and GitHub Pages index.html")


def export_kotlin_compose(layers: List[Layer], out_kt: Path):
    lines = [
        "package com.kongeskog.car",
        "",
        "import androidx.compose.foundation.Canvas",
        "import androidx.compose.foundation.layout.aspectRatio",
        "import androidx.compose.foundation.layout.fillMaxWidth",
        "import androidx.compose.runtime.Composable",
        "import androidx.compose.runtime.remember",
        "import androidx.compose.ui.Modifier",
        "import androidx.compose.ui.graphics.Color",
        "import androidx.compose.ui.graphics.Path",
        "import androidx.compose.ui.graphics.PathEffect",
        "import androidx.compose.ui.graphics.StrokeCap",
        "import androidx.compose.ui.graphics.StrokeJoin",
        "import androidx.compose.ui.graphics.drawscope.Fill",
        "import androidx.compose.ui.graphics.drawscope.Stroke",
        "import androidx.compose.ui.graphics.drawscope.withTransform",
        "import androidx.compose.ui.graphics.vector.PathParser",
        "",
        "/**",
        " * 2024+ Tesla Model 3 Highland front-left 3/4 e-ink visualization.",
        " * Generated by tools/generate_car_svg.py from the exact same geometry as",
        " * assets/model3/model3-highland-master.svg.",
        " *",
        " * Pure black (#000000) and white (#FFFFFF), zero animation, fixed viewport so lines never shift.",
        " */",
        "data class CarVisualSpec(",
        "    val locked: Boolean = true,",
        "    val frontLeftDoorOpen: Boolean = false,",
        "    val rearLeftDoorOpen: Boolean = false,",
        "    val frontRightDoorOpen: Boolean = false,",
        "    val rearRightDoorOpen: Boolean = false,",
        "    val frontLeftWindowOpen: Boolean = false,",
        "    val rearLeftWindowOpen: Boolean = false,",
        "    val frunkOpen: Boolean = false,",
        "    val trunkOpen: Boolean = false,",
        "    val chargePortOpen: Boolean = false,",
        "    val charging: Boolean = false,",
        "    val climateOn: Boolean = false,",
        "    val sentryOn: Boolean = false,",
        "    val headlightsOn: Boolean = false,",
        ")",
        "",
        "fun CarState.toVisualSpec(headlightsOn: Boolean = false): CarVisualSpec = CarVisualSpec(",
        "    locked = locked != false,",
        "    frontLeftDoorOpen = frontLeftDoorOpen,",
        "    rearLeftDoorOpen = rearLeftDoorOpen,",
        "    frontRightDoorOpen = frontRightDoorOpen,",
        "    rearRightDoorOpen = rearRightDoorOpen,",
        "    frontLeftWindowOpen = frontLeftWindowOpen,",
        "    rearLeftWindowOpen = rearLeftWindowOpen,",
        "    frunkOpen = frunkOpen == true,",
        "    trunkOpen = trunkOpen == true,",
        "    chargePortOpen = portOpen == true,",
        "    charging = pluggedIn && portOpen != false,",
        "    climateOn = climateOn == true,",
        "    sentryOn = sentry == true,",
        "    headlightsOn = headlightsOn,",
        ")",
        "",
        "private data class VectorOp(",
        "    val d: String,",
        "    val fill: Color?,",
        "    val stroke: Color?,",
        "    val strokeWidth: Float,",
        "    val dash: FloatArray? = null,",
        ")",
        "",
        "private class CompiledOp(",
        "    val path: Path,",
        "    val fill: Color?,",
        "    val stroke: Color?,",
        "    val strokeWidth: Float,",
        "    val dashEffect: PathEffect?,",
        ")",
        "",
        "private fun compile(ops: List<VectorOp>): List<CompiledOp> = ops.map { op ->",
        "    CompiledOp(",
        "        path = PathParser().parsePathString(op.d).toPath(),",
        "        fill = op.fill,",
        "        stroke = op.stroke,",
        "        strokeWidth = op.strokeWidth,",
        "        dashEffect = op.dash?.let { PathEffect.dashPathEffect(it, 0f) },",
        "    )",
        "}",
        "",
        f"private const val CAR_VIEW_W = {float(VIEW_W)}f",
        f"private const val CAR_VIEW_H = {float(VIEW_H)}f",
        "",
        "internal fun visibleCarLayers(s: CarVisualSpec): List<String> = buildList {",
        '    if (s.frontRightDoorOpen) add("door_fr_open")',
        '    if (s.rearRightDoorOpen) add("door_rr_open")',
        '    if (s.trunkOpen) add("trunk_open")',
        '    if (!s.frontRightDoorOpen) add(if (s.locked) "mirror_right_folded" else "mirror_right_unfolded")',
        '    add("body")',
        '    add("greenhouse")',
        '    add(if (s.frunkOpen) "frunk_open" else "frunk_closed")',
        '    if (!s.trunkOpen) add("trunk_closed")',
        "    if (s.rearLeftDoorOpen) {",
        '        add("door_rl_open")',
        '        add(if (s.rearLeftWindowOpen) "door_rl_open_win_open" else "door_rl_open_win_closed")',
        '        add("door_rl_open_skin")',
        "    } else {",
        '        add("door_rl_closed")',
        '        add(if (s.rearLeftWindowOpen) "win_rl_open" else "win_rl_closed")',
        "    }",
        "    if (s.frontLeftDoorOpen) {",
        '        add("door_fl_open")',
        '        add(if (s.frontLeftWindowOpen) "door_fl_open_win_open" else "door_fl_open_win_closed")',
        '        add("door_fl_open_skin")',
        "    } else {",
        '        add("door_fl_closed")',
        '        add(if (s.frontLeftWindowOpen) "win_fl_open" else "win_fl_closed")',
        '        add(if (s.locked) "mirror_left_folded" else "mirror_left_unfolded")',
        "    }",
        '    if (s.chargePortOpen || s.charging) add("charge_port_open")',
        '    if (s.charging) add("charging_cable")',
        '    if (s.climateOn) add("climate_on")',
        '    if (s.sentryOn) add("sentry_on")',
        '    if (s.headlightsOn) add("headlights_on")',
        "}",
        "",
        "@Composable",
        "fun Model3CarVisual(spec: CarVisualSpec, modifier: Modifier = Modifier) {",
        "    val compiled = remember { MODEL3_LAYERS.mapValues { compile(it.value) } }",
        "    val active = remember(spec) { visibleCarLayers(spec) }",
        "    Canvas(modifier.fillMaxWidth().aspectRatio(CAR_VIEW_W / CAR_VIEW_H)) {",
        "        val scale = minOf(size.width / CAR_VIEW_W, size.height / CAR_VIEW_H)",
        "        val dx = (size.width - CAR_VIEW_W * scale) / 2f",
        "        val dy = (size.height - CAR_VIEW_H * scale) / 2f",
        "        withTransform({",
        "            translate(left = dx, top = dy)",
        "            scale(scaleX = scale, scaleY = scale, pivot = androidx.compose.ui.geometry.Offset.Zero)",
        "        }) {",
        "            for (id in active) {",
        "                val ops = compiled[id] ?: continue",
        "                for (op in ops) {",
        "                    op.fill?.let { drawPath(op.path, color = it, style = Fill) }",
        "                    op.stroke?.let {",
        "                        drawPath(",
        "                            op.path,",
        "                            color = it,",
        "                            style = Stroke(",
        "                                width = op.strokeWidth,",
        "                                cap = StrokeCap.Round,",
        "                                join = StrokeJoin.Round,",
        "                                pathEffect = op.dashEffect,",
        "                            ),",
        "                        )",
        "                    }",
        "                }",
        "            }",
        "        }",
        "    }",
        "}",
        "",
        "private val MODEL3_LAYERS: Map<String, List<VectorOp>> = mapOf(",
    ]

    def kt_color(c: str) -> str:
        if c == "#000000":
            return "Color.Black"
        if c == "#FFFFFF":
            return "Color.White"
        return "null"

    for lyr in layers:
        lines.append(f'    "{lyr.id}" to listOf(')
        for op in lyr.ops:
            dash_arg = ""
            if op.dash:
                vals = ", ".join(f"{float(v):g}f" for v in op.dash.split(","))
                dash_arg = f", floatArrayOf({vals})"
            lines.append(
                f'        VectorOp("{op.d}", {kt_color(op.fill)}, {kt_color(op.stroke)}, {op.stroke_width:g}f{dash_arg}),'
            )
        lines.append("    ),")
    lines.append(")")
    lines.append("")

    out_kt.write_text("\n".join(lines), encoding="utf-8")
    print(f"Wrote Kotlin Compose renderer: {out_kt} ({len(layers)} layers)")


def render_contact_sheet_png(layers: List[Layer], out_png: str):
    import gi
    gi.require_version("GdkPixbuf", "2.0")
    from gi.repository import GdkPixbuf

    variants = [
        ("1. Locked (mirrors folded)", CarVisualState(locked=True)),
        ("2. Unlocked (mirrors out)", CarVisualState(locked=False)),
        ("3. Driver door open", CarVisualState(locked=False, door_fl=True)),
        ("4. Rear-left door open", CarVisualState(locked=False, door_rl=True)),
        ("5. Far doors open (FR+RR)", CarVisualState(locked=False, door_fr=True, door_rr=True)),
        ("6. Windows vented", CarVisualState(locked=False, win_fl=True, win_rl=True)),
        ("7. Frunk open", CarVisualState(locked=False, frunk=True)),
        ("8. Trunk open", CarVisualState(locked=False, trunk=True)),
        ("9. Charge port open", CarVisualState(locked=True, charge_port=True)),
        ("10. Charging (plugged in)", CarVisualState(locked=True, charge_port=True, charging=True)),
        ("11. Climate + Sentry + Lights", CarVisualState(locked=True, climate=True, sentry=True, headlights=True)),
        ("12. All open combo", CarVisualState(locked=False, door_fl=True, door_rl=True, door_fr=True, door_rr=True, win_fl=True, frunk=True, trunk=True, charge_port=True)),
    ]

    cols = 3
    rows = (len(variants) + cols - 1) // cols
    cell_w, cell_h = VIEW_W, VIEW_H + 28
    total_w, total_h = cols * cell_w, rows * cell_h

    sheet = [
        f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {total_w} {total_h}" '
        f'width="{total_w}" height="{total_h}" stroke-linecap="round" stroke-linejoin="round">',
        f'  <rect width="{total_w}" height="{total_h}" fill="#FFFFFF"/>',
    ]
    for idx, (label, st) in enumerate(variants):
        c, r = idx % cols, idx // cols
        tx, ty = c * cell_w, r * cell_h
        vis = visible_layer_ids(st)
        sheet.append(f'  <g transform="translate({tx},{ty})">')
        sheet.append(f'    <rect x="2" y="2" width="{cell_w-4}" height="{cell_h-4}" fill="#FFFFFF" stroke="#000000" stroke-width="1"/>')
        sheet.append(f'    <text x="14" y="21" font-family="sans-serif" font-size="14" font-weight="bold" fill="#000000">{label}</text>')
        sheet.append('    <g transform="translate(0,26)">')
        for lyr in layers:
            if lyr.id not in vis:
                continue
            for op in lyr.ops:
                attrs = [f'd="{op.d}"', f'fill="{op.fill}"']
                if op.stroke != "none":
                    attrs.append(f'stroke="{op.stroke}"')
                    attrs.append(f'stroke-width="{op.stroke_width:g}"')
                    if op.dash:
                        attrs.append(f'stroke-dasharray="{op.dash}"')
                sheet.append(f'      <path {" ".join(attrs)}/>')
        sheet.append("    </g>")
        sheet.append("  </g>")
    sheet.append("</svg>")
    svg_bytes = "\n".join(sheet).encode("utf-8")

    loader = GdkPixbuf.PixbufLoader.new_with_type("svg")
    loader.set_size(total_w, total_h)
    loader.write(svg_bytes)
    loader.close()
    pb = loader.get_pixbuf()
    pb.savev(out_png, "png", [], [])
    print(f"Wrote contact sheet: {out_png} ({pb.get_width()}x{pb.get_height()})")


def main():
    root = Path(__file__).resolve().parent.parent
    layers = build_model3_layers()

    if "--sheet" in sys.argv:
        idx = sys.argv.index("--sheet")
        render_contact_sheet_png(layers, sys.argv[idx + 1])

    if "--export" in sys.argv or len(sys.argv) == 1:
        export_all_svgs_and_preview(layers, root / "assets" / "model3", pages_dir=root / "docs")
        export_kotlin_compose(layers, root / "app" / "src" / "main" / "java" / "com" / "kongeskog" / "car" / "CarVisual.kt")


if __name__ == "__main__":
    main()
