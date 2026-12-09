"""
30 秒级精准投递器与可插拔 Agent 唤醒层（零额外手机耗电、零闲时 Token）：
在常驻 FastAPI 单进程服务内静默轮询本地 SQLite，
仅当存在精确到点的 agent_followups（direct / think）、情境解封的 deferred_alerts
或高时效履约通知 / 拍照速记时，按配置后端立即唤醒下游 Agent：
- hermes_jobs_lock：同机 Hermes Agent 零子进程原子写 jobs.json 秒级唤醒；
- webhook：向 OpenClaw / n8n / 自建 Bot 发送带 HMAC-SHA256 签名的标准 JSON Webhook；
- none：仅静默入库，由外部 Agent 定时轮询。
"""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import logging
import os
import tempfile
import time
import urllib.error
import urllib.request
from datetime import datetime
from pathlib import Path
from typing import Any, Callable

try:
    import fcntl
except ImportError:  # pragma: no cover - Windows 本地开发测试环境无 fcntl
    fcntl = None  # type: ignore[assignment]

from app.config import ConfigManager, get_default_tenant
from app.context_engine import (
    count_releasable_deferred,
    has_due_followups,
    infer_user_context,
)
from app.db import CST, TenantDB
from app.privacy import is_high_priority_notification

logger = logging.getLogger("life_assistant.dispatcher")

_RESTORE_KEY = "manual_run_restore_at"

_KIND_TO_HERMES_BASE: dict[str, str] = {
    "direct": "生活助手-精准直发",
    "think": "生活助手-自主思考",
    "urgent_inbox": "生活助手-收件箱处理",
    "photo_uploaded": "生活助手-收件箱处理",
}

_KIND_TO_WEBHOOK_EVENT: dict[str, str] = {
    "direct": "followup.direct",
    "think": "followup.think",
    "urgent_inbox": "inbox.urgent",
    "photo_uploaded": "photo.uploaded",
}


def resolve_hermes_jobs_file(jobs_file: Path | None = None) -> Path:
    """解析 Hermes cron/jobs.json 路径：优先显式参数，其次环境变量，最后 ~/.hermes。"""
    if jobs_file is not None:
        return jobs_file
    env_file = os.environ.get("LA_HERMES_JOBS_FILE", "").strip()
    if env_file:
        return Path(env_file)
    hermes_home = os.environ.get("LA_HERMES_HOME", "").strip()
    if hermes_home:
        return Path(hermes_home) / "cron" / "jobs.json"
    return Path.home() / ".hermes" / "cron" / "jobs.json"


def resolve_trigger_backend(backend: str | None = None) -> str:
    """解析触发器后端：hermes_jobs_lock | webhook | none。"""
    raw = (backend if backend is not None else os.environ.get("LA_TRIGGER_BACKEND", "")).strip().lower()
    if raw in {"hermes", "hermes_jobs_lock", "jobs_lock"}:
        return "hermes_jobs_lock"
    if raw == "webhook":
        return "webhook"
    if raw in {"none", "off", "disabled"}:
        return "none"
    # 未显式配置 LA_TRIGGER_BACKEND 时的智能回退（完全向后兼容既有部署）
    if os.environ.get("LA_HERMES_TRIGGER_ENABLED", "0") == "1":
        return "hermes_jobs_lock"
    if os.environ.get("LA_WEBHOOK_URL", "").strip():
        return "webhook"
    return "none"


def candidate_hermes_job_names(kind: str, tenant: str) -> list[str]:
    """
    同时兼容单人无后缀任务名（如 `生活助手-收件箱处理`）与多租户标签任务名
    （如 `生活助手-收件箱处理(A)` / `生活助手-收件箱处理(DEFAULT)`）。
    """
    base = _KIND_TO_HERMES_BASE.get(kind, kind)
    tag = tenant.upper()
    default_t = get_default_tenant()
    if tenant == default_t:
        return [base, f"{base}({tag})"]
    return [f"{base}({tag})", base]


def _is_manual_queued(job: dict[str, Any]) -> bool:
    """判断任务是否已处于待认领的手动立即执行状态（与 Hermes extra_fire.queued 语义一致）。"""
    marker = job.get("manual_run_at")
    return marker is not None and marker == job.get("next_run_at") and _RESTORE_KEY in job


