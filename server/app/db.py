"""租户独立 SQLite 数据库访问层（物理分库、WAL 模式、全表结构定义）。"""

from __future__ import annotations

import json
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Iterator

CST = timezone(timedelta(hours=8))


def now_iso() -> str:
    """返回当前东八区 ISO-8601 字符串（精确到秒）。"""
    return datetime.now(CST).isoformat(timespec="seconds")


def extract_local_date(ts: str) -> str:
    """从 ISO-8601 时间字符串提取本地日期 YYYY-MM-DD。"""
    if len(ts) >= 10 and ts[4] == "-" and ts[7] == "-":
        return ts[:10]
    return datetime.now(CST).strftime("%Y-%m-%d")


SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS devices (
    device_id TEXT PRIMARY KEY,
    mode TEXT NOT NULL DEFAULT 'full',
    app_version TEXT,
    os_sdk INTEGER,
    battery INTEGER,
    charging INTEGER,
    network TEXT,
    paused INTEGER NOT NULL DEFAULT 0,
    outbox_pending INTEGER NOT NULL DEFAULT 0,
    photo_pending INTEGER NOT NULL DEFAULT 0,
    modules_json TEXT NOT NULL DEFAULT '{}',
    last_heartbeat_at TEXT,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS events (
    event_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    type TEXT NOT NULL,
    ts TEXT NOT NULL,
    local_date TEXT NOT NULL,
    payload_json TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_events_date ON events(local_date);
CREATE INDEX IF NOT EXISTS idx_events_type_ts ON events(type, ts);

CREATE TABLE IF NOT EXISTS calendar_events (
    instance_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    title TEXT NOT NULL,
    start_ts TEXT NOT NULL,
    end_ts TEXT NOT NULL,
    all_day INTEGER NOT NULL DEFAULT 0,
    location TEXT,
    calendar_name TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_calendar_start ON calendar_events(start_ts);

CREATE TABLE IF NOT EXISTS pending_notifications (
    event_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    package_name TEXT NOT NULL,
    app_name TEXT NOT NULL,
    category_hint TEXT NOT NULL,
    title TEXT NOT NULL,
    text TEXT NOT NULL,
    posted_at TEXT NOT NULL,
    dedupe_key TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    created_at TEXT NOT NULL,
    processed_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_notify_status ON pending_notifications(status, created_at);
CREATE INDEX IF NOT EXISTS idx_notify_dedupe ON pending_notifications(dedupe_key, created_at);

CREATE TABLE IF NOT EXISTS todo_scans (
    photo_id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    taken_at TEXT NOT NULL,
    local_date TEXT NOT NULL,
    note TEXT NOT NULL DEFAULT '',
    image_path TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'uploaded',
    items_count INTEGER NOT NULL DEFAULT 0,
    draft_json TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_scans_status ON todo_scans(status, created_at);
CREATE INDEX IF NOT EXISTS idx_scans_date ON todo_scans(local_date);

CREATE TABLE IF NOT EXISTS commitments (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    title TEXT NOT NULL,
    due_at TEXT,
    priority TEXT NOT NULL DEFAULT 'normal',
    source TEXT NOT NULL DEFAULT 'qq',
    scan_id TEXT,
    status TEXT NOT NULL DEFAULT 'open',
    snooze_until TEXT,
    created_at TEXT NOT NULL,
    done_at TEXT,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_commitments_status ON commitments(status, due_at);

CREATE TABLE IF NOT EXISTS trips (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    dedupe_key TEXT NOT NULL UNIQUE,
    mode TEXT NOT NULL,
    no TEXT NOT NULL,
    depart_at TEXT NOT NULL,
    origin TEXT,
    destination TEXT,
    gate TEXT,
    seat TEXT,
    status TEXT NOT NULL DEFAULT 'scheduled',
    source_event_id TEXT,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_trips_depart ON trips(depart_at);

CREATE TABLE IF NOT EXISTS parcels (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    dedupe_key TEXT NOT NULL UNIQUE,
    carrier TEXT,
    station TEXT NOT NULL,
    pickup_code TEXT,
    waybill_tail TEXT,
    status TEXT NOT NULL DEFAULT 'ready',
    note TEXT,
    source TEXT,
    source_event_id TEXT,
    created_at TEXT,
    ready_at TEXT,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_parcels_status ON parcels(status, updated_at);

CREATE TABLE IF NOT EXISTS takeout_orders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    dedupe_key TEXT NOT NULL UNIQUE,
    platform TEXT,
    merchant TEXT,
    status TEXT NOT NULL DEFAULT 'accepted',
    pickup_code TEXT,
    drop_location TEXT,
    eta TEXT,
    note TEXT,
    source_event_id TEXT,
    created_at TEXT NOT NULL,
    delivered_at TEXT,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_takeout_status ON takeout_orders(status, updated_at);

CREATE TABLE IF NOT EXISTS life_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    dedupe_key TEXT NOT NULL UNIQUE,
    category TEXT NOT NULL,
    title TEXT NOT NULL,
    venue TEXT,
    start_at TEXT,
    remind_before_min INTEGER NOT NULL DEFAULT 90,
    code TEXT,
    extra_tip TEXT,
    status TEXT NOT NULL DEFAULT 'upcoming',
    source_event_id TEXT,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_life_events_status ON life_events(status, start_at);

CREATE TABLE IF NOT EXISTS parking_notes (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    location_text TEXT NOT NULL,
    photo_id TEXT,
    lat REAL,
    lng REAL,
    parked_at TEXT NOT NULL,
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_parking_notes_at ON parking_notes(parked_at DESC);

CREATE TABLE IF NOT EXISTS geo_state (
    device_id TEXT NOT NULL,
    place_id TEXT NOT NULL,
    inside INTEGER NOT NULL DEFAULT 0,
    hits INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT NOT NULL,
    PRIMARY KEY (device_id, place_id)
);

CREATE TABLE IF NOT EXISTS screen_transitions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id TEXT NOT NULL,
    ts TEXT NOT NULL,
    state TEXT NOT NULL,
    local_date TEXT NOT NULL,
    UNIQUE(device_id, ts, state)
);
CREATE INDEX IF NOT EXISTS idx_screen_date ON screen_transitions(local_date, ts);

CREATE TABLE IF NOT EXISTS sleep_estimates (
    local_date TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    sleep_at TEXT,
    wake_at TEXT,
    duration_min INTEGER,
    interruptions INTEGER NOT NULL DEFAULT 0,
    confidence REAL NOT NULL DEFAULT 0.5,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS usage_daily (
    local_date TEXT NOT NULL,
    device_id TEXT NOT NULL,
    total_min INTEGER NOT NULL DEFAULT 0,
    unlocks INTEGER NOT NULL DEFAULT 0,
    by_category_json TEXT NOT NULL DEFAULT '{}',
    late_night_json TEXT NOT NULL DEFAULT '[]',
    updated_at TEXT NOT NULL,
    PRIMARY KEY (local_date, device_id)
);

CREATE TABLE IF NOT EXISTS alert_history (
    alert_key TEXT PRIMARY KEY,
    sent_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS user_profile (
    key TEXT PRIMARY KEY,
    category TEXT NOT NULL DEFAULT 'preference',
    value TEXT NOT NULL,
    source TEXT NOT NULL DEFAULT 'qq',
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS recurring_rules (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    title TEXT NOT NULL,
    kind TEXT NOT NULL DEFAULT 'recurring',
    schedule_type TEXT NOT NULL,
    schedule_expr TEXT NOT NULL,
    remind_days_before TEXT NOT NULL DEFAULT '0',
    remind_time TEXT NOT NULL DEFAULT '09:30',
    last_anchor_date TEXT,
    note TEXT,
    status TEXT NOT NULL DEFAULT 'active',
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_recurring_status ON recurring_rules(status, kind);

CREATE TABLE IF NOT EXISTS agent_followups (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    mode TEXT NOT NULL DEFAULT 'direct',
    priority TEXT NOT NULL DEFAULT 'p1',
    trigger_at TEXT NOT NULL,
    message TEXT NOT NULL,
    reason TEXT NOT NULL DEFAULT '',
    related_type TEXT,
    related_id TEXT,
    dedupe_key TEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    created_at TEXT NOT NULL,
    dispatched_at TEXT,
    updated_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_followups_due ON agent_followups(status, trigger_at);
CREATE INDEX IF NOT EXISTS idx_followups_dedupe ON agent_followups(dedupe_key, status);

CREATE TABLE IF NOT EXISTS deferred_alerts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    alert_key TEXT NOT NULL UNIQUE,
    category TEXT NOT NULL DEFAULT 'general',
    message TEXT NOT NULL,
    created_at TEXT NOT NULL,
    expires_at TEXT NOT NULL,
    release_hint TEXT NOT NULL DEFAULT 'idle',
    status TEXT NOT NULL DEFAULT 'queued',
    sent_at TEXT
);
CREATE INDEX IF NOT EXISTS idx_deferred_status ON deferred_alerts(status, expires_at);

CREATE TABLE IF NOT EXISTS nudge_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    local_date TEXT NOT NULL,
    kind TEXT NOT NULL,
    priority TEXT NOT NULL DEFAULT 'p1',
    summary TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_nudge_date ON nudge_log(local_date, priority);
CREATE INDEX IF NOT EXISTS idx_nudge_kind ON nudge_log(kind, created_at);

CREATE TABLE IF NOT EXISTS mi_health_account (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    mi_user_id_masked TEXT NOT NULL DEFAULT '',
    region TEXT NOT NULL DEFAULT 'cn',
    status TEXT NOT NULL DEFAULT 'unbound',
    last_sync_at TEXT,
    last_error TEXT NOT NULL DEFAULT '',
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS mi_health_daily (
    local_date TEXT PRIMARY KEY,
    sleep_at TEXT,
    wake_at TEXT,
    sleep_duration_min INTEGER,
    deep_sleep_min INTEGER,
    light_sleep_min INTEGER,
    rem_sleep_min INTEGER,
    awake_min INTEGER,
    nap_min INTEGER,
    sleep_score INTEGER,
    resting_hr INTEGER,
    hr_avg INTEGER,
    hr_min INTEGER,
    hr_max INTEGER,
    spo2_avg INTEGER,
    spo2_min INTEGER,
    stress_avg INTEGER,
    steps INTEGER,
    calories INTEGER,
    workouts_json TEXT NOT NULL DEFAULT '[]',
    synced_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS audit_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    detail TEXT NOT NULL DEFAULT '',
    created_at TEXT NOT NULL
);
"""


class TenantDB:
    """封装单个租户 SQLite 数据库的连接与基础操作。"""

    def __init__(self, db_path: Path) -> None:
        self.db_path = db_path
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_schema()

    @contextmanager
    def connect(self) -> Iterator[sqlite3.Connection]:
        """获取 WAL 模式连接并自动提交或回滚。"""
        conn = sqlite3.connect(str(self.db_path), timeout=10.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA busy_timeout=5000;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        conn.execute("PRAGMA foreign_keys=ON;")
        try:
            yield conn
            conn.commit()
        except Exception:
            conn.rollback()
            raise
        finally:
            conn.close()

    def _init_schema(self) -> None:
        with self.connect() as conn:
            conn.executescript(SCHEMA_SQL)
            self._migrate_schema(conn)

    def _migrate_schema(self, conn: sqlite3.Connection) -> None:
        """幂等补齐存量数据库新增列，确保线上无损平滑升级。"""
        parcel_cols = {row["name"] for row in conn.execute("PRAGMA table_info(parcels)").fetchall()}
        if "waybill_tail" not in parcel_cols:
            conn.execute("ALTER TABLE parcels ADD COLUMN waybill_tail TEXT")
        if "note" not in parcel_cols:
            conn.execute("ALTER TABLE parcels ADD COLUMN note TEXT")
        if "source" not in parcel_cols:
            conn.execute("ALTER TABLE parcels ADD COLUMN source TEXT")
        if "created_at" not in parcel_cols:
            conn.execute("ALTER TABLE parcels ADD COLUMN created_at TEXT")
        if "ready_at" not in parcel_cols:
            conn.execute("ALTER TABLE parcels ADD COLUMN ready_at TEXT")

    def event_exists(self, conn: sqlite3.Connection, event_id: str) -> bool:
        """检查事件 ID 是否已存在（用于幂等去重）。"""
        row = conn.execute(
            "SELECT 1 FROM events WHERE event_id = ?", (event_id,)
        ).fetchone()
        return row is not None

    def insert_event(
        self,
        conn: sqlite3.Connection,
        event_id: str,
        device_id: str,
        event_type: str,
        ts: str,
        payload: dict[str, Any],
    ) -> None:
        """写入清洗后的事件记录。"""
        conn.execute(
            """
            INSERT OR IGNORE INTO events
                (event_id, device_id, type, ts, local_date, payload_json, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (
                event_id,
                device_id,
                event_type,
                ts,
                extract_local_date(ts),
                json.dumps(payload, ensure_ascii=False),
                now_iso(),
            ),
        )

    def write_audit(
        self, conn: sqlite3.Connection, actor: str, action: str, detail: str = ""
    ) -> None:
        """记录审计日志。"""
        conn.execute(
            "INSERT INTO audit_log (actor, action, detail, created_at) VALUES (?, ?, ?, ?)",
            (actor, action, detail, now_iso()),
        )
