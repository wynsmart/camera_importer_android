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
