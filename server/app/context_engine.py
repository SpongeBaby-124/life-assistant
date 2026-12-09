"""
活人感自主管家核心引擎（纯规则 0 Token）：
提供实时情境状态机、个人偏好与频控、近 14 天作息基线、周期节律/纪念日计算、
状态关怀雷达、P1 情境防打扰缓冲合并，以及自主便利贴（agent_followups）到期调度。
"""

from __future__ import annotations

import calendar as pycal
import json
import re
import sqlite3
from datetime import date, datetime, timedelta
from typing import Any

from app.config import TenantRules
from app.db import CST

_WEEKDAY_MAP = {
    "1": 0, "mon": 0, "monday": 0, "周一": 0,
    "2": 1, "tue": 1, "tuesday": 1, "周二": 1,
    "3": 2, "wed": 2, "wednesday": 2, "周三": 2,
    "4": 3, "thu": 3, "thursday": 3, "周四": 3,
    "5": 4, "fri": 4, "friday": 4, "周五": 4,
    "6": 5, "sat": 5, "saturday": 5, "周六": 5,
    "7": 6, "sun": 6, "sunday": 6, "周日": 6, "周天": 6,
}

_NON_MEETING_RE = re.compile(r"(休假|年假|请假|生日|纪念日|节假日|法定|调休|放假|出差)")


def parse_iso_cst(ts: str | None) -> datetime | None:
    """将 ISO-8601 字符串解析为东八区带时区 datetime，非法输入返回 None。"""
    if not ts:
        return None
    s = str(ts).strip()
    if not s:
        return None
    try:
        if len(s) == 10 and s[4] == "-" and s[7] == "-":
            return datetime.fromisoformat(f"{s}T00:00:00+08:00")
        if s.endswith("Z"):
            s = s[:-1] + "+00:00"
        dt = datetime.fromisoformat(s)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=CST)
        return dt.astimezone(CST)
    except ValueError:
        return None


def is_quiet_hour(now: datetime, quiet_hours: tuple[int, int]) -> bool:
    """判断当前小时是否处于夜间静默时段。"""
    start_h, end_h = quiet_hours
    h = now.hour
    if start_h > end_h:
        return h >= start_h or h < end_h
    return start_h <= h < end_h


# ---------- 个人偏好长期记忆 & 频控 ----------


def load_user_profile(conn: sqlite3.Connection) -> list[dict[str, Any]]:
    """读取当前租户的全部个人偏好记忆。"""
    rows = conn.execute(
        """
        SELECT key, category, value, source, updated_at
        FROM user_profile
        ORDER BY category ASC, key ASC
        """
    ).fetchall()
    return [dict(r) for r in rows]


def get_profile_map(conn: sqlite3.Connection) -> dict[str, str]:
    """返回 key -> value 映射。"""
    rows = conn.execute("SELECT key, value FROM user_profile").fetchall()
    return {str(r["key"]): str(r["value"]) for r in rows}


def get_muted_alert_types(conn: sqlite3.Connection) -> set[str]:
    """解析用户明确关闭/静音的提醒类型集合（如 offline、parcel_stale、care_sleep 等）。"""
    pmap = get_profile_map(conn)
    muted: set[str] = set()
    raw = pmap.get("muted_alert_types", "")
    if raw:
        for tok in re.split(r"[,，、;\s]+", raw.strip()):
            t = tok.strip().lower()
            if t:
                muted.add(t)
    for k, v in pmap.items():
        lk = k.lower()
        if lk.startswith("mute_") and str(v).strip().lower() in {"1", "true", "yes", "on", "是"}:
            muted.add(lk[len("mute_") :])
    return muted


def get_daily_nudge_budget(
    conn: sqlite3.Connection, rules: TenantRules, now: datetime
) -> dict[str, int]:
    """计算当日非 P0 主动消息配额（支持通过 user_profile.max_daily_nudges 动态覆盖）。"""
    pmap = get_profile_map(conn)
    limit = max(1, int(rules.max_daily_nudges))
    if "max_daily_nudges" in pmap:
        try:
            limit = max(1, min(20, int(pmap["max_daily_nudges"])))
        except ValueError:
            pass
    today = now.strftime("%Y-%m-%d")
    row = conn.execute(
        """
        SELECT COUNT(1) AS cnt
        FROM nudge_log
        WHERE local_date = ? AND priority != 'p0'
        """,
        (today,),
    ).fetchone()
    used = int(row["cnt"]) if row else 0
    return {"limit": limit, "used": used, "remaining": max(0, limit - used)}


def record_nudge(
    conn: sqlite3.Connection,
    now: datetime,
    kind: str,
    priority: str = "p1",
    summary: str = "",
) -> None:
    """记录一次主动触达日志，用于频控与关怀冷却统计。"""
    conn.execute(
        """
        INSERT INTO nudge_log (local_date, kind, priority, summary, created_at)
        VALUES (?, ?, ?, ?, ?)
        """,
        (
            now.strftime("%Y-%m-%d"),
            kind,
            priority,
            summary[:120],
            now.isoformat(timespec="seconds"),
        ),
    )


