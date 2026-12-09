"""接入网关与隐私防火墙端到端单元测试。"""

from __future__ import annotations

import gzip
import json
from pathlib import Path

import yaml
from fastapi.testclient import TestClient

from app.db import TenantDB
from app.main import create_app


def _setup_env(tmp_path: Path):
    cfg_dir = tmp_path / "config"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    (cfg_dir / "devices.yaml").write_text(
        yaml.safe_dump(
            {
                "devices": [
                    {"device_id": "phone-a", "token": "tok_a_123", "tenant": "a", "mode": "full"},
                    {"device_id": "phone-b", "token": "tok_b_456", "tenant": "b", "mode": "full"},
                ]
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    (cfg_dir / "tenant-a-rules.yaml").write_text(
        yaml.safe_dump(
            {
                "version": 3,
                "heartbeat_min": 15,
                "wifi_map": {"HomeWiFi_5G": "home"},
                "bt_map": {"MyCarBT": "car"},
                "car_bt_names": ["MyCarBT"],
                "geofences": [
                    {"id": "office", "label": "公司", "lat": 32.0500, "lng": 118.7800, "radius_m": 200}
                ],
                "notification_whitelist": {
                    "trip": ["com.MobileTicket"],
                    "parcel": ["com.cainiao.wireless"],
                    "shopping": ["com.taobao.taobao", "com.shizhuang.duapp"],
                    "lifestyle": ["ctrip.android.view", "cn.damai"],
                    "health": [],
                },
                "notification_gate": {
                    "shopping_include": ["快递", "包裹", "取件", "发货"],
                    "lifestyle_include": ["入住", "免费取消", "抢票", "演出", "充电宝", "自动续费"],
                    "shopping_exclude": ["领券", "私信", "直播间"],
                    "universal_parcel_fallback": True,
                    "universal_include": ["取件码", "菜鸟驿站", "丰巢", "自动续费"],
                },
                "ad_keywords": ["限时特惠", "领券"],
                "app_categories": {"com.ss.android.ugc.aweme": "短视频"},
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    app = create_app(data_root=tmp_path)
    return TestClient(app), tmp_path


def test_auth_and_ping(tmp_path: Path):
    client, _ = _setup_env(tmp_path)
    assert client.get("/v1/ping").status_code == 401
    assert client.get("/v1/ping", headers={"Authorization": "Bearer wrong"}).status_code == 401
    r = client.get("/v1/ping", headers={"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"})
    assert r.status_code == 200
    assert r.json()["ok"] is True
    assert r.json()["device_id"] == "phone-a"
    # 设备 ID 与 Token 不匹配应拒绝
    r_mismatch = client.get("/v1/ping", headers={"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-b"})
    assert r_mismatch.status_code == 401


def test_gzip_events_privacy_and_isolation(tmp_path: Path):
    client, root = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}

    payload = {
        "batch_id": "b1",
        "sent_at": "2026-12-01T10:00:00+08:00",
        "events": [
            # Wi-Fi 原名应被翻译为 home 且不落原 SSID
            {
                "event_id": "ev-wifi-1",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T08:00:00+08:00",
                "type": "net.wifi",
                "payload": {"state": "connected", "ssid": "HomeWiFi_5G"},
            },
            # 连续两次围栏命中应产生 geo.enter，且原始坐标绝不落库
            {
                "event_id": "ev-geo-1",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T09:00:00+08:00",
                "type": "geo.point",
                "payload": {"lat": 32.0501, "lng": 118.7801, "accuracy_m": 30.0, "provider": "network", "moving": True},
            },
            {
                "event_id": "ev-geo-2",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T09:05:00+08:00",
                "type": "geo.point",
                "payload": {"lat": 32.0500, "lng": 118.7800, "accuracy_m": 25.0, "provider": "network", "moving": False},
            },
            # 正常白名单快递通知
            {
                "event_id": "ev-not-1",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T09:30:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.cainiao.wireless",
                    "app": "菜鸟",
                    "category_hint": "parcel",
                    "title": "包裹已到站",
                    "text": "请凭取件码 3-2-1103 到菜鸟驿站领取",
                    "posted_at": "2026-12-01T09:30:00+08:00",
                },
            },
            # 广告通知应被规则层拦截，不进 pending_notifications
            {
                "event_id": "ev-not-ad",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T09:31:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.cainiao.wireless",
                    "app": "菜鸟",
                    "category_hint": "parcel",
                    "title": "限时特惠领券",
                    "text": "点击立减 20 元",
                    "posted_at": "2026-12-01T09:31:00+08:00",
                },
            },
        ],
    }

    gz = gzip.compress(json.dumps(payload).encode("utf-8"))
    r = client.post(
        "/v1/events",
        content=gz,
        headers={**headers_a, "Content-Type": "application/json", "Content-Encoding": "gzip"},
    )
    assert r.status_code == 200
    assert r.json()["accepted"] == 5
    assert r.json()["duplicated"] == 0

    # 幂等重发
    r2 = client.post("/v1/events", json=payload, headers=headers_a)
    assert r2.status_code == 200
    assert r2.json()["accepted"] == 0
    assert r2.json()["duplicated"] == 5

    # 验证隐私防火墙：数据库中绝不出现 HomeWiFi_5G 或 32.0501
    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        all_events = [dict(x) for x in conn.execute("SELECT * FROM events").fetchall()]
        dump = json.dumps(all_events, ensure_ascii=False)
        assert "HomeWiFi_5G" not in dump
        assert "32.0501" not in dump
        types = [x["type"] for x in all_events]
        assert "geo.enter" in types

        notifs = conn.execute("SELECT * FROM pending_notifications").fetchall()
        assert len(notifs) == 1
        assert notifs[0]["event_id"] == "ev-not-1"

    # 验证 A/B 物理分库隔离：租户 B 数据库不存在任何 A 的事件
    assert not (root / "tenant-b" / "events.db").exists()


def test_config_etag_photo_and_delete(tmp_path: Path):
    client, _ = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}

    # 配置与 ETag 304（ETag 包含版本 + 租户 + 模式，切模式/切租户绝不误命中 304）
    rc = client.get("/v1/config", headers=headers_a)
    assert rc.status_code == 200
    assert rc.json()["version"] == 3
    assert rc.headers["etag"] == '"v3-a-full"'
    rc304 = client.get("/v1/config", headers={**headers_a, "If-None-Match": '"v3-a-full"'})
    assert rc304.status_code == 304

    # 照片上传（模拟合法 JPEG 魔数）
    fake_jpg = b"\xff\xd8\xff\xe0" + b"\x00" * 128
    rp = client.post(
        "/v1/todo/photos",
        headers=headers_a,
        data={"photo_id": "photo-uuid-123456", "taken_at": "2026-12-01T14:00:00+08:00", "note": "今日清单"},
        files={"file": ("todo.jpg", fake_jpg, "image/jpeg")},
    )
    assert rp.status_code == 200
    assert rp.json()["status"] == "uploaded"
    assert rp.json()["duplicated"] is False

    # 重复上传幂等
    rp2 = client.post(
        "/v1/todo/photos",
        headers=headers_a,
        data={"photo_id": "photo-uuid-123456", "taken_at": "2026-12-01T14:00:00+08:00", "note": "今日清单"},
        files={"file": ("todo.jpg", fake_jpg, "image/jpeg")},
    )
    assert rp2.status_code == 200
    assert rp2.json()["duplicated"] is True

    # 查询状态
    rs = client.get("/v1/todo/photos?limit=10", headers=headers_a)
    assert rs.status_code == 200
    assert len(rs.json()["items"]) == 1
    assert rs.json()["items"][0]["photo_id"] == "photo-uuid-123456"

    # 删除当天数据
    rd = client.delete("/v1/data?date=2026-12-01", headers=headers_a)
    assert rd.status_code == 200
    assert rd.json()["deleted_photos"] == 1
    rs_after = client.get("/v1/todo/photos?limit=10", headers=headers_a)
    assert rs_after.json()["items"] == []


def test_shopping_gate_and_restricted_parcel_guard(tmp_path: Path):
    client, root = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}

    # 1. /v1/config 应完整下发 shopping 白名单与 notification_gate
    rc = client.get("/v1/config", headers=headers_a)
    assert rc.status_code == 200
    cfg = rc.json()
    assert "com.taobao.taobao" in cfg["notification_whitelist"]["shopping"]
    assert cfg["notification_gate"]["universal_parcel_fallback"] is True
    assert "取件码" in cfg["notification_gate"]["universal_include"]

    # 2. 服务端二次防线：一切短信绝对物理拦截不上云；支付宝纯取件/12306出行放行且付款/验证码拦截；顺丰签收确认码放行
    payload = {
        "batch_id": "b-restricted",
        "sent_at": "2026-12-01T12:00:00+08:00",
        "events": [
            {
                "event_id": "ev-sms-parcel-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:50:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.android.mms",
                    "app": "短信",
                    "category_hint": "parcel_restricted",
                    "title": "菜鸟驿站",
                    "text": "请凭取件码 28-3-1024 到南门2单元菜鸟驿站取件",
                    "posted_at": "2026-12-01T11:50:00+08:00",
                },
            },
            {
                "event_id": "ev-alipay-parcel-ok",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:50:30+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "parcel_restricted",
                    "title": "菜鸟驿站",
                    "text": "请凭取件码 28-3-1024 到南门2单元菜鸟驿站取件",
                    "posted_at": "2026-12-01T11:50:30+08:00",
                },
            },
            {
                "event_id": "ev-alipay-pay-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:51:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "parcel_restricted",
                    "title": "菜鸟驿站",
                    "text": "你向菜鸟驿站付款 12.00元",
                    "posted_at": "2026-12-01T11:51:00+08:00",
                },
            },
            {
                "event_id": "ev-sms-otp-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:52:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.miui.mms",
                    "app": "短信",
                    "category_hint": "parcel_restricted",
                    "title": "顺丰速运",
                    "text": "您的登录验证码为 482910，请勿泄露",
                    "posted_at": "2026-12-01T11:52:00+08:00",
                },
            },
            {
                "event_id": "ev-sf-sign-code-ok",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:53:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.sf.activity",
                    "app": "顺丰速运",
                    "category_hint": "parcel",
                    "title": "派件提醒",
                    "text": "您的顺丰快递正在派送，签收确认码 5678",
                    "posted_at": "2026-12-01T11:53:00+08:00",
                },
            },
            {
                "event_id": "ev-alipay-12306-ok",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:54:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "trip_restricted",
                    "title": "铁路12306",
                    "text": "购票成功！12月5日G123次10:20开，05车06F号，检票口B12，票价553.0元",
                    "posted_at": "2026-12-01T11:54:00+08:00",
                },
            },
            {
                "event_id": "ev-sms-12306-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-01T11:55:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.android.mms",
                    "app": "短信",
                    "category_hint": "trip_restricted",
                    "title": "铁路12306",
                    "text": "购票成功！12月5日G123次10:20开，05车06F号，检票口B12",
                    "posted_at": "2026-12-01T11:55:00+08:00",
                },
            },
        ],
    }
    r = client.post("/v1/events", json=payload, headers=headers_a)
    assert r.status_code == 200
    assert r.json()["accepted"] == 7

    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        ids = {row["event_id"] for row in conn.execute("SELECT event_id FROM pending_notifications").fetchall()}
        assert ids == {"ev-alipay-parcel-ok", "ev-sf-sign-code-ok", "ev-alipay-12306-ok"}


