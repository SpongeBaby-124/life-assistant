"""隐私防火墙与事件处理引擎：纯规则运行，零大模型调用，原始位置与名称不出本机。"""

from __future__ import annotations

import hashlib
import json
import math
import re
import sqlite3
from datetime import datetime, timedelta
from typing import Any

from app.config import GeofencePlace, TenantRules
from app.db import CST, TenantDB, extract_local_date, now_iso

# 服务端二次验证码兜底拦截（严格区分登录验证码与快递签收确认码，支持分隔/字母数字验证码）
_VERIF_STRICT_RE = re.compile(
    r"(验证码|校验码|动态码|动态口令|安全码|登录码|授权码|认证码|短信码|一次性密码|口令|"
    r"verification\s*code|verify\s*code|security\s*code|login\s*code|auth\s*code|otp|passcode|2fa|\bpin\b)",
    re.IGNORECASE,
)
_CONFIRM_CODE_RE = re.compile(r"确认码")
_PARCEL_SIGN_CONTEXT_RE = re.compile(
    r"(签收|派送|派件|快递|快件|包裹|驿站|丰巢|取件|收货|顺丰|京东|菜鸟)"
)
_SECURITY_CONTEXT_RE = re.compile(
    r"(登录|支付|付款|转账|密码|银行|修改|绑定|解绑|换绑|注册|注销|找回|重置|验证|风控|身份|安全|账户|授权|扣款|扣费|提现|消费|充值|还款)"
)
_VERIF_DIGITS_RE = re.compile(
    r"(?<![A-Za-z0-9])(?:\d{4,8}|\d{3}[\s\-]\d{3}|(?=[A-Za-z0-9]*\d)(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{4,8})(?![A-Za-z0-9])"
)

# 服务端绝对禁止上云的短信包名（即使旧版客户端误传原始短信也 100% 拦截丢弃）
_SMS_BLOCKED_PKGS = {
    "com.android.mms",
    "com.miui.mms",
    "com.google.android.apps.messaging",
    "com.android.messaging",
}

# 手机本地严苛过滤后的短信通道（放行脱敏后的快递取件 / 外卖取餐原文，服务端执行二次门控与脱敏兜底）
_SMS_FILTERED_PKG = "local.sms.extractor"
_SMS_FILTERED_CATEGORIES = frozenset({"sms_parcel", "sms_takeout", "sms_parcel_struct", "sms_takeout_struct"})
_PHONE_RE = re.compile(r"(?<!\d)1[3-9]\d(?:[\s\-]?\d{4}){2}(?!\d)")
_ID_CARD_RE = re.compile(
    r"(?<!\d)[1-9]\d{5}(19|20)\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\d|3[01])\d{3}[0-9Xx](?!\d)"
)
_GROUPED_CARD_RE = re.compile(r"(?<!\d)\d{4}(?:[\s\-]\d{4}){3}(?:[\s\-]\d{1,3})?(?!\d)")
_LONG_NUMBER_RE = re.compile(r"(?<!\d)\d{12,}(?!\d)")
_SMS_FORBIDDEN_WORDS = (
    "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
    "绑定", "解绑", "修改", "注销", "注册", "支付", "付款", "扣款", "收款",
    "转账", "入账", "支出", "余额", "账单", "消费", "充值", "提现", "还款",
    "花呗", "借呗", "白条", "银行", "储蓄卡", "信用卡", "卡号", "信用",
    "贷款", "理财", "基金", "股票", "分期", "额度", "红包", "立减", "优惠",
    "满减", "领券", "抽奖", "寄件券", "快递券", "运费券", "免单", "促销",
    "特惠", "大促", "秒杀", "福利", "积分", "社保", "医保", "税务", "政务",
    "电费", "水费", "燃气", "话费", "流量", "欠费", "违章",
    "otp", "passcode", "verification",
)
_SMS_TAKEOUT_SUBJECTS = (
    "美团外卖", "饿了么", "京东外卖", "京东秒送", "淘宝闪购",
    "外卖柜", "取餐柜", "智能取餐柜", "保温餐柜", "餐柜", "外卖", "餐品", "送餐",
)
_SMS_TAKEOUT_ACTIONS = (
    "取餐码", "开柜码", "凭码", "已放入", "已放至", "已存入", "已送达",
    "已放门口", "放至门口", "请及时取餐", "请尽快取餐", "待取餐",
)
_SMS_PARCEL_CARRIERS = (
    "顺丰", "韵达", "中通", "圆通", "申通", "极兔", "京东快递", "京东物流",
    "德邦", "百世", "天天", "跨越", "邮政", "ems", "菜鸟速递", "丹鸟", "安能", "宅急送",
)
_SMS_PARCEL_SUBJECTS = (
    "菜鸟驿站", "菜鸟裹裹", "丰巢", "兔喜", "妈妈驿站", "近邻宝", "速递易",
    "快递柜", "驿站", "代收点", "快递超市", "包裹", "快件", "快递",
) + _SMS_PARCEL_CARRIERS
_SMS_PARCEL_ACTIONS = (
    "取件码", "提货码", "取货码", "开柜码", "凭码", "取件密码", "开箱密码", "开柜密码",
    "待取件", "待提货", "待领取", "取件通知", "提货通知",
    "已入柜", "已入库", "已放驿站", "已放快递柜", "滞留", "请凭",
    "已出库", "出库成功", "已取件", "取件成功", "已从丰巢取出", "已从快递柜取出", "已自提成功", "已成功取出",
)
_SMS_PARCEL_WAYBILL_RE = re.compile(
    r"(?:运单号?|快递单号|单号|尾号)[：:\s为是]*[A-Za-z0-9]{4,24}",
    re.IGNORECASE,
)
_SMS_PARCEL_CODE_RE = re.compile(
    r"(?:(?:取件码|提货码|取货码|开柜码|凭码|取件密码|开箱密码|开柜密码)[：:\s为是【「\[(]*(?:[A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){1,3}|[A-Za-z0-9]{3,10})|请凭[\s【「\[(]*(?:[A-Za-z0-9]{1,8}(?:-[A-Za-z0-9]{1,8}){1,3}|\d{4,8}))(?![A-Za-z0-9\-])",
    re.IGNORECASE,
)
_SMS_OVERDUE_FEE_CLAUSE_RE = re.compile(
    r"(?:免费保管|超时|超期|逾期|滞留|保管费|存放超)[^。！!；;\n]{0,36}(?:元|封顶)",
    re.IGNORECASE,
)
_SMS_PICKUP_PASSWORD_RE = re.compile(r"(?:取件|取货|提货|开箱|开柜|取餐)密码")

