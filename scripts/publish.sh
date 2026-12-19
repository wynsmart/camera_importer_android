#!/bin/bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${ROOT_DIR}"
# shellcheck source=/dev/null
source "${ROOT_DIR}/scripts/env.sh"

export PATH="${HOME}/.local/bin:/opt/homebrew/bin:/usr/local/bin:${PATH}"

VERSION_FILE="${ROOT_DIR}/version.properties"
TEMPLATE="${ROOT_DIR}/docs/RELEASE_NOTES_TEMPLATE.md"

CURRENT_VERSION="$(sed -n 's/^VERSION_NAME=//p' "${VERSION_FILE}" | tr -d '[:space:]')"
CURRENT_CODE="$(sed -n 's/^VERSION_CODE=//p' "${VERSION_FILE}" | tr -d '[:space:]')"
if [ -z "${CURRENT_VERSION}" ] || [ -z "${CURRENT_CODE}" ]; then
    echo "❌ 无法读取 version.properties"
    exit 1
fi

echo "========================================="
echo "  Camera Importer Android 发布助手"
echo "  当前版本: v${CURRENT_VERSION} (code ${CURRENT_CODE})"
echo "========================================="

NEW_VERSION="${PUBLISH_VERSION:-${1:-}}"
if [ -z "${NEW_VERSION}" ]; then
    if [ ! -t 0 ]; then
        echo "❌ 非交互模式请传入版本号，或设置 PUBLISH_VERSION=x.y.z"
        exit 1
    fi
    read -r -p "请输入新版本号（如 0.2.0，直接回车取消）: " NEW_VERSION || true
fi
NEW_VERSION="${NEW_VERSION#v}"
if [ -z "${NEW_VERSION}" ]; then
    echo "已取消。"
    exit 1