# ---------- 实时情境状态机 ----------


def infer_user_context(
    conn: sqlite3.Connection, rules: TenantRules, now: datetime
) -> dict[str, Any]:
    """
    纯规则实时情境状态机（0 Token）：
    结合日历会议、车载蓝牙、地理围栏/Wi-Fi、夜间静默与今日首次解锁，
    输出 sleeping / driving / meeting / arrived_home / left_office / idle。
    """
    today = now.strftime("%Y-%m-%d")
    quiet = is_quiet_hour(now, rules.quiet_hours)
    reasons: list[str] = []

    # 1) 当前所在地点（geo_state.inside = 1）
    place_row = conn.execute(
        """
        SELECT place_id, updated_at
        FROM geo_state
        WHERE inside = 1
        ORDER BY updated_at DESC
        LIMIT 1
        """
    ).fetchone()
    place = str(place_row["place_id"]) if place_row else "unknown"

    # 2) 最近 45 分钟围栏切换（刚到家 / 刚下班离开公司）
    recent_transition: str | None = None
    geo_cutoff = (now - timedelta(minutes=45)).isoformat(timespec="seconds")
    for r in conn.execute(
        """
        SELECT type, ts, payload_json
        FROM events
        WHERE type IN ('geo.enter', 'geo.leave') AND ts >= ?
        ORDER BY ts DESC
        LIMIT 10
        """,
        (geo_cutoff,),
    ).fetchall():
        try:
            p = json.loads(r["payload_json"] or "{}")
            # 优先读 place_id（兼容 geo.point 围栏事件把中文 label 写入 place、英文 id 写入 place_id）
            pl = str(p.get("place_id") or p.get("place") or "")
            if r["type"] == "geo.enter" and pl == "home":
                recent_transition = "arrived_home"
                reasons.append("45分钟内刚回到家")
                break
            if r["type"] == "geo.leave" and pl == "office":
                recent_transition = "left_office"
                reasons.append("45分钟内刚离开公司")
                break
        except ValueError:
            continue

    # 3) 车载蓝牙状态（最近 4 小时内最后一次 car 蓝牙事件）
    car_connected = False
    bt_cutoff = (now - timedelta(hours=4)).isoformat(timespec="seconds")
    for r in conn.execute(
        """
        SELECT ts, payload_json
        FROM events
        WHERE type = 'bt.device' AND ts >= ?
        ORDER BY ts DESC
        LIMIT 20
        """,
        (bt_cutoff,),
    ).fetchall():
        try:
            p = json.loads(r["payload_json"] or "{}")
            if p.get("label") == "car":
                st = str(p.get("state") or "")
                ev_dt = parse_iso_cst(r["ts"])
                if st == "connected":
                    car_connected = True
                    reasons.append("车载蓝牙已连接")
                elif st == "disconnected" and ev_dt and (now - ev_dt).total_seconds() <= 25 * 60:
                    if recent_transition is None:
                        recent_transition = "car_disconnected"
                        reasons.append("刚断开车载蓝牙停好车")
                break
        except ValueError:
            continue

    # 4) 当前是否正在开会（日历非全天且时长 5min~4h），或刚散会（35 分钟内结束）
    active_meeting: dict[str, Any] | None = None
    for ev in conn.execute(
        """
        SELECT title, start_ts, end_ts, location
        FROM calendar_events
        WHERE all_day = 0
        """
    ).fetchall():
        title = str(ev["title"] or "")
        if _NON_MEETING_RE.search(title):
            continue
        st = parse_iso_cst(ev["start_ts"])
        et = parse_iso_cst(ev["end_ts"])
        if not st or not et or et <= st:
            continue
        dur_min = (et - st).total_seconds() / 60.0
        if dur_min < 5 or dur_min > 240:
            continue
        if st <= now <= et:
            active_meeting = {
                "title": title,
                "start_ts": ev["start_ts"],
                "end_ts": ev["end_ts"],
                "location": ev["location"],
            }
            reasons.append(f"正在日程「{title}」中")
            break
        if 0 < (now - et).total_seconds() <= 35 * 60 and recent_transition is None:
            recent_transition = "meeting_ended"
            reasons.append(f"刚结束日程「{title}」")

    # 5) 睡眠/静默判定：处于夜间 quiet_hours 且今晨尚未首次解锁
    sleeping = False
    if quiet:
        awake_early = False
        if now.hour >= 4 and now.hour < 12:
            unlock_row = conn.execute(
                """
                SELECT ts FROM events
                WHERE type = 'device.first_unlock' AND local_date = ?
                ORDER BY ts DESC LIMIT 1
                """,
                (today,),
            ).fetchone()
            if unlock_row is not None:
                awake_early = True
        if not awake_early:
            sleeping = True
            reasons.append("处于夜间静默/睡眠时段")

    # 状态仲裁（优先级：sleeping > driving > meeting > recent_transition > idle）
    if sleeping:
        state = "sleeping"
    elif car_connected:
        state = "driving"
    elif active_meeting is not None:
        state = "meeting"
    elif recent_transition in {"arrived_home", "left_office"}:
        state = recent_transition
    else:
        state = "idle"

    return {
        "state": state,
        "busy": state in {"sleeping", "driving", "meeting"},
        "quiet_hour": quiet,
        "place": place,
        "car_connected": car_connected,
        "active_meeting": active_meeting,
        "recent_transition": recent_transition,
        "reasons": reasons,
    }


