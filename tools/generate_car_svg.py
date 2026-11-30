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
    barrel_angles = list(range(95, 250, 14))
    outer_arc = [ellipse_pt(cx, cy, rx, ry, rot_deg, a) for a in barrel_angles]
    inner_arc = [ellipse_pt(cx + tread_dx, cy + tread_dy, rx * 0.96, ry * 0.96, rot_deg, a) for a in reversed(barrel_angles)]
    layer.add(poly(outer_arc + inner_arc, closed=True), fill="#000000", stroke="#000000", sw=1.0 * sw_scale)

    tire_outer = ellipse_pts(cx, cy, rx, ry, rot_deg, steps=32)[:-1]
    layer.add(smooth(tire_outer, closed=True, tension=0.4), fill="#FFFFFF", stroke="#000000", sw=2.6 * sw_scale)

    rim_rx, rim_ry = rx * 0.74, ry * 0.74
    rim_cx, rim_cy = cx + 1.0 * sw_scale, cy
    rim_pts = ellipse_pts(rim_cx, rim_cy, rim_rx, rim_ry, rot_deg, steps=28)[:-1]
    layer.add(smooth(rim_pts, closed=True, tension=0.4), fill="#FFFFFF", stroke="#000000", sw=1.4 * sw_scale)

    for i in range(5):
        a = i * 72.0 - 22.0
        p0 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.28, rim_ry * 0.28, rot_deg, a - 4)
        p1 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.93, rim_ry * 0.93, rot_deg, a - 16)
        p2 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.93, rim_ry * 0.93, rot_deg, a + 16)
        p3 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.56, rim_ry * 0.56, rot_deg, a + 20)
        p4 = ellipse_pt(rim_cx, rim_cy, rim_rx * 0.28, rim_ry * 0.28, rot_deg, a + 12)
        layer.add(poly([p0, p1, p2, p3, p4], closed=True), fill="#000000", stroke="none", sw=0.0)

    hub_pts = ellipse_pts(rim_cx, rim_cy, rim_rx * 0.24, rim_ry * 0.24, rot_deg, steps=16)[:-1]
    layer.add(smooth(hub_pts, closed=True, tension=0.4), fill="#FFFFFF", stroke="#000000", sw=1.35 * sw_scale)


