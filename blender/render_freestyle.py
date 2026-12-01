#!/usr/bin/env python3
"""
Headless Cycles + Blender Freestyle PNG & SVG renderer for the official Tesla Model 3.

Supports dual styles:
  --style outline : Pure minimalist technical outline (like tesla_model_3_outline.webp)
  --style eink    : Crisp Freestyle lines + selective solid #000000 e-ink accents
  --style both    : Exports BOTH styles plus a side-by-side HTML comparison studio!

Usage:
  ~/.local/opt/blender/blender --background tesla_model3_official_freestyle.blend \
      --python-exit-code 1 --python render_freestyle.py -- --style both --views blueprints,3q --states all
"""

from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path
from typing import Dict, List, Tuple

import bpy

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from import_and_setup_blender import (
    CALM_CAR_STATES,
    ORTHO_RESOLUTIONS,
    RENDER_3Q_SCALE,
    VIEW_3Q_H,
    VIEW_3Q_W,
    activate_camera,
    apply_visual_style,
)
from svg_optimize import optimize_freestyle_svg


def _parse_args() -> argparse.Namespace:
    argv = sys.argv[sys.argv.index("--") + 1 :] if "--" in sys.argv else []
    p = argparse.ArgumentParser()
    p.add_argument("--style", default="both", choices=["outline", "eink", "both"])
    p.add_argument("--views", default="blueprints,3q")
    p.add_argument("--states", default="01-locked,02-unlocked,03-door-front-left,08-windows-vented,09-frunk-open,10-trunk-open,12-charging,16-all-open")
    p.add_argument("--outdir", default=str(SCRIPT_DIR / "output"))
    p.add_argument("--transparent-glass", action="store_true", help="Enable 2-pass transparent windows + through-glass roof dividers & cabin")
    return p.parse_args(argv)


def _find_freestyle_svg(png_path: Path, frame: int) -> Path:
    expected = png_path.parent / f"{png_path.stem}{frame:04d}.svg"
    for cand in (expected, Path(f"{png_path}{frame:04d}.svg"), png_path.with_suffix(".svg")):
        if cand.exists():
            return cand
    svgs = sorted(png_path.parent.glob("*.svg"), key=lambda p: p.stat().st_mtime, reverse=True)
    if svgs:
        return svgs[0]
    raise FileNotFoundError(f"Freestyle SVG Exporter did not emit SVG for {png_path}")


def _render_through_glass_pass(scene: bpy.types.Scene, tmp_png: Path, raw_tg_svg_path: Path) -> None:
    """Pass B for --transparent-glass: hide ONLY clear glass meshes (keeping metal Body, Doors,
    B-pillar, Roof Dividers/Camera Notch, Overlays, and Interior solid occluders!) and render
    thin crisp Freestyle lines for roof structure & cabin interior visible strictly through glass.
    """
    vl = scene.view_layers[0]
    fs = vl.freestyle_settings
    clear_objs = [o for o in bpy.data.objects if o.type == "MESH" and bool(o.get("is_clear_glass", False))]
    saved_hide = {o.name: o.hide_render for o in clear_objs}
    saved_ls = {ls.name: ls.show_render for ls in fs.linesets}
    prev_samples = scene.cycles.samples
    prev_path = scene.render.filepath

    try:
        for o in clear_objs:
            o.hide_render = True
        for ls in fs.linesets:
            ls.show_render = ls.name.startswith("LS_ThroughGlass_")
        scene.cycles.samples = 1
        scene.render.filepath = str(tmp_png)
        frame = scene.frame_current
        bpy.ops.render.render(write_still=True)
        found = _find_freestyle_svg(tmp_png, frame)
        raw_tg_svg_path.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(found), str(raw_tg_svg_path))
    finally:
        for o in clear_objs:
            o.hide_render = saved_hide[o.name]
        for ls in fs.linesets:
            if ls.name in saved_ls:
                ls.show_render = saved_ls[ls.name]
        scene.cycles.samples = prev_samples
        scene.render.filepath = prev_path
        if tmp_png.exists():
            tmp_png.unlink()


