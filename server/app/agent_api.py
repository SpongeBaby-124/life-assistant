"""
Agent 统一 HTTP 消费/管理接口（/v1/agent/*）与一次性阅后即焚手机配对短码：
- 让运行在 Docker、异地主机或任意平台上的 Hermes / OpenClaw / n8n / 自定义 Agent
  都能通过标准 HTTP + Bearer AGENT_API_KEY 与本网关无缝对接；
- 未设置 LA_AGENT_API_KEY 时整组 /v1/agent/* 路由直接返回 404（默认零暴露面）；
- 绝不暴露 devices.yaml 明文设备令牌或 mi_health_secret.json。
"""

from __future__ import annotations

import contextlib
import hmac
import io
import json
import os
import re
import secrets
import threading
import time
from pathlib import Path
from typing import Any, Callable

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import FileResponse

from app.config import ConfigManager, get_default_tenant, is_mi_health_enabled
from app.db import TenantDB, now_iso
from app.dispatcher import resolve_hermes_jobs_file, resolve_trigger_backend

_SAFE_PHOTO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,80}$")
_SAFE_PAIR_CODE_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")

# 允许经 /v1/agent/command 安全转发的受限业务子命令白名单（绝不含设备令牌/密钥管理）
_ALLOWED_CLI_COMMANDS = {
    "inbox",
    "photo",
    "todo",
    "trip",
    "parcel",
    "takeout",
    "profile",
    "recurring",
    "followup",
    "event",
    "parking",
    "context",
    "check",
    "health",
    "doctor",
}


class PairSessionStore:
    """内存级一次性手机配对短码存储：读取一次立即销毁，默认 5 分钟自动过期。"""

    def __init__(self, max_entries: int = 20) -> None:
        self._lock = threading.Lock()
        self._max_entries = max(1, int(max_entries))
        self._items: dict[str, tuple[float, dict[str, str]]] = {}

    def _prune_locked(self, now_mono: float) -> None:
        expired = [k for k, (exp, _) in self._items.items() if exp <= now_mono]
        for k in expired:
            self._items.pop(k, None)

    def create(self, payload: dict[str, str], ttl_sec: int = 300) -> tuple[str, int]:
        ttl = max(30, min(int(ttl_sec), 1800))
        code = secrets.token_urlsafe(12)
        now_mono = time.monotonic()
        with self._lock:
            self._prune_locked(now_mono)
            while len(self._items) >= self._max_entries:
                oldest_key = next(iter(self._items))
                self._items.pop(oldest_key, None)
            self._items[code] = (now_mono + ttl, dict(payload))
        return code, ttl

    def consume(self, code: str) -> dict[str, str] | None:
        if not _SAFE_PAIR_CODE_RE.match(code):
            return None
        now_mono = time.monotonic()
        with self._lock:
            self._prune_locked(now_mono)
            entry = self._items.pop(code, None)
            if entry is None:
                return None
            exp, payload = entry
            if exp <= now_mono:
                return None
            return payload


def _run_cli_capture(argv: list[str], data_root: Path) -> tuple[int, str, str]:
    """在当前进程内安全执行受限 la-cli 子命令并捕获 stdout/stderr（零子进程开销）。"""
    from cli import la_cli  # 延迟导入避免循环依赖

    parser = la_cli.build_parser()
    full_argv = ["--data-root", str(data_root), *argv]
    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()
    exit_code = 0
    try:
        with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
            args = parser.parse_args(full_argv)
            if not getattr(args, "tenant", None):
                args.tenant = get_default_tenant()
            args.func(args)
    except SystemExit as exc:
        exit_code = int(exc.code) if isinstance(exc.code, int) else 1
    except Exception as exc:
        exit_code = 1
        stderr_buf.write(str(exc))
    return exit_code, stdout_buf.getvalue().strip(), stderr_buf.getvalue().strip()


def _parse_cli_output(raw: str) -> Any:
    if not raw:
        return {"output": ""}
    if raw == "IDLE":
        return {"idle": True, "output": "IDLE"}
    try:
        return json.loads(raw)
    except Exception:
        return {"output": raw}


