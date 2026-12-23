#!/usr/bin/env python3
"""
car_client.py — 领克车机远程 MCP 统一会话客户端（纯 Python 3.13 标准库，零外部依赖）

支持两种连接模式：
1. 自定义公网转发模式 (relay):
   - POST <relay_url>/api/pair/claim
   - POST <relay_url>/api/sessions/<sessionId>/rpc  (Authorization: Bearer <sessionToken>)
   - POST <relay_url>/api/sessions/<sessionId>/disconnect
2. 局域网直连模式 (lan，含 adb forward tcp:18753 tcp:18753):
   - POST <lan_url>/pair/claim
   - POST <lan_url>/rpc  (Authorization: Bearer <sessionToken>)
   - POST <lan_url>/session/disconnect

并内置分片文件推拉（push_file / pull_file）、URL 规范化、环境变量默认配置初始化与会话状态导出/恢复。
"""

from __future__ import annotations

import base64
import json
import os
import re
import ssl
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Optional

DEFAULT_LAN_URL = "http://127.0.0.1:18753"
DEFAULT_CLIENT_NAME = "AI-MCP"
DEFAULT_CHUNK_SIZE = 262144  # 256 KiB
MAX_SLOTS = 8
SLOT_NAME_RE = re.compile(r"^[a-zA-Z0-9_-]{1,32}$")
STATE_FILE_VERSION = 2
DEFAULT_STATE_DIR_NAME = ".jimu-car-remote"
DEFAULT_STATE_FILE_NAME = "sessions.json"
LEGACY_STATE_FILE_NAME = "session.json"


class CarClientError(Exception):
    """车机客户端通用错误，包含机器可读错误码与 HTTP 状态码。"""

    def __init__(
        self,
        message: str,
        code: str = "client_error",
        status_code: Optional[int] = None,
        details: Any = None,
    ) -> None:
        super().__init__(message)
        self.message = message
        self.code = code
        self.status_code = status_code
        self.details = details

    def to_dict(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "code": self.code,
            "message": self.message,
        }
        if self.status_code is not None:
            out["statusCode"] = self.status_code
        if self.details is not None:
            out["details"] = self.details
        return out


class CarNotPairedError(CarClientError):
    """尚未配对车机时调用需要会话的操作。"""

    def __init__(self, message: Optional[str] = None) -> None:
        super().__init__(
            message
            or (
                "尚未连接到车机（未配对）。请先让用户在车机端「积木下载器 → 远程 MCP」页面启动服务，"
                "获取屏幕上显示的 8 位一次性配对码，然后调用 car_pair(slot=..., pair_code=...) 建立连接。\n"
                "Not paired to car yet. Please ask the user for the 8-character one-time pair code "
                "on the car screen and call car_pair(slot=..., pair_code=...) first."
            ),
            code="not_paired",
        )


def normalize_slot_name(raw_slot: str) -> str:
    """校验并规范化槽名（1~32 位字母数字/下划线/横杠）。"""
    slot = (raw_slot or "").strip()
    if not SLOT_NAME_RE.match(slot):
        raise CarClientError(
            f"无效的 slot={raw_slot!r}：须匹配 ^[a-zA-Z0-9_-]{{1,32}}$（如 dcy11、car2）。",
            code="invalid_slot",
        )
    return slot


def default_state_file_path() -> Path:
    """stdio 模式默认多槽状态文件路径。"""
    return Path.home() / DEFAULT_STATE_DIR_NAME / DEFAULT_STATE_FILE_NAME


def legacy_state_file_path() -> Path:
    """旧版单会话状态文件路径（仅用于启动迁移）。"""
    return Path.home() / DEFAULT_STATE_DIR_NAME / LEGACY_STATE_FILE_NAME


class CarSessionExpiredError(CarClientError):
    """远程会话已过期、被车机主动断开或令牌已失效。"""

    def __init__(
        self,
        message: Optional[str] = None,
        status_code: Optional[int] = 410,
        details: Any = None,
    ) -> None:
        super().__init__(
            message
            or (
                "当前车机远程会话已失效或已被车机端断开，本地会话状态已清理。"
                "请让用户在车机屏幕确认新的 8 位配对码后重新调用 car_pair。\n"
                "Car session expired or disconnected. Local session cleared; call car_pair with a fresh code."
            ),
            code="session_expired",
            status_code=status_code,
            details=details,
        )


def normalize_relay_url(raw_url: str) -> str:
    """
    将用户填写的 Relay 地址规范为 HTTP(S) 基址：
    - wss:// -> https://
    - ws://  -> http://
    - 无协议头时：localhost/127.0.0.1 默认 http://，其余默认 https://
    - 自动去掉尾部的 /ws/device 及多余斜杠
    """
    url = (raw_url or "").strip()
    if not url:
        raise CarClientError("relay_url 不能为空 / relay_url must not be empty", code="invalid_url")

    lower = url.lower()
    if lower.startswith("wss://"):
        url = "https://" + url[6:]
    elif lower.startswith("ws://"):
        url = "http://" + url[5:]
    elif not lower.startswith("http://") and not lower.startswith("https://"):
        host_part = url.split("/", 1)[0].split(":", 1)[0].lower()
        scheme = "http://" if host_part in ("127.0.0.1", "localhost", "::1") else "https://"
        url = scheme + url

    parsed = urllib.parse.urlsplit(url)
    if not parsed.scheme or not parsed.netloc:
        raise CarClientError(f"无效的 Relay 地址: {raw_url}", code="invalid_url")

    path = parsed.path.rstrip("/")
    if path.lower().endswith("/ws/device"):
        path = path[: -len("/ws/device")].rstrip("/")

    normalized = urllib.parse.urlunsplit((parsed.scheme.lower(), parsed.netloc, path, "", ""))
    return normalized.rstrip("/")


