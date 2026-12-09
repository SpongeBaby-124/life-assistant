"""活人感自主管家服务端全场景单元测试（记忆、周期、情境防打扰、便利贴、30秒投递器与关怀雷达）。"""

from __future__ import annotations

import json
from argparse import Namespace
from datetime import datetime, timedelta
from pathlib import Path

import yaml

from app.config import ConfigManager
from app.context_engine import (
    compute_next_occurrence,
    compute_routine_baseline,
    infer_user_context,
)
from app.db import CST, TenantDB
from app.dispatcher import FollowupDispatcher, trigger_hermes_job_by_name
from cli import la_cli


def _setup_tenant_env(tmp_path: Path, max_daily_nudges: int = 4) -> Path:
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
        yaml.safe_dump(
            {
                "version": 4,
                "heartbeat_min": 30,
                "quiet_hours": [23, 7],
                "location_hint": "南京鼓楼",
                "max_daily_nudges": max_daily_nudges,
                "care_radar_enabled": True,
                "wifi_map": {"HomeWiFi": "home", "OfficeWiFi": "office"},
                "bt_map": {"MyCarBT": "car"},
                "car_bt_names": ["MyCarBT"],
            },
            allow_unicode=True,
        ),
        encoding="utf-8",
    )
    return tmp_path


def test_user_profile_and_muted_alert_filtering(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path)
    now = datetime(2026, 12, 1, 14, 0, 0, tzinfo=CST)
    now_iso_str = now.isoformat(timespec="seconds")

    # 1. 写入与查询长期偏好记忆
    la_cli.cmd_profile_set(
        Namespace(
            tenant="a", data_root=str(root), key="station_close_time",
            value="21:00", category="habit", source="qq",
        )
    )
    la_cli.cmd_profile_set(
        Namespace(
            tenant="a", data_root=str(root), key="muted_alert_types",
            value="parcel_stale,care_sleep", category="rule", source="qq",
        )
    )
    capsys.readouterr()

    la_cli.cmd_profile_list(Namespace(tenant="a", data_root=str(root), category=None))
    prof_data = json.loads(capsys.readouterr().out)
    keys = {item["key"] for item in prof_data["items"]}
    assert {"station_close_time", "muted_alert_types"}.issubset(keys)

    # 2. 写入滞留快递（已被用户静音）与 2 小时内高铁（P0 不被静音影响）
    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        conn.execute(
            """
            INSERT INTO parcels (dedupe_key, carrier, station, pickup_code, status, updated_at)
            VALUES ('p-stale', '圆通', '南门驿站', '12-3-456', 'ready', ?)
            """,
            ((now - timedelta(hours=30)).isoformat(timespec="seconds"),),
        )
        conn.execute(
            """
            INSERT INTO trips (dedupe_key, mode, no, depart_at, origin, destination, status, updated_at)
            VALUES ('t-p0', 'train', 'G202', ?, '南京南', '北京南', 'scheduled', ?)
            """,
            ((now + timedelta(hours=2)).isoformat(timespec="seconds"), now_iso_str),
        )

    la_cli.cmd_check_alerts(Namespace(tenant="a", data_root=str(root), now=now_iso_str))
    out = capsys.readouterr().out
    assert "G202" in out
    assert "快递滞留提醒" not in out

    # 3. 删除记忆并确认生效
    la_cli.cmd_profile_delete(Namespace(tenant="a", data_root=str(root), key="station_close_time"))
    res = json.loads(capsys.readouterr().out)
    assert res["ok"] is True


def test_recurring_rules_monthly_weekly_yearly_interval(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path)

    # 验证 31 号在 2 月自动夹紧为 2 月 28 日，及 12 月底跨年提前看到明年 1 月初生日
    from datetime import date

    assert compute_next_occurrence(
        {"schedule_type": "monthly", "schedule_expr": "31"}, date(2026, 2, 10)
    ) == date(2026, 2, 28)
    assert compute_next_occurrence(
        {"schedule_type": "yearly", "schedule_expr": "01-03"}, date(2026, 12, 27)
    ) == date(2027, 1, 3)
    assert compute_next_occurrence(
        {"schedule_type": "interval_days", "schedule_expr": "90", "last_anchor_date": "2026-09-02"},
        date(2026, 12, 1),
    ) == date(2026, 12, 1)

    # 写入周期还房贷（每月 1 号）与跨年妈妈生日（01-03，提前 7/3/0 天）
    la_cli.cmd_recurring_add(
        Namespace(
            tenant="a", data_root=str(root), title="还房贷", kind="recurring",
            schedule_type="monthly", expr="1", remind_days="1,0", time="09:30",
            anchor=None, note="保证招行卡余额充足",
        )
    )
    la_cli.cmd_recurring_add(
        Namespace(
            tenant="a", data_root=str(root), title="妈妈生日", kind="birthday",
            schedule_type="yearly", expr="01-03", remind_days="7,3,0", time="09:00",
            anchor=None, note="提前准备礼物",
        )
    )
    capsys.readouterr()

    # 09:00 之前还房贷不应提前弹出
    la_cli.cmd_check_alerts(
        Namespace(tenant="a", data_root=str(root), now="2026-12-01T08:30:00+08:00")
    )
    assert "还房贷" not in capsys.readouterr().out

    # 09:35 到点应触发还房贷提醒
    la_cli.cmd_check_alerts(
        Namespace(tenant="a", data_root=str(root), now="2026-12-01T09:35:00+08:00")
    )
    out = capsys.readouterr().out
    assert "还房贷" in out
    assert "就是今天" in out

    # 12 月 27 日 09:10（距离 01-03 恰好 7 天）应触发妈妈生日提前 7 天提醒
    la_cli.cmd_check_alerts(
        Namespace(tenant="a", data_root=str(root), now="2026-12-27T09:10:00+08:00")
    )
    out_bday = capsys.readouterr().out
    assert "妈妈生日" in out_bday
    assert "还有 7 天" in out_bday


