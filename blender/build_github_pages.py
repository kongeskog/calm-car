#!/usr/bin/env python3
"""
Build the self-contained Calm Car GitHub Pages interactive preview (`docs/index.html`)
from all 7 canonical Tesla vector assets in `app/src/main/assets/car_models/*.json`.

Pure Python 3 (standard library only; no Blender required). Run whenever any model JSON
is updated so the web preview stays 1:1 with the Android app's `CarVisual.kt` rendering.

Usage:
  python3 blender/build_github_pages.py
"""

from __future__ import annotations

import gzip
import html
import json
from pathlib import Path
from typing import List, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parent
ASSETS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "car_models"
DOCS_HTML = REPO_ROOT / "docs" / "index.html"

# Exact order and labels matching `CarModel.kt`.
MODELS: List[Tuple[str, str]] = [
    ("model_3", "Model 3 (2017\u20132023)"),
    ("model_3_highland", "Model 3 (2024+)"),
    ("model_y", "Model Y (2020\u20132024)"),
    ("model_y_juniper", "Model Y (2025+)"),
    ("model_s", "Model S"),
    ("model_x", "Model X"),
    ("cybertruck", "Cybertruck"),
]


def load_models() -> dict:
    bundle = {}
    for model_id, label in MODELS:
        asset_path = ASSETS_DIR / f"{model_id}.json"
        if not asset_path.is_file():
            raise FileNotFoundError(f"Missing model asset: {asset_path}")
        data = json.loads(asset_path.read_text(encoding="utf-8"))
        w = data.get("w")
        h = data.get("h")
        layers = data.get("layers")
        if not isinstance(w, (int, float)) or not isinstance(h, (int, float)):
            raise ValueError(f"{asset_path.name}: invalid dimensions w={w!r}, h={h!r}")
        if not isinstance(layers, dict) or not layers.get("body"):
            raise ValueError(f"{asset_path.name}: missing or empty 'body' layer")
        bundle[model_id] = {
            "label": label,
            "w": w,
            "h": h,
            "layers": layers,
        }
    return bundle


def build_html(models: dict) -> str:
    tabs_html = "\n".join(
        f'    <button class="tog sm{" on" if i == 0 else ""}" role="tab" '
        f'aria-selected="{"true" if i == 0 else "false"}" '
        f'tabindex="{"0" if i == 0 else "-1"}" '
        f'type="button" data-car="{model_id}">{html.escape(label)}</button>'
        for i, (model_id, label) in enumerate(MODELS)
    )

    models_json = (
        json.dumps(models, separators=(",", ":"), ensure_ascii=False)
        .replace("</", "<\\/")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
    )

    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"/>