def _render_black_mask(scene: bpy.types.Scene, tmp_mask_png: Path):
    """Fast 1-sample flat Cycles pass (Freestyle OFF) to extract exact Z-buffered black regions."""
    import numpy as np

    prev_fs = scene.render.use_freestyle
    prev_svg = scene.svg_export.use_svg_export
    prev_samples = scene.cycles.samples
    prev_path = scene.render.filepath
    try:
        scene.render.use_freestyle = False
        scene.svg_export.use_svg_export = False
        scene.cycles.samples = 1
        scene.render.filepath = str(tmp_mask_png)
        bpy.ops.render.render(write_still=True)

        img = bpy.data.images.load(str(tmp_mask_png), check_existing=False)
        w, h = img.size[0], img.size[1]
        arr = np.empty(w * h * 4, dtype=np.float32)
        img.pixels.foreach_get(arr)
        bpy.data.images.remove(img)
        return arr.reshape((h, w, 4))[::-1, :, 0] < 0.5
    finally:
        scene.render.use_freestyle = prev_fs
        scene.svg_export.use_svg_export = prev_svg
        scene.cycles.samples = prev_samples
        scene.render.filepath = prev_path
        if tmp_mask_png.exists():
            tmp_mask_png.unlink()


def _render_pair(
    scene: bpy.types.Scene,
    png_path: Path,
    raw_svg_path: Path,
    opt_svg_path: Path,
    *,
    include_black_fills: bool,
    transparent_glass: bool,
    target_w: float,
    target_h: float,
) -> dict:
    png_path.parent.mkdir(parents=True, exist_ok=True)
    raw_svg_path.parent.mkdir(parents=True, exist_ok=True)
    opt_svg_path.parent.mkdir(parents=True, exist_ok=True)

    mask_2d = None
    if include_black_fills:
        mask_2d = _render_black_mask(scene, png_path.parent / f"._mask_{png_path.stem}.png")

    raw_tg_svg_path = None
    if transparent_glass:
        raw_tg_svg_path = raw_svg_path.parent / f"{raw_svg_path.stem}_through_glass.svg"
        _render_through_glass_pass(
            scene,
            png_path.parent / f"._tg_{png_path.stem}.png",
            raw_tg_svg_path,
        )

    scene.render.filepath = str(png_path)
    frame = scene.frame_current
    bpy.ops.render.render(write_still=True)

    found = _find_freestyle_svg(png_path, frame)
    shutil.move(str(found), str(raw_svg_path))
    return optimize_freestyle_svg(
        raw_svg_path,
        opt_svg_path,
        target_w=target_w,
        target_h=target_h,
        rdp_eps=0.25,
        black_mask_2d=mask_2d,
        through_glass_svg_path=raw_tg_svg_path,
    )


def _write_comparison_html(
    out_dir: Path,
    styles: List[str],
    bp_slugs: List[Tuple[str, str]],
    st_slugs: List[Tuple[str, str]],
    html_name: str = "preview.html",
) -> None:
    sections = []
    for style in styles:
        sdir = out_dir / style / "svg"
        cards = []
        for slug, title in bp_slugs + st_slugs:
            p = sdir / f"{slug}.svg"
            if p.exists():
                cards.append(
                    f'<div class="card"><div class="head">{style.upper()} · {slug} — {title}</div>'
                    f'<div class="art">{p.read_text(encoding="utf-8")}</div></div>'
                )
        sections.append(f'<h2>Style: {style.upper()}</h2><div class="grid">{"".join(cards)}</div>')

    html = f"""<!doctype html>
<html lang="en"><head><meta charset="utf-8"/><title>Official Tesla Model 3 (2017–2023) — Blender Freestyle SVG</title>
<style>
  body {{ margin: 24px; background: #fff; color: #000; font-family: system-ui, sans-serif; }}
  .grid {{ display: grid; grid-template-columns: repeat(auto-fill, minmax(360px, 1fr)); gap: 16px; margin-bottom: 32px; }}
  .card {{ border: 2px solid #000; border-radius: 8px; overflow: hidden; }}
  .head {{ padding: 8px 12px; border-bottom: 1px solid #000; font-weight: 700; font-size: 13px; }}
  .art svg {{ display: block; width: 100%; height: auto; }}
</style></head><body>
<h1>Official Tesla Model 3 (2017–2023 / 3_High.glb) — Blender Freestyle SVG Studio</h1>
<p>Exact factory 3D CAD geometry + official closure animations extracted locally from Tesla app bundle and rendered via Blender 4.2 LTS Freestyle.</p>
{"".join(sections)}
</body></html>
"""
    (out_dir / html_name).write_text(html, encoding="utf-8")