def test_context_state_machine_and_deferred_bundling(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path)
    db_a = TenantDB(root / "tenant-a" / "events.db")
    t_meeting = datetime(2026, 12, 1, 14, 30, 0, tzinfo=CST)
    t_after = datetime(2026, 12, 1, 15, 10, 0, tzinfo=CST)

    with db_a.connect() as conn:
        # 14:00~15:00 正在开会
        conn.execute(
            """
            INSERT INTO calendar_events (instance_id, device_id, title, start_ts, end_ts, all_day, location, calendar_name, updated_at)
            VALUES ('cal-1', 'phone-a', '季度产品评审会', '2026-12-01T14:00:00+08:00', '2026-12-01T15:00:00+08:00', 0, '3楼会议室', '工作', ?)
            """,
            (t_meeting.isoformat(timespec="seconds"),),
        )
        # 一条 P0（20 分钟后抢票）+ 两条 P1（酒店免费取消 + 快递滞留）
        conn.execute(
            """
            INSERT INTO life_events (dedupe_key, category, title, venue, start_at, remind_before_min, status, updated_at)
            VALUES ('rush1', 'rush_buy', '音乐节开票', '大麦', '2026-12-01T14:50:00+08:00', 15, 'upcoming', ?)
            """,
            (t_meeting.isoformat(timespec="seconds"),),
        )
        conn.execute(
            """
            INSERT INTO life_events (dedupe_key, category, title, venue, start_at, remind_before_min, status, updated_at)
            VALUES ('hc1', 'hotel_cancel', '亚朵酒店', '携程', '2026-12-01T20:30:00+08:00', 360, 'upcoming', ?)
            """,
            (t_meeting.isoformat(timespec="seconds"),),
        )
        conn.execute(
            """
            INSERT INTO parcels (dedupe_key, carrier, station, pickup_code, status, updated_at)
            VALUES ('p-buf', '顺丰', '西门丰巢', '88-9-101', 'ready', ?)
            """,
            ((t_meeting - timedelta(hours=30)).isoformat(timespec="seconds"),),
        )

    # 14:30 开会中执行巡检：P0 抢票穿透直推，2 条 P1 静默进入 deferred_alerts 绝不打断
    la_cli.cmd_check_alerts(
        Namespace(tenant="a", data_root=str(root), now=t_meeting.isoformat(timespec="seconds"))
    )
    out_busy = capsys.readouterr().out
    assert "音乐节开票" in out_busy
    assert "亚朵酒店" not in out_busy
    assert "88-9-101" not in out_busy

    with db_a.connect() as conn:
        queued = conn.execute("SELECT COUNT(1) AS cnt FROM deferred_alerts WHERE status = 'queued'").fetchone()["cnt"]
        assert queued == 2

    # 15:10 刚散会，精准直发器释放缓冲：2 条 P1 合并成 1 条清爽消息，且只扣 1 次日配额
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now=t_after.isoformat(timespec="seconds"))
    )
    out_after = capsys.readouterr().out
    assert "忙完啦" in out_after
    assert "亚朵酒店" in out_after
    assert "88-9-101" in out_after

    # 再次释放应完全静默（0 字节）
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now=t_after.isoformat(timespec="seconds"))
    )
    assert capsys.readouterr().out == ""

    with db_a.connect() as conn:
        p1_nudges = conn.execute("SELECT COUNT(1) AS cnt FROM nudge_log WHERE priority != 'p0'").fetchone()["cnt"]
        assert p1_nudges == 1


def test_agent_followups_direct_think_dedupe_and_cancel(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path)
    db_a = TenantDB(root / "tenant-a" / "events.db")

    # 1. 添加带 dedupe_key 的 direct 便利贴并测试幂等更新
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T15:35:00+08:00",
            message="快递员快来了，东西装好了吗？", mode="direct", priority="p1",
            reason="顺丰上门取退货件", related_type="parcel", related_id="p1", dedupe_key="sf_pickup:1",
        )
    )
    first_add = json.loads(capsys.readouterr().out)
    assert first_add["ok"] is True and first_add["updated"] is False

    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T15:38:00+08:00",
            message="顺丰快上门啦，退货包裹放门口没？", mode="direct", priority="p1",
            reason="更新提醒时间", related_type="parcel", related_id="p1", dedupe_key="sf_pickup:1",
        )
    )
    second_add = json.loads(capsys.readouterr().out)
    assert second_add["ok"] is True and second_add["updated"] is True
    assert second_add["id"] == first_add["id"]

    # 2. 添加一条 think 便利贴 + 一条待取消的便利贴 + 一条过期超 12h 的旧便利贴
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T20:00:00+08:00",
            message="检查周五交报告待办是否开工，未动则温和关心进度", mode="think", priority="p1",
            reason="重要待办中途跟进", related_type="todo", related_id="1", dedupe_key="todo_mid:1",
        )
    )
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T18:00:00+08:00",
            message="会被取消的测试提醒", mode="direct", priority="p1",
            reason="测试取消", related_type=None, related_id=None, dedupe_key=None,
        )
    )
    capsys.readouterr()
    # 用 list 拿到刚插入的那条 ID 并取消
    la_cli.cmd_followup_list(Namespace(tenant="a", data_root=str(root), status="pending"))
    listed = json.loads(capsys.readouterr().out)["items"]
    cancel_target = next(x["id"] for x in listed if x["message"] == "会被取消的测试提醒")
    la_cli.cmd_followup_cancel(Namespace(tenant="a", data_root=str(root), id=cancel_target))
    assert json.loads(capsys.readouterr().out)["ok"] is True

    # 3. 15:37 尚未到点，dispatch direct 应完全静默
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now="2026-12-01T15:37:00+08:00")
    )
    assert capsys.readouterr().out == ""

    # 4. 15:38 开车中（车载蓝牙连接）应暂缓 p1 direct；断开后 15:40 精准送达
    with db_a.connect() as conn:
        db_a.insert_event(
            conn, "bt-car-on", "phone-a", "bt.device",
            "2026-12-01T15:20:00+08:00", {"state": "connected", "label": "car"},
        )
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now="2026-12-01T15:38:00+08:00")
    )
    assert capsys.readouterr().out == ""

    with db_a.connect() as conn:
        db_a.insert_event(
            conn, "bt-car-off", "phone-a", "bt.device",
            "2026-12-01T15:39:00+08:00", {"state": "disconnected", "label": "car"},
        )
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now="2026-12-01T15:40:00+08:00")
    )
    assert "顺丰快上门啦" in capsys.readouterr().out

    # 5. 20:00 到点触发 think 模式：应输出 JSON 上下文，第二次触发应返回 IDLE
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="think", now="2026-12-01T20:00:00+08:00")
    )
    think_payload = json.loads(capsys.readouterr().out)
    assert len(think_payload["due_think_followups"]) == 1
    assert "周五交报告" in think_payload["due_think_followups"][0]["message"]

    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="think", now="2026-12-01T20:01:00+08:00")
    )
    assert capsys.readouterr().out.strip() == "IDLE"