def test_trip_and_parcel_check_alerts(tmp_path: Path, capsys):
    from argparse import Namespace
    from datetime import datetime, timedelta
    from app.db import CST
    from cli import la_cli

    _setup_env(tmp_path)
    db_a = TenantDB(tmp_path / "tenant-a" / "events.db")
    now = datetime.now(CST)
    depart_iso = (now + timedelta(hours=2)).isoformat(timespec="seconds")
    stale_iso = (now - timedelta(hours=26)).isoformat(timespec="seconds")
    enter_iso = (now - timedelta(minutes=10)).isoformat(timespec="seconds")

    with db_a.connect() as conn:
        conn.execute(
            """
            INSERT INTO trips (dedupe_key, mode, no, depart_at, origin, destination, gate, seat, status, updated_at)
            VALUES ('k1', 'train', 'G123', ?, '南京南', '北京南', 'B12', '05车06F号', 'scheduled', ?)
            """,
            (depart_iso, now.isoformat(timespec="seconds")),
        )
        conn.execute(
            """
            INSERT INTO parcels (dedupe_key, carrier, station, pickup_code, status, updated_at)
            VALUES ('p1', '圆通', '南门菜鸟驿站', '28-3-1024', 'ready', ?)
            """,
            (stale_iso,),
        )
        db_a.insert_event(conn, "ev-home-1", "phone-a", "geo.enter", enter_iso, {"place": "home", "source": "wifi"})

    la_cli.cmd_check_alerts(Namespace(tenant="a", data_root=str(tmp_path)))
    out = capsys.readouterr().out
    assert "G123" in out
    assert "检票口 B12" in out
    # 若当前恰好不在夜间静默时段，还应包含到家顺路取件和滞留超24h提醒
    if not la_cli._is_quiet_hour(now, (23, 7)):
        assert "到家顺路取件" in out
        assert "28-3-1024" in out
        assert "快递滞留提醒" in out

    # 第二次立即执行应完全去重无重复输出
    la_cli.cmd_check_alerts(Namespace(tenant="a", data_root=str(tmp_path)))
    assert capsys.readouterr().out == ""


