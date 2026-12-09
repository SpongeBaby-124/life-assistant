"""
小米运动健康（Mi Fitness / 小米云 hlth.io.mi.com）同步与扫码授权引擎（零第三方依赖，纯 Python 标准库）。

安全边界：
- 每个租户的真实 passToken / serviceToken / ssecurity 仅以 0600 权限保存在各自隔离目录下的
  `mi_health_secret.json` 文件中，绝不写入业务 SQLite，也绝不暴露给 Hermes 大模型或 la-cli。
- SQLite `mi_health_account` 仅保存脱敏账号 ID（如 26****89）、绑定状态与上次同步时间。
"""

from __future__ import annotations

import base64
import hashlib
import http.cookiejar
import json
import os
import socket
import struct
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Callable

from app.config import ConfigManager
from app.db import CST, TenantDB, now_iso

XIAOMI_PASSPORT_BASE = "https://account.xiaomi.com"
XIAOMI_HEALTH_DOMAINS = {
    "cn": "https://hlth.io.mi.com",
    "sg": "https://sg.hlth.io.mi.com",
    "de": "https://de.hlth.io.mi.com",
    "us": "https://us.hlth.io.mi.com",
}
MI_HEALTH_SID = "miothealth"
MI_UA = (
    "Mozilla/5.0 (Linux; Android 15; Xiaomi) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
)
MI_APP_UA = "APP/com.xiaomi.mihealth APPV/3.36.0"


class MiHealthError(Exception):
    """小米健康云端调用通用异常。"""


class MiHealthAuthExpiredError(MiHealthError):
    """小米账号登录态（passToken / serviceToken）已过期，需要重新授权。"""


# ---------- 纯 Python RC4-Drop1024 与小米协议签名 ----------