def test_dispatcher_30s_engine_cooldown_and_paused_guard(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path)
    cfg = ConfigManager(data_root=root)
    dbs: dict[str, TenantDB] = {}

    def get_db(t: str) -> TenantDB:
        if t not in dbs:
            dbs[t] = TenantDB(cfg.tenant_db_path(t))
        return dbs[t]

    # 初始化租户 A 数据库并放入 1 条到期 direct + 1 条到期 think
    get_db("a")
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T16:00:00+08:00",
            message="直发测试", mode="direct", priority="p1", reason="",
            related_type=None, related_id=None, dedupe_key=None,
        )
    )
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T16:00:00+08:00",
            message="思考测试", mode="think", priority="p1", reason="",
            related_type=None, related_id=None, dedupe_key=None,
        )
    )
    capsys.readouterr()

    triggered_jobs: list[str] = []
    dispatcher = FollowupDispatcher(
        cfg=cfg,
        get_db=get_db,
        trigger_fn=lambda name: (triggered_jobs.append(name), True)[1],
        interval_sec=30,
        cooldown_sec=45,
    )

    # 15:59 未到点：0 触发
    res0 = dispatcher.scan_once(now=datetime(2026, 12, 1, 15, 59, 0, tzinfo=CST), monotonic_now=100.0)
    assert res0 == []

    # 16:00 到点：精准触发 direct 与 think 两个任务
    res1 = dispatcher.scan_once(now=datetime(2026, 12, 1, 16, 0, 10, tzinfo=CST), monotonic_now=130.0)
    assert len(res1) == 2
    assert set(triggered_jobs) == {"生活助手-精准直发(A)", "生活助手-自主思考(A)"}

    # 30 秒后处于 45 秒冷却期内：绝不重复触发
    res2 = dispatcher.scan_once(now=datetime(2026, 12, 1, 16, 0, 40, tzinfo=CST), monotonic_now=160.0)
    assert res2 == []

    # 验证 paused 状态的 Hermes 任务绝不会被误触发
    fake_jobs = root / "jobs.json"
    fake_bin = root / "fake_hermes"
    fake_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    fake_jobs.write_text(
        json.dumps({"jobs": [{"id": "j1", "name": "生活助手-精准直发(B)", "paused": True}]}),
        encoding="utf-8",
    )
    assert (
        trigger_hermes_job_by_name(
            "生活助手-精准直发(B)", enabled=True, hermes_bin=str(fake_bin), jobs_file=fake_jobs
        )
        is False
    )


def test_care_radar_baseline_stale_todos_pulse_and_parcel_clear(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path, max_daily_nudges=2)
    db_a = TenantDB(root / "tenant-a" / "events.db")
    now = datetime(2026, 12, 1, 16, 30, 0, tzinfo=CST)

    with db_a.connect() as conn:
        # 连续 2 晚凌晨 02:10 入睡（验证跨午夜平均与连续熬夜识别）
        conn.execute(
            """
            INSERT INTO sleep_estimates (local_date, device_id, sleep_at, wake_at, duration_min, updated_at)
            VALUES
              ('2026-11-30', 'phone-a', '2026-11-30T02:10:00+08:00', '2026-11-30T08:10:00+08:00', 360, ?),
              ('2026-12-01', 'phone-a', '2026-12-01T02:10:00+08:00', '2026-12-01T07:50:00+08:00', 340, ?)
            """,
            (now.isoformat(timespec="seconds"), now.isoformat(timespec="seconds")),
        )
        # 在家且今日步数仅 480 步
        conn.execute(
            "INSERT INTO geo_state (device_id, place_id, inside, hits, updated_at) VALUES ('phone-a', 'home', 1, 0, ?)",
            (now.isoformat(timespec="seconds"),),
        )
        db_a.insert_event(
            conn, "ev-steps-1", "phone-a", "health.steps",
            now.isoformat(timespec="seconds"), {"steps": 120, "day_total": 480},
        )
        # 一条积压 5 天未动的待办
        old_ts = (now - timedelta(days=5)).isoformat(timespec="seconds")
        conn.execute(
            """
            INSERT INTO commitments (title, priority, source, status, created_at, updated_at)
            VALUES ('整理报销发票', 'normal', 'qq', 'open', ?, ?)
            """,
            (old_ts, old_ts),
        )
        # 待取快递
        conn.execute(
            """
            INSERT INTO parcels (dedupe_key, carrier, station, pickup_code, status, updated_at)
            VALUES ('p-clear-1', '中通', '楼下菜鸟驿站', '11-2-333', 'ready', ?)
            """,
            (now.isoformat(timespec="seconds"),),
        )

    # 1. 拉取思考脉搏 brief，验证所有活人感信号齐全
    la_cli.cmd_context_brief(
        Namespace(tenant="a", data_root=str(root), type="pulse", now=now.isoformat(timespec="seconds"))
    )
    brief = json.loads(capsys.readouterr().out)
    assert brief["location_hint"] == "南京鼓楼"
    assert brief["routine_baseline"]["consecutive_late_nights"] == 2
    assert brief["routine_baseline"]["avg_sleep_time"] == "02:10"
    assert brief["routine_baseline"]["today_steps"] == 480
    assert len(brief["stale_todos"]) == 1
    assert brief["stale_todos"][0]["title"] == "整理报销发票"
    care_kinds = {c["kind"] for c in brief["care_signals"]}
    assert {"care_sleep", "care_sedentary"}.issubset(care_kinds)
    sed = next(c for c in brief["care_signals"] if c["kind"] == "care_sedentary")
    assert sed["has_ready_parcels"] is True

    # 2. 晚间 22:40 熬夜规则关怀应正常触发
    la_cli.cmd_check_alerts(
        Namespace(tenant="a", data_root=str(root), now="2026-12-01T22:40:00+08:00")
    )
    assert "早点放下手机" in capsys.readouterr().out

    # 3. 测试 QQ 一句话一键清空快递
    la_cli.cmd_parcel_mark_all_picked(
        Namespace(tenant="a", data_root=str(root), station="菜鸟")
    )
    mark_res = json.loads(capsys.readouterr().out)
    assert mark_res["ok"] is True and mark_res["updated_count"] == 1

    la_cli.cmd_parcel_list(Namespace(tenant="a", data_root=str(root), status="ready"))
    assert json.loads(capsys.readouterr().out)["items"] == []


def test_daily_nudge_budget_cap_allows_p0_blocks_excess_p1(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path, max_daily_nudges=1)
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T10:00:00+08:00",
            message="第1条非P0提醒", mode="direct", priority="p1", reason="",
            related_type=None, related_id=None, dedupe_key=None,
        )
    )
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T11:00:00+08:00",
            message="第2条超额非P0提醒", mode="direct", priority="p1", reason="",
            related_type=None, related_id=None, dedupe_key=None,
        )
    )
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-01T11:05:00+08:00",
            message="紧急P0抢票倒计时", mode="direct", priority="p0", reason="",
            related_type=None, related_id=None, dedupe_key=None,
        )
    )
    capsys.readouterr()

    # 10:00 第 1 条 P1 发出，占满今日 1 次上限
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now="2026-12-01T10:00:00+08:00")
    )
    assert "第1条非P0提醒" in capsys.readouterr().out

    # 11:00 第 2 条 P1 被今日上限拦截
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now="2026-12-01T11:00:00+08:00")
    )
    assert capsys.readouterr().out == ""

    # 11:05 P0 依然穿透必达
    la_cli.cmd_followup_dispatch(
        Namespace(tenant="a", data_root=str(root), mode="direct", now="2026-12-01T11:05:00+08:00")
    )
    out_p0 = capsys.readouterr().out
    assert "紧急P0抢票倒计时" in out_p0
    assert "第2条超额非P0提醒" not in out_p0


