"""开源化新能力全量单元测试：单人默认、mi_health 默认关闭、Agent HTTP API、Webhook 签名与一次性配对短码。"""

from __future__ import annotations

import hashlib
import hmac
import json
from pathlib import Path
from typing import Any

import yaml
from fastapi.testclient import TestClient

from app.config import ConfigManager
from app.dispatcher import send_webhook_event
from app.main import create_app
from cli import la_cli


def _setup_single_user_env(tmp_path: Path) -> Path:
    cfg_dir = tmp_path / "config"
    cfg_dir.mkdir(parents=True, exist_ok=True)
    (cfg_dir / "devices.yaml").write_text(
        yaml.safe_dump(
            {
                "devices": [
                    {
                        "device_id": "my-phone",
                        "token": "dt_single_tok",
                        "tenant": "default",
                        "mode": "full",
                        "display_name": "测试手机",
                    }
                ]
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    (cfg_dir / "tenant-default-rules.yaml").write_text(
        yaml.safe_dump(
            {
                "version": 8,
                "heartbeat_min": 30,
                "location_hint": "示例城市",
                "assistant_name": "私人小助",
                "quiet_hours": [23, 7],
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    return tmp_path


def test_mi_health_disabled_by_default_and_exposed_in_config_features(tmp_path: Path):
    root = _setup_single_user_env(tmp_path)
    app = create_app(data_root=root, mi_health_enabled=False)
    client = TestClient(app)
    headers = {"Authorization": "Bearer dt_single_tok", "X-Device-Id": "my-phone"}

    cfg_resp = client.get("/v1/config", headers=headers)
    assert cfg_resp.status_code == 200
    body = cfg_resp.json()
    assert body["assistant_name"] == "私人小助"
    assert body["features"]["mi_health"] is False

    # 未显式启用时全部小米健康端点一律返回 404
    assert client.get("/v1/mi-health/status", headers=headers).status_code == 404
    assert client.post("/v1/mi-health/qr/start", headers=headers).status_code == 404


def test_agent_api_disabled_without_key_and_works_with_key(tmp_path: Path):
    root = _setup_single_user_env(tmp_path)

    # 1. 未设置 agent_api_key 时默认返回 404（零暴露面）
    client_off = TestClient(create_app(data_root=root, agent_api_key=""))
    assert client_off.get("/v1/agent/doctor").status_code == 404

    # 2. 启用独立 agent_api_key 后严格鉴权且可完整消费/写入
    client = TestClient(create_app(data_root=root, agent_api_key="ak_secret_123", mi_health_enabled=False))
    assert client.get("/v1/agent/doctor").status_code == 401
    assert client.get("/v1/agent/doctor", headers={"Authorization": "Bearer wrong"}).status_code == 401

    auth = {"Authorization": "Bearer ak_secret_123"}
    doc = client.get("/v1/agent/doctor", headers=auth)
    assert doc.status_code == 200
    assert doc.json()["ok"] is True
    assert doc.json()["active_tenant"] == "default"
    assert doc.json()["features"]["mi_health"] is False

    # 通过白名单命令写入并查询待办（不传 --tenant，验证单人默认生效）
    add_res = client.post(
        "/v1/agent/command",
        headers=auth,
        json={"argv": ["todo", "add", "--title", "测试单人开源闭环"]},
    )
    assert add_res.status_code == 200
    assert add_res.json()["ok"] is True

    list_res = client.post(
        "/v1/agent/command",
        headers=auth,
        json={"argv": ["todo", "list"]},
    )
    assert list_res.status_code == 200
    assert any(item["title"] == "测试单人开源闭环" for item in list_res.json()["items"])

    # 高危运维命令 device / cleanup 严禁经 /v1/agent/command 执行
    blocked = client.post(
        "/v1/agent/command",
        headers=auth,
        json={"argv": ["device", "list"]},
    )
    assert blocked.status_code == 403

    # 拉取晨报摘要与收件箱
    brief = client.get("/v1/agent/brief?type=morning", headers=auth)
    assert brief.status_code == 200
    assert brief.json()["location_hint"] == "示例城市"

    inbox = client.get("/v1/agent/inbox?stable=true", headers=auth)
    assert inbox.status_code == 200
    assert inbox.json()["idle"] is True


def test_one_time_pair_code_is_consumed_once(tmp_path: Path):
    root = _setup_single_user_env(tmp_path)
    client = TestClient(create_app(data_root=root, agent_api_key="ak_pair_test"))
    auth = {"Authorization": "Bearer ak_pair_test"}

    created = client.post(
        "/v1/agent/pair",
        headers=auth,
        json={"url": "https://1-2-3-4.sslip.io", "device_id": "my-phone", "token": "dt_single_tok", "ttl_sec": 120},
    )
    assert created.status_code == 200
    code = created.json()["code"]
    assert created.json()["pair_url"] == f"https://1-2-3-4.sslip.io/v1/pair/{code}"

    # 首次读取成功拿到完整配对 JSON
    first = client.get(f"/v1/pair/{code}")
    assert first.status_code == 200
    assert first.json() == {
        "url": "https://1-2-3-4.sslip.io",
        "device_id": "my-phone",
        "token": "dt_single_tok",
    }

    # 第二次读取立即失效（阅后即焚）
    second = client.get(f"/v1/pair/{code}")
    assert second.status_code == 404


def test_webhook_dispatch_signs_hmac_sha256():
    captured: dict[str, Any] = {}

    class FakeResp:
        status = 200

    def fake_opener(req, timeout):
        captured["url"] = req.full_url
        captured["body"] = req.data
        captured["headers"] = dict(req.header_items())
        captured["timeout"] = timeout
        return FakeResp()

    ok = send_webhook_event(
        "urgent_inbox",
        tenant="default",
        summary_hint="外卖已放柜",
        webhook_url="https://bot.example.com/hook",
        webhook_secret="whsec_test_123",
        opener=fake_opener,
    )
    assert ok is True
    assert captured["url"] == "https://bot.example.com/hook"
    body = json.loads(captured["body"].decode("utf-8"))
    assert body["event"] == "inbox.urgent"
    assert body["tenant"] == "default"
    assert body["pull_endpoint"] == "/v1/agent/inbox"
    expected_sig = "sha256=" + hmac.new(b"whsec_test_123", captured["body"], hashlib.sha256).hexdigest()
    lower_headers = {k.lower(): v for k, v in captured["headers"].items()}
    assert lower_headers["x-la-signature"] == expected_sig


def test_cli_single_user_device_lifecycle_and_doctor(tmp_path: Path, capsys):
    # 1. 注册新设备（省略 --tenant，自动走 default）
    parser = la_cli.build_parser()
    args = parser.parse_args(
        ["--data-root", str(tmp_path), "device", "add", "my-phone", "--url", "https://1-2-3-4.sslip.io"]
    )
    args.func(args)
    added = json.loads(capsys.readouterr().out)
    assert added["ok"] is True
    assert added["tenant"] == "default"
    assert added["token"].startswith("dt_")
    app_cfg = json.loads(added["app_config_json"])
    assert app_cfg["device_id"] == "my-phone"
    assert app_cfg["url"] == "https://1-2-3-4.sslip.io"

    # 2. device list 自动脱敏不返回完整明文
    args_list = parser.parse_args(["--data-root", str(tmp_path), "device", "list"])
    args_list.func(args_list)
    listed = json.loads(capsys.readouterr().out)
    assert listed["count"] == 1
    assert added["token"] not in json.dumps(listed)

    # 3. doctor 探测就绪
    args_doc = parser.parse_args(["--data-root", str(tmp_path), "doctor"])
    args_doc.func(args_doc)
    doc = json.loads(capsys.readouterr().out)
    assert doc["ok"] is True
    assert doc["devices_configured"] is True
    assert doc["rules_configured"] is True

    # 4. rotate 后旧 Token 立刻失效，新 Token 生效
    args_rot = parser.parse_args(["--data-root", str(tmp_path), "device", "rotate", "my-phone"])
    args_rot.func(args_rot)
    rotated = json.loads(capsys.readouterr().out)
    assert rotated["token"] != added["token"]
    cfg = ConfigManager(data_root=tmp_path)
    assert cfg.authenticate(added["token"], "my-phone") is None
    assert cfg.authenticate(rotated["token"], "my-phone") is not None

    # 5. revoke 吊销设备
    args_rev = parser.parse_args(["--data-root", str(tmp_path), "device", "revoke", "my-phone"])
    args_rev.func(args_rev)
    revoked = json.loads(capsys.readouterr().out)
    assert revoked["remaining_devices"] == 0
