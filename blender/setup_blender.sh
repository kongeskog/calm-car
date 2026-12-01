#!/usr/bin/env bash
set -euo pipefail

BLENDER_VER="4.2.23"
BLENDER_URL="https://download.blender.org/release/Blender4.2/blender-${BLENDER_VER}-linux-x64.tar.xz"
EXT_URL="https://extensions.blender.org/download/sha256:d72191a8ca5847a38e6114d6e66aa07573191ef76b14bea192efe2759921b60b/add-on-freestyle-svg-exporter-v1.0.0.zip"

INSTALL_ROOT="${HOME}/.local/opt/blender"
CACHE_DIR="${HOME}/.cache/blender-setup"
mkdir -p "${CACHE_DIR}" "${HOME}/.local/opt"

if [ ! -x "${INSTALL_ROOT}/blender" ]; then
  TARBALL="${CACHE_DIR}/blender-${BLENDER_VER}-linux-x64.tar.xz"
  if [ ! -f "${TARBALL}" ]; then
    echo "Downloading Blender ${BLENDER_VER} LTS..."
    curl -fL --progress-bar "${BLENDER_URL}" -o "${TARBALL}.part"
    mv "${TARBALL}.part" "${TARBALL}"
  fi
  echo "Extracting Blender ${BLENDER_VER} to ${INSTALL_ROOT}..."
  TMP_DIR="$(mktemp -d "${HOME}/.local/opt/.blender-extract.XXXXXX")"
  tar -xf "${TARBALL}" -C "${TMP_DIR}"
  rm -rf "${INSTALL_ROOT}"
  mv "${TMP_DIR}/blender-${BLENDER_VER}-linux-x64" "${INSTALL_ROOT}"
  rmdir "${TMP_DIR}"
else
  echo "Blender already installed at ${INSTALL_ROOT}/blender"
fi

EXT_ZIP="${CACHE_DIR}/add-on-freestyle-svg-exporter-v1.0.0.zip"
if [ ! -f "${EXT_ZIP}" ]; then
  echo "Downloading official Freestyle SVG Exporter v1.0.0 extension..."
  curl -fL --progress-bar "${EXT_URL}" -o "${EXT_ZIP}.part"
  mv "${EXT_ZIP}.part" "${EXT_ZIP}"
fi

echo "Installing and enabling Freestyle SVG Exporter extension..."
"${INSTALL_ROOT}/blender" --background --command extension install-file \
  --repo user_default --enable "${EXT_ZIP}"

echo "Verifying Blender and Freestyle SVG Exporter..."
"${INSTALL_ROOT}/blender" --version
"${INSTALL_ROOT}/blender" --background --python-expr \
  "import bpy; bpy.ops.preferences.addon_enable(module='bl_ext.user_default.freestyle_svg_exporter'); bpy.ops.wm.save_userpref(); s=bpy.context.scene; print('SVG Exporter ready:', hasattr(s, 'svg_export'), bpy.app.version_string)"