def normalize_lan_url(raw_url: str) -> str:
    """规范化局域网 / adb forward 直连基址。"""
    url = (raw_url or "").strip()
    if not url:
        return DEFAULT_LAN_URL
    lower = url.lower()
    if lower.startswith("ws://"):
        url = "http://" + url[5:]
    elif lower.startswith("wss://"):
        url = "https://" + url[6:]
    elif not lower.startswith("http://") and not lower.startswith("https://"):
        url = "http://" + url

    parsed = urllib.parse.urlsplit(url)
    if not parsed.scheme or not parsed.netloc:
        raise CarClientError(f"无效的局域网地址: {raw_url}", code="invalid_url")

    path = parsed.path.rstrip("/")
    return urllib.parse.urlunsplit((parsed.scheme.lower(), parsed.netloc, path, "", "")).rstrip("/")


def normalize_pair_code(raw_code: str) -> str:
    """规范化 8 位配对码：去除横杠与空白并转大写。"""
    cleaned = re.sub(r"[\s\-_]+", "", (raw_code or "").strip()).upper()
    if len(cleaned) < 6:
        raise CarClientError(
            f"配对码格式无效（至少 6 位字母数字）: {raw_code!r}",
            code="invalid_pair_code",
        )
    return cleaned


def _normalize_expires_ms(raw_expires: Any) -> int:
    """将秒或毫秒时间戳统一转换为毫秒时间戳。"""
    if raw_expires is None:
        return 0
    try:
        val = int(float(raw_expires))
    except (TypeError, ValueError):
        return 0
    if val <= 0:
        return 0
    if val < 10_000_000_000:  # seconds epoch -> ms
        return val * 1000
    return val


@dataclass
class CarSession:
    """当前活跃的车机一次性远程会话。"""

    mode: str  # "relay" | "lan"
    endpoint: str
    session_id: str
    session_token: str
    expires_at_ms: int = 0
    client_name: str = DEFAULT_CLIENT_NAME
    relay_secret: Optional[str] = None
    device_meta: dict[str, Any] = field(default_factory=dict)
    paired_at_ms: int = field(default_factory=lambda: int(time.time() * 1000))

    def remaining_sec(self) -> Optional[int]:
        if self.expires_at_ms <= 0:
            return None
        rem = int((self.expires_at_ms - int(time.time() * 1000)) / 1000)
        return max(0, rem)

    def is_expired_locally(self) -> bool:
        if self.expires_at_ms <= 0:
            return False
        return int(time.time() * 1000) >= self.expires_at_ms

    def public_summary(self) -> dict[str, Any]:
        """脱敏摘要（绝不暴露 sessionToken 或 relaySecret）。"""
        return {
            "mode": self.mode,
            "endpoint": self.endpoint,
            "sessionId": self.session_id,
            "clientName": self.client_name,
            "pairedAtMs": self.paired_at_ms,
            "expiresAtMs": self.expires_at_ms,
            "remainingSec": self.remaining_sec(),
            "deviceMeta": self.device_meta,
        }

    def to_state_dict(self) -> dict[str, Any]:
        """用于显式 --state-file 临时持久化（默认不落盘）。"""
        return {
            "mode": self.mode,
            "endpoint": self.endpoint,
            "session_id": self.session_id,
            "session_token": self.session_token,
            "expires_at_ms": self.expires_at_ms,
            "client_name": self.client_name,
            "relay_secret": self.relay_secret,
            "device_meta": self.device_meta,
            "paired_at_ms": self.paired_at_ms,
        }

    @classmethod
    def from_state_dict(cls, data: dict[str, Any]) -> "CarSession":
        return cls(
            mode=str(data["mode"]),
            endpoint=str(data["endpoint"]),
            session_id=str(data["session_id"]),
            session_token=str(data["session_token"]),
            expires_at_ms=int(data.get("expires_at_ms") or 0),
            client_name=str(data.get("client_name") or DEFAULT_CLIENT_NAME),
            relay_secret=data.get("relay_secret"),
            device_meta=dict(data.get("device_meta") or {}),
            paired_at_ms=int(data.get("paired_at_ms") or int(time.time() * 1000)),
        )