# 支付宝超窄取件/外卖/出行/充电宝特例的服务端硬编码二次防线
_RESTRICTED_PKGS = {
    "com.eg.android.alipaygphone",
}
_RESTRICTED_TAKEOUT_INCLUDE_WORDS = (
    "取餐码", "开柜码", "外卖柜", "取餐柜", "餐柜", "骑手已取餐", "骑手已接单", "外卖已送达", "餐品已送达",
)
_RESTRICTED_PARCEL_INCLUDE_WORDS = (
    "取件码", "提货码", "凭码", "菜鸟驿站", "菜鸟裹裹", "兔喜", "妈妈驿站",
    "近邻宝", "快递超市", "丰巢", "快递柜", "速递易", "代收点", "驿站",
    "快递取件", "取件通知", "取件提醒", "待取件", "待提货", "提货通知", "提货提醒",
    "待签收", "取快递", "已入柜", "已入库", "已出库", "取件成功", "滞留提醒",
    "快递已到", "快件已到", "包裹已到", "包裹已放", "快件已放",
    "正在派送", "派件中", "快递员", "上门取件", "已签收",
    "顺丰", "中通", "圆通", "申通", "韵达", "极兔", "京东快递", "京东物流",
    "德邦", "邮政ems", "ems快递", "跨越速运",
)
# 双因子快递语义匹配：主体词 × 动作/状态词（覆盖“包裹待提货通知 / 快件滞留 / 物流更新”等全部变体）
_PARCEL_SUBJECT_WORDS = (
    "快递", "快件", "包裹", "运单", "物流", "菜鸟",
)
_PARCEL_ACTION_WORDS = (
    "取件", "提货", "领取", "待取", "待领", "待提", "待签", "签收",
    "派送", "派件", "揽收", "入柜", "入库", "出库", "到达", "已到", "已放",
    "已寄", "发出", "发货", "运输", "在途", "滞留", "超时", "退回",
    "通知", "提醒", "动态", "更新",
)
_RESTRICTED_PARCEL_EXCLUDE_WORDS = (
    "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
    "绑定", "解绑", "修改", "支付", "付款", "扣款", "收款", "转账", "余额",
    "账单", "消费", "充值", "提现", "还款", "花呗", "借呗", "白条", "银行",
    "尾号", "卡号", "信用", "贷款", "理财", "基金", "股票", "红包", "立减",
    "优惠", "满减", "领券", "抽奖", "寄件券", "快递券", "运费券", "免单",
    "促销", "特惠", "大促", "秒杀", "福利", "积分", "蚂蚁森林", "庄园", "农场",
    "医保", "社保", "税务", "政务",
    "电费", "水费", "燃气", "话费", "流量", "欠费", "违章",
    "otp", "passcode", "verification",
)
_RESTRICTED_TRIP_SOURCE_WORDS = (
    "12306", "铁路12306", "检票口", "登机口", "航站楼", "候车室", "航班", "值机",
    "国航", "中国国航", "东航", "东方航空", "南航", "南方航空", "海航", "海南航空",
    "厦航", "厦门航空", "深航", "深圳航空", "川航", "四川航空", "吉祥航空",
    "春秋航空", "山东航空", "航旅纵横", "列车", "高铁", "动车",
)
_RESTRICTED_TRIP_DETAIL_WORDS = (
    "检票口", "登机口", "候车室", "航站楼", "车厢", "座号", "乘车", "值机",
    "购票成功", "出票成功", "改签成功", "退票成功", "晚点", "延误", "停运", "取消通知", "起飞", "发车",
)
_RESTRICTED_TRIP_EXCLUDE_WORDS = (
    "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
    "绑定", "解绑", "付款", "支付", "支付成功", "免密", "扣款", "扣费", "收款", "转账", "余额",
    "账单", "支出", "消费", "充值", "提现", "还款", "花呗", "借呗", "白条",
    "银行", "储蓄卡", "信用卡", "尾号", "卡号", "贷款", "理财", "基金", "股票",
    "红包", "立减", "优惠", "满减", "领券", "抽奖", "特价机票", "酒店优惠", "大促", "秒杀",
    "医保", "社保", "税务", "政务", "电费", "水费", "燃气", "话费", "流量", "欠费", "违章",
    "otp", "passcode", "verification",
)
_RESTRICTED_LIFE_INCLUDE_WORDS = (
    "取票码", "演出", "演唱会", "音乐节", "话剧", "影院", "电影票", "大麦", "猫眼",
    "淘票票", "秀动", "纷玩岛", "入园", "景区预约", "博物馆预约",
    "挂号成功", "预约挂号", "就诊", "门诊", "诊室", "体检", "检查报告", "检验报告", "接种",
    "入住", "免费取消", "携程", "同程", "飞猪", "去哪儿", "华住", "亚朵",
    "自动续费", "即将续费", "即将扣费", "充电宝",
)
_RESTRICTED_LIFE_EXCLUDE_WORDS = (
    "验证码", "校验码", "动态码", "动态口令", "安全码", "密码", "登录", "授权",
    "绑定", "解绑", "付款", "支付", "支付成功", "免密", "实付", "扣款", "扣费成功", "已扣费", "收款", "转账", "余额",
    "账单", "支出", "消费", "充值", "提现", "还款", "花呗", "借呗", "白条",
    "银行", "储蓄卡", "信用卡", "尾号", "卡号", "贷款", "理财", "基金", "股票",
    "红包", "立减", "优惠", "满减", "领券", "抽奖", "特价", "大促", "秒杀",
    "话费", "流量", "欠费", "otp", "passcode", "verification",
)
_TRAIN_NO_RE = re.compile(r"(?<![A-Za-z0-9])[GDCZTKLY]\d{1,4}(?!\d)")
_FLIGHT_NO_RE = re.compile(
    r"(?<![A-Za-z0-9])(CA|MU|CZ|HU|MF|ZH|3U|HO|9C|SC|FM|KN|GS|EU|TV|JD|PN|8L|G5|KY|NS|GJ|QW|DR|DZ|BK|JR|OQ|UQ|RY|AQ|9H|LT|Y8|GX|GT)\d{3,4}(?!\d)",
    re.IGNORECASE,
)
_AMOUNT_RE = re.compile(
    r"(\d+(?:\.\d{1,2})?\s*元|[￥¥]\s*\d+|(?:rmb|cny|人民币)\s*\d+)",
    re.IGNORECASE,
)