<link rel="icon" href="icon.svg" type="image/svg+xml"/>
<title>Calm Car — Interactive Tesla Preview</title>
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

  .car-picker {{
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
    margin-bottom: 14px;
  }}

  .studio {{
    display: grid;
    grid-template-columns: minmax(320px, 520px) 1fr;
    gap: 20px;
    align-items: start;
  }}
  .studio > * {{ min-width: 0; }}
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
    min-width: 0;
    display: flex;
    justify-content: center;
  }}
  .car-svg {{ display: block; width: 100%; max-width: 100%; height: auto; max-height: 300px; }}
  .stage-box.kompakt .car-svg {{ width: 320px; max-width: 100%; border: 1px dashed var(--ink); }}

  .toolbar {{
    width: 100%;
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 8px;
  }}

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
  button.tog:focus-visible {{
    outline: 2px solid var(--ink);
    outline-offset: 2px;
  }}
  button.tog.sm {{ min-height: 36px; padding: 6px 11px; font-size: 12.5px; }}
  button.tog.on {{ background: var(--ink); color: var(--paper); }}
  .actions {{
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }}

  @media (max-width: 860px) {{
    body {{ padding: 0 0 28px; }}
    header {{ padding: 12px 14px 8px; margin-bottom: 0; }}
    h1 {{ font-size: 17px; }}
    .car-picker {{
      padding: 4px 12px 10px;
      margin-bottom: 0;
      gap: 6px;
    }}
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
      <h1>Calm Car — Interactive Tesla Preview</h1>
      <p class="sub">Official Tesla geometry rendered via Blender Freestyle for Mudita Kompakt e-ink. <a href="https://github.com/kongeskog/calm-car">GitHub &rarr;</a></p>
    </div>
  </header>

  <div class="car-picker" role="tablist" aria-label="Tesla model">
{tabs_html}
  </div>

  <div class="studio">
    <div id="stage" class="stage-box">
      <div class="stage-wrap">
        <svg id="car-svg" class="car-svg" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 440 254" width="440" height="254" stroke-linecap="round" stroke-linejoin="round" role="img" aria-label="Calm Car preview"></svg>
      </div>
      <div class="toolbar">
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
        <div class="actions">
          <button class="tog" type="button" onclick="applyPreset(PRESETS.locked)">Locked</button>
          <button class="tog" type="button" onclick="applyPreset(PRESETS.unlocked)">Unlocked</button>
          <button class="tog" type="button" onclick="applyPreset(PRESETS.vent)">Vent</button>
          <button class="tog" type="button" onclick="applyPreset(PRESETS.charging)">Charging</button>
          <button class="tog" type="button" onclick="applyPreset(PRESETS.open_all)">Open All</button>
        </div>
      </div>
    </div>
  </div>

<script>
const MODELS = {models_json};

const SVG_NS = 'http://www.w3.org/2000/svg';

// Exact painter's order matching Android `CarVisual.kt` (`visibleCarLayers`).
const LAYER_ORDER = [
  'door_fr_open',
  'door_rr_open',
  'mirror_right_folded',
  'mirror_right_unfolded',
  'body',
  'trunk_open',
  'climate_on',
  'frunk_open',
  'charge_port_open',
  'charging_cable',
  'door_rl_closed',
  'win_rl_open',
  'door_rl_open',
  'door_rl_open_win_closed',
  'door_rl_open_win_open',
  'door_fl_closed',
  'win_fl_open',
  'door_fl_open',
  'door_fl_open_win_closed',
  'door_fl_open_win_open',
  'mirror_left_folded',
  'mirror_left_unfolded',
  'sentry_on',
  'headlights_on',
];

const PRESETS = {{
  locked: {{ locked: true }},
  unlocked: {{ locked: false }},
  vent: {{ locked: false, win_fl: true, win_rl: true }},
  charging: {{ locked: true, charge_port: true, charging: true }},
  open_all: {{ locked: false, door_fl: true, door_rl: true, door_fr: true, door_rr: true, win_fl: true, frunk: true, trunk: true, charge_port: true }},
}};

const state = {{
  locked: true,
  door_fl: false, door_rl: false, door_fr: false, door_rr: false,
  win_fl: false, win_rl: false,
  frunk: false, trunk: false,
  charge_port: false, charging: false,
  climate: false, sentry: false, headlights: false,
}};

let activeCar = 'model_3';

function computeVisible(s) {{
  const v = new Set(['body']);
  if (s.door_fr) v.add('door_fr_open');
  if (s.door_rr) v.add('door_rr_open');
  if (!s.door_fr) v.add(s.locked ? 'mirror_right_folded' : 'mirror_right_unfolded');
  if (s.trunk) v.add('trunk_open');
  if (s.climate) v.add('climate_on');
  if (s.frunk) v.add('frunk_open');
  if (s.charge_port || s.charging) v.add('charge_port_open');
  if (s.charging) v.add('charging_cable');
  if (s.door_rl) {{
    v.add('door_rl_open');
    v.add(s.win_rl ? 'door_rl_open_win_open' : 'door_rl_open_win_closed');
  }} else {{
    v.add('door_rl_closed');
    if (s.win_rl) v.add('win_rl_open');
  }}
  if (s.door_fl) {{
    v.add('door_fl_open');
    v.add(s.win_fl ? 'door_fl_open_win_open' : 'door_fl_open_win_closed');
  }} else {{
    v.add('door_fl_closed');
    if (s.win_fl) v.add('win_fl_open');
    v.add(s.locked ? 'mirror_left_folded' : 'mirror_left_unfolded');
  }}
  if (s.sentry) v.add('sentry_on');
  if (s.headlights) v.add('headlights_on');
  return v;
}}

function renderModel(modelId) {{
  const model = MODELS[modelId] || MODELS.model_3;
  const svg = document.getElementById('car-svg');
  svg.setAttribute('viewBox', `0 0 ${{model.w}} ${{model.h}}`);
  svg.setAttribute('width', String(model.w));
  svg.setAttribute('height', String(model.h));
  svg.setAttribute('aria-label', `Calm Car ${{model.label}} preview`);

  const frag = document.createDocumentFragment();
  const bgRect = document.createElementNS(SVG_NS, 'rect');
  bgRect.setAttribute('width', String(model.w));
  bgRect.setAttribute('height', String(model.h));
  bgRect.setAttribute('fill', '#FFFFFF');
  frag.appendChild(bgRect);

  const ordered = LAYER_ORDER.filter(id => Object.prototype.hasOwnProperty.call(model.layers, id));
  for (const id of Object.keys(model.layers)) {{
    if (!ordered.includes(id)) ordered.push(id);
  }}

  for (const lid of ordered) {{
    const ops = model.layers[lid];
    if (!ops || !ops.length) continue;
    const g = document.createElementNS(SVG_NS, 'g');
    g.setAttribute('data-layer', lid);
    for (const op of ops) {{
      if (!op.d) continue;
      const p = document.createElementNS(SVG_NS, 'path');
      p.setAttribute('d', op.d);
      if (op.k === 'bg') {{
        p.setAttribute('fill', '#FFFFFF');
        p.setAttribute('fill-rule', 'evenodd');
      }} else if (op.k === 'fill') {{
        p.setAttribute('fill', '#000000');
        p.setAttribute('fill-rule', 'evenodd');
      }} else if (op.k === 's') {{
        p.setAttribute('fill', 'none');
        p.setAttribute('stroke', '#000000');
        p.setAttribute('stroke-width', String(op.sw != null ? op.sw : 1));
        if (op.dash) p.setAttribute('stroke-dasharray', String(op.dash));
      }}
      g.appendChild(p);
    }}
    frag.appendChild(g);
  }}

  svg.replaceChildren(frag);
}}

function sync() {{
  const model = MODELS[activeCar] || MODELS.model_3;
  const vis = computeVisible(state);
  const svg = document.getElementById('car-svg');
  svg.querySelectorAll('g[data-layer]').forEach(g => {{
    g.style.display = vis.has(g.dataset.layer) ? '' : 'none';
  }});

  const hasMirrors = Boolean(model.layers.mirror_left_folded || model.layers.mirror_right_folded);
  document.querySelectorAll('button.tog[data-k]').forEach(btn => {{
    const k = btn.dataset.k;
    btn.classList.toggle('on', !!state[k]);
    if (k === 'locked') {{
      if (hasMirrors) {{
        btn.textContent = state.locked ? 'Locked (Mirrors Folded)' : 'Unlocked (Mirrors Out)';
      }} else {{
        btn.textContent = state.locked ? 'Locked' : 'Unlocked';
      }}
    }}
  }});

  document.querySelectorAll('button[data-car]').forEach(btn => {{
    const selected = btn.dataset.car === activeCar;
    btn.classList.toggle('on', selected);
    btn.setAttribute('aria-selected', selected ? 'true' : 'false');
    btn.setAttribute('tabindex', selected ? '0' : '-1');
  }});
}}

function selectCar(modelId, updateUrl = true) {{
  if (!Object.prototype.hasOwnProperty.call(MODELS, modelId)) modelId = 'model_3';
  activeCar = modelId;
  renderModel(activeCar);
  sync();
  if (updateUrl) {{
    try {{
      const url = new URL(window.location.href);
      url.searchParams.set('car', activeCar);
      history.replaceState(null, '', url.toString());
    }} catch (_e) {{}}
  }}
}}

const carButtons = Array.from(document.querySelectorAll('button[data-car]'));
carButtons.forEach((btn, idx) => {{
  btn.addEventListener('click', () => selectCar(btn.dataset.car));
  btn.addEventListener('keydown', (e) => {{
    let next = -1;
    if (e.key === 'ArrowRight') next = (idx + 1) % carButtons.length;
    else if (e.key === 'ArrowLeft') next = (idx - 1 + carButtons.length) % carButtons.length;
    else if (e.key === 'Home') next = 0;
    else if (e.key === 'End') next = carButtons.length - 1;
    if (next >= 0) {{
      e.preventDefault();
      carButtons[next].focus();
      selectCar(carButtons[next].dataset.car);
    }}
  }});
}});

document.querySelectorAll('button.tog[data-k]').forEach(btn => {{
  btn.addEventListener('click', () => {{
    const k = btn.dataset.k;
    state[k] = !state[k];
    if (k === 'charging' && state.charging) state.charge_port = true;
    if (k === 'charge_port' && !state.charge_port) state.charging = false;
    sync();
  }});
}});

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
  const clone = document.getElementById('car-svg').cloneNode(true);
  clone.removeAttribute('id');
  clone.removeAttribute('class');
  clone.removeAttribute('style');
  clone.removeAttribute('role');
  clone.removeAttribute('aria-label');
  clone.querySelectorAll('g[data-layer]').forEach(g => {{
    if (g.style.display === 'none') {{
      g.remove();
    }} else {{
      g.setAttribute('id', g.dataset.layer);
      g.removeAttribute('data-layer');
      g.removeAttribute('style');
    }}
  }});
  const xml = new XMLSerializer().serializeToString(clone);
  const blob = new Blob([xml], {{ type: 'image/svg+xml' }});
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${{activeCar}}-custom.svg`;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}}

(function init() {{
  const params = new URLSearchParams(window.location.search);
  const hashCar = window.location.hash ? window.location.hash.slice(1) : '';
  const initialCar = params.get('car') || hashCar || 'model_3';
  const initialPreset = params.get('preset');
  if (initialPreset && Object.prototype.hasOwnProperty.call(PRESETS, initialPreset)) {{
    Object.keys(state).forEach(k => {{ state[k] = !!PRESETS[initialPreset][k]; }});
  }}
  selectCar(initialCar, false);
}})();
</script>
</body>
</html>
"""


def main() -> None:
    models = load_models()
    content = build_html(models)
    DOCS_HTML.write_text(content, encoding="utf-8")
    raw = content.encode("utf-8")
    gz = gzip.compress(raw, compresslevel=9)
    print(
        f"Wrote {DOCS_HTML.relative_to(REPO_ROOT)} "
        f"({len(models)} models, {len(raw) / 1024:.1f} KB raw, {len(gz) / 1024:.1f} KB gzipped)"
    )


if __name__ == "__main__":
    main()
