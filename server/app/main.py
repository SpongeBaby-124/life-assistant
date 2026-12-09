"""生活助手接入服务（FastAPI 规则网关）：严格对齐 Android 客户端 ApiClient.kt。"""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
import json
import os
import re
import zlib
from pathlib import Path
from typing import Any, AsyncIterator

from fastapi import BackgroundTasks, Depends, FastAPI, File, Form, Header, HTTPException, Query, Request, Response, UploadFile
from fastapi.responses import FileResponse, JSONResponse
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from app.agent_api import PairSessionStore, register_agent_routes
from app.config import ConfigManager, DeviceAuth, is_mi_health_enabled
from app.db import TenantDB, extract_local_date, now_iso
from app.dispatcher import (
    FollowupDispatcher,
    dispatch_trigger,
    resolve_hermes_jobs_file,
    resolve_trigger_backend,
    trigger_hermes_job_by_name,
)
from app.mi_health import (
    MiHealthAuthExpiredError,
    MiHealthError,
    MiQrLoginManager,
    delete_secret,
    exchange_pass_token,
    get_account_status,
    mask_user_id,
    save_secret,
    sync_tenant_mi_health,
    update_account_meta,
)
from app.privacy import is_high_priority_notification, process_event

MAX_GZIP_DECOMPRESSED_BYTES = 2 * 1024 * 1024  # 解压后上限 2MB，防压缩炸弹
MAX_PHOTO_BYTES = 5 * 1024 * 1024  # 单张照片上限 5MB
MAX_BATCH_EVENTS = 100
_DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_SAFE_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,80}$")
_SAFE_APK_NAME_RE = re.compile(r"^[A-Za-z0-9._-]{4,80}\.apk$")
_SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")


def _load_latest_release(releases_dir: Path) -> tuple[dict[str, Any], Path] | None:
    """安全加载并校验 releases/latest.json 及对应 APK 文件（杜绝路径穿越与损坏清单）。"""
    manifest = releases_dir / "latest.json"
    if not manifest.is_file():
        return None
    try:
        raw = json.loads(manifest.read_text(encoding="utf-8"))
    except Exception:
        return None
    if not isinstance(raw, dict):
        return None

    try:
        version_code = int(raw.get("version_code") or 0)
        size_bytes = int(raw.get("size_bytes") or 0)
    except (TypeError, ValueError):
        return None
    version_name = str(raw.get("version_name") or "").strip()
    filename = str(raw.get("filename") or "").strip()
    sha256 = str(raw.get("sha256") or "").strip().lower()
    if (
        version_code <= 0
        or not version_name
        or not _SAFE_APK_NAME_RE.match(filename)
        or not _SHA256_HEX_RE.match(sha256)
    ):
        return None

    base_resolved = releases_dir.resolve()
    apk_path = (releases_dir / filename).resolve()
    try:
        apk_path.relative_to(base_resolved)
    except ValueError:
        return None
    if not apk_path.is_file():
        return None

    actual_size = apk_path.stat().st_size
    if actual_size <= 0 or (size_bytes > 0 and actual_size != size_bytes):
        return None

    meta = {
        "has_release": True,
        "version_code": version_code,
        "version_name": version_name,
        "filename": filename,
        "size_bytes": actual_size,
        "sha256": sha256,
        "changelog": str(raw.get("changelog") or "").strip()[:2000],
        "published_at": str(raw.get("published_at") or "").strip(),
        "force": bool(raw.get("force", False)),
        "min_supported_code": int(raw.get("min_supported_code") or 0),
        "download_path": "/v1/app/download",
    }
    return meta, apk_path

HERMES_JOBS_FILE = resolve_hermes_jobs_file()
HERMES_TRIGGER_ENABLED = os.environ.get("LA_HERMES_TRIGGER_ENABLED", "0") == "1"
DISPATCHER_ENABLED = (
    os.environ.get("LA_DISPATCHER_ENABLED", "0") == "1"
    or HERMES_TRIGGER_ENABLED
    or resolve_trigger_backend() != "none"
)
DISPATCH_INTERVAL_SEC = max(5, int(os.environ.get("LA_DISPATCH_INTERVAL_SEC", "30")))