# 系统时钟类包名白名单：用于服务端识别真实用户闹钟（兼容清空闹钟 trigger_at=None）
CLOCK_PACKAGES = frozenset(
    {
        "com.android.deskclock",
        "com.google.android.deskclock",
        "com.miui.clock",
        "com.xiaomi.clock",
        "com.sec.android.app.clockpackage",
        "com.coloros.alarmclock",
        "com.oneplus.deskclock",
        "com.vivo.deskclock",
        "com.oppo.alarmclock",
        "com.transsion.deskclock",
    }
)


def is_clock_alarm(payload: dict[str, Any]) -> bool:
    """判断 alarm.next 载荷是否属于真实时钟闹钟（含用户清空所有闹钟时的空快照）。"""
    if payload.get("trigger_at") is None:
        return True
    pkg = str(payload.get("source_pkg") or "").strip().lower()
    return pkg in CLOCK_PACKAGES


def haversine_m(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    """计算两点之间的球面距离（单位：米），夹紧浮点范围防对跖点 sqrt(1-a) 抛 ValueError。"""
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lng2 - lng1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    a = min(1.0, max(0.0, a))
    return 2 * r * math.atan2(math.sqrt(a), math.sqrt(1.0 - a))


def _parse_iso(ts: str) -> datetime | None:
    try:
        dt = datetime.fromisoformat(ts)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=CST)
        return dt
    except ValueError:
        return None


def _is_verification_code(title: str, text: str) -> bool:
    combined = f"{title} {text}"
    if not _VERIF_DIGITS_RE.search(combined):
        return False
    if _VERIF_STRICT_RE.search(combined):
        return True
    if _CONFIRM_CODE_RE.search(combined):
        # 仅在明确快递签收语境且不含账号/金融安全词时放行“签收确认码”
        if _PARCEL_SIGN_CONTEXT_RE.search(combined) and not _SECURITY_CONTEXT_RE.search(combined):
            return False
        return True
    return False


def _matches_parcel_semantics(lower: str) -> bool:
    return any(s in lower for s in _PARCEL_SUBJECT_WORDS) and any(
        a in lower for a in _PARCEL_ACTION_WORDS
    )


def _redact_sensitive_tokens(value: str) -> str:
    """服务端脱敏兜底：自动打码身份证、手机号（含分隔格式）、分组卡号与 12 位以上长数字。"""
    s = _ID_CARD_RE.sub("[ID]", value)
    s = _PHONE_RE.sub("[PHONE]", s)
    s = _GROUPED_CARD_RE.sub("[NUM]", s)
    s = _LONG_NUMBER_RE.sub("[NUM]", s)
    return s