def generate_nonce(now_ms: int | None = None) -> str:
    """生成小米云协议要求的 12 字节 Base64 Nonce（8 字节随机 + 4 字节大端分钟戳）。"""
    ms = int(now_ms if now_ms is not None else time.time() * 1000)
    rand_bytes = os.urandom(8)
    minutes = int(ms // 60000)
    time_bytes = struct.pack(">I", minutes & 0xFFFFFFFF)
    return base64.b64encode(rand_bytes + time_bytes).decode("ascii")


def derive_signed_nonce(ssecurity: str, nonce: str) -> str:
    """派生会话密钥 signed_nonce = Base64(SHA256(b64decode(ssecurity) || b64decode(nonce)))。"""
    sec_bytes = base64.b64decode(ssecurity)
    nonce_bytes = base64.b64decode(nonce)
    digest = hashlib.sha256(sec_bytes + nonce_bytes).digest()
    return base64.b64encode(digest).decode("ascii")


def rc4_drop1024(key: bytes, data: bytes) -> bytes:
    """纯 Python 标准库实现 RC4-Drop1024（加密与解密互逆，零第三方密码学库依赖）。"""
    if not key:
        raise ValueError("RC4 key 不能为空")
    s = list(range(256))
    j = 0
    klen = len(key)
    for i in range(256):
        j = (j + s[i] + key[i % klen]) & 0xFF
        s[i], s[j] = s[j], s[i]

    # 丢弃前 1024 字节密钥流
    i = 0
    j = 0
    for _ in range(1024):
        i = (i + 1) & 0xFF
        j = (j + s[i]) & 0xFF
        s[i], s[j] = s[j], s[i]

    out = bytearray(len(data))
    for idx, b in enumerate(data):
        i = (i + 1) & 0xFF
        j = (j + s[i]) & 0xFF
        s[i], s[j] = s[j], s[i]
        out[idx] = b ^ s[(s[i] + s[j]) & 0xFF]
    return bytes(out)


def generate_enc_signature(
    method: str, path: str, params: dict[str, str], signed_nonce: str
) -> str:
    """计算小米接口 SHA-1 请求签名。"""
    parts = [method.upper(), path]
    for k in sorted(params.keys()):
        parts.append(f"{k}={params[k]}")
    parts.append(signed_nonce)
    digest = hashlib.sha1("&".join(parts).encode("utf-8")).digest()
    return base64.b64encode(digest).decode("ascii")


def build_encrypted_form(
    method: str,
    path: str,
    payload: dict[str, Any],
    ssecurity: str,
    nonce: str | None = None,
) -> tuple[dict[str, str], str]:
    """构造小米健康加密表单字段，返回 (form_params, signed_nonce)。"""
    actual_nonce = nonce or generate_nonce()
    signed_nonce = derive_signed_nonce(ssecurity, actual_nonce)
    key_bytes = base64.b64decode(signed_nonce)

    plain_data = json.dumps(payload, separators=(",", ":"), ensure_ascii=False)
    rc4_hash = generate_enc_signature(method, path, {"data": plain_data}, signed_nonce)

    enc_data = base64.b64encode(rc4_drop1024(key_bytes, plain_data.encode("utf-8"))).decode("ascii")
    enc_hash = base64.b64encode(rc4_drop1024(key_bytes, rc4_hash.encode("utf-8"))).decode("ascii")
    signature = generate_enc_signature(
        method, path, {"data": enc_data, "rc4_hash__": enc_hash}, signed_nonce
    )
    return (
        {
            "data": enc_data,
            "rc4_hash__": enc_hash,
            "signature": signature,
            "_nonce": actual_nonce,
        },
        signed_nonce,
    )


def decrypt_health_response(raw_text: str, signed_nonce: str) -> dict[str, Any]:
    """解密小米健康云端响应体（兼容直接返回明文 JSON 或 Base64-RC4-Drop1024 密文）。"""
    text = raw_text.strip()
    if text.startswith("{"):
        return json.loads(text)
    key_bytes = base64.b64decode(signed_nonce)
    decoded = base64.b64decode(text)
    plain = rc4_drop1024(key_bytes, decoded).decode("utf-8")
    return json.loads(plain)


def mask_user_id(user_id: str) -> str:
    """脱敏显示小米账号 ID（例如 2612345689 -> 26******89）。"""
    s = str(user_id or "").strip()
    if len(s) <= 4:
        return "*" * len(s)
    return f"{s[:2]}{'*' * max(2, len(s) - 4)}{s[-2:]}"


# ---------- 隔离密钥文件读写（仅 0600，严禁进 SQLite） ----------


def secret_file_path(cfg: ConfigManager, tenant: str) -> Path:
    return cfg.tenant_dir(tenant) / "mi_health_secret.json"


def load_secret(cfg: ConfigManager, tenant: str) -> dict[str, Any] | None:
    p = secret_file_path(cfg, tenant)
    if not p.exists():
        return None
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        if not isinstance(data, dict) or not data.get("user_id"):
            return None
        has_pass = bool(str(data.get("pass_token") or "").strip())
        has_session = bool(
            str(data.get("service_token") or "").strip()
            and str(data.get("ssecurity") or "").strip()
        )
        if has_pass or has_session:
            return data
    except Exception:
        return None
    return None


def save_secret(cfg: ConfigManager, tenant: str, secret: dict[str, Any]) -> None:
    p = secret_file_path(cfg, tenant)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(json.dumps(secret, ensure_ascii=False, indent=2), encoding="utf-8")
    try:
        os.chmod(p, 0o600)
    except OSError:
        pass


def delete_secret(cfg: ConfigManager, tenant: str) -> bool:
    p = secret_file_path(cfg, tenant)
    if p.exists():
        try:
            p.unlink()
            return True
        except OSError:
            return False
    return False


def update_account_meta(
    db: TenantDB,
    *,
    user_id: str = "",
    status: str = "unbound",
    region: str = "cn",
    last_sync_at: str | None = None,
    last_error: str = "",
) -> None:
    now = now_iso()
    masked = mask_user_id(user_id) if user_id else ""
    with db.connect() as conn:
        conn.execute(
            """
            INSERT INTO mi_health_account (
                id, mi_user_id_masked, region, status, last_sync_at, last_error, updated_at
            ) VALUES (1, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                mi_user_id_masked = CASE WHEN excluded.mi_user_id_masked != '' THEN excluded.mi_user_id_masked ELSE mi_health_account.mi_user_id_masked END,
                region = excluded.region,
                status = excluded.status,
                last_sync_at = COALESCE(excluded.last_sync_at, mi_health_account.last_sync_at),
                last_error = excluded.last_error,
                updated_at = excluded.updated_at
            """,
            (masked, region, status, last_sync_at, last_error[:200], now),
        )


def get_account_status(cfg: ConfigManager, db: TenantDB, tenant: str) -> dict[str, Any]:
    """返回不含任何敏感凭据的小米健康绑定与最新手环摘要状态。"""
    has_secret = load_secret(cfg, tenant) is not None
    with db.connect() as conn:
        acc = conn.execute("SELECT * FROM mi_health_account WHERE id = 1").fetchone()
        latest = conn.execute(
            "SELECT * FROM mi_health_daily ORDER BY local_date DESC LIMIT 1"
        ).fetchone()
    if acc is None:
        return {
            "bound": False,
            "status": "unbound",
            "mi_user_id_masked": "",
            "region": "cn",
            "last_sync_at": None,
            "last_error": "",
            "latest_daily": dict(latest) if latest else None,
        }
    status = str(acc["status"]) if has_secret else "unbound"
    return {
        "bound": status == "bound" and has_secret,
        "status": status,
        "mi_user_id_masked": str(acc["mi_user_id_masked"] or ""),
        "region": str(acc["region"] or "cn"),
        "last_sync_at": acc["last_sync_at"],
        "last_error": str(acc["last_error"] or ""),
        "latest_daily": dict(latest) if latest else None,
    }


# ---------- HTTP 工具与小米官方登录握手 ----------


def _strip_mi_prefix(raw: str) -> dict[str, Any]:
    s = raw.strip()
    if s.startswith("&&&START&&&"):
        s = s[len("&&&START&&&") :]
    return json.loads(s)


def _http_get_bytes(
    url: str, headers: dict[str, str] | None = None, timeout: float = 10.0
) -> tuple[bytes, dict[str, str]]:
    req_headers = {"User-Agent": MI_UA}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, headers=req_headers, method="GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read(), {k.lower(): v for k, v in resp.headers.items()}


def exchange_pass_token(
    user_id: str, pass_token: str, *, region: str = "cn", timeout: float = 12.0
) -> dict[str, Any]:
    """
    使用 userId + passToken 向小米官方换取 miothealth 的 serviceToken、cUserId 与 ssecurity。
    """
    uid = str(user_id).strip()
    pt = str(pass_token).strip()
    if not uid or not pt:
        raise MiHealthAuthExpiredError("userId 或 passToken 不能为空")

    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    cookie_header = f"userId={uid}; passToken={pt}"
    req = urllib.request.Request(
        f"{XIAOMI_PASSPORT_BASE}/pass/serviceLogin?sid={MI_HEALTH_SID}&_json=true",
        headers={"User-Agent": MI_UA, "Cookie": cookie_header},
    )
    try:
        with opener.open(req, timeout=timeout) as resp:
            data = _strip_mi_prefix(resp.read().decode("utf-8", errors="replace"))
    except Exception as exc:
        raise MiHealthError(f"连接小米账号服务失败：{exc}") from exc

    if int(data.get("code", -1)) != 0:
        raise MiHealthAuthExpiredError(
            f"小米登录态已失效或无效（code={data.get('code')} {data.get('desc', '')}）"
        )

    ssecurity = str(data.get("ssecurity") or "").strip()
    c_user_id = str(data.get("cUserId") or "").strip()
    location = str(data.get("location") or "").strip()
    new_pass_token = str(data.get("passToken") or pt).strip()
    resolved_uid = str(data.get("userId") or uid).strip()

    if not location or not ssecurity:
        raise MiHealthAuthExpiredError("小米返回缺少 location 或 ssecurity，请重新扫码授权")

    # 跟进 location 回调地址获取 hlth.io.mi.com 的 serviceToken Cookie
    loc_req = urllib.request.Request(location, headers={"User-Agent": MI_UA})
    set_cookie_headers: list[str] = []
    try:
        with opener.open(loc_req, timeout=timeout) as loc_resp:
            set_cookie_headers.extend(loc_resp.headers.get_all("Set-Cookie") or [])
    except urllib.error.HTTPError as exc:
        # 某些 STS 回调即便返回 302/404 也已在 Set-Cookie 中写入 serviceToken
        if exc.headers:
            set_cookie_headers.extend(exc.headers.get_all("Set-Cookie") or [])
        if exc.code >= 500:
            raise MiHealthError(f"换取小米健康服务票据失败（HTTP {exc.code}）") from exc
    except Exception as exc:
        raise MiHealthError(f"换取小米健康服务票据异常：{exc}") from exc

    service_token = ""
    for c in jar:
        if c.name == "serviceToken" and c.value:
            service_token = c.value
        elif c.name == "cUserId" and c.value and not c_user_id:
            c_user_id = c.value

    # 兜底解析原始 Set-Cookie 头，避免域/路径策略导致 CookieJar 漏提
    if not service_token or not c_user_id:
        for hdr in set_cookie_headers:
            first_pair = hdr.split(";", 1)[0].strip()
            if "=" not in first_pair:
                continue
            ck_name, ck_val = first_pair.split("=", 1)
            ck_name, ck_val = ck_name.strip(), ck_val.strip()
            if ck_name == "serviceToken" and ck_val and not service_token:
                service_token = ck_val
            elif ck_name == "cUserId" and ck_val and not c_user_id:
                c_user_id = ck_val

    if not service_token:
        raise MiHealthAuthExpiredError("未能获取小米健康 serviceToken，请重新登录授权")

    return {
        "user_id": resolved_uid,
        "c_user_id": c_user_id or resolved_uid,
        "pass_token": new_pass_token,
        "service_token": service_token,
        "ssecurity": ssecurity,
        "region": region,
        "updated_at": now_iso(),
    }


# ---------- 小米官方扫码登录会话管理器 ----------


@dataclass
class QrLoginSession:
    session_id: str
    tenant: str
    lp_url: str
    login_url: str
    qr_tips: str
    created_at: float
    expires_at: float


class MiQrLoginManager:
    """管理各租户的短期小米官方扫码登录会话（内存态，默认 5 分钟过期）。"""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._sessions: dict[str, QrLoginSession] = {}

    def _cleanup(self) -> None:
        now_t = time.time()
        expired = [k for k, v in self._sessions.items() if v.expires_at < now_t]
        for k in expired:
            self._sessions.pop(k, None)
        if len(self._sessions) > 30:
            oldest = sorted(self._sessions.items(), key=lambda kv: kv[1].created_at)[:10]
            for k, _ in oldest:
                self._sessions.pop(k, None)

    def start_session(self, tenant: str, *, qr_size: int = 280) -> dict[str, Any]:
        """向小米官方申请扫码登录票据并返回 Base64 二维码 PNG 及跳转链接。"""
        # 第 1 步：向 serviceLogin 获取官方合法 callback / qs / _sign / serviceParam
        init_bytes, _ = _http_get_bytes(
            f"{XIAOMI_PASSPORT_BASE}/pass/serviceLogin?sid={MI_HEALTH_SID}&_json=true",
            timeout=10.0,
        )
        init = _strip_mi_prefix(init_bytes.decode("utf-8", errors="replace"))
        callback = str(init.get("callback") or "")
        if not callback:
            raise MiHealthError("初始化小米登录会话失败：缺少 callback")

        # 第 2 步：请求 longPolling/loginUrl 拿到 qr PNG 地址与 lp 轮询地址
        params = {
            "_group": "DEFAULT",
            "_qrsize": str(max(180, min(420, int(qr_size)))),
            "qs": str(init.get("qs") or ""),
            "bizDeviceType": "",
            "callback": callback,
            "_hasLogo": "false",
            "theme": "",
            "sid": str(init.get("sid") or MI_HEALTH_SID),
            "serviceParam": str(init.get("serviceParam") or ""),
            "_locale": "zh_CN",
            "_sign": str(init.get("_sign") or ""),
            "dc": "",
        }
        qr_bytes, _ = _http_get_bytes(
            f"{XIAOMI_PASSPORT_BASE}/longPolling/loginUrl?{urllib.parse.urlencode(params)}",
            timeout=10.0,
        )
        qr_res = _strip_mi_prefix(qr_bytes.decode("utf-8", errors="replace"))
        if int(qr_res.get("code", -1)) != 0 or not qr_res.get("qr") or not qr_res.get("lp"):
            raise MiHealthError(
                f"生成小米扫码二维码失败（code={qr_res.get('code')} {qr_res.get('desc', '')}）"
            )

        # 第 3 步：服务端代理拉取官方 PNG 图片转 Base64，供手机端直接渲染（零第三方二维码库）
        png_bytes, _ = _http_get_bytes(str(qr_res["qr"]), timeout=10.0)
        qr_b64 = base64.b64encode(png_bytes).decode("ascii")

        timeout_sec = max(60, min(600, int(qr_res.get("timeout") or 300)))
        sid = uuid.uuid4().hex[:20]
        now_t = time.time()
        session = QrLoginSession(
            session_id=sid,
            tenant=tenant,
            lp_url=str(qr_res["lp"]),
            login_url=str(qr_res.get("loginUrl") or ""),
            qr_tips=str(
                qr_res.get("qrTips")
                or "请使用小米手机「设置 > 小米账号 > 扫一扫」扫码确认登录"
            ),
            created_at=now_t,
            expires_at=now_t + timeout_sec,
        )
        with self._lock:
            self._cleanup()
            self._sessions[sid] = session

        return {
            "ok": True,
            "session_id": sid,
            "qr_image_base64": qr_b64,
            "login_url": session.login_url,
            "qr_tips": session.qr_tips,
            "expires_in": timeout_sec,
        }

    def poll_session(
        self,
        cfg: ConfigManager,
        db: TenantDB,
        tenant: str,
        session_id: str,
        *,
        poll_timeout: float = 3.5,
    ) -> dict[str, Any]:
        """短超时轮询扫码状态；一旦用户确认立即换取并安全落盘凭据。"""
        with self._lock:
            self._cleanup()
            sess = self._sessions.get(session_id)

        if sess is None or sess.tenant != tenant:
            return {"status": "expired", "message": "二维码已过期，请刷新重试"}

        if time.time() >= sess.expires_at:
            with self._lock:
                self._sessions.pop(session_id, None)
            return {"status": "expired", "message": "二维码已过期，请刷新重试"}

        jar = http.cookiejar.CookieJar()
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
        req = urllib.request.Request(sess.lp_url, headers={"User-Agent": MI_UA})
        try:
            with opener.open(req, timeout=poll_timeout) as resp:
                data = _strip_mi_prefix(resp.read().decode("utf-8", errors="replace"))
        except (TimeoutError, socket.timeout, urllib.error.URLError) as exc:
            # 长轮询短超时属于正常“等待用户扫码”状态
            reason = getattr(exc, "reason", None)
            if isinstance(exc, (TimeoutError, socket.timeout)) or isinstance(reason, (TimeoutError, socket.timeout)):
                return {"status": "pending", "message": "等待扫码确认…"}
            return {"status": "pending", "message": "等待扫码确认…"}
        except Exception as exc:
            return {"status": "error", "message": f"轮询异常：{exc}"}

        code = int(data.get("code", -1))
        if code == 0:
            user_id = str(data.get("userId") or "").strip()
            pass_token = str(data.get("passToken") or "").strip()
            ssecurity = str(data.get("ssecurity") or "").strip()
            c_user_id = str(data.get("cUserId") or "").strip()
            location = str(data.get("location") or "").strip()

            # 补充从 CookieJar 提取可能返回的 passToken / userId
            for c in jar:
                if c.name == "passToken" and c.value and not pass_token:
                    pass_token = c.value
                elif c.name == "userId" and c.value and not user_id:
                    user_id = c.value

            # 若直接带 location + ssecurity，先跟进 location 拿 serviceToken
            service_token = ""
            if location:
                loc_headers: list[str] = []
                try:
                    with opener.open(
                        urllib.request.Request(location, headers={"User-Agent": MI_UA}),
                        timeout=10.0,
                    ) as loc_resp:
                        loc_headers.extend(loc_resp.headers.get_all("Set-Cookie") or [])
                except urllib.error.HTTPError as exc:
                    if exc.headers:
                        loc_headers.extend(exc.headers.get_all("Set-Cookie") or [])
                except Exception:
                    pass
                for c in jar:
                    if c.name == "serviceToken" and c.value:
                        service_token = c.value
                    elif c.name == "cUserId" and c.value and not c_user_id:
                        c_user_id = c.value
                if not service_token or not c_user_id:
                    for hdr in loc_headers:
                        first_pair = hdr.split(";", 1)[0].strip()
                        if "=" not in first_pair:
                            continue
                        ck_name, ck_val = first_pair.split("=", 1)
                        ck_name, ck_val = ck_name.strip(), ck_val.strip()
                        if ck_name == "serviceToken" and ck_val and not service_token:
                            service_token = ck_val
                        elif ck_name == "cUserId" and ck_val and not c_user_id:
                            c_user_id = ck_val

            # 若缺少任一会话字段，使用 passToken 标准换票补全
            if user_id and pass_token and (not service_token or not ssecurity):
                secret = exchange_pass_token(user_id, pass_token)
            elif user_id and service_token and ssecurity:
                secret = {
                    "user_id": user_id,
                    "c_user_id": c_user_id or user_id,
                    "pass_token": pass_token,
                    "service_token": service_token,
                    "ssecurity": ssecurity,
                    "region": "cn",
                    "updated_at": now_iso(),
                }
            else:
                return {"status": "error", "message": "扫码已通过但未获取到完整令牌，请改用官网直登或重试"}

            save_secret(cfg, tenant, secret)
            update_account_meta(db, user_id=secret["user_id"], status="bound", region="cn", last_error="")
            with self._lock:
                self._sessions.pop(session_id, None)

            # 首次绑定成功后立刻同步最近 3 天手环数据（同步失败不影响绑定结果）
            sync_info = None
            try:
                sync_info = sync_tenant_mi_health(cfg, db, tenant, days=3)
            except Exception:
                pass

            return {
                "status": "success",
                "message": "小米运动健康已成功绑定！",
                "mi_user_id_masked": mask_user_id(secret["user_id"]),
                "synced_days": sync_info.get("synced_days", 0) if isinstance(sync_info, dict) else 0,
            }

        if code in {70022, 87001}:
            with self._lock:
                self._sessions.pop(session_id, None)
            return {"status": "expired", "message": "二维码已过期，请刷新重试"}

        return {"status": "pending", "message": "等待扫码确认…"}


# ---------- 手环云端数据拉取与聚合 ----------


def _post_encrypted_health(
    secret: dict[str, Any],
    path: str,
    payload: dict[str, Any],
    *,
    timeout: float = 15.0,
) -> dict[str, Any]:
    region = str(secret.get("region") or "cn")
    base = XIAOMI_HEALTH_DOMAINS.get(region, XIAOMI_HEALTH_DOMAINS["cn"])
    form_params, signed_nonce = build_encrypted_form("POST", path, payload, str(secret["ssecurity"]))
    encoded_body = urllib.parse.urlencode(form_params).encode("utf-8")
    cookie = (
        f"cUserId={secret.get('c_user_id') or secret['user_id']}; "
        f"userId={secret['user_id']}; "
        f"serviceToken={secret['service_token']}; "
        f"locale=zh_cn"
    )
    req = urllib.request.Request(
        f"{base}{path}",
        data=encoded_body,
        headers={
            "User-Agent": MI_APP_UA,
            "Content-Type": "application/x-www-form-urlencoded",
            "Cookie": cookie,
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
    except urllib.error.HTTPError as exc:
        if exc.code in {401, 403}:
            raise MiHealthAuthExpiredError(f"小米健康接口鉴权失败（HTTP {exc.code}）") from exc
        raise MiHealthError(f"小米健康接口请求失败（HTTP {exc.code}）") from exc
    except Exception as exc:
        raise MiHealthError(f"连接小米健康云端失败：{exc}") from exc

    parsed = decrypt_health_response(raw, signed_nonce)
    code = parsed.get("code")
    if code is not None and int(code) != 0:
        if int(code) in {401, 403, -2, -3, 10001}:
            raise MiHealthAuthExpiredError(f"小米健康会话过期（code={code}）")
        raise MiHealthError(f"小米健康接口返回错误（code={code} {parsed.get('message', '')}）")
    return parsed.get("result") if isinstance(parsed.get("result"), dict) else parsed


def _parse_entry_value(entry: dict[str, Any]) -> dict[str, Any] | None:
    val = entry.get("value")
    if isinstance(val, dict):
        return val
    if isinstance(val, str):
        try:
            obj = json.loads(val)
            return obj if isinstance(obj, dict) else None
        except ValueError:
            return None
    return None


def _ts_to_cst(ts_val: Any) -> datetime | None:
    if ts_val is None:
        return None
    try:
        num = float(ts_val)
        if num > 10_000_000_000:  # 毫秒时间戳兼容
            num /= 1000.0
        return datetime.fromtimestamp(num, tz=CST)
    except (ValueError, TypeError, OSError):
        return None


def aggregate_fitness_records(
    *,
    sleep_entries: list[dict[str, Any]],
    hr_entries: list[dict[str, Any]],
    step_entries: list[dict[str, Any]],
    spo2_entries: list[dict[str, Any]],
    stress_entries: list[dict[str, Any]],
    sport_entries: list[dict[str, Any]] | None = None,
) -> dict[str, dict[str, Any]]:
    """
    将小米云端原始条目按东八区本地日期聚合为 mi_health_daily 记录字典（纯逻辑，便于单测）。
    主睡眠（>=120 分钟）归档至醒来日 local_date，与 sleep_estimates 保持一致。
    """
    daily: dict[str, dict[str, Any]] = {}

    def _bucket(day_str: str) -> dict[str, Any]:
        if day_str not in daily:
            daily[day_str] = {
                "local_date": day_str,
                "sleep_at": None,
                "wake_at": None,
                "sleep_duration_min": None,
                "deep_sleep_min": None,
                "light_sleep_min": None,
                "rem_sleep_min": None,
                "awake_min": None,
                "nap_min": 0,
                "sleep_score": None,
                "resting_hr": None,
                "hr_values": [],
                "spo2_values": [],
                "stress_values": [],
                "steps": None,
                "calories": None,
                "workouts": [],
            }
        return daily[day_str]

    # 1) 睡眠聚合
    for entry in sleep_entries:
        val = _parse_entry_value(entry)
        if not val:
            continue
        bed_dt = _ts_to_cst(val.get("bedtime") or val.get("start_time") or entry.get("time"))
        wake_dt = _ts_to_cst(val.get("wake_up_time") or val.get("end_time"))
        dur_raw = val.get("duration") or val.get("sleep_duration") or val.get("total_duration")
        dur_min = None
        if dur_raw is not None:
            try:
                dur_int = int(dur_raw)
                dur_min = dur_int // 60 if dur_int > 1500 else dur_int
            except (ValueError, TypeError):
                pass
        if dur_min is None and bed_dt and wake_dt and wake_dt > bed_dt:
            dur_min = int((wake_dt - bed_dt).total_seconds() // 60)
        if not dur_min or dur_min <= 0:
            continue

        day_dt = wake_dt or bed_dt
        if day_dt is None:
            continue
        b = _bucket(day_dt.strftime("%Y-%m-%d"))

        # 午睡（< 120 分钟且在白天）
        if dur_min < 120 and bed_dt and 11 <= bed_dt.hour <= 17:
            b["nap_min"] = int(b["nap_min"] or 0) + dur_min
            continue

        # 主睡眠：同日保留时长最长/更完整的一条
        prev_dur = b.get("sleep_duration_min") or 0
        if dur_min >= prev_dur:
            b["sleep_at"] = bed_dt.isoformat(timespec="seconds") if bed_dt else None
            b["wake_at"] = wake_dt.isoformat(timespec="seconds") if wake_dt else None
            b["sleep_duration_min"] = dur_min

            def _opt_min(k1: str, k2: str = "") -> int | None:
                raw_v = val.get(k1)
                if raw_v is None and k2:
                    raw_v = val.get(k2)
                if raw_v is None:
                    return None
                try:
                    n = int(raw_v)
                    return n // 60 if n > 1500 else n
                except (ValueError, TypeError):
                    return None

            b["deep_sleep_min"] = _opt_min("sleep_deep_duration", "deep_duration")
            b["light_sleep_min"] = _opt_min("sleep_light_duration", "light_duration")
            b["rem_sleep_min"] = _opt_min("sleep_rem_duration", "rem_duration")
            b["awake_min"] = _opt_min("sleep_awake_duration", "awake_duration")
            score = val.get("sleep_score") or val.get("score")
            if score is not None:
                try:
                    b["sleep_score"] = int(score)
                except (ValueError, TypeError):
                    pass

    # 2) 心率聚合
    for entry in hr_entries:
        val = _parse_entry_value(entry)
        if not val:
            continue
        dt = _ts_to_cst(val.get("time") or entry.get("time"))
        if not dt:
            continue
        b = _bucket(dt.strftime("%Y-%m-%d"))
        for k in ("bpm", "heart_rate", "avg_hr"):
            if val.get(k) is not None:
                try:
                    bpm = int(val[k])
                    if 30 <= bpm <= 230:
                        b["hr_values"].append(bpm)
                except (ValueError, TypeError):
                    pass
        if val.get("resting_hr") is not None or val.get("rest_hr") is not None:
            try:
                rhr = int(val.get("resting_hr") or val.get("rest_hr"))
                if 30 <= rhr <= 150:
                    b["resting_hr"] = rhr
            except (ValueError, TypeError):
                pass

    # 3) 步数与卡路里聚合（兼容日汇总条目与分时条目，分时记录按同日累加求和）
    step_sums: dict[str, int] = {}
    step_max_single: dict[str, int] = {}
    cal_sums: dict[str, int] = {}
    cal_max_single: dict[str, int] = {}
    for entry in step_entries:
        val = _parse_entry_value(entry)
        if not val:
            continue
        dt = _ts_to_cst(val.get("time") or entry.get("time"))
        if not dt:
            continue
        day_str = dt.strftime("%Y-%m-%d")
        b = _bucket(day_str)
        st = val.get("steps") if val.get("steps") is not None else val.get("step")
        if st is not None:
            try:
                st_int = int(st)
                if st_int >= 0:
                    if val.get("is_daily_total") or st_int > step_max_single.get(day_str, 0):
                        step_max_single[day_str] = max(step_max_single.get(day_str, 0), st_int)
                    step_sums[day_str] = step_sums.get(day_str, 0) + st_int
            except (ValueError, TypeError):
                pass
        cal = val.get("calories") if val.get("calories") is not None else val.get("calorie")
        if cal is not None:
            try:
                c_int = int(cal)
                if 0 <= c_int <= 15_000:
                    if val.get("is_daily_total") or c_int > cal_max_single.get(day_str, 0):
                        cal_max_single[day_str] = max(cal_max_single.get(day_str, 0), c_int)
                    cal_sums[day_str] = cal_sums.get(day_str, 0) + c_int
            except (ValueError, TypeError):
                pass

    for day_str, b in daily.items():
        # 若有多条细分记录则累加；若仅单条日汇总则直接等于单条值
        if day_str in step_sums:
            b["steps"] = step_sums[day_str] if step_sums[day_str] >= step_max_single.get(day_str, 0) else step_max_single[day_str]
        if day_str in cal_sums:
            total_cal = cal_sums[day_str] if cal_sums[day_str] >= cal_max_single.get(day_str, 0) else cal_max_single[day_str]
            b["calories"] = min(total_cal, 15_000)

    # 4) 血氧聚合
    for entry in spo2_entries:
        val = _parse_entry_value(entry)
        if not val:
            continue
        dt = _ts_to_cst(val.get("time") or entry.get("time"))
        if not dt:
            continue
        b = _bucket(dt.strftime("%Y-%m-%d"))
        sp = val.get("spo2") if val.get("spo2") is not None else val.get("value")
        if sp is not None:
            try:
                v = int(sp)
                if 70 <= v <= 100:
                    b["spo2_values"].append(v)
            except (ValueError, TypeError):
                pass

    # 5) 压力聚合
    for entry in stress_entries:
        val = _parse_entry_value(entry)
        if not val:
            continue
        dt = _ts_to_cst(val.get("time") or entry.get("time"))
        if not dt:
            continue
        b = _bucket(dt.strftime("%Y-%m-%d"))
        sv = val.get("stress") if val.get("stress") is not None else val.get("value")
        if sv is not None:
            try:
                v = int(sv)
                if 1 <= v <= 100:
                    b["stress_values"].append(v)
            except (ValueError, TypeError):
                pass

    # 6) 运动记录聚合
    for entry in sport_entries or []:
        val = _parse_entry_value(entry) or entry
        dt = _ts_to_cst(val.get("start_time") or val.get("time") or entry.get("time"))
        if not dt:
            continue
        b = _bucket(dt.strftime("%Y-%m-%d"))
        b["workouts"].append(
            {
                "category": str(val.get("category") or val.get("sport_type") or "运动"),
                "start_at": dt.isoformat(timespec="seconds"),
                "duration_min": int(val.get("duration") or 0) // 60
                if int(val.get("duration") or 0) > 300
                else int(val.get("duration") or 0),
                "distance_m": val.get("distance"),
                "calories": val.get("calories"),
            }
        )

    # 汇总统计值
    result: dict[str, dict[str, Any]] = {}
    for day_str, b in daily.items():
        hrs = b.pop("hr_values")
        spo2s = b.pop("spo2_values")
        stresses = b.pop("stress_values")
        workouts = b.pop("workouts")
        b["hr_avg"] = int(round(sum(hrs) / len(hrs))) if hrs else None
        b["hr_min"] = min(hrs) if hrs else None
        b["hr_max"] = max(hrs) if hrs else None
        if b["resting_hr"] is None and hrs:
            # 若接口未单列静息心率，以当日最低 10% 分位作为近似静息心率
            sorted_hrs = sorted(hrs)
            b["resting_hr"] = sorted_hrs[max(0, len(sorted_hrs) // 10)]
        b["spo2_avg"] = int(round(sum(spo2s) / len(spo2s))) if spo2s else None
        b["spo2_min"] = min(spo2s) if spo2s else None
        b["stress_avg"] = int(round(sum(stresses) / len(stresses))) if stresses else None
        b["workouts_json"] = json.dumps(workouts[:10], ensure_ascii=False)
        result[day_str] = b

    return result


def persist_daily_records(db: TenantDB, aggregated: dict[str, dict[str, Any]]) -> int:
    """将聚合后的小米手环日数据写入 mi_health_daily，并高置信度融合入 sleep_estimates 与步数事件。"""
    now = now_iso()
    count = 0
    with db.connect() as conn:
        for day_str, rec in sorted(aggregated.items()):
            conn.execute(
                """
                INSERT INTO mi_health_daily (
                    local_date, sleep_at, wake_at, sleep_duration_min, deep_sleep_min,
                    light_sleep_min, rem_sleep_min, awake_min, nap_min, sleep_score,
                    resting_hr, hr_avg, hr_min, hr_max, spo2_avg, spo2_min, stress_avg,
                    steps, calories, workouts_json, synced_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(local_date) DO UPDATE SET
                    sleep_at = COALESCE(excluded.sleep_at, mi_health_daily.sleep_at),
                    wake_at = COALESCE(excluded.wake_at, mi_health_daily.wake_at),
                    sleep_duration_min = COALESCE(excluded.sleep_duration_min, mi_health_daily.sleep_duration_min),
                    deep_sleep_min = COALESCE(excluded.deep_sleep_min, mi_health_daily.deep_sleep_min),
                    light_sleep_min = COALESCE(excluded.light_sleep_min, mi_health_daily.light_sleep_min),
                    rem_sleep_min = COALESCE(excluded.rem_sleep_min, mi_health_daily.rem_sleep_min),
                    awake_min = COALESCE(excluded.awake_min, mi_health_daily.awake_min),
                    nap_min = COALESCE(excluded.nap_min, mi_health_daily.nap_min),
                    sleep_score = COALESCE(excluded.sleep_score, mi_health_daily.sleep_score),
                    resting_hr = COALESCE(excluded.resting_hr, mi_health_daily.resting_hr),
                    hr_avg = COALESCE(excluded.hr_avg, mi_health_daily.hr_avg),
                    hr_min = COALESCE(excluded.hr_min, mi_health_daily.hr_min),
                    hr_max = COALESCE(excluded.hr_max, mi_health_daily.hr_max),
                    spo2_avg = COALESCE(excluded.spo2_avg, mi_health_daily.spo2_avg),
                    spo2_min = COALESCE(excluded.spo2_min, mi_health_daily.spo2_min),
                    stress_avg = COALESCE(excluded.stress_avg, mi_health_daily.stress_avg),
                    steps = CASE
                        WHEN excluded.steps IS NOT NULL AND (mi_health_daily.steps IS NULL OR excluded.steps >= mi_health_daily.steps)
                        THEN excluded.steps ELSE mi_health_daily.steps END,
                    calories = COALESCE(excluded.calories, mi_health_daily.calories),
                    workouts_json = CASE WHEN excluded.workouts_json != '[]' THEN excluded.workouts_json ELSE mi_health_daily.workouts_json END,
                    synced_at = excluded.synced_at
                """,
                (
                    day_str,
                    rec.get("sleep_at"),
                    rec.get("wake_at"),
                    rec.get("sleep_duration_min"),
                    rec.get("deep_sleep_min"),
                    rec.get("light_sleep_min"),
                    rec.get("rem_sleep_min"),
                    rec.get("awake_min"),
                    rec.get("nap_min"),
                    rec.get("sleep_score"),
                    rec.get("resting_hr"),
                    rec.get("hr_avg"),
                    rec.get("hr_min"),
                    rec.get("hr_max"),
                    rec.get("spo2_avg"),
                    rec.get("spo2_min"),
                    rec.get("stress_avg"),
                    rec.get("steps"),
                    rec.get("calories"),
                    rec.get("workouts_json", "[]"),
                    now,
                ),
            )
            # 手环实测睡眠以高置信度 0.95 覆写 sleep_estimates（高于手机亮锁屏推算的 0.50/0.75）
            if rec.get("sleep_duration_min") and rec.get("sleep_at") and rec.get("wake_at"):
                conn.execute(
                    """
                    INSERT INTO sleep_estimates (
                        local_date, device_id, sleep_at, wake_at, duration_min, interruptions, confidence, updated_at
                    ) VALUES (?, 'mi-band', ?, ?, ?, 0, 0.95, ?)
                    ON CONFLICT(local_date) DO UPDATE SET
                        device_id = 'mi-band',
                        sleep_at = excluded.sleep_at,
                        wake_at = excluded.wake_at,
                        duration_min = excluded.duration_min,
                        confidence = 0.95,
                        updated_at = excluded.updated_at
                    """,
                    (
                        day_str,
                        rec["sleep_at"],
                        rec["wake_at"],
                        int(rec["sleep_duration_min"]),
                        now,
                    ),
                )
            # 手环实测步数写入 events（同日覆盖最新值），与 compute_routine_baseline 无缝融合取最大值
            if rec.get("steps") is not None and int(rec["steps"]) > 0:
                ev_id = f"mi-band:steps:{day_str}"
                ts_val = f"{day_str}T23:59:00+08:00"
                conn.execute(
                    """
                    INSERT OR REPLACE INTO events
                        (event_id, device_id, type, ts, local_date, payload_json, created_at)
                    VALUES (?, 'mi-band', 'health.steps', ?, ?, ?, ?)
                    """,
                    (
                        ev_id,
                        ts_val,
                        day_str,
                        json.dumps(
                            {
                                "steps": int(rec["steps"]),
                                "day_total": int(rec["steps"]),
                                "calories": rec.get("calories"),
                                "source": "mi_band",
                            },
                            ensure_ascii=False,
                        ),
                        now,
                    ),
                )
            count += 1
    return count


def _fetch_metric_paged(
    secret: dict[str, Any],
    key: str,
    start_ts: int,
    end_ts: int,
    *,
    post_fn: Callable[[dict[str, Any], str, dict[str, Any]], dict[str, Any]] = _post_encrypted_health,
) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    next_key: str | None = None
    for _ in range(5):
        payload: dict[str, Any] = {
            "start_time": start_ts,
            "end_time": end_ts,
            "key": key,
        }
        if next_key:
            payload["next_key"] = next_key
        res = post_fn(secret, "/app/v1/data/get_fitness_data_by_time", payload)
        batch = res.get("data_list") or res.get("list") or []
        if isinstance(batch, list):
            items.extend(x for x in batch if isinstance(x, dict))
        if not res.get("has_more") or not res.get("next_key"):
            break
        next_key = str(res["next_key"])
    return items


def sync_tenant_mi_health(
    cfg: ConfigManager,
    db: TenantDB,
    tenant: str,
    *,
    days: int = 3,
    now: datetime | None = None,
    post_fn: Callable[[dict[str, Any], str, dict[str, Any]], dict[str, Any]] = _post_encrypted_health,
    exchange_fn: Callable[..., dict[str, Any]] = exchange_pass_token,
) -> dict[str, Any]:
    """
    从小米云端同步指定租户近 days 天的手环健康数据：
    - 未绑定时静默返回 skipped；
    - serviceToken 过期时自动尝试用 passToken 静默续签一次；
    - passToken 彻底失效时标记 account.status = 'expired'（由 check alerts 在 QQ 提醒续期）。
    """
    secret = load_secret(cfg, tenant)
    if secret is None:
        return {"ok": True, "skipped": True, "reason": "unbound", "synced_days": 0}

    cur = now or datetime.now(CST)
    end_ts = int(cur.timestamp())
    start_ts = int((cur - timedelta(days=max(1, min(14, days)))).timestamp())

    def _pull_all(active_secret: dict[str, Any]) -> dict[str, dict[str, Any]]:
        sleep_entries = _fetch_metric_paged(active_secret, "sleep", start_ts, end_ts, post_fn=post_fn)
        hr_entries = _fetch_metric_paged(active_secret, "heart_rate", start_ts, end_ts, post_fn=post_fn)
        step_entries = _fetch_metric_paged(active_secret, "steps", start_ts, end_ts, post_fn=post_fn)
        spo2_entries: list[dict[str, Any]] = []
        stress_entries: list[dict[str, Any]] = []
        sport_entries: list[dict[str, Any]] = []
        for metric_key, target in (("spo2", spo2_entries), ("stress", stress_entries)):
            try:
                target.extend(_fetch_metric_paged(active_secret, metric_key, start_ts, end_ts, post_fn=post_fn))
            except MiHealthAuthExpiredError:
                raise
            except Exception:
                pass
        try:
            sp_res = post_fn(
                active_secret,
                "/app/v1/data/get_sport_records_by_time",
                {"start_time": start_ts, "end_time": end_ts},
            )
            sp_list = sp_res.get("sport_records") or sp_res.get("data_list") or []
            if isinstance(sp_list, list):
                sport_entries.extend(x for x in sp_list if isinstance(x, dict))
        except MiHealthAuthExpiredError:
            raise
        except Exception:
            pass
        return aggregate_fitness_records(
            sleep_entries=sleep_entries,
            hr_entries=hr_entries,
            step_entries=step_entries,
            spo2_entries=spo2_entries,
            stress_entries=stress_entries,
            sport_entries=sport_entries,
        )

    try:
        aggregated = _pull_all(secret)
    except MiHealthAuthExpiredError as first_exp:
        # 尝试用 passToken 自动静默续签 serviceToken 一次
        if not str(secret.get("pass_token") or "").strip():
            update_account_meta(
                db,
                user_id=str(secret.get("user_id") or ""),
                status="expired",
                region=str(secret.get("region") or "cn"),
                last_error=str(first_exp),
            )
            return {"ok": False, "expired": True, "error": str(first_exp), "synced_days": 0}
        try:
            refreshed = exchange_fn(
                secret["user_id"], secret["pass_token"], region=secret.get("region", "cn")
            )
            save_secret(cfg, tenant, refreshed)
            secret = refreshed
            aggregated = _pull_all(secret)
        except MiHealthAuthExpiredError as exp_err:
            update_account_meta(
                db,
                user_id=str(secret.get("user_id") or ""),
                status="expired",
                region=str(secret.get("region") or "cn"),
                last_error=str(exp_err),
            )
            return {"ok": False, "expired": True, "error": str(exp_err), "synced_days": 0}
        except Exception as err:
            update_account_meta(
                db,
                user_id=str(secret.get("user_id") or ""),
                status="bound",
                region=str(secret.get("region") or "cn"),
                last_error=str(err),
            )
            return {"ok": False, "expired": False, "error": str(err), "synced_days": 0}
    except Exception as err:
        update_account_meta(
            db,
            user_id=str(secret.get("user_id") or ""),
            status="bound",
            region=str(secret.get("region") or "cn"),
            last_error=str(err),
        )
        return {"ok": False, "expired": False, "error": str(err), "synced_days": 0}

    synced_days = persist_daily_records(db, aggregated)
    sync_ts = cur.isoformat(timespec="seconds")
    update_account_meta(
        db,
        user_id=str(secret.get("user_id") or ""),
        status="bound",
        region=str(secret.get("region") or "cn"),
        last_sync_at=sync_ts,
        last_error="",
    )
    return {
        "ok": True,
        "skipped": False,
        "synced_days": synced_days,
        "last_sync_at": sync_ts,
        "dates": sorted(aggregated.keys()),
    }
