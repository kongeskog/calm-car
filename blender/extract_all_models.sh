#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
VENV_DIR="${HOME}/.local/opt/tesla-model-extractor"
EXTRACTOR="${VENV_DIR}/bin/tesla-model-extract"
RECOVERED_DIR="${HOME}/.cache/tesla-model-extractor/recovered-4.63.0"
OUT_DIR="${SCRIPT_DIR}/extracted"

if [ ! -x "${EXTRACTOR}" ]; then
  echo "ERROR: tesla-model-extractor not installed at ${EXTRACTOR}. Run extract_tesla_model.sh first." >&2
  exit 1
fi
if [ ! -f "${RECOVERED_DIR}/project.godot" ]; then
  echo "ERROR: Recovered Godot project not found at ${RECOVERED_DIR}. Run extract_tesla_model.sh first." >&2
  exit 1
fi

mkdir -p "${OUT_DIR}"

MODELS=(
  poppyseed
  y_high
  bayberry
  s_palladium
  x_palladium
  cybertruck
)

for model in "${MODELS[@]}"; do
  if [ -f "${OUT_DIR}/${model}/unreal.json" ]; then
    echo "Already extracted: ${model}"
    continue
  fi
  echo "=== Extracting ${model} ==="
  "${EXTRACTOR}" unreal "${RECOVERED_DIR}" \
    --models "${model}" \
    --wheels default \
    --variant plate_us \
    --cables \
    --yes \
    -o "${OUT_DIR}"
done

echo "All models ready in ${OUT_DIR}:"
find "${OUT_DIR}" -maxdepth 2 -name "*.glb" | sort