def _passes_sms_filtered_guard(category_hint: str, title: str, text: str) -> bool:
    """
    短信本地过滤通道的服务端二次强拦截：
    允许脱敏后的快递取件与外卖取餐短信原文直传大模型解析，
    但严禁验证码、银行/金融/账号安全、金额（元/¥/RMB）、促销广告与非快递/外卖短信。
    """
    if category_hint not in _SMS_FILTERED_CATEGORIES:
        return False
    if not text or len(title) > 100 or len(text) > 300:
        return False
    combined = f"{title} {text}"
    # 剥离超时保管费与“取件/开箱密码”短语后再执行金额与安全词拦截，与 Android 端保持一致
    combined_no_fee = _SMS_OVERDUE_FEE_CLAUSE_RE.sub(" ", combined)
    combined_for_words = _SMS_PICKUP_PASSWORD_RE.sub(" 取件码 ", combined_no_fee)
    if _is_verification_code("", combined_for_words) or _AMOUNT_RE.search(combined_no_fee):
        return False
    lower = combined_for_words.lower()
    if any(w in lower for w in _SMS_FORBIDDEN_WORDS):
        return False

    if category_hint in {"sms_takeout", "sms_takeout_struct"}:
        return any(s in lower for s in _SMS_TAKEOUT_SUBJECTS) and any(
            a in lower for a in _SMS_TAKEOUT_ACTIONS
        )

    if category_hint in {"sms_parcel", "sms_parcel_struct"}:
        if not (any(s in lower for s in _SMS_PARCEL_SUBJECTS) and any(a in lower for a in _SMS_PARCEL_ACTIONS)):
            return False
        # 拒绝无快递公司、无运单尾号且无明确取件码的笼统“未知件”提醒短信
        has_carrier = any(c in lower for c in _SMS_PARCEL_CARRIERS)
        has_tail = bool(_SMS_PARCEL_WAYBILL_RE.search(combined))
        has_code = bool(_SMS_PARCEL_CODE_RE.search(combined))
        return has_carrier or has_tail or has_code
    return False


_TAKEOUT_SUBJECT_KEYWORDS = ("外卖", "闪购", "骑士", "骑手", "美团", "饿了么", "京东秒送", "外卖驿站")
_TAKEOUT_DELIVERY_ACTION_KEYWORDS = (
    "已送达", "已送至", "已放入", "已放至", "已存入", "待取餐", "请及时取件", "请尽快取件",
    "商品已送达", "订单已完成", "已取消", "已退款",
)
_TAKEOUT_LOCKER_STRONG_KEYWORDS = ("取餐码", "外卖柜", "取餐柜", "外卖驿站", "格口号", "格口", "箱门号")


def is_high_priority_notification(category_hint: str, title: str, text: str) -> bool:
    """判断通知是否属于高时效履约事件，需要按需唤醒收件箱处理而不等 30 分钟定时任务。"""
    combined = f"{title} {text}"
    if category_hint in {"sms_parcel", "sms_parcel_struct"}:
        return not any(k in combined for k in ("已出库", "出库成功", "取件成功", "已从丰巢取出", "已从快递柜取出"))
    if category_hint in {"sms_takeout", "sms_takeout_struct"}:
        return True
    if category_hint == "takeout":
        return any(
            k in combined
            for k in (
                "已送达", "已送至", "已放入", "已放至", "已存入", "待取餐",
                "取餐码", "取件码", "开柜码", "外卖柜", "取餐柜", "外卖驿站",
                "箱门号", "格口", "请及时取件", "请尽快取件", "商品已送达", "订单已完成",
                "已取消", "已退款",
            )
        )
    if category_hint in {"parcel", "parcel_restricted", "shopping"}:
        if any(
            k in combined
            for k in (
                "取件码", "提货码", "开柜码", "待取件", "已入柜", "已放驿站",
                "外卖驿站", "箱门号", "滞留", "已签收", "已出库", "取件成功",
            )
        ):
            return True
        # 淘宝闪购/美团/京东秒送等经由 shopping 或 parcel 通道上报的终态送达与放柜通知，同样触发秒级即时唤醒
        if any(k in combined for k in _TAKEOUT_LOCKER_STRONG_KEYWORDS):
            return True
        if "已送达" in combined and not any(x in combined for x in ("预计", "即将送达", "将送达")):
            return True
        if any(s in combined for s in _TAKEOUT_SUBJECT_KEYWORDS) and any(
            a in combined for a in _TAKEOUT_DELIVERY_ACTION_KEYWORDS
        ):
            return True
        return False
    if category_hint in {"trip", "trip_restricted"}:
        return any(k in combined for k in ("检票口", "登机口", "晚点", "延误", "停运", "改签", "取消"))
    if category_hint in {"lifestyle", "life_restricted"}:
        return any(k in combined for k in ("取餐码", "充电宝", "检票口", "登机口", "叫号", "即将开抢"))
    return False


def _passes_restricted_guard(title: str, text: str) -> bool:
    """支付宝超窄快递取件/外卖取餐与 12306/航司出行特例的服务端硬编码二次校验。"""
    combined = f"{title} {text}"
    lower = combined.lower()

    # 0) 外卖取餐/外卖柜特例
    if (
        not _AMOUNT_RE.search(combined)
        and not any(w in lower for w in _RESTRICTED_PARCEL_EXCLUDE_WORDS)
        and any(w in lower for w in _RESTRICTED_TAKEOUT_INCLUDE_WORDS)
    ):
        return True

    # 1) 纯快递取件/提货特例（强词 OR 主体×动作双因子组合，严禁金额/金融/营销/验证码）
    if (
        not _AMOUNT_RE.search(combined)
        and not any(w in lower for w in _RESTRICTED_PARCEL_EXCLUDE_WORDS)
        and (
            any(w in lower for w in _RESTRICTED_PARCEL_INCLUDE_WORDS)
            or _matches_parcel_semantics(lower)
        )
    ):
        return True

    # 2) 12306 / 航司出行特例
    has_trip_detail = (
        bool(_TRAIN_NO_RE.search(combined))
        or bool(_FLIGHT_NO_RE.search(combined))
        or any(w in lower for w in _RESTRICTED_TRIP_DETAIL_WORDS)
    )
    if (
        not any(w in lower for w in _RESTRICTED_TRIP_EXCLUDE_WORDS)
        and any(w in lower for w in _RESTRICTED_TRIP_SOURCE_WORDS)
        and has_trip_detail
    ):
        return True

    # 3) 演出/电影/酒店/就医挂号/自动续费/充电宝特例
    if (
        not any(w in lower for w in _RESTRICTED_LIFE_EXCLUDE_WORDS)
        and any(w in lower for w in _RESTRICTED_LIFE_INCLUDE_WORDS)
    ):
        return True

    return False


