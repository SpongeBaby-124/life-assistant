#!/usr/bin/env bash
# Life Assistant Android 客户端一键打包并发布至自建服务器（Linux / macOS）
# 使用前请复制 .env.publish.example 为根目录 .env.publish 并填写 LA_PUBLISH_HOST。

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ANDROID_DIR="$PROJECT_ROOT/android-collector"
GRADLE_FILE="$ANDROID_DIR/app/build.gradle.kts"
RELEASE_APK="$ANDROID_DIR/app/build/outputs/apk/release/app-release.apk"

if [ -f "$PROJECT_ROOT/.env.publish" ]; then
  set -a
  # shellcheck disable=SC1091
  source "$PROJECT_ROOT/.env.publish"
  set +a
fi

SERVER_HOST="${LA_PUBLISH_HOST:-}"
REMOTE_DIR="${LA_PUBLISH_RELEASES_DIR:-/data/life-assistant/releases}"
NOTES="${1:-常规优化与问题修复}"

if [ -z "$SERVER_HOST" ]; then
  echo "错误：未设置 LA_PUBLISH_HOST，请在根目录 .env.publish 或环境变量中配置。" >&2
  exit 1
fi

CUR_CODE="$(grep -E 'versionCode\s*=' "$GRADLE_FILE" | head -n1 | sed -E 's/[^0-9]*([0-9]+).*/\1/')"
CUR_NAME="$(grep -E 'versionName\s*=' "$GRADLE_FILE" | head -n1 | sed -E 's/.*"([^"]+)".*/\1/')"

echo "[步骤 1/3] 构建 Release APK: v${CUR_NAME} (${CUR_CODE})"
(cd "$ANDROID_DIR" && ./gradlew :app:assembleRelease --console=plain)

if [ ! -f "$RELEASE_APK" ]; then
  echo "错误：未找到 $RELEASE_APK（请检查 android-collector/keystore.properties）" >&2
  exit 1
fi

SIZE_BYTES="$(wc -c < "$RELEASE_APK" | tr -d ' ')"
SHA256="$(sha256sum "$RELEASE_APK" | awk '{print $1}')"
APK_NAME="life-assistant-v${CUR_NAME}-${CUR_CODE}.apk"
PUBLISHED_AT="$(date -Iseconds)"

TMP_MANIFEST="$(mktemp)"
trap 'rm -f "$TMP_MANIFEST"' EXIT

python3 - "$TMP_MANIFEST" "$CUR_CODE" "$CUR_NAME" "$APK_NAME" "$SIZE_BYTES" "$SHA256" "$NOTES" "$PUBLISHED_AT" <<'PY'
import json, sys
out, code, name, fname, size, sha, notes, pub = sys.argv[1:]
with open(out, "w", encoding="utf-8") as f:
    json.dump({
        "version_code": int(code),
        "version_name": name,
        "filename": fname,
        "size_bytes": int(size),
        "sha256": sha,
        "changelog": notes.strip(),
        "published_at": pub,
        "force": False,
        "min_supported_code": 0,
    }, f, ensure_ascii=False, indent=2)
PY

echo "[步骤 2/3] 上传 $APK_NAME ($SIZE_BYTES bytes) 至 ${SERVER_HOST}:${REMOTE_DIR}"
ssh -o BatchMode=yes -o ConnectTimeout=15 "$SERVER_HOST" "mkdir -p '$REMOTE_DIR' && chmod 755 '$REMOTE_DIR'"
scp -o BatchMode=yes -o ConnectTimeout=15 "$RELEASE_APK" "${SERVER_HOST}:${REMOTE_DIR}/${APK_NAME}.tmp"
scp -o BatchMode=yes -o ConnectTimeout=15 "$TMP_MANIFEST" "${SERVER_HOST}:${REMOTE_DIR}/latest.json.tmp"

echo "[步骤 3/3] 远端原子切换并清理多余历史包..."
ssh -o BatchMode=yes -o ConnectTimeout=15 "$SERVER_HOST" "set -euo pipefail; cd '$REMOTE_DIR'; mv -f '${APK_NAME}.tmp' '${APK_NAME}'; chmod 644 '${APK_NAME}'; mv -f 'latest.json.tmp' 'latest.json'; chmod 644 'latest.json'; ls -t life-assistant-*.apk 2>/dev/null | tail -n +3 | xargs -r rm -f; ls -lh '$REMOTE_DIR'"

echo "[发布成功] v${CUR_NAME} (${CUR_CODE}) 已上线！"