def test_life_events_parking_and_alarm_risk(tmp_path: Path, capsys):
    from argparse import Namespace
    from datetime import datetime, timedelta
    from app.db import CST
    from cli import la_cli

    _setup_env(tmp_path)
    now = datetime.now(CST)
    rush_iso = (now + timedelta(minutes=20)).isoformat(timespec="seconds")
    cancel_iso = (now + timedelta(hours=6)).isoformat(timespec="seconds")
    renew_iso = (now + timedelta(hours=24)).isoformat(timespec="seconds")
    tomorrow_early = (now + timedelta(days=1)).replace(hour=7, minute=30, second=0, microsecond=0).isoformat(timespec="seconds")

    # 1. 写入抢票、酒店免费取消、自动续费、充电宝未还
    la_cli.cmd_event_upsert(
        Namespace(
            tenant="a", data_root=str(tmp_path), category="rush_buy",
            title="周杰伦南京演唱会", venue="大麦", start=rush_iso,
            remind_min=15, code=None, tip="提前填好观演人", status="upcoming", event_id=None,
        )
    )
    la_cli.cmd_event_upsert(
        Namespace(
            tenant="a", data_root=str(tmp_path), category="hotel_cancel",
            title="南京新街口亚朵酒店", venue="携程", start=cancel_iso,
            remind_min=360, code=None, tip=None, status="upcoming", event_id=None,
        )
    )
    la_cli.cmd_event_upsert(
        Namespace(
            tenant="a", data_root=str(tmp_path), category="renewal",
            title="视频VIP会员", venue="支付宝", start=renew_iso,
            remind_min=1440, code=None, tip=None, status="upcoming", event_id=None,
        )
    )
    la_cli.cmd_event_upsert(
        Namespace(
            tenant="a", data_root=str(tmp_path), category="powerbank",
            title="怪兽充电宝", venue="德基广场", start=(now - timedelta(hours=4)).isoformat(timespec="seconds"),
            remind_min=180, code=None, tip=None, status="active", event_id=None,
        )
    )
    capsys.readouterr()

    # 模拟刚回到家 + 明早 07:30 有高铁但无闹钟
    db_a = TenantDB(tmp_path / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        db_a.insert_event(
            conn, "ev-home-pb", "phone-a", "geo.enter",
            (now - timedelta(minutes=5)).isoformat(timespec="seconds"),
            {"place": "home", "source": "wifi"},
        )
        conn.execute(
            """
            INSERT INTO trips (dedupe_key, mode, no, depart_at, origin, destination, status, updated_at)
            VALUES ('k-early', 'train', 'G102', ?, '南京南', '上海虹桥', 'scheduled', ?)
            """,
            (tomorrow_early, now.isoformat(timespec="seconds")),
        )

    # 2. 巡检应触发 P0 抢票开售 + P0 回家充电宝防忘还
    la_cli.cmd_check_alerts(Namespace(tenant="a", data_root=str(tmp_path)))
    out = capsys.readouterr().out
    assert "抢票开售预警" in out
    assert "充电宝防忘还告警" in out
    if not la_cli._is_quiet_hour(now, (23, 7)):
        assert "酒店免费取消倒计时" in out
        assert "自动续费防刺客" in out

    # 3. 拍照车位记录 + 蓝牙定位联合查询 & 简报中的闹钟防睡过头预警
    la_cli.cmd_parking_set(
        Namespace(
            tenant="a", data_root=str(tmp_path), location="B2层 C区 048号（德基广场）",
            photo_id="p-park-1", lat=None, lng=None, at=now.isoformat(timespec="seconds"),
        )
    )
    capsys.readouterr()
    la_cli.cmd_parking_latest(Namespace(tenant="a", data_root=str(tmp_path)))
    park_json = json.loads(capsys.readouterr().out)
    assert park_json["photo_note"]["location_text"] == "B2层 C区 048号（德基广场）"

    la_cli.cmd_context_brief(Namespace(tenant="a", data_root=str(tmp_path), type="evening"))
    brief_json = json.loads(capsys.readouterr().out)
    assert len(brief_json["alarm_risk_warnings"]) == 1
    assert "G102" in brief_json["alarm_risk_warnings"][0]["message"]
    assert len(brief_json["upcoming_life_events"]) >= 3


def test_alipay_concise_parcel_pickup_allowed_and_perk_blocked(tmp_path: Path):
    client, root = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}
    payload = {
        "batch_id": "b-alipay-pickup",
        "sent_at": "2026-12-02T10:15:00+08:00",
        "events": [
            {
                "event_id": "ev-alipay-concise-pickup",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T10:09:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "parcel_restricted",
                    "title": "快递取件通知",
                    "text": "你有快递待领取，点击查看详情>>>",
                    "posted_at": "2026-12-02T10:09:00+08:00",
                },
            },
            {
                "event_id": "ev-alipay-pickup-delivery",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T10:09:30+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "parcel_restricted",
                    "title": "包裹待提货通知",
                    "text": "您有包裹待提货，请及时前往领取",
                    "posted_at": "2026-12-02T10:09:30+08:00",
                },
            },
            {
                "event_id": "ev-alipay-coupon-blocked",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T10:09:45+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "parcel_restricted",
                    "title": "菜鸟寄件福利",
                    "text": "领寄件券立减 5 元，寄快递限时特惠",
                    "posted_at": "2026-12-02T10:09:45+08:00",
                },
            },
            {
                "event_id": "ev-alipay-perk-blocked",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T10:10:00+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.eg.android.AlipayGphone",
                    "app": "支付宝",
                    "category_hint": "parcel_restricted",
                    "title": "蚂蚁森林",
                    "text": "你有绿色能量待领取，点击查看详情>>>",
                    "posted_at": "2026-12-02T10:10:00+08:00",
                },
            },
        ],
    }
    r = client.post("/v1/events", headers=headers_a, json=payload)
    assert r.status_code == 200
    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        rows = conn.execute(
            "SELECT event_id, title FROM pending_notifications WHERE event_id IN ('ev-alipay-concise-pickup', 'ev-alipay-pickup-delivery', 'ev-alipay-coupon-blocked', 'ev-alipay-perk-blocked')"
        ).fetchall()
    ids = {row["event_id"] for row in rows}
    assert "ev-alipay-concise-pickup" in ids
    assert "ev-alipay-pickup-delivery" in ids
    assert "ev-alipay-coupon-blocked" not in ids
    assert "ev-alipay-perk-blocked" not in ids


