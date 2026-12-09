#!/usr/bin/env python3
"""
Life Assistant 统一 Hermes 任务执行器（零第三方依赖）：
承接全部 8 类核心任务（alerts / inbox / followup_direct / followup_think /
brief_morning / brief_evening / brief_weekly / pulse），彻底消除重复胶水脚本。
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any


def _resolve_la_cli() -> list[str]:
    env_bin = os.environ.get("LA_CLI_BIN", "").strip()
    if env_bin:
        return [env_bin]
    which = shutil.which("la-cli")
    if which:
        return [which]
    local_cli = Path("/usr/local/bin/la-cli")
    if local_cli.is_file():
        return [str(local_cli)]
    # 开发/仓库内直接运行兜底
    repo_cli = Path(__file__).resolve().parents[2] / "server" / "cli" / "la_cli.py"
    if repo_cli.is_file():
        return [sys.executable, str(repo_cli)]
    return ["la-cli"]


def _run_capture(cmd: list[str], timeout: int = 45) -> tuple[int, str]:
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
        return res.returncode, res.stdout.strip()
    except Exception as exc:
        return 1, f"COMMAND_ERROR: {exc}"


def _run_passthrough(cmd: list[str]) -> int:
    res = subprocess.run(cmd, text=True)
    return res.returncode


def _load_tenant_meta(tenant: str, config_path: Path | None) -> dict[str, Any]:
    if config_path is None or not config_path.is_file():
        return {}
    try:
        import yaml  # type: ignore

        raw = yaml.safe_load(config_path.read_text(encoding="utf-8")) or {}
        for item in raw.get("tenants") or []:
            if isinstance(item, dict) and str(item.get("id") or "").strip() == tenant:
                return item
    except Exception:
        pass
    return {}


def main() -> int:
    parser = argparse.ArgumentParser(description="Life Assistant 统一 Hermes 定时任务脚本入口")
    parser.add_argument(
        "task",
        choices=[
            "alerts",
            "inbox",
            "followup_direct",
            "followup_think",
            "brief_morning",
            "brief_evening",
            "brief_weekly",
            "pulse",
        ],
    )
    parser.add_argument("--tenant", default=os.environ.get("LA_DEFAULT_TENANT", "default"))
    parser.add_argument("--data-root", default=os.environ.get("LA_DATA_ROOT", ""))
    parser.add_argument("--tenants-config", default=os.environ.get("LA_TENANTS_CONFIG", ""))
    parser.add_argument("--city", default="")
    parser.add_argument("--lat", type=float, default=None)
    parser.add_argument("--lon", type=float, default=None)
    parser.add_argument("--timezone", default=os.environ.get("LA_TIMEZONE", "Asia/Shanghai"))
    parser.add_argument("--extra-note", default="")
    args = parser.parse_args()

    cli = _resolve_la_cli()
    if args.data_root:
        cli = [*cli, "--data-root", args.data_root]
    tenant = (args.tenant or "default").strip() or "default"

    if args.task == "alerts":
        return _run_passthrough([*cli, "check", "alerts", "--tenant", tenant])
    if args.task == "inbox":
        return _run_passthrough([*cli, "inbox", "list", "--tenant", tenant, "--stable"])
    if args.task == "followup_direct":
        return _run_passthrough([*cli, "followup", "dispatch", "--tenant", tenant, "--mode", "direct"])
    if args.task == "followup_think":
        return _run_passthrough([*cli, "followup", "dispatch", "--tenant", tenant, "--mode", "think"])
    if args.task == "brief_weekly":
        return _run_passthrough([*cli, "context", "brief", "--tenant", tenant, "--type", "weekly"])
    if args.task == "pulse":
        return _run_passthrough([*cli, "context", "brief", "--tenant", tenant, "--type", "pulse"])

    if args.task == "brief_evening":
        _, brief = _run_capture([*cli, "context", "brief", "--tenant", tenant, "--type", "evening"])
        _, parcels = _run_capture([*cli, "parcel", "list", "--tenant", tenant])
        print("=== EVENING_JSON ===")
        print(brief or "LIFE_DATA_UNAVAILABLE")
        print("=== PARCELS ===")
        print(parcels or "PARCEL_DATA_UNAVAILABLE")
        return 0

    if args.task == "brief_morning":
        cfg_path = Path(args.tenants_config) if args.tenants_config else None
        meta = _load_tenant_meta(tenant, cfg_path)
        loc = meta.get("location") if isinstance(meta.get("location"), dict) else {}
        city = args.city or str(loc.get("city") or "").strip()
        lat = args.lat if args.lat is not None else loc.get("lat")
        lon = args.lon if args.lon is not None else loc.get("lon")
        extra_note = args.extra_note or str(meta.get("extra_morning_notes") or "").strip()

        weather_out = "WEATHER_DATA_UNAVAILABLE (未配置经纬度)"
        weather_script = Path(__file__).resolve().parent / "weather_open_meteo.py"
        if lat is not None and lon is not None and weather_script.is_file():
            _, w = _run_capture(
                [
                    sys.executable,
                    str(weather_script),
                    "--city",
                    city or "当前城市",
                    "--lat",
                    str(lat),
                    "--lon",
                    str(lon),
                    "--timezone",
                    args.timezone,
                ]
            )
            weather_out = w or "WEATHER_DATA_UNAVAILABLE"

        _, life = _run_capture([*cli, "context", "brief", "--tenant", tenant, "--type", "morning"])
        print("=== WEATHER ===")
        print(weather_out)
        print("=== LIFE_ASSISTANT_JSON ===")
        print(life or "LIFE_DATA_UNAVAILABLE")
        if extra_note:
            print("=== EXTRA REMINDERS ===")
            print(extra_note)
        return 0

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
