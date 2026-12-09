"""配置加载模块：支持设备鉴权表与每租户规则表的热重载（按文件 mtime）。"""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import yaml

DATA_ROOT = Path(os.environ.get("LA_DATA_ROOT", "/data/life-assistant"))
CONFIG_DIR = DATA_ROOT / "config"
DEFAULT_TENANT_FALLBACK = "default"


def get_default_tenant() -> str:
    """读取单人默认租户标识（未配置时回退为 default，不影响多租户显式传参）。"""
    raw = os.environ.get("LA_DEFAULT_TENANT", DEFAULT_TENANT_FALLBACK).strip()
    if raw and raw.replace("-", "").replace("_", "").isalnum():
        return raw
    return DEFAULT_TENANT_FALLBACK


def is_mi_health_enabled() -> bool:
    """实验性小米运动健康云端同步总开关（开源默认关闭，需显式设置 LA_MI_HEALTH_ENABLED=1）。"""
    return os.environ.get("LA_MI_HEALTH_ENABLED", "0").strip().lower() in {"1", "true", "yes", "on"}


@dataclass(frozen=True)
class DeviceAuth:
    """单台设备的鉴权与归属信息。"""

    device_id: str
    tenant: str
    mode: str  # "full" | "shared"
    display_name: str = ""


@dataclass
class GeofencePlace:
    """地理围栏地点定义（仅保存在服务器规则层，不下发到云端大模型）。"""

    id: str
    label: str
    lat: float
    lng: float
    radius_m: float = 150.0


@dataclass
class NotificationGateConfig:
    """下发给手机端的购物/外卖/全生活正向门控与全 App 兜底配置（热更新生效）。"""

    shopping_include: list[str] = field(default_factory=list)
    takeout_include: list[str] = field(default_factory=list)
    lifestyle_include: list[str] = field(default_factory=list)
    shopping_exclude: list[str] = field(default_factory=list)
    universal_parcel_fallback: bool = True
    universal_include: list[str] = field(default_factory=list)


@dataclass
class TenantRules:
    """单个租户的规则配置（Wi-Fi/蓝牙标签、地理围栏、通知白名单、门控词表、广告词与 App 分类）。"""

    version: int = 1
    heartbeat_min: int = 15
    wifi_map: dict[str, str] = field(default_factory=dict)  # SSID -> label (home/office)
    bt_map: dict[str, str] = field(default_factory=dict)  # 蓝牙名 -> label (car/earphone)
    car_bt_names: list[str] = field(default_factory=list)
    geofences: list[GeofencePlace] = field(default_factory=list)
    notification_whitelist: dict[str, list[str]] = field(
        default_factory=lambda: {
            "trip": [],
            "parcel": [],
            "takeout": [],
            "shopping": [],
            "lifestyle": [],
            "health": [],
        }
    )
    notification_gate: NotificationGateConfig = field(default_factory=NotificationGateConfig)
    ad_keywords: list[str] = field(default_factory=list)
    app_categories: dict[str, str] = field(default_factory=dict)  # package -> 类别中文名
    quiet_hours: tuple[int, int] = (23, 7)  # (开始小时, 结束小时)
    offline_alert_minutes: int = 60
    location_hint: str = ""  # 常驻城市/区域提示（如 上海静安 / 北京海淀），供合体晨报查询本地天气
    assistant_name: str = ""  # 可选自定义助手昵称（为空时客户端默认显示“生活助手”）
    max_daily_nudges: int = 4  # 每日非 P0 主动打扰上限（不含固定早晚报）
    care_radar_enabled: bool = True  # 状态关怀雷达开关（连续熬夜/周末久坐低频关怀）

    def to_remote_config(
        self,
        mode: str,
        *,
        mi_health_enabled: bool | None = None,
    ) -> dict[str, Any]:
        """转换为下发给 Android App 的 GET /v1/config JSON（严格对齐 RemoteConfig.kt）。"""
        mi_on = is_mi_health_enabled() if mi_health_enabled is None else bool(mi_health_enabled)
        return {
            "version": self.version,
            "heartbeat_min": self.heartbeat_min,
            "mode": mode,
            "assistant_name": self.assistant_name or "生活助手",
            "features": {
                "mi_health": mi_on,
            },
            "known_wifi_ssids": list(self.wifi_map.keys()),
            "car_bt_names": list(self.car_bt_names),
            "notification_whitelist": {
                "trip": list(self.notification_whitelist.get("trip", [])),
                "parcel": list(self.notification_whitelist.get("parcel", [])),
                "takeout": list(self.notification_whitelist.get("takeout", [])),
                "shopping": list(self.notification_whitelist.get("shopping", [])),
                "lifestyle": list(self.notification_whitelist.get("lifestyle", [])),
                "health": list(self.notification_whitelist.get("health", [])),
            },
            "notification_gate": {
                "shopping_include": list(self.notification_gate.shopping_include),
                "takeout_include": list(self.notification_gate.takeout_include),
                "lifestyle_include": list(self.notification_gate.lifestyle_include),
                "shopping_exclude": list(self.notification_gate.shopping_exclude),
                "universal_parcel_fallback": bool(self.notification_gate.universal_parcel_fallback),
                "universal_include": list(self.notification_gate.universal_include),
            },
        }