def test_trip_cancel_filters_brief_and_auto_cancels_followups(tmp_path: Path, capsys) -> None:
    """行程退票/取消后：不再出现在早晚报 brief，且关联待发 agent_followups 自动撤销。"""
    root = _setup_tenant_env(tmp_path)

    # 1. 录入 G1234 高铁并挂一条精准便利贴
    la_cli.cmd_trip_upsert(
        Namespace(
            tenant="a", data_root=str(root), mode="train", no="G1234",
            depart="2026-12-02T09:00:00+08:00", origin="南京南", destination="北京南",
            gate="A5", seat="03车05A", status="upcoming", event_id=None,
        )
    )
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-02T07:30:00+08:00",
            message="提醒带身份证赶 G1234 高铁", mode="direct", priority="p0",
            reason="行前提醒", related_type="trip", related_id=None, dedupe_key="trip-g1234",
        )
    )
    capsys.readouterr()

    # 2. 收到退票通知，更新状态为 refunded
    la_cli.cmd_trip_upsert(
        Namespace(
            tenant="a", data_root=str(root), mode="train", no="G1234",
            depart="2026-12-02T09:00:00+08:00", origin="南京南", destination="北京南",
            gate=None, seat=None, status="refunded", event_id=None,
        )
    )
    upsert_res = json.loads(capsys.readouterr().out)
    assert upsert_res["ok"] is True
    assert upsert_res["cancelled_followups"] == 1

    # 3. 确认早报 brief 不再包含已退票的 G1234，且 pending followups 为空
    la_cli.cmd_context_brief(
        Namespace(tenant="a", data_root=str(root), type="morning", now="2026-12-02T07:00:00+08:00")
    )
    brief = json.loads(capsys.readouterr().out)
    assert all(t["no"] != "G1234" for t in brief["upcoming_trips"])

    la_cli.cmd_followup_list(Namespace(tenant="a", data_root=str(root), status="pending"))
    assert json.loads(capsys.readouterr().out)["items"] == []


def test_cross_channel_parcel_4level_merge_and_trip_change_dedupe(tmp_path: Path, capsys):
    root = _setup_tenant_env(tmp_path)

    # 1. 支付宝先发一条裸提醒“包裹待提货通知”或仅含驿站地址的签收提醒（无承运商/无尾号）-> 绝不建未知件/占位件！
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="待确认驿站",
            carrier=None, code=None, waybill_tail=None, status="ready", event_id="ev-alipay-1",
        )
    )
    r1 = json.loads(capsys.readouterr().out)
    assert r1["skipped"] is True
    assert r1["is_new"] is False
    assert r1["should_notify"] is False

    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="东柏果园公交站台旁巷内46号妈妈驿站",
            carrier="妈妈驿站", code=None, waybill_tail=None, status="ready", event_id="ev-alipay-2",
        )
    )
    r2 = json.loads(capsys.readouterr().out)
    assert r2["skipped"] is True
    assert r2["is_new"] is False
    assert r2["should_notify"] is False

    # 2. 澎湃负一屏抓到正式快递（韵达快递 + 运单尾号 5427）-> 正常新建唯一真实包裹
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="待确认驿站",
            carrier="韵达快递", code=None, waybill_tail="5427", status="ready", source="minus1", event_id="ev-minus1",
        )
    )
    r3 = json.loads(capsys.readouterr().out)
    assert r3["is_new"] is True
    assert r3["carrier"] == "韵达"
    assert r3["waybill_tail"] == "5427"

    # 3. 菜鸟补来同承运商取件码 28-3-1024 与驿站名 -> 互补合并到同一行，且因首次获得取件码允许提醒
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="南门菜鸟驿站",
            carrier="韵达速递", code="28-3-1024", waybill_tail=None, status="ready", event_id="ev-cainiao",
        )
    )
    r4 = json.loads(capsys.readouterr().out)
    assert r4["merged"] is True
    assert r4["id"] == r3["id"]
    assert r4["station"] == "南门菜鸟驿站"
    assert r4["pickup_code"] == "28-3-1024"
    assert r4["waybill_tail"] == "5427"
    assert r4["should_notify"] is True

    # 4. 淘宝/支付宝再推同取件码（无横杠）与裸提醒 -> 同取件码静默归并，裸提醒直接跳过不建新行
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="南门菜鸟驿站",
            carrier="韵达", code="2831024", waybill_tail=None, status="ready", event_id="ev-taobao",
        )
    )
    r5 = json.loads(capsys.readouterr().out)
    assert r5["id"] == r3["id"]
    assert r5["should_notify"] is False

    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="待确认驿站",
            carrier=None, code=None, waybill_tail=None, status="ready", event_id="ev-alipay-3",
        )
    )
    r6 = json.loads(capsys.readouterr().out)
    assert r6["skipped"] is True
    assert r6["should_notify"] is False

    # 验证数据库里自始至终只有 1 条包裹记录
    la_cli.cmd_parcel_list(Namespace(tenant="a", data_root=str(root), status="all"))
    all_parcels = json.loads(capsys.readouterr().out)["items"]
    assert len(all_parcels) == 1
    assert all_parcels[0]["waybill_tail"] == "5427"
    assert all_parcels[0]["pickup_code"] == "28-3-1024"

    # 6. 行程多渠道变化检测：12306 首次录入 -> should_notify=True；支付宝重复录入同检票口 -> False；航旅/负一屏变更检票口 -> True
    la_cli.cmd_trip_upsert(
        Namespace(
            tenant="a", data_root=str(root), mode="train", no="G202",
            depart="2026-12-03T08:00:00+08:00", origin="南京南", destination="上海虹桥",
            gate="A12", seat="04车02F", status="scheduled", event_id="ev-t1",
        )
    )
    t1 = json.loads(capsys.readouterr().out)
    assert t1["is_new"] is True and t1["should_notify"] is True

    la_cli.cmd_trip_upsert(
        Namespace(
            tenant="a", data_root=str(root), mode="train", no="g202",
            depart="2026-12-03T08:00:00+08:00", origin="南京南", destination="上海虹桥",
            gate="A12", seat=None, status="scheduled", event_id="ev-t2",
        )
    )
    t2 = json.loads(capsys.readouterr().out)
    assert t2["is_new"] is False and t2["should_notify"] is False and t2["duplicate_no_change"] is True

    la_cli.cmd_trip_upsert(
        Namespace(
            tenant="a", data_root=str(root), mode="train", no="G202",
            depart="2026-12-03T08:00:00+08:00", origin="南京南", destination="上海虹桥",
            gate="B08", seat=None, status="scheduled", event_id="ev-t3",
        )
    )
    t3 = json.loads(capsys.readouterr().out)
    assert t3["is_new"] is False and "gate" in t3["changed_fields"] and t3["should_notify"] is True


