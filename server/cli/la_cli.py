#!/usr/bin/env python3
"""
生活助手受限命令行工具（la-cli）：供 Hermes / OpenClaw / 运维脚本安全读写个人生活数据。
默认运行在单人模式（--tenant 可省略，默认读取 LA_DEFAULT_TENANT，回退为 default）；
同时底层保留物理分库能力，支持在多成员场景下通过 --tenant 严格隔离。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import secrets
import sys
import urllib.request
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any

import yaml

# 允许直接作为脚本执行时导入 /opt/life-assistant/app
ROOT = Path(__file__).resolve().parent.parent
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from app.agent_api import build_doctor_report  # noqa: E402
from app.config import ConfigManager, get_default_tenant  # noqa: E402
from app.context_engine import (  # noqa: E402
    claim_due_followups,
    compute_routine_baseline,
    enqueue_deferred_alert,
    evaluate_care_signals,
    evaluate_recurring_alerts,
    expire_old_deferred_alerts,
    expire_stale_followups,
    find_stale_todos,
    flush_deferred_alerts,
    format_bundled_p1_messages,
    get_daily_nudge_budget,
    get_muted_alert_types,
    infer_user_context,
    is_quiet_hour,
    list_upcoming_recurring,
    load_user_profile,
    parse_iso_cst,
    record_nudge,
)
from app.db import CST, TenantDB, now_iso  # noqa: E402
from app.mi_health import get_account_status, sync_tenant_mi_health  # noqa: E402
from app.privacy import is_clock_alarm  # noqa: E402


def _get_ctx(tenant: str, data_root: str | None = None) -> tuple[ConfigManager, TenantDB]:
    cfg = ConfigManager(Path(data_root) if data_root else None)
    return cfg, TenantDB(cfg.tenant_db_path(tenant))


def _dump(data: Any) -> None:
    print(json.dumps(data, ensure_ascii=False, indent=2))


def _latest_clock_alarm(conn: Any) -> Any:
    """返回最近一条来自系统时钟应用（或清空闹钟快照）的 alarm.next 事件。"""
    for row in conn.execute(
        "SELECT ts, payload_json FROM events WHERE type = 'alarm.next' ORDER BY ts DESC LIMIT 50"
    ).fetchall():
        try:
            payload = json.loads(row["payload_json"])
        except (TypeError, ValueError):
            continue
        if isinstance(payload, dict) and is_clock_alarm(payload):
            return row
    return None


def _resolve_now(now_override: str | None = None) -> datetime:
    """解析可选的测试时间覆盖，否则返回当前东八区时间。"""
    if now_override:
        parsed = parse_iso_cst(now_override)
        if parsed is not None:
            return parsed
    return datetime.now(CST)


# 保持向后兼容，供历史单测直接调用
_is_quiet_hour = is_quiet_hour


# ---------- inbox 子命令 ----------


def cmd_inbox_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        photos = [
            dict(r)
            for r in conn.execute(
                """
                SELECT photo_id, device_id, taken_at, note, image_path, status
                FROM todo_scans
                WHERE status = 'uploaded'
                ORDER BY created_at ASC
                """
            ).fetchall()
        ]
        notifs = [
            dict(r)
            for r in conn.execute(
                """
                SELECT event_id, device_id, package_name, app_name, category_hint, title, text, posted_at
                FROM pending_notifications
                WHERE status = 'pending'
                ORDER BY created_at ASC
                LIMIT 30
                """
            ).fetchall()
        ]

    if args.stable:
        # 供 Hermes --monitor-script 使用：输出确定性、无当前时间戳，无变化时跳过大模型调用
        if not photos and not notifs:
            print("IDLE")
            return
        lines: list[str] = [f"PENDING_WORK tenant={args.tenant}"]
        for p in photos:
            lines.append(
                f"PHOTO id={p['photo_id']} taken_at={p['taken_at']} path={p['image_path']} note={p['note']}"
            )
        for n in notifs:
            lines.append(
                f"NOTIFY id={n['event_id']} cat={n['category_hint']} app={n['app_name']} pkg={n['package_name']} "
                f"posted_at={n['posted_at']} title={n['title']} text={n['text']}"
            )
        print("\n".join(lines))
        return

    _dump({"tenant": args.tenant, "photos": photos, "notifications": notifs})


def cmd_inbox_mark_notify(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        cur = conn.execute(
            """
            UPDATE pending_notifications
            SET status = ?, processed_at = ?
            WHERE event_id = ?
            """,
            (args.status, now_iso(), args.id),
        )
        db.write_audit(conn, "hermes", "mark_notify", f"id={args.id} status={args.status}")
    _dump({"ok": cur.rowcount > 0, "event_id": args.id, "status": args.status})


# ---------- photo 子命令 ----------


def cmd_photo_status(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        cur = conn.execute(
            """
            UPDATE todo_scans
            SET status = ?, items_count = COALESCE(?, items_count), draft_json = COALESCE(?, draft_json), updated_at = ?
            WHERE photo_id = ?
            """,
            (args.status, args.count, args.draft, now_iso(), args.id),
        )
        db.write_audit(
            conn, "hermes", "photo_status", f"id={args.id} status={args.status} count={args.count}"
        )
    _dump({"ok": cur.rowcount > 0, "photo_id": args.id, "status": args.status})


# ---------- todo 子命令 ----------


def cmd_todo_add(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    with db.connect() as conn:
        cur = conn.execute(
            """
            INSERT INTO commitments (title, due_at, priority, source, scan_id, status, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, 'open', ?, ?)
            """,
            (args.title.strip(), args.due, args.priority, args.source, args.scan, now, now),
        )
        todo_id = cur.lastrowid
        db.write_audit(conn, "hermes", "todo_add", f"id={todo_id} title={args.title[:40]}")
    _dump({"ok": True, "id": todo_id, "title": args.title.strip(), "due_at": args.due})


def cmd_todo_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        if args.status == "all":
            rows = conn.execute(
                "SELECT * FROM commitments ORDER BY status ASC, due_at IS NULL, due_at ASC, id DESC LIMIT 100"
            ).fetchall()
        else:
            rows = conn.execute(
                """
                SELECT * FROM commitments
                WHERE status = ?
                ORDER BY priority DESC, due_at IS NULL, due_at ASC, id DESC
                LIMIT 100
                """,
                (args.status,),
            ).fetchall()
    _dump({"tenant": args.tenant, "items": [dict(r) for r in rows]})


def cmd_todo_update(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    done_at = now if args.status == "done" else None
    with db.connect() as conn:
        cur = conn.execute(
            """
            UPDATE commitments
            SET status = ?,
                title = COALESCE(?, title),
                due_at = COALESCE(?, due_at),
                snooze_until = COALESCE(?, snooze_until),
                done_at = COALESCE(?, done_at),
                updated_at = ?
            WHERE id = ?
            """,
            (args.status, args.title, args.due, args.until, done_at, now, args.id),
        )
        db.write_audit(conn, "hermes", "todo_update", f"id={args.id} status={args.status}")
    _dump({"ok": cur.rowcount > 0, "id": args.id, "status": args.status})


# ---------- trip & parcel 子命令 ----------


def _cancel_related_followups(
    conn: Any,
    keyword: str,
    now: str,
    *,
    related_type: str | None = None,
    related_id: str | None = None,
) -> int:
    """当行程退票/取消或生活事件取消时，自动撤销关联的未发送 agent_followups 便利贴。"""
    kw = (keyword or "").strip()
    total = 0
    if related_type and related_id:
        cur = conn.execute(
            """
            UPDATE agent_followups
            SET status = 'cancelled', updated_at = ?
            WHERE status = 'pending' AND related_type = ? AND related_id = ?
            """,
            (now, related_type, str(related_id)),
        )
        total += cur.rowcount
    if len(kw) >= 2:
        pattern = f"%{kw}%"
        cur = conn.execute(
            """
            UPDATE agent_followups
            SET status = 'cancelled', updated_at = ?
            WHERE status = 'pending'
              AND (
                  UPPER(message) LIKE UPPER(?)
                  OR UPPER(reason) LIKE UPPER(?)
                  OR UPPER(COALESCE(dedupe_key, '')) LIKE UPPER(?)
              )
            """,
            (now, pattern, pattern, pattern),
        )
        total += cur.rowcount
    return total


def cmd_trip_upsert(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    trip_no = args.no.strip().upper()
    dedupe_key = hashlib.sha256(
        f"{args.mode}|{trip_no}|{args.depart[:10]}".encode("utf-8")
    ).hexdigest()[:20]
    now = now_iso()
    cancelled_followups = 0
    is_new = False
    changed_fields: list[str] = []
    with db.connect() as conn:
        existing = conn.execute(
            "SELECT * FROM trips WHERE dedupe_key = ?", (dedupe_key,)
        ).fetchone()
        if existing is None:
            is_new = True
            changed_fields = ["created"]
        else:
            checks = [
                ("depart_at", args.depart),
                ("origin", args.origin),
                ("destination", args.destination),
                ("gate", args.gate),
                ("seat", args.seat),
                ("status", args.status),
            ]
            for col, new_val in checks:
                if new_val is not None and str(new_val).strip() and str(new_val).strip() != str(existing[col] or "").strip():
                    changed_fields.append(col)

        conn.execute(
            """
            INSERT INTO trips (dedupe_key, mode, no, depart_at, origin, destination, gate, seat, status, source_event_id, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(dedupe_key) DO UPDATE SET
                depart_at = COALESCE(excluded.depart_at, trips.depart_at),
                origin = COALESCE(excluded.origin, trips.origin),
                destination = COALESCE(excluded.destination, trips.destination),
                gate = COALESCE(excluded.gate, trips.gate),
                seat = COALESCE(excluded.seat, trips.seat),
                status = excluded.status,
                source_event_id = COALESCE(excluded.source_event_id, trips.source_event_id),
                updated_at = excluded.updated_at
            """,
            (
                dedupe_key,
                args.mode,
                trip_no,
                args.depart,
                args.origin,
                args.destination,
                args.gate,
                args.seat,
                args.status,
                args.event_id,
                now,
            ),
        )
        if str(args.status or "").lower() in {"cancelled", "canceled", "refunded"}:
            cancelled_followups = _cancel_related_followups(conn, trip_no, now)
        db.write_audit(
            conn,
            "hermes",
            "trip_upsert",
            f"{trip_no} {args.depart} {args.status} is_new={is_new} changed={','.join(changed_fields)} cancelled_followups={cancelled_followups}",
        )

    critical_changes = {"created", "depart_at", "gate", "seat", "status"}
    should_notify = is_new or any(f in critical_changes for f in changed_fields)
    _dump(
        {
            "ok": True,
            "dedupe_key": dedupe_key,
            "no": trip_no,
            "status": args.status,
            "is_new": is_new,
            "changed_fields": changed_fields,
            "should_notify": should_notify,
            "duplicate_no_change": not should_notify,
            "cancelled_followups": cancelled_followups,
        }
    )


_CARRIER_ALIASES: tuple[tuple[str, str], ...] = (
    ("顺丰", "顺丰"),
    ("韵达", "韵达"),
    ("中通", "中通"),
    ("圆通", "圆通"),
    ("申通", "申通"),
    ("极兔", "极兔"),
    ("京东", "京东"),
    ("德邦", "德邦"),
    ("百世", "百世"),
    ("天天", "天天"),
    ("跨越", "跨越"),
    ("安能", "安能"),
    ("宅急送", "宅急送"),
    ("邮政", "邮政EMS"),
    ("ems", "邮政EMS"),
    ("菜鸟速递", "菜鸟速递"),
    ("丹鸟", "菜鸟速递"),
)
# 纯占位词、纯驿站/快递柜品牌或电商/支付平台名，不能当作真实快递公司身份
_INVALID_CARRIERS = frozenset(
    {
        "", "未知", "未知快递", "未知承运商", "无", "暂无", "快递", "包裹", "快件",
        "驿站", "快递柜", "自提点", "代收点", "菜鸟", "菜鸟驿站", "菜鸟裹裹",
        "丰巢", "丰巢快递柜", "兔喜", "兔喜驿站", "兔喜生活", "妈妈驿站", "近邻宝", "速递易",
        "支付宝", "淘宝", "天猫", "拼多多", "抖音", "快手", "小红书", "闲鱼", "微信",
    }
)
_STATION_ONLY_CARRIER_TOKENS = (
    "驿站", "快递柜", "代收点", "自提点", "丰巢", "兔喜", "近邻宝", "速递易", "菜鸟裹裹",
)
_GENERIC_STATIONS = frozenset(
    {"", "未知", "未知驿站", "待确认", "待确认驿站", "驿站", "快递柜", "自提点", "代收点", "待领取", "待提货"}
)
_PARCEL_STATUS_RANK = {
    "in_transit": 1,
    "delivering": 2,
    "ready": 3,
    "signed_unconfirmed": 4,
    "picked": 5,
}
_PROXY_SIGN_KEYWORDS = (
    "驿站", "快递柜", "丰巢", "菜鸟", "兔喜", "妈妈驿站", "近邻宝", "速递易",
    "代签", "代收", "放至", "存放", "门卫", "物业", "前台", "取件码", "提货码", "凭码",
)
_GENERIC_PARCEL_KEY = "generic_ready_parcel"
_TAKEOUT_STATUS_RANK = {
    "accepted": 1,
    "preparing": 2,
    "delivering": 3,
    "arriving": 4,
    "delivered": 5,
    "cancelled": 6,
}


def _normalize_carrier(raw: str | None) -> str:
    text = (raw or "").strip()
    if not text or text in _INVALID_CARRIERS:
        return ""
    lower = text.lower()
    for token, canonical in _CARRIER_ALIASES:
        if token in lower:
            return canonical
    if any(tok in text for tok in _STATION_ONLY_CARRIER_TOKENS):
        return ""
    return text


def _has_parcel_identity(carrier: str | None, waybill_tail: str | None) -> bool:
    """判断包裹是否具备有效身份（真实快递公司或 4 位运单尾号），用于杜绝未知件。"""
    return bool(_normalize_carrier(carrier) or _normalize_waybill_tail(waybill_tail))


def _normalize_pickup_code(raw: str | None) -> str:
    text = (raw or "").strip().upper()
    if not text:
        return ""
    return "".join(ch for ch in text if ch.isalnum())


def _normalize_waybill_tail(raw: str | None) -> str:
    text = "".join(ch for ch in (raw or "").strip().upper() if ch.isalnum())
    if len(text) < 4:
        return ""
    return text[-4:]


def _is_generic_station(station: str | None) -> bool:
    return (station or "").strip() in _GENERIC_STATIONS


def _has_proxy_sign_signal(station: str | None, pickup_code: str | None, note: str | None) -> bool:
    """判断本次签收是否带有驿站/柜机/代签/取件码线索（若命中则属于待取件而非本人已取）。"""
    if _normalize_pickup_code(pickup_code):
        return True
    combined = f"{station or ''} {note or ''}"
    return any(k in combined for k in _PROXY_SIGN_KEYWORDS)


def _normalize_incoming_parcel_status(
    raw_status: str | None,
    *,
    station: str | None = None,
    pickup_code: str | None = None,
    note: str | None = None,
    source: str | None = None,
    verified_picked: bool = False,
) -> str:
    """
    将外部传入状态规范化到 5 态模型（in_transit / delivering / ready / signed_unconfirmed / picked）：
    - 凡出现驿站/代签/取件码线索，即使外部传入 signed_unconfirmed 也强制归为 ready；
    - 来源为澎湃负一屏（source == 'minus1'）且卡片干净显示「已签收」（不含驿站/代签/取件码线索）时，
      代表用户已实际取件，直接归为 picked；
    - 来源为外部 App（淘宝/京东/支付宝/快递 App 等）的普通「已签收」且无明确出库凭据时，归为 signed_unconfirmed。
    """
    st = str(raw_status or "ready").strip().lower()
    is_minus1 = (source or "").strip().lower() == "minus1"
    if st in {"signed", "signed_unconfirmed"}:
        if _has_proxy_sign_signal(station, pickup_code, note):
            return "ready"
        if is_minus1:
            return "picked"
        return "signed_unconfirmed"
    if st == "picked":
        if verified_picked or (is_minus1 and not _has_proxy_sign_signal(station, pickup_code, note)):
            return "picked"
        if _has_proxy_sign_signal(station, pickup_code, note) and "出库" not in (note or "") and "取件成功" not in (note or ""):
            return "ready"
        return "picked"
    if st in _PARCEL_STATUS_RANK:
        return st
    return "in_transit"


def _merge_parcel_status(
    old_status: str,
    new_status: str,
    *,
    has_pickup_code: bool = False,
) -> tuple[str, str | None]:
    """
    快递 5 态防假签收仲裁：
    1. 明确 picked（澎湃负一屏已签收、驿站/柜机出库凭据、用户确认）直接终结包裹；
    2. 若旧状态已是 ready（如负一屏待取件或已有取件码），外部 App 的普通 signed_unconfirmed
       禁止覆盖 ready，保持 ready 并附加防假签收备注；
    3. 若旧状态是 signed_unconfirmed，后续负一屏待取或短信取件码到达（ready），允许逆转回 ready；
    4. 常规链路单调前进：in_transit -> delivering -> ready -> picked。
    """
    if new_status == "picked":
        return "picked", None
    if old_status == "picked":
        return "picked", None

    # 核心铁律：ready（待取件）抗外部 App 普通“已签收”覆盖，防止快递员提前点签收导致漏取
    if old_status == "ready" and new_status == "signed_unconfirmed":
        return "ready", "物流端显示已签收(可能为驿站/放门口代签，以实际取件为准)"

    # 核心铁律：signed_unconfirmed 可被后续负一屏待取或短信取件码逆转回 ready
    if old_status == "signed_unconfirmed" and (new_status == "ready" or has_pickup_code):
        return "ready", None

    old_r = _PARCEL_STATUS_RANK.get(old_status, 0)
    new_r = _PARCEL_STATUS_RANK.get(new_status, 0)
    return (new_status if new_r >= old_r else old_status), None


def _merge_note(old_note: str | None, new_note: str | None, extra_note: str | None = None) -> str | None:
    parts: list[str] = []
    for raw in (old_note, new_note, extra_note):
        s = (raw or "").strip()
        if not s:
            continue
        for seg in [x.strip() for x in s.split("；") if x.strip()]:
            if seg not in parts:
                parts.append(seg)
    if not parts:
        return None
    return "；".join(parts[-3:])[:240]


def cmd_parcel_upsert(args: argparse.Namespace) -> None:
    """
    跨渠道快递 5 态防假签收仲裁 + 实体归并（支持负一屏 / 短信脱敏原文 / 菜鸟 / 淘宝 / 支付宝）：
    1. 取件码强锚点（标准化一致即 100% 同一包裹）；
    2. 运单尾号后 4 位 + 承运商强锚点；
    3a. 同归一化承运商 72h 内唯一候选互补归并（无尾号取件码/负一屏已签收可按唯一 ready 精准消歧）；
    3b. 无承运商/无尾号的取件码短信 -> 仅尝试匹配近 6h 唯一缺码 ready 包裹；
    3c. 无承运商/无尾号的纯驿站地址提醒 -> 仅尝试补全唯一缺驿站的 ready 包裹；
    4. 严禁新建“未知件”或占位件：凡既无真实快递公司又无运单尾号、且无法匹配库里已有快递的请求，直接静默跳过！
    """
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    raw_station = (getattr(args, "station", None) or "").strip()
    raw_carrier = (getattr(args, "carrier", None) or "").strip() or None
    norm_carrier = _normalize_carrier(raw_carrier)
    effective_carrier = norm_carrier or None
    raw_code = (getattr(args, "code", None) or "").strip() or None
    norm_code = _normalize_pickup_code(raw_code)
    raw_tail = (getattr(args, "waybill_tail", None) or "").strip() or None
    norm_tail = _normalize_waybill_tail(raw_tail)
    raw_note = (getattr(args, "note", None) or "").strip() or None
    raw_source = (getattr(args, "source", None) or "").strip().lower() or None
    verified_picked = bool(getattr(args, "verified_picked", False))
    event_id = getattr(args, "event_id", None)
    has_identity = bool(norm_carrier or norm_tail)

    cutoff_14d = (datetime.now(CST) - timedelta(days=14)).isoformat(timespec="seconds")
    cutoff_72h = (datetime.now(CST) - timedelta(hours=72)).isoformat(timespec="seconds")
    cutoff_6h = (datetime.now(CST) - timedelta(hours=6)).isoformat(timespec="seconds")

    with db.connect() as conn:
        # 结合原始通知包名自动纠正权威来源（防止调用方遗漏 --source minus1 导致负一屏已签收被误拦截）
        resolved_source = raw_source
        if event_id:
            ev_row = conn.execute(
                "SELECT package_name FROM pending_notifications WHERE event_id = ?",
                (event_id,),
            ).fetchone()
            if ev_row is not None:
                pkg = str(ev_row["package_name"] or "").strip()
                if pkg == "com.miui.personalassistant":
                    resolved_source = "minus1"
                elif pkg == "local.sms.extractor" and not resolved_source:
                    resolved_source = "sms"

        new_status = _normalize_incoming_parcel_status(
            getattr(args, "status", "ready"),
            station=raw_station,
            pickup_code=raw_code,
            note=raw_note,
            source=resolved_source,
            verified_picked=verified_picked,
        )

        # 在途/派送/待确认签收允许驿站为空，仅 ready 缺驿站时落“待确认驿站”
        if raw_station and not _is_generic_station(raw_station):
            station = raw_station
        elif new_status == "ready":
            station = "待确认驿站"
        else:
            station = ""

        raw_active_rows = conn.execute(
            """
            SELECT * FROM parcels
            WHERE status != 'picked' AND updated_at >= ?
            ORDER BY updated_at DESC, id DESC
            """,
            (cutoff_14d,),
        ).fetchall()
        # 仅与具备真实身份（快递公司或运单尾号）的活跃包裹进行归并，忽略历史遗留未知件
        active_rows = [
            r for r in raw_active_rows
            if r["dedupe_key"] != _GENERIC_PARCEL_KEY
            and _has_parcel_identity(r["carrier"], r["waybill_tail"])
        ]

        matched = None
        merge_reason = "new"
        ambiguous_skip = False

        # Level 1: 取件码强锚点
        if norm_code:
            for r in active_rows:
                if _normalize_pickup_code(r["pickup_code"]) == norm_code:
                    matched = r
                    merge_reason = "pickup_code"
                    break

        # Level 2: 运单尾号后 4 位锚点
        if matched is None and norm_tail:
            for r in active_rows:
                r_tail = _normalize_waybill_tail(r["waybill_tail"])
                if not r_tail or r_tail != norm_tail:
                    continue
                r_carrier = _normalize_carrier(r["carrier"])
                if not norm_carrier or not r_carrier or r_carrier == norm_carrier:
                    matched = r
                    merge_reason = "waybill_tail"
                    break

        # Level 3a: 同承运商 72 小时内唯一候选互补归并（严禁多包裹盲猜乱绑）
        if matched is None and norm_carrier:
            candidates = []
            for r in active_rows:
                if str(r["updated_at"]) < cutoff_72h:
                    continue
                r_carrier = _normalize_carrier(r["carrier"])
                if r_carrier != norm_carrier:
                    continue
                r_code = _normalize_pickup_code(r["pickup_code"])
                r_tail = _normalize_waybill_tail(r["waybill_tail"])
                if norm_code and r_code and norm_code != r_code:
                    continue
                if norm_tail and r_tail and norm_tail != r_tail:
                    continue
                complementary = (
                    (not r_code and bool(norm_code))
                    or (bool(r_code) and not norm_code)
                    or (not r_tail and bool(norm_tail))
                    or (bool(r_tail) and not norm_tail)
                    or (r["status"] != new_status)
                    or (_is_generic_station(r["station"]) != _is_generic_station(station))
                    or (not r_code and not norm_code and not r_tail and not norm_tail)
                )
                if complementary:
                    candidates.append(r)

            if len(candidates) == 1:
                matched = candidates[0]
                merge_reason = "carrier_complementary"
            elif len(candidates) > 1:
                # 细化消歧 1：送来取件码时，若同承运商里恰好仅有 1 条已到站待取且缺码 -> 唯一解
                if norm_code and not norm_tail:
                    ready_need_code = [
                        r for r in candidates
                        if r["status"] == "ready" and not _normalize_pickup_code(r["pickup_code"])
                    ]
                    if len(ready_need_code) == 1:
                        matched = ready_need_code[0]
                        merge_reason = "carrier_unique_ready_need_code"
                    else:
                        ambiguous_skip = True
                        merge_reason = "ambiguous_carrier_kept_separate"
                # 细化消歧 2：负一屏无尾号“已签收”(picked) 到达，若同承运商恰好只有 1 条待取(ready) -> 精准消掉该待取件
                elif new_status == "picked" and not norm_tail:
                    ready_same_carrier = [r for r in candidates if r["status"] == "ready"]
                    if len(ready_same_carrier) == 1:
                        matched = ready_same_carrier[0]
                        merge_reason = "carrier_unique_ready_picked"
                    else:
                        ambiguous_skip = True
                        merge_reason = "ambiguous_carrier_kept_separate"
                else:
                    ambiguous_skip = True
                    merge_reason = "ambiguous_carrier_kept_separate"

        # Level 3b: 无承运商/无尾号的取件码短信 -> 尝试关联近 6h 内唯一缺码 ready 包裹
        if matched is None and not ambiguous_skip and new_status == "ready" and norm_code and not has_identity:
            ready_need_code = [
                r for r in active_rows
                if r["status"] == "ready"
                and not _normalize_pickup_code(r["pickup_code"])
                and str(r["ready_at"] or r["updated_at"]) >= cutoff_6h
            ]
            if len(ready_need_code) == 1:
                matched = ready_need_code[0]
                merge_reason = "status_transition_unique_ready"
            elif len(ready_need_code) > 1:
                ambiguous_skip = True
                merge_reason = "ambiguous_ready_skipped"

        # Level 3c: 无承运商/无尾号/无取件码但带有具体驿站名的提醒 -> 仅当库里恰好只有 1 条缺驿站的 ready 包裹时顺手补全驿站
        if (
            matched is None
            and not ambiguous_skip
            and not has_identity
            and not norm_code
            and not _is_generic_station(station)
        ):
            ready_need_station = [
                r for r in active_rows
                if r["status"] == "ready" and _is_generic_station(r["station"])
            ]
            if len(ready_need_station) == 1:
                matched = ready_need_station[0]
                merge_reason = "unique_ready_station_fill"

        # 核心铁律：匹配不上已有快递，且自身既无快递公司又无运单尾号 -> 绝不设置成快递、绝不建“未知件”！
        if matched is None and not has_identity:
            skip_reason = (
                "ambiguous_without_carrier_or_waybill"
                if ambiguous_skip
                else "unmatched_without_carrier_or_waybill"
            )
            db.write_audit(
                conn,
                "hermes",
                "parcel_upsert",
                f"skipped({skip_reason}) station={station or '-'} code={raw_code or '-'}",
            )
            _dump(
                {
                    "ok": True,
                    "skipped": True,
                    "skip_reason": skip_reason,
                    "is_new": False,
                    "merged": False,
                    "should_notify": False,
                    "duplicate_no_change": True,
                }
            )
            return

        if matched is not None:
            old_carrier = matched["carrier"]
            old_station = matched["station"]
            old_code = matched["pickup_code"]
            old_tail = matched["waybill_tail"]
            old_status = matched["status"]
            old_note = matched["note"]
            old_ready_at = matched["ready_at"]

            merged_carrier = effective_carrier if effective_carrier else old_carrier
            if raw_code and old_code and _normalize_pickup_code(raw_code) == _normalize_pickup_code(old_code):
                merged_code = raw_code if (len(raw_code) > len(old_code)) else old_code
            else:
                merged_code = raw_code if raw_code else old_code
            merged_tail = norm_tail if norm_tail else old_tail
            merged_status, status_guard_note = _merge_parcel_status(
                old_status,
                new_status,
                has_pickup_code=bool(merged_code),
            )
            if not _is_generic_station(station):
                merged_station = station
            elif not _is_generic_station(old_station):
                merged_station = old_station
            else:
                merged_station = "待确认驿站" if merged_status == "ready" else (old_station or "")

            merged_note = _merge_note(old_note, raw_note, status_guard_note)
            merged_source = resolved_source or matched["source"]
            merged_ready_at = old_ready_at or (now if merged_status == "ready" else None)

            new_dedupe_key = matched["dedupe_key"]

            changed_fields: list[str] = []
            if (merged_carrier or "") != (old_carrier or ""):
                changed_fields.append("carrier")
            if (merged_station or "") != (old_station or ""):
                changed_fields.append("station")
            if (merged_code or "") != (old_code or ""):
                changed_fields.append("pickup_code")
            if (merged_tail or "") != (old_tail or ""):
                changed_fields.append("waybill_tail")
            if merged_status != old_status:
                changed_fields.append("status")

            conn.execute(
                """
                UPDATE parcels
                SET dedupe_key = ?, carrier = ?, station = ?, pickup_code = ?, waybill_tail = ?,
                    status = ?, note = ?, source = ?, ready_at = ?,
                    source_event_id = COALESCE(?, source_event_id), updated_at = ?
                WHERE id = ?
                """,
                (
                    new_dedupe_key,
                    merged_carrier,
                    merged_station,
                    merged_code,
                    merged_tail,
                    merged_status,
                    merged_note,
                    merged_source,
                    merged_ready_at,
                    event_id,
                    now,
                    matched["id"],
                ),
            )
            should_notify = (
                (old_status != "ready" and merged_status == "ready")
                or (not old_code and bool(merged_code))
            )
            db.write_audit(
                conn,
                "hermes",
                "parcel_upsert",
                f"merged({merge_reason}) id={matched['id']} {merged_station} {old_status}->{merged_status} changed={','.join(changed_fields)}",
            )
            _dump(
                {
                    "ok": True,
                    "id": matched["id"],
                    "dedupe_key": new_dedupe_key,
                    "carrier": merged_carrier,
                    "station": merged_station,
                    "pickup_code": merged_code,
                    "waybill_tail": merged_tail,
                    "status": merged_status,
                    "note": merged_note,
                    "is_new": False,
                    "merged": True,
                    "merge_reason": merge_reason,
                    "changed_fields": changed_fields,
                    "should_notify": should_notify,
                    "duplicate_no_change": not should_notify,
                }
            )
            return

        # 新建记录（已保证必然具备真实快递公司或运单尾号）
        key_raw = f"{station}|{norm_code}|{norm_carrier}|{norm_tail}"
        dedupe_key = hashlib.sha256(key_raw.encode("utf-8")).hexdigest()[:20]

        carrier_to_store = effective_carrier
        ready_at_to_store = now if new_status == "ready" else None
        cur = conn.execute(
            """
            INSERT INTO parcels (
                dedupe_key, carrier, station, pickup_code, waybill_tail,
                status, note, source, source_event_id, created_at, ready_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(dedupe_key) DO UPDATE SET
                carrier = COALESCE(excluded.carrier, parcels.carrier),
                station = CASE WHEN excluded.station != '' THEN excluded.station ELSE parcels.station END,
                pickup_code = COALESCE(excluded.pickup_code, parcels.pickup_code),
                waybill_tail = COALESCE(excluded.waybill_tail, parcels.waybill_tail),
                status = excluded.status,
                note = COALESCE(excluded.note, parcels.note),
                source = COALESCE(excluded.source, parcels.source),
                ready_at = COALESCE(parcels.ready_at, excluded.ready_at),
                source_event_id = COALESCE(excluded.source_event_id, parcels.source_event_id),
                updated_at = excluded.updated_at
            """,
            (
                dedupe_key,
                carrier_to_store,
                station,
                raw_code,
                norm_tail or None,
                new_status,
                raw_note,
                resolved_source,
                event_id,
                now,
                ready_at_to_store,
                now,
            ),
        )
        parcel_id = cur.lastrowid
        if not parcel_id:
            row = conn.execute("SELECT id FROM parcels WHERE dedupe_key = ?", (dedupe_key,)).fetchone()
            parcel_id = row["id"] if row else None
        db.write_audit(conn, "hermes", "parcel_upsert", f"new({merge_reason}) id={parcel_id} {station} {new_status}")

    should_notify = new_status == "ready"
    _dump(
        {
            "ok": True,
            "id": parcel_id,
            "dedupe_key": dedupe_key,
            "carrier": carrier_to_store,
            "station": station,
            "pickup_code": raw_code,
            "waybill_tail": norm_tail or None,
            "status": new_status,
            "note": raw_note,
            "is_new": True,
            "merged": False,
            "merge_reason": merge_reason,
            "changed_fields": ["created"],
            "should_notify": should_notify,
            "duplicate_no_change": not should_notify,
        }
    )


def _fetch_active_parcels(conn: Any, now: datetime) -> dict[str, Any]:
    """查询所有具备真实快递公司或运单尾号的活跃包裹（自动过滤历史残留无身份未知件）。"""
    cutoff_72h = (now - timedelta(hours=72)).isoformat(timespec="seconds")
    rows = conn.execute(
        """
        SELECT id, dedupe_key, carrier, station, pickup_code, waybill_tail, status, note, source, ready_at, updated_at
        FROM parcels
        WHERE status IN ('ready', 'delivering', 'in_transit')
           OR (status = 'signed_unconfirmed' AND updated_at >= ?)
        ORDER BY
            CASE status
                WHEN 'ready' THEN 1
                WHEN 'delivering' THEN 2
                WHEN 'in_transit' THEN 3
                WHEN 'signed_unconfirmed' THEN 4
                ELSE 5
            END ASC,
            updated_at DESC
        LIMIT 50
        """,
        (cutoff_72h,),
    ).fetchall()
    items = [
        {k: r[k] for k in r.keys() if k != "dedupe_key"}
        for r in rows
        if r["dedupe_key"] != _GENERIC_PARCEL_KEY
        and _has_parcel_identity(r["carrier"], r["waybill_tail"])
    ]
    ready_list = [r for r in items if r["status"] == "ready"]
    transit_list = [r for r in items if r["status"] in {"delivering", "in_transit"}]
    signed_list = [r for r in items if r["status"] == "signed_unconfirmed"]

    unmatched_codes = [
        r for r in ready_list
        if r.get("pickup_code") and not r.get("waybill_tail")
    ]
    ready_without_code = [
        r for r in ready_list
        if not r.get("pickup_code") and (r.get("waybill_tail") or r.get("carrier"))
    ]
    return {
        "items": items,
        "ready": ready_list,
        "in_transit": transit_list,
        "signed_unconfirmed": signed_list,
        "has_unmatched_code_ambiguity": bool(unmatched_codes and ready_without_code),
    }


def cmd_parcel_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = _resolve_now(getattr(args, "now", None))
    status = str(getattr(args, "status", "active") or "active").strip()
    with db.connect() as conn:
        if status == "active":
            grouped = _fetch_active_parcels(conn, now)
            _dump(
                {
                    "tenant": args.tenant,
                    "status_filter": "active",
                    "items": grouped["items"],
                    "by_status": {
                        "ready": grouped["ready"],
                        "in_transit": grouped["in_transit"],
                        "signed_unconfirmed": grouped["signed_unconfirmed"],
                    },
                    "has_unmatched_code_ambiguity": grouped["has_unmatched_code_ambiguity"],
                }
            )
            return
        if status == "all":
            rows = conn.execute(
                "SELECT id, carrier, station, pickup_code, waybill_tail, status, note, source, ready_at, updated_at FROM parcels ORDER BY updated_at DESC LIMIT 50"
            ).fetchall()
            _dump({"tenant": args.tenant, "status_filter": status, "items": [dict(r) for r in rows]})
            return
        rows = conn.execute(
            "SELECT id, dedupe_key, carrier, station, pickup_code, waybill_tail, status, note, source, ready_at, updated_at FROM parcels WHERE status = ? ORDER BY updated_at DESC LIMIT 50",
            (status,),
        ).fetchall()
    filtered = [
        {k: r[k] for k in r.keys() if k != "dedupe_key"}
        for r in rows
        if r["dedupe_key"] != _GENERIC_PARCEL_KEY
        and _has_parcel_identity(r["carrier"], r["waybill_tail"])
    ]
    _dump({"tenant": args.tenant, "status_filter": status, "items": filtered})


def cmd_parcel_mark_all_picked(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    parcel_id = getattr(args, "id", None)
    waybill_tail = _normalize_waybill_tail(getattr(args, "waybill_tail", None))
    station = getattr(args, "station", None)
    include_signed = getattr(args, "include_signed", True)
    target_statuses = ("ready", "signed_unconfirmed") if include_signed else ("ready",)

    with db.connect() as conn:
        if parcel_id is not None:
            cur = conn.execute(
                "UPDATE parcels SET status = 'picked', updated_at = ? WHERE id = ? AND status != 'picked'",
                (now, int(parcel_id)),
            )
        elif waybill_tail:
            cur = conn.execute(
                "UPDATE parcels SET status = 'picked', updated_at = ? WHERE waybill_tail = ? AND status != 'picked'",
                (now, waybill_tail),
            )
        elif station:
            placeholders = ",".join("?" for _ in target_statuses)
            cur = conn.execute(
                f"UPDATE parcels SET status = 'picked', updated_at = ? WHERE status IN ({placeholders}) AND station LIKE ?",
                (now, *target_statuses, f"%{station.strip()}%"),
            )
        else:
            placeholders = ",".join("?" for _ in target_statuses)
            cur = conn.execute(
                f"UPDATE parcels SET status = 'picked', updated_at = ? WHERE status IN ({placeholders})",
                (now, *target_statuses),
            )
        db.write_audit(
            conn,
            "hermes",
            "parcel_mark_all_picked",
            f"id={parcel_id} tail={waybill_tail or '*'} station={station or '*'} count={cur.rowcount}",
        )
    _dump(
        {
            "ok": True,
            "updated_count": cur.rowcount,
            "station_filter": station,
            "waybill_tail": waybill_tail or None,
        }
    )


# ---------- takeout_orders（外卖实时履约与历史记录）子命令 ----------


def cmd_takeout_upsert(args: argparse.Namespace) -> None:
    """
    外卖全生命周期入库与 3 小时窗归并：
    - 状态演进：accepted -> preparing -> delivering -> arriving -> delivered / cancelled；
    - 短信提取的无商家取餐码若 3 小时内恰有 1 单同平台/全局活跃外卖，自动唯一合并，多单时绝不瞎绑；
    - 仅首次 delivered（放柜/取餐码/送达）或 cancelled 时 should_notify=True，途中静默入库。
    """
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    platform = (getattr(args, "platform", None) or "").strip() or None
    merchant = (getattr(args, "merchant", None) or "").strip() or None
    raw_code = (getattr(args, "code", None) or "").strip() or None
    norm_code = _normalize_pickup_code(raw_code)
    location = (getattr(args, "location", None) or "").strip() or None
    eta = (getattr(args, "eta", None) or "").strip() or None
    note = (getattr(args, "note", None) or "").strip() or None
    event_id = getattr(args, "event_id", None)
    new_status = str(getattr(args, "status", "accepted") or "accepted").strip().lower()
    if new_status not in _TAKEOUT_STATUS_RANK:
        new_status = "accepted"

    cutoff_3h = (datetime.now(CST) - timedelta(hours=3)).isoformat(timespec="seconds")
    cutoff_12h = (datetime.now(CST) - timedelta(hours=12)).isoformat(timespec="seconds")

    with db.connect() as conn:
        # 12 小时内记录供同取餐码/同商家精确归并（兼容晚间口头确认下午外卖已取走，避免重复建单）
        recent_12h = conn.execute(
            """
            SELECT * FROM takeout_orders
            WHERE updated_at >= ? AND status != 'cancelled'
            ORDER BY updated_at DESC, id DESC
            LIMIT 30
            """,
            (cutoff_12h,),
        ).fetchall()
        recent_rows = [r for r in recent_12h if str(r["updated_at"] or "") >= cutoff_3h]

        matched = None
        merge_reason = "new"

        # 1) 取餐码一致直接命中（12 小时窗）
        if norm_code:
            for r in recent_12h:
                if _normalize_pickup_code(r["pickup_code"]) == norm_code:
                    matched = r
                    merge_reason = "pickup_code"
                    break

        # 2) 同平台 + 同商家命中（12 小时窗）
        if matched is None and merchant:
            for r in recent_12h:
                if (r["merchant"] or "").strip() == merchant and (
                    not platform or not r["platform"] or r["platform"] == platform
                ):
                    matched = r
                    merge_reason = "merchant"
                    break

        # 3) 无商家（例如短信取餐码或无店名超级岛）：仅当 3h 内候选唯一时自动合并，避免多单外卖乱绑
        if matched is None and not merchant:
            same_platform = [
                r for r in recent_rows
                if not platform or not r["platform"] or r["platform"] == platform
            ]
            # 若本次带取餐码，排除已有不同取餐码的订单
            if norm_code:
                same_platform = [
                    r for r in same_platform
                    if not _normalize_pickup_code(r["pickup_code"])
                    or _normalize_pickup_code(r["pickup_code"]) == norm_code
                ]
            if len(same_platform) == 1:
                matched = same_platform[0]
                merge_reason = "unique_active_takeout"
            elif len(same_platform) > 1:
                merge_reason = "ambiguous_takeout_kept_separate"

        if matched is not None:
            old_status = matched["status"]
            old_code = matched["pickup_code"]
            old_loc = matched["drop_location"]
            old_rank = _TAKEOUT_STATUS_RANK.get(old_status, 0)
            new_rank = _TAKEOUT_STATUS_RANK.get(new_status, 0)
            merged_status = new_status if new_rank >= old_rank else old_status
            merged_platform = platform or matched["platform"]
            merged_merchant = merchant or matched["merchant"]
            merged_code = raw_code or old_code
            merged_loc = location or old_loc
            merged_eta = eta or matched["eta"]
            merged_note = _merge_note(matched["note"], note)
            delivered_at = matched["delivered_at"] or (now if merged_status == "delivered" else None)

            changed_fields: list[str] = []
            if merged_status != old_status:
                changed_fields.append("status")
            if (merged_code or "") != (old_code or ""):
                changed_fields.append("pickup_code")
            if (merged_loc or "") != (old_loc or ""):
                changed_fields.append("drop_location")

            conn.execute(
                """
                UPDATE takeout_orders
                SET platform = ?, merchant = ?, status = ?, pickup_code = ?, drop_location = ?,
                    eta = ?, note = ?, delivered_at = ?, source_event_id = COALESCE(?, source_event_id),
                    updated_at = ?
                WHERE id = ?
                """,
                (
                    merged_platform,
                    merged_merchant,
                    merged_status,
                    merged_code,
                    merged_loc,
                    merged_eta,
                    merged_note,
                    delivered_at,
                    event_id,
                    now,
                    matched["id"],
                ),
            )
            should_notify = (
                (old_status != "delivered" and merged_status == "delivered")
                or (old_status != "cancelled" and merged_status == "cancelled")
                or (not old_code and bool(merged_code))
            )
            db.write_audit(
                conn,
                "hermes",
                "takeout_upsert",
                f"merged({merge_reason}) id={matched['id']} {merged_platform or ''} {old_status}->{merged_status}",
            )
            _dump(
                {
                    "ok": True,
                    "id": matched["id"],
                    "platform": merged_platform,
                    "merchant": merged_merchant,
                    "status": merged_status,
                    "pickup_code": merged_code,
                    "drop_location": merged_loc,
                    "eta": merged_eta,
                    "is_new": False,
                    "merged": True,
                    "merge_reason": merge_reason,
                    "changed_fields": changed_fields,
                    "should_notify": should_notify,
                    "duplicate_no_change": not should_notify,
                }
            )
            return

        # 新建外卖单
        key_seed = f"{platform or ''}|{merchant or ''}|{norm_code}|{location or ''}|{now[:13]}"
        dedupe_key = hashlib.sha256(key_seed.encode("utf-8")).hexdigest()[:20]
        delivered_at = now if new_status == "delivered" else None
        cur = conn.execute(
            """
            INSERT INTO takeout_orders (
                dedupe_key, platform, merchant, status, pickup_code, drop_location,
                eta, note, source_event_id, created_at, delivered_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(dedupe_key) DO UPDATE SET
                status = excluded.status,
                pickup_code = COALESCE(excluded.pickup_code, takeout_orders.pickup_code),
                drop_location = COALESCE(excluded.drop_location, takeout_orders.drop_location),
                eta = COALESCE(excluded.eta, takeout_orders.eta),
                note = COALESCE(excluded.note, takeout_orders.note),
                delivered_at = COALESCE(takeout_orders.delivered_at, excluded.delivered_at),
                updated_at = excluded.updated_at
            """,
            (
                dedupe_key,
                platform,
                merchant,
                new_status,
                raw_code,
                location,
                eta,
                note,
                event_id,
                now,
                delivered_at,
                now,
            ),
        )
        order_id = cur.lastrowid
        if not order_id:
            row = conn.execute("SELECT id FROM takeout_orders WHERE dedupe_key = ?", (dedupe_key,)).fetchone()
            order_id = row["id"] if row else None
        db.write_audit(conn, "hermes", "takeout_upsert", f"new({merge_reason}) id={order_id} {platform or ''} {new_status}")

    should_notify = new_status in {"delivered", "cancelled"} or bool(raw_code)
    _dump(
        {
            "ok": True,
            "id": order_id,
            "platform": platform,
            "merchant": merchant,
            "status": new_status,
            "pickup_code": raw_code,
            "drop_location": location,
            "eta": eta,
            "is_new": True,
            "merged": False,
            "merge_reason": merge_reason,
            "changed_fields": ["created"],
            "should_notify": should_notify,
            "duplicate_no_change": not should_notify,
        }
    )


def cmd_takeout_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = _resolve_now(getattr(args, "now", None))
    status = str(getattr(args, "status", "active") or "active").strip().lower()
    raw_hours = getattr(args, "hours", None)
    default_hours = 168 if status == "all" else 24
    hours = max(1, int(raw_hours if raw_hours is not None else default_hours))
    cutoff = (now - timedelta(hours=hours)).isoformat(timespec="seconds")
    with db.connect() as conn:
        if status == "active":
            rows = conn.execute(
                """
                SELECT id, platform, merchant, status, pickup_code, drop_location, eta, note, created_at, delivered_at, updated_at
                FROM takeout_orders
                WHERE updated_at >= ? AND status != 'cancelled'
                ORDER BY updated_at DESC
                LIMIT 20
                """,
                (cutoff,),
            ).fetchall()
        elif status == "all":
            rows = conn.execute(
                """
                SELECT id, platform, merchant, status, pickup_code, drop_location, eta, note, created_at, delivered_at, updated_at
                FROM takeout_orders
                WHERE updated_at >= ?
                ORDER BY updated_at DESC
                LIMIT 30
                """,
                (cutoff,),
            ).fetchall()
        else:
            rows = conn.execute(
                """
                SELECT id, platform, merchant, status, pickup_code, drop_location, eta, note, created_at, delivered_at, updated_at
                FROM takeout_orders
                WHERE updated_at >= ? AND status = ?
                ORDER BY updated_at DESC
                LIMIT 20
                """,
                (cutoff, status),
            ).fetchall()
    _dump({"tenant": args.tenant, "status_filter": status, "items": [dict(r) for r in rows]})


# ---------- user_profile（个人偏好长期记忆）子命令 ----------


def cmd_profile_set(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    key = args.key.strip()
    val = args.value.strip()
    now = now_iso()
    with db.connect() as conn:
        conn.execute(
            """
            INSERT INTO user_profile (key, category, value, source, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET
                category = excluded.category,
                value = excluded.value,
                source = excluded.source,
                updated_at = excluded.updated_at
            """,
            (key, args.category, val, args.source, now),
        )
        db.write_audit(conn, "hermes", "profile_set", f"{key}={val[:60]}")
    _dump({"ok": True, "key": key, "category": args.category, "value": val})


def cmd_profile_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        if args.category:
            rows = conn.execute(
                "SELECT key, category, value, source, updated_at FROM user_profile WHERE category = ? ORDER BY key ASC",
                (args.category,),
            ).fetchall()
            items = [dict(r) for r in rows]
        else:
            items = load_user_profile(conn)
    _dump({"tenant": args.tenant, "items": items})


def cmd_profile_delete(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    key = args.key.strip()
    with db.connect() as conn:
        cur = conn.execute("DELETE FROM user_profile WHERE key = ?", (key,))
        db.write_audit(conn, "hermes", "profile_delete", f"key={key}")
    _dump({"ok": cur.rowcount > 0, "key": key})


# ---------- recurring_rules（周期循环 & 重要纪念日）子命令 ----------


def cmd_recurring_add(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    anchor = args.anchor
    if args.schedule_type == "interval_days" and not anchor:
        anchor = now[:10]
    with db.connect() as conn:
        cur = conn.execute(
            """
            INSERT INTO recurring_rules (
                title, kind, schedule_type, schedule_expr, remind_days_before,
                remind_time, last_anchor_date, note, status, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'active', ?, ?)
            """,
            (
                args.title.strip(),
                args.kind,
                args.schedule_type,
                args.expr.strip(),
                args.remind_days.strip(),
                args.time.strip(),
                anchor,
                args.note,
                now,
                now,
            ),
        )
        rec_id = cur.lastrowid
        db.write_audit(conn, "hermes", "recurring_add", f"id={rec_id} title={args.title[:40]}")
    _dump(
        {
            "ok": True,
            "id": rec_id,
            "title": args.title.strip(),
            "kind": args.kind,
            "schedule_type": args.schedule_type,
            "schedule_expr": args.expr.strip(),
        }
    )


def cmd_recurring_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        if args.status == "all":
            rows = conn.execute("SELECT * FROM recurring_rules ORDER BY status ASC, id ASC").fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM recurring_rules WHERE status = ? ORDER BY id ASC", (args.status,)
            ).fetchall()
    _dump({"tenant": args.tenant, "items": [dict(r) for r in rows]})


def cmd_recurring_update(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    with db.connect() as conn:
        cur = conn.execute(
            """
            UPDATE recurring_rules
            SET status = COALESCE(?, status),
                title = COALESCE(?, title),
                schedule_expr = COALESCE(?, schedule_expr),
                remind_days_before = COALESCE(?, remind_days_before),
                remind_time = COALESCE(?, remind_time),
                last_anchor_date = COALESCE(?, last_anchor_date),
                note = COALESCE(?, note),
                updated_at = ?
            WHERE id = ?
            """,
            (
                args.status,
                args.title,
                args.expr,
                args.remind_days,
                args.time,
                args.anchor,
                args.note,
                now,
                args.id,
            ),
        )
        db.write_audit(conn, "hermes", "recurring_update", f"id={args.id} status={args.status}")
    _dump({"ok": cur.rowcount > 0, "id": args.id})


# ---------- agent_followups（自主便利贴 / 精准到分钟定时跟进）子命令 ----------


def cmd_followup_add(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    trig_dt = parse_iso_cst(args.at)
    if trig_dt is None:
        _dump({"ok": False, "error": f"非法触发时间格式（需 ISO-8601）：{args.at}"})
        return
    trig_iso = trig_dt.isoformat(timespec="seconds")
    now = now_iso()
    dedupe_key = args.dedupe_key.strip() if args.dedupe_key else None

    with db.connect() as conn:
        if dedupe_key:
            existing = conn.execute(
                """
                SELECT id, trigger_at FROM agent_followups
                WHERE dedupe_key = ? AND status = 'pending'
                LIMIT 1
                """,
                (dedupe_key,),
            ).fetchone()
            if existing is not None:
                conn.execute(
                    """
                    UPDATE agent_followups
                    SET mode = ?, priority = ?, trigger_at = ?, message = ?, reason = ?,
                        related_type = COALESCE(?, related_type),
                        related_id = COALESCE(?, related_id),
                        updated_at = ?
                    WHERE id = ?
                    """,
                    (
                        args.mode,
                        args.priority,
                        trig_iso,
                        args.message.strip(),
                        (args.reason or "").strip(),
                        args.related_type,
                        args.related_id,
                        now,
                        existing["id"],
                    ),
                )
                db.write_audit(conn, "hermes", "followup_update_dedupe", f"id={existing['id']} at={trig_iso}")
                _dump({"ok": True, "id": existing["id"], "trigger_at": trig_iso, "updated": True})
                return

        cur = conn.execute(
            """
            INSERT INTO agent_followups (
                mode, priority, trigger_at, message, reason, related_type, related_id,
                dedupe_key, status, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)
            """,
            (
                args.mode,
                args.priority,
                trig_iso,
                args.message.strip(),
                (args.reason or "").strip(),
                args.related_type,
                args.related_id,
                dedupe_key,
                now,
                now,
            ),
        )
        fid = cur.lastrowid
        db.write_audit(
            conn, "hermes", "followup_add", f"id={fid} mode={args.mode} prio={args.priority} at={trig_iso}"
        )
    _dump(
        {
            "ok": True,
            "id": fid,
            "mode": args.mode,
            "priority": args.priority,
            "trigger_at": trig_iso,
            "updated": False,
        }
    )


def cmd_followup_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        if args.status == "all":
            rows = conn.execute(
                "SELECT * FROM agent_followups ORDER BY status ASC, trigger_at ASC LIMIT 50"
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM agent_followups WHERE status = ? ORDER BY trigger_at ASC LIMIT 50",
                (args.status,),
            ).fetchall()
    _dump({"tenant": args.tenant, "items": [dict(r) for r in rows]})


def cmd_followup_cancel(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    with db.connect() as conn:
        cur = conn.execute(
            """
            UPDATE agent_followups
            SET status = 'cancelled', updated_at = ?
            WHERE id = ? AND status = 'pending'
            """,
            (now, args.id),
        )
        db.write_audit(conn, "hermes", "followup_cancel", f"id={args.id}")
    _dump({"ok": cur.rowcount > 0, "id": args.id, "status": "cancelled"})


def cmd_followup_dispatch(args: argparse.Namespace) -> None:
    """
    由 30 秒级精准投递器（或兜底定时任务）调用：
    - direct 模式：合并输出所有到期 direct 便利贴 + 情境解封的暂存 P1 消息；无事则 0 字节输出（0 Token）。
    - think 模式：输出到期 think 便利贴及当下最新上下文 JSON；无事输出 IDLE（供 Agent 直接 [SILENT]）。
    """
    cfg, db = _get_ctx(args.tenant, args.data_root)
    rules = cfg.get_rules(args.tenant)
    now = _resolve_now(getattr(args, "now", None))

    if args.mode == "direct":
        outputs: list[str] = []
        with db.connect() as conn:
            claimed, ctx = claim_due_followups(conn, rules, now, mode="direct")
            p0_msgs = [c["message"] for c in claimed if str(c["priority"]).lower() == "p0"]
            p1_msgs = [c["message"] for c in claimed if str(c["priority"]).lower() != "p0"]
            outputs.extend(p0_msgs)

            if not ctx.get("busy"):
                expire_old_deferred_alerts(conn, now)
                now_str = now.isoformat(timespec="seconds")
                if p1_msgs:
                    # 已有非 P0 便利贴正在发送，顺手把缓冲队列里的 P1 一起合并发出，不二次扣配额
                    q_rows = conn.execute(
                        """
                        SELECT id, message FROM deferred_alerts
                        WHERE status = 'queued' AND expires_at >= ?
                        ORDER BY created_at ASC
                        """,
                        (now_str,),
                    ).fetchall()
                    if q_rows:
                        ids = [int(r["id"]) for r in q_rows]
                        ph = ",".join("?" for _ in ids)
                        conn.execute(
                            f"UPDATE deferred_alerts SET status = 'sent', sent_at = ? WHERE id IN ({ph})",
                            [now_str, *ids],
                        )
                        p1_msgs.extend(str(r["message"]) for r in q_rows)
                    bundled = format_bundled_p1_messages(p1_msgs, ctx)
                    if bundled:
                        outputs.append(bundled)
                else:
                    # 没有到期 direct 便利贴，检查是否有缓冲队列可解封释放
                    flushed = flush_deferred_alerts(conn, rules, now, ctx)
                    if flushed:
                        outputs.append(flushed)

        if outputs:
            print("\n\n".join(outputs))
        return

    # think 模式：领取到期 think 便利贴并附上当下最新状态供 Agent 二次判断开口还是 [SILENT]
    with db.connect() as conn:
        claimed, ctx = claim_due_followups(conn, rules, now, mode="think")
        if not claimed:
            print("IDLE")
            return
        today = now.strftime("%Y-%m-%d")
        open_todos = [
            dict(r)
            for r in conn.execute(
                "SELECT id, title, due_at, priority, status FROM commitments WHERE status = 'open' ORDER BY priority DESC, due_at IS NULL, due_at ASC LIMIT 20"
            ).fetchall()
        ]
        done_today = [
            dict(r)
            for r in conn.execute(
                "SELECT id, title, done_at FROM commitments WHERE status = 'done' AND substr(done_at, 1, 10) = ?",
                (today,),
            ).fetchall()
        ]
        trips = [
            dict(r)
            for r in conn.execute(
                """
                SELECT mode, no, depart_at, origin, destination, status
                FROM trips
                WHERE substr(depart_at, 1, 10) >= ?
                  AND status NOT IN ('cancelled', 'canceled', 'refunded', 'completed')
                ORDER BY depart_at ASC LIMIT 5
                """,
                (today,),
            ).fetchall()
        ]
        events = [
            dict(r)
            for r in conn.execute(
                "SELECT id, category, title, venue, start_at, status FROM life_events WHERE status IN ('upcoming', 'active') ORDER BY start_at IS NULL, start_at ASC LIMIT 10"
            ).fetchall()
        ]
        parcels = [
            dict(r)
            for r in conn.execute(
                "SELECT carrier, station, pickup_code, status FROM parcels WHERE status = 'ready' ORDER BY updated_at DESC LIMIT 10"
            ).fetchall()
        ]
        profile = load_user_profile(conn)
        budget = get_daily_nudge_budget(conn, rules, now)

    _dump(
        {
            "tenant": args.tenant,
            "generated_at": now.isoformat(timespec="seconds"),
            "due_think_followups": claimed,
            "user_context": ctx,
            "nudge_budget": budget,
            "user_profile": profile,
            "open_todos": open_todos,
            "done_today": done_today,
            "upcoming_trips": trips,
            "upcoming_life_events": events,
            "ready_parcels": parcels,
        }
    )


# ---------- life_events（演出/电影/酒店/挂号/抢票/续费/充电宝等）& parking 子命令 ----------


def cmd_event_upsert(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    start_key = (args.start or "")[:16]
    key_raw = f"{args.category}|{args.title.strip()}|{args.venue or ''}|{start_key}"
    dedupe_key = hashlib.sha256(key_raw.encode("utf-8")).hexdigest()[:20]
    now = now_iso()
    default_status = "active" if args.category == "powerbank" else "upcoming"
    status = args.status or default_status
    with db.connect() as conn:
        conn.execute(
            """
            INSERT INTO life_events (
                dedupe_key, category, title, venue, start_at, remind_before_min,
                code, extra_tip, status, source_event_id, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(dedupe_key) DO UPDATE SET
                venue = COALESCE(excluded.venue, life_events.venue),
                start_at = COALESCE(excluded.start_at, life_events.start_at),
                remind_before_min = excluded.remind_before_min,
                code = COALESCE(excluded.code, life_events.code),
                extra_tip = COALESCE(excluded.extra_tip, life_events.extra_tip),
                status = excluded.status,
                source_event_id = COALESCE(excluded.source_event_id, life_events.source_event_id),
                updated_at = excluded.updated_at
            """,
            (
                dedupe_key,
                args.category,
                args.title.strip(),
                args.venue,
                args.start,
                int(args.remind_min),
                args.code,
                args.tip,
                status,
                args.event_id,
                now,
            ),
        )
        row = conn.execute(
            "SELECT id FROM life_events WHERE dedupe_key = ?", (dedupe_key,)
        ).fetchone()
        db.write_audit(conn, "hermes", "event_upsert", f"{args.category} {args.title} {status}")
    _dump(
        {
            "ok": True,
            "id": row["id"] if row else None,
            "dedupe_key": dedupe_key,
            "category": args.category,
            "status": status,
        }
    )


def cmd_event_list(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    clauses: list[str] = []
    params: list[Any] = []
    if args.category:
        clauses.append("category = ?")
        params.append(args.category)
    if args.status == "open":
        clauses.append("status IN ('upcoming', 'active')")
    elif args.status != "all":
        clauses.append("status = ?")
        params.append(args.status)
    where = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    with db.connect() as conn:
        rows = conn.execute(
            f"""
            SELECT id, category, title, venue, start_at, remind_before_min, code, extra_tip, status, updated_at
            FROM life_events
            {where}
            ORDER BY start_at IS NULL, start_at ASC, id DESC
            LIMIT 50
            """,
            params,
        ).fetchall()
    _dump({"tenant": args.tenant, "items": [dict(r) for r in rows]})


def cmd_event_update(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    cancelled_followups = 0
    with db.connect() as conn:
        row = conn.execute("SELECT title FROM life_events WHERE id = ?", (args.id,)).fetchone()
        cur = conn.execute(
            """
            UPDATE life_events
            SET status = ?,
                extra_tip = COALESCE(?, extra_tip),
                code = COALESCE(?, code),
                updated_at = ?
            WHERE id = ?
            """,
            (args.status, args.tip, args.code, now, args.id),
        )
        if row and str(args.status or "").lower() == "cancelled":
            cancelled_followups = _cancel_related_followups(
                conn,
                str(row["title"] or ""),
                now,
                related_type="life_event",
                related_id=str(args.id),
            )
        db.write_audit(
            conn,
            "hermes",
            "event_update",
            f"id={args.id} status={args.status} cancelled_followups={cancelled_followups}",
        )
    _dump(
        {
            "ok": cur.rowcount > 0,
            "id": args.id,
            "status": args.status,
            "cancelled_followups": cancelled_followups,
        }
    )


def cmd_parking_set(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    now = now_iso()
    parked_at = args.at or now
    with db.connect() as conn:
        cur = conn.execute(
            """
            INSERT INTO parking_notes (location_text, photo_id, lat, lng, parked_at, created_at)
            VALUES (?, ?, ?, ?, ?, ?)
            """,
            (args.location.strip(), args.photo_id, args.lat, args.lng, parked_at, now),
        )
        db.write_audit(conn, "hermes", "parking_set", args.location.strip()[:80])
    _dump({"ok": True, "id": cur.lastrowid, "location": args.location.strip(), "parked_at": parked_at})


def cmd_parking_latest(args: argparse.Namespace) -> None:
    _, db = _get_ctx(args.tenant, args.data_root)
    with db.connect() as conn:
        note_row = conn.execute(
            "SELECT id, location_text, photo_id, lat, lng, parked_at FROM parking_notes ORDER BY parked_at DESC, id DESC LIMIT 1"
        ).fetchone()
        geo_row = conn.execute(
            "SELECT ts, payload_json FROM events WHERE type = 'geo.parked' ORDER BY ts DESC LIMIT 1"
        ).fetchone()

    geo_data = None
    if geo_row:
        try:
            p = json.loads(geo_row["payload_json"])
            lat, lng = p.get("lat"), p.get("lng")
            geo_data = {
                "parked_at": geo_row["ts"],
                "lat": lat,
                "lng": lng,
                "accuracy_m": p.get("accuracy_m"),
                "amap_url": f"https://uri.amap.com/marker?position={lng},{lat}&name=停车位置"
                if lat is not None and lng is not None
                else None,
            }
        except ValueError:
            pass

    _dump(
        {
            "tenant": args.tenant,
            "photo_note": dict(note_row) if note_row else None,
            "auto_bt_parking": geo_data,
        }
    )


def _compute_alarm_risk_warnings(conn: Any, now: datetime) -> list[dict[str, Any]]:
    """
    「闹钟 × 明早行程」防睡过头哨兵：
    比对明日 04:00~10:30 之间的高铁/航班、日历会议、挂号/体检/抢票 与 手机最新 alarm.next。
    """
    tomorrow = (now + timedelta(days=1)).strftime("%Y-%m-%d")
    early_items: list[tuple[datetime, str]] = []

    def _collect(ts_str: str | None, label: str) -> None:
        if not ts_str or not str(ts_str).startswith(tomorrow):
            return
        try:
            dt = datetime.fromisoformat(str(ts_str))
            if dt.tzinfo is None:
                dt = dt.replace(tzinfo=CST)
            if 4 <= dt.hour < 10 or (dt.hour == 10 and dt.minute <= 30):
                early_items.append((dt, label))
        except ValueError:
            pass

    for r in conn.execute(
        "SELECT mode, no, depart_at FROM trips WHERE status NOT IN ('cancelled', 'canceled', 'refunded', 'completed')"
    ).fetchall():
        kind = "航班" if str(r["mode"]).lower() == "flight" else "列车"
        _collect(r["depart_at"], f"{kind} {r['no']}")

    for r in conn.execute(
        "SELECT title, start_ts FROM calendar_events WHERE all_day = 0"
    ).fetchall():
        _collect(r["start_ts"], f"日程「{r['title']}」")

    for r in conn.execute(
        """
        SELECT category, title, start_at FROM life_events
        WHERE status IN ('upcoming', 'active') AND category IN ('medical', 'rush_buy', 'show', 'movie', 'gov')
        """
    ).fetchall():
        _collect(r["start_at"], f"「{r['title']}」")

    if not early_items:
        return []

    early_items.sort(key=lambda x: x[0])
    earliest_dt, earliest_label = early_items[0]
    recommended_latest_alarm = earliest_dt - timedelta(minutes=45)

    alarm_row = _latest_clock_alarm(conn)
    alarm_dt: datetime | None = None
    if alarm_row:
        try:
            trig = json.loads(alarm_row["payload_json"]).get("trigger_at")
            if trig:
                parsed = datetime.fromisoformat(str(trig))
                if parsed.tzinfo is None:
                    parsed = parsed.replace(tzinfo=CST)
                alarm_dt = parsed
        except ValueError:
            alarm_dt = None

    if alarm_dt is None:
        return [
            {
                "date": tomorrow,
                "earliest_event": earliest_label,
                "earliest_at": earliest_dt.strftime("%H:%M"),
                "current_alarm": None,
                "reason": "no_alarm",
                "message": f"明早 {earliest_dt.strftime('%H:%M')} 有 {earliest_label}，但手机目前未开启任何闹钟，别忘设早起闹钟！",
            }
        ]

    if alarm_dt > recommended_latest_alarm:
        return [
            {
                "date": tomorrow,
                "earliest_event": earliest_label,
                "earliest_at": earliest_dt.strftime("%H:%M"),
                "current_alarm": alarm_dt.strftime("%m-%d %H:%M"),
                "reason": "alarm_too_late",
                "message": f"明早 {earliest_dt.strftime('%H:%M')} 有 {earliest_label}，但当前下一个闹钟在 {alarm_dt.strftime('%m-%d %H:%M')}，可能偏晚，建议调早！",
            }
        ]
    return []


# ---------- context status & brief 子命令 ----------


def cmd_context_status(args: argparse.Namespace) -> None:
    """查看租户当前实时情境、防打扰缓冲队列、待触发便利贴与每日频控余量。"""
    cfg, db = _get_ctx(args.tenant, args.data_root)
    rules = cfg.get_rules(args.tenant)
    now = _resolve_now(getattr(args, "now", None))

    with db.connect() as conn:
        ctx = infer_user_context(conn, rules, now)
        budget = get_daily_nudge_budget(conn, rules, now)
        deferred_cnt = conn.execute(
            "SELECT COUNT(1) AS cnt FROM deferred_alerts WHERE status = 'queued' AND expires_at >= ?",
            (now.isoformat(timespec="seconds"),),
        ).fetchone()["cnt"]
        pending_fu = conn.execute(
            "SELECT COUNT(1) AS cnt FROM agent_followups WHERE status = 'pending'"
        ).fetchone()["cnt"]
        profile_cnt = conn.execute("SELECT COUNT(1) AS cnt FROM user_profile").fetchone()["cnt"]
        recurring_cnt = conn.execute(
            "SELECT COUNT(1) AS cnt FROM recurring_rules WHERE status = 'active'"
        ).fetchone()["cnt"]

    _dump(
        {
            "tenant": args.tenant,
            "checked_at": now.isoformat(timespec="seconds"),
            "location_hint": rules.location_hint,
            "user_context": ctx,
            "nudge_budget": budget,
            "queued_deferred_alerts": int(deferred_cnt),
            "pending_followups": int(pending_fu),
            "profile_items": int(profile_cnt),
            "active_recurring_rules": int(recurring_cnt),
        }
    )


def cmd_context_brief(args: argparse.Namespace) -> None:
    cfg, db = _get_ctx(args.tenant, args.data_root)
    rules = cfg.get_rules(args.tenant)
    now = _resolve_now(getattr(args, "now", None))
    today = now.strftime("%Y-%m-%d")
    tomorrow = (now + timedelta(days=1)).strftime("%Y-%m-%d")
    week_ago = (now - timedelta(days=7)).strftime("%Y-%m-%d")

    with db.connect() as conn:
        devices = [dict(r) for r in conn.execute("SELECT * FROM devices").fetchall()]
        if args.type == "morning":
            cal_end = tomorrow
        elif args.type in {"evening", "pulse"}:
            cal_end = (now + timedelta(days=2)).strftime("%Y-%m-%d")
        else:
            cal_end = (now + timedelta(days=7)).strftime("%Y-%m-%d")

        calendar = [
            dict(r)
            for r in conn.execute(
                """
                SELECT title, start_ts, end_ts, all_day, location, calendar_name
                FROM calendar_events
                WHERE substr(start_ts, 1, 10) >= ? AND substr(start_ts, 1, 10) <= ?
                ORDER BY start_ts ASC
                """,
                (today, cal_end),
            ).fetchall()
        ]
        open_todos = [
            dict(r)
            for r in conn.execute(
                """
                SELECT id, title, due_at, priority, source, status, created_at
                FROM commitments
                WHERE status = 'open'
                ORDER BY priority DESC, due_at IS NULL, due_at ASC
                LIMIT 30
                """
            ).fetchall()
        ]
        done_today = [
            dict(r)
            for r in conn.execute(
                "SELECT id, title, done_at FROM commitments WHERE status = 'done' AND substr(done_at, 1, 10) = ?",
                (today,),
            ).fetchall()
        ]
        trips = [
            dict(r)
            for r in conn.execute(
                """
                SELECT mode, no, depart_at, origin, destination, gate, seat, status
                FROM trips
                WHERE substr(depart_at, 1, 10) >= ?
                  AND status NOT IN ('cancelled', 'canceled', 'refunded', 'completed')
                ORDER BY depart_at ASC LIMIT 10
                """,
                (today,),
            ).fetchall()
        ]
        active_parcels = _fetch_active_parcels(conn, now)
        parcels = active_parcels["ready"]
        in_transit_parcels = active_parcels["in_transit"]
        signed_unconfirmed_parcels = active_parcels["signed_unconfirmed"]
        takeout_cutoff = (now - timedelta(hours=6)).isoformat(timespec="seconds")
        active_takeout_orders = [
            dict(r)
            for r in conn.execute(
                """
                SELECT id, platform, merchant, status, pickup_code, drop_location, eta, note, updated_at
                FROM takeout_orders
                WHERE updated_at >= ? AND status != 'cancelled'
                ORDER BY updated_at DESC
                LIMIT 10
                """,
                (takeout_cutoff,),
            ).fetchall()
        ]
        life_events = [
            dict(r)
            for r in conn.execute(
                """
                SELECT id, category, title, venue, start_at, remind_before_min, code, extra_tip, status
                FROM life_events
                WHERE status IN ('upcoming', 'active')
                  AND (start_at IS NULL OR substr(start_at, 1, 10) >= ?)
                ORDER BY start_at IS NULL, start_at ASC
                LIMIT 20
                """,
                (today,),
            ).fetchall()
        ]
        alarm_warnings = _compute_alarm_risk_warnings(conn, now)
        latest_parking_note = conn.execute(
            "SELECT location_text, parked_at FROM parking_notes ORDER BY parked_at DESC, id DESC LIMIT 1"
        ).fetchone()
        sleep = conn.execute(
            "SELECT * FROM sleep_estimates WHERE local_date = ?", (today,)
        ).fetchone()
        yesterday = (now - timedelta(days=1)).strftime("%Y-%m-%d")
        usage = [
            dict(r)
            for r in conn.execute(
                "SELECT * FROM usage_daily WHERE local_date >= ? ORDER BY local_date DESC",
                (week_ago if args.type == "weekly" else yesterday,),
            ).fetchall()
        ]
        alarm = _latest_clock_alarm(conn)
        unlock = conn.execute(
            "SELECT ts, payload_json FROM events WHERE type = 'device.first_unlock' AND local_date = ? ORDER BY ts DESC LIMIT 1",
            (today,),
        ).fetchone()

        # 活人感自主管家新增全盘上下文
        user_context = infer_user_context(conn, rules, now)
        user_profile = load_user_profile(conn)
        routine_baseline = compute_routine_baseline(conn, now)
        upcoming_recurring = list_upcoming_recurring(
            conn, now, horizon_days=21 if args.type == "weekly" else 14
        )
        stale_todos = find_stale_todos(conn, now, stale_days=3)
        pending_followups = [
            dict(r)
            for r in conn.execute(
                """
                SELECT id, mode, priority, trigger_at, message, reason, related_type, related_id
                FROM agent_followups
                WHERE status = 'pending'
                ORDER BY trigger_at ASC
                LIMIT 20
                """
            ).fetchall()
        ]
        care_signals = evaluate_care_signals(conn, rules, now, user_context, routine_baseline)
        nudge_budget = get_daily_nudge_budget(conn, rules, now)
        mi_health_days = 7 if args.type == "weekly" else 2
        mi_health_cutoff = (now - timedelta(days=mi_health_days)).strftime("%Y-%m-%d")
        mi_health_recent = [
            dict(r)
            for r in conn.execute(
                """
                SELECT local_date, sleep_at, wake_at, sleep_duration_min, deep_sleep_min,
                       light_sleep_min, rem_sleep_min, nap_min, sleep_score,
                       resting_hr, hr_avg, hr_min, hr_max, spo2_avg, spo2_min,
                       stress_avg, steps, calories, workouts_json, synced_at
                FROM mi_health_daily
                WHERE local_date >= ?
                ORDER BY local_date DESC
                LIMIT 7
                """,
                (mi_health_cutoff,),
            ).fetchall()
        ]
        mi_acc = conn.execute(
            "SELECT status, last_sync_at FROM mi_health_account WHERE id = 1"
        ).fetchone()

    _dump(
        {
            "tenant": args.tenant,
            "brief_type": args.type,
            "generated_at": now.isoformat(timespec="seconds"),
            "location_hint": rules.location_hint,
            "user_context": user_context,
            "nudge_budget": nudge_budget,
            "user_profile": user_profile,
            "routine_baseline": routine_baseline,
            "care_signals": care_signals,
            "mi_health_status": dict(mi_acc) if mi_acc else None,
            "mi_health_recent": mi_health_recent,
            "devices": devices,
            "sleep": dict(sleep) if sleep else None,
            "first_unlock": json.loads(unlock["payload_json"]) if unlock else None,
            "next_alarm": json.loads(alarm["payload_json"]) if alarm else None,
            "alarm_risk_warnings": alarm_warnings,
            "calendar": calendar,
            "open_todos": open_todos,
            "stale_todos": stale_todos,
            "done_today": done_today,
            "upcoming_trips": trips,
            "upcoming_life_events": life_events,
            "upcoming_recurring": upcoming_recurring,
            "ready_parcels": parcels,
            "in_transit_parcels": in_transit_parcels,
            "signed_unconfirmed_parcels": signed_unconfirmed_parcels,
            "parcel_code_ambiguity": active_parcels["has_unmatched_code_ambiguity"],
            "active_takeout_orders": active_takeout_orders,
            "pending_followups": pending_followups,
            "latest_parking": dict(latest_parking_note) if latest_parking_note else None,
            "usage": usage,
        }
    )


# ---------- check alerts 子命令（零 Token 规则巡检，无事必须零输出！） ----------


def cmd_check_alerts(args: argparse.Namespace) -> None:
    cfg, db = _get_ctx(args.tenant, args.data_root)
    rules = cfg.get_rules(args.tenant)
    now = _resolve_now(getattr(args, "now", None))

    # (alert_key, category, message, is_p0)
    alerts: list[tuple[str, str, str, bool]] = []

    with db.connect() as conn:
        ctx = infer_user_context(conn, rules, now)
        muted = get_muted_alert_types(conn)

        # 1) 设备离线 > offline_alert_minutes 且未暂停
        for d in conn.execute("SELECT * FROM devices").fetchall():
            if int(d["paused"] or 0) == 1:
                continue
            last_hb = d["last_heartbeat_at"]
            if last_hb:
                try:
                    hb_dt = datetime.fromisoformat(last_hb)
                    if hb_dt.tzinfo is None:
                        hb_dt = hb_dt.replace(tzinfo=CST)
                    gap_min = int((now - hb_dt).total_seconds() // 60)
                    if gap_min >= rules.offline_alert_minutes:
                        key = f"offline:{d['device_id']}:{now.strftime('%Y-%m-%d-%H')[:12]}"
                        alerts.append(
                            (
                                key,
                                "offline",
                                f"📱 设备提醒：{d['device_id']} 已超过 {gap_min} 分钟未上报心跳，请检查手机网络或保活设置。",
                                False,
                            )
                        )
                except ValueError:
                    pass

            # 2) 模块权限被回收检测（仅检查已开启但报 no_permission 的模块）
            try:
                mods = json.loads(d["modules_json"] or "{}")
            except ValueError:
                mods = {}
            missing = [k for k, v in mods.items() if v == "no_permission"]
            if missing:
                key = f"perm:{d['device_id']}:{','.join(sorted(missing))}:{now.strftime('%Y-%m-%d')}"
                alerts.append(
                    (
                        key,
                        "perm",
                        f"🔧 权限提醒：{d['device_id']} 的 {', '.join(missing)} 模块缺少系统权限，打开生活助手 App 首页可一键恢复。",
                        False,
                    )
                )

        # 3) 会前 15 分钟提醒（窗口 3~18 分钟内）
        for ev in conn.execute(
            "SELECT instance_id, title, start_ts, location FROM calendar_events WHERE all_day = 0"
        ).fetchall():
            try:
                st = datetime.fromisoformat(ev["start_ts"])
                if st.tzinfo is None:
                    st = st.replace(tzinfo=CST)
                diff_min = (st - now).total_seconds() / 60.0
                if 3 <= diff_min <= 18:
                    loc = f"（地点：{ev['location']}）" if ev["location"] else ""
                    key = f"cal15:{ev['instance_id']}"
                    alerts.append(
                        (
                            key,
                            "calendar",
                            f"🗓 会前提醒：{ev['title']} 将在约 {int(round(diff_min))} 分钟后开始（{st.strftime('%H:%M')}）{loc}。",
                            True,
                        )
                    )
            except ValueError:
                pass

        # 4) 待办截止前 24h / 2h 提醒
        for td in conn.execute(
            "SELECT id, title, due_at, priority FROM commitments WHERE status = 'open' AND due_at IS NOT NULL"
        ).fetchall():
            due_str = str(td["due_at"])
            try:
                if len(due_str) == 10:
                    due_dt = datetime.fromisoformat(f"{due_str}T18:00:00+08:00")
                else:
                    due_dt = datetime.fromisoformat(due_str)
                    if due_dt.tzinfo is None:
                        due_dt = due_dt.replace(tzinfo=CST)
                diff_h = (due_dt - now).total_seconds() / 3600.0
                star = "⭐ " if td["priority"] == "high" else ""
                if 0.2 <= diff_h <= 2.2:
                    key = f"todo2h:{td['id']}"
                    alerts.append(
                        (
                            key,
                            "todo",
                            f"⏰ 截止提醒（2小时内）：{star}{td['title']}（截止 {due_dt.strftime('%m-%d %H:%M')}）\n回复「完成 {td['id']}」可标记完成。",
                            True,
                        )
                    )
                elif 22.0 <= diff_h <= 25.0:
                    key = f"todo24h:{td['id']}"
                    alerts.append(
                        (
                            key,
                            "todo",
                            f"📌 明日截止提醒：{star}{td['title']}（截止 {due_dt.strftime('%m-%d %H:%M')}）",
                            False,
                        )
                    )
            except ValueError:
                pass

        # 5) 高铁 / 航班出发前 2~3 小时提醒（P0 级别，早班车/早班机突破夜间静默）
        for tr in conn.execute(
            """
            SELECT id, mode, no, depart_at, origin, destination, gate, seat, status
            FROM trips
            WHERE status NOT IN ('cancelled', 'canceled', 'refunded', 'completed')
            """
        ).fetchall():
            try:
                dep_dt = datetime.fromisoformat(str(tr["depart_at"]))
                if dep_dt.tzinfo is None:
                    dep_dt = dep_dt.replace(tzinfo=CST)
                diff_h = (dep_dt - now).total_seconds() / 3600.0
                if 1.3 <= diff_h <= 3.2:
                    is_flight = str(tr["mode"]).lower() == "flight"
                    icon = "✈️" if is_flight else "🚄"
                    action_word = "起飞" if is_flight else "发车"
                    gate_label = "登机口" if is_flight else "检票口"
                    route = ""
                    if tr["origin"] and tr["destination"]:
                        route = f"（{tr['origin']} → {tr['destination']}）"
                    elif tr["origin"]:
                        route = f"（{tr['origin']}出发）"
                    extras: list[str] = [f"{dep_dt.strftime('%H:%M')} {action_word}"]
                    if tr["gate"]:
                        extras.append(f"{gate_label} {tr['gate']}")
                    if tr["seat"]:
                        extras.append(f"座位 {tr['seat']}")
                    hours_text = f"约 {max(1, int(round(diff_h)))} 小时后"
                    key = f"trip2h:{tr['id']}:{dep_dt.strftime('%Y%m%d%H%M')}"
                    alerts.append(
                        (
                            key,
                            "trip",
                            f"{icon} 出行提醒（{hours_text}{action_word}）：{tr['no']}{route}，{'，'.join(extras)}。记得带好证件提前出发！",
                            True,
                        )
                    )
            except ValueError:
                pass

        # 6) 待取快递：回家顺路提醒 + 滞留超 24 小时催取提醒（自动忽略无承运商且无尾号的历史孤立未知件）
        ready_parcels = [
            r
            for r in conn.execute(
                """
                SELECT id, dedupe_key, carrier, station, pickup_code, waybill_tail, updated_at
                FROM parcels
                WHERE status = 'ready'
                ORDER BY updated_at DESC
                LIMIT 20
                """
            ).fetchall()
            if r["dedupe_key"] != _GENERIC_PARCEL_KEY
            and _has_parcel_identity(r["carrier"], r["waybill_tail"])
        ]
        if ready_parcels:
            def _fmt_parcel(p: Any) -> str:
                carrier = f"（{p['carrier']}）" if p["carrier"] else ""
                code = f" 取件码 {p['pickup_code']}" if p["pickup_code"] else ""
                return f"• {p['station']}{carrier}{code}"

            # 6a) 刚回到家（最近 45 分钟内触发 geo.enter home）时顺路提醒
            home_cutoff = (now - timedelta(minutes=45)).isoformat(timespec="seconds")
            recent_enter = conn.execute(
                """
                SELECT payload_json FROM events
                WHERE type = 'geo.enter' AND ts >= ?
                ORDER BY ts DESC LIMIT 10
                """,
                (home_cutoff,),
            ).fetchall()
            arrived_home = False
            for row in recent_enter:
                try:
                    if json.loads(row["payload_json"]).get("place") == "home":
                        arrived_home = True
                        break
                except ValueError:
                    pass
            if arrived_home:
                sig = ",".join(str(p["id"]) for p in ready_parcels)
                key = f"parcel_home:{now.strftime('%Y-%m-%d')}:{sig}"
                lines = "\n".join(_fmt_parcel(p) for p in ready_parcels)
                alerts.append(
                    (
                        key,
                        "parcel_home",
                        f"📦 到家顺路取件：还有 {len(ready_parcels)} 个快递待取：\n{lines}",
                        False,
                    )
                )

            # 6b) 滞留超过 24 小时（且 7 天内）催取提醒
            stale_items: list[tuple[Any, int]] = []
            for p in ready_parcels:
                try:
                    upd_dt = datetime.fromisoformat(str(p["updated_at"]))
                    if upd_dt.tzinfo is None:
                        upd_dt = upd_dt.replace(tzinfo=CST)
                    age_h = (now - upd_dt).total_seconds() / 3600.0
                    if 24.0 <= age_h <= 168.0:
                        stale_items.append((p, int(round(age_h))))
                except ValueError:
                    pass
            if stale_items:
                stale_sig = ",".join(str(p["id"]) for p, _ in stale_items)
                key = f"parcel_stale:{now.strftime('%Y-%m-%d')}:{stale_sig}"
                lines = "\n".join(
                    f"{_fmt_parcel(p)}（已放约 {age_h} 小时）" for p, age_h in stale_items
                )
                alerts.append(
                    (
                        key,
                        "parcel_stale",
                        f"📮 快递滞留提醒：以下快递已到站超 24 小时，记得及时领取以免产生滞留费：\n{lines}",
                        False,
                    )
                )

        # 7) 统一生活事件卡点提醒（演出/电影/抢票/酒店免费取消/就医体检/自动续费/充电宝防忘还）
        home_cutoff = (now - timedelta(minutes=45)).isoformat(timespec="seconds")
        recent_home_enter = any(
            (json.loads(r["payload_json"]).get("place") == "home")
            for r in conn.execute(
                "SELECT payload_json FROM events WHERE type = 'geo.enter' AND ts >= ? ORDER BY ts DESC LIMIT 10",
                (home_cutoff,),
            ).fetchall()
            if r["payload_json"]
        )

        for ev in conn.execute(
            """
            SELECT id, category, title, venue, start_at, remind_before_min, code, extra_tip, status
            FROM life_events
            WHERE status IN ('upcoming', 'active')
            """
        ).fetchall():
            cat = str(ev["category"])
            venue_part = f"（{ev['venue']}）" if ev["venue"] else ""
            code_part = f"，凭码/座位：{ev['code']}" if ev["code"] else ""
            tip_part = f"\n提示：{ev['extra_tip']}" if ev["extra_tip"] else ""

            # 7a) 共享充电宝防忘还刺客
            if cat == "powerbank" and ev["status"] == "active":
                if recent_home_enter:
                    key = f"pb_home:{ev['id']}:{now.strftime('%Y-%m-%d-%H')}"
                    alerts.append(
                        (
                            key,
                            "powerbank",
                            f"⚡ 充电宝防忘还告警：检测到你已到家，但「{ev['title']}」{venue_part} 尚未归还！快翻翻包，避免被扣 99 元买断费。\n如已归还请回复「已还充电宝」。",
                            True,
                        )
                    )
                if ev["start_at"]:
                    try:
                        rent_dt = datetime.fromisoformat(str(ev["start_at"]))
                        if rent_dt.tzinfo is None:
                            rent_dt = rent_dt.replace(tzinfo=CST)
                        rent_h = (now - rent_dt).total_seconds() / 3600.0
                        if 3.0 <= rent_h <= 24.0:
                            key = f"pb_3h:{ev['id']}"
                            alerts.append(
                                (
                                    key,
                                    "powerbank",
                                    f"🔋 充电宝归还提醒：「{ev['title']}」{venue_part} 已租借约 {int(round(rent_h))} 小时，记得及时归还哦！",
                                    False,
                                )
                            )
                    except ValueError:
                        pass
                continue

            if not ev["start_at"]:
                continue
            try:
                st = datetime.fromisoformat(str(ev["start_at"]))
                if st.tzinfo is None:
                    st = st.replace(tzinfo=CST)
            except ValueError:
                continue

            diff_min = (st - now).total_seconds() / 60.0
            diff_h = diff_min / 60.0

            if cat == "rush_buy" and 5 <= diff_min <= 35:
                key = f"rush:{ev['id']}:{st.strftime('%Y%m%d%H%M')}"
                alerts.append(
                    (
                        key,
                        "rush_buy",
                        f"🎫 抢票开售预警：「{ev['title']}」{venue_part} 将在约 {max(1, int(round(diff_min)))} 分钟后（{st.strftime('%H:%M')}）开抢，提前打开 App 准备！{tip_part}",
                        True,
                    )
                )
            elif cat == "hotel_cancel" and 4.5 <= diff_h <= 7.5:
                key = f"hcancel:{ev['id']}:{st.strftime('%Y%m%d%H%M')}"
                alerts.append(
                    (
                        key,
                        "hotel_cancel",
                        f"🏨 酒店免费取消倒计时：「{ev['title']}」{venue_part} 最晚免费取消时间为 {st.strftime('%m-%d %H:%M')}（剩约 {int(round(diff_h))} 小时）。如果不去住记得提前退，避免扣房费！",
                        False,
                    )
                )
            elif cat == "renewal" and 18.0 <= diff_h <= 30.0:
                key = f"renew24h:{ev['id']}:{st.strftime('%Y%m%d')}"
                alerts.append(
                    (
                        key,
                        "renewal",
                        f"💸 自动续费防刺客：「{ev['title']}」{venue_part} 将在明天（{st.strftime('%m-%d')}）自动续费，不用记得提前关闭！{tip_part}",
                        False,
                    )
                )
            elif cat == "medical":
                tomorrow_str = (now + timedelta(days=1)).strftime("%Y-%m-%d")
                if st.strftime("%Y-%m-%d") == tomorrow_str and (
                    (now.hour == 19 and now.minute >= 30) or now.hour in (20, 21)
                ):
                    key = f"med_eve:{ev['id']}"
                    alerts.append(
                        (
                            key,
                            "medical",
                            f"🏥 明日就医/体检准备：「{ev['title']}」{venue_part} 时间为明早 {st.strftime('%H:%M')}。请确认是否需要空腹、带好身份证和医保卡！{tip_part}",
                            False,
                        )
                    )
                elif 1.3 <= diff_h <= 3.0:
                    key = f"med_2h:{ev['id']}"
                    alerts.append(
                        (
                            key,
                            "medical",
                            f"🏥 就诊出发提醒：「{ev['title']}」{venue_part} 将于 {st.strftime('%H:%M')} 开始{code_part}，记得带证件提前出发！{tip_part}",
                            True,
                        )
                    )
            else:
                lead = max(30, int(ev["remind_before_min"] or 90))
                if max(5, lead - 35) <= diff_min <= lead + 10:
                    icon_map = {
                        "show": "🎤",
                        "movie": "🎬",
                        "hotel": "🏨",
                        "dining": "🍽️",
                        "gov": "🏛️",
                    }
                    icon = icon_map.get(cat, "📌")
                    key = f"life:{ev['id']}:{st.strftime('%Y%m%d%H%M')}"
                    alerts.append(
                        (
                            key,
                            cat,
                            f"{icon} 活动提醒：「{ev['title']}」{venue_part} 将于 {st.strftime('%H:%M')} 开始{code_part}，注意安排出发时间！{tip_part}",
                            False,
                        )
                    )

        # 8) 「闹钟 × 明早行程」防睡过头哨兵（每晚 21:30 ~ 22:55 自动核对一次）
        if (now.hour == 21 and now.minute >= 30) or now.hour == 22:
            for warn in _compute_alarm_risk_warnings(conn, now):
                key = f"alarm_risk:{warn['date']}:{warn['earliest_at']}"
                alerts.append((key, "alarm_risk", f"⏰ 防睡过头提醒：{warn['message']}", False))

        # 9) 周期节律 & 重要纪念日提醒（recurring_rules）
        for rec_alert in evaluate_recurring_alerts(conn, now):
            alerts.append(rec_alert)

        # 10) 状态关怀雷达（连续熬夜在 21:45~22:55 低频温和关怀）
        baseline = compute_routine_baseline(conn, now)
        for sig in evaluate_care_signals(conn, rules, now, ctx, baseline):
            if sig.get("rule_alert_ready"):
                key = f"{sig['kind']}:{now.strftime('%Y-%m-%d')}"
                alerts.append((key, str(sig["kind"]), str(sig["message"]), False))

        # 11) 小米运动健康登录态过期提醒（每 3 天最多提醒 1 次，引导去 App 扫码续期）
        mi_acc = conn.execute(
            "SELECT status, last_error FROM mi_health_account WHERE id = 1"
        ).fetchone()
        if mi_acc and str(mi_acc["status"]) == "expired":
            # 每 3 天桶去重，避免天天催
            day_bucket = now.toordinal() // 3
            key = f"mi_health_expired:{day_bucket}"
            alerts.append(
                (
                    key,
                    "mi_health",
                    "⌚ 小米运动健康授权已过期，手环睡眠与心率同步已暂缓。打开生活助手 App「设置 → 小米运动健康」重新扫码授权即可恢复。",
                    False,
                )
            )

        # 过滤用户个人偏好静音项 + 去重 + P0 直推 / P1 情境防打扰缓冲合并
        p0_to_send: list[str] = []
        fresh_p1_items: list[tuple[str, str, str]] = []  # (key, category, msg)
        now_str = now.isoformat(timespec="seconds")

        for key, cat, msg, is_p0 in alerts:
            # 静音规则检查（P0 紧急告警不被泛静音误杀，除非显式静音该精确类别）
            if cat in muted or (cat.startswith("parcel_") and "parcel" in muted):
                if not is_p0:
                    continue
            seen = conn.execute(
                "SELECT 1 FROM alert_history WHERE alert_key = ?", (key,)
            ).fetchone()
            if seen is not None:
                continue

            if is_p0:
                conn.execute(
                    "INSERT INTO alert_history (alert_key, sent_at) VALUES (?, ?)", (key, now_str)
                )
                record_nudge(conn, now, kind=f"rule_p0_{cat}", priority="p0", summary=msg[:80])
                p0_to_send.append(msg)
            else:
                fresh_p1_items.append((key, cat, msg))

        to_send: list[str] = list(p0_to_send)

        if ctx.get("busy"):
            # 正在开会 / 开车 / 夜间睡眠：暂缓 P1 入缓冲队列，不打扰用户
            for key, cat, msg in fresh_p1_items:
                conn.execute(
                    "INSERT OR IGNORE INTO alert_history (alert_key, sent_at) VALUES (?, ?)",
                    (key, now_str),
                )
                enqueue_deferred_alert(conn, key, cat, msg, now, ttl_hours=10, release_hint="idle")
        else:
            # 非忙碌：检查当日非 P0 配额，将本次 P1 与之前暂存的缓冲 P1 合并成 1 条清爽短消息
            budget = get_daily_nudge_budget(conn, rules, now)
            if budget["remaining"] > 0:
                fresh_p1_msgs: list[str] = []
                nudge_kind = None
                for key, cat, msg in fresh_p1_items:
                    conn.execute(
                        "INSERT OR IGNORE INTO alert_history (alert_key, sent_at) VALUES (?, ?)",
                        (key, now_str),
                    )
                    fresh_p1_msgs.append(msg)
                    if cat in {"care_sleep", "care_sedentary"}:
                        nudge_kind = cat
                bundled_p1 = flush_deferred_alerts(
                    conn,
                    rules,
                    now,
                    ctx,
                    extra_p1_messages=fresh_p1_msgs,
                    nudge_kind=nudge_kind,
                )
                if bundled_p1:
                    to_send.append(bundled_p1)

    # 关键：无告警时不打印任何字节，配合 Hermes --no-agent 实现 100% 静默零 Token
    if to_send:
        print("\n\n".join(to_send))


# ---------- health（小米运动健康云端同步与查询，严禁泄露任何 Token） ----------


def cmd_health_sync(args: argparse.Namespace) -> None:
    cfg, db = _get_ctx(args.tenant, args.data_root)
    res = sync_tenant_mi_health(cfg, db, args.tenant, days=args.days)
    _dump({"tenant": args.tenant, **res})


def cmd_health_status(args: argparse.Namespace) -> None:
    cfg, db = _get_ctx(args.tenant, args.data_root)
    status = get_account_status(cfg, db, args.tenant)
    with db.connect() as conn:
        recent = [
            dict(r)
            for r in conn.execute(
                "SELECT * FROM mi_health_daily ORDER BY local_date DESC LIMIT 7"
            ).fetchall()
        ]
    _dump({"tenant": args.tenant, **status, "recent_7d": recent})


# ---------- cleanup 子命令 ----------


def cmd_cleanup(args: argparse.Namespace) -> None:
    cfg, db = _get_ctx(args.tenant, args.data_root)
    now = datetime.now(CST)
    day7 = (now - timedelta(days=7)).strftime("%Y-%m-%d")
    day3 = (now - timedelta(days=3)).strftime("%Y-%m-%d")
    day30 = (now - timedelta(days=30)).isoformat(timespec="seconds")

    removed_files = 0
    with db.connect() as conn:
        ev_del = conn.execute(
            "DELETE FROM events WHERE local_date < ? AND type NOT IN ('device.first_unlock', 'health.steps', 'usage.daily')",
            (day7,),
        ).rowcount
        conn.execute(
            "DELETE FROM events WHERE local_date < ? AND type IN ('geo.parked', 'notify.raw', 'notify.dropped')",
            (day3,),
        )
        conn.execute(
            "DELETE FROM pending_notifications WHERE substr(created_at, 1, 10) < ?",
            (day3,),
        )
        conn.execute("DELETE FROM screen_transitions WHERE local_date < ?", (day3,))
        conn.execute("DELETE FROM alert_history WHERE sent_at < ?", (day30,))
        conn.execute("DELETE FROM parking_notes WHERE parked_at < ?", (day30,))
        conn.execute(
            "DELETE FROM life_events WHERE status IN ('done', 'cancelled') AND updated_at < ?",
            (day30,),
        )
        conn.execute(
            "DELETE FROM agent_followups WHERE status IN ('sent', 'dispatched', 'cancelled', 'suppressed') AND updated_at < ?",
            (day30,),
        )
        conn.execute(
            "DELETE FROM deferred_alerts WHERE status IN ('sent', 'expired') AND created_at < ?",
            (day30,),
        )
        conn.execute("DELETE FROM nudge_log WHERE created_at < ?", (day30,))
        expire_stale_followups(conn, now)
        expire_old_deferred_alerts(conn, now)

        old_photos = conn.execute(
            "SELECT photo_id, image_path FROM todo_scans WHERE local_date < ?", (day7,)
        ).fetchall()
        for row in old_photos:
            try:
                p = Path(row["image_path"])
                if p.exists():
                    p.unlink()
                    removed_files += 1
            except OSError:
                pass
        conn.execute("DELETE FROM todo_scans WHERE local_date < ?", (day7,))
        db.write_audit(conn, "system", "cleanup", f"events={ev_del}, photo_files={removed_files}")

    _dump({"ok": True, "tenant": args.tenant, "deleted_events": ev_del, "removed_photo_files": removed_files})


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="la-cli", description="生活助手受限数据管理工具")
    p.add_argument("--data-root", default=None, help="覆盖默认数据目录 /data/life-assistant")
    sub = p.add_subparsers(dest="cmd", required=True)

    # inbox
    inbox = sub.add_parser("inbox", help="查看或标记待处理照片与白名单通知")
    inbox_sub = inbox.add_subparsers(dest="subcmd", required=True)
    il = inbox_sub.add_parser("list")
    il.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    il.add_argument("--stable", action="store_true", help="输出无时间戳稳定摘要供 monitor_script 哈希比对")
    il.set_defaults(func=cmd_inbox_list)

    im = inbox_sub.add_parser("mark-notify")
    im.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    im.add_argument("--id", required=True)
    im.add_argument("--status", choices=["processed", "ignored"], default="processed")
    im.set_defaults(func=cmd_inbox_mark_notify)

    # photo
    photo = sub.add_parser("photo", help="更新待办照片处理状态")
    photo_sub = photo.add_subparsers(dest="subcmd", required=True)
    ps = photo_sub.add_parser("status")
    ps.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    ps.add_argument("--id", required=True)
    ps.add_argument("--status", choices=["uploaded", "confirming", "done", "failed"], required=True)
    ps.add_argument("--count", type=int, default=None)
    ps.add_argument("--draft", default=None)
    ps.set_defaults(func=cmd_photo_status)

    # todo
    todo = sub.add_parser("todo", help="管理待办承诺表 commitments")
    todo_sub = todo.add_subparsers(dest="subcmd", required=True)
    ta = todo_sub.add_parser("add")
    ta.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    ta.add_argument("--title", required=True)
    ta.add_argument("--due", default=None)
    ta.add_argument("--priority", choices=["normal", "high"], default="normal")
    ta.add_argument("--source", choices=["photo", "qq", "calendar"], default="qq")
    ta.add_argument("--scan", default=None)
    ta.set_defaults(func=cmd_todo_add)

    tl = todo_sub.add_parser("list")
    tl.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    tl.add_argument("--status", choices=["open", "done", "snoozed", "ignored", "all"], default="open")
    tl.set_defaults(func=cmd_todo_list)

    tu = todo_sub.add_parser("update")
    tu.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    tu.add_argument("--id", type=int, required=True)
    tu.add_argument("--status", choices=["open", "done", "snoozed", "ignored"], required=True)
    tu.add_argument("--title", default=None)
    tu.add_argument("--due", default=None)
    tu.add_argument("--until", default=None)
    tu.set_defaults(func=cmd_todo_update)

    # trip
    trip = sub.add_parser("trip", help="新增或更新行程卡片")
    trip_sub = trip.add_subparsers(dest="subcmd", required=True)
    tr = trip_sub.add_parser("upsert")
    tr.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    tr.add_argument("--mode", choices=["train", "flight", "other"], required=True)
    tr.add_argument("--no", required=True)
    tr.add_argument("--depart", required=True)
    tr.add_argument("--origin", default=None)
    tr.add_argument("--destination", default=None)
    tr.add_argument("--gate", default=None)
    tr.add_argument("--seat", default=None)
    tr.add_argument("--status", default="scheduled")
    tr.add_argument("--event-id", default=None)
    tr.set_defaults(func=cmd_trip_upsert)

    # parcel
    parcel = sub.add_parser("parcel", help="管理全生命周期快递（在途/派送/待取/签收待确认/已取）")
    parcel_sub = parcel.add_subparsers(dest="subcmd", required=True)
    pa = parcel_sub.add_parser("upsert")
    pa.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    pa.add_argument("--station", default="")
    pa.add_argument("--carrier", default=None)
    pa.add_argument("--code", default=None)
    pa.add_argument("--waybill-tail", default=None, help="运单尾号后 4 位（用于跨渠道去重合并）")
    pa.add_argument(
        "--status",
        choices=["in_transit", "delivering", "ready", "signed_unconfirmed", "picked"],
        default="ready",
    )
    pa.add_argument("--note", default=None, help="物流进度或签收备注")
    pa.add_argument("--source", default=None, help="来源渠道（minus1/sms/cainiao/alipay/notify）")
    pa.add_argument("--verified-picked", action="store_true", help="是否具备驿站出库/用户确认强凭据")
    pa.add_argument("--event-id", default=None)
    pa.set_defaults(func=cmd_parcel_upsert)

    pl = parcel_sub.add_parser("list")
    pl.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    pl.add_argument(
        "--status",
        choices=["active", "ready", "delivering", "in_transit", "signed_unconfirmed", "picked", "all"],
        default="active",
    )
    pl.add_argument("--now", default=None, help="可选 ISO 时间覆盖（仅测试用）")
    pl.set_defaults(func=cmd_parcel_list)

    pm = parcel_sub.add_parser("mark-all-picked")
    pm.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    pm.add_argument("--id", type=int, default=None, help="可选指定单个包裹 ID")
    pm.add_argument("--waybill-tail", default=None, help="可选按运单后 4 位精准标记")
    pm.add_argument("--station", default=None, help="可选按驿站关键词过滤")
    pm.add_argument("--ready-only", dest="include_signed", action="store_false", default=True, help="仅标记 ready，不连带签收待确认项")
    pm.set_defaults(func=cmd_parcel_mark_all_picked)

    # takeout (外卖实时履约与历史记录)
    takeout = sub.add_parser("takeout", help="管理外卖实时履约状态与取餐码")
    takeout_sub = takeout.add_subparsers(dest="subcmd", required=True)
    tu_up = takeout_sub.add_parser("upsert")
    tu_up.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    tu_up.add_argument("--platform", default=None, help="平台名（美团外卖/饿了么/京东秒送等）")
    tu_up.add_argument("--merchant", default=None, help="商家名")
    tu_up.add_argument(
        "--status",
        choices=["accepted", "preparing", "delivering", "arriving", "delivered", "cancelled"],
        default="accepted",
    )
    tu_up.add_argument("--code", default=None, help="取餐码/开柜码")
    tu_up.add_argument("--location", default=None, help="外卖柜/放餐位置")
    tu_up.add_argument("--eta", default=None, help="预计送达时间")
    tu_up.add_argument("--note", default=None)
    tu_up.add_argument("--event-id", default=None)
    tu_up.set_defaults(func=cmd_takeout_upsert)

    tu_ls = takeout_sub.add_parser("list")
    tu_ls.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    tu_ls.add_argument("--status", choices=["active", "accepted", "preparing", "delivering", "arriving", "delivered", "cancelled", "all"], default="active")
    tu_ls.add_argument("--hours", type=int, default=None, help="回溯小时数（active 默认 24h，all 默认 168h / 7 天）")
    tu_ls.add_argument("--now", default=None)
    tu_ls.set_defaults(func=cmd_takeout_list)

    # profile (个人偏好与长期记忆)
    prof = sub.add_parser("profile", help="管理个人偏好与长期记忆 user_profile")
    prof_sub = prof.add_subparsers(dest="subcmd", required=True)
    p_set = prof_sub.add_parser("set")
    p_set.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    p_set.add_argument("--key", required=True)
    p_set.add_argument("--value", required=True)
    p_set.add_argument("--category", choices=["preference", "rule", "habit", "fact"], default="preference")
    p_set.add_argument("--source", choices=["qq", "auto", "system"], default="qq")
    p_set.set_defaults(func=cmd_profile_set)

    p_list = prof_sub.add_parser("list")
    p_list.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    p_list.add_argument("--category", choices=["preference", "rule", "habit", "fact"], default=None)
    p_list.set_defaults(func=cmd_profile_list)

    p_del = prof_sub.add_parser("delete")
    p_del.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    p_del.add_argument("--key", required=True)
    p_del.set_defaults(func=cmd_profile_delete)

    # recurring (周期循环 & 重要生日纪念日)
    rec = sub.add_parser("recurring", help="管理周期循环事项与生日/纪念日")
    rec_sub = rec.add_subparsers(dest="subcmd", required=True)
    r_add = rec_sub.add_parser("add")
    r_add.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    r_add.add_argument("--title", required=True)
    r_add.add_argument("--kind", choices=["recurring", "anniversary", "birthday"], default="recurring")
    r_add.add_argument("--schedule-type", choices=["monthly", "weekly", "yearly", "interval_days"], required=True)
    r_add.add_argument("--expr", required=True, help="monthly:15 | weekly:1..7/mon | yearly:05-08 | interval_days:90")
    r_add.add_argument("--remind-days", default="0", help="提前提醒天数列表，如 7,3,0")
    r_add.add_argument("--time", default="09:30", help="提醒时间 HH:MM")
    r_add.add_argument("--anchor", default=None, help="interval_days 基准日期 YYYY-MM-DD")
    r_add.add_argument("--note", default=None)
    r_add.set_defaults(func=cmd_recurring_add)

    r_list = rec_sub.add_parser("list")
    r_list.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    r_list.add_argument("--status", choices=["active", "paused", "archived", "all"], default="active")
    r_list.set_defaults(func=cmd_recurring_list)

    r_upd = rec_sub.add_parser("update")
    r_upd.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    r_upd.add_argument("--id", type=int, required=True)
    r_upd.add_argument("--status", choices=["active", "paused", "archived"], default=None)
    r_upd.add_argument("--title", default=None)
    r_upd.add_argument("--expr", default=None)
    r_upd.add_argument("--remind-days", default=None)
    r_upd.add_argument("--time", default=None)
    r_upd.add_argument("--anchor", default=None)
    r_upd.add_argument("--note", default=None)
    r_upd.set_defaults(func=cmd_recurring_update)

    # followup (自主便利贴 / 精准到分钟定时跟进)
    fu = sub.add_parser("followup", help="管理自主便利贴与精准定时跟进")
    fu_sub = fu.add_subparsers(dest="subcmd", required=True)
    f_add = fu_sub.add_parser("add")
    f_add.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    f_add.add_argument("--at", required=True, help="精确到分钟的东八区 ISO 时间，如 2026-12-01T19:50:00+08:00")
    f_add.add_argument("--message", required=True, help="direct 模式为发送文案；think 模式为二次思考指令")
    f_add.add_argument("--mode", choices=["direct", "think"], default="direct")
    f_add.add_argument("--priority", choices=["p0", "p1"], default="p1")
    f_add.add_argument("--reason", default="", help="设立原因（向用户透明展示）")
    f_add.add_argument("--related-type", default=None)
    f_add.add_argument("--related-id", default=None)
    f_add.add_argument("--dedupe-key", default=None, help="可选去重键，避免重复埋同一条便利贴")
    f_add.set_defaults(func=cmd_followup_add)

    f_list = fu_sub.add_parser("list")
    f_list.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    f_list.add_argument("--status", choices=["pending", "dispatched", "sent", "cancelled", "suppressed", "all"], default="pending")
    f_list.set_defaults(func=cmd_followup_list)

    f_can = fu_sub.add_parser("cancel")
    f_can.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    f_can.add_argument("--id", type=int, required=True)
    f_can.set_defaults(func=cmd_followup_cancel)

    f_disp = fu_sub.add_parser("dispatch")
    f_disp.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    f_disp.add_argument("--mode", choices=["direct", "think"], required=True)
    f_disp.add_argument("--now", default=None, help="可选 ISO 时间覆盖（仅测试用）")
    f_disp.set_defaults(func=cmd_followup_dispatch)

    # event (统一生活事件：演出/电影/酒店/免费取消/就医/抢票/续费/充电宝/餐饮/政务)
    event = sub.add_parser("event", help="管理演出/电影/酒店/就医/抢票/续费/充电宝等生活事件")
    event_sub = event.add_subparsers(dest="subcmd", required=True)
    eu = event_sub.add_parser("upsert")
    eu.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    eu.add_argument(
        "--category",
        choices=[
            "show", "movie", "hotel", "hotel_cancel", "medical",
            "rush_buy", "renewal", "powerbank", "dining", "gov", "other",
        ],
        required=True,
    )
    eu.add_argument("--title", required=True)
    eu.add_argument("--venue", default=None)
    eu.add_argument("--start", default=None)
    eu.add_argument("--remind-min", type=int, default=90)
    eu.add_argument("--code", default=None)
    eu.add_argument("--tip", default=None)
    eu.add_argument("--status", choices=["upcoming", "active", "done", "cancelled"], default=None)
    eu.add_argument("--event-id", default=None)
    eu.set_defaults(func=cmd_event_upsert)

    el = event_sub.add_parser("list")
    el.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    el.add_argument("--category", default=None)
    el.add_argument("--status", choices=["open", "upcoming", "active", "done", "cancelled", "all"], default="open")
    el.set_defaults(func=cmd_event_list)

    eup = event_sub.add_parser("update")
    eup.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    eup.add_argument("--id", type=int, required=True)
    eup.add_argument("--status", choices=["upcoming", "active", "done", "cancelled"], required=True)
    eup.add_argument("--code", default=None)
    eup.add_argument("--tip", default=None)
    eup.set_defaults(func=cmd_event_update)

    # parking (拍照车位备注 + 蓝牙自动停车点联合查询)
    park = sub.add_parser("parking", help="记录或查询最近停车位置（车位照片+自动蓝牙定位）")
    park_sub = park.add_subparsers(dest="subcmd", required=True)
    ps_set = park_sub.add_parser("set")
    ps_set.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    ps_set.add_argument("--location", required=True)
    ps_set.add_argument("--photo-id", default=None)
    ps_set.add_argument("--lat", type=float, default=None)
    ps_set.add_argument("--lng", type=float, default=None)
    ps_set.add_argument("--at", default=None)
    ps_set.set_defaults(func=cmd_parking_set)

    ps_latest = park_sub.add_parser("latest")
    ps_latest.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    ps_latest.set_defaults(func=cmd_parking_latest)

    # context
    ctx = sub.add_parser("context", help="导出实时情境或供晨报/晚报/周复盘/思考脉搏使用的脱敏上下文")
    ctx_sub = ctx.add_subparsers(dest="subcmd", required=True)
    cs = ctx_sub.add_parser("status")
    cs.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    cs.add_argument("--now", default=None, help="可选 ISO 时间覆盖（仅测试用）")
    cs.set_defaults(func=cmd_context_status)

    cb = ctx_sub.add_parser("brief")
    cb.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    cb.add_argument("--type", choices=["morning", "evening", "weekly", "pulse"], required=True)
    cb.add_argument("--now", default=None, help="可选 ISO 时间覆盖（仅测试用）")
    cb.set_defaults(func=cmd_context_brief)

    # check
    chk = sub.add_parser("check", help="纯规则巡检（零 Token）")
    chk_sub = chk.add_subparsers(dest="subcmd", required=True)
    ca = chk_sub.add_parser("alerts")
    ca.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    ca.add_argument("--now", default=None, help="可选 ISO 时间覆盖（仅测试用）")
    ca.set_defaults(func=cmd_check_alerts)

    # health (小米运动健康云端同步与脱敏摘要)
    hlth = sub.add_parser("health", help="同步或查询小米手环健康数据（严禁暴露凭据）")
    hlth_sub = hlth.add_subparsers(dest="subcmd", required=True)
    hs = hlth_sub.add_parser("sync")
    hs.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    hs.add_argument("--days", type=int, default=3)
    hs.set_defaults(func=cmd_health_sync)

    hst = hlth_sub.add_parser("status")
    hst.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    hst.set_defaults(func=cmd_health_status)

    # cleanup
    cln = sub.add_parser("cleanup", help="清理过期原始事件与照片")
    cln.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    cln.set_defaults(func=cmd_cleanup)

    # doctor (系统健康与 Agent 自动环境探测)
    doc = sub.add_parser("doctor", help="输出系统状态、触发器与可用能力 JSON（供排障及 Agent 自动接入）")
    doc.add_argument("--tenant", default=None, help="可选租户标识（单人部署可省略）")
    doc.set_defaults(func=cmd_doctor)

    # device (设备令牌全生命周期管理)
    dev = sub.add_parser("device", help="管理移动端设备与 Bearer Token（新增/列表/轮换/吊销）")
    dev_sub = dev.add_subparsers(dest="subcmd", required=True)
    dev_list = dev_sub.add_parser("list", help="列出已注册设备（Token 自动脱敏）")
    dev_list.set_defaults(func=cmd_device_list)

    dev_add = dev_sub.add_parser("add", help="注册新设备并生成高熵随机 Token")
    dev_add.add_argument("device_id", help="设备唯一标识（如 my-phone）")
    dev_add.add_argument("--tenant", default=None, help="可选租户标识（默认单人 default）")
    dev_add.add_argument("--mode", choices=["full", "shared"], default="full")
    dev_add.add_argument("--name", default="", help="设备显示名")
    dev_add.add_argument("--url", default="", help="可选服务器对外地址，传入后同时输出 App 配对 JSON")
    dev_add.set_defaults(func=cmd_device_add)

    dev_rot = dev_sub.add_parser("rotate", help="立即轮换指定设备的 Token 并使旧 Token 失效")
    dev_rot.add_argument("device_id", help="待轮换的设备 ID")
    dev_rot.add_argument("--url", default="", help="可选服务器对外地址，传入后同时输出最新配对 JSON")
    dev_rot.set_defaults(func=cmd_device_rotate)

    dev_rev = dev_sub.add_parser("revoke", help="吊销并移除指定设备")
    dev_rev.add_argument("device_id", help="待吊销的设备 ID")
    dev_rev.set_defaults(func=cmd_device_revoke)

    # pair (生成手机端配对 JSON 或阅后即焚一次性短码)
    pr = sub.add_parser("pair", help="导出设备配对 JSON，或向本机网关申请一次性阅后即焚配对链接")
    pr.add_argument("--url", required=True, help="手机访问服务器的完整地址（如 https://1-2-3-4.sslip.io）")
    pr.add_argument("--device-id", default="", help="设备 ID（单设备时可省略自动选取）")
    pr.add_argument("--ttl", type=int, default=300, help="一次性配对短码有效期（秒，默认 300）")
    pr.add_argument("--gateway", default="", help="本机网关地址（如 http://127.0.0.1:8000），配合 LA_AGENT_API_KEY 生成一次性短码")
    pr.set_defaults(func=cmd_pair)

    return p


def _devices_file(data_root: str | None) -> Path:
    cfg = ConfigManager(Path(data_root) if data_root else None)
    cfg.config_dir.mkdir(parents=True, exist_ok=True)
    return cfg.config_dir / "devices.yaml"


def _load_devices_raw(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        return []
    raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    items = raw.get("devices") or []
    return [dict(x) for x in items if isinstance(x, dict)]


def _save_devices_raw(path: Path, devices: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        yaml.safe_dump({"devices": devices}, allow_unicode=True, sort_keys=False),
        encoding="utf-8",
    )
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def cmd_doctor(args: argparse.Namespace) -> None:
    cfg = ConfigManager(Path(args.data_root) if args.data_root else None)
    _dump(build_doctor_report(cfg, tenant=args.tenant))


def cmd_device_list(args: argparse.Namespace) -> None:
    path = _devices_file(args.data_root)
    devices = _load_devices_raw(path)
    masked = []
    for d in devices:
        tok = str(d.get("token") or "")
        masked.append(
            {
                "device_id": d.get("device_id", ""),
                "tenant": d.get("tenant", get_default_tenant()),
                "mode": d.get("mode", "full"),
                "display_name": d.get("display_name", ""),
                "token_preview": (tok[:6] + "..." + tok[-4:]) if len(tok) > 12 else "***",
            }
        )
    _dump({"ok": True, "count": len(masked), "devices": masked})


def cmd_device_add(args: argparse.Namespace) -> None:
    path = _devices_file(args.data_root)
    devices = _load_devices_raw(path)
    if any(d.get("device_id") == args.device_id for d in devices):
        raise SystemExit(f"设备已存在：{args.device_id}（如需换密请执行 la-cli device rotate {args.device_id}）")
    tenant = (args.tenant or get_default_tenant()).strip() or "default"
    token = "dt_" + secrets.token_urlsafe(32)
    entry = {
        "device_id": args.device_id,
        "tenant": tenant,
        "mode": args.mode,
        "display_name": args.name or args.device_id,
        "token": token,
    }
    devices.append(entry)
    _save_devices_raw(path, devices)

    cfg = ConfigManager(Path(args.data_root) if args.data_root else None)
    rules_path = cfg.config_dir / f"tenant-{tenant}-rules.yaml"
    if not rules_path.is_file():
        tpl = ROOT / "deploy" / "tenant-rules-template.yaml"
        if tpl.is_file():
            rules_path.write_text(tpl.read_text(encoding="utf-8"), encoding="utf-8")

    out: dict[str, Any] = {
        "ok": True,
        "device_id": args.device_id,
        "tenant": tenant,
        "mode": args.mode,
        "token": token,
    }
    if args.url:
        out["app_config_json"] = json.dumps(
            {"url": args.url.strip().rstrip("/"), "device_id": args.device_id, "token": token},
            ensure_ascii=False,
        )
    _dump(out)


def cmd_device_rotate(args: argparse.Namespace) -> None:
    path = _devices_file(args.data_root)
    devices = _load_devices_raw(path)
    target = next((d for d in devices if d.get("device_id") == args.device_id), None)
    if target is None:
        raise SystemExit(f"未找到设备：{args.device_id}")
    new_token = "dt_" + secrets.token_urlsafe(32)
    target["token"] = new_token
    _save_devices_raw(path, devices)
    out: dict[str, Any] = {"ok": True, "device_id": args.device_id, "token": new_token}
    if args.url:
        out["app_config_json"] = json.dumps(
            {"url": args.url.strip().rstrip("/"), "device_id": args.device_id, "token": new_token},
            ensure_ascii=False,
        )
    _dump(out)


def cmd_device_revoke(args: argparse.Namespace) -> None:
    path = _devices_file(args.data_root)
    devices = _load_devices_raw(path)
    kept = [d for d in devices if d.get("device_id") != args.device_id]
    if len(kept) == len(devices):
        raise SystemExit(f"未找到设备：{args.device_id}")
    _save_devices_raw(path, kept)
    _dump({"ok": True, "revoked": args.device_id, "remaining_devices": len(kept)})


def cmd_pair(args: argparse.Namespace) -> None:
    path = _devices_file(args.data_root)
    devices = _load_devices_raw(path)
    if not devices:
        raise SystemExit("尚未注册任何设备，请先运行 la-cli device add my-phone")
    if args.device_id:
        target = next((d for d in devices if d.get("device_id") == args.device_id), None)
    elif len(devices) == 1:
        target = devices[0]
    else:
        raise SystemExit("当前存在多台设备，请通过 --device-id 指定需要配对的设备")
    if target is None:
        raise SystemExit(f"未找到设备：{args.device_id}")

    public_url = args.url.strip().rstrip("/")
    pair_payload = {
        "url": public_url,
        "device_id": str(target["device_id"]),
        "token": str(target["token"]),
    }
    result: dict[str, Any] = {
        "ok": True,
        "device_id": pair_payload["device_id"],
        "app_config_json": json.dumps(pair_payload, ensure_ascii=False),
    }

    gw = args.gateway.strip().rstrip("/")
    agent_key = os.environ.get("LA_AGENT_API_KEY", "").strip()
    if gw and agent_key:
        req = urllib.request.Request(
            f"{gw}/v1/agent/pair",
            data=json.dumps({**pair_payload, "ttl_sec": int(args.ttl)}, ensure_ascii=False).encode("utf-8"),
            headers={
                "Content-Type": "application/json; charset=utf-8",
                "Authorization": f"Bearer {agent_key}",
            },
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=8) as resp:
            pair_resp = json.loads(resp.read().decode("utf-8"))
        result["one_time_pair_url"] = pair_resp.get("pair_url")
        result["one_time_ttl_sec"] = pair_resp.get("ttl_sec")

    _dump(result)


def main() -> None:
    parser = build_parser()
    args = parser.parse_args()
    if hasattr(args, "tenant") and not args.tenant:
        args.tenant = get_default_tenant()
    args.func(args)


if __name__ == "__main__":
    main()
