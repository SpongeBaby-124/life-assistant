"""Hermes 声明式全量安装器（hermes/install.py）与初始化脚本（scripts/init_setup.py）全场景单测。"""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path

import yaml

REPO_ROOT = Path(__file__).resolve().parents[2]


def _load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec is not None and spec.loader is not None
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def test_hermes_installer_cold_start_single_user_and_idempotent(tmp_path: Path):
    installer = _load_module("hermes_installer", REPO_ROOT / "hermes" / "install.py")

    hermes_home = tmp_path / ".hermes"
    data_root = tmp_path / "data"
    cfg_dir = data_root / "config"
    cfg_dir.mkdir(parents=True)
    tenants_cfg = cfg_dir / "tenants.yaml"
    tenants_cfg.write_text(
        yaml.safe_dump(
            {
                "assistant_name": "小管家",
                "timezone": "Asia/Shanghai",
                "tenants": [
                    {
                        "id": "default",
                        "display_name": "我",
                        "deliver_target": "telegram:123456",
                        "location": {"city": "示例市", "lat": 31.23, "lon": 121.47},
                        "schedules": {"morning": "0 8 * * *"},
                    }
                ],
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )

    # 预先放入一条用户自己无关的定时任务，验证安装器绝不误删
    cron_dir = hermes_home / "cron"
    cron_dir.mkdir(parents=True)
    (cron_dir / "jobs.json").write_text(
        json.dumps({"jobs": [{"id": "user-custom-1", "name": "我的自定义任务", "enabled": True}]}, ensure_ascii=False),
        encoding="utf-8",
    )

    # 1. dry-run 不应落盘
    dry = installer.install_hermes_integration(
        hermes_home=hermes_home,
        data_root=data_root,
        tenants_config=tenants_cfg,
        dry_run=True,
    )
    assert dry["ok"] is True and dry["single_user"] is True
    assert len(dry["planned_jobs"]) == 8
    assert not (hermes_home / "skills" / "productivity" / "life-assistant" / "SKILL.md").exists()

    # 2. 首次正式安装：从零创建全部 8 类任务 + 渲染单人 SKILL + 复制通用脚本
    first = installer.install_hermes_integration(
        hermes_home=hermes_home,
        data_root=data_root,
        tenants_config=tenants_cfg,
        dry_run=False,
    )
    assert first["ok"] is True
    assert len(first["created"]) == 8
    assert len(first["updated"]) == 0

    skill_text = (hermes_home / "skills" / "productivity" / "life-assistant" / "SKILL.md").read_text(encoding="utf-8")
    assert "小管家" in skill_text
    assert "单人私人管家模式" in skill_text
    assert "QQ OpenID" not in skill_text
    assert (hermes_home / "scripts" / "la_runner.py").is_file()
    assert (hermes_home / "scripts" / "weather_open_meteo.py").is_file()

    jobs_data = json.loads((cron_dir / "jobs.json").read_text(encoding="utf-8"))
    names = [j["name"] for j in jobs_data["jobs"]]
    assert "我的自定义任务" in names
    assert "生活助手-早报" in names
    assert "生活助手-收件箱处理" in names
    assert "生活助手-精准直发" in names
    assert "生活助手-自主思考" in names
    assert "生活助手-思考脉搏" in names
    assert len(jobs_data["jobs"]) == 9

    # 3. 模拟用户手动暂停“生活助手-思考脉搏”，再次运行必须幂等且保留暂停状态
    for j in jobs_data["jobs"]:
        if j["name"] == "生活助手-思考脉搏":
            j["enabled"] = False
            j["paused"] = True
    (cron_dir / "jobs.json").write_text(json.dumps(jobs_data, ensure_ascii=False), encoding="utf-8")

    second = installer.install_hermes_integration(
        hermes_home=hermes_home,
        data_root=data_root,
        tenants_config=tenants_cfg,
        dry_run=False,
    )
    assert len(second["created"]) == 0
    assert len(second["updated"]) == 8
    after = json.loads((cron_dir / "jobs.json").read_text(encoding="utf-8"))
    pulse_job = next(j for j in after["jobs"] if j["name"] == "生活助手-思考脉搏")
    assert pulse_job["enabled"] is False and pulse_job["paused"] is True


def test_init_setup_generates_single_user_bundle(tmp_path: Path):
    init_mod = _load_module("init_setup", REPO_ROOT / "scripts" / "init_setup.py")
    data_root = tmp_path / "data"
    env_file = tmp_path / ".env"

    res = init_mod.initialize_workspace(
        data_root=data_root,
        public_url="https://1-2-3-4.sslip.io",
        device_id="my-phone",
        assistant_name="测试小助",
        city="杭州",
        lat=30.2741,
        lon=120.1551,
        deliver_target="local",
        enable_agent_api=True,
        env_output=env_file,
    )
    assert res["ok"] is True
    assert res["agent_api_key"].startswith("ak_")
    pair_obj = json.loads(res["app_config_json"])
    assert pair_obj["url"] == "https://1-2-3-4.sslip.io"
    assert pair_obj["device_id"] == "my-phone"
    assert pair_obj["token"].startswith("dt_")
    assert (data_root / "config" / "devices.yaml").is_file()
    assert (data_root / "config" / "tenant-default-rules.yaml").is_file()
    assert (data_root / "config" / "tenants.yaml").is_file()
    assert env_file.is_file()
    assert "LA_MI_HEALTH_ENABLED=0" in env_file.read_text(encoding="utf-8")