def test_sms_filtered_passthrough_and_security_guard(tmp_path: Path):
    """验证短信本地过滤通道：放行脱敏后的取件/取餐原文，二次拦截验证码/银行/金额/私聊与原始 com.android.mms。"""
    client, root = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}

    payload = {
        "batch_id": "b-sms-filtered",
        "sent_at": "2026-12-02T17:55:00+08:00",
        "events": [
            # 1) 合法快递取件短信原文（含手机号时服务端二次打码兜底） -> 放行
            {
                "event_id": "ev-sms-parcel-ok",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T17:55:01+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "local.sms.extractor",
                    "app": "短信·快递",
                    "category_hint": "sms_parcel",
                    "title": "菜鸟驿站",
                    "text": "【菜鸟驿站】您的极兔包裹已到南门菜鸟驿站，请凭28-3-1024领取，电话13812345678",
                    "posted_at": "2026-12-02T17:55:01+08:00",
                },
            },
            # 2) 合法外卖取餐短信原文 -> 放行
            {
                "event_id": "ev-sms-takeout-ok",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T17:55:02+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "local.sms.extractor",
                    "app": "短信·外卖",
                    "category_hint": "sms_takeout",
                    "title": "美团外卖",
                    "text": "【美团外卖】骑手已将餐品放入研发楼1号取餐柜3层，取餐码8421，请及时取餐",
                    "posted_at": "2026-12-02T17:55:02+08:00",
                },
            },
            # 3) 伪造私人聊天短信混入 sms_parcel -> 必须拦截
            {
                "event_id": "ev-sms-chat-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T17:55:03+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "local.sms.extractor",
                    "app": "短信·快递",
                    "category_hint": "sms_parcel",
                    "title": "妈妈",
                    "text": "晚上记得早点回家吃饭",
                    "posted_at": "2026-12-02T17:55:03+08:00",
                },
            },
            # 4) 伪造银行金额/验证码短信混入 -> 必须拦截
            {
                "event_id": "ev-sms-bank-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T17:55:04+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "local.sms.extractor",
                    "app": "短信·快递",
                    "category_hint": "sms_parcel",
                    "title": "银行提醒",
                    "text": "您的菜鸟驿站扣款18.00元，验证码847291",
                    "posted_at": "2026-12-02T17:55:04+08:00",
                },
            },
            # 5) 原始短信包名 com.android.mms 依然 100% 物理拦截
            {
                "event_id": "ev-sms-raw-pkg-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T17:55:05+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "com.android.mms",
                    "app": "短信",
                    "category_hint": "sms_parcel",
                    "title": "菜鸟驿站",
                    "text": "请凭取件码28-3-1024取件",
                    "posted_at": "2026-12-02T17:55:05+08:00",
                },
            },
            # 6) 无快递公司、无运单尾号、无取件码的笼统“未知件”短信 -> 必须拦截
            {
                "event_id": "ev-sms-unknown-parcel-block",
                "schema": 2,
                "device_id": "phone-a",
                "ts": "2026-12-02T17:55:06+08:00",
                "type": "notify.raw",
                "payload": {
                    "package": "local.sms.extractor",
                    "app": "短信·快递",
                    "category_hint": "sms_parcel",
                    "title": "妈妈驿站",
                    "text": "【妈妈驿站】您的包裹已到站待取件，请及时前往领取",
                    "posted_at": "2026-12-02T17:55:06+08:00",
                },
            },
        ],
    }

    r = client.post("/v1/events", headers=headers_a, json=payload)
    assert r.status_code == 200
    assert r.json()["accepted"] == 6

    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        queued = {
            row["event_id"]: row["text"]
            for row in conn.execute("SELECT event_id, text FROM pending_notifications").fetchall()
        }
        dropped = {
            row["event_id"]: json.loads(row["payload_json"])["reason"]
            for row in conn.execute("SELECT event_id, payload_json FROM events WHERE type = 'notify.dropped'").fetchall()
        }

    assert "ev-sms-parcel-ok" in queued
    assert "南门菜鸟驿站" in queued["ev-sms-parcel-ok"]
    assert "13812345678" not in queued["ev-sms-parcel-ok"]
    assert "[PHONE]" in queued["ev-sms-parcel-ok"]
    assert "ev-sms-takeout-ok" in queued
    assert "研发楼1号取餐柜3层" in queued["ev-sms-takeout-ok"]
    assert "ev-sms-chat-block" not in queued
    assert "ev-sms-bank-block" not in queued
    assert "ev-sms-raw-pkg-block" not in queued
    assert "ev-sms-unknown-parcel-block" not in queued
    assert dropped["ev-sms-chat-block"] == "sms_filtered_blocked"
    assert dropped["ev-sms-bank-block"] == "sms_filtered_blocked"
    assert dropped["ev-sms-unknown-parcel-block"] == "sms_filtered_blocked"
    assert dropped["ev-sms-raw-pkg-block"] == "sms_blocked"

    # 验证负一屏「已签收」也会被识别为高优事件，驱动秒级静默消单
    from app.privacy import is_high_priority_notification
    assert is_high_priority_notification("parcel", "韵达快递 · 已签收", "状态：已签收") is True

    # /v1/config 透传 takeout 键
    rc = client.get("/v1/config", headers=headers_a)
    assert rc.status_code == 200
    assert "takeout" in rc.json()["notification_whitelist"]
    assert "takeout_include" in rc.json()["notification_gate"]