fi
if ! [[ "${NEW_VERSION}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "❌ 版本号格式必须为 x.y.z（例如 0.2.0）"
    exit 1
fi

if ! python3 - "${CURRENT_VERSION}" "${NEW_VERSION}" <<'PY'
import sys
current = tuple(int(x) for x in sys.argv[1].split('.'))
new = tuple(int(x) for x in sys.argv[2].split('.'))
sys.exit(0 if new >= current else 1)
PY
then
    echo "❌ 新版本 v${NEW_VERSION} 必须大于或等于当前版本 v${CURRENT_VERSION}"
    exit 1
fi

if [ "${NEW_VERSION}" = "${CURRENT_VERSION}" ]; then
    NEXT_CODE="${CURRENT_CODE}"
else
    NEXT_CODE="$((CURRENT_CODE + 1))"
fi

TAG="v${NEW_VERSION}"
NOTES_FILE="${ROOT_DIR}/docs/RELEASE_NOTES_${TAG}.md"
APK="${ROOT_DIR}/dist/CameraImporterAndroid_${NEW_VERSION}.apk"
SHA_FILE="${APK}.sha256"

if ! command -v gh >/dev/null 2>&1; then
    echo "❌ 未检测到 gh，请先执行：brew install gh"
    exit 1
fi
if ! gh auth status >/dev/null 2>&1; then
    echo "❌ GitHub CLI 未登录，请先执行：gh auth login"
    exit 1
fi
if ! git remote get-url origin >/dev/null 2>&1; then
    echo "❌ 当前仓库没有 origin，请先创建并关联 GitHub 仓库"
    exit 1
fi
REPO_SLUG="$(gh repo view --json nameWithOwner -q .nameWithOwner 2>/dev/null || true)"
if [ -z "${REPO_SLUG}" ]; then
    echo "❌ 无法访问当前 GitHub 仓库，请检查 gh 登录状态与 git remote"
    exit 1
fi
echo "   目标仓库: ${REPO_SLUG}"

if git rev-parse -q --verify "refs/tags/${TAG}" >/dev/null; then
    echo "❌ 本地已存在 tag ${TAG}，请换一个更高的版本号"
    exit 1
fi
if git ls-remote --tags origin "refs/tags/${TAG}" 2>/dev/null | grep -q "${TAG}"; then
    echo "❌ 远端已存在 tag ${TAG}，请换一个更高的版本号"
    exit 1
fi
if gh release view "${TAG}" >/dev/null 2>&1; then
    echo "❌ GitHub Release ${TAG} 已存在，请换一个更高的版本号"
    exit 1
fi

if [ "${NEW_VERSION}" != "${CURRENT_VERSION}" ]; then
    python3 - "${VERSION_FILE}" "${NEW_VERSION}" "${NEXT_CODE}" <<'PY'
import re
import sys

path, version, code = sys.argv[1], sys.argv[2], sys.argv[3]
with open(path, encoding='utf-8') as f:
    text = f.read()
text = re.sub(r'(?m)^VERSION_NAME=.*$', f'VERSION_NAME={version}', text)
text = re.sub(r'(?m)^VERSION_CODE=.*$', f'VERSION_CODE={code}', text)
with open(path, 'w', encoding='utf-8') as f:
    f.write(text)
PY
    echo "✏️ 版本号已更新: v${CURRENT_VERSION} (${CURRENT_CODE}) -> v${NEW_VERSION} (${NEXT_CODE})"
else
    echo "ℹ️ 使用当前版本 v${NEW_VERSION} 发布"
fi

if [ -f "${NOTES_FILE}" ]; then
    echo "📄 使用已有 Release Notes: ${NOTES_FILE}"
else
    if [ ! -f "${TEMPLATE}" ]; then
        echo "❌ 缺少 Release Notes 模板: ${TEMPLATE}"
        exit 1
    fi
    PREV_TAG="$(git describe --tags --abbrev=0 2>/dev/null || true)"
    if [ -n "${PREV_TAG}" ]; then
        RANGE="${PREV_TAG}..HEAD"
        echo "📝 根据提交生成 Release Notes（${RANGE}）"
    else
        RANGE=""
        echo "📝 根据全部提交生成 Release Notes（暂无历史 tag）"
    fi
    CHANGES="$(git log ${RANGE} --no-merges --pretty=format:'- %s (%h)' -n 50)"
    if [ -z "${CHANGES}" ]; then
        CHANGES="- 初始版本"
    fi
    VERSION="${NEW_VERSION}" CHANGES="${CHANGES}" python3 - "${TEMPLATE}" "${NOTES_FILE}" <<'PY'
import os
import sys

template, output = sys.argv[1], sys.argv[2]
with open(template, encoding='utf-8') as f:
    content = f.read()
content = content.replace('{{VERSION}}', os.environ['VERSION'])
content = content.replace('{{CHANGES}}', os.environ['CHANGES'])
with open(output, 'w', encoding='utf-8') as f:
    f.write(content)
PY
    echo "📄 已生成: ${NOTES_FILE}"
fi

echo ""
echo "版本: v${CURRENT_VERSION} -> v${NEW_VERSION}"
echo "当前分支: $(git rev-parse --abbrev-ref HEAD)"
echo "Release Notes: ${NOTES_FILE}"
echo "  如需修改说明，请先编辑该文件，再回到这里继续。"
echo "将提交以下改动："
git status --short
if [ "${ASSUME_YES:-}" != "1" ]; then
    if [ ! -t 0 ]; then
        echo "❌ 非交互模式请设置 ASSUME_YES=1"
        exit 1
    fi
    read -r -p "继续提交、构建并发布 ${TAG}? (Y/n): " CONFIRM || true
    case "${CONFIRM}" in
        n|N|no|NO)
            echo "已取消（版本号与 Release Notes 已更新，可手动处理）"
            exit 1
            ;;
    esac
fi

git add -A
if git diff --cached --quiet; then
    echo "ℹ️ 没有需要提交的改动"
else
    git commit -m "release: ${TAG}"
fi

if ! git push origin HEAD; then
    echo "❌ 推送提交失败"
    exit 1
fi

if ! CI=1 "${ROOT_DIR}/scripts/build-release.sh"; then
    echo "❌ 构建失败。版本号已提交但尚未发布，可修复后重试发布。"
    exit 1
fi
if [ ! -f "${APK}" ] || [ ! -f "${SHA_FILE}" ]; then
    echo "❌ 构建产物缺失：${APK} 或 ${SHA_FILE}"
    exit 1
fi

if ! git tag -a "${TAG}" -m "Camera Importer Android ${NEW_VERSION}"; then
    echo "❌ 创建 tag ${TAG} 失败"
    exit 1
fi
if ! git push origin "${TAG}"; then
    echo "❌ 推送 tag ${TAG} 失败"
    exit 1
fi

if ! gh release create "${TAG}" "${APK}" "${SHA_FILE}" \
    --title "Camera Importer Android ${NEW_VERSION}" \
    --notes-file "${NOTES_FILE}" \
    --latest; then
    echo "❌ 创建 GitHub Release 失败。tag 已推送，可手动重试："
    echo "   gh release create ${TAG} \"${APK}\" \"${SHA_FILE}\" --notes-file \"${NOTES_FILE}\" --latest"
    exit 1
fi

echo ""
echo "✅ 发布完成: ${TAG}"
gh release view "${TAG}" --json url -q .url 2>/dev/null || true