def trigger_hermes_inbox_now(
    tenant: str,
    *,
    kind: str = "urgent_inbox",
    summary_hint: str = "",
    backend: str | None = None,
    jobs_file: Path | None = None,
    webhook_url: str | None = None,
    webhook_secret: str | None = None,
) -> bool:
    """照片或高时效通知入库后立即按已配置的触发后端唤醒下游 Agent（Hermes 原子锁或 Webhook）。"""
    resolved_backend = resolve_trigger_backend(backend)
    if resolved_backend == "hermes_jobs_lock" and backend is None and not HERMES_TRIGGER_ENABLED:
        # 兼容既有单测对模块级 HERMES_TRIGGER_ENABLED 的显式控制
        return False
    return dispatch_trigger(
        kind,
        tenant,
        summary_hint=summary_hint,
        backend=resolved_backend,
        jobs_file=jobs_file or HERMES_JOBS_FILE,
        webhook_url=webhook_url,
        webhook_secret=webhook_secret,
    )


class GzipRequestMiddleware:
    """ASGI 中间件：自动解压客户端发来的 Content-Encoding: gzip 请求体。"""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self.app(scope, receive, send)
            return

        headers = {k.lower(): v for k, v in scope.get("headers", [])}
        if headers.get(b"content-encoding", b"").lower() != b"gzip":
            await self.app(scope, receive, send)
            return

        compressed = bytearray()
        more_body = True
        while more_body:
            msg = await receive()
            if msg["type"] == "http.request":
                compressed.extend(msg.get("body", b""))
                more_body = msg.get("more_body", False)
                if len(compressed) > MAX_GZIP_DECOMPRESSED_BYTES:
                    resp = JSONResponse({"error": "payload_too_large"}, status_code=413)
                    await resp(scope, receive, send)
                    return
            elif msg["type"] == "http.disconnect":
                return

        # 流式限长解压防 Gzip 压缩炸弹 OOM（解压上限 MAX_GZIP_DECOMPRESSED_BYTES）
        try:
            decomp = zlib.decompressobj(16 + zlib.MAX_WBITS)
            chunk = decomp.decompress(bytes(compressed), MAX_GZIP_DECOMPRESSED_BYTES + 1)
            if len(chunk) > MAX_GZIP_DECOMPRESSED_BYTES or decomp.unconsumed_tail:
                resp = JSONResponse({"error": "payload_too_large"}, status_code=413)
                await resp(scope, receive, send)
                return
            tail = decomp.flush(MAX_GZIP_DECOMPRESSED_BYTES - len(chunk) + 1)
            decompressed = chunk + tail
        except Exception:
            resp = JSONResponse({"error": "invalid_gzip"}, status_code=400)
            await resp(scope, receive, send)
            return

        if len(decompressed) > MAX_GZIP_DECOMPRESSED_BYTES:
            resp = JSONResponse({"error": "payload_too_large"}, status_code=413)
            await resp(scope, receive, send)
            return

        # 去掉 content-encoding 头并替换 content-length
        new_headers = [
            (k, v)
            for k, v in scope.get("headers", [])
            if k.lower() not in {b"content-encoding", b"content-length"}
        ]
        new_headers.append((b"content-length", str(len(decompressed)).encode("ascii")))
        scope["headers"] = new_headers

        sent = False

        async def inflated_receive() -> Message:
            nonlocal sent
            if not sent:
                sent = True
                return {"type": "http.request", "body": decompressed, "more_body": False}
            return await receive()

        await self.app(scope, inflated_receive, send)