def test_gzip_bomb_rejected_and_sms_overdue_fee_allowed(tmp_path: Path):
    import gzip

    client, root = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}

    # 1. 超过 2MB 的 gzip 压缩炸弹必须在流式解压阶段即刻返回 413
    bomb = gzip.compress(b"A" * (2 * 1024 * 1024 + 4096))
    rb = client.post(
        "/v1/events",
        headers={**headers_a, "Content-Encoding": "gzip", "Content-Type": "application/json"},
        content=bomb,
    )
    assert rb.status_code == 413

    # 2. 丰巢超时保管费与开箱密码短信在服务端二次防线中应正常放行，且分组卡号/分隔手机号被打码
    payload = {
        "batch_id": "b-sms-fee-1",
        "sent_at": "2026-12-02T19:00:00+08:00",
        "events": [
            {
                "event_id": "ev-sms-hivebox-fee",
                "device_id": "phone-a",
                "type": "notify.raw",
                "ts": "2026-12-02T19:00:01+08:00",
                "payload": {
                    "package": "local.sms.extractor",
                    "app": "短信·快递",
                    "category_hint": "sms_parcel",
                    "title": "丰巢",
                    "text": "【丰巢】您的中通包裹已入柜，请凭开箱密码【12-3-4056】取件，免费保管18小时，超时0.5元/12小时，3元封顶，客服138-1234-5678",
                    "posted_at": "2026-12-02T19:00:01+08:00",
                },
            }
        ],
    }
    r = client.post("/v1/events", headers=headers_a, json=payload)
    assert r.status_code == 200
    assert r.json()["accepted"] == 1

    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        rows = conn.execute("SELECT event_id, text FROM pending_notifications").fetchall()
        assert len(rows) == 1
        assert rows[0]["event_id"] == "ev-sms-hivebox-fee"
        assert "12-3-4056" in rows[0]["text"]
        assert "138-1234-5678" not in rows[0]["text"]
        assert "[PHONE]" in rows[0]["text"]


