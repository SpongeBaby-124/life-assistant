#!/usr/bin/env python3
"""
Life Assistant 交互式 / 一键初始化向导（零第三方依赖外仅用 PyYAML）：
自动完成单人模式全部初始化配置：
1. 生成高熵随机移动端设备 Token（dt_...）与可选跨机 Agent API Key（ak_...）；
2. 写入 config/devices.yaml（0600）、config/tenant-default-rules.yaml、config/tenants.yaml；
3. 生成 deploy/.env（如尚不存在）供 Docker Compose 一键启动；
4. 在终端直接打印可供 Android App「粘贴配置 JSON 一键导入」的单行配对 JSON。
"""

from __future__ import annotations

import argparse
import json
import os
import secrets
import shutil
import sys
from pathlib import Path
from typing import Any

import yaml

REPO_ROOT = Path(__file__).resolve().parent.parent
RULES_TEMPLATE = REPO_ROOT / "server" / "deploy" / "tenant-rules-template.yaml"


def _prompt(label: str, default: str = "") -> str:
    suffix = f" [{default}]" if default else ""
    try:
        val = input(f"{label}{suffix}: ").strip()
    except EOFError:
        val = ""
    return val or default


def initialize_workspace(
    *,
    data_root: Path,
    public_url: str,
    device_id: str = "my-phone",
    assistant_name: str = "生活助手",
    city: str = "上海",
    lat: float = 31.2304,
    lon: float = 121.4737,
    deliver_target: str = "local",
    enable_agent_api: bool = True,
    env_output: Path | None = None,
) -> dict[str, Any]:
    tenant = os.environ.get("LA_DEFAULT_TENANT", "default").strip() or "default"
    cfg_dir = data_root / "config"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    (data_root / "releases").mkdir(parents=True, exist_ok=True)

    device_token = "dt_" + secrets.token_urlsafe(32)
    agent_api_key = ("ak_" + secrets.token_urlsafe(32)) if enable_agent_api else ""

    # 1. devices.yaml（不覆盖已有设备，幂等追加或替换同 device_id）
    devices_path = cfg_dir / "devices.yaml"
    existing_devices: list[dict[str, Any]] = []
    if devices_path.is_file():
        raw_dev = yaml.safe_load(devices_path.read_text(encoding="utf-8")) or {}
        existing_devices = [dict(x) for x in (raw_dev.get("devices") or []) if isinstance(x, dict)]

    existing_same = next((d for d in existing_devices if d.get("device_id") == device_id), None)
    if existing_same is not None:
        device_token = str(existing_same.get("token") or device_token)
    else:
        existing_devices.append(
            {
                "device_id": device_id,
                "tenant": tenant,
                "mode": "full",
                "display_name": "我的手机",
                "token": device_token,
            }
        )
        devices_path.write_text(
            yaml.safe_dump({"devices": existing_devices}, allow_unicode=True, sort_keys=False),
            encoding="utf-8",
        )
        try:
            os.chmod(devices_path, 0o600)
        except OSError:
            pass

    # 2. tenant-default-rules.yaml
    rules_path = cfg_dir / f"tenant-{tenant}-rules.yaml"
    if not rules_path.is_file():
        if RULES_TEMPLATE.is_file():
            rules_data = yaml.safe_load(RULES_TEMPLATE.read_text(encoding="utf-8")) or {}
        else:
            rules_data = {"version": 8, "heartbeat_min": 30}
        rules_data["location_hint"] = city
        rules_data["assistant_name"] = assistant_name
        rules_path.write_text(
            yaml.safe_dump(rules_data, allow_unicode=True, sort_keys=False),
            encoding="utf-8",
        )

    # 3. tenants.yaml（供 hermes/install.py 使用）
    tenants_path = cfg_dir / "tenants.yaml"
    if not tenants_path.is_file():
        tenants_cfg = {
            "assistant_name": assistant_name,
            "timezone": "Asia/Shanghai",
            "tenants": [
                {
                    "id": tenant,
                    "display_name": "我",
                    "deliver_target": deliver_target,
                    "location": {"city": city, "lat": lat, "lon": lon},
                    "schedules": {
                        "morning": "0 8 * * *",
                        "evening": "30 22 * * *",
                        "weekly": "0 20 * * 0",
                        "alerts": "5,35 * * * *",
                        "inbox": "5,35 * * * *",
                        "pulse": "35 14,17 * * *",
                        "direct_fallback": "17 * * * *",
                    },
                    "extra_morning_notes": "",
                }
            ],
        }
        tenants_path.write_text(
            yaml.safe_dump(tenants_cfg, allow_unicode=True, sort_keys=False),
            encoding="utf-8",
        )
        try:
            os.chmod(tenants_path, 0o600)
        except OSError:
            pass

    # 4. 可选写入 deploy/.env（仅当不存在时创建，不覆盖用户现有配置）
    clean_url = public_url.strip().rstrip("/")
    domain_guess = ""
    if clean_url.startswith("https://"):
        host_part = clean_url[len("https://") :].split("/", 1)[0].split(":", 1)[0]
        domain_guess = host_part

    if env_output is not None and not env_output.is_file():
        env_output.parent.mkdir(parents=True, exist_ok=True)
        env_lines = [
            f"LA_HOST_DATA_DIR={data_root}",
            "LA_LISTEN_HOST=127.0.0.1",
            "LA_PORT=8000",
            f"LA_DEFAULT_TENANT={tenant}",
            f"LA_DOMAIN={domain_guess}",
            "CF_TUNNEL_TOKEN=",
            f"LA_AGENT_API_KEY={agent_api_key}",
            "LA_TRIGGER_BACKEND=none",
            "LA_DISPATCHER_ENABLED=1",
            "LA_DISPATCH_INTERVAL_SEC=30",
            "LA_WEBHOOK_URL=",
            "LA_WEBHOOK_SECRET=",
            "LA_MI_HEALTH_ENABLED=0",
        ]
        env_output.write_text("\n".join(env_lines) + "\n", encoding="utf-8")
        try:
            os.chmod(env_output, 0o600)
        except OSError:
            pass

    app_config_json = json.dumps(
        {"url": clean_url, "device_id": device_id, "token": device_token},
        ensure_ascii=False,
    )
    return {
        "ok": True,
        "data_root": str(data_root),
        "tenant": tenant,
        "device_id": device_id,
        "app_config_json": app_config_json,
        "agent_api_key": agent_api_key,
        "files": {
            "devices": str(devices_path),
            "rules": str(rules_path),
            "tenants": str(tenants_path),
            "env": str(env_output) if env_output else "",
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Life Assistant 单人自托管一键初始化向导")
    parser.add_argument("--data-root", type=Path, default=REPO_ROOT / "deploy" / "data")
    parser.add_argument("--env-file", type=Path, default=REPO_ROOT / "deploy" / ".env")
    parser.add_argument("--url", default="")
    parser.add_argument("--device-id", default="my-phone")
    parser.add_argument("--assistant-name", default="生活助手")
    parser.add_argument("--city", default="上海")
    parser.add_argument("--lat", type=float, default=31.2304)
    parser.add_argument("--lon", type=float, default=121.4737)
    parser.add_argument("--deliver", default="local")
    parser.add_argument("--no-agent-api", action="store_true")
    parser.add_argument("--non-interactive", action="store_true")
    args = parser.parse_args()

    if args.non_interactive:
        public_url = args.url or "https://1-2-3-4.sslip.io"
        device_id = args.device_id
        assistant_name = args.assistant_name
        city = args.city
        lat, lon = args.lat, args.lon
        deliver = args.deliver
        enable_agent = not args.no_agent_api
    else:
        print("=== Life Assistant 自托管快速初始化（单人默认模式）===")
        print("无域名推荐填：https://<公网IP转横杠>.sslip.io 或 Tailscale 地址（如 https://host.tailnet.ts.net）")
        public_url = _prompt("1. 手机访问本服务的完整地址（URL）", args.url or "https://1-2-3-4.sslip.io")
        device_id = _prompt("2. 手机设备标识（仅字母数字与短横线）", args.device_id)
        assistant_name = _prompt("3. 你的 AI 管家昵称", args.assistant_name)
        city = _prompt("4. 常驻城市名称（用于早报天气）", args.city)
        lat = float(_prompt("5. 城市纬度（用于免 Key Open-Meteo 天气）", str(args.lat)))
        lon = float(_prompt("6. 城市经度", str(args.lon)))
        deliver = _prompt("7. Hermes 推送目标（可先填 local，如 qqbot:<OpenID> / telegram:<ChatID>）", args.deliver)
        ans = _prompt("8. 是否生成跨机/Docker Agent API Key（方便 OpenClaw 或远程 Agent 接入）? [Y/n]", "Y")
        enable_agent = ans.lower() not in {"n", "no", "0", "false"}

    res = initialize_workspace(
        data_root=args.data_root.resolve(),
        public_url=public_url,
        device_id=device_id,
        assistant_name=assistant_name,
        city=city,
        lat=lat,
        lon=lon,
        deliver_target=deliver,
        enable_agent_api=enable_agent,
        env_output=args.env_file,
    )

    if args.non_interactive:
        print(json.dumps(res, ensure_ascii=False, indent=2))
        return 0

    print("\n✅ 初始化完成！已生成配置文件：")
    for k, v in res["files"].items():
        if v:
            print(f"  - {k}: {v}")

    print("\n📱 【复制下方单行 JSON，打开 Android App → 设置 → 粘贴配置 JSON 一键导入】：")
    print(res["app_config_json"])

    if res["agent_api_key"]:
        print("\n🤖 【跨机 / Docker Agent 接入密钥（LA_AGENT_API_KEY，请妥善保管）】：")
        print(res["agent_api_key"])

    print("\n🚀 下一步：")
    print("  1. 启动网关：cd deploy && docker compose --profile caddy up -d --build  （或其他路线见 docs/quickstart.md）")
    print("  2. 接入 AI Agent：运行 python3 hermes/install.py，或复制 prompts/AGENT_INTEGRATION_PROMPT.md 发给你的 Hermes / OpenClaw！")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