# ---------- 近 14 天个人作息与步数基线 ----------


def _minutes_since_18(dt: datetime) -> int:
    """将时间点映射到相对 18:00 的偏移分钟（用于正确平均跨午夜入睡时间）。"""
    total = dt.hour * 60 + dt.minute
    return total - 18 * 60 if total >= 18 * 60 else total + 6 * 60


def _format_minutes_since_18(offset_min: float) -> str:
    total = int(round(offset_min + 18 * 60)) % (24 * 60)
    return f"{total // 60:02d}:{total % 60:02d}"


def compute_routine_baseline(conn: sqlite3.Connection, now: datetime) -> dict[str, Any]:
    """统计近 14 天作息基线（平均入睡/起床/睡眠时长、连续熬夜天数）及步数情况。"""
    today_str = now.strftime("%Y-%m-%d")
    start_14d = (now - timedelta(days=14)).strftime("%Y-%m-%d")
    rows = conn.execute(
        """
        SELECT local_date, sleep_at, wake_at, duration_min
        FROM sleep_estimates
        WHERE local_date >= ?
        ORDER BY local_date DESC
        """,
        (start_14d,),
    ).fetchall()

    sleep_offsets: list[int] = []
    wake_mins: list[int] = []
    durations: list[int] = []
    by_date: dict[str, dict[str, Any]] = {}

    for r in rows:
        d = dict(r)
        by_date[str(r["local_date"])] = d
        sd = parse_iso_cst(r["sleep_at"])
        wd = parse_iso_cst(r["wake_at"])
        if sd:
            sleep_offsets.append(_minutes_since_18(sd))
        if wd:
            wake_mins.append(wd.hour * 60 + wd.minute)
        if r["duration_min"] is not None:
            durations.append(int(r["duration_min"]))

    # 计算从今天往前连续熬夜天数（入睡晚于 01:30 或 睡眠时长 < 330 分钟）
    consecutive_late_nights = 0
    for offset in range(7):
        d_str = (now - timedelta(days=offset)).strftime("%Y-%m-%d")
        rec = by_date.get(d_str)
        if not rec:
            if offset == 0:
                continue  # 今天可能还没首次解锁推算，继续看昨天
            break
        sd = parse_iso_cst(rec.get("sleep_at"))
        dur = rec.get("duration_min")
        is_late = False
        if sd and _minutes_since_18(sd) >= (25 * 60 + 30 - 18 * 60):  # >= 01:30
            is_late = True
        if dur is not None and int(dur) < 330:
            is_late = True
        if is_late:
            consecutive_late_nights += 1
        else:
            break

    last_sleep = by_date.get(today_str)

    # 今日最新步数 & 近 7 天日均步数（优先采信高置信小米手环步数，并过滤 >150,000 传感器跳变异常值）
    max_plausible_steps = 150_000
    start_7d = (now - timedelta(days=7)).strftime("%Y-%m-%d")
    step_rows = conn.execute(
        """
        SELECT local_date, device_id, payload_json
        FROM events
        WHERE type = 'health.steps' AND local_date >= ?
        ORDER BY ts ASC
        """,
        (start_7d,),
    ).fetchall()
    mi_band_steps_by_day: dict[str, int] = {}
    phone_steps_by_day: dict[str, int] = {}
    for r in step_rows:
        try:
            p = json.loads(r["payload_json"] or "{}")
            # 优先取安卓 StepsCollector 上报的当日累计 day_total，兼容手环 steps 与旧字段 today_steps
            val = p.get("day_total")
            if val is None:
                val = p.get("today_steps")
            if val is None:
                val = p.get("steps")
            if val is None:
                continue
            steps_int = int(val)
            if steps_int < 0 or steps_int > max_plausible_steps:
                continue
            ld = str(r["local_date"])
            is_band = (
                str(p.get("source") or "").strip().lower() == "mi_band"
                or str(r["device_id"] or "").strip().lower() == "mi-band"
            )
            bucket = mi_band_steps_by_day if is_band else phone_steps_by_day
            if steps_int > bucket.get(ld, -1):
                bucket[ld] = steps_int
        except (ValueError, TypeError):
            continue

    # 补充融合 mi_health_daily 的手环步数（以防未重复写进 events 表）
    try:
        mi_rows = conn.execute(
            "SELECT local_date, steps FROM mi_health_daily WHERE local_date >= ? AND steps IS NOT NULL",
            (start_7d,),
        ).fetchall()
        for mr in mi_rows:
            s_val = int(mr["steps"])
            if 0 < s_val <= max_plausible_steps:
                ld = str(mr["local_date"])
                if s_val > mi_band_steps_by_day.get(ld, -1):
                    mi_band_steps_by_day[ld] = s_val
    except sqlite3.OperationalError:
        pass

    all_step_days = set(mi_band_steps_by_day.keys()) | set(phone_steps_by_day.keys())
    max_steps_by_day: dict[str, int] = {}
    for ld in all_step_days:
        if ld in mi_band_steps_by_day and mi_band_steps_by_day[ld] > 0:
            max_steps_by_day[ld] = mi_band_steps_by_day[ld]
        elif ld in phone_steps_by_day:
            max_steps_by_day[ld] = phone_steps_by_day[ld]

    today_steps = max_steps_by_day.get(today_str)
    past_steps = [v for k, v in max_steps_by_day.items() if k != today_str and v > 0]

    avg_wake = None
    if wake_mins:
        m = int(round(sum(wake_mins) / len(wake_mins)))
        avg_wake = f"{(m // 60) % 24:02d}:{m % 60:02d}"

    return {
        "sample_days": len(rows),
        "avg_sleep_time": _format_minutes_since_18(sum(sleep_offsets) / len(sleep_offsets))
        if sleep_offsets
        else None,
        "avg_wake_time": avg_wake,
        "avg_sleep_duration_min": int(round(sum(durations) / len(durations))) if durations else None,
        "consecutive_late_nights": consecutive_late_nights,
        "last_night_duration_min": int(last_sleep["duration_min"])
        if last_sleep and last_sleep.get("duration_min") is not None
        else None,
        "today_steps": today_steps,
        "avg_daily_steps_7d": int(round(sum(past_steps) / len(past_steps))) if past_steps else None,
    }


