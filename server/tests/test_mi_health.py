"""小米运动健康云端同步协议、扫码登录、高置信度睡眠融合与权限隔离单元测试。"""

from __future__ import annotations

import base64
import json
from argparse import Namespace
from datetime import datetime
from pathlib import Path

import yaml
from fastapi.testclient import TestClient

from app.config import ConfigManager
from app.db import CST, TenantDB
from app.main import create_app
from app.mi_health import (
    MiHealthAuthExpiredError,
    aggregate_fitness_records,
    build_encrypted_form,
    decrypt_health_response,
    delete_secret,
    derive_signed_nonce,
    get_account_status,
    load_secret,
    mask_user_id,
    persist_daily_records,
    rc4_drop1024,
    save_secret,
    secret_file_path,
    sync_tenant_mi_health,
    update_account_meta,
)
from app.privacy import _estimate_sleep
from cli import la_cli


def _setup_env(tmp_path: Path):
    cfg_dir = tmp_path / "config"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    (cfg_dir / "devices.yaml").write_text(
        yaml.safe_dump(
            {
                "devices": [
                    {"device_id": "phone-a", "token": "tok_a", "tenant": "a", "mode": "full"},
                    {"device_id": "phone-b", "token": "tok_b", "tenant": "b", "mode": "full"},
                ]
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    (cfg_dir / "tenant-a-rules.yaml").write_text(
        yaml.safe_dump({"version": 5, "location_hint": "南京鼓楼"}, allow_unicode=True),
        encoding="utf-8",
    )
    app = create_app(data_root=tmp_path, mi_health_enabled=True)
    return TestClient(app), tmp_path


def test_rc4_drop1024_and_encrypted_form_roundtrip():
    ssecurity = base64.b64encode(b"0123456789abcdef").decode("ascii")
    nonce = base64.b64encode(b"12345678abcd").decode("ascii")
    signed = derive_signed_nonce(ssecurity, nonce)
    key = base64.b64decode(signed)

    # RC4-Drop1024 加解密互逆
    plain = b'{"start_time":1700000000,"end_time":1700086400,"key":"sleep"}'
    cipher = rc4_drop1024(key, plain)
    assert cipher != plain
    assert rc4_drop1024(key, cipher) == plain

    # 加密表单与响应解密闭环
    form, signed_nonce = build_encrypted_form(
        "POST",
        "/app/v1/data/get_fitness_data_by_time",
        {"start_time": 1700000000, "end_time": 1700086400, "key": "sleep"},
        ssecurity,
        nonce=nonce,
    )
    assert set(form.keys()) == {"data", "rc4_hash__", "signature", "_nonce"}
    assert signed_nonce == signed

    mock_resp = json.dumps({"code": 0, "result": {"data_list": []}}).encode("utf-8")
    enc_resp = base64.b64encode(rc4_drop1024(base64.b64decode(signed_nonce), mock_resp)).decode("ascii")
    decoded = decrypt_health_response(enc_resp, signed_nonce)
    assert decoded["code"] == 0
    assert decoded["result"]["data_list"] == []
    assert mask_user_id("2612345689") == "26******89"


def test_aggregate_and_high_confidence_sleep_protection(tmp_path: Path):
    _, root = _setup_env(tmp_path)
    db_a = TenantDB(root / "tenant-a" / "events.db")

    # 模拟小米手环返回昨晚睡眠（00:40 - 07:40，420 分钟，含深睡/浅睡/REM）+ 午睡 + 心率 + 步数 + 血氧
    bed_ts = int(datetime(2026, 12, 1, 0, 40, tzinfo=CST).timestamp())
    wake_ts = int(datetime(2026, 12, 1, 7, 40, tzinfo=CST).timestamp())
    nap_start = int(datetime(2026, 12, 1, 13, 10, tzinfo=CST).timestamp())
    nap_end = int(datetime(2026, 12, 1, 13, 45, tzinfo=CST).timestamp())
    noon_ts = int(datetime(2026, 12, 1, 12, 0, tzinfo=CST).timestamp())

    agg = aggregate_fitness_records(
        sleep_entries=[
            {
                "value": json.dumps(
                    {
                        "bedtime": bed_ts,
                        "wake_up_time": wake_ts,
                        "duration": 420,
                        "sleep_deep_duration": 110,
                        "sleep_light_duration": 220,
                        "sleep_rem_duration": 90,
                        "sleep_score": 86,
                    }
                )
            },
            {"value": json.dumps({"bedtime": nap_start, "wake_up_time": nap_end, "duration": 35})},
        ],
        hr_entries=[
            {"time": noon_ts, "value": json.dumps({"bpm": 62, "resting_hr": 58})},
            {"time": noon_ts + 600, "value": json.dumps({"bpm": 88})},
        ],
        step_entries=[{"time": noon_ts, "value": json.dumps({"steps": 7650, "calories": 310})}],
        spo2_entries=[{"time": noon_ts, "value": json.dumps({"spo2": 98})}],
        stress_entries=[{"time": noon_ts, "value": json.dumps({"stress": 34})}],
    )
    assert "2026-12-01" in agg
    d = agg["2026-12-01"]
    assert d["sleep_duration_min"] == 420
    assert d["deep_sleep_min"] == 110
    assert d["nap_min"] == 35
    assert d["resting_hr"] == 58
    assert d["steps"] == 7650
    assert d["spo2_avg"] == 98

    synced = persist_daily_records(db_a, agg)
    assert synced == 1

    # 验证手机亮锁屏低置信度推算（0.75）绝不会覆盖手环高置信度（0.95）实测睡眠
    with db_a.connect() as conn:
        conn.execute(
            """
            INSERT INTO screen_transitions (device_id, ts, state, local_date)
            VALUES ('phone-a', '2026-12-01T01:30:00+08:00', 'off', '2026-12-01'),
                   ('phone-a', '2026-12-01T08:00:00+08:00', 'on', '2026-12-01')
            """
        )
        _estimate_sleep(conn, "phone-a", "2026-12-01", "2026-12-01T08:00:00+08:00")
        row = conn.execute("SELECT * FROM sleep_estimates WHERE local_date = '2026-12-01'").fetchone()
        assert row["device_id"] == "mi-band"
        assert row["duration_min"] == 420
        assert float(row["confidence"]) >= 0.95


def test_sync_auto_refresh_expired_alert_and_api_isolation(tmp_path: Path, capsys):
    client, root = _setup_env(tmp_path)
    cfg = ConfigManager(data_root=root)
    db_a = TenantDB(cfg.tenant_db_path("a"))
    headers_a = {"Authorization": "Bearer tok_a", "X-Device-Id": "phone-a"}
    headers_b = {"Authorization": "Bearer tok_b", "X-Device-Id": "phone-b"}

    # 1. 未绑定时查询状态
    r0 = client.get("/v1/mi-health/status", headers=headers_a)
    assert r0.status_code == 200
    assert r0.json()["bound"] is False

    # 2. 保存租户 A 凭据（仅落盘到 tenant-a/mi_health_secret.json，绝不泄露给租户 B）
    save_secret(
        cfg,
        "a",
        {
            "user_id": "2699887766",
            "c_user_id": "c_2699887766",
            "pass_token": "pt_valid",
            "service_token": "st_old",
            "ssecurity": base64.b64encode(b"0123456789abcdef").decode("ascii"),
            "region": "cn",
        },
    )
    update_account_meta(db_a, user_id="2699887766", status="bound")

    # 租户 B 状态仍为未绑定，物理隔离
    assert client.get("/v1/mi-health/status", headers=headers_b).json()["bound"] is False
    status_a = client.get("/v1/mi-health/status", headers=headers_a).json()
    assert status_a["bound"] is True
    assert status_a["mi_user_id_masked"] == "26******66"
    assert "pt_valid" not in json.dumps(status_a)

    # 3. 模拟 serviceToken 过期触发自动用 passToken 续签并同步成功
    call_count = {"n": 0}
    ts_now = datetime(2026, 12, 1, 9, 0, tzinfo=CST)

    def fake_post(sec, path, payload):
        call_count["n"] += 1
        if sec["service_token"] == "st_old":
            raise MiHealthAuthExpiredError("expired")
        if payload.get("key") == "steps":
            return {"data_list": [{"time": int(ts_now.timestamp()), "value": json.dumps({"steps": 5432})}]}
        return {"data_list": []}

    def fake_exchange(uid, pt, region="cn"):
        return {
            "user_id": uid,
            "c_user_id": "c_" + uid,
            "pass_token": pt,
            "service_token": "st_new",
            "ssecurity": base64.b64encode(b"0123456789abcdef").decode("ascii"),
            "region": region,
        }

    sync_res = sync_tenant_mi_health(
        cfg, db_a, "a", days=2, now=ts_now, post_fn=fake_post, exchange_fn=fake_exchange
    )
    assert sync_res["ok"] is True
    assert sync_res["synced_days"] == 1
    assert load_secret(cfg, "a")["service_token"] == "st_new"

    # 4. 模拟 passToken 彻底失效：标记 expired，并在 check alerts 里触发提醒去 App 扫码续期
    def always_expired(*_args, **_kwargs):
        raise MiHealthAuthExpiredError("passToken 已失效")

    exp_res = sync_tenant_mi_health(
        cfg, db_a, "a", days=2, now=ts_now, post_fn=always_expired, exchange_fn=always_expired
    )
    assert exp_res["ok"] is False and exp_res["expired"] is True

    la_cli.cmd_check_alerts(
        Namespace(tenant="a", data_root=str(root), now=ts_now.isoformat(timespec="seconds"))
    )
    out = capsys.readouterr().out
    assert "小米运动健康授权已过期" in out

    # 5. 通过 API 一键解绑：彻底删除服务器密钥文件
    r_del = client.delete("/v1/mi-health", headers=headers_a)
    assert r_del.status_code == 200
    assert r_del.json()["secret_removed"] is True
    assert not secret_file_path(cfg, "a").exists()
    assert get_account_status(cfg, db_a, "a")["bound"] is False

    # 6. 回归测试：仅含 service_token + ssecurity（无 pass_token）的扫码凭据也能被 load_secret 正确识别
    save_secret(
        cfg,
        "a",
        {
            "user_id": "2612345689",
            "c_user_id": "c_uid_only",
            "pass_token": "",
            "service_token": "st_session_only",
            "ssecurity": "ssec_session_only",
            "region": "cn",
        },
    )
    loaded_session_only = load_secret(cfg, "a")
    assert loaded_session_only is not None
    assert loaded_session_only["service_token"] == "st_session_only"
    delete_secret(cfg, "a")


def test_aggregate_sums_segmented_calories_instead_of_max():
    """验证小米手环多段分时步数记录的 calories 正确累加，不再误取单段 max=5。"""
    t1 = int(datetime(2026, 12, 4, 9, 0, tzinfo=CST).timestamp())
    t2 = int(datetime(2026, 12, 4, 12, 0, tzinfo=CST).timestamp())
    t3 = int(datetime(2026, 12, 4, 18, 0, tzinfo=CST).timestamp())
    agg = aggregate_fitness_records(
        sleep_entries=[],
        hr_entries=[],
        step_entries=[
            {"time": t1, "value": json.dumps({"steps": 3000, "calories": 95})},
            {"time": t2, "value": json.dumps({"steps": 5200, "calories": 165})},
            {"time": t3, "value": json.dumps({"steps": 4800, "calories": 150})},
        ],
        spo2_entries=[],
        stress_entries=[],
    )
    day = agg["2026-12-04"]
    assert day["steps"] == 13000
    assert day["calories"] == 410