class ConfigManager:
    """带 mtime 缓存的配置管理器，修改 YAML 后无需重启接入服务即可生效。"""

    def __init__(self, data_root: Path | None = None) -> None:
        self.data_root = data_root or DATA_ROOT
        self.config_dir = self.data_root / "config"
        self._devices_mtime: float = -1.0
        self._devices_by_token: dict[str, DeviceAuth] = {}
        self._rules_cache: dict[str, tuple[float, TenantRules]] = {}

    def tenant_dir(self, tenant: str) -> Path:
        """返回指定租户的隔离根目录。"""
        if not tenant or not tenant.replace("-", "").replace("_", "").isalnum():
            raise ValueError(f"非法租户标识: {tenant}")
        path = self.data_root / f"tenant-{tenant}"
        path.mkdir(parents=True, exist_ok=True)
        return path

    def tenant_db_path(self, tenant: str) -> Path:
        """返回指定租户独立的 SQLite 数据库路径。"""
        return self.tenant_dir(tenant) / "events.db"

    def tenant_inbox_dir(self, tenant: str) -> Path:
        """返回指定租户的待办照片收件箱目录。"""
        path = self.tenant_dir(tenant) / "inbox"
        path.mkdir(parents=True, exist_ok=True)
        return path

    def releases_dir(self) -> Path:
        """返回客户端 APK 线上发布目录（存放 latest.json 与最新签名 APK）。"""
        return self.data_root / "releases"

    def authenticate(self, token: str, device_id: str | None) -> DeviceAuth | None:
        """校验 Bearer Token 与 X-Device-Id（若提供）是否匹配。"""
        self._reload_devices_if_needed()
        auth = self._devices_by_token.get(token)
        if auth is None:
            return None
        if device_id and auth.device_id != device_id:
            return None
        return auth

    def list_tenants(self) -> list[str]:
        """列出已配置的所有租户标识。"""
        self._reload_devices_if_needed()
        return sorted({d.tenant for d in self._devices_by_token.values()})

    def get_rules(self, tenant: str) -> TenantRules:
        """读取并缓存指定租户的规则配置。"""
        path = self.config_dir / f"tenant-{tenant}-rules.yaml"
        if not path.exists():
            return TenantRules()
        mtime = path.stat().st_mtime
        cached = self._rules_cache.get(tenant)
        if cached is not None and cached[0] == mtime:
            return cached[1]

        raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
        geofences: list[GeofencePlace] = []
        for item in raw.get("geofences", []) or []:
            try:
                geofences.append(
                    GeofencePlace(
                        id=str(item["id"]),
                        label=str(item.get("label", item["id"])),
                        lat=float(item["lat"]),
                        lng=float(item["lng"]),
                        radius_m=float(item.get("radius_m", 150.0)),
                    )
                )
            except (KeyError, TypeError, ValueError):
                continue

        wl_raw = raw.get("notification_whitelist") or {}
        whitelist = {
            "trip": [str(x) for x in (wl_raw.get("trip") or [])],
            "parcel": [str(x) for x in (wl_raw.get("parcel") or [])],
            "takeout": [str(x) for x in (wl_raw.get("takeout") or [])],
            "shopping": [str(x) for x in (wl_raw.get("shopping") or [])],
            "lifestyle": [str(x) for x in (wl_raw.get("lifestyle") or [])],
            "health": [str(x) for x in (wl_raw.get("health") or [])],
        }
        gate_raw = raw.get("notification_gate") or {}
        gate = NotificationGateConfig(
            shopping_include=[str(x) for x in (gate_raw.get("shopping_include") or [])],
            takeout_include=[str(x) for x in (gate_raw.get("takeout_include") or [])],
            lifestyle_include=[str(x) for x in (gate_raw.get("lifestyle_include") or [])],
            shopping_exclude=[str(x) for x in (gate_raw.get("shopping_exclude") or [])],
            universal_parcel_fallback=bool(gate_raw.get("universal_parcel_fallback", True)),
            universal_include=[str(x) for x in (gate_raw.get("universal_include") or [])],
        )
        qh = raw.get("quiet_hours") or [23, 7]
        quiet_hours = (int(qh[0]), int(qh[1])) if len(qh) == 2 else (23, 7)

        rules = TenantRules(
            version=int(raw.get("version", 1)),
            heartbeat_min=int(raw.get("heartbeat_min", 15)),
            wifi_map={str(k): str(v) for k, v in (raw.get("wifi_map") or {}).items()},
            bt_map={str(k): str(v) for k, v in (raw.get("bt_map") or {}).items()},
            car_bt_names=[str(x) for x in (raw.get("car_bt_names") or [])],
            geofences=geofences,
            notification_whitelist=whitelist,
            notification_gate=gate,
            ad_keywords=[str(x) for x in (raw.get("ad_keywords") or [])],
            app_categories={
                str(k): str(v) for k, v in (raw.get("app_categories") or {}).items()
            },
            quiet_hours=quiet_hours,
            offline_alert_minutes=int(raw.get("offline_alert_minutes", 60)),
            location_hint=str(raw.get("location_hint", "") or "").strip(),
            assistant_name=str(raw.get("assistant_name", "") or "").strip()[:24],
            max_daily_nudges=max(1, int(raw.get("max_daily_nudges", 4))),
            care_radar_enabled=bool(raw.get("care_radar_enabled", True)),
        )
        self._rules_cache[tenant] = (mtime, rules)
        return rules

    def _reload_devices_if_needed(self) -> None:
        path = self.config_dir / "devices.yaml"
        if not path.exists():
            self._devices_by_token = {}
            self._devices_mtime = -1.0
            return
        mtime = path.stat().st_mtime
        if mtime == self._devices_mtime:
            return
        raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
        mapping: dict[str, DeviceAuth] = {}
        for item in raw.get("devices", []) or []:
            token = str(item.get("token", "")).strip()
            device_id = str(item.get("device_id", "")).strip()
            tenant = str(item.get("tenant", "")).strip()
            mode = str(item.get("mode", "full")).strip()
            if token and device_id and tenant:
                mapping[token] = DeviceAuth(
                    device_id=device_id,
                    tenant=tenant,
                    mode=mode if mode in {"full", "shared"} else "full",
                    display_name=str(item.get("display_name", device_id)),
                )
        self._devices_by_token = mapping
        self._devices_mtime = mtime
