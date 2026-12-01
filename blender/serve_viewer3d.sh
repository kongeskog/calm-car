#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PORT="${1:-8765}"
LAN_IP="$(hostname -I 2>/dev/null | awk '{print $1}' || true)"

echo "Serving local-only Tesla Model 3 60 FPS 3D Viewer (strictly local, gitignored GLB):"
echo "  PC    : http://localhost:${PORT}/output/viewer3d.html"
if [ -n "${LAN_IP}" ]; then
  echo "  LAN   : http://${LAN_IP}:${PORT}/output/viewer3d.html"
fi
echo ""
echo "Press Ctrl+C to stop."
exec python3 -m http.server "${PORT}" --bind 0.0.0.0 --directory "${SCRIPT_DIR}"
