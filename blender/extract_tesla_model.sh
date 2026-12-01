#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEFAULT_APKM="/mnt/c/Users/rlind/Downloads/com.teslamotors.tesla_4.63.0-4791-4791_1arch_7dpi_24lang_1feat_88449208cefec0ba7340388a88dad364_apkmirror.com.apkm"
APKM_PATH="${1:-$DEFAULT_APKM}"

VENV_DIR="${HOME}/.local/opt/tesla-model-extractor"
RECOVERED_DIR="${HOME}/.cache/tesla-model-extractor/recovered-4.63.0"
OUT_DIR="${SCRIPT_DIR}/extracted"

if [ ! -f "${APKM_PATH}" ]; then
  echo "ERROR: Tesla APK/APKM bundle not found at: ${APKM_PATH}" >&2
  echo "Usage: $0 /path/to/com.teslamotors.tesla_*.apkm" >&2
  exit 1
fi

if [ ! -x "${VENV_DIR}/bin/tesla-model-extract" ]; then
  echo "Installing tesla-model-extractor into isolated venv at ${VENV_DIR}..."
  uv venv --python 3.12 "${VENV_DIR}"
  uv pip install --python "${VENV_DIR}/bin/python" "git+https://github.com/koenhendriks/tesla-model-extractor"
else
  echo "tesla-model-extractor already installed at ${VENV_DIR}"
fi

EXTRACTOR="${VENV_DIR}/bin/tesla-model-extract"
mkdir -p "${RECOVERED_DIR}" "${OUT_DIR}"

echo "Listing available vehicles & wheels in bundle..."
if [ -f "${RECOVERED_DIR}/project.godot" ]; then
  SOURCE_ARG="${RECOVERED_DIR}"
else
  SOURCE_ARG="${APKM_PATH}"
fi

# Recover once into RECOVERED_DIR if not already recovered
if [ ! -f "${RECOVERED_DIR}/project.godot" ]; then
  echo "Recovering Godot project from ${APKM_PATH} (first run takes ~2-3 min)..."
  "${EXTRACTOR}" list "${APKM_PATH}" --keep-recovered "${RECOVERED_DIR}"
else
  "${EXTRACTOR}" list "${RECOVERED_DIR}"
fi

echo ""
echo "Inspecting model3_high bindings & animations..."
"${EXTRACTOR}" inspect "${RECOVERED_DIR}" model3_high || true

# Determine preferred 18" Aero wheel (PinwheelRefresh for 2021 Refresh, fallback to default)
WHEEL_ARG="${TESLA_WHEELS:-PinwheelRefresh}"
echo ""
echo "Exporting official 2017-2023 Model 3 (model3_high) GLB + cables (wheels=${WHEEL_ARG})..."
if ! "${EXTRACTOR}" unreal "${RECOVERED_DIR}" \
  --models model3_high \
  --wheels "${WHEEL_ARG}" \
  --variant plate_us \
  --cables \
  --separate-wheels \
  -o "${OUT_DIR}"; then
  echo "Fallback: exporting with --wheels default..."
  "${EXTRACTOR}" unreal "${RECOVERED_DIR}" \
    --models model3_high \
    --wheels default \
    --variant plate_us \
    --cables \
    --separate-wheels \
    -o "${OUT_DIR}"
fi

echo ""
echo "Extraction complete! Output files:"
find "${OUT_DIR}" -maxdepth 3 -ls