class CarClient:
    """
    统一车机会话客户端，封装 Relay 与 LAN 两种模式及分片文件推拉。

    环境变量（均可选，未配对时启动零报错）：
    - CAR_RELAY_URL: 默认自定义公网转发地址
    - CAR_RELAY_SECRET: 可选转发接入密钥 X-Relay-Secret
    - CAR_LAN_URL: 默认局域网 / adb forward 地址（默认 http://127.0.0.1:18753）
    - CAR_PAIR_CODE: 可选启动时一次性配对码（若配置会在显式调用 auto_pair_from_env 时尝试配对）
    - CAR_CLIENT_NAME: 默认客户端名称（默认 AI-MCP）
    - CAR_DEFAULT_SLOT: 自动配对 / 旧 state 迁入时的默认槽名（默认 default）
    - CAR_INSECURE_TLS: 设为 "1"/"true" 时跳过 HTTPS 证书校验（仅自签名测试用）
    """

    def __init__(
        self,
        relay_url: Optional[str] = None,
        relay_secret: Optional[str] = None,
        lan_url: Optional[str] = None,
        client_name: Optional[str] = None,
        insecure_tls: Optional[bool] = None,
    ) -> None:
        env_relay = (os.environ.get("CAR_RELAY_URL") or "").strip()
        env_secret = (os.environ.get("CAR_RELAY_SECRET") or "").strip()
        env_lan = (os.environ.get("CAR_LAN_URL") or "").strip()
        env_client = (os.environ.get("CAR_CLIENT_NAME") or "").strip()
        env_pair_code = (os.environ.get("CAR_PAIR_CODE") or "").strip()
        env_default_slot = (os.environ.get("CAR_DEFAULT_SLOT") or "").strip()
        env_insecure = (os.environ.get("CAR_INSECURE_TLS") or "").strip().lower() in ("1", "true", "yes")

        raw_relay = relay_url if relay_url is not None else env_relay
        self.default_relay_url: Optional[str] = None
        if raw_relay:
            try:
                self.default_relay_url = normalize_relay_url(raw_relay)
            except CarClientError as exc:
                print(f"[car_client] 忽略无效 CAR_RELAY_URL: {exc.message}", file=sys.stderr)

        self.default_relay_secret: Optional[str] = (
            relay_secret if relay_secret is not None else (env_secret or None)
        )
        raw_lan = lan_url if lan_url is not None else env_lan
        self.default_lan_url: str = normalize_lan_url(raw_lan) if raw_lan else DEFAULT_LAN_URL
        self.has_explicit_lan_env: bool = bool(raw_lan)
        self.default_client_name: str = client_name or env_client or DEFAULT_CLIENT_NAME
        self.env_pair_code: Optional[str] = env_pair_code or None
        try:
            self.default_slot_name: str = normalize_slot_name(env_default_slot or "default")
        except CarClientError:
            self.default_slot_name = "default"
        self.insecure_tls: bool = env_insecure if insecure_tls is None else insecure_tls

        self._sessions: dict[str, CarSession] = {}
        self._state_path: Optional[Path] = None
        # 构建禁用系统代理的 opener（避免本机 127.0.0.1 / 局域网被系统代理劫持）
        self._ssl_ctx: Optional[ssl.SSLContext] = None
        if self.insecure_tls:
            ctx = ssl.create_default_context()
            ctx.check_hostname = False
            ctx.verify_mode = ssl.CERT_NONE
            self._ssl_ctx = ctx

    @property
    def session(self) -> Optional[CarSession]:
        """兼容旧调用：恰好 1 个槽时返回该会话，否则 None。"""
        if len(self._sessions) == 1:
            return next(iter(self._sessions.values()))
        return None

    @property
    def is_connected(self) -> bool:
        return bool(self._sessions)

    @property
    def slot_count(self) -> int:
        return len(self._sessions)

    def set_state_file(self, path: str | Path | None) -> None:
        self._state_path = Path(path) if path else None

    def _auto_save_state(self) -> None:
        if self._state_path is not None:
            self.save_state_file(self._state_path)

    def clear_session(self, slot: Optional[str] = None) -> None:
        """清空指定槽或全部槽的本地会话（不通知远端）。"""
        if slot is None:
            self._sessions.clear()
        else:
            name = normalize_slot_name(slot)
            self._sessions.pop(name, None)
        self._auto_save_state()

    def resolve_slot(self, slot: Optional[str] = None) -> tuple[str, CarSession]:
        """
        解析操作目标槽：
        - 显式 slot：必须已存在
        - 未传 slot：0 槽 → not_paired；1 槽 → 自动选用；≥2 槽 → 要求显式指定
        """
        if not self._sessions:
            raise CarNotPairedError()

        if slot is not None and str(slot).strip():
            name = normalize_slot_name(str(slot))
            sess = self._sessions.get(name)
            if sess is None:
                known = ", ".join(sorted(self._sessions.keys())) or "(无)"
                raise CarClientError(
                    f"槽 {name!r} 不存在或未连接。当前槽: {known}。可用 car_slots 查看，或 car_pair(slot=...) 新建。",
                    code="slot_not_found",
                )
            return name, sess

        if len(self._sessions) == 1:
            name, sess = next(iter(self._sessions.items()))
            return name, sess

        known = ", ".join(sorted(self._sessions.keys()))
        raise CarClientError(
            f"当前已连接 {len(self._sessions)} 个槽（{known}），请在工具参数中显式传入 slot。",
            code="slot_required",
        )

    def list_slots(self) -> list[dict[str, Any]]:
        """脱敏列出全部槽位摘要。"""
        out: list[dict[str, Any]] = []
        for name in sorted(self._sessions.keys()):
            summary = self._sessions[name].public_summary()
            summary["slot"] = name
            out.append(summary)
        return out

    def _drop_slot(self, slot: str) -> None:
        self._sessions.pop(slot, None)
        self._auto_save_state()

    def _put_session(self, slot: str, session: CarSession) -> None:
        name = normalize_slot_name(slot)
        if name not in self._sessions and len(self._sessions) >= MAX_SLOTS:
            raise CarClientError(
                f"已达槽位上限 {MAX_SLOTS}，请先 car_disconnect(slot=...) 腾出槽位后再配对。",
                code="slot_limit",
            )
        self._sessions[name] = session
        self._auto_save_state()

    def load_state_file(self, path: str | Path) -> bool:
        p = Path(path)
        loaded = self._load_state_from_path(p)
        if loaded:
            return True
        # 默认路径场景：sessions.json 不存在时尝试迁移旧 session.json
        if p.name == DEFAULT_STATE_FILE_NAME:
            legacy = p.with_name(LEGACY_STATE_FILE_NAME)
            if legacy.is_file() and self._load_state_from_path(legacy):
                try:
                    self.save_state_file(p)
                    print(
                        f"[car_client] 已将旧单会话 state 迁移为多槽 v{STATE_FILE_VERSION}: {p}",
                        file=sys.stderr,
                    )
                except Exception as exc:
                    print(f"[car_client] 迁移后写入 {p} 失败: {exc}", file=sys.stderr)
                return True
        return False

    def _load_state_from_path(self, path: Path) -> bool:
        if not path.is_file():
            return False
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            if not isinstance(data, dict):
                return False

            # v2 多槽
            if int(data.get("version") or 0) >= 2 and isinstance(data.get("slots"), dict):
                restored: dict[str, CarSession] = {}
                for raw_name, raw_sess in data["slots"].items():
                    if not isinstance(raw_sess, dict) or not raw_sess.get("session_token"):
                        continue
                    try:
                        name = normalize_slot_name(str(raw_name))
                    except CarClientError:
                        continue
                    restored[name] = CarSession.from_state_dict(raw_sess)
                    if len(restored) >= MAX_SLOTS:
                        break
                if restored:
                    self._sessions = restored
                    return True
                return False

            # v1 单会话（顶层含 session_token）
            if data.get("session_token"):
                slot = self.default_slot_name
                self._sessions = {slot: CarSession.from_state_dict(data)}
                return True
        except Exception as exc:
            print(f"[car_client] 读取 state-file 失败，已忽略: {exc}", file=sys.stderr)
        return False

    def save_state_file(self, path: str | Path) -> None:
        p = Path(path)
        if not self._sessions:
            try:
                if p.exists():
                    p.unlink()
            except OSError:
                pass
            return
        payload = {
            "version": STATE_FILE_VERSION,
            "slots": {
                name: sess.to_state_dict()
                for name, sess in sorted(self._sessions.items())
            },
        }
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")

    def auto_pair_from_env(self) -> Optional[CarSession]:
        """若配置了 CAR_PAIR_CODE，尝试在启动时自动完成配对；失败仅记录 stderr，不抛异常。"""
        if not self.env_pair_code:
            return None
        try:
            return self.pair(
                pair_code=self.env_pair_code,
                slot=self.default_slot_name,
                mode="auto",
            )
        except Exception as exc:
            print(f"[car_client] CAR_PAIR_CODE 自动配对失败（等待手动调用 car_pair）: {exc}", file=sys.stderr)
            return None

    # ------------------------------------------------------------------
    # HTTP 底层工具
    # ------------------------------------------------------------------

    def _build_opener(self, url: str) -> urllib.request.OpenerDirector:
        parsed = urllib.parse.urlsplit(url)
        host = (parsed.hostname or "").lower()
        handlers: list[Any] = []
        # 对回环地址与常见私网段直连，绕过系统 HTTP_PROXY/HTTPS_PROXY
        if (
            host in ("127.0.0.1", "localhost", "::1")
            or host.startswith("192.168.")
            or host.startswith("10.")
            or re.match(r"^172\.(1[6-9]|2\d|3[0-1])\.", host)
        ):
            handlers.append(urllib.request.ProxyHandler({}))
        if self._ssl_ctx is not None:
            handlers.append(urllib.request.HTTPSHandler(context=self._ssl_ctx))
        return urllib.request.build_opener(*handlers)

    def _http_json(
        self,
        method: str,
        url: str,
        body: Optional[dict[str, Any]] = None,
        headers: Optional[dict[str, str]] = None,
        timeout_s: float = 30.0,
    ) -> tuple[int, dict[str, Any]]:
        req_headers = {
            "Accept": "application/json",
            "User-Agent": "lynkco-car-mcp/1.0",
        }
        if headers:
            req_headers.update(headers)

        data_bytes: Optional[bytes] = None
        if body is not None:
            data_bytes = json.dumps(body, ensure_ascii=False).encode("utf-8")
            req_headers["Content-Type"] = "application/json; charset=utf-8"

        req = urllib.request.Request(url=url, data=data_bytes, headers=req_headers, method=method)
        opener = self._build_opener(url)

        try:
            with opener.open(req, timeout=timeout_s) as resp:
                status = int(resp.status)
                raw = resp.read()
        except urllib.error.HTTPError as err:
            status = int(err.code)
            raw = err.read() if err.fp is not None else b""
            parsed = self._parse_json_safe(raw)
            return status, parsed
        except urllib.error.URLError as err:
            raise CarClientError(
                f"无法连接目标服务 {url}: {err.reason}",
                code="connection_error",
                details={"url": url, "reason": str(err.reason)},
            ) from err
        except TimeoutError as err:
            raise CarClientError(
                f"请求超时 ({timeout_s:.1f}s): {url}",
                code="timeout",
                status_code=504,
                details={"url": url, "timeoutSec": timeout_s},
            ) from err
        except OSError as err:
            raise CarClientError(
                f"网络通信异常 ({url}): {err}",
                code="network_error",
                details={"url": url, "error": str(err)},
            ) from err

        return status, self._parse_json_safe(raw)

    @staticmethod
    def _parse_json_safe(raw: bytes) -> dict[str, Any]:
        if not raw:
            return {}
        text = raw.decode("utf-8", errors="replace").strip()
        if not text:
            return {}
        try:
            obj = json.loads(text)
            if isinstance(obj, dict):
                return obj
            return {"data": obj}
        except json.JSONDecodeError:
            return {"rawText": text}

    @staticmethod
    def _extract_error_message(payload: dict[str, Any], fallback: str) -> tuple[str, str]:
        err = payload.get("error")
        if isinstance(err, dict):
            code = str(err.get("code") or payload.get("code") or "remote_error")
            msg = str(err.get("message") or payload.get("message") or fallback)
            return code, msg
        if isinstance(err, str) and err:
            msg = str(payload.get("message") or err)
            return err, msg
        msg = str(payload.get("message") or payload.get("rawText") or fallback)
        code = str(payload.get("code") or "remote_error")
        return code, msg

    # ------------------------------------------------------------------
    # 配对与断开：Relay / LAN / Auto
    # ------------------------------------------------------------------

    def pair(
        self,
        pair_code: str,
        slot: str,
        server_url: Optional[str] = None,
        lan_url: Optional[str] = None,
        mode: str = "auto",
        relay_secret: Optional[str] = None,
        client_name: Optional[str] = None,
        timeout_s: float = 15.0,
    ) -> CarSession:
        """统一配对入口，按 mode='auto'|'relay'|'lan' 分发；结果写入指定 slot。"""
        slot_name = normalize_slot_name(slot)
        mode_norm = (mode or "auto").strip().lower()
        if mode_norm not in ("auto", "relay", "lan"):
            raise CarClientError(f"不支持的连接模式 mode={mode!r}，应为 auto/relay/lan", code="invalid_mode")

        # 同名槽已存在：仅替换本地态，不断开其它槽；远端旧会话随 TTL/车机侧自然失效
        if slot_name not in self._sessions and len(self._sessions) >= MAX_SLOTS:
            raise CarClientError(
                f"已达槽位上限 {MAX_SLOTS}，请先 car_disconnect(slot=...) 腾出槽位后再配对。",
                code="slot_limit",
            )

        resolved_client = (client_name or "").strip() or self.default_client_name
        resolved_secret = relay_secret if relay_secret is not None else self.default_relay_secret

        if mode_norm == "relay":
            target_relay = (server_url or "").strip() or (self.default_relay_url or "")
            if not target_relay:
                raise CarClientError(
                    "relay 模式需要提供 server_url 或配置环境变量 CAR_RELAY_URL",
                    code="missing_relay_url",
                )
            return self.pair_relay(
                relay_url=target_relay,
                pair_code=pair_code,
                slot=slot_name,
                relay_secret=resolved_secret,
                client_name=resolved_client,
                timeout_s=timeout_s,
            )

        if mode_norm == "lan":
            target_lan = (lan_url or "").strip() or self.default_lan_url
            return self.pair_lan(
                lan_url=target_lan,
                pair_code=pair_code,
                slot=slot_name,
                client_name=resolved_client,
                timeout_s=timeout_s,
            )

        # mode == "auto"
        if (server_url or "").strip():
            return self.pair_relay(
                relay_url=server_url.strip(),
                pair_code=pair_code,
                slot=slot_name,
                relay_secret=resolved_secret,
                client_name=resolved_client,
                timeout_s=timeout_s,
            )
        if (lan_url or "").strip():
            return self.pair_lan(
                lan_url=lan_url.strip(),
                pair_code=pair_code,
                slot=slot_name,
                client_name=resolved_client,
                timeout_s=timeout_s,
            )
        if self.default_relay_url:
            return self.pair_relay(
                relay_url=self.default_relay_url,
                pair_code=pair_code,
                slot=slot_name,
                relay_secret=resolved_secret,
                client_name=resolved_client,
                timeout_s=timeout_s,
            )
        return self.pair_lan(
            lan_url=self.default_lan_url,
            pair_code=pair_code,
            slot=slot_name,
            client_name=resolved_client,
            timeout_s=timeout_s,
        )

    def pair_relay(
        self,
        relay_url: str,
        pair_code: str,
        slot: str,
        relay_secret: Optional[str] = None,
        client_name: str = DEFAULT_CLIENT_NAME,
        timeout_s: float = 15.0,
    ) -> CarSession:
        """自定义公网转发模式配对：POST <relay_url>/api/pair/claim"""
        base = normalize_relay_url(relay_url)
        code = normalize_pair_code(pair_code)
        secret = relay_secret if relay_secret is not None else self.default_relay_secret
        headers: dict[str, str] = {}
        if secret:
            headers["X-Relay-Secret"] = secret

        url = f"{base}/api/pair/claim"
        status, payload = self._http_json(
            method="POST",
            url=url,
            body={"pairCode": code, "clientName": client_name or self.default_client_name},
            headers=headers,
            timeout_s=timeout_s,
        )
        return self._handle_claim_response(
            slot=slot,
            mode="relay",
            endpoint=base,
            status=status,
            payload=payload,
            client_name=client_name or self.default_client_name,
            relay_secret=secret,
        )

    def pair_lan(
        self,
        lan_url: str = DEFAULT_LAN_URL,
        pair_code: str = "",
        slot: str = "default",
        client_name: str = DEFAULT_CLIENT_NAME,
        timeout_s: float = 10.0,
    ) -> CarSession:
        """局域网 / adb forward 直连模式配对：POST <lan_url>/pair/claim"""
        base = normalize_lan_url(lan_url)
        code = normalize_pair_code(pair_code)
        url = f"{base}/pair/claim"
        status, payload = self._http_json(
            method="POST",
            url=url,
            body={"pairCode": code, "clientName": client_name or self.default_client_name},
            timeout_s=timeout_s,
        )
        return self._handle_claim_response(
            slot=slot,
            mode="lan",
            endpoint=base,
            status=status,
            payload=payload,
            client_name=client_name or self.default_client_name,
            relay_secret=None,
        )

    def _handle_claim_response(
        self,
        slot: str,
        mode: str,
        endpoint: str,
        status: int,
        payload: dict[str, Any],
        client_name: str,
        relay_secret: Optional[str],
    ) -> CarSession:
        if status == 200 and payload.get("ok") is not False and payload.get("sessionToken"):
            session = CarSession(
                mode=mode,
                endpoint=endpoint,
                session_id=str(payload.get("sessionId") or ""),
                session_token=str(payload["sessionToken"]),
                expires_at_ms=_normalize_expires_ms(payload.get("expiresAt")),
                client_name=client_name,
                relay_secret=relay_secret,
                device_meta=dict(payload.get("deviceMeta") or {}),
            )
            self._put_session(slot, session)
            return session

        err_code, err_msg = self._extract_error_message(payload, f"HTTP {status}")
        err_lower = f"{err_code} {err_msg}".lower()

        if status == 410 or "already_claimed" in err_lower or "already claimed" in err_lower:
            raise CarClientError(
                f"配对码已被使用或已失效（{err_msg}）。一次性配对码不可复用，请在车机屏幕点击「刷新配对码」后重试。",
                code="already_claimed",
                status_code=status,
                details=payload,
            )
        if status == 429 or "rate" in err_lower or "locked" in err_lower:
            raise CarClientError(
                f"错误次数过多已触发防爆破限流/熔断（{err_msg}）。请在车机屏幕刷新配对码后稍后再试。",
                code="rate_limited",
                status_code=status,
                details=payload,
            )
        if status in (401, 403):
            raise CarClientError(
                f"转发服务器鉴权失败（{err_msg}）。请检查 relay_secret / CAR_RELAY_SECRET 是否与服务端 RELAY_ACCESS_SECRET 一致。",
                code="unauthorized",
                status_code=status,
                details=payload,
            )
        if status == 404:
            raise CarClientError(
                f"配对码不存在或已过期（{err_msg}）。请核对车机屏幕当前展示的 8 位配对码，并确认车机端已开启远程 MCP。",
                code="pair_code_not_found",
                status_code=status,
                details=payload,
            )
        raise CarClientError(
            f"配对失败 (HTTP {status}): {err_msg}",
            code=err_code,
            status_code=status,
            details=payload,
        )

    def _disconnect_one(self, slot: str, sess: CarSession, timeout_s: float) -> dict[str, Any]:
        if sess.mode == "relay":
            url = f"{sess.endpoint}/api/sessions/{urllib.parse.quote(sess.session_id, safe='')}/disconnect"
        else:
            url = f"{sess.endpoint}/session/disconnect"

        headers = {"Authorization": f"Bearer {sess.session_token}"}
        remote_confirmed = False
        remote_note = ""
        try:
            status, payload = self._http_json(
                method="POST",
                url=url,
                body={},
                headers=headers,
                timeout_s=timeout_s,
            )
            if status in (200, 204):
                remote_confirmed = True
                remote_note = "远端已确认断开，车机全屏红框将立即撤除。"
            elif status in (401, 404, 410):
                remote_note = f"远端会话已提前结束 (HTTP {status})，本地会话已清理。"
            else:
                _, msg = self._extract_error_message(payload, f"HTTP {status}")
                remote_note = f"远端返回 HTTP {status} ({msg})，本地会话已强制清理。"
        except CarClientError as exc:
            remote_note = f"通知远端断开时遇到网络异常 ({exc.message})，本地会话已强制清理。"
        finally:
            self._sessions.pop(slot, None)

        return {
            "ok": True,
            "wasConnected": True,
            "slot": slot,
            "remoteConfirmed": remote_confirmed,
            "mode": sess.mode,
            "sessionId": sess.session_id,
            "message": remote_note,
        }

    def disconnect(
        self,
        slot: Optional[str] = None,
        all: bool = False,
        timeout_s: float = 10.0,
    ) -> dict[str, Any]:
        """主动断开指定槽或全部槽，通知车机撤掉红框并清空本地令牌。"""
        if all:
            if not self._sessions:
                return {
                    "ok": True,
                    "wasConnected": False,
                    "disconnected": [],
                    "message": "当前没有活跃的车机会话。",
                }
            results = []
            for name, sess in list(self._sessions.items()):
                results.append(self._disconnect_one(name, sess, timeout_s))
            self._auto_save_state()
            return {
                "ok": True,
                "wasConnected": True,
                "all": True,
                "disconnected": results,
                "message": f"已断开 {len(results)} 个槽。",
            }

        if not self._sessions:
            return {
                "ok": True,
                "wasConnected": False,
                "message": "当前没有活跃的车机会话。",
            }

        if slot is not None and str(slot).strip():
            name = normalize_slot_name(str(slot))
            sess = self._sessions.get(name)
            if sess is None:
                known = ", ".join(sorted(self._sessions.keys())) or "(无)"
                raise CarClientError(
                    f"槽 {name!r} 不存在。当前槽: {known}。",
                    code="slot_not_found",
                )
        elif len(self._sessions) == 1:
            name, sess = next(iter(self._sessions.items()))
        else:
            known = ", ".join(sorted(self._sessions.keys()))
            raise CarClientError(
                f"当前已连接 {len(self._sessions)} 个槽（{known}），请传入 slot=... 或 all=true。",
                code="slot_required",
            )

        result = self._disconnect_one(name, sess, timeout_s)
        self._auto_save_state()
        return result

    # ------------------------------------------------------------------
    # RPC 调用
    # ------------------------------------------------------------------

    def rpc(
        self,
        method: str,
        params: Optional[dict[str, Any]] = None,
        timeout_s: float = 30.0,
        slot: Optional[str] = None,
    ) -> Any:
        """向指定槽的车机发送结构化 RPC 调用并返回 result 字段。"""
        slot_name, sess = self.resolve_slot(slot)

        if sess.mode == "relay":
            url = f"{sess.endpoint}/api/sessions/{urllib.parse.quote(sess.session_id, safe='')}/rpc"
        else:
            url = f"{sess.endpoint}/rpc"

        timeout_ms = max(1000, min(int(timeout_s * 1000), 120000))
        http_timeout = max(timeout_ms / 1000.0 + 8.0, 15.0)
        headers = {"Authorization": f"Bearer {sess.session_token}"}
        body = {
            "method": method,
            "params": params if params is not None else {},
            "timeoutMs": timeout_ms,
        }

        status, payload = self._http_json(
            method="POST",
            url=url,
            body=body,
            headers=headers,
            timeout_s=http_timeout,
        )

        if status in (401, 410):
            self._drop_slot(slot_name)
            _, err_msg = self._extract_error_message(payload, f"HTTP {status}")
            raise CarSessionExpiredError(
                f"槽 {slot_name!r} 车机会话已失效或已断开 (HTTP {status}: {err_msg})。"
                f"本地该槽已清理，请获取新配对码重新调用 car_pair(slot={slot_name!r}, ...)。",
                status_code=status,
                details=payload,
            )

        if status == 504:
            _, err_msg = self._extract_error_message(payload, "RPC timeout")
            raise CarClientError(
                f"车机执行 {method} 超时 (HTTP 504: {err_msg})",
                code="rpc_timeout",
                status_code=504,
                details=payload,
            )

        if status != 200:
            err_code, err_msg = self._extract_error_message(payload, f"HTTP {status}")
            raise CarClientError(
                f"车机 RPC {method} 请求失败 (HTTP {status}): {err_msg}",
                code=err_code,
                status_code=status,
                details=payload,
            )

        new_expires_ms = _normalize_expires_ms(payload.get("expiresAt"))
        if new_expires_ms > 0 and abs(new_expires_ms - sess.expires_at_ms) >= 1000:
            sess.expires_at_ms = new_expires_ms
            self._auto_save_state()

        if payload.get("ok") is False:
            err_code, err_msg = self._extract_error_message(payload, f"RPC {method} failed")
            raise CarClientError(
                f"车机执行 {method} 返回错误 [{err_code}]: {err_msg}",
                code=err_code,
                status_code=200,
                details=payload.get("error", payload),
            )

        if "result" in payload:
            return payload["result"]
        return payload

    def health(
        self,
        endpoint: Optional[str] = None,
        timeout_s: float = 5.0,
        slot: Optional[str] = None,
    ) -> dict[str, Any]:
        """查询当前或指定端点的 /health 状态。"""
        base = endpoint
        if not base:
            if slot is not None and str(slot).strip() and str(slot).strip() in self._sessions:
                base = self._sessions[str(slot).strip()].endpoint
            elif len(self._sessions) == 1:
                base = next(iter(self._sessions.values())).endpoint
            elif self.default_relay_url:
                base = self.default_relay_url
            else:
                base = self.default_lan_url
        status, payload = self._http_json("GET", f"{base.rstrip('/')}/health", timeout_s=timeout_s)
        return {"statusCode": status, "endpoint": base, "payload": payload}

    # ------------------------------------------------------------------
    # 分片文件推拉（push_file / pull_file / read_bytes / write_bytes）
    # ------------------------------------------------------------------

    def push_file(
        self,
        local_path: str | Path,
        remote_path: str,
        chunk_size: int = DEFAULT_CHUNK_SIZE,
        timeout_per_chunk_s: float = 30.0,
        slot: Optional[str] = None,
    ) -> dict[str, Any]:
        """
        读取本地文件，按 chunk_size 分片 Base64 循环调用 file.write_chunk 推送至车机，
        最后调用 file.stat 校验远端文件大小。
        """
        src = Path(local_path).expanduser()
        if not src.is_file():
            raise CarClientError(f"本地文件不存在: {src}", code="local_file_not_found")
        if not remote_path or not remote_path.strip():
            raise CarClientError("remote_path 不能为空", code="invalid_remote_path")

        chunk_size = max(4096, min(int(chunk_size), 4 * 1024 * 1024))
        local_size = src.stat().st_size
        started = time.monotonic()
        chunks = 0
        offset = 0

        with src.open("rb") as fp:
            if local_size == 0:
                self.rpc(
                    "file.write_chunk",
                    {
                        "path": remote_path,
                        "offset": 0,
                        "dataBase64": "",
                        "truncate": True,
                        "append": False,
                    },
                    timeout_s=timeout_per_chunk_s,
                    slot=slot,
                )
                chunks = 1
            else:
                while True:
                    buf = fp.read(chunk_size)
                    if not buf:
                        break
                    b64 = base64.b64encode(buf).decode("ascii")
                    is_first = offset == 0
                    self.rpc(
                        "file.write_chunk",
                        {
                            "path": remote_path,
                            "offset": offset,
                            "dataBase64": b64,
                            "truncate": is_first,
                            "append": not is_first,
                        },
                        timeout_s=timeout_per_chunk_s,
                        slot=slot,
                    )
                    offset += len(buf)
                    chunks += 1

        stat_res = self.rpc("file.stat", {"path": remote_path}, timeout_s=15.0, slot=slot)
        remote_size: Optional[int] = None
        if isinstance(stat_res, dict):
            raw_sz = stat_res.get("size")
            if raw_sz is None:
                raw_sz = stat_res.get("length")
            if raw_sz is not None:
                try:
                    remote_size = int(raw_sz)
                except (TypeError, ValueError):
                    remote_size = None

        if remote_size is not None and remote_size != local_size:
            raise CarClientError(
                f"文件推送大小校验失败: 本地 {local_size} 字节，车机端 {remote_size} 字节 ({remote_path})",
                code="size_mismatch",
                details={"localSize": local_size, "remoteSize": remote_size, "stat": stat_res},
            )

        elapsed_ms = int((time.monotonic() - started) * 1000)
        return {
            "ok": True,
            "localPath": str(src.resolve()),
            "remotePath": remote_path,
            "bytesTransferred": local_size,
            "remoteSize": remote_size if remote_size is not None else local_size,
            "verified": remote_size == local_size,
            "chunks": chunks,
            "chunkSize": chunk_size,
            "elapsedMs": elapsed_ms,
        }

    def pull_file(
        self,
        remote_path: str,
        local_path: str | Path,
        chunk_size: int = DEFAULT_CHUNK_SIZE,
        timeout_per_chunk_s: float = 30.0,
        slot: Optional[str] = None,
    ) -> dict[str, Any]:
        """循环调用 file.read_chunk 直到 EOF，将车机文件分片拉取并写入本地文件。"""
        if not remote_path or not remote_path.strip():
            raise CarClientError("remote_path 不能为空", code="invalid_remote_path")
        dst = Path(local_path).expanduser()
        dst.parent.mkdir(parents=True, exist_ok=True)

        chunk_size = max(4096, min(int(chunk_size), 4 * 1024 * 1024))
        started = time.monotonic()
        offset = 0
        chunks = 0
        expected_total: Optional[int] = None

        with dst.open("wb") as fp:
            while True:
                res = self.rpc(
                    "file.read_chunk",
                    {
                        "path": remote_path,
                        "offset": offset,
                        "length": chunk_size,
                    },
                    timeout_s=timeout_per_chunk_s,
                    slot=slot,
                )
                if not isinstance(res, dict):
                    raise CarClientError(
                        f"file.read_chunk 返回格式异常: {type(res).__name__}",
                        code="invalid_rpc_response",
                    )

                if expected_total is None:
                    raw_total = res.get("totalSize")
                    if raw_total is None:
                        raw_total = res.get("size")
                    if raw_total is not None:
                        try:
                            expected_total = int(raw_total)
                        except (TypeError, ValueError):
                            expected_total = None

                b64 = res.get("dataBase64")
                if b64 is None:
                    b64 = res.get("data") or ""
                chunk_bytes = base64.b64decode(b64) if b64 else b""
                if chunk_bytes:
                    fp.write(chunk_bytes)
                    offset += len(chunk_bytes)
                chunks += 1

                eof = bool(res.get("eof", False))
                if eof or len(chunk_bytes) == 0:
                    break
                if expected_total is not None and offset >= expected_total:
                    break

        elapsed_ms = int((time.monotonic() - started) * 1000)
        return {
            "ok": True,
            "remotePath": remote_path,
            "localPath": str(dst.resolve()),
            "bytesTransferred": offset,
            "expectedTotalSize": expected_total,
            "verified": expected_total is None or offset == expected_total,
            "chunks": chunks,
            "chunkSize": chunk_size,
            "elapsedMs": elapsed_ms,
        }

    def read_bytes(
        self,
        remote_path: str,
        max_bytes: int = 131072,
        chunk_size: int = DEFAULT_CHUNK_SIZE,
        slot: Optional[str] = None,
    ) -> tuple[bytes, bool, Optional[int]]:
        """通过 file.read_chunk 读取最多 max_bytes 字节，返回 (data, truncated, total_size)。"""
        max_bytes = max(1, int(max_bytes))
        chunk_size = max(1024, min(int(chunk_size), max_bytes))
        offset = 0
        out = bytearray()
        total_size: Optional[int] = None
        truncated = False

        while len(out) < max_bytes:
            want = min(chunk_size, max_bytes - len(out))
            res = self.rpc(
                "file.read_chunk",
                {"path": remote_path, "offset": offset, "length": want},
                timeout_s=20.0,
                slot=slot,
            )
            if not isinstance(res, dict):
                raise CarClientError("file.read_chunk 返回格式异常", code="invalid_rpc_response")

            if total_size is None:
                raw_total = res.get("totalSize") if res.get("totalSize") is not None else res.get("size")
                if raw_total is not None:
                    try:
                        total_size = int(raw_total)
                    except (TypeError, ValueError):
                        total_size = None

            b64 = res.get("dataBase64") if res.get("dataBase64") is not None else (res.get("data") or "")
            chunk = base64.b64decode(b64) if b64 else b""
            if chunk:
                out.extend(chunk[: max_bytes - len(out)])
                offset += len(chunk)

            eof = bool(res.get("eof", False))
            if eof or len(chunk) == 0:
                break
            if total_size is not None and offset >= total_size:
                break

        if total_size is not None and len(out) < total_size:
            truncated = True
        elif len(out) >= max_bytes and total_size is None:
            truncated = True
        return bytes(out), truncated, total_size

    def write_bytes(
        self,
        remote_path: str,
        data: bytes,
        append: bool = False,
        chunk_size: int = DEFAULT_CHUNK_SIZE,
        slot: Optional[str] = None,
    ) -> dict[str, Any]:
        """通过 file.write_chunk 写入内存字节串（支持超大分片与追加模式）。"""
        chunk_size = max(4096, min(int(chunk_size), 4 * 1024 * 1024))
        total = len(data)
        chunks = 0

        if total == 0:
            self.rpc(
                "file.write_chunk",
                {
                    "path": remote_path,
                    "offset": 0,
                    "dataBase64": "",
                    "truncate": not append,
                    "append": append,
                },
                timeout_s=20.0,
                slot=slot,
            )
            chunks = 1
        else:
            offset = 0
            while offset < total:
                piece = data[offset : offset + chunk_size]
                is_first = offset == 0
                params: dict[str, Any] = {
                    "path": remote_path,
                    "dataBase64": base64.b64encode(piece).decode("ascii"),
                    "truncate": is_first and not append,
                    "append": append or not is_first,
                }
                if not append:
                    params["offset"] = offset
                self.rpc(
                    "file.write_chunk",
                    params,
                    timeout_s=20.0,
                    slot=slot,
                )
                offset += len(piece)
                chunks += 1

        return {
            "ok": True,
            "remotePath": remote_path,
            "bytesWritten": total,
            "append": append,
            "chunks": chunks,
        }