def test_parcel_anti_fake_sign_5state_and_sms_3level_merge(tmp_path: Path, capsys):
    """验证防假签收 5 态仲裁 + 短信无单号 3 层匹配 + 多件歧义绝不瞎绑 + active 列表分组。"""
    root = _setup_tenant_env(tmp_path)

    # 1. 负一屏抓到极兔 2508（待取件）和韵达 5427（在途），缺状态/驿站也能正常入库
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="极兔速递",
            code=None, waybill_tail="2508", status="ready", source="minus1",
            note=None, verified_picked=False, event_id="ev-jt-1",
        )
    )
    jt = json.loads(capsys.readouterr().out)
    assert jt["status"] == "ready"

    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="韵达快递",
            code=None, waybill_tail="5427", status="in_transit", source="minus1",
            note=None, verified_picked=False, event_id="ev-yd-1",
        )
    )
    yd = json.loads(capsys.readouterr().out)
    assert yd["status"] == "in_transit"
    assert yd["station"] == ""

    # 2. 防假签收核心场景 A：外部 App 给极兔 2508 推了普通“已签收”(signed_unconfirmed)，但库里已是 ready -> 必须抵抗覆盖保持 ready！
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="极兔",
            code=None, waybill_tail="2508", status="signed_unconfirmed", source="notify",
            note=None, verified_picked=False, event_id="ev-jt-fakesign",
        )
    )
    jt_after_sign = json.loads(capsys.readouterr().out)
    assert jt_after_sign["id"] == jt["id"]
    assert jt_after_sign["status"] == "ready"
    assert "代签" in (jt_after_sign["note"] or "")

    # 3. 短信无单号、无承运商取件码（菜鸟驿站 28-3-1024）到达：
    #    库里恰好只有极兔 2508 这 1 条缺码 ready 包裹（韵达 5427 仍在途） -> Level 3b 状态跃迁唯一解自动合体！
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="南门菜鸟驿站", carrier=None,
            code="28-3-1024", waybill_tail=None, status="ready", source="sms",
            note=None, verified_picked=False, event_id="ev-sms-code-1",
        )
    )
    merged_sms = json.loads(capsys.readouterr().out)
    assert merged_sms["id"] == jt["id"]
    assert merged_sms["merge_reason"] == "status_transition_unique_ready"
    assert merged_sms["pickup_code"] == "28-3-1024"
    assert merged_sms["waybill_tail"] == "2508"

    # 4. 防假签收核心场景 B：顺丰 1420 先收到外部 App 的普通“已签收”(signed_unconfirmed) -> 绝不标 picked；
    #    随后负一屏/短信报待取件 -> 必须能够从 signed_unconfirmed 逆转回 ready！
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="顺丰速运",
            code=None, waybill_tail="1420", status="signed_unconfirmed", source="notify",
            note=None, verified_picked=False, event_id="ev-sf-sign",
        )
    )
    sf1 = json.loads(capsys.readouterr().out)
    assert sf1["status"] == "signed_unconfirmed"

    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="丰巢3号柜", carrier="顺丰",
            code="654321", waybill_tail="1420", status="ready", source="sms",
            note=None, verified_picked=False, event_id="ev-sf-ready",
        )
    )
    sf2 = json.loads(capsys.readouterr().out)
    assert sf2["id"] == sf1["id"]
    assert sf2["status"] == "ready"
    assert sf2["pickup_code"] == "654321"

    # 5. 多件同承运商歧义 + 无承运商无尾号短信匹配不上绝不建“未知件”
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="韵达",
            code=None, waybill_tail="9103", status="in_transit", source="minus1",
            note=None, verified_picked=False, event_id="ev-yd-2",
        )
    )
    capsys.readouterr()

    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="北门兔喜生活", carrier="韵达",
            code="12-4-508", waybill_tail=None, status="ready", source="sms",
            note=None, verified_picked=False, event_id="ev-yd-ambig-sms",
        )
    )
    ambig = json.loads(capsys.readouterr().out)
    assert ambig["is_new"] is True
    assert ambig["merge_reason"] == "ambiguous_carrier_kept_separate"
    assert ambig["pickup_code"] == "12-4-508"

    # 无承运商且无运单尾号、又匹配不上唯一缺码 ready 包裹的短信 -> 直接跳过，绝不建未知件！
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="东柏果园妈妈驿站", carrier=None,
            code="99-8-777", waybill_tail=None, status="ready", source="sms",
            note=None, verified_picked=False, event_id="ev-unknown-sms",
        )
    )
    unknown_sms = json.loads(capsys.readouterr().out)
    assert unknown_sms["skipped"] is True
    assert unknown_sms["should_notify"] is False

    # 6. 模拟历史数据库里残留了一条无快递公司无单号的旧“未知件” -> parcel list active 必须自动忽略过滤！
    db_a = TenantDB(root / "tenant-a" / "events.db")
    with db_a.connect() as conn:
        conn.execute(
            """
            INSERT INTO parcels (dedupe_key, carrier, station, pickup_code, waybill_tail, status, updated_at)
            VALUES ('legacy-unknown-5', NULL, '东柏果园妈妈驿站', NULL, NULL, 'ready', '2026-12-02T19:05:00+08:00')
            """
        )
        # 同时插入一条真实澎湃负一屏已签收通知记录（测试服务端按 event_id 自动识别 minus1 权威来源）
        conn.execute(
            """
            INSERT INTO pending_notifications (
                event_id, device_id, package_name, app_name, category_hint,
                title, text, posted_at, dedupe_key, status, created_at
            ) VALUES (
                'ev-minus1-yd-signed', 'phone-a', 'com.miui.personalassistant', '澎湃负一屏', 'parcel',
                '韵达快递 · 已签收', '状态：已签收 · 快递状态已更新', '2026-12-02T19:21:18+08:00',
                'dedupe-m1-yd-signed', 'pending', '2026-12-02T19:23:20+08:00'
            )
            """
        )

    la_cli.cmd_parcel_list(Namespace(tenant="a", data_root=str(root), status="active", now=None))
    active_out = json.loads(capsys.readouterr().out)
    assert len(active_out["by_status"]["ready"]) == 3
    assert len(active_out["by_status"]["in_transit"]) == 2
    assert all(p["carrier"] or p["waybill_tail"] for p in active_out["items"])

    # 7. 澎湃负一屏权威已签收：即使大模型误传 source='notify' + status='signed_unconfirmed'，
    #    服务端通过 event_id 自动识别为 com.miui.personalassistant(minus1)，直接将唯一 ready 的韵达置为 picked！
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="韵达快递",
            code=None, waybill_tail=None, status="signed_unconfirmed", source="notify",
            note="已签收", verified_picked=False, event_id="ev-minus1-yd-signed",
        )
    )
    yd_signed = json.loads(capsys.readouterr().out)
    assert yd_signed["id"] == ambig["id"]
    assert yd_signed["status"] == "picked"
    assert yd_signed["should_notify"] is False

    # 8. 澎湃负一屏直接传 source='minus1' 已签收也能直接终结极兔 2508（不再卡在 ready）
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="", carrier="极兔速递",
            code=None, waybill_tail="2508", status="signed_unconfirmed", source="minus1",
            note="已签收", verified_picked=False, event_id="ev-jt-m1-signed",
        )
    )
    jt_picked = json.loads(capsys.readouterr().out)
    assert jt_picked["id"] == jt["id"]
    assert jt_picked["status"] == "picked"
    assert jt_picked["should_notify"] is False

    # 9. 明确出库凭据(verified_picked=True)同样直接置为 picked
    la_cli.cmd_parcel_upsert(
        Namespace(
            tenant="a", data_root=str(root), station="丰巢3号柜", carrier="顺丰",
            code="654321", waybill_tail="1420", status="picked", source="sms",
            note="已从丰巢取出", verified_picked=True, event_id="ev-sf-picked",
        )
    )
    sf_picked = json.loads(capsys.readouterr().out)
    assert sf_picked["id"] == sf1["id"]
    assert sf_picked["status"] == "picked"


