#!/usr/bin/env python3
"""
平滑将线上 /data/life-assistant/config/tenant-*-rules.yaml 升级至最新模板（幂等、无损）：
- 100% 保留原有 wifi_map / bt_map / car_bt_names / geofences / ad_keywords / app_categories；
- 合并补齐最新白名单、通知正向门控词表与默认配置项。
"""

from __future__ import annotations

import argparse
import os
import shutil
from pathlib import Path
from typing import Any

import yaml

DEFAULT_TEMPLATE_PATH = Path(__file__).resolve().parent / "tenant-rules-template.yaml"
DEFAULT_CONFIG_DIR = Path(os.environ.get("LA_DATA_ROOT", "/data/life-assistant")) / "config"


def _merge_unique(existing: list[str] | None, additions: list[str] | None) -> list[str]:
    result: list[str] = []
    seen: set[str] = set()
    for item in (existing or []) + (additions or []):
        s = str(item)
        if s and s not in seen:
            seen.add(s)
            result.append(s)
    return result


def upgrade_one(tenant: str, template: dict[str, Any], cfg_dir: Path) -> str:
    target = cfg_dir / f"tenant-{tenant}-rules.yaml"
    if not target.exists():
        data = yaml.safe_load(yaml.safe_dump(template, allow_unicode=True))
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(yaml.safe_dump(data, allow_unicode=True, sort_keys=False), encoding="utf-8")
        return f"created {target} (v{data['version']})"

    cur = yaml.safe_load(target.read_text(encoding="utf-8")) or {}
    old_ver = int(cur.get("version") or 1)
    backup = cfg_dir / f"tenant-{tenant}-rules.yaml.bak-v{old_ver}"
    if not backup.exists():
        shutil.copy2(target, backup)

    tpl_ver = int(template.get("version") or 8)
    cur["version"] = max(old_ver, tpl_ver)
    cur.setdefault("location_hint", "")
    cur.setdefault("max_daily_nudges", int(template.get("max_daily_nudges") or 4))
    cur.setdefault("care_radar_enabled", True)

    tpl_wl = template.get("notification_whitelist") or {}
    cur_wl = cur.get("notification_whitelist") or {}
    if not isinstance(cur_wl, dict):
        cur_wl = {}
    for cat in ("trip", "parcel", "takeout", "shopping", "lifestyle", "health"):
        cur_wl[cat] = _merge_unique(cur_wl.get(cat), tpl_wl.get(cat))
    cur["notification_whitelist"] = cur_wl

    tpl_gate = template.get("notification_gate") or {}
    cur_gate = cur.get("notification_gate") or {}
    if not isinstance(cur_gate, dict):
        cur_gate = {}
    for field in ("shopping_include", "takeout_include", "lifestyle_include", "shopping_exclude", "universal_include"):
        cur_gate[field] = _merge_unique(cur_gate.get(field), tpl_gate.get(field))
    cur_gate.setdefault("universal_parcel_fallback", True)
    cur["notification_gate"] = cur_gate

    cur["ad_keywords"] = _merge_unique(cur.get("ad_keywords"), template.get("ad_keywords"))
    target.write_text(yaml.safe_dump(cur, allow_unicode=True, sort_keys=False), encoding="utf-8")
    return f"upgraded {target}: v{old_ver} -> v{cur['version']}"


def _discover_tenants(cfg_dir: Path) -> list[str]:
    found: set[str] = set()
    devices_file = cfg_dir / "devices.yaml"
    if devices_file.is_file():
        raw = yaml.safe_load(devices_file.read_text(encoding="utf-8")) or {}
        for item in raw.get("devices") or []:
            t = str(item.get("tenant") or "").strip()
            if t:
                found.add(t)
    for p in cfg_dir.glob("tenant-*-rules.yaml"):
        stem = p.name
        if stem.startswith("tenant-") and stem.endswith("-rules.yaml"):
            t = stem[len("tenant-") : -len("-rules.yaml")]
            if t:
                found.add(t)
    if not found:
        found.add(os.environ.get("LA_DEFAULT_TENANT", "default").strip() or "default")
    return sorted(found)


def main() -> int:
    parser = argparse.ArgumentParser(description="幂等升级租户规则 YAML 至最新模板")
    parser.add_argument("--template", type=Path, default=DEFAULT_TEMPLATE_PATH)
    parser.add_argument("--config-dir", type=Path, default=DEFAULT_CONFIG_DIR)
    parser.add_argument("--tenants", default="", help="逗号分隔租户 ID；留空自动发现")
    args = parser.parse_args()

    template = yaml.safe_load(args.template.read_text(encoding="utf-8")) or {}
    tenants = [t.strip() for t in args.tenants.split(",") if t.strip()] or _discover_tenants(args.config_dir)
    for tenant in tenants:
        print(upgrade_one(tenant, template, args.config_dir))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