def build_doctor_report(
    cfg: ConfigManager,
    *,
    tenant: str | None = None,
    mi_health_enabled: bool | None = None,
    trigger_backend: str | None = None,
    agent_api_enabled: bool | None = None,
) -> dict[str, Any]:
    """生成可供人类排障与外部 Agent 自动识别环境的标准自检报告。"""
    resolved_tenant = (tenant or get_default_tenant()).strip() or "default"
    tenants = cfg.list_tenants()
    db_path = cfg.tenant_db_path(resolved_tenant)
    rules_path = cfg.config_dir / f"tenant-{resolved_tenant}-rules.yaml"
    devices_path = cfg.config_dir / "devices.yaml"
    rules = cfg.get_rules(resolved_tenant)
    mi_on = is_mi_health_enabled() if mi_health_enabled is None else bool(mi_health_enabled)
    backend = resolve_trigger_backend(trigger_backend)
    jobs_file = resolve_hermes_jobs_file()

    return {
        "ok": True,
        "service": "life-assistant-gateway",
        "time": now_iso(),
        "data_root": str(cfg.data_root),
        "default_tenant": get_default_tenant(),
        "active_tenant": resolved_tenant,
        "configured_tenants": tenants,
        "devices_configured": devices_path.is_file() and len(tenants) > 0,
        "rules_configured": rules_path.is_file(),
        "rules_version": rules.version,
        "location_hint": rules.location_hint,
        "assistant_name": rules.assistant_name or "生活助手",
        "db_exists": db_path.is_file(),
        "features": {
            "mi_health": mi_on,
            "agent_api": (
                bool(agent_api_enabled)
                if agent_api_enabled is not None
                else bool(os.environ.get("LA_AGENT_API_KEY", "").strip())
            ),
        },
        "trigger": {
            "backend": backend,
            "hermes_jobs_file_exists": jobs_file.is_file(),
            "webhook_configured": bool(os.environ.get("LA_WEBHOOK_URL", "").strip()),
        },
        "endpoints": {
            "doctor": "GET /v1/agent/doctor",
            "brief": "GET /v1/agent/brief?type=morning|evening|weekly|pulse",
            "alerts": "GET /v1/agent/alerts",
            "inbox": "GET /v1/agent/inbox",
            "mark_notify": "POST /v1/agent/inbox/{event_id}/mark",
            "photo_file": "GET /v1/agent/photos/{photo_id}",
            "photo_status": "POST /v1/agent/photos/{photo_id}/status",
            "followups_due": "GET /v1/agent/followups/due?mode=direct|think",
            "command": "POST /v1/agent/command",
            "pair": "POST /v1/agent/pair",
        },
    }


