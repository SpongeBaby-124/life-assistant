#!/usr/bin/env bash
# 兼容入口：转调新版声明式 Hermes 全量安装器（hermes/install.py）
# 详见项目根目录 hermes/README.md

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
INSTALLER="$REPO_ROOT/hermes/install.py"

if [ ! -f "$INSTALLER" ]; then
  echo "未找到 $INSTALLER，请确保使用完整仓库目录执行。" >&2
  exit 1
fi

exec python3 "$INSTALLER" "$@"