def test_takeout_lifecycle_sms_merge_and_urgent_inbox_dispatcher(tmp_path: Path, capsys):
    """验证外卖全生命周期 3h 窗归并、短信取餐码合体与高优待处理通知 30 秒按需唤醒。"""
    root = _setup_tenant_env(tmp_path)

    # 1. 美团外卖超级岛：已接单 -> 配送中（全程静默不推送）
    la_cli.cmd_takeout_upsert(
        Namespace(
            tenant="a", data_root=str(root), platform="美团外卖", merchant="老乡鸡(鼓楼店)",
            status="accepted", code=None, location=None, eta="12:35", note=None, event_id="ev-to-1",
        )
    )
    t1 = json.loads(capsys.readouterr().out)
    assert t1["is_new"] is True and t1["should_notify"] is False

    la_cli.cmd_takeout_upsert(
        Namespace(
            tenant="a", data_root=str(root), platform="美团外卖", merchant="老乡鸡(鼓楼店)",
            status="delivering", code=None, location=None, eta="12:32", note=None, event_id="ev-to-2",
        )
    )
    t2 = json.loads(capsys.readouterr().out)
    assert t2["id"] == t1["id"] and t2["should_notify"] is False

    # 2. 短信零原文取餐码到达（无商家名，仅平台+取餐柜+取餐码）-> 3h 唯一解合体并触发提醒
    la_cli.cmd_takeout_upsert(
        Namespace(
            tenant="a", data_root=str(root), platform="美团外卖", merchant=None,
            status="delivered", code="8421", location="研发楼1号取餐柜", eta=None, note=None, event_id="ev-to-sms",
        )
    )
    t3 = json.loads(capsys.readouterr().out)
    assert t3["id"] == t1["id"]
    assert t3["merge_reason"] == "unique_active_takeout"
    assert t3["status"] == "delivered"
    assert t3["pickup_code"] == "8421"
    assert t3["drop_location"] == "研发楼1号取餐柜"
    assert t3["should_notify"] is True

    la_cli.cmd_takeout_list(Namespace(tenant="a", data_root=str(root), status="active", hours=6, now=None))
    to_list = json.loads(capsys.readouterr().out)["items"]
    assert len(to_list) == 1 and to_list[0]["pickup_code"] == "8421"

    # 3. FollowupDispatcher 检测到高优待处理通知（短信取餐码）时按需触发收件箱处理任务
    cfg = ConfigManager(root)
    db = TenantDB(cfg.tenant_db_path("a"))
    with db.connect() as conn:
        conn.execute(
            """
            INSERT INTO pending_notifications (
                event_id, device_id, package_name, app_name, category_hint,
                title, text, posted_at, dedupe_key, status, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?)
            """,
            (
                "ev-urgent-sms-1", "phone-a", "local.sms.extractor", "短信·外卖",
                "sms_takeout", "美团外卖",
                "【美团外卖】骑手已将餐品放入研发楼1号取餐柜，取餐码8421，请及时取餐",
                "2026-12-02T12:30:00+08:00", "dedupe_urgent_1", "2026-12-02T12:30:01+08:00",
            ),
        )
    fired: list[str] = []
    disp = FollowupDispatcher(cfg=cfg, get_db=lambda t: db, trigger_fn=lambda name: fired.append(name) or True)
    res = disp.scan_once(
        now=datetime.fromisoformat("2026-12-02T12:30:10+08:00"),
        monotonic_now=100.0,
    )
    assert any(kind == "urgent_inbox" and job == "生活助手-收件箱处理(A)" for _, kind, job in res)
    assert "生活助手-收件箱处理(A)" in fired

    # 120s 冷却期内不重复触发，超过 120s 若仍为 pending 则补发兜底
    res_cool = disp.scan_once(
        now=datetime.fromisoformat("2026-12-02T12:31:00+08:00"),
        monotonic_now=150.0,
    )
    assert not any(kind == "urgent_inbox" for _, kind, _ in res_cool)
    res_retry = disp.scan_once(
        now=datetime.fromisoformat("2026-12-02T12:32:20+08:00"),
        monotonic_now=230.0,
    )
    assert any(kind == "urgent_inbox" for _, kind, _ in res_retry)

    # 验证 trigger_hermes_job_by_name 在 fire_claim 运行中或 manual_run_at 已排队时自动防重入跳过
    from app.dispatcher import trigger_hermes_job_by_name
    fake_bin = root / "fake_hermes"
    fake_bin.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
    jobs_file = root / "jobs.json"
    jobs_file.write_text(
        json.dumps(
            {
                "jobs": [
                    {
                        "id": "j-inflight",
                        "name": "生活助手-收件箱处理(A)",
                        "enabled": True,
                        "state": "scheduled",
                        "fire_claim": {"at": "2026-12-02T12:30:05+08:00"},
                    },
                    {
                        "id": "j-queued",
                        "name": "生活助手-收件箱处理(B)",
                        "enabled": True,
                        "state": "scheduled",
                        "next_run_at": "2026-12-02T12:30:05+08:00",
                        "manual_run_at": "2026-12-02T12:30:05+08:00",
                        "fire_claim": None,
                    },
                ]
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    assert trigger_hermes_job_by_name("生活助手-收件箱处理(A)", enabled=True, hermes_bin=str(fake_bin), jobs_file=jobs_file) is False
    assert trigger_hermes_job_by_name("生活助手-收件箱处理(B)", enabled=True, hermes_bin=str(fake_bin), jobs_file=jobs_file) is False


def test_care_followup_2h_expiry_and_care_sleep_dedupe(tmp_path: Path, capsys):
    """验证时效关怀便利贴超 2 小时自动失效，且与规则层当日 care_sleep 防撞车去重。"""
    from app.context_engine import claim_due_followups, has_due_followups, record_nudge

    root = _setup_tenant_env(tmp_path, max_daily_nudges=4)
    cfg = ConfigManager(data_root=root)
    rules = cfg.get_rules("a")
    db = TenantDB(cfg.tenant_db_path("a"))

    # 1. 插入昨晚 22:40 的熬夜关怀便利贴，以及一条普通的快递提醒（超期 3 小时，未超 12 小时）
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-04T22:40:00+08:00",
            message="连熬两晚啦，今晚早点放下手机睡个好觉", mode="direct", priority="p1",
            reason="熬夜轻关怀", related_type="care", related_id=None, dedupe_key="care_sleep:2026-12-04",
        )
    )
    capsys.readouterr()

    # 次日 07:05（已超期 8+ 小时 > 2 小时）绝不触发隔夜早睡提醒
    next_morning = datetime(2026, 12, 5, 7, 5, 0, tzinfo=CST)
    with db.connect() as conn:
        assert has_due_followups(conn, rules, next_morning, mode="direct") is False
        claimed, _ = claim_due_followups(conn, rules, next_morning, mode="direct")
        assert claimed == []
        st = conn.execute(
            "SELECT status FROM agent_followups WHERE dedupe_key = 'care_sleep:2026-12-04'"
        ).fetchone()["status"]
        assert st == "suppressed"

    # 2. 当晚 22:35 规则层已发过 care_sleep，22:40 同类便利贴即使未过期也应被防撞车去重
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-05T22:40:00+08:00",
            message="连续熬夜啦，今晚早点睡", mode="direct", priority="p1",
            reason="熬夜轻关怀", related_type="care", related_id=None, dedupe_key="care_sleep:2026-12-05",
        )
    )
    la_cli.cmd_followup_add(
        Namespace(
            tenant="a", data_root=str(root), at="2026-12-05T19:30:00+08:00",
            message="记得顺路拿一下楼下快递", mode="direct", priority="p1",
            reason="普通快递提醒", related_type="parcel", related_id="p9", dedupe_key="parcel:p9",
        )
    )
    capsys.readouterr()

    same_night = datetime(2026, 12, 5, 22, 41, 0, tzinfo=CST)
    with db.connect() as conn:
        record_nudge(conn, datetime(2026, 12, 5, 22, 35, 0, tzinfo=CST), kind="care_sleep", priority="p1", summary="规则层早睡提醒")
        # 普通快递便利贴超期 3 小时仍在 12 小时内，所以整体 has_due_followups 为 True
        assert has_due_followups(conn, rules, same_night, mode="direct") is True
        claimed, _ = claim_due_followups(conn, rules, same_night, mode="direct")
        assert len(claimed) == 1
        assert claimed[0]["related_type"] == "parcel"
        st2 = conn.execute(
            "SELECT status FROM agent_followups WHERE dedupe_key = 'care_sleep:2026-12-05'"
        ).fetchone()["status"]
        assert st2 == "suppressed"


