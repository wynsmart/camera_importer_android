#!/bin/bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${ROOT_DIR}"
# shellcheck source=/dev/null
source "${ROOT_DIR}/scripts/env.sh"

STORE_DIR="${HOME}/.android/keystores"
STORE_FILE="${STORE_DIR}/camera_importer_android_release.jks"
PROPS="${ROOT_DIR}/keystore.properties"

if [ -f "${STORE_FILE}" ] || [ -f "${PROPS}" ]; then
    echo "签名文件已存在，为避免破坏已有签名，本次不会覆盖："
    echo "  ${STORE_FILE}"
    echo "  ${PROPS}"
    exit 1
fi

if ! command -v keytool >/dev/null 2>&1; then
    echo "❌ 未找到 keytool，请确认 JDK 17 已安装"
    exit 1
fi

mkdir -p "${STORE_DIR}"
PASSWORD="$(openssl rand -hex 24)"
keytool -genkeypair -v \
    -keystore "${STORE_FILE}" \
    -storetype PKCS12 \
    -alias camera-importer \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -storepass "${PASSWORD}" \
    -keypass "${PASSWORD}" \
    -dname "CN=Camera Importer, OU=Android, O=wynsmart, C=CN" >/dev/null

cat > "${PROPS}" <<PROPSEOF
storeFile=${STORE_FILE}
storePassword=${PASSWORD}
keyAlias=camera-importer
keyPassword=${PASSWORD}
PROPSEOF

chmod 600 "${STORE_FILE}" "${PROPS}"

echo "✅ 已生成发布签名"
echo "   Keystore: ${STORE_FILE}"
echo "   凭据文件: ${PROPS}"
echo "⚠️ 请立刻备份这两个文件。丢失 keystore 后，已安装用户将无法通过应用内更新升级。"