# ---------- 积压待办识别 ----------


def find_stale_todos(
    conn: sqlite3.Connection, now: datetime, stale_days: int = 3
) -> list[dict[str, Any]]:
    """找出超过 stale_days 天未完成且未处于有效 snooze 的积压待办，供减负清理。"""
    rows = conn.execute(
        """
        SELECT id, title, due_at, priority, source, created_at, snooze_until
        FROM commitments
        WHERE status = 'open'
        ORDER BY created_at ASC
        """
    ).fetchall()
    stale: list[dict[str, Any]] = []
    for r in rows:
        snooze_dt = parse_iso_cst(r["snooze_until"])
        if snooze_dt and snooze_dt > now:
            continue
        created_dt = parse_iso_cst(r["created_at"])
        if not created_dt:
            continue
        age_days = int((now - created_dt).total_seconds() // 86400)
        if age_days < stale_days:
            continue
        due_dt = parse_iso_cst(r["due_at"])
        overdue = bool(due_dt and due_dt < now)
        stale.append(
            {
                "id": r["id"],
                "title": r["title"],
                "due_at": r["due_at"],
                "priority": r["priority"],
                "age_days": age_days,
                "overdue": overdue,
            }
        )
    return stale


# ---------- 状态关怀雷达 ----------


def evaluate_care_signals(
    conn: sqlite3.Connection,
    rules: TenantRules,
    now: datetime,
    ctx: dict[str, Any],
    baseline: dict[str, Any],
) -> list[dict[str, Any]]:
    """
    轻量状态关怀雷达（纯规则计算，低频克制，不费 Token）：
    1) 连续 >=2 晚熬夜（>=01:30）或昨晚睡眠 <5h → 熬夜关怀（72h 冷却，7 天内最多 2 次）
    2) 午后/傍晚在家或周末步数偏低（0 < steps < 1200）→ 久坐出门散步关怀（96h 冷却）
    """
    if not rules.care_radar_enabled:
        return []

    muted = get_muted_alert_types(conn)
    signals: list[dict[str, Any]] = []

    def _recent_care_count(kind: str, hours: int) -> int:
        cutoff = (now - timedelta(hours=hours)).isoformat(timespec="seconds")
        row = conn.execute(
            "SELECT COUNT(1) AS cnt FROM nudge_log WHERE kind = ? AND created_at >= ?",
            (kind, cutoff),
        ).fetchone()
        return int(row["cnt"]) if row else 0

    # 1) 熬夜 / 缺觉关怀
    consec = int(baseline.get("consecutive_late_nights") or 0)
    last_dur = baseline.get("last_night_duration_min")
    if (
        "care_sleep" not in muted
        and "care" not in muted
        and (consec >= 2 or (last_dur is not None and int(last_dur) < 300))
        and _recent_care_count("care_sleep", 72) == 0
        and _recent_care_count("care_sleep", 168) < 2
    ):
        reason = (
            f"已连续 {consec} 晚睡得偏晚"
            if consec >= 2
            else f"昨晚睡眠仅约 {round(int(last_dur) / 60, 1)} 小时"
        )
        in_evening_window = (now.hour == 22 and 25 <= now.minute <= 55) or (
            now.hour == 21 and now.minute >= 45
        )
        signals.append(
            {
                "kind": "care_sleep",
                "reason": reason,
                "suggested_trigger_at": now.replace(hour=22, minute=40, second=0, microsecond=0).isoformat(
                    timespec="seconds"
                ),
                "rule_alert_ready": in_evening_window,
                "message": f"🌙 {reason}，今晚早点放下手机好好睡一觉呀。",
            }
        )

    # 2) 周末/在家低步数久坐关怀
    today_steps = baseline.get("today_steps")
    is_weekend = now.weekday() >= 5
    in_afternoon = 15 <= now.hour < 19
    if (
        "care_sedentary" not in muted
        and "care" not in muted
        and in_afternoon
        and (ctx.get("place") == "home" or is_weekend)
        and today_steps is not None
        and 0 < int(today_steps) < 1200
        and _recent_care_count("care_sedentary", 96) == 0
    ):
        ready_cnt_row = conn.execute(
            "SELECT COUNT(1) AS cnt FROM parcels WHERE status = 'ready'"
        ).fetchone()
        ready_parcels = int(ready_cnt_row["cnt"]) if ready_cnt_row else 0
        parcel_hint = f"顺便把楼下 {ready_parcels} 个快递拿了" if ready_parcels > 0 else "下楼透透气溜达一圈"
        signals.append(
            {
                "kind": "care_sedentary",
                "reason": f"今天已过半，当前步数仅 {today_steps} 步",
                "today_steps": int(today_steps),
                "has_ready_parcels": ready_parcels > 0,
                "rule_alert_ready": False,  # 交由思考脉搏结合天气更自然地顺口提，不硬弹规则告警
                "message": f"🚶 今天步数才 {today_steps} 步，有空的话可以{parcel_hint}～",
            }
        )

    return signals


# ---------- 周期节律 & 重要纪念日引擎 ----------


def _parse_remind_days(expr: str | None) -> list[int]:
    out: list[int] = []
    for tok in re.split(r"[,，\s]+", str(expr or "0").strip()):
        if not tok:
            continue
        try:
            v = int(tok)
            if 0 <= v <= 60:
                out.append(v)
        except ValueError:
            continue
    return sorted(set(out), reverse=True) or [0]


def compute_next_occurrence(rule: dict[str, Any], ref_date: date) -> date | None:
    """计算周期规则或生日纪念日在 ref_date 当天或之后的最近一次发生日期。"""
    stype = str(rule.get("schedule_type") or "").strip().lower()
    expr = str(rule.get("schedule_expr") or "").strip()
    if not expr:
        return None

    if stype == "monthly":
        try:
            day = max(1, min(31, int(expr)))
        except ValueError:
            return None
        last_dom = pycal.monthrange(ref_date.year, ref_date.month)[1]
        cand = date(ref_date.year, ref_date.month, min(day, last_dom))
        if cand >= ref_date:
            return cand
        ny = ref_date.year + (1 if ref_date.month == 12 else 0)
        nm = 1 if ref_date.month == 12 else ref_date.month + 1
        last_dom2 = pycal.monthrange(ny, nm)[1]
        return date(ny, nm, min(day, last_dom2))

    if stype == "weekly":
        wd = _WEEKDAY_MAP.get(expr.lower())
        if wd is None:
            return None
        delta = (wd - ref_date.weekday()) % 7
        return ref_date + timedelta(days=delta)

    if stype == "yearly":
        m = re.match(r"^(\d{1,2})[-/](\d{1,2})$", expr)
        if not m:
            return None
        month, day = int(m.group(1)), int(m.group(2))
        if not (1 <= month <= 12 and 1 <= day <= 31):
            return None
        for year in (ref_date.year, ref_date.year + 1):
            last_dom = pycal.monthrange(year, month)[1]
            cand = date(year, month, min(day, last_dom))
            if cand >= ref_date:
                return cand
        return None

    if stype == "interval_days":
        try:
            step = int(expr)
            if step <= 0:
                return None
        except ValueError:
            return None
        anchor_str = rule.get("last_anchor_date") or str(rule.get("created_at") or "")[:10]
        try:
            anchor = date.fromisoformat(str(anchor_str)[:10])
        except ValueError:
            anchor = ref_date
        if anchor >= ref_date:
            return anchor
        diff = (ref_date - anchor).days
        steps = (diff + step - 1) // step
        return anchor + timedelta(days=steps * step)

    return None


def list_upcoming_recurring(
    conn: sqlite3.Connection, now: datetime, horizon_days: int = 14
) -> list[dict[str, Any]]:
    """列出未来 horizon_days 天内即将到来的周期循环事项与生日/纪念日。"""
    today = now.date()
    rows = conn.execute(
        """
        SELECT id, title, kind, schedule_type, schedule_expr, remind_days_before,
               remind_time, last_anchor_date, note, created_at
        FROM recurring_rules
        WHERE status = 'active'
        ORDER BY id ASC
        """
    ).fetchall()
    upcoming: list[dict[str, Any]] = []
    for r in rows:
        d = dict(r)
        nxt = compute_next_occurrence(d, today)
        if not nxt:
            continue
        days_until = (nxt - today).days
        if 0 <= days_until <= horizon_days:
            upcoming.append(
                {
                    "id": d["id"],
                    "title": d["title"],
                    "kind": d["kind"],
                    "next_date": nxt.isoformat(),
                    "days_until": days_until,
                    "remind_days_before": _parse_remind_days(d["remind_days_before"]),
                    "remind_time": d["remind_time"],
                    "note": d["note"],
                }
            )
    upcoming.sort(key=lambda x: (x["days_until"], x["id"]))
    return upcoming


def evaluate_recurring_alerts(
    conn: sqlite3.Connection, now: datetime
) -> list[tuple[str, str, str, bool]]:
    """
    评估今日已到触发时间的周期节律与纪念日提醒。
    返回列表元素：(alert_key, category, message, is_p0)。
    """
    today = now.date()
    rows = conn.execute(
        """
        SELECT id, title, kind, schedule_type, schedule_expr, remind_days_before,
               remind_time, last_anchor_date, note, created_at
        FROM recurring_rules
        WHERE status = 'active'
        """
    ).fetchall()

    alerts: list[tuple[str, str, str, bool]] = []
    for r in rows:
        d = dict(r)
        nxt = compute_next_occurrence(d, today)
        if not nxt:
            continue
        days_until = (nxt - today).days
        remind_days = _parse_remind_days(d["remind_days_before"])
        if days_until not in remind_days:
            continue

        # 检查是否已到 remind_time（默认 09:30）
        rt = str(d.get("remind_time") or "09:30")
        try:
            rh, rm = [int(x) for x in rt.split(":")[:2]]
        except ValueError:
            rh, rm = 9, 30
        if (now.hour, now.minute) < (rh, rm):
            continue

        kind = str(d["kind"])
        icon = "🎂" if kind == "birthday" else ("💝" if kind == "anniversary" else "🔁")
        when_label = (
            "就是今天"
            if days_until == 0
            else ("就在明天" if days_until == 1 else f"还有 {days_until} 天（{nxt.strftime('%m-%d')}）")
        )
        note_part = f"（{d['note']}）" if d.get("note") else ""
        msg = f"{icon} 周期/纪念日提醒：「{d['title']}」{when_label}{note_part}。"
        key = f"rec:{d['id']}:{nxt.isoformat()}:d{days_until}"
        alerts.append((key, "recurring", msg, False))

    return alerts


# ---------- 情境防打扰缓冲队列（deferred_alerts） ----------


def enqueue_deferred_alert(
    conn: sqlite3.Connection,
    alert_key: str,
    category: str,
    message: str,
    now: datetime,
    ttl_hours: int = 8,
    release_hint: str = "idle",
) -> bool:
    """将忙碌时段暂缓的 P1 提醒写入缓冲队列（按 alert_key 幂等去重）。"""
    expires = (now + timedelta(hours=ttl_hours)).isoformat(timespec="seconds")
    cur = conn.execute(
        """
        INSERT OR IGNORE INTO deferred_alerts
            (alert_key, category, message, created_at, expires_at, release_hint, status)
        VALUES (?, ?, ?, ?, ?, ?, 'queued')
        """,
        (alert_key, category, message, now.isoformat(timespec="seconds"), expires, release_hint),
    )
    return cur.rowcount > 0


def expire_old_deferred_alerts(conn: sqlite3.Connection, now: datetime) -> int:
    """清理过期的暂存 P1 提醒。"""
    cur = conn.execute(
        """
        UPDATE deferred_alerts
        SET status = 'expired'
        WHERE status = 'queued' AND expires_at < ?
        """,
        (now.isoformat(timespec="seconds"),),
    )
    return cur.rowcount


def count_releasable_deferred(
    conn: sqlite3.Connection, rules: TenantRules, now: datetime, ctx: dict[str, Any]
) -> int:
    """统计当前可立刻释放的缓冲 P1 条数（供 30 秒投递器快速探测）。"""
    if ctx.get("busy"):
        return 0
    budget = get_daily_nudge_budget(conn, rules, now)
    if budget["remaining"] <= 0:
        return 0
    row = conn.execute(
        """
        SELECT COUNT(1) AS cnt
        FROM deferred_alerts
        WHERE status = 'queued' AND expires_at >= ?
        """,
        (now.isoformat(timespec="seconds"),),
    ).fetchone()
    return int(row["cnt"]) if row else 0


def format_bundled_p1_messages(messages: list[str], ctx: dict[str, Any]) -> str:
    """把多条顺路/解封 P1 提醒揉成一条清爽自然的短消息；单条时保持简洁。"""
    cleaned = [m.strip() for m in messages if m and m.strip()]
    if not cleaned:
        return ""
    if len(cleaned) == 1:
        return cleaned[0]
    trans = ctx.get("recent_transition")
    if trans == "arrived_home":
        header = "🏠 刚到家，顺手把这几件事一并提醒你："
    elif trans == "left_office":
        header = "🌆 下班啦，顺路看下这几件事："
    elif trans == "meeting_ended":
        header = "📌 忙完啦，把刚才暂存的几条提醒合在一起发你："
    elif trans == "car_disconnected":
        header = "🚗 停好车啦，刚才开车没打扰你，顺便看下："
    else:
        header = "📌 顺便提醒你几件事："
    return header + "\n" + "\n".join(f"{i}. {m}" for i, m in enumerate(cleaned, 1))


def flush_deferred_alerts(
    conn: sqlite3.Connection,
    rules: TenantRules,
    now: datetime,
    ctx: dict[str, Any],
    extra_p1_messages: list[str] | None = None,
    nudge_kind: str | None = None,
) -> str:
    """
    若当前非忙碌且未超出每日非 P0 上限，将缓冲队列中未过期的 P1 与 extra_p1_messages
    合并成 1 条输出并记入 nudge_log；若忙碌则静默返回空串。
    """
    expire_old_deferred_alerts(conn, now)
    if ctx.get("busy"):
        return ""
    now_str = now.isoformat(timespec="seconds")
    rows = conn.execute(
        """
        SELECT id, alert_key, message
        FROM deferred_alerts
        WHERE status = 'queued' AND expires_at >= ?
        ORDER BY created_at ASC
        """,
        (now_str,),
    ).fetchall()

    all_msgs = [str(r["message"]) for r in rows] + list(extra_p1_messages or [])
    if not all_msgs:
        return ""

    budget = get_daily_nudge_budget(conn, rules, now)
    if budget["remaining"] <= 0:
        return ""

    if rows:
        ids = [int(r["id"]) for r in rows]
        placeholders = ",".join("?" for _ in ids)
        conn.execute(
            f"UPDATE deferred_alerts SET status = 'sent', sent_at = ? WHERE id IN ({placeholders})",
            [now_str, *ids],
        )

    bundled = format_bundled_p1_messages(all_msgs, ctx)
    final_kind = nudge_kind or ("deferred_bundle" if rows else "rule_p1")
    record_nudge(
        conn,
        now,
        kind=final_kind,
        priority="p1",
        summary=bundled[:100],
    )
    return bundled


# ---------- 自主便利贴（agent_followups）精准调度 ----------

_SLEEP_CARE_KEYWORDS = ("早睡", "熬夜", "放下手机", "睡个好觉", "早点睡", "睡觉")


def _is_sleep_care_followup(
    related_type: str | None,
    dedupe_key: str | None,
    message: str | None,
) -> bool:
    """判断便利贴是否属于熬夜/早睡关怀类，用于与规则层 care_sleep 去重防撞车。"""
    if str(related_type or "").lower() != "care":
        return False
    dk = str(dedupe_key or "").lower()
    if dk.startswith("care_sleep"):
        return True
    msg = str(message or "")
    return any(kw in msg for kw in _SLEEP_CARE_KEYWORDS)


def _has_sent_care_sleep_today(conn: sqlite3.Connection, now: datetime) -> bool:
    """检查当日是否已发送过规则层熬夜关怀提醒（care_sleep）。"""
    today = now.strftime("%Y-%m-%d")
    row = conn.execute(
        "SELECT 1 FROM nudge_log WHERE local_date = ? AND kind = 'care_sleep' LIMIT 1",
        (today,),
    ).fetchone()
    return row is not None


def expire_stale_followups(
    conn: sqlite3.Connection,
    now: datetime,
    max_overdue_hours: int = 12,
    care_max_overdue_hours: int = 2,
) -> int:
    """
    将超期过久的非 P0 便利贴自动静默失效，避免发隔夜冷饭：
    - 时效性关怀类（related_type='care'）超 2 小时即失效，杜绝昨晚熬夜提醒次日早上才弹出；
    - 其余非 P0 便利贴默认超 12 小时失效。
    """
    now_str = now.isoformat(timespec="seconds")
    cutoff = (now - timedelta(hours=max_overdue_hours)).isoformat(timespec="seconds")
    care_cutoff = (now - timedelta(hours=care_max_overdue_hours)).isoformat(timespec="seconds")
    cur = conn.execute(
        """
        UPDATE agent_followups
        SET status = 'suppressed', updated_at = ?
        WHERE status = 'pending'
          AND priority != 'p0'
          AND (
              trigger_at < ?
              OR (LOWER(COALESCE(related_type, '')) = 'care' AND trigger_at < ?)
          )
        """,
        (now_str, cutoff, care_cutoff),
    )
    return cur.rowcount


def has_due_followups(
    conn: sqlite3.Connection,
    rules: TenantRules,
    now: datetime,
    mode: str,
    ctx: dict[str, Any] | None = None,
) -> bool:
    """只读快速探测：是否存在当前已到点且符合情境/频控条件的待触发便利贴。"""
    context = ctx if ctx is not None else infer_user_context(conn, rules, now)
    now_str = now.isoformat(timespec="seconds")
    overdue_cutoff = (now - timedelta(hours=12)).isoformat(timespec="seconds")
    care_overdue_cutoff = (now - timedelta(hours=2)).isoformat(timespec="seconds")

    rows = conn.execute(
        """
        SELECT priority, trigger_at, related_type, dedupe_key, message
        FROM agent_followups
        WHERE status = 'pending' AND mode = ? AND trigger_at <= ?
        ORDER BY trigger_at ASC
        LIMIT 20
        """,
        (mode, now_str),
    ).fetchall()
    if not rows:
        return False

    budget = get_daily_nudge_budget(conn, rules, now)
    sent_care_sleep_today: bool | None = None
    for r in rows:
        prio = str(r["priority"] or "p1").lower()
        if prio == "p0":
            return True
        rel_type = str(r["related_type"] or "").lower()
        cutoff = care_overdue_cutoff if rel_type == "care" else overdue_cutoff
        # 非 P0 需未过期、非忙碌、且今日未超频控上限
        if str(r["trigger_at"]) < cutoff:
            continue
        if _is_sleep_care_followup(r["related_type"], r["dedupe_key"], r["message"]):
            if sent_care_sleep_today is None:
                sent_care_sleep_today = _has_sent_care_sleep_today(conn, now)
            if sent_care_sleep_today:
                continue
        if not context.get("busy") and budget["remaining"] > 0:
            return True
    return False


def claim_due_followups(
    conn: sqlite3.Connection,
    rules: TenantRules,
    now: datetime,
    mode: str,
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    """
    原子领取所有当前到期且满足情境/频控条件的自主便利贴：
    - direct 模式置为 'sent'
    - think 模式置为 'dispatched'
    返回 (claimed_items, user_context)。
    """
    expire_stale_followups(conn, now)
    ctx = infer_user_context(conn, rules, now)
    budget = get_daily_nudge_budget(conn, rules, now)
    remaining_p1 = budget["remaining"]
    now_str = now.isoformat(timespec="seconds")
    sent_care_sleep_today = _has_sent_care_sleep_today(conn, now)

    rows = conn.execute(
        """
        SELECT id, mode, priority, trigger_at, message, reason, related_type, related_id, dedupe_key, created_at
        FROM agent_followups
        WHERE status = 'pending' AND mode = ? AND trigger_at <= ?
        ORDER BY CASE WHEN priority = 'p0' THEN 0 ELSE 1 END, trigger_at ASC
        LIMIT 10
        """,
        (mode, now_str),
    ).fetchall()

    claimed: list[dict[str, Any]] = []
    next_status = "sent" if mode == "direct" else "dispatched"
    p1_counted = False

    for r in rows:
        prio = str(r["priority"] or "p1").lower()
        if prio != "p0":
            # 若当日规则层已发过熬夜关怀，同类熬夜便利贴自动静默去重，避免重复轰炸
            if sent_care_sleep_today and _is_sleep_care_followup(
                r["related_type"], r["dedupe_key"], r["message"]
            ):
                conn.execute(
                    """
                    UPDATE agent_followups
                    SET status = 'suppressed', updated_at = ?
                    WHERE id = ? AND status = 'pending'
                    """,
                    (now_str, r["id"]),
                )
                continue
            if ctx.get("busy"):
                continue  # 忙碌时保持 pending，等散会/下车/睡醒再自动投递
            if remaining_p1 <= 0:
                continue  # 达到今日非 P0 上限，暂不发出

        conn.execute(
            """
            UPDATE agent_followups
            SET status = ?, dispatched_at = ?, updated_at = ?
            WHERE id = ? AND status = 'pending'
            """,
            (next_status, now_str, now_str, r["id"]),
        )
        item = dict(r)
        claimed.append(item)

        if prio == "p0":
            record_nudge(conn, now, kind=f"followup_{mode}", priority="p0", summary=item["message"][:80])
        elif not p1_counted:
            # 同一时刻触发的多条非 P0 direct 便利贴会合并为 1 条消息，只扣 1 次日配额
            record_nudge(conn, now, kind=f"followup_{mode}", priority="p1", summary=item["message"][:80])
            remaining_p1 = max(0, remaining_p1 - 1)
            if mode == "direct":
                p1_counted = True

    return claimed, ctx