def test_shopping_takeout_high_priority_dedupe_and_7d_history(tmp_path: Path, capsys):
    """验证淘宝闪购送达/外卖柜触发高优唤醒、同 posted_at 老通知 48h 去重、以及 takeout list --status all 默认回溯 7 天。"""
    from app.privacy import is_high_priority_notification, process_event

    # 1. 淘宝闪购（shopping 通道）送达与外卖柜放餐均应高优唤醒，普通电商发货不误唤醒
    assert is_high_priority_notification(
        "shopping",
        "淘宝闪购消息通知",
        "骑士:【美团智能外卖柜】您的订单物品已送至东门，格口号：85，取件码：7370",
    ) is True
    assert is_high_priority_notification(
        "shopping",
        "【订单物流】淘宝闪购订单通知",
        "你的乔杉杉生烫牛肉米线订单已送达，点击查看详情>>",
    ) is True
    assert is_high_priority_notification(
        "shopping",
        "【订单物流】您购买的宝贝开始运输",
        "已从嘉兴市发出，送达时间实时更新中>>",
    ) is False

    # 2. 同 posted_at 的同一条老通知即使跨 10 分钟再次上报，也应被 48h 精确防重拦截
    root = _setup_tenant_env(tmp_path)
    cfg = ConfigManager(data_root=root)
    rules = cfg.get_rules("a")
    db = TenantDB(cfg.tenant_db_path("a"))

    with db.connect() as conn:
        st1, _ = process_event(
            db, conn, "phone-a", "full", rules,
            {
                "event_id": "ev-dup-1",
                "type": "notify.raw",
                "ts": "2026-12-02T17:00:00+08:00",
                "payload": {
                    "package": "com.cainiao.wireless",
                    "app": "菜鸟",
                    "category_hint": "parcel",
                    "title": "关于【超时享】的审核结果",
                    "text": "您的包裹已通过初步筛选",
                    "posted_at": "2026-12-02T16:59:55+08:00",
                },
            },
        )
        assert st1 == "accepted"
        # 把第 1 条的 created_at 往前调 3 小时（模拟超 10 分钟短窗，仍在 48h 内）
        three_h_ago = (datetime.now(CST) - timedelta(hours=3)).isoformat(timespec="seconds")
        conn.execute("UPDATE pending_notifications SET created_at = ? WHERE event_id = 'ev-dup-1'", (three_h_ago,))

        st2, _ = process_event(
            db, conn, "phone-a", "full", rules,
            {
                "event_id": "ev-dup-2",
                "type": "notify.raw",
                "ts": "2026-12-02T20:00:00+08:00",
                "payload": {
                    "package": "com.cainiao.wireless",
                    "app": "菜鸟",
                    "category_hint": "parcel",
                    "title": "关于【超时享】的审核结果",
                    "text": "您的包裹已通过初步筛选",
                    "posted_at": "2026-12-02T16:59:55+08:00",
                },
            },
        )
        assert st2 == "accepted"
        cnt = conn.execute("SELECT COUNT(*) FROM pending_notifications").fetchone()[0]
        assert cnt == 1

        # 3. 插入一条 3 天前的外卖记录，验证 --status all 默认可回溯 7 天，而 --status active 仅看 24h
        conn.execute(
            """
            INSERT INTO takeout_orders (
                dedupe_key, platform, merchant, status, pickup_code, drop_location,
                eta, note, created_at, delivered_at, updated_at
            ) VALUES ('dk-3d', '淘宝闪购', '乔杉杉生烫牛肉米线', 'delivered', NULL, NULL, NULL, '', ?, ?, ?)
            """,
            ("2026-12-02T19:30:00+08:00", "2026-12-02T19:38:00+08:00", "2026-12-02T19:38:00+08:00"),
        )

    la_cli.cmd_takeout_list(Namespace(tenant="a", data_root=str(root), status="active", hours=None, now="2026-12-05T18:00:00+08:00"))
    active_out = json.loads(capsys.readouterr().out)
    assert active_out["items"] == []

    la_cli.cmd_takeout_list(Namespace(tenant="a", data_root=str(root), status="all", hours=None, now="2026-12-05T18:00:00+08:00"))
    all_out = json.loads(capsys.readouterr().out)
    assert len(all_out["items"]) == 1
    assert all_out["items"][0]["merchant"] == "乔杉杉生烫牛肉米线"