def _acquire_jobs_lock(lock_path: Path, timeout_sec: float = 3.0) -> Any | None:
    """获取 Hermes 官方同款 .jobs.lock 跨进程排他锁，防止与 gateway 并发写冲突。"""
    if fcntl is None:
        return None
    lock_path.parent.mkdir(parents=True, exist_ok=True)
    fd = lock_path.open("a+", encoding="utf-8")
    deadline = time.monotonic() + max(0.2, timeout_sec)
    while True:
        try:
            fcntl.flock(fd.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            return fd
        except OSError:
            if time.monotonic() >= deadline:
                fd.close()
                return None
            time.sleep(0.05)


def _release_jobs_lock(fd: Any | None) -> None:
    if fd is None:
        return
    try:
        if fcntl is not None:
            fcntl.flock(fd.fileno(), fcntl.LOCK_UN)
    except OSError:
        pass
    finally:
        try:
            fd.close()
        except OSError:
            pass


def trigger_hermes_job_by_name(
    job_name: str | list[str],
    *,
    enabled: bool | None = None,
    hermes_bin: str | None = None,
    jobs_file: Path | None = None,
    timeout_sec: int = 25,
) -> bool:
    """
    零子进程、零额外内存原子唤醒指定的 Hermes cron 任务：
    直接持有 `<cron_dir>/.jobs.lock` 排他锁，按 Hermes 官方 `extra_fire.py` 规范
    写入 `next_run_at = manual_run_at = now` 与 `manual_run_restore_at` 后原子替换 `jobs.json`，
    彻底避免冷启动 ~145MB 的 `hermes` CLI 子进程导致 cgroup OOM 杀死网关。
    """
    del hermes_bin, timeout_sec  # 保留参数签名兼容既有调用方与单元测试
    is_enabled = (
        enabled
        if enabled is not None
        else (
            os.environ.get("LA_HERMES_TRIGGER_ENABLED", "0") == "1"
            or resolve_trigger_backend() == "hermes_jobs_lock"
        )
    )
    if not is_enabled:
        return False

    jfile = resolve_hermes_jobs_file(jobs_file)
    if not jfile.exists():
        return False

    names = [job_name] if isinstance(job_name, str) else list(job_name)
    lock_fd = _acquire_jobs_lock(jfile.parent / ".jobs.lock", timeout_sec=3.0)
    try:
        data = json.loads(jfile.read_text(encoding="utf-8"))
        jobs = data.get("jobs", [])
        if not isinstance(jobs, list):
            return False

        target = None
        for candidate in names:
            target = next(
                (j for j in jobs if isinstance(j, dict) and j.get("name") == candidate),
                None,
            )
            if target is not None:
                break
        if not target:
            return False
        # 若该任务处于暂停或禁用状态，绝不强制触发
        if target.get("paused") or target.get("state") == "paused" or target.get("enabled") is False:
            return False
        # 终态一次性任务不可再触发
        if target.get("state") in {"completed", "expired", "cancelled", "failed_terminal"}:
            return False
        # 防并发重入：已被 gateway 认领执行中，或已排入 manual_run_at 等待下一 tick
        if target.get("fire_claim"):
            return False
        if _is_manual_queued(target) or (
            target.get("manual_run_at") and target.get("manual_run_at") == target.get("next_run_at")
        ):
            return False
        if not target.get("id"):
            return False

        manual_run_at = datetime.now(CST).isoformat()
        restore_slot = (
            target.get(_RESTORE_KEY) if _is_manual_queued(target) else target.get("next_run_at")
        )
        target["enabled"] = True
        target["state"] = "scheduled"
        target["paused_at"] = None
        target["paused_reason"] = None
        target["next_run_at"] = manual_run_at
        target["manual_run_at"] = manual_run_at
        target[_RESTORE_KEY] = restore_slot
        target["manual_run_prompt"] = None

        serialized = json.dumps(data, ensure_ascii=False, indent=2)
        tmp_fd, tmp_name = tempfile.mkstemp(prefix=".jobs.", suffix=".tmp", dir=str(jfile.parent))
        try:
            with os.fdopen(tmp_fd, "w", encoding="utf-8") as f:
                f.write(serialized)
                f.flush()
                os.fsync(f.fileno())
            os.replace(tmp_name, jfile)
        except Exception:
            try:
                os.unlink(tmp_name)
            except OSError:
                pass
            raise

        logger.info("atomic wake queued for hermes job=%s id=%s", target.get("name"), target.get("id"))
        return True
    except Exception as exc:
        logger.warning("atomic wake failed for hermes jobs=%s err=%s", names, exc)
        return False
    finally:
        _release_jobs_lock(lock_fd)


def build_webhook_payload(
    kind: str,
    *,
    tenant: str,
    summary_hint: str = "",
    extra: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """构造面向 OpenClaw / n8n / 自建 Bot 的标准 Webhook JSON 载荷。"""
    event_name = _KIND_TO_WEBHOOK_EVENT.get(kind, kind)
    if kind in {"urgent_inbox", "photo_uploaded"}:
        pull_cmd = "la-cli inbox list --stable"
        pull_ep = "/v1/agent/inbox"
    elif kind == "direct":
        pull_cmd = "la-cli followup dispatch --mode direct"
        pull_ep = "/v1/agent/followups/due?mode=direct"
    elif kind == "think":
        pull_cmd = "la-cli followup dispatch --mode think"
        pull_ep = "/v1/agent/followups/due?mode=think"
    else:
        pull_cmd = "la-cli doctor"
        pull_ep = "/v1/agent/doctor"

    payload: dict[str, Any] = {
        "event": event_name,
        "kind": kind,
        "tenant": tenant,
        "timestamp": datetime.now(CST).isoformat(timespec="seconds"),
        "summary_hint": summary_hint,
        "pull_command": pull_cmd,
        "pull_endpoint": pull_ep,
    }
    if extra:
        payload["extra"] = extra
    return payload


def send_webhook_event(
    kind: str,
    *,
    tenant: str,
    summary_hint: str = "",
    extra: dict[str, Any] | None = None,
    webhook_url: str | None = None,
    webhook_secret: str | None = None,
    timeout_sec: int = 8,
    opener: Callable[[urllib.request.Request, int], Any] | None = None,
) -> bool:
    """
    发送标准化 JSON Webhook（可选 HMAC-SHA256 签名 `X-LA-Signature`），
    纯标准库零第三方依赖，供 OpenClaw / n8n / Dify / 自建机器人即时接收唤醒事件。
    """
    url = (webhook_url if webhook_url is not None else os.environ.get("LA_WEBHOOK_URL", "")).strip()
    if not url or not (url.startswith("http://") or url.startswith("https://")):
        return False

    secret = (
        webhook_secret
        if webhook_secret is not None
        else os.environ.get("LA_WEBHOOK_SECRET", "")
    ).strip()
    payload = build_webhook_payload(kind, tenant=tenant, summary_hint=summary_hint, extra=extra)
    raw_body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    headers = {
        "Content-Type": "application/json; charset=utf-8",
        "User-Agent": "LifeAssistant-Gateway/1.0",
        "X-LA-Event": payload["event"],
    }
    if secret:
        sig = hmac.new(secret.encode("utf-8"), raw_body, hashlib.sha256).hexdigest()
        headers["X-LA-Signature"] = f"sha256={sig}"

    req = urllib.request.Request(url, data=raw_body, headers=headers, method="POST")
    try:
        if opener is not None:
            resp = opener(req, timeout_sec)
            status = getattr(resp, "status", 200)
            return 200 <= int(status) < 300
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            return 200 <= int(getattr(resp, "status", 200)) < 300
    except Exception as exc:
        logger.warning("webhook dispatch failed event=%s err=%s", payload["event"], exc)
        return False


def dispatch_trigger(
    kind: str,
    tenant: str,
    *,
    summary_hint: str = "",
    extra: dict[str, Any] | None = None,
    backend: str | None = None,
    jobs_file: Path | None = None,
    webhook_url: str | None = None,
    webhook_secret: str | None = None,
) -> bool:
    """统一唤醒入口：根据配置的触发器后端路由至 Hermes 原子锁、Webhook 或静默模式。"""
    resolved = resolve_trigger_backend(backend)
    if resolved == "none":
        return False
    if resolved == "webhook":
        return send_webhook_event(
            kind,
            tenant=tenant,
            summary_hint=summary_hint,
            extra=extra,
            webhook_url=webhook_url,
            webhook_secret=webhook_secret,
        )
    if resolved == "hermes_jobs_lock":
        return trigger_hermes_job_by_name(
            candidate_hermes_job_names(kind, tenant),
            enabled=True,
            jobs_file=jobs_file,
        )
    return False


class FollowupDispatcher:
    """轻量 30 秒级精准投递器：带按租户/类型的防重入冷却锁。"""

    def __init__(
        self,
        cfg: ConfigManager,
        get_db: Callable[[str], TenantDB],
        trigger_fn: Callable[[str], bool] | None = None,
        dispatch_fn: Callable[[str, str, str], bool] | None = None,
        interval_sec: int = 30,
        cooldown_sec: int = 45,
        urgent_inbox_cooldown_sec: int = 120,
    ) -> None:
        self.cfg = cfg
        self.get_db = get_db
        self.trigger_fn = trigger_fn
        self.dispatch_fn = dispatch_fn
        self.interval_sec = max(5, int(interval_sec))
        self.cooldown_sec = max(10, int(cooldown_sec))
        self.urgent_inbox_cooldown_sec = max(30, int(urgent_inbox_cooldown_sec))
        self._last_trigger: dict[tuple[str, str], float] = {}

    def _cooldown_for(self, kind: str) -> int:
        if kind == "urgent_inbox":
            return self.urgent_inbox_cooldown_sec
        return self.cooldown_sec

    def _can_trigger(self, tenant: str, kind: str, mono_now: float) -> bool:
        prev = self._last_trigger.get((tenant, kind))
        if prev is not None and (mono_now - prev) < self._cooldown_for(kind):
            return False
        return True

    def _mark_triggered(self, tenant: str, kind: str, mono_now: float) -> None:
        self._last_trigger[(tenant, kind)] = mono_now

    def mark_triggered_external(
        self, tenant: str, kind: str, monotonic_now: float | None = None
    ) -> None:
        """供 FastAPI 接入层在实时触发成功后同步写入冷却时间戳，避免 30 秒轮询重复唤醒。"""
        mono = monotonic_now if monotonic_now is not None else time.monotonic()
        self._mark_triggered(tenant, kind, mono)

    def _fire(self, kind: str, tenant: str, legacy_job_name: str, summary_hint: str) -> bool:
        if self.dispatch_fn is not None:
            return bool(self.dispatch_fn(kind, tenant, summary_hint))
        if self.trigger_fn is not None:
            return bool(self.trigger_fn(legacy_job_name))
        return dispatch_trigger(kind, tenant, summary_hint=summary_hint)

    def scan_once(
        self,
        now: datetime | None = None,
        monotonic_now: float | None = None,
    ) -> list[tuple[str, str, str]]:
        """
        执行单轮全租户静默探测：
        - 仅在有到期且满足当前情境/频控条件的任务时才触发对应下游唤醒；
        - 返回本次实际触发的 (tenant, kind, target_label) 列表。
        """
        cur_now = now or datetime.now(CST)
        mono = monotonic_now if monotonic_now is not None else time.monotonic()
        triggered: list[tuple[str, str, str]] = []

        for tenant in self.cfg.list_tenants():
            db_path = self.cfg.tenant_db_path(tenant)
            if not db_path.exists():
                continue

            rules = self.cfg.get_rules(tenant)
            db = self.get_db(tenant)
            try:
                with db.connect() as conn:
                    ctx = infer_user_context(conn, rules, cur_now)
                    need_direct = (
                        has_due_followups(conn, rules, cur_now, mode="direct", ctx=ctx)
                        or count_releasable_deferred(conn, rules, cur_now, ctx) > 0
                    )
                    need_think = has_due_followups(conn, rules, cur_now, mode="think", ctx=ctx)
                    need_urgent_inbox = self._has_urgent_pending_notifications(conn)
            except Exception:
                continue

            tag = tenant.upper()
            if need_direct and self._can_trigger(tenant, "direct", mono):
                job_name = f"生活助手-精准直发({tag})"
                self._mark_triggered(tenant, "direct", mono)
                if self._fire("direct", tenant, job_name, "存在到期的精准直发提醒或情境解封告警"):
                    triggered.append((tenant, "direct", job_name))

            if need_think and self._can_trigger(tenant, "think", mono):
                job_name = f"生活助手-自主思考({tag})"
                self._mark_triggered(tenant, "think", mono)
                if self._fire("think", tenant, job_name, "存在到期的二次思考自主便利贴"):
                    triggered.append((tenant, "think", job_name))

            if need_urgent_inbox and self._can_trigger(tenant, "urgent_inbox", mono):
                job_name = f"生活助手-收件箱处理({tag})"
                if self._fire("urgent_inbox", tenant, job_name, "检测到未处理的高时效履约通知"):
                    self._mark_triggered(tenant, "urgent_inbox", mono)
                    triggered.append((tenant, "urgent_inbox", job_name))

        return triggered

    @staticmethod
    def _has_urgent_pending_notifications(conn: Any) -> bool:
        """检查是否存在尚未处理的高时效履约通知（取件码/外卖取餐码与送达/检票口变更等）。"""
        rows = conn.execute(
            """
            SELECT category_hint, title, text
            FROM pending_notifications
            WHERE status = 'pending'
            ORDER BY created_at DESC
            LIMIT 20
            """
        ).fetchall()
        return any(
            is_high_priority_notification(
                str(r["category_hint"] or ""),
                str(r["title"] or ""),
                str(r["text"] or ""),
            )
            for r in rows
        )

    async def run_forever(self, stop_event: asyncio.Event) -> None:
        """在 FastAPI lifespan 中常驻运行，每隔 interval_sec 静默检查一次。"""
        while not stop_event.is_set():
            try:
                await asyncio.to_thread(self.scan_once)
            except Exception:
                pass
            try:
                await asyncio.wait_for(stop_event.wait(), timeout=self.interval_sec)
            except asyncio.TimeoutError:
                continue
