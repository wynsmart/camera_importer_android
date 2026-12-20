#!/bin/bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${ROOT_DIR}"
# shellcheck source=/dev/null
source "${ROOT_DIR}/scripts/env.sh"

VERSION="$(sed -n 's/^VERSION_NAME=//p' version.properties | tr -d '[:space:]')"
if [ -z "${VERSION}" ]; then
    echo "❌ 无法从 version.properties 读取 VERSION_NAME"
    exit 1
fi

if [ ! -f "${ROOT_DIR}/keystore.properties" ]; then
    echo "❌ 缺少 keystore.properties，请先运行 ./scripts/setup-signing.sh"
    exit 1
fi

RSYNC_BIN="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a/librsync.so"
RSYNC_SHA="3025fcc55cfdcc0deed0e1b32baf74cdf776f9848282f4998a45e3e23bd80750"
if [ ! -f "${RSYNC_BIN}" ]; then
    echo "❌ 缺少内置 rsync: ${RSYNC_BIN}"
    exit 1
fi
ACTUAL_SHA="$(shasum -a 256 "${RSYNC_BIN}" | awk '{print $1}')"
if [ "${ACTUAL_SHA}" != "${RSYNC_SHA}" ]; then
    echo "❌ 内置 rsync 校验失败"
    echo "   期望: ${RSYNC_SHA}"
    echo "   实际: ${ACTUAL_SHA}"
    exit 1
fi
echo "✅ 内置 rsync 校验通过"

echo "🔨 构建 Camera Importer Android v${VERSION} ..."
./gradlew --no-daemon clean assembleRelease

APK_SRC="${ROOT_DIR}/app/build/outputs/apk/release/app-release.apk"
if [ ! -f "${APK_SRC}" ]; then
    echo "❌ 未找到 APK: ${APK_SRC}"
    exit 1
fi

APKSIGNER="$(ls "${ANDROID_HOME}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 | tr -d '\n' || true)"
if [ -n "${APKSIGNER}" ] && [ -x "${APKSIGNER}" ]; then
    "${APKSIGNER}" verify --print-certs "${APK_SRC}" >/dev/null
    echo "🔐 APK 签名校验通过"
else
    echo "⚠️ 未找到 apksigner，跳过签名校验"
fi

DIST_DIR="${ROOT_DIR}/dist"
OUTPUT_APK="${DIST_DIR}/CameraImporterAndroid_${VERSION}.apk"
OUTPUT_SHA="${OUTPUT_APK}.sha256"
mkdir -p "${DIST_DIR}"
rm -f "${OUTPUT_APK}" "${OUTPUT_SHA}"
cp "${APK_SRC}" "${OUTPUT_APK}"
( cd "${DIST_DIR}" && shasum -a 256 "$(basename "${OUTPUT_APK}")" > "$(basename "${OUTPUT_SHA}")" )

echo "✅ 构建完成"
echo "   APK: ${OUTPUT_APK}"
echo "   SHA: ${OUTPUT_SHA}"