# ---------------------------------------------------------------------------
# 2024+ Tesla Model 3 Highland Master Geometry
# ---------------------------------------------------------------------------
def build_model3_layers() -> List[Layer]:
    # Base coordinates match tesla_app_grid.png (car spans x=54..398, y=46..244; open trunk rises to y=-8).
    # Shifting DY = +6 places open trunk cleanly at y=4..76 and bottom of front tire at y=250 inside 440x254!
    DY = 6.0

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
    # 1. FAR-SIDE OPEN DOORS & OPEN TRUNK ARCH (behind main car roof/body!)
    # -----------------------------------------------------------------------
    # Front-right (passenger) door swung open on far side behind passenger fender/A-pillar
    g_fr_open = new_layer("door_fr_open", False)
    fr_glass = pts([
        (124, 118), (94, 72), (104, 58), (138, 68), (156, 94), (134, 122),
    ])
    fr_door = pts([
        (124, 118), (96, 102), (90, 134), (120, 140),
    ])
    g_fr_open.add(smooth(fr_glass, closed=True, tension=0.25), fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_fr_open.add(poly(fr_door, closed=True), fill="#FFFFFF", stroke="#000000", sw=1.9)
    g_fr_open.add(poly(pts([(94, 72), (89, 75), (90, 134), (96, 102)]), closed=True), fill="#000000", stroke="#000000", sw=0.8)

    # Rear-right door swung open on far side peeking cleanly above far roof arch
    g_rr_open = new_layer("door_rr_open", False)
    rr_glass = pts([
        (192, 62), (206, 30), (244, 28), (266, 44), (242, 54),
    ])
    g_rr_open.add(smooth(rr_glass, closed=True, tension=0.25), fill="#FFFFFF", stroke="#000000", sw=1.7)
    g_rr_open.add(poly(pts([(206, 30), (200, 34), (188, 64), (194, 62)]), closed=True), fill="#000000", stroke="#000000", sw=0.8)

    # TRUNK OPEN — CALIBRATED DIRECTLY TO OFFICIAL TESLA APP OPEN-TRUNK SCREENSHOT!
    # Iconic Model 3 wide curved U-arch trunk lid rising dramatically above the rear roof,
    # with clean open white daylight visible underneath the arch between its two curved side arms!
    g_trunk_open = new_layer("trunk_open", False)
    # Single clean closed U-arch polygon: goes up the far (left) arm, across the broad raised trunk lid,
    # down the near (right) arm, and curves back UP around the underside arch cutout!
    trunk_arch = pts([
        # Far side arm rising from behind far roof
        (290, 52),
        (298, 22),
        (296, 11),
        # Broad curved upper trunk lid + integrated spoiler & rear fascia top
        (312, -1),
        (344, -3),
        (372, 2),
        (392, 14),
        # Outer edge of rear fascia & near-side ducktail corner
        (385, 22),
        (388, 30),
        (379, 38),
        # Near side arm curving smoothly down to the near rear deck hinge!
        (370, 68),
        (363, 66),
        # Inner arched underside cutout (shows clean white sky through the trunk opening!)
        (364, 44),
        (356, 31),
        (338, 22),
        (314, 20),
        (302, 27),
        (296, 52),
    ])
    g_trunk_open.add(smooth(trunk_arch, closed=True, tension=0.28), fill="#FFFFFF", stroke="#000000", sw=2.1)
    # Crisp ducktail body crease sweeping cleanly across the raised trunk face (exact match to ref!)
    g_trunk_open.add(smooth(pts([(300, 12), (326, 6), (356, 10), (386, 28)]), closed=False, tension=0.35), stroke="#000000", sw=1.3)
    # Crisp inner trunk deck/latch panel lip along underside arch
    g_trunk_open.add(smooth(pts([(301, 20), (326, 15), (354, 21), (376, 35)]), closed=False, tension=0.35), stroke="#000000", sw=0.95)
    # Subtle dark trunk-mounted inner taillight accent visible at upper-right corner of raised lid!
    g_trunk_open.add(poly(pts([(371, 4), (387, 14), (382, 20), (368, 10)]), closed=True), fill="#000000", stroke="#000000", sw=0.6)

    # -----------------------------------------------------------------------
    # 2. FAR-SIDE (PASSENGER) MIRROR: unfolded (unlocked) vs folded (locked)
    # -----------------------------------------------------------------------
    g_mir_r_unfolded = new_layer("mirror_right_unfolded", False)
    mir_r_out = pts([(137, 111), (129, 107), (129, 98), (136, 94), (141, 99), (140, 110)])
    g_mir_r_unfolded.add(smooth(mir_r_out, closed=True, tension=0.35), fill="#FFFFFF", stroke="#000000", sw=1.7)

    g_mir_r_folded = new_layer("mirror_right_folded", True)
    g_mir_r_folded.add(smooth(pts([(137, 108), (134, 102), (139, 97)]), closed=False, tension=0.3), stroke="#000000", sw=1.2)

    # -----------------------------------------------------------------------
    # 3. MAIN BODY SHELL — EXACT TESLA APP MODEL 3 PROPORTIONS
    # -----------------------------------------------------------------------
    g_body = new_layer("body", True)

    body_sil = pts([
        (177, 241), (146, 242), (112, 234), (78, 218), (58, 200),
        (54, 184), (55, 166), (62, 150),
        (80, 134), (104, 121), (124, 114),
        (158, 82), (192, 60), (234, 48), (278, 47), (324, 53), (358, 60),
        (378, 68), (391, 77), (397, 88), (398, 108), (394, 124),
        (388, 136), (376, 164), (356, 162),
        (347, 164), (298, 188), (242, 215), (226, 222),
        (206, 244), (186, 244), (179, 236),
    ])
    g_body.add(smooth(body_sil, closed=True, tension=0.38), fill="#FFFFFF", stroke="#000000", sw=2.2)

    # Crisp rear spoiler / trunk deck top contour right at the tail
    g_body.add(smooth(pts([(362, 62), (379, 69), (391, 79)]), closed=False, tension=0.35), stroke="#000000", sw=1.2)

    # -----------------------------------------------------------------------
    # 4. 2024+ MODEL 3 HIGHLAND FRONT FASCIA — PROPORTIONAL SLIM LOWER GRILLE!
    # -----------------------------------------------------------------------
    # Slim, compact, proportional recessed lower intake slot tucked neatly in the lower chin
    # (NOT a giant wide black bar stretching to the bumper edges!)
    lower_intake = pts([
        (76, 212), (104, 224), (136, 231), (154, 232),
        (152, 228), (132, 226), (104, 219), (78, 208),
    ])
    g_body.add(smooth(lower_intake, closed=True, tension=0.3), fill="#000000", stroke="#000000", sw=0.8)
    # Subtle crisp lower chin splitter contour
    g_body.add(smooth(pts([(112, 234), (144, 238), (168, 237)]), closed=False, tension=0.35), stroke="#000000", sw=1.0)

    # Subtle Highland sculpted horizontal front bumper character crease (NO fog-light pockets!)
    g_body.add(
        smooth(pts([(64, 186), (92, 203), (126, 214), (156, 216), (172, 214)]), closed=False, tension=0.4),
        stroke="#000000", sw=0.95
    )

    # Near (Left) 2024+ HIGHLAND SLIM WING HEADLIGHT
    hl_left = pts([
        (128, 194), (148, 199), (171, 192), (184, 174), (164, 178), (142, 186),
    ])
    g_body.add(smooth(hl_left, closed=True, tension=0.22), fill="#FFFFFF", stroke="#000000", sw=1.8)
    g_body.add(smooth(pts([(134, 193), (150, 195), (170, 188), (180, 178)]), closed=False, tension=0.28), stroke="#000000", sw=1.3)

    # Far (Right) 2024+ HIGHLAND SLIM HEADLIGHT (strictly outside hood seam, zero overlap!)
    hl_right = pts([
        (60, 170), (57, 161), (62, 148), (71, 142), (68, 155),
    ])
    g_body.add(smooth(hl_right, closed=True, tension=0.32), fill="#FFFFFF", stroke="#000000", sw=1.5)
    g_body.add(smooth(pts([(59, 165), (63, 153), (69, 145)]), closed=False, tension=0.32), stroke="#000000", sw=1.0)

    # Crisp minimal Tesla "T" nose emblem
    g_body.add(smooth(pts([(92, 179), (97, 181), (102, 181)]), closed=False, tension=0.4), stroke="#000000", sw=1.3)
    g_body.add(poly(pts([(97, 181), (95, 188)])), stroke="#000000", sw=1.2)

    # -----------------------------------------------------------------------
    # 5. BODY SCULPTING, WHEEL ARCHES, SIDE REPEATER, TAILLIGHT & AERO WHEELS
    # -----------------------------------------------------------------------
    g_body.add(smooth(pts([(174, 173), (204, 160), (232, 149)]), closed=False, tension=0.4), stroke="#000000", sw=0.95)
    g_body.add(poly(pts([(224, 173), (233, 169), (231, 174), (225, 177)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    g_body.add(smooth(pts([(233, 208), (298, 177), (347, 154)]), closed=False, tension=0.4), stroke="#000000", sw=1.2)
    g_body.add(smooth(pts([(358, 102), (376, 94), (390, 88)]), closed=False, tension=0.4), stroke="#000000", sw=1.0)

    # Rear-left Highland C-shaped wrap-around taillight
    tl_outer = pts([(396, 81), (387, 86), (389, 95), (397, 93)])
    g_body.add(smooth(tl_outer, closed=True, tension=0.22), fill="#FFFFFF", stroke="#000000", sw=1.5)
    g_body.add(poly(pts([(395, 84), (389, 87), (390, 93), (396, 91)]), closed=False), stroke="#000000", sw=1.15)

    fl_arch = ellipse_pts(201, 215 + DY, 26, 35, 14.0, steps=24, start_deg=172, end_deg=356)
    g_body.add(smooth(fl_arch, closed=False, tension=0.38), stroke="#000000", sw=1.7)
    fl_well = (
        ellipse_pts(201, 214 + DY, 25, 34, 14.0, steps=16, start_deg=190, end_deg=354)
        + list(reversed(ellipse_pts(202, 217 + DY, 21, 30, 14.0, steps=16, start_deg=190, end_deg=354)))
    )
    g_body.add(poly(fl_well, closed=True), fill="#000000", stroke="none", sw=0.0)

    rl_arch = ellipse_pts(370, 144 + DY, 21, 31, 14.0, steps=22, start_deg=174, end_deg=356)
    g_body.add(smooth(rl_arch, closed=False, tension=0.38), stroke="#000000", sw=1.65)
    rl_well = (
        ellipse_pts(370, 143 + DY, 20, 30, 14.0, steps=14, start_deg=192, end_deg=354)
        + list(reversed(ellipse_pts(371, 146 + DY, 17, 26, 14.0, steps=14, start_deg=192, end_deg=354)))
    )
    g_body.add(poly(rl_well, closed=True), fill="#000000", stroke="none", sw=0.0)

    add_model3_aero_wheel(g_body, cx=202, cy=217 + DY, rx=21.5, ry=30.5, rot_deg=14.0, tread_dx=-9.5, tread_dy=-1.5, sw_scale=1.0)
    add_model3_aero_wheel(g_body, cx=371, cy=146 + DY, rx=17.5, ry=26.5, rot_deg=14.0, tread_dx=-8.0, tread_dy=-1.2, sw_scale=0.9)

    # -----------------------------------------------------------------------
    # 6. GREENHOUSE — CRISP UNBROKEN WHITE BODY ROOF RAIL OVER BOTH DOORS!
    # -----------------------------------------------------------------------
    g_glass = new_layer("greenhouse", True)

    # Panoramic windshield + glass roof canopy: left rail stays cleanly ABOVE the side window arch,
    # preserving a solid, unbroken ~10px white painted Model 3 roof rail from A-pillar over BOTH doors into C-pillar!
    canopy_outline = pts([
        (120, 121),  # right cowl corner
        (152, 87),   # right A-pillar mid
        (188, 63),   # right windshield header
        (232, 51),   # roof crown front
        (280, 50),   # roof crown mid
        (332, 55),   # rear glass upper slope
        (366, 65),   # base of rear glass (meets trunk!)
        (348, 65),   # rear glass left edge (leaves 10px white C-pillar rail below!)
        (312, 65),   # left roof glass rail over rear door (clearly above side_window_arch at y=74!)
        (272, 77),   # left roof glass rail over front door (clearly above side_window_arch at y=88!)
        (242, 108),  # left A-pillar inner glass edge (leaves 10px white A-pillar frame!)
        (218, 149),  # left cowl corner
        (178, 144),  # cowl center
        (140, 134),  # cowl right
    ])
    g_glass.add(smooth(canopy_outline, closed=True, tension=0.35), fill="#FFFFFF", stroke="#000000", sw=1.7)

    # Subtle windshield-to-roof header & rear-roof cross-bar glass seams
    g_glass.add(smooth(pts([(186, 65), (228, 68), (266, 78)]), closed=False, tension=0.4), stroke="#000000", sw=0.95)
    g_glass.add(smooth(pts([(272, 51), (294, 57), (308, 66)]), closed=False, tension=0.4), stroke="#000000", sw=0.9)

    # Minimal clean interior hints inside windshield
    g_glass.add(smooth(pts([(128, 123), (168, 136), (214, 146)]), closed=False, tension=0.38), stroke="#000000", sw=0.85)
    g_glass.add(smooth(pts([(195, 141), (203, 132), (215, 134), (219, 143)]), closed=False, tension=0.45), stroke="#000000", sw=1.05)

    # Iconic Model 3 almond / teardrop side window arch — sits cleanly ~10px BELOW the glass roof canopy
    # so the white painted body roof rail frames BOTH doors seamlessly all the way to the rear quarter!
    side_window_arch = pts([
        (234, 146), (254, 117), (278, 92), (306, 79), (336, 74), (358, 77),
        (362, 83), (355, 95), (332, 111), (298, 126), (258, 140),
    ])
    g_glass.add(smooth(side_window_arch, closed=True, tension=0.34), fill="#FFFFFF", stroke="#000000", sw=1.85)

    # Fixed C-pillar rear quarter vent glass division
    g_glass.add(smooth(pts([(344, 76), (346, 88), (344, 100)]), closed=False, tension=0.3), stroke="#000000", sw=1.2)

    # Fixed B-pillar matte-black structural divider between front & rear side windows
    bpillar = pts([(298, 81), (303, 80), (305, 122), (300, 124)])
    g_glass.add(poly(bpillar, closed=True), fill="#000000", stroke="#000000", sw=0.5)

    # -----------------------------------------------------------------------
    # 7. FRUNK / CLAMSHELL HOOD — CLOSED vs RIGID UN-BENT OPEN HOOD!
    # -----------------------------------------------------------------------
    # Base closed hood contour (in pre-DY coordinates so rigid hinge transform is exact!)
    HOOD_H0 = (118.0, 121.0)
    HOOD_H1 = (218.0, 149.0)
    hood_raw = [
        HOOD_H0,       # right cowl corner (pinned!)
        (94.0, 133.0), # right hood side edge
        (77.0, 152.0), # curves inside far headlight
        (73.0, 173.0), # front-right rounded hood corner
        (88.0, 188.0), # smooth U-shaped front shutline
        (114.0, 195.0),# center-left U-shutline
        (132.0, 189.0),# passes above left headlight
        (164.0, 172.0),# sweeps up along left fender
        (194.0, 159.0),
        HOOD_H1,       # left cowl corner (pinned!)
    ]
    crease_l_raw = [(118.0, 182.0), (154.0, 162.0), (186.0, 148.0)]
    crease_r_raw = [(84.0, 162.0), (104.0, 142.0), (132.0, 126.0)]

    g_frunk_closed = new_layer("frunk_closed", True)
    g_frunk_closed.add(smooth(pts(hood_raw), closed=False, tension=0.35), stroke="#000000", sw=1.45)
    g_frunk_closed.add(smooth(pts(crease_l_raw), closed=False, tension=0.4), stroke="#000000", sw=0.8)
    g_frunk_closed.add(smooth(pts(crease_r_raw), closed=False, tension=0.4), stroke="#000000", sw=0.8)

    # FRUNK OPEN: computed via exact rigid-body linear hinge lift (ZERO twist, ZERO bend!)
    g_frunk_open = new_layer("frunk_open", False)
    # Clean recessed frunk bay opening matching the exact closed hood footprint (crisp, not blobby!)
    frunk_bay_raw = hood_raw + [(178.0, 143.0), (140.0, 133.0)]
    g_frunk_open.add(smooth(pts(frunk_bay_raw), closed=True, tension=0.34), fill="#FFFFFF", stroke="#000000", sw=1.6)
    # Crisp dark recessed frunk tub cavity cleanly inset inside the painted fender lip (realistic 3D bay!)
    frunk_tub_outer = pts([
        (120, 127), (98, 138), (82, 155), (81, 172), (96, 184),
        (117, 188), (134, 182), (165, 167), (206, 151), (174, 145), (140, 135),
    ])
    g_frunk_open.add(smooth(frunk_tub_outer, closed=True, tension=0.34), fill="#000000", stroke="#000000", sw=1.2)
    # Clean white inner cargo bin floor inside the dark recessed tub (prevents heavy black e-ink ghosting!)
    frunk_tub_floor = pts([
        (124, 139), (104, 148), (94, 162), (98, 173), (118, 179),
        (142, 173), (170, 160), (188, 153), (160, 147),
    ])
    g_frunk_open.add(smooth(frunk_tub_floor, closed=True, tension=0.34), fill="#FFFFFF", stroke="#000000", sw=1.2)
    # Subtle tub inner corner creases
    g_frunk_open.add(poly(pts([(94, 162), (108, 170)])), stroke="#000000", sw=0.85)
    g_frunk_open.add(smooth(pts([(108, 170), (128, 172), (156, 161)]), closed=False, tension=0.35), stroke="#000000", sw=0.85)

    # Rigidly lifted open hood panel (exact mathematical hinge lift around HOOD_H0 -> HOOD_H1!)
    def lift(p: Vec2) -> Vec2:
        return lift_about_hinge(p, HOOD_H0, HOOD_H1, lift_y=0.76, pullback_x=0.14)

    hood_open_raw = [lift(p) for p in hood_raw]
    hood_open_full = hood_open_raw + [(178.0, 139.0), (140.0, 129.0)]
    cl_open = [lift(p) for p in crease_l_raw]
    cr_open = [lift(p) for p in crease_r_raw]

    # Dual straight hydraulic lift struts connecting fender bay walls straight up to underside of open hood!
    s_l_top = lift((164.0, 172.0))
    s_r_top = lift((94.0, 133.0))
    g_frunk_open.add(poly(pts([(176.0, 164.0), (s_l_top[0] + 4, s_l_top[1] + 2)])), stroke="#000000", sw=1.8)
    g_frunk_open.add(poly(pts([(103.0, 138.0), (s_r_top[0] + 3, s_r_top[1] + 2)])), stroke="#000000", sw=1.5)

    # Subtle crisp underside thickness lip along the front U-edge of the lifted hood
    lip_pts = hood_open_raw[2:8]
    lip_under = [(p[0], p[1] + 3.0) for p in reversed(lip_pts)]
    g_frunk_open.add(poly(pts(lip_pts + lip_under), closed=True), fill="#000000", stroke="#000000", sw=0.5)

    # Crisp rigid white stamped aluminum open hood top skin + twin creases
    g_frunk_open.add(smooth(pts(hood_open_full), closed=True, tension=0.34), fill="#FFFFFF", stroke="#000000", sw=2.0)
    g_frunk_open.add(smooth(pts(cl_open), closed=False, tension=0.4), stroke="#000000", sw=0.85)
    g_frunk_open.add(smooth(pts(cr_open), closed=False, tension=0.4), stroke="#000000", sw=0.85)

    # -----------------------------------------------------------------------
    # 8. TRUNK CLOSED SEAM (open trunk arch sits in back layer #1!)
    # -----------------------------------------------------------------------
    g_trunk_closed = new_layer("trunk_closed", True)
    g_trunk_closed.add(smooth(pts([(366, 65), (382, 73), (394, 82)]), closed=False, tension=0.35), stroke="#000000", sw=1.15)

    # -----------------------------------------------------------------------
    # 9. NEAR-SIDE REAR DOOR (dr) — SINGLE CLEAN SEAM CLOSED, OPAQUE OPEN
    # -----------------------------------------------------------------------
    g_rl_closed = new_layer("door_rl_closed", True)
    g_rl_closed.add(smooth(pts([(356, 95), (362, 114), (352, 140), (347, 161)]), closed=False, tension=0.32), stroke="#000000", sw=1.35)
    g_rl_closed.add(poly(pts([(344, 116), (356, 109), (357, 112), (345, 119)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)

    g_win_rl_closed = new_layer("win_rl_closed", True)

    g_win_rl_open = new_layer("win_rl_open", False)
    rl_win_gap = pts([
        (304, 80), (326, 75), (343, 76), (344, 91), (326, 91), (304, 96),
    ])
    g_win_rl_open.add(smooth(rl_win_gap, closed=True, tension=0.22), fill="#000000", stroke="#000000", sw=1.15)
    g_win_rl_open.add(smooth(pts([(304, 96), (326, 91), (344, 91)]), closed=False, tension=0.3), stroke="#000000", sw=2.1)

    g_rl_open = new_layer("door_rl_open", False)
    rl_cavity = pts([
        (304, 80), (336, 74), (344, 76), (345, 99), (356, 96), (362, 114), (352, 140), (346, 161), (303, 181), (306, 150), (304, 123),
    ])
    g_rl_open.add(smooth(rl_cavity, closed=True, tension=0.2), fill="#000000", stroke="#000000", sw=1.4)
    g_rl_open.add(smooth(pts([(320, 90), (334, 92), (335, 110), (318, 110)]), closed=True, tension=0.35), stroke="#FFFFFF", sw=1.1)

    rl_open_glass_c = pts([(302, 123), (303, 81), (336, 87), (358, 100), (364, 134)])
    rl_open_glass_v = pts([(302, 123), (303, 98), (335, 104), (361, 117), (364, 134)])
    rl_open_panel = pts([
        (301, 123), (364, 134), (366, 156), (357, 178), (347, 195), (300, 182), (304, 150),
    ])

    g_rl_open_win_c = new_layer("door_rl_open_win_closed", False)
    g_rl_open_win_c.add(smooth(rl_open_glass_c, closed=True, tension=0.22), fill="#FFFFFF", stroke="#000000", sw=1.8)

    g_rl_open_win_o = new_layer("door_rl_open_win_open", False)
    g_rl_open_win_o.add(smooth(rl_open_glass_v, closed=True, tension=0.2), fill="#FFFFFF", stroke="#000000", sw=1.8)

    g_rl_open_skin = new_layer("door_rl_open_skin", False)
    g_rl_open_skin.add(poly(pts([(364, 134), (370, 136), (372, 158), (362, 180), (352, 197), (347, 195), (357, 178), (366, 156)]), closed=True),
                       fill="#000000", stroke="#000000", sw=0.7)
    g_rl_open_skin.add(smooth(rl_open_panel, closed=True, tension=0.18), fill="#FFFFFF", stroke="#000000", sw=2.1)
    g_rl_open_skin.add(smooth(pts([(306, 171), (332, 179), (351, 185)]), closed=False, tension=0.35), stroke="#000000", sw=1.1)
    g_rl_open_skin.add(poly(pts([(346, 143), (358, 146), (358, 149), (346, 146)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)

    # -----------------------------------------------------------------------
    # 10. NEAR-SIDE FRONT DOOR (df) — SINGLE CLEAN SEAMS, AUTHENTIC MIRRORS
    # -----------------------------------------------------------------------
    mir_sail_tri = pts([(235, 145), (250, 125), (251, 140)])

    g_fl_closed = new_layer("door_fl_closed", True)
    g_fl_closed.add(smooth(pts([(233, 148), (238, 178), (231, 214)]), closed=False, tension=0.35), stroke="#000000", sw=1.35)
    g_fl_closed.add(smooth(pts([(301, 123), (304, 150), (300, 182)]), closed=False, tension=0.35), stroke="#000000", sw=1.35)
    g_fl_closed.add(poly(pts([(287, 143), (299, 136), (300, 139), (288, 146)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)

    g_win_fl_closed = new_layer("win_fl_closed", True)
    g_win_fl_closed.add(poly(mir_sail_tri, closed=True), fill="#000000", stroke="#000000", sw=0.5)

    g_win_fl_open = new_layer("win_fl_open", False)
    fl_win_gap = pts([
        (246, 130), (262, 108), (282, 89), (298, 81), (299, 98), (282, 106), (262, 122), (250, 135),
    ])
    g_win_fl_open.add(smooth(fl_win_gap, closed=True, tension=0.22), fill="#000000", stroke="#000000", sw=1.15)
    g_win_fl_open.add(smooth(pts([(250, 135), (264, 121), (282, 106), (299, 98)]), closed=False, tension=0.3), stroke="#000000", sw=2.1)
    g_win_fl_open.add(poly(mir_sail_tri, closed=True), fill="#000000", stroke="#000000", sw=0.5)

    # Left Mirror — UNLOCKED (extended) vs LOCKED (sleek horizontal fold!)
    g_mir_l_unfolded = new_layer("mirror_left_unfolded", False)
    g_mir_l_unfolded.add(poly(pts([(236, 146), (254, 143), (254, 147), (235, 150)]), closed=True), fill="#000000", stroke="#000000", sw=0.6)
    mir_l_cap = pts([
        (248, 142), (254, 133), (266, 133), (274, 140), (272, 146), (259, 147), (248, 146),
    ])
    g_mir_l_unfolded.add(smooth(mir_l_cap, closed=True, tension=0.36), fill="#FFFFFF", stroke="#000000", sw=1.8)
    g_mir_l_unfolded.add(smooth(pts([(250, 144), (262, 145), (272, 143)]), closed=False, tension=0.35), stroke="#000000", sw=0.95)

    g_mir_l_folded = new_layer("mirror_left_folded", True)
    mir_l_fold_cap = pts([
        (237, 145), (242, 136), (255, 131), (261, 134), (258, 140), (246, 145),
    ])
    g_mir_l_folded.add(smooth(mir_l_fold_cap, closed=True, tension=0.36), fill="#FFFFFF", stroke="#000000", sw=1.75)
    g_mir_l_folded.add(smooth(pts([(240, 143), (250, 140), (259, 136)]), closed=False, tension=0.35), stroke="#000000", sw=1.0)

    # Front-left door OPEN
    g_fl_open = new_layer("door_fl_open", False)
    fl_cavity = pts([
        (233, 148), (254, 117), (278, 92), (299, 81), (301, 123), (300, 182), (231, 214), (237, 178),
    ])
    g_fl_open.add(smooth(fl_cavity, closed=True, tension=0.2), fill="#000000", stroke="#000000", sw=1.5)
    g_fl_open.add(smooth(pts([(270, 102), (286, 101), (288, 124), (269, 125)]), closed=True, tension=0.38), stroke="#FFFFFF", sw=1.15)
    g_fl_open.add(smooth(pts([(244, 146), (251, 135), (261, 139), (259, 152)]), closed=False, tension=0.45), stroke="#FFFFFF", sw=1.2)

    fl_open_glass_c = pts([(236, 148), (264, 117), (288, 106), (314, 106), (318, 170), (236, 148)])
    fl_open_glass_v = pts([(240, 149), (266, 132), (289, 124), (315, 125), (318, 170), (240, 149)])
    fl_open_panel = pts([
        (233, 148), (318, 170), (316, 236), (231, 214), (237, 178),
    ])

    g_fl_open_win_c = new_layer("door_fl_open_win_closed", False)
    g_fl_open_win_c.add(smooth(fl_open_glass_c, closed=True, tension=0.22), fill="#FFFFFF", stroke="#000000", sw=1.8)

    g_fl_open_win_o = new_layer("door_fl_open_win_open", False)
    g_fl_open_win_o.add(smooth(fl_open_glass_v, closed=True, tension=0.2), fill="#FFFFFF", stroke="#000000", sw=1.8)

    g_fl_open_skin = new_layer("door_fl_open_skin", False)
    g_fl_open_skin.add(poly(pts([(236, 148), (252, 132), (254, 152)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    g_fl_open_skin.add(poly(pts([(318, 170), (324, 172), (322, 238), (316, 236)]), closed=True), fill="#000000", stroke="#000000", sw=0.7)
    g_fl_open_skin.add(smooth(fl_open_panel, closed=True, tension=0.15), fill="#FFFFFF", stroke="#000000", sw=2.1)
    g_fl_open_skin.add(smooth(pts([(239, 202), (278, 212), (311, 220)]), closed=False, tension=0.35), stroke="#000000", sw=1.1)
    g_fl_open_skin.add(poly(pts([(296, 178), (310, 182), (310, 185), (296, 181)]), closed=True), fill="#000000", stroke="#000000", sw=0.5)
    g_fl_open_skin.add(poly(pts([(240, 153), (256, 158), (255, 162), (239, 157)]), closed=True), fill="#000000", stroke="#000000", sw=0.6)
    g_fl_open_skin.add(smooth(pts([(253, 156), (262, 149), (276, 153), (281, 162), (274, 168), (256, 165)]), closed=True, tension=0.36),
                       fill="#FFFFFF", stroke="#000000", sw=1.8)

    # -----------------------------------------------------------------------
    # 11. LEFT-REAR CHARGE PORT — COMPACT, PROPORTIONAL FLAP & CHARGING CABLE!
    # -----------------------------------------------------------------------
    g_cp_open = new_layer("charge_port_open", False)
    cp_recess = pts([(396, 82), (387, 86), (389, 96), (397, 94)])
    g_cp_open.add(poly(cp_recess, closed=True), fill="#000000", stroke="#000000", sw=1.2)
    cp_ring = ellipse_pts(392.2, 89.2 + DY, 2.0, 3.2, 8.0, steps=12)[:-1]
    g_cp_open.add(smooth(cp_ring, closed=True, tension=0.4), stroke="#FFFFFF", sw=1.05)
    # Compact, realistic ~11px charge port door flipped cleanly UP & OUT right above the taillight socket!
    cp_flap = pts([(388, 86), (396, 82), (405, 78), (399, 85)])
    cp_flap_edge = pts([(405, 78), (399, 85), (399, 87.5), (405, 80.5)])
    g_cp_open.add(poly(cp_flap_edge, closed=True), fill="#000000", stroke="#000000", sw=0.5)
    g_cp_open.add(poly(cp_flap, closed=True), fill="#FFFFFF", stroke="#000000", sw=1.65)

    # CHARGING / PLUGGED IN (sleek compact NACS handle + curving cable + crisp bolt)
    g_charging = new_layer("charging_cable", False)
    plug = pts([(392, 87), (408, 92), (406, 99), (390, 94)])
    g_charging.add(poly(plug, closed=True), fill="#000000", stroke="#000000", sw=1.0)
    g_charging.add(poly(pts([(395, 90), (405, 94)])), stroke="#FFFFFF", sw=1.1)
    cable = pts([(407, 96), (419, 118), (420, 148), (408, 174)])
    g_charging.add(smooth(cable, closed=False, tension=0.45), stroke="#000000", sw=2.4)
    bx, by = pt(409, 64)
    bolt = f"M{bx+2:.1f},{by-9:.1f}L{bx-4.5:.1f},{by+1:.1f}H{bx:.1f}L{bx-1.8:.1f},{by+9:.1f}L{bx+4.5:.1f},{by-1:.1f}H{bx:.1f}Z"
    g_charging.add(bolt, fill="#000000", stroke="#FFFFFF", sw=0.85)

    # -----------------------------------------------------------------------
    # 12. CLIMATE AIRFLOW (graceful monochrome waves across windshield)
    # -----------------------------------------------------------------------
    g_climate = new_layer("climate_on", False)
    for (x0, y0) in [(156, 128), (186, 134), (216, 139)]:
        wpts = pts([(x0, y0), (x0 + 12, y0 - 14), (x0 + 14, y0 - 28), (x0 + 25, y0 - 41)])
        g_climate.add(smooth(wpts, closed=False, tension=0.5), stroke="#000000", sw=1.65)
        tx, ty = wpts[-1]
        g_climate.add(f"M{tx-5:.1f},{ty+1:.1f}L{tx+1:.1f},{ty-1:.1f}L{tx-1:.1f},{ty+5:.1f}", stroke="#000000", sw=1.45)

    # -----------------------------------------------------------------------
    # 13. SENTRY MODE INDICATOR (clean monochrome eye at top-center windshield camera)
    # -----------------------------------------------------------------------
    g_sentry = new_layer("sentry_on", False)
    sx, sy = pt(232.0, 84.0)
    g_sentry.add(f"M{sx-8.5:.1f},{sy:.1f}A8.5,8.5 0 1,0 {sx+8.5:.1f},{sy:.1f}A8.5,8.5 0 1,0 {sx-8.5:.1f},{sy:.1f}Z",
                 fill="#FFFFFF", stroke="#000000", sw=1.8)
    g_sentry.add(f"M{sx-4.6:.1f},{sy:.1f}A4.6,4.6 0 1,0 {sx+4.6:.1f},{sy:.1f}A4.6,4.6 0 1,0 {sx-4.6:.1f},{sy:.1f}Z",
                 fill="#000000", stroke="none", sw=0.0)
    g_sentry.add(f"M{sx-1.6:.1f},{sy:.1f}A1.6,1.6 0 1,0 {sx+1.6:.1f},{sy:.1f}A1.6,1.6 0 1,0 {sx-1.6:.1f},{sy:.1f}Z",
                 fill="#FFFFFF", stroke="none", sw=0.0)

    # -----------------------------------------------------------------------
    # 14. HEADLIGHTS ON / FLASH (crisp dashed beams staying cleanly inside viewBox)
    # -----------------------------------------------------------------------
    g_lights = new_layer("headlights_on", False)
    for p0, p1 in [
        ((126, 198), (80, 232)),
        ((146, 202), (108, 240)),
        ((166, 198), (138, 244)),
        ((55, 162), (20, 178)),
        ((59, 148), (24, 159)),
    ]:
        g_lights.add(poly(pts([p0, p1])), stroke="#000000", sw=1.65, dash="5,4")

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


def export_all_svgs_and_preview(layers: List[Layer], out_dir: Path):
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
            <a class="dl" href="variants/{slug}.svg" download="{slug}.svg">SVG</a>
          </div>
          <div class="card-art">{mini_svg}</div>
        </div>""")

    html = f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1"/>
<title>Tesla Model 3 Highland — E-Ink SVG Studio (Mudita Kompakt)</title>
<style>
  :root {{ --ink: #000; --paper: #fff; }}
  * {{ box-sizing: border-box; }}
  body {{
    margin: 0; padding: 24px; background: var(--paper); color: var(--ink);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
  }}
  h1 {{ margin: 0 0 6px; font-size: 24px; }}
  p.sub {{ margin: 0 0 20px; font-size: 14px; }}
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
  a.dl {{
    color: var(--ink); text-decoration: none; border: 1.5px solid var(--ink);
    border-radius: 5px; padding: 2px 7px; font-size: 11px;
  }}
  a.dl:hover {{ background: var(--ink); color: var(--paper); }}
</style>
</head>
<body>
  <h1>Tesla Model 3 Highland — E-Ink SVG Visualization</h1>
  <p class="sub">Pure black &amp; white (#000 / #FFF) layered front-left 3/4 vector calibrated to the Tesla mobile app for Mudita Kompakt (480&times;800 e-ink).</p>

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

function downloadCurrent() {{
  const clone = document.getElementById('car-svg').cloneNode(true);
  clone.removeAttribute('id');
  clone.querySelectorAll('g[id]').forEach(g => {{ if (g.style.display === 'none') g.remove(); }});
  const blob = new Blob([new XMLSerializer().serializeToString(clone)], {{type: 'image/svg+xml'}});
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = 'model3-highland-custom.svg';
  a.click();
}}

sync();
</script>
</body>
</html>
"""
    (out_dir / "preview.html").write_text(html, encoding="utf-8")
    print(f"Exported master SVG, {len(STANDALONE_VARIANTS)} variant SVGs, and preview.html to {out_dir}")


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
        export_all_svgs_and_preview(layers, root / "assets" / "model3")
        export_kotlin_compose(layers, root / "app" / "src" / "main" / "java" / "com" / "kongeskog" / "car" / "CarVisual.kt")


if __name__ == "__main__":
    main()