def create_app(
    data_root: Path | None = None,
    enable_dispatcher: bool | None = None,
    mi_health_enabled: bool | None = None,
    agent_api_key: str | None = None,
    trigger_backend: str | None = None,
    webhook_url: str | None = None,
    webhook_secret: str | None = None,
) -> FastAPI:
    """工厂函数，方便生产启动与单元测试隔离数据目录。"""
    cfg = ConfigManager(data_root=data_root)
    db_cache: dict[str, TenantDB] = {}
    qr_manager = MiQrLoginManager()
    pair_store = PairSessionStore()
    mi_health_on = is_mi_health_enabled() if mi_health_enabled is None else bool(mi_health_enabled)
    dispatcher_on = (
        enable_dispatcher
        if enable_dispatcher is not None
        else (DISPATCHER_ENABLED if data_root is None else False)
    )

    def get_db(tenant: str) -> TenantDB:
        if tenant not in db_cache:
            db_cache[tenant] = TenantDB(cfg.tenant_db_path(tenant))
        return db_cache[tenant]

    def _dispatch_event(kind: str, tenant: str, summary_hint: str) -> bool:
        return trigger_hermes_inbox_now(
            tenant,
            kind=kind,
            summary_hint=summary_hint,
            backend=trigger_backend,
            webhook_url=webhook_url,
            webhook_secret=webhook_secret,
        )

    dispatcher = FollowupDispatcher(
        cfg=cfg,
        get_db=get_db,
        dispatch_fn=_dispatch_event,
        interval_sec=DISPATCH_INTERVAL_SEC,
    )

    @asynccontextmanager
    async def lifespan(_app: FastAPI) -> AsyncIterator[None]:
        stop_event = asyncio.Event()
        task: asyncio.Task[None] | None = None
        if dispatcher_on:
            task = asyncio.create_task(dispatcher.run_forever(stop_event))
        try:
            yield
        finally:
            stop_event.set()
            if task is not None:
                task.cancel()
                try:
                    await task
                except asyncio.CancelledError:
                    pass

    def require_auth(
        authorization: str | None = Header(default=None),
        x_device_id: str | None = Header(default=None, alias="X-Device-Id"),
    ) -> DeviceAuth:
        if not authorization or not authorization.startswith("Bearer "):
            raise HTTPException(status_code=401, detail={"ok": False, "error": "missing_token"})
        token = authorization[len("Bearer ") :].strip()
        auth = cfg.authenticate(token, x_device_id)
        if auth is None:
            raise HTTPException(status_code=401, detail={"ok": False, "error": "invalid_token"})
        return auth

    app = FastAPI(
        title="Life Assistant Ingest Gateway",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        lifespan=lifespan,
    )
    app.add_middleware(GzipRequestMiddleware)

    @app.get("/healthz")
    def healthz() -> dict[str, Any]:
        """本机与 Nginx 健康检查接口。"""
        return {"status": "ok", "time": now_iso(), "dispatcher_enabled": dispatcher_on}

    # ---------- 1) 连通性测试 GET /v1/ping ----------

    @app.get("/v1/ping")
    def ping(auth: DeviceAuth = Depends(require_auth)) -> dict[str, Any]:
        return {
            "ok": True,
            "device_id": auth.device_id,
            "server_time": now_iso(),
            "mode": auth.mode,
        }

    # ---------- 2) 批量事件上传 POST /v1/events ----------

    @app.post("/v1/events")
    async def upload_events(
        background_tasks: BackgroundTasks,
        request: Request,
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail="invalid_json")

        if not isinstance(body, dict) or not isinstance(body.get("events"), list):
            raise HTTPException(status_code=400, detail="events_must_be_list")

        events = body["events"]
        if len(events) > MAX_BATCH_EVENTS:
            raise HTTPException(status_code=413, detail="batch_too_large")

        db = get_db(auth.tenant)
        rules = cfg.get_rules(auth.tenant)

        accepted = 0
        duplicated = 0
        rejected: list[dict[str, str]] = []
        should_wake_inbox = False

        with db.connect() as conn:
            for item in events:
                if not isinstance(item, dict):
                    rejected.append({"event_id": "", "reason": "not_an_object"})
                    continue
                status, reason = process_event(
                    db=db,
                    conn=conn,
                    device_id=auth.device_id,
                    mode=auth.mode,
                    rules=rules,
                    envelope=item,
                )
                if status == "accepted":
                    accepted += 1
                    if item.get("type") == "notify.raw":
                        ev_id = str(item.get("event_id") or "").strip()
                        if ev_id:
                            queued_row = conn.execute(
                                "SELECT category_hint, title, text FROM pending_notifications WHERE event_id = ? AND status = 'pending'",
                                (ev_id,),
                            ).fetchone()
                            if queued_row is not None and is_high_priority_notification(
                                str(queued_row["category_hint"] or ""),
                                str(queued_row["title"] or ""),
                                str(queued_row["text"] or ""),
                            ):
                                should_wake_inbox = True
                elif status == "duplicated":
                    duplicated += 1
                else:
                    rejected.append(
                        {
                            "event_id": str(item.get("event_id") or ""),
                            "reason": reason or "invalid_payload",
                        }
                    )

        if should_wake_inbox:
            def _wake_and_mark(tenant_id: str) -> None:
                if _dispatch_event("urgent_inbox", tenant_id, "收到高时效履约通知（取件码/外卖送达/行程变更）"):
                    dispatcher.mark_triggered_external(tenant_id, "urgent_inbox")

            background_tasks.add_task(_wake_and_mark, auth.tenant)

        return {"accepted": accepted, "duplicated": duplicated, "rejected": rejected}

    # ---------- 3) 上传手写待办照片 POST /v1/todo/photos ----------

    @app.post("/v1/todo/photos")
    async def upload_photo(
        background_tasks: BackgroundTasks,
        photo_id: str = Form(...),
        taken_at: str = Form(...),
        note: str = Form(default=""),
        file: UploadFile = File(...),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        if not _SAFE_ID_RE.match(photo_id):
            raise HTTPException(status_code=400, detail="invalid_photo_id")

        content = await file.read(MAX_PHOTO_BYTES + 1)
        if len(content) == 0:
            raise HTTPException(status_code=400, detail="empty_file")
        if len(content) > MAX_PHOTO_BYTES:
            raise HTTPException(status_code=413, detail="photo_too_large")

        # 校验 JPEG / PNG 魔数，拒绝非图片文件
        is_jpeg = content[:3] == b"\xff\xd8\xff"
        is_png = content[:8] == b"\x89PNG\r\n\x1a\n"
        if not (is_jpeg or is_png):
            raise HTTPException(status_code=400, detail="unsupported_image_format")

        db = get_db(auth.tenant)
        local_date = extract_local_date(taken_at)
        now = now_iso()

        with db.connect() as conn:
            existing = conn.execute(
                "SELECT status FROM todo_scans WHERE photo_id = ?", (photo_id,)
            ).fetchone()
            if existing is not None:
                return {
                    "photo_id": photo_id,
                    "status": existing["status"],
                    "duplicated": True,
                }

            ext = "jpg" if is_jpeg else "png"
            day_dir = cfg.tenant_inbox_dir(auth.tenant) / local_date
            day_dir.mkdir(parents=True, exist_ok=True)
            img_path = day_dir / f"{photo_id}.{ext}"
            img_path.write_bytes(content)

            conn.execute(
                """
                INSERT INTO todo_scans (
                    photo_id, device_id, taken_at, local_date, note, image_path,
                    status, items_count, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, 'uploaded', 0, ?, ?)
                """,
                (
                    photo_id,
                    auth.device_id,
                    taken_at,
                    local_date,
                    note.strip()[:100],
                    str(img_path),
                    now,
                    now,
                ),
            )

        # 照片落盘后立即异步唤醒下游 Agent（不用等周期巡检）
        background_tasks.add_task(_dispatch_event, "photo_uploaded", auth.tenant, "用户上传了新的拍照速记图片")
        return {"photo_id": photo_id, "status": "uploaded", "duplicated": False}

    # ---------- 4) 查询照片处理状态 GET /v1/todo/photos ----------

    @app.get("/v1/todo/photos")
    def list_photo_statuses(
        limit: int = Query(default=10, ge=1, le=50),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        db = get_db(auth.tenant)
        with db.connect() as conn:
            rows = conn.execute(
                """
                SELECT photo_id, status, items_count, updated_at
                FROM todo_scans
                WHERE device_id = ?
                ORDER BY created_at DESC
                LIMIT ?
                """,
                (auth.device_id, limit),
            ).fetchall()

        return {
            "items": [
                {
                    "photo_id": r["photo_id"],
                    "status": r["status"],
                    "items_count": int(r["items_count"]),
                    "updated_at": r["updated_at"],
                }
                for r in rows
            ]
        }

    # ---------- 5) 拉取远程配置 GET /v1/config ----------

    @app.get("/v1/config")
    def get_remote_config(
        response: Response,
        if_none_match: str | None = Header(default=None, alias="If-None-Match"),
        auth: DeviceAuth = Depends(require_auth),
    ) -> Any:
        rules = cfg.get_rules(auth.tenant)
        # ETag 纳入租户、设备模式与功能开关（默认关闭保持 vN-tenant-mode，开启附加 -mh1），保证热切换不命中陈旧 304
        mi_suffix = "-mh1" if mi_health_on else ""
        etag = f'"v{rules.version}-{auth.tenant}-{auth.mode}{mi_suffix}"'
        if if_none_match:
            # 兼容 Cloudflare 自动转换的弱 ETag（W/"..."）
            normalized = if_none_match.strip()
            if normalized.startswith("W/"):
                normalized = normalized[2:].strip()
            if normalized == etag:
                return Response(status_code=304, headers={"ETag": etag})
        response.headers["ETag"] = etag
        return rules.to_remote_config(mode=auth.mode, mi_health_enabled=mi_health_on)

    # ---------- 6) 删除指定日期数据 DELETE /v1/data ----------

    @app.delete("/v1/data")
    def delete_day_data(
        date: str = Query(...),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        if not _DATE_RE.match(date):
            raise HTTPException(status_code=400, detail="invalid_date_format")

        db = get_db(auth.tenant)
        deleted_photos = 0
        with db.connect() as conn:
            ev_cur = conn.execute(
                "DELETE FROM events WHERE device_id = ? AND local_date = ?",
                (auth.device_id, date),
            )
            deleted_events = ev_cur.rowcount

            conn.execute(
                "DELETE FROM pending_notifications WHERE device_id = ? AND substr(posted_at, 1, 10) = ?",
                (auth.device_id, date),
            )
            conn.execute(
                "DELETE FROM screen_transitions WHERE device_id = ? AND local_date = ?",
                (auth.device_id, date),
            )
            conn.execute(
                "DELETE FROM sleep_estimates WHERE device_id = ? AND local_date = ?",
                (auth.device_id, date),
            )
            conn.execute(
                "DELETE FROM usage_daily WHERE device_id = ? AND local_date = ?",
                (auth.device_id, date),
            )
            conn.execute(
                "DELETE FROM parking_notes WHERE substr(parked_at, 1, 10) = ?",
                (date,),
            )
            conn.execute(
                "DELETE FROM mi_health_daily WHERE local_date = ?",
                (date,),
            )

            photo_rows = conn.execute(
                "SELECT photo_id, image_path FROM todo_scans WHERE device_id = ? AND local_date = ?",
                (auth.device_id, date),
            ).fetchall()
            for row in photo_rows:
                try:
                    p = Path(row["image_path"])
                    if p.exists():
                        p.unlink()
                except OSError:
                    pass
                deleted_photos += 1

            conn.execute(
                "DELETE FROM todo_scans WHERE device_id = ? AND local_date = ?",
                (auth.device_id, date),
            )
            db.write_audit(
                conn,
                actor=auth.device_id,
                action="delete_day_data",
                detail=f"date={date}, events={deleted_events}, photos={deleted_photos}",
            )

        return {
            "ok": True,
            "deleted_events": deleted_events,
            "deleted_photos": deleted_photos,
        }

    # ---------- 7) 小米运动健康（默认关闭的可选实验模块，需 LA_MI_HEALTH_ENABLED=1）----------

    def require_mi_health_enabled() -> None:
        if not mi_health_on:
            raise HTTPException(
                status_code=404,
                detail={"ok": False, "error": "mi_health_disabled"},
            )

    @app.get("/v1/mi-health/status")
    def mi_health_status(
        _: None = Depends(require_mi_health_enabled),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        """查询当前租户小米运动健康绑定状态与最新手环摘要（绝不返回任何令牌）。"""
        db = get_db(auth.tenant)
        return get_account_status(cfg, db, auth.tenant)

    @app.post("/v1/mi-health/qr/start")
    async def mi_health_qr_start(
        _: None = Depends(require_mi_health_enabled),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        """向小米官方申请扫码登录二维码 PNG（Base64）与跳转确认链接。"""
        try:
            return await asyncio.to_thread(qr_manager.start_session, auth.tenant)
        except MiHealthError as exc:
            raise HTTPException(status_code=502, detail={"ok": False, "error": str(exc)})

    @app.get("/v1/mi-health/qr/poll")
    async def mi_health_qr_poll(
        session_id: str = Query(..., min_length=8, max_length=64),
        _: None = Depends(require_mi_health_enabled),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        """轮询扫码授权进度；扫码确认后自动落盘租户隔离凭据并立即同步一次手环数据。"""
        db = get_db(auth.tenant)
        return await asyncio.to_thread(qr_manager.poll_session, cfg, db, auth.tenant, session_id)

    @app.post("/v1/mi-health/credentials")
    async def mi_health_save_credentials(
        request: Request,
        _: None = Depends(require_mi_health_enabled),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        """接收 App 内置小米官方网页登录提取的 userId + passToken，现场验证换票并落盘。"""
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=400, detail={"ok": False, "error": "invalid_json"})
        user_id = str(body.get("user_id") or "").strip()
        pass_token = str(body.get("pass_token") or "").strip()
        region = str(body.get("region") or "cn").strip().lower() or "cn"
        if not user_id or not pass_token:
            raise HTTPException(
                status_code=400, detail={"ok": False, "error": "missing_user_id_or_pass_token"}
            )

        db = get_db(auth.tenant)
        try:
            secret = await asyncio.to_thread(exchange_pass_token, user_id, pass_token, region=region)
        except MiHealthAuthExpiredError as exc:
            raise HTTPException(status_code=422, detail={"ok": False, "error": str(exc)})
        except MiHealthError as exc:
            raise HTTPException(status_code=502, detail={"ok": False, "error": str(exc)})

        save_secret(cfg, auth.tenant, secret)
        update_account_meta(db, user_id=secret["user_id"], status="bound", region=region, last_error="")

        sync_res = await asyncio.to_thread(sync_tenant_mi_health, cfg, db, auth.tenant, days=3)
        return {
            "ok": True,
            "bound": True,
            "mi_user_id_masked": mask_user_id(secret["user_id"]),
            "synced_days": int(sync_res.get("synced_days", 0)),
        }

    @app.post("/v1/mi-health/sync")
    async def mi_health_sync_now(
        days: int = Query(default=3, ge=1, le=14),
        _: None = Depends(require_mi_health_enabled),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        """立即触发一次当前租户的小米云手环数据同步。"""
        db = get_db(auth.tenant)
        return await asyncio.to_thread(sync_tenant_mi_health, cfg, db, auth.tenant, days=days)

    @app.delete("/v1/mi-health")
    def mi_health_unbind(
        _: None = Depends(require_mi_health_enabled),
        auth: DeviceAuth = Depends(require_auth),
    ) -> dict[str, Any]:
        """解绑并彻底删除当前租户保存在服务器上的小米账号凭据文件。"""
        db = get_db(auth.tenant)
        removed = delete_secret(cfg, auth.tenant)
        with db.connect() as conn:
            conn.execute("DELETE FROM mi_health_account")
            db.write_audit(conn, auth.device_id, "mi_health_unbind", f"secret_removed={removed}")
        return {"ok": True, "bound": False, "secret_removed": removed}

    # ---------- 8) 客户端远程一键更新（强制设备 Token 鉴权，严防公网刷爆 CDT 流量）----------

    @app.get("/v1/app/latest")
    def app_latest_release(auth: DeviceAuth = Depends(require_auth)) -> dict[str, Any]:
        """查询当前云端发布的最新 Android 客户端版本元信息。"""
        del auth  # require_auth 已完成设备身份与 Token 校验
        loaded = _load_latest_release(cfg.releases_dir())
        if loaded is None:
            return {"has_release": False}
        meta, _ = loaded
        return {k: v for k, v in meta.items() if k != "filename"}

    @app.get("/v1/app/download")
    def app_download_release(
        version_code: int | None = Query(default=None, ge=1),
        auth: DeviceAuth = Depends(require_auth),
    ) -> FileResponse:
        """
        流式下发已签名的最新 APK：
        - 必须携带有效设备 Bearer Token + X-Device-Id，未授权扫描一律 401；
        - 仅允许读取 latest.json 白名单登记的合法 APK，附带 SHA-256 校验头。
        """
        loaded = _load_latest_release(cfg.releases_dir())
        if loaded is None:
            raise HTTPException(status_code=404, detail="no_release_available")
        meta, apk_path = loaded
        if version_code is not None and version_code != meta["version_code"]:
            raise HTTPException(status_code=409, detail="release_version_changed")

        db = get_db(auth.tenant)
        with db.connect() as conn:
            db.write_audit(
                conn,
                actor=auth.device_id,
                action="app_apk_download",
                detail=f"version={meta['version_name']}({meta['version_code']}) size={meta['size_bytes']}",
            )

        return FileResponse(
            path=str(apk_path),
            media_type="application/vnd.android.package-archive",
            filename=apk_path.name,
            headers={
                "X-Apk-Sha256": meta["sha256"],
                "X-App-Version-Code": str(meta["version_code"]),
                "Cache-Control": "no-store",
            },
        )

    register_agent_routes(
        app,
        cfg,
        get_db,
        pair_store,
        agent_api_key=agent_api_key,
        mi_health_enabled=mi_health_on,
        trigger_backend=trigger_backend,
    )

    return app


app = create_app()