_HARD_AD_KEYWORDS = (
    "里程签到", "签到提醒", "优惠资格", "门票促销", "促销中", "立即抢购", "百元好礼",
    "商品未付款将失效", "速来领取",
)


def _is_advertisement(title: str, text: str, keywords: list[str]) -> bool:
    combined = f"{title} {text}".lower()
    if any(kw in combined for kw in _HARD_AD_KEYWORDS):
        return True
    if not keywords:
        return False
    return any(kw.lower() in combined for kw in keywords if kw)


def process_event(
    db: TenantDB,
    conn: sqlite3.Connection,
    device_id: str,
    mode: str,
    rules: TenantRules,
    envelope: dict[str, Any],
) -> tuple[str, str | None]:
    """
    处理单条事件并返回状态：("accepted" | "duplicated" | "rejected", error_reason)。
    所有原始经纬度、Wi-Fi SSID、蓝牙设备名在此转换为标签后丢弃，绝不进入 Hermes 上下文。
    """
    event_id = str(envelope.get("event_id", "")).strip()
    event_type = str(envelope.get("type", "")).strip()
    ts = str(envelope.get("ts", "")).strip()
    payload = envelope.get("payload")

    if not event_id or not event_type or not ts or not isinstance(payload, dict):
        return ("rejected", "missing_required_fields")

    if db.event_exists(conn, event_id):
        return ("duplicated", None)

    now = now_iso()

    # 1. 心跳：更新设备状态表
    if event_type == "device.heartbeat":
        conn.execute(
            """
            INSERT INTO devices (
                device_id, mode, app_version, os_sdk, battery, charging, network,
                paused, outbox_pending, photo_pending, modules_json, last_heartbeat_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(device_id) DO UPDATE SET
                mode = excluded.mode,
                app_version = excluded.app_version,
                os_sdk = excluded.os_sdk,
                battery = excluded.battery,
                charging = excluded.charging,
                network = excluded.network,
                paused = excluded.paused,
                outbox_pending = excluded.outbox_pending,
                photo_pending = excluded.photo_pending,
                modules_json = excluded.modules_json,
                last_heartbeat_at = excluded.last_heartbeat_at,
                updated_at = excluded.updated_at
            """,
            (
                device_id,
                mode,
                payload.get("app_version"),
                payload.get("os_sdk"),
                payload.get("battery"),
                1 if payload.get("charging") else 0,
                payload.get("network"),
                1 if payload.get("paused") else 0,
                int(payload.get("outbox_pending") or 0),
                int(payload.get("photo_pending") or 0),
                json.dumps(payload.get("modules") or {}, ensure_ascii=False),
                ts,
                now,
            ),
        )
        db.insert_event(conn, event_id, device_id, event_type, ts, payload)
        return ("accepted", None)

    # 2. Wi-Fi 切换：翻译为地点标签，丢弃原始 SSID
    if event_type == "net.wifi":
        raw_ssid = payload.get("ssid")
        state = str(payload.get("state") or "connected")
        place = rules.wifi_map.get(str(raw_ssid), "other") if raw_ssid else "other"
        clean_payload = {"state": state, "place": place}
        db.insert_event(conn, event_id, device_id, event_type, ts, clean_payload)

        # 已知 Wi-Fi（home/office 等）直接同步产生 geo.enter / geo.leave，比 GPS 更准
        if place != "other":
            geo_type = "geo.enter" if state == "connected" else "geo.leave"
            geo_event_id = f"{event_id}:wifi_geo"
            db.insert_event(
                conn,
                geo_event_id,
                device_id,
                geo_type,
                ts,
                {"place": place, "source": "wifi"},
            )
            conn.execute(
                """
                INSERT INTO geo_state (device_id, place_id, inside, hits, updated_at)
                VALUES (?, ?, ?, 0, ?)
                ON CONFLICT(device_id, place_id) DO UPDATE SET
                    inside = excluded.inside, hits = 0, updated_at = excluded.updated_at
                """,
                (device_id, place, 1 if state == "connected" else 0, now),
            )
        return ("accepted", None)

    # 3. 蓝牙切换：翻译为设备标签，丢弃原始设备名
    if event_type == "bt.device":
        raw_name = payload.get("name")
        state = str(payload.get("state") or "connected")
        label = rules.bt_map.get(str(raw_name), "other") if raw_name else "other"
        if label == "other" and raw_name and str(raw_name) in rules.car_bt_names:
            label = "car"
        db.insert_event(
            conn, event_id, device_id, event_type, ts, {"state": state, "label": label}
        )
        return ("accepted", None)

    # 4. 低频定位点：计算地理围栏防抖后立刻销毁原始经纬度，绝不存库
    if event_type == "geo.point":
        try:
            lat = float(payload["lat"])
            lng = float(payload["lng"])
        except (KeyError, TypeError, ValueError):
            return ("rejected", "invalid_geo_point")

        _evaluate_geofences(db, conn, device_id, event_id, ts, lat, lng, rules.geofences)
        # 仅写入不含任何坐标的脱敏占位以保证 event_id 幂等去重
        db.insert_event(
            conn,
            event_id,
            device_id,
            "geo.point",
            ts,
            {"redacted": True, "moving": bool(payload.get("moving", False))},
        )
        return ("accepted", None)

    # 5. 停车位置：剥离蓝牙原名，仅保留 4 位小数坐标（保留 3 天，不主动推大模型）
    if event_type == "geo.parked":
        try:
            lat = round(float(payload["lat"]), 4)
            lng = round(float(payload["lng"]), 4)
        except (KeyError, TypeError, ValueError):
            return ("rejected", "invalid_geo_parked")
        db.insert_event(
            conn,
            event_id,
            device_id,
            event_type,
            ts,
            {
                "lat": lat,
                "lng": lng,
                "accuracy_m": payload.get("accuracy_m"),
                "provider": payload.get("provider"),
                "label": "car",
            },
        )
        return ("accepted", None)

    # 6. 日历快照：事务内全量覆盖该设备未来 7 天日程
    if event_type == "calendar.snapshot":
        events_list = payload.get("events")
        if not isinstance(events_list, list):
            return ("rejected", "invalid_calendar_events")
        conn.execute("DELETE FROM calendar_events WHERE device_id = ?", (device_id,))
        for item in events_list:
            if not isinstance(item, dict):
                continue
            inst_id = str(item.get("instance_id") or "").strip()
            title = str(item.get("title") or "").strip()
            start_ts = str(item.get("start") or "").strip()
            end_ts = str(item.get("end") or "").strip()
            if not inst_id or not start_ts:
                continue
            conn.execute(
                """
                INSERT OR REPLACE INTO calendar_events
                    (instance_id, device_id, title, start_ts, end_ts, all_day, location, calendar_name, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    f"{device_id}:{inst_id}",
                    device_id,
                    title,
                    start_ts,
                    end_ts or start_ts,
                    1 if item.get("all_day") else 0,
                    item.get("location"),
                    str(item.get("calendar_name") or ""),
                    now,
                ),
            )
        db.insert_event(
            conn,
            event_id,
            device_id,
            event_type,
            ts,
            {
                "range_start": payload.get("range_start"),
                "range_end": payload.get("range_end"),
                "count": len(events_list),
            },
        )
        return ("accepted", None)

    # 7. 白名单脱敏通知：二次验证码拦截 + 广告词过滤 + 10 分钟去重 → pending_notifications
    if event_type == "notify.raw":
        pkg = str(payload.get("package") or "").strip()
        app_name = str(payload.get("app") or pkg).strip()
        category_hint = str(payload.get("category_hint") or "other").strip()
        title = str(payload.get("title") or "").strip()[:100]
        text = str(payload.get("text") or "").strip()[:300]
        posted_at = str(payload.get("posted_at") or ts)

        # 短信本地严苛门控通道 vs 未过滤原始短信物理封死
        pkg_lower = pkg.lower()
        is_sms_filtered = (
            pkg_lower == _SMS_FILTERED_PKG and category_hint in _SMS_FILTERED_CATEGORIES
        )
        if is_sms_filtered:
            if not _passes_sms_filtered_guard(category_hint, title, text):
                db.insert_event(
                    conn,
                    event_id,
                    device_id,
                    "notify.dropped",
                    ts,
                    {"reason": "sms_filtered_blocked", "app": app_name},
                )
                return ("accepted", None)
            # 服务端再次脱敏兜底（防漏打码手机号/身份证/长数字），保留完整自然语言上下文
            title = _redact_sensitive_tokens(title)[:100]
            text = _redact_sensitive_tokens(text)[:300]
        elif pkg_lower in _SMS_BLOCKED_PKGS or "mms" in pkg_lower or "sms" in pkg_lower:
            db.insert_event(
                conn,
                event_id,
                device_id,
                "notify.dropped",
                ts,
                {"reason": "sms_blocked", "app": app_name},
            )
            return ("accepted", None)

        if _is_verification_code(title, text):
            db.insert_event(
                conn, event_id, device_id, "notify.dropped", ts, {"reason": "verification_code"}
            )
            return ("accepted", None)

        # 来自支付宝的通知强制通过服务端硬编码超窄取件/外卖/出行/充电宝防线，双保险守住隐私红线
        if pkg_lower in _RESTRICTED_PKGS or category_hint in {
            "parcel_restricted",
            "trip_restricted",
            "life_restricted",
        }:
            if not _passes_restricted_guard(title, text):
                db.insert_event(
                    conn,
                    event_id,
                    device_id,
                    "notify.dropped",
                    ts,
                    {"reason": "restricted_blocked", "app": app_name},
                )
                return ("accepted", None)

        # 外卖通道（含经 shopping 通道上报的淘宝闪购/美团外卖）过滤广告时排除“满减/红包/补贴”避免误杀正常订单
        is_takeout_like = category_hint in {"takeout", "sms_takeout", "sms_takeout_struct"} or (
            category_hint == "shopping"
            and any(k in f"{title} {text}" for k in _TAKEOUT_SUBJECT_KEYWORDS)
        )
        effective_ad_keywords = (
            [kw for kw in rules.ad_keywords if kw not in {"满减", "红包", "补贴"}]
            if is_takeout_like
            else rules.ad_keywords
        )
        if not is_sms_filtered and _is_advertisement(title, text, effective_ad_keywords):
            db.insert_event(
                conn,
                event_id,
                device_id,
                "notify.dropped",
                ts,
                {"reason": "advertisement", "app": app_name},
            )
            return ("accepted", None)

        dedupe_key = hashlib.sha256(f"{pkg}|{title}|{text}".encode("utf-8")).hexdigest()[:24]
        dedupe_minutes = 30 if pkg_lower in _RESTRICTED_PKGS else 10
        now_dt = datetime.now(CST)
        cutoff = (now_dt - timedelta(minutes=dedupe_minutes)).isoformat(timespec="seconds")
        # 防止旧版手机重连/重启反复重扫通知栏里的同一条历史通知（posted_at 完全一致）在 48 小时内重复入队
        exact_posted_cutoff = (now_dt - timedelta(hours=48)).isoformat(timespec="seconds")
        dup = conn.execute(
            """
            SELECT 1 FROM pending_notifications
            WHERE dedupe_key = ?
              AND (
                  created_at >= ?
                  OR (posted_at = ? AND created_at >= ?)
              )
            LIMIT 1
            """,
            (dedupe_key, cutoff, posted_at, exact_posted_cutoff),
        ).fetchone()
        if dup is None:
            conn.execute(
                """
                INSERT OR IGNORE INTO pending_notifications (
                    event_id, device_id, package_name, app_name, category_hint,
                    title, text, posted_at, dedupe_key, status, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?)
                """,
                (
                    event_id,
                    device_id,
                    pkg,
                    app_name,
                    category_hint,
                    title,
                    text,
                    posted_at,
                    dedupe_key,
                    now,
                ),
            )
        high_prio = (dup is None) and is_high_priority_notification(category_hint, title, text)
        db.insert_event(
            conn,
            event_id,
            device_id,
            event_type,
            ts,
            {
                "app": app_name,
                "category_hint": category_hint,
                "queued": dup is None,
                "high_priority": high_prio,
            },
        )
        return ("accepted", None)

    # 8. 亮/锁屏缓冲：写入 screen_transitions，供睡眠推算使用
    if event_type == "device.screen":
        transitions = payload.get("transitions")
        if isinstance(transitions, list):
            for item in transitions:
                if not isinstance(item, dict):
                    continue
                t_ts = str(item.get("ts") or "")
                t_state = str(item.get("state") or "")
                if t_ts and t_state in {"on", "off"}:
                    conn.execute(
                        """
                        INSERT OR IGNORE INTO screen_transitions (device_id, ts, state, local_date)
                        VALUES (?, ?, ?, ?)
                        """,
                        (device_id, t_ts, t_state, extract_local_date(t_ts)),
                    )
        db.insert_event(
            conn,
            event_id,
            device_id,
            event_type,
            ts,
            {"count": len(transitions) if isinstance(transitions, list) else 0},
        )
        return ("accepted", None)

    # 9. 每日首次解锁：记录事件并触发昨晚作息推算
    if event_type == "device.first_unlock":
        db.insert_event(conn, event_id, device_id, event_type, ts, payload)
        logical_date = str(payload.get("logical_date") or extract_local_date(ts))
        unlocked_at = str(payload.get("unlocked_at") or ts)
        _estimate_sleep(conn, device_id, logical_date, unlocked_at)
        return ("accepted", None)

    # 10. App 使用时长：按服务器分类表汇总类别时长
    if event_type == "usage.daily":
        local_date = str(payload.get("date") or extract_local_date(ts))
        total_min = int(payload.get("total_min") or 0)
        unlocks = int(payload.get("unlocks") or 0)
        by_category: dict[str, int] = {}
        for item in payload.get("by_package") or []:
            if not isinstance(item, dict):
                continue
            pkg = str(item.get("package") or "")
            mins = int(item.get("minutes") or 0)
            cat = rules.app_categories.get(pkg, "其他")
            by_category[cat] = by_category.get(cat, 0) + mins

        late_night_clean = []
        for seg in payload.get("late_night_sessions") or []:
            if not isinstance(seg, dict):
                continue
            pkg = str(seg.get("package") or "")
            late_night_clean.append(
                {
                    "start": seg.get("start"),
                    "end": seg.get("end"),
                    "category": rules.app_categories.get(pkg, "其他"),
                }
            )

        conn.execute(
            """
            INSERT INTO usage_daily (local_date, device_id, total_min, unlocks, by_category_json, late_night_json, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(local_date, device_id) DO UPDATE SET
                total_min = excluded.total_min,
                unlocks = excluded.unlocks,
                by_category_json = excluded.by_category_json,
                late_night_json = excluded.late_night_json,
                updated_at = excluded.updated_at
            """,
            (
                local_date,
                device_id,
                total_min,
                unlocks,
                json.dumps(by_category, ensure_ascii=False),
                json.dumps(late_night_clean, ensure_ascii=False),
                now,
            ),
        )
        db.insert_event(
            conn,
            event_id,
            device_id,
            event_type,
            ts,
            {"date": local_date, "total_min": total_min, "unlocks": unlocks, "by_category": by_category},
        )
        return ("accepted", None)

    # 11. 步数事件：校验人类生理合理上限，拦截旧版 App 或硬件传感器百万级跳变脏数据
    if event_type == "health.steps":
        is_mi_band = str(payload.get("source") or "").strip().lower() == "mi_band"
        try:
            day_total_raw = payload.get("day_total")
            if day_total_raw is None:
                day_total_raw = payload.get("today_steps")
            if day_total_raw is not None:
                dt_val = int(day_total_raw)
                if dt_val < 0 or dt_val > 150_000:
                    return ("rejected", "implausible_steps")
            steps_raw = payload.get("steps")
            if steps_raw is not None:
                st_val = int(steps_raw)
                max_single = 150_000 if is_mi_band else 80_000
                if st_val < 0 or st_val > max_single:
                    return ("rejected", "implausible_steps")
        except (ValueError, TypeError):
            return ("rejected", "invalid_steps")
        db.insert_event(conn, event_id, device_id, event_type, ts, payload)
        return ("accepted", None)

    # 12. 其余普通事件（device.battery / device.power / alarm.next / app.paused）直接落库
    db.insert_event(conn, event_id, device_id, event_type, ts, payload)
    return ("accepted", None)


def _evaluate_geofences(
    db: TenantDB,
    conn: sqlite3.Connection,
    device_id: str,
    event_id: str,
    ts: str,
    lat: float,
    lng: float,
    geofences: list[GeofencePlace],
) -> None:
    """基于连续 2 次防抖计算地理围栏进出状态。"""
    now = now_iso()
    for fence in geofences:
        dist = haversine_m(lat, lng, fence.lat, fence.lng)
        in_now = dist <= fence.radius_m
        row = conn.execute(
            "SELECT inside, hits FROM geo_state WHERE device_id = ? AND place_id = ?",
            (device_id, fence.id),
        ).fetchone()
        prev_inside = bool(row["inside"]) if row else False
        hits = int(row["hits"]) if row else 0

        if in_now == prev_inside:
            # 状态稳定，重置防抖计数
            conn.execute(
                """
                INSERT INTO geo_state (device_id, place_id, inside, hits, updated_at)
                VALUES (?, ?, ?, 0, ?)
                ON CONFLICT(device_id, place_id) DO UPDATE SET hits = 0, updated_at = excluded.updated_at
                """,
                (device_id, fence.id, 1 if prev_inside else 0, now),
            )
            continue

        hits += 1
        if hits >= 2:
            # 连续 2 次命中，正式翻转围栏状态并生成派生事件
            conn.execute(
                """
                INSERT INTO geo_state (device_id, place_id, inside, hits, updated_at)
                VALUES (?, ?, ?, 0, ?)
                ON CONFLICT(device_id, place_id) DO UPDATE SET
                    inside = excluded.inside, hits = 0, updated_at = excluded.updated_at
                """,
                (device_id, fence.id, 1 if in_now else 0, now),
            )
            geo_type = "geo.enter" if in_now else "geo.leave"
            db.insert_event(
                conn,
                f"{event_id}:geo:{fence.id}",
                device_id,
                geo_type,
                ts,
                {"place": fence.label, "place_id": fence.id, "source": "location"},
            )
        else:
            conn.execute(
                """
                INSERT INTO geo_state (device_id, place_id, inside, hits, updated_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(device_id, place_id) DO UPDATE SET
                    hits = excluded.hits, updated_at = excluded.updated_at
                """,
                (device_id, fence.id, 1 if prev_inside else 0, hits, now),
            )


def _estimate_sleep(
    conn: sqlite3.Connection, device_id: str, logical_date: str, wake_iso: str
) -> None:
    """结合昨晚 21:30 至今日首次解锁之间的亮锁屏序列推算睡眠时段。"""
    wake_dt = _parse_iso(wake_iso)
    if wake_dt is None:
        return
    window_start = (wake_dt - timedelta(hours=12)).isoformat(timespec="seconds")
    rows = conn.execute(
        """
        SELECT ts, state FROM screen_transitions
        WHERE device_id = ? AND ts >= ? AND ts <= ?
        ORDER BY ts ASC
        """,
        (device_id, window_start, wake_iso),
    ).fetchall()

    # 寻找最长的熄屏空窗作为主睡眠段
    best_start: datetime | None = None
    best_end: datetime | None = None
    best_min = 0
    interruptions = 0

    last_off: datetime | None = None
    for row in rows:
        dt = _parse_iso(row["ts"])
        if dt is None:
            continue
        if row["state"] == "off":
            last_off = dt
        elif row["state"] == "on" and last_off is not None:
            gap = int((dt - last_off).total_seconds() // 60)
            if gap > best_min:
                best_min = gap
                best_start = last_off
                best_end = dt
            elif 5 <= gap <= 45:
                interruptions += 1
            last_off = None

    # 若最后一次锁屏一直持续到首次解锁
    if last_off is not None:
        gap = int((wake_dt - last_off).total_seconds() // 60)
        if gap > best_min:
            best_min = gap
            best_start = last_off
            best_end = wake_dt

    if best_start is None or best_end is None or best_min < 120:
        return

    confidence = 0.75 if best_min >= 240 else 0.5
    conn.execute(
        """
        INSERT INTO sleep_estimates (
            local_date, device_id, sleep_at, wake_at, duration_min, interruptions, confidence, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(local_date) DO UPDATE SET
            device_id = excluded.device_id,
            sleep_at = excluded.sleep_at,
            wake_at = excluded.wake_at,
            duration_min = excluded.duration_min,
            interruptions = excluded.interruptions,
            confidence = excluded.confidence,
            updated_at = excluded.updated_at
        WHERE sleep_estimates.confidence <= excluded.confidence
        """,
        (
            logical_date,
            device_id,
            best_start.isoformat(timespec="seconds"),
            best_end.isoformat(timespec="seconds"),
            best_min,
            interruptions,
            confidence,
            now_iso(),
        ),
    )
