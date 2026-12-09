#!/usr/bin/env bash
# Life Assistant × Hermes 端到端一键连通性自检脚本

set -euo pipefail

GATEWAY_URL="${LA_GATEWAY_LOCAL_URL:-http://127.0.0.1:8000}"
HERMES_HOME="${LA_HERMES_HOME:-$HOME/.hermes}"
LA_CLI="${LA_CLI_BIN:-/usr/local/bin/la-cli}"

echo "=== 1/4 检查 FastAPI 网关健康状态 ($GATEWAY_URL/healthz) ==="
curl -fsS "$GATEWAY_URL/healthz" && echo ""

echo "=== 2/4 检查 la-cli doctor 状态 ==="
if [ -x "$LA_CLI" ]; then
  "$LA_CLI" doctor
else
  echo "警告：未找到 $LA_CLI（若为 Docker 部署请使用 docker compose exec gateway la-cli doctor）"
fi

echo "=== 3/4 检查 Hermes 技能文件 ==="
SKILL_FILE="$HERMES_HOME/skills/productivity/life-assistant/SKILL.md"
if [ -f "$SKILL_FILE" ]; then
  echo "OK: $SKILL_FILE ($(wc -l < "$SKILL_FILE") 行)"
else
  echo "未找到 $SKILL_FILE，请运行 python3 hermes/install.py"
  exit 1
fi

echo "=== 4/4 检查 Hermes 定时任务注册情况 ==="
JOBS_FILE="$HERMES_HOME/cron/jobs.json"
if [ -f "$JOBS_FILE" ]; then
  python3 - "$JOBS_FILE" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
jobs = data.get("jobs", data) if isinstance(data, dict) else data
la_jobs = [j for j in jobs if str(j.get("name", "")).startswith("生活助手-")]
print(f"已注册生活助手任务：{len(la_jobs)} 个")
for j in la_jobs:
    print(f"  - {j.get('name')} | enabled={j.get('enabled')} | deliver={str(j.get('deliver','')).split(':')[0]}")
if len(la_jobs) < 8:
    print("警告：核心任务少于 8 个，请重新运行 python3 hermes/install.py")
    sys.exit(1)
PY
else
  echo "未找到 $JOBS_FILE"
  exit 1
fi

echo "=== 全链路基础自检通过！ ==="