def test_steps_outlier_guard_mi_band_priority_platform_carrier_and_yesterday_usage(tmp_path: Path, capsys):
    """验证百万级异常步数拒收、compute_routine_baseline 优先手环并过滤脏步数、支付宝/淘宝非承运商拦截及早报回看昨日使用时长。"""
    from app.context_engine import compute_routine_baseline
    from app.privacy import process_event

    root = _setup_tenant_env(tmp_path)
    cfg = ConfigManager(data_root=root)
    rules = cfg.get_rules("a")
    db = TenantDB(cfg.tenant_db_path("a"))

    with db.connect() as conn:
        # 1. 网关接入层拒绝 1000 万步异常传感器事件，放行正常步数
        st_bad, reason_bad = process_event(
            db, conn, "phone-a", "full", rules,
            {
                "event_id": "ev-steps-crazy",
                "type": "health.steps",
                "ts": "2026-12-04T18:00:00+08:00",
                "payload": {"date": "2026-12-04", "hour": 18, "steps": 353063, "day_total": 10001507},
            },
        )
        assert st_bad == "rejected" and reason_bad == "implausible_steps"

        st_ok, _ = process_event(
            db, conn, "phone-a", "full", rules,
            {
                "event_id": "ev-steps-ok",
                "type": "health.steps",
                "ts": "2026-12-04T19:00:00+08:00",
                "payload": {"date": "2026-12-04", "hour": 19, "steps": 1200, "day_total": 9800},
            },
        )
        assert st_ok == "accepted"

        # 2. 即使历史上库里已残留 1000 万步脏数据，compute_routine_baseline 也应忽略并优先采用手环 14795 步
        db.insert_event(
            conn, "ev-legacy-crazy", "phone-a", "health.steps",
            "2026-12-04T20:00:00+08:00", {"date": "2026-12-04", "steps": 0, "day_total": 10001507},
        )
        db.insert_event(
            conn, "mi-band:steps:2026-12-04", "mi-band", "health.steps",
            "2026-12-04T23:59:00+08:00", {"steps": 14795, "day_total": 14795, "source": "mi_band"},
        )
        baseline = compute_routine_baseline(conn, datetime(2026, 12, 5, 8, 0, 0, tzinfo=CST))
        assert baseline["avg_daily_steps_7d"] == 14795

        # 3. 写入昨日 usage_daily，验证次日 08:00 早报能回看到昨日屏幕使用时长
        conn.execute(
            """
            INSERT INTO usage_daily (local_date, device_id, total_min, unlocks, by_category_json, late_night_json, updated_at)
            VALUES ('2026-12-04', 'phone-a', 260, 42, '{"短视频": 120}', '[]', '2026-12-04T23:00:00+08:00')
            """
        )

        # 4. 插入历史残留的 carrier="支付宝" 无尾号脏包裹，验证不出现在 parcel list 活跃结果中
        conn.execute(
            """
            INSERT INTO parcels (dedupe_key, carrier, station, status, updated_at)
            VALUES ('legacy-alipay-parcel', '支付宝', '', 'signed_unconfirmed', '2026-12-04T20:00:00+08:00')
            """
        )

    la_cli.cmd_parcel_list(Namespace(tenant="a", data_root=str(root), status="active", now="2026-12-05T08:00:00+08:00"))
    plist = json.loads(capsys.readouterr().out)
    assert plist["items"] == []

    la_cli.cmd_context_brief(Namespace(tenant="a", data_root=str(root), type="morning", now="2026-12-05T08:00:00+08:00"))
    brief = json.loads(capsys.readouterr().out)
    assert len(brief["usage"]) == 1
    assert brief["usage"][0]["local_date"] == "2026-12-04"
    assert brief["usage"][0]["total_min"] == 260


def test_atomic_hermes_wake_and_takeout_station_priority(tmp_path: Path, capsys):
    from app.privacy import is_high_priority_notification

    # 1. 验证零子进程原子写唤醒（严格写入 next_run_at/manual_run_at/manual_run_restore_at 且防重入）
    jobs_file = tmp_path / "jobs.json"
    jobs_file.write_text(
        json.dumps(
            {
                "jobs": [
                    {
                        "id": "job-inbox-a",
                        "name": "生活助手-收件箱处理(A)",
                        "enabled": True,
                        "state": "scheduled",
                        "next_run_at": "2026-12-07T20:35:00+08:00",
                    }
                ]
            },
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )
    assert trigger_hermes_job_by_name("生活助手-收件箱处理(A)", enabled=True, jobs_file=jobs_file) is True
    updated = json.loads(jobs_file.read_text(encoding="utf-8"))["jobs"][0]
    assert updated["manual_run_at"] == updated["next_run_at"]
    assert updated["manual_run_restore_at"] == "2026-12-07T20:35:00+08:00"
    # 已排入 manual_run_at 未被认领前，二次调用必须安全跳过防重复写
    assert trigger_hermes_job_by_name("生活助手-收件箱处理(A)", enabled=True, jobs_file=jobs_file) is False

    # 2. 验证美团外卖驿站取件码与京东秒送终态均命中高优唤醒
    assert is_high_priority_notification(
        "takeout",
        "骑手给您发送了消息",
        "您的物品已送至示例大学东区外卖驿站3号柜，箱门号：144，取件码：7015，请及时取件！",
    ) is True
    assert is_high_priority_notification(
        "parcel",
        "订单已完成",
        "期待您的再次光临 · 已送达 · 完成",
    ) is True

    # 3. 验证晚间口头确认下午 4.5 小时前的外卖（同取餐码/商家）归并原单不重复新建
    root = _setup_tenant_env(tmp_path)
    db_a = TenantDB(root / "tenant-a" / "events.db")
    old_ts = (datetime.now(CST) - timedelta(hours=5)).isoformat(timespec="seconds")
    with db_a.connect() as conn:
        conn.execute(
            """
            INSERT INTO takeout_orders (
                dedupe_key, platform, merchant, status, pickup_code, drop_location,
                note, created_at, delivered_at, updated_at
            ) VALUES ('tk-1', '美团', '示例肉夹馍（中心店）', 'delivered', '7015', '3号柜', '', ?, ?, ?)
            """,
            (old_ts, old_ts, old_ts),
        )

    la_cli.cmd_takeout_upsert(
        Namespace(
            tenant="a",
            data_root=str(root),
            platform="美团",
            merchant="示例肉夹馍（中心店）",
            status="delivered",
            code="7015",
            location="3号柜",
            eta=None,
            note="已取走（用户确认）",
            event_id=None,
        )
    )
    res = json.loads(capsys.readouterr().out)
    assert res["merged"] is True
    assert res["is_new"] is False
    with db_a.connect() as conn:
        cnt = conn.execute("SELECT COUNT(1) AS cnt FROM takeout_orders").fetchone()["cnt"]
        assert cnt == 1