def test_app_ota_latest_and_download_auth_and_security(tmp_path: Path):
    import hashlib

    client, root = _setup_env(tmp_path)
    headers_a = {"Authorization": "Bearer tok_a_123", "X-Device-Id": "phone-a"}

    # 1. 未认证请求必须返回 401，防止公网爬虫刷爆服务器 CDT 流量
    assert client.get("/v1/app/latest").status_code == 401
    assert client.get("/v1/app/download").status_code == 401

    # 2. 尚未上传任何版本时安全返回 has_release=False，下载返回 404
    r_empty = client.get("/v1/app/latest", headers=headers_a)
    assert r_empty.status_code == 200
    assert r_empty.json() == {"has_release": False}
    assert client.get("/v1/app/download", headers=headers_a).status_code == 404

    # 3. 写入合法发布包与 latest.json
    rel_dir = root / "releases"
    rel_dir.mkdir(parents=True, exist_ok=True)
    apk_bytes = b"PK\x03\x04fake-signed-release-apk-payload" * 32
    apk_sha = hashlib.sha256(apk_bytes).hexdigest()
    (rel_dir / "life-assistant-v1.1-40100.apk").write_bytes(apk_bytes)
    (rel_dir / "latest.json").write_text(
        json.dumps(
            {
                "version_code": 40100,
                "version_name": "1.1",
                "filename": "life-assistant-v1.1-40100.apk",
                "size_bytes": len(apk_bytes),
                "sha256": apk_sha,
                "changelog": "1. 修复外卖事件唤醒器\n2. 新增应用内一键更新",
                "published_at": "2026-12-07T20:30:00+08:00",
                "force": False,
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    r_latest = client.get("/v1/app/latest", headers=headers_a)
    assert r_latest.status_code == 200
    meta = r_latest.json()
    assert meta["has_release"] is True
    assert meta["version_code"] == 40100
    assert meta["version_name"] == "1.1"
    assert meta["sha256"] == apk_sha
    assert meta["size_bytes"] == len(apk_bytes)
    assert "filename" not in meta

    # 4. 指定不匹配的 version_code 返回 409 防下错包；正常下载返回完整 APK + SHA-256 响应头
    assert client.get("/v1/app/download?version_code=40099", headers=headers_a).status_code == 409
    r_dl = client.get("/v1/app/download?version_code=40100", headers=headers_a)
    assert r_dl.status_code == 200
    assert r_dl.content == apk_bytes
    assert r_dl.headers["x-apk-sha256"] == apk_sha
    assert r_dl.headers["x-app-version-code"] == "40100"

    # 5. 路径穿越或篡改文件大小时安全拒绝，返回 has_release=False
    (rel_dir / "latest.json").write_text(
        json.dumps(
            {
                "version_code": 40101,
                "version_name": "1.2",
                "filename": "../config/devices.yaml",
                "size_bytes": 100,
                "sha256": apk_sha,
            }
        ),
        encoding="utf-8",
    )
    assert client.get("/v1/app/latest", headers=headers_a).json() == {"has_release": False}
    assert client.get("/v1/app/download", headers=headers_a).status_code == 404