def register_agent_routes(
    app: FastAPI,
    cfg: ConfigManager,
    get_db: Callable[[str], TenantDB],
    pair_store: PairSessionStore,
    *,
    agent_api_key: str | None = None,
    mi_health_enabled: bool = False,
    trigger_backend: str | None = None,
) -> None:
    """挂载 /v1/agent/* 统一消费接口与 /v1/pair/{code} 一次性手机配对消费口。"""

    def _effective_agent_key() -> str:
        if agent_api_key is not None:
            return agent_api_key.strip()
        return os.environ.get("LA_AGENT_API_KEY", "").strip()

    def require_agent_auth(authorization: str | None = Header(default=None)) -> None:
        expected = _effective_agent_key()
        if not expected:
            raise HTTPException(status_code=404, detail={"ok": False, "error": "agent_api_disabled"})
        if not authorization or not authorization.startswith("Bearer "):
            raise HTTPException(status_code=401, detail={"ok": False, "error": "missing_agent_key"})
        supplied = authorization[len("Bearer ") :].strip()
        if not hmac.compare_digest(supplied, expected):
            raise HTTPException(status_code=401, detail={"ok": False, "error": "invalid_agent_key"})

    def _resolve_tenant(tenant: str | None) -> str:
        t = (tenant or "").strip() or get_default_tenant()
        if not t.replace("-", "").replace("_", "").isalnum():
            raise HTTPException(status_code=400, detail="invalid_tenant")
        return t

    # ---------- 一次性阅后即焚配对消费口（无需 Bearer，凭高熵一次性短码消费一次即删）----------

    @app.get("/v1/pair/{code}")
    def consume_pair_code(code: str) -> dict[str, Any]:
        payload = pair_store.consume(code)
        if payload is None:
            raise HTTPException(status_code=404, detail={"ok": False, "error": "pair_code_invalid_or_expired"})
        return payload

    # ---------- Agent 统一接口（均强制 Bearer LA_AGENT_API_KEY 鉴权）----------

    @app.get("/v1/agent/doctor")
    def agent_doctor(
        tenant: str | None = Query(default=None),
        _: None = Depends(require_agent_auth),
    ) -> dict[str, Any]:
        return build_doctor_report(
            cfg,
            tenant=_resolve_tenant(tenant),
            mi_health_enabled=mi_health_enabled,
            trigger_backend=trigger_backend,
            agent_api_enabled=True,
        )

    @app.get("/v1/agent/brief")
    def agent_brief(
        type: str = Query(..., pattern="^(morning|evening|weekly|pulse)$"),
        tenant: str | None = Query(default=None),
        _: None = Depends(require_agent_auth),
    ) -> Any:
        t = _resolve_tenant(tenant)
        code, out, err = _run_cli_capture(["context", "brief", "--tenant", t, "--type", type], cfg.data_root)
        if code != 0:
            raise HTTPException(status_code=500, detail={"ok": False, "error": err or "brief_failed"})
        return _parse_cli_output(out)

    @app.get("/v1/agent/alerts")
    def agent_alerts(
        tenant: str | None = Query(default=None),
        _: None = Depends(require_agent_auth),
    ) -> dict[str, Any]:
        t = _resolve_tenant(tenant)
        code, out, err = _run_cli_capture(["check", "alerts", "--tenant", t], cfg.data_root)
        if code != 0:
            raise HTTPException(status_code=500, detail={"ok": False, "error": err or "alerts_failed"})
        return {"ok": True, "tenant": t, "has_alerts": bool(out), "text": out}

    @app.get("/v1/agent/inbox")
    def agent_inbox(
        tenant: str | None = Query(default=None),
        stable: bool = Query(default=False),
        _: None = Depends(require_agent_auth),
    ) -> Any:
        t = _resolve_tenant(tenant)
        argv = ["inbox", "list", "--tenant", t]
        if stable:
            argv.append("--stable")
        code, out, err = _run_cli_capture(argv, cfg.data_root)
        if code != 0:
            raise HTTPException(status_code=500, detail={"ok": False, "error": err or "inbox_failed"})
        return _parse_cli_output(out)

    @app.post("/v1/agent/inbox/{event_id}/mark")
    async def agent_mark_notify(
        event_id: str,
        request: Request,
        _: None = Depends(require_agent_auth),
    ) -> Any:
        try:
            body = await request.json()
        except Exception:
            body = {}
        t = _resolve_tenant(body.get("tenant") if isinstance(body, dict) else None)
        status = str((body.get("status") if isinstance(body, dict) else None) or "processed").strip()
        if status not in {"processed", "ignored"}:
            raise HTTPException(status_code=400, detail="invalid_status")
        code, out, err = _run_cli_capture(
            ["inbox", "mark-notify", "--tenant", t, "--id", event_id, "--status", status],
            cfg.data_root,
        )
        if code != 0:
            raise HTTPException(status_code=500, detail={"ok": False, "error": err or "mark_failed"})
        return _parse_cli_output(out)

    @app.get("/v1/agent/photos/{photo_id}")
    def agent_get_photo(
        photo_id: str,
        tenant: str | None = Query(default=None),
        _: None = Depends(require_agent_auth),
    ) -> FileResponse:
        """供远程/Docker 多模态 Agent 读取去 EXIF 后的手写待办或车位照片。"""
        if not _SAFE_PHOTO_ID_RE.match(photo_id):
            raise HTTPException(status_code=400, detail="invalid_photo_id")
        t = _resolve_tenant(tenant)
        db = get_db(t)
        with db.connect() as conn:
            row = conn.execute(
                "SELECT image_path FROM todo_scans WHERE photo_id = ?",
                (photo_id,),
            ).fetchone()
        if row is None or not row["image_path"]:
            raise HTTPException(status_code=404, detail="photo_not_found")
        inbox_root = cfg.tenant_inbox_dir(t).resolve()
        img_path = Path(str(row["image_path"])).resolve()
        try:
            img_path.relative_to(inbox_root)
        except ValueError:
            raise HTTPException(status_code=403, detail="photo_path_out_of_scope")
        if not img_path.is_file():
            raise HTTPException(status_code=404, detail="photo_file_missing")
        media = "image/png" if img_path.suffix.lower() == ".png" else "image/jpeg"
        return FileResponse(path=str(img_path), media_type=media, headers={"Cache-Control": "no-store"})

    @app.post("/v1/agent/photos/{photo_id}/status")
    async def agent_update_photo_status(
        photo_id: str,
        request: Request,
        _: None = Depends(require_agent_auth),
    ) -> Any:
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail="invalid_json")
        if not isinstance(body, dict):
            raise HTTPException(status_code=400, detail="invalid_payload")
        t = _resolve_tenant(body.get("tenant"))
        status = str(body.get("status") or "").strip()
        if status not in {"uploaded", "confirming", "done", "failed"}:
            raise HTTPException(status_code=400, detail="invalid_status")
        argv = ["photo", "status", "--tenant", t, "--id", photo_id, "--status", status]
        if body.get("count") is not None:
            argv.extend(["--count", str(int(body["count"]))])
        if body.get("draft") is not None:
            argv.extend(["--draft", str(body["draft"])])
        code, out, err = _run_cli_capture(argv, cfg.data_root)
        if code != 0:
            raise HTTPException(status_code=500, detail={"ok": False, "error": err or "photo_status_failed"})
        return _parse_cli_output(out)

    @app.get("/v1/agent/followups/due")
    def agent_due_followups(
        mode: str = Query(..., pattern="^(direct|think)$"),
        tenant: str | None = Query(default=None),
        _: None = Depends(require_agent_auth),
    ) -> Any:
        t = _resolve_tenant(tenant)
        code, out, err = _run_cli_capture(
            ["followup", "dispatch", "--tenant", t, "--mode", mode],
            cfg.data_root,
        )
        if code != 0:
            raise HTTPException(status_code=500, detail={"ok": False, "error": err or "dispatch_failed"})
        return _parse_cli_output(out)

    @app.post("/v1/agent/command")
    async def agent_command(
        request: Request,
        _: None = Depends(require_agent_auth),
    ) -> Any:
        """
        白名单受限业务命令转发（供跨机 Agent 执行 todo/trip/parcel/takeout/event/followup/profile 等读写），
        禁止执行 device/cleanup 等高危运维命令。
        """
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail="invalid_json")
        if not isinstance(body, dict) or not isinstance(body.get("argv"), list) or not body["argv"]:
            raise HTTPException(status_code=400, detail="argv_must_be_non_empty_list")
        argv = [str(x) for x in body["argv"]]
        if argv[0] not in _ALLOWED_CLI_COMMANDS:
            raise HTTPException(status_code=403, detail={"ok": False, "error": "command_not_allowed"})
        if any(a == "--data-root" or a.startswith("--data-root=") for a in argv):
            raise HTTPException(status_code=403, detail={"ok": False, "error": "data_root_override_forbidden"})

        code, out, err = _run_cli_capture(argv, cfg.data_root)
        if code != 0:
            raise HTTPException(status_code=400, detail={"ok": False, "error": err or "command_failed"})
        return _parse_cli_output(out)

    @app.post("/v1/agent/pair")
    async def agent_create_pair_code(
        request: Request,
        _: None = Depends(require_agent_auth),
    ) -> dict[str, Any]:
        """创建一个 5 分钟有效、消费一次即销毁的手机配对短码。"""
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail="invalid_json")
        if not isinstance(body, dict):
            raise HTTPException(status_code=400, detail="invalid_payload")
        url = str(body.get("url") or "").strip().rstrip("/")
        device_id = str(body.get("device_id") or "").strip()
        token = str(body.get("token") or "").strip()
        ttl_sec = int(body.get("ttl_sec") or 300)
        if not url or not device_id or not token:
            raise HTTPException(status_code=400, detail="missing_url_device_id_or_token")
        code, actual_ttl = pair_store.create(
            {"url": url, "device_id": device_id, "token": token},
            ttl_sec=ttl_sec,
        )
        return {
            "ok": True,
            "code": code,
            "ttl_sec": actual_ttl,
            "pair_url": f"{url}/v1/pair/{code}",
        }