def main() -> None:
    args = _parse_args()
    out_dir = Path(args.outdir)
    views = {v.strip() for v in args.views.split(",") if v.strip()}
    styles = ["outline", "eink"] if args.style == "both" else [args.style]
    transparent_glass = bool(args.transparent_glass)
    style_prefix = "transparent_" if transparent_glass else ""

    scene = bpy.context.scene

    bp_defs = [
        ("Cam_Ortho_Side", "blueprint-side", "Side Elevation"),
        ("Cam_Ortho_Front", "blueprint-front", "Front Elevation"),
        ("Cam_Ortho_Rear", "blueprint-rear", "Rear Elevation"),
        ("Cam_Ortho_Top", "blueprint-top", "Top Plan View"),
    ]
    if args.states.strip() == "all":
        target_states = list(enumerate(CALM_CAR_STATES, start=1))
    else:
        wanted = {s.strip() for s in args.states.split(",") if s.strip()}
        target_states = [
            (i, st) for i, st in enumerate(CALM_CAR_STATES, start=1)
            if st.slug in wanted or f"{i:02d}" in wanted
        ]

    dir_names = []
    for style in styles:
        dir_name = f"{style_prefix}{style}"
        dir_names.append(dir_name)
        sdir = out_dir / dir_name
        png_dir = sdir / "png"
        raw_dir = sdir / "svg_raw"
        opt_dir = sdir / "svg"

        if "blueprints" in views:
            scene.frame_set(2)  # Unlocked (unfolded mirrors)
            bpy.context.view_layer.update()
            apply_visual_style(scene, style_name=style, line_scale=1.35, transparent_glass=transparent_glass)
            for cam_name, slug, label in bp_defs:
                activate_camera(scene, cam_name)
                w, h = ORTHO_RESOLUTIONS[cam_name]
                stats = _render_pair(
                    scene,
                    png_dir / f"{slug}.png",
                    raw_dir / f"{slug}.svg",
                    opt_dir / f"{slug}.svg",
                    include_black_fills=(style == "eink"),
                    transparent_glass=transparent_glass,
                    target_w=w * 0.5,
                    target_h=h * 0.5,
                )
                print(f"[{dir_name}:bp] {slug}: {stats['opt_paths']} paths ({stats['raw_bytes']//1024}KB -> {stats['opt_bytes']//1024}KB)")

        if "3q" in views:
            activate_camera(scene, "Cam_CalmCar_3Q")
            apply_visual_style(scene, style_name=style, line_scale=RENDER_3Q_SCALE * 0.90, transparent_glass=transparent_glass)
            for frame_idx, st in target_states:
                scene.frame_set(frame_idx)
                bpy.context.view_layer.update()
                stats = _render_pair(
                    scene,
                    png_dir / f"{st.slug}.png",
                    raw_dir / f"{st.slug}.svg",
                    opt_dir / f"{st.slug}.svg",
                    include_black_fills=True if style == "eink" else (st.charging or st.sentry),
                    transparent_glass=transparent_glass,
                    target_w=float(VIEW_3Q_W),
                    target_h=float(VIEW_3Q_H),
                )
                print(f"[{dir_name}:3q {frame_idx:02d}] {st.slug}: {stats['opt_paths']} paths ({stats['raw_bytes']//1024}KB -> {stats['opt_bytes']//1024}KB)")

    html_name = "preview_transparent.html" if transparent_glass else "preview.html"
    _write_comparison_html(
        out_dir,
        dir_names,
        [(slug, lbl) for _, slug, lbl in bp_defs],
        [(st.slug, st.title) for st in CALM_CAR_STATES],
        html_name=html_name,
    )
    print(f"Wrote side-by-side studio preview: {out_dir / html_name}")


if __name__ == "__main__":
    main()
