#!/usr/bin/env python3
"""
test_mcp.py — 零外部依赖全量自动化端到端测试

覆盖内容：
1. URL 规范化与环境变量无 CAR_PAIR_CODE 零报错启动校验
2. 本地 Mock HTTP 车机/转发服务（同时完整模拟 Relay 与 LAN 两种模式）
3. 通过 subprocess.Popen 启动真实 car_mcp_server.py 走标准 stdio JSON-RPC 2.0：
   - initialize（兼容 2024-11-05 与 2025-03-26）、notifications/initialized、ping、未知 notification 静默忽略
   - 错误路径：解析错误 -32700、未知方法 -32601、未知工具 -32602、id=0 兼容
   - tools/list 校验 15 个工具完整且 JSON Schema 合法（含 car_slots）
   - 未配对调 car_shell 返回清晰引导提示，未配对调 car_status 返回未连接态
   - Relay 模式：wss://.../ws/device 自动规范化、X-Relay-Secret 鉴权、一次性配对成功、二次同码 410 拒绝
   - 全量工具端到端校验：car_pair(slot) / car_slots / car_status / car_shell / car_adb_manage /
     car_screenshot(+save_path) / car_ui_tree / car_input / car_app / car_file /
     car_probe / car_adaptapi / car_reflect / car_watch / car_disconnect
   - 多槽：双车 pair、省略 slot 在单/双槽、断 A 不影响 B、v1→v2 迁移、槽上限
   - LAN 模式端到端配对、RPC、410 会话过期自动清理、断开
4. --cli 命令行调试模式与 --state-file 会话持久化及断开自动清理校验
"""

from __future__ import annotations

import base64
import hashlib
import http.server
import json
import os
import secrets
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import zlib
from pathlib import Path
from typing import Any, Optional

MCP_DIR = Path(__file__).resolve().parent
SERVER_SCRIPT = MCP_DIR / "car_mcp_server.py"
if str(MCP_DIR) not in sys.path:
    sys.path.insert(0, str(MCP_DIR))

from car_client import (  # noqa: E402
    CarClient,
    CarClientError,
    CarSession,
    MAX_SLOTS,
    normalize_lan_url,
    normalize_pair_code,
    normalize_relay_url,
    normalize_slot_name,
)

EXPECTED_TOOLS = {
    "car_pair",
    "car_disconnect",
    "car_slots",
    "car_status",
    "car_shell",
    "car_adb_manage",
    "car_screenshot",
    "car_ui_tree",
    "car_input",
    "car_app",
    "car_file",
    "car_probe",
    "car_adaptapi",
    "car_reflect",
    "car_watch",
}


def make_minimal_png() -> bytes:
    """构造标准可解码的 1×1 红色 PNG 二进制图像。"""
    sig = b"\x89PNG\r\n\x1a\n"

    def chunk(ctype: bytes, data: bytes) -> bytes:
        crc = zlib.crc32(ctype + data) & 0xFFFFFFFF
        return struct.pack(">I", len(data)) + ctype + data + struct.pack(">I", crc)

    ihdr = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)  # 1x1 RGB
    raw_scanline = b"\x00\xff\x2d\x2d"
    idat = zlib.compress(raw_scanline)
    return sig + chunk(b"IHDR", ihdr) + chunk(b"IDAT", idat) + chunk(b"IEND", b"")


def make_minimal_jpeg() -> bytes:
    """构造带合法 SOI/APP0/EOI 标记的最小 JPEG 测试字节流。"""
    return (
        b"\xff\xd8\xff\xe0\x00\x10JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00"
        b"\xff\xdb\x00\x43\x00" + bytes([16] * 64) + b"\xff\xd9"
    )


PNG_BYTES = make_minimal_png()
JPEG_BYTES = make_minimal_jpeg()


# ======================================================================
# Mock 车机 + Relay/LAN 双模 HTTP 服务端
# ======================================================================

class MockCarState:
    """线程安全 Mock 状态机，同时支撑 Relay 路由与 LAN 路由。"""

    def __init__(self, relay_secret: Optional[str] = None) -> None:
        self.lock = threading.Lock()
        self.relay_secret = relay_secret
        self.waiting_codes: dict[str, dict[str, Any]] = {}
        self.claimed_codes: set[str] = set()
        self.sessions: dict[str, dict[str, Any]] = {}  # sessionId -> session dict
        self.token_to_sid: dict[str, str] = {}
        self.files: dict[str, bytearray] = {
            "/sdcard/hello.txt": bytearray("你好，领克05！\n".encode("utf-8")),
        }
        self.handles: dict[str, dict[str, Any]] = {}
        self.rpc_log: list[dict[str, Any]] = []
        self.red_border_active: bool = False
        self.disconnect_count: int = 0

    def register_code(self, raw_code: str, ttl_sec: int = 1800) -> str:
        code = normalize_pair_code(raw_code)
        with self.lock:
            self.claimed_codes.discard(code)
            self.waiting_codes[code] = {
                "code": code,
                "expiresAt": int((time.time() + ttl_sec) * 1000),
                "deviceMeta": {
                    "model": "LynkCo05-820A",
                    "androidVersion": "9",
                    "uid": 1000,
                    "resolution": "1920x1080",
                    "adbWireless5555": True,
                },
            }
        return code

    def expire_all_sessions(self) -> None:
        with self.lock:
            self.sessions.clear()
            self.token_to_sid.clear()
            self.red_border_active = False

    def claim(self, raw_code: str, client_name: str) -> tuple[int, dict[str, Any]]:
        code = normalize_pair_code(raw_code)
        with self.lock:
            if code in self.claimed_codes:
                return 410, {"ok": False, "error": "already_claimed", "message": "Pair code already used"}
            entry = self.waiting_codes.pop(code, None)
            if entry is None:
                return 404, {"ok": False, "error": "not_found", "message": "Pair code invalid or expired"}
            self.claimed_codes.add(code)
            sid = "s_" + secrets.token_hex(8)
            token = secrets.token_hex(32)
            sess = {
                "sessionId": sid,
                "sessionToken": token,
                "expiresAt": entry["expiresAt"],
                "clientName": client_name,
                "deviceMeta": entry["deviceMeta"],
            }
            self.sessions[sid] = sess
            self.token_to_sid[token] = sid
            self.red_border_active = True
            return 200, {
                "ok": True,
                "sessionId": sid,
                "sessionToken": token,
                "expiresAt": entry["expiresAt"],
                "deviceMeta": entry["deviceMeta"],
            }

    def auth_session(self, auth_header: str, expected_sid: Optional[str] = None) -> tuple[int, Optional[dict[str, Any]]]:
        if not auth_header.startswith("Bearer "):
            return 401, None
        token = auth_header[7:].strip()
        with self.lock:
            sid = self.token_to_sid.get(token)
            if not sid:
                if expected_sid and expected_sid not in self.sessions:
                    return 410, None
                return 401, None
            if expected_sid and sid != expected_sid:
                return 401, None
            sess = self.sessions.get(sid)
            if not sess:
                return 410, None
            return 200, sess

    def disconnect(self, sid: str) -> None:
        with self.lock:
            sess = self.sessions.pop(sid, None)
            if sess:
                self.token_to_sid.pop(sess["sessionToken"], None)
            self.red_border_active = len(self.sessions) > 0
            self.disconnect_count += 1

    def dispatch_rpc(self, method: str, params: dict[str, Any]) -> dict[str, Any]:
        with self.lock:
            self.rpc_log.append({"method": method, "params": params, "ts": int(time.time() * 1000)})

        if method == "device.info":
            return {
                "ok": True,
                "result": {
                    "uid": 1000,
                    "model": "LynkCo05-820A",
                    "resolution": "1920x1080",
                    "adb5555": True,
                    "accessibilityRunning": True,
                    "redBorderActive": self.red_border_active,
                },
            }

        if method == "device.audit_log":
            limit = int(params.get("limit") or 50)
            with self.lock:
                items = list(self.rpc_log[-limit:])
            return {"ok": True, "result": {"entries": items, "count": len(items)}}

        if method == "shell.exec":
            cmd = str(params.get("command") or "")
            return {
                "ok": True,
                "result": {
                    "engineUsed": params.get("engine") or "system_sh",
                    "exitCode": 0,
                    "stdout": f"mock-exec: {cmd}\n",
                    "stderr": "",
                    "elapsedMs": 12,
                },
            }

        if method == "shell.logcat":
            return {
                "ok": True,
                "result": {
                    "lines": [
                        "12-18 09:00:01.000  1000  1000 I RemoteMcpService: connected",
                        f"filter={params.get('filter')}",
                    ],
                    "count": 2,
                },
            }

        if method.startswith("adb."):
            return {
                "ok": True,
                "result": {
                    "action": method,
                    "wirelessEnabled": True,
                    "port": params.get("port", 5555),
                    "keyAuthorized": True,
                },
            }

        if method == "screen.capture":
            fmt = str(params.get("format") or "jpeg").lower()
            raw = PNG_BYTES if fmt == "png" else JPEG_BYTES
            mime = "image/png" if fmt == "png" else "image/jpeg"
            scale = float(params.get("scale") or 0.5)
            return {
                "ok": True,
                "result": {
                    "mime": mime,
                    "format": fmt,
                    "dataBase64": base64.b64encode(raw).decode("ascii"),
                    "width": int(1920 * scale),
                    "height": int(1080 * scale),
                    "origWidth": 1920,
                    "origHeight": 1080,
                    "displayId": int(params.get("displayId") or 0),
                    "capturePath": "surface_control",
                    "elapsedMs": 42,
                },
            }

        if method == "ui.enable_accessibility":
            return {"ok": True, "result": {"enabled": True, "service": "RemoteAccessibilityService"}}

        if method == "ui.foreground":
            return {
                "ok": True,
                "result": {
                    "packageName": "com.uestcit.download",
                    "activity": "com.uestcit.download.remote.RemoteMcpActivity",
                },
            }

        if method == "ui.tree":
            return {
                "ok": True,
                "result": {
                    "foreground": {
                        "packageName": "com.uestcit.download",
                        "activity": "com.uestcit.download.remote.RemoteMcpActivity",
                    },
                    "nodes": [
                        {
                            "id": "btn_refresh",
                            "cls": "android.widget.Button",
                            "text": "刷新配对码",
                            "bounds": [100, 200, 340, 268],
                            "center": [220, 234],
                            "clickable": True,
                        }
                    ],
                },
            }

        if method.startswith("input."):
            return {
                "ok": True,
                "result": {
                    "method": method,
                    "params": params,
                    "usedPath": "input_manager",
                },
            }

        if method.startswith("app."):
            return {"ok": True, "result": {"method": method, "params": params, "ok": True}}

        if method == "file.write_chunk":
            path = str(params["path"])
            chunk = base64.b64decode(params.get("dataBase64") or "")
            truncate = bool(params.get("truncate", False))
            append = bool(params.get("append", False))
            offset = params.get("offset")
            with self.lock:
                if truncate or path not in self.files:
                    self.files[path] = bytearray()
                buf = self.files[path]
                if append and offset is None:
                    buf.extend(chunk)
                elif offset is not None:
                    off = int(offset)
                    if off > len(buf):
                        buf.extend(b"\x00" * (off - len(buf)))
                    buf[off : off + len(chunk)] = chunk
                else:
                    buf.extend(chunk)
                new_size = len(buf)
            return {"ok": True, "result": {"path": path, "written": len(chunk), "size": new_size}}

        if method == "file.read_chunk":
            path = str(params["path"])
            offset = int(params.get("offset") or 0)
            length = int(params.get("length") or 65536)
            with self.lock:
                buf = self.files.get(path)
                if buf is None:
                    return {"ok": False, "error": {"code": "not_found", "message": f"File not found: {path}"}}
                total = len(buf)
                piece = bytes(buf[offset : offset + length])
            eof = (offset + len(piece)) >= total
            return {
                "ok": True,
                "result": {
                    "path": path,
                    "offset": offset,
                    "bytesRead": len(piece),
                    "totalSize": total,
                    "eof": eof,
                    "dataBase64": base64.b64encode(piece).decode("ascii"),
                },
            }

        if method == "file.stat":
            path = str(params["path"])
            with self.lock:
                buf = self.files.get(path)
                if buf is None:
                    return {"ok": True, "result": {"path": path, "exists": False}}
                sz = len(buf)
            return {"ok": True, "result": {"path": path, "exists": True, "isFile": True, "size": sz}}

        if method == "file.list":
            prefix = str(params.get("path") or "/")
            with self.lock:
                items = [
                    {"path": p, "size": len(b)}
                    for p, b in sorted(self.files.items())
                    if p.startswith(prefix.rstrip("/") + "/") or p == prefix
                ]
            return {"ok": True, "result": {"path": prefix, "entries": items}}

        if method == "file.delete":
            path = str(params["path"])
            with self.lock:
                existed = self.files.pop(path, None) is not None
            return {"ok": True, "result": {"path": path, "deleted": existed}}

        if method.startswith("probe."):
            return {"ok": True, "result": {"method": method, "echo": params, "services": ["car_service", "usb"]}}

        if method.startswith("adaptapi."):
            return {
                "ok": True,
                "result": {
                    "method": method,
                    "echo": params,
                    "supported": True,
                    "value": 1,
                    "hex": "0x1",
                },
            }

        if method == "reflect.eval":
            res: dict[str, Any] = {"method": method, "echo": params, "value": "OK"}
            if params.get("saveHandle"):
                hid = f"h_{len(self.handles) + 1}"
                self.handles[hid] = {"className": "com.ecarx.xui.adaptapi.car.Car"}
                res["handleId"] = hid
            return {"ok": True, "result": res}

        if method == "reflect.handles":
            return {"ok": True, "result": {"handles": self.handles}}

        if method == "reflect.release":
            if params.get("clearAll"):
                self.handles.clear()
            elif params.get("handleId"):
                self.handles.pop(str(params["handleId"]), None)
            return {"ok": True, "result": {"remaining": len(self.handles)}}

        if method == "watch.events":
            return {
                "ok": True,
                "result": {
                    "kind": params.get("kind"),
                    "events": [{"seq": 1, "funcId": "0x20020100", "value": 2}],
                    "unregistered": True,
                },
            }

        return {"ok": False, "error": {"code": "unknown_method", "message": f"Unknown RPC method: {method}"}}


def start_mock_server(state: MockCarState) -> tuple[http.server.ThreadingHTTPServer, int]:
    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args: Any) -> None:  # quiet test logs
            return

        def _read_json(self) -> dict[str, Any]:
            length = int(self.headers.get("Content-Length") or "0")
            raw = self.rfile.read(length) if length > 0 else b"{}"
            return json.loads(raw.decode("utf-8")) if raw else {}

        def _send_json(self, code: int, payload: dict[str, Any]) -> None:
            data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self) -> None:
            if self.path == "/health":
                self._send_json(200, {"ok": True, "redBorderActive": state.red_border_active})
                return
            self._send_json(404, {"ok": False, "error": "not_found"})

        def do_POST(self) -> None:
            # --- Relay routes ---
            if self.path == "/api/pair/claim":
                if state.relay_secret:
                    got_secret = self.headers.get("X-Relay-Secret") or ""
                    if got_secret != state.relay_secret:
                        self._send_json(401, {"ok": False, "error": "unauthorized", "message": "Invalid X-Relay-Secret"})
                        return
                body = self._read_json()
                code, payload = state.claim(str(body.get("pairCode") or ""), str(body.get("clientName") or "AI"))
                self._send_json(code, payload)
                return

            if self.path.startswith("/api/sessions/") and self.path.endswith("/rpc"):
                sid = self.path[len("/api/sessions/") : -len("/rpc")]
                status, sess = state.auth_session(self.headers.get("Authorization") or "", expected_sid=sid)
                if status != 200 or sess is None:
                    self._send_json(status, {"ok": False, "error": "session_invalid"})
                    return
                body = self._read_json()
                resp = state.dispatch_rpc(str(body.get("method") or ""), dict(body.get("params") or {}))
                self._send_json(200, resp)
                return

            if self.path.startswith("/api/sessions/") and self.path.endswith("/disconnect"):
                sid = self.path[len("/api/sessions/") : -len("/disconnect")]
                status, sess = state.auth_session(self.headers.get("Authorization") or "", expected_sid=sid)
                if status != 200 or sess is None:
                    self._send_json(status, {"ok": False, "error": "session_invalid"})
                    return
                state.disconnect(sid)
                self._send_json(200, {"ok": True})
                return

            # --- LAN routes ---
            if self.path == "/pair/claim":
                body = self._read_json()
                code, payload = state.claim(str(body.get("pairCode") or ""), str(body.get("clientName") or "AI"))
                self._send_json(code, payload)
                return

            if self.path == "/rpc":
                status, sess = state.auth_session(self.headers.get("Authorization") or "")
                if status != 200 or sess is None:
                    self._send_json(status, {"ok": False, "error": "session_invalid"})
                    return
                body = self._read_json()
                resp = state.dispatch_rpc(str(body.get("method") or ""), dict(body.get("params") or {}))
                self._send_json(200, resp)
                return

            if self.path == "/session/disconnect":
                status, sess = state.auth_session(self.headers.get("Authorization") or "")
                if status != 200 or sess is None:
                    self._send_json(status, {"ok": False, "error": "session_invalid"})
                    return
                state.disconnect(sess["sessionId"])
                self._send_json(200, {"ok": True})
                return

            self._send_json(404, {"ok": False, "error": "not_found"})

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, port


# ======================================================================
# Stdio MCP 子进程测试驱动
# ======================================================================

class StdioMcpHarness:
    """拉起真实 car_mcp_server.py 子进程并进行同步 JSON-RPC 2.0 交互。"""

    def __init__(
        self,
        extra_env: Optional[dict[str, str]] = None,
        state_file: Optional[Path] = None,
    ) -> None:
        env = os.environ.copy()
        for k in (
            "CAR_RELAY_URL",
            "CAR_RELAY_SECRET",
            "CAR_LAN_URL",
            "CAR_PAIR_CODE",
            "CAR_CLIENT_NAME",
            "CAR_STATE_FILE",
            "CAR_DEFAULT_SLOT",
        ):
            env.pop(k, None)
        # 每进程独立 state，避免污染 ~/.jimu-car-remote/sessions.json 或用例互串
        if state_file is None:
            fd, path = tempfile.mkstemp(prefix="car-mcp-test-", suffix=".json")
            os.close(fd)
            self._state_file = Path(path)
            try:
                self._state_file.unlink()
            except OSError:
                pass
        else:
            self._state_file = Path(state_file)
        env["CAR_STATE_FILE"] = str(self._state_file)
        if extra_env:
            env.update(extra_env)
            if "CAR_STATE_FILE" not in extra_env:
                env["CAR_STATE_FILE"] = str(self._state_file)
        self.proc = subprocess.Popen(
            [sys.executable, str(SERVER_SCRIPT)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            env=env,
        )
        self._next_id = 1

    def send_raw(self, text_line: str) -> None:
        assert self.proc.stdin is not None
        self.proc.stdin.write((text_line + "\n").encode("utf-8"))
        self.proc.stdin.flush()

    def send_notification(self, method: str, params: Optional[dict[str, Any]] = None) -> None:
        msg: dict[str, Any] = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            msg["params"] = params
        self.send_raw(json.dumps(msg, ensure_ascii=False))

    def request(
        self,
        method: str,
        params: Optional[dict[str, Any]] = None,
        req_id: Any = None,
    ) -> dict[str, Any]:
        if req_id is None:
            req_id = self._next_id
            self._next_id += 1
        msg: dict[str, Any] = {"jsonrpc": "2.0", "id": req_id, "method": method}
        if params is not None:
            msg["params"] = params
        self.send_raw(json.dumps(msg, ensure_ascii=False))
        return self.read_response()

    def read_response(self) -> dict[str, Any]:
        assert self.proc.stdout is not None
        raw = self.proc.stdout.readline()
        if not raw:
            stderr_out = self.proc.stderr.read().decode("utf-8", errors="replace") if self.proc.stderr else ""
            raise RuntimeError(f"MCP 子进程提前退出，stderr:\n{stderr_out}")
        return json.loads(raw.decode("utf-8"))

    def call_tool(self, name: str, arguments: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        resp = self.request("tools/call", {"name": name, "arguments": arguments or {}})
        if "error" in resp:
            raise AssertionError(f"tools/call 返回 JSON-RPC error: {resp['error']}")
        return resp["result"]

    def close(self) -> str:
        if self.proc.stdin:
            try:
                self.proc.stdin.close()
            except Exception:
                pass
        self.proc.wait(timeout=5)
        stderr_out = self.proc.stderr.read().decode("utf-8", errors="replace") if self.proc.stderr else ""
        if self.proc.stdout:
            self.proc.stdout.close()
        if self.proc.stderr:
            self.proc.stderr.close()
        try:
            if self._state_file.exists():
                self._state_file.unlink()
        except OSError:
            pass
        return stderr_out


# ======================================================================
# 自动化测试用例
# ======================================================================

class TestUrlAndEnvInit(unittest.TestCase):
    def test_relay_url_normalization(self) -> None:
        self.assertEqual(normalize_relay_url("wss://car.example.com/ws/device"), "https://car.example.com")
        self.assertEqual(normalize_relay_url("wss://car.example.com/prefix/ws/device/"), "https://car.example.com/prefix")
        self.assertEqual(normalize_relay_url("ws://127.0.0.1:18754/ws/device"), "http://127.0.0.1:18754")
        self.assertEqual(normalize_relay_url("https://car.example.com/"), "https://car.example.com")
        self.assertEqual(normalize_relay_url("http://10.0.0.2:18754/ws/device"), "http://10.0.0.2:18754")
        self.assertEqual(normalize_lan_url("192.168.1.88:18753/"), "http://192.168.1.88:18753")
        self.assertEqual(normalize_pair_code("k7m9-p4x2"), "K7M9P4X2")

    def test_env_without_pair_code_starts_cleanly(self) -> None:
        old = {k: os.environ.get(k) for k in ("CAR_RELAY_URL", "CAR_PAIR_CODE")}
        try:
            os.environ["CAR_RELAY_URL"] = "wss://relay.example.invalid/ws/device"
            os.environ.pop("CAR_PAIR_CODE", None)
            client = CarClient()
            self.assertEqual(client.default_relay_url, "https://relay.example.invalid")
            self.assertFalse(client.is_connected)
            self.assertIsNone(client.auto_pair_from_env())
        finally:
            for k, v in old.items():
                if v is None:
                    os.environ.pop(k, None)
                else:
                    os.environ[k] = v


class TestMcpEndToEnd(unittest.TestCase):
    def setUp(self) -> None:
        self.state = MockCarState(relay_secret="top-secret-820a")
        self.httpd, self.port = start_mock_server(self.state)
        self.tmp_dir = tempfile.TemporaryDirectory()

    def tearDown(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.tmp_dir.cleanup()

    def test_stdio_protocol_and_relay_full_lifecycle(self) -> None:
        # 仅配 CAR_RELAY_URL 与 CAR_RELAY_SECRET（不配 CAR_PAIR_CODE），验证启动零报错
        relay_ws_url = f"ws://127.0.0.1:{self.port}/ws/device"
        mcp = StdioMcpHarness(
            extra_env={
                "CAR_RELAY_URL": relay_ws_url,
                "CAR_RELAY_SECRET": "top-secret-820a",
                "CAR_CLIENT_NAME": "UnitTest-AI",
            }
        )
        try:
            # 1. initialize (2024-11-05)
            init_resp = mcp.request(
                "initialize",
                {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": {"name": "pytest-mock", "version": "1.0"},
                },
                req_id=0,  # 校验 id=0 不被当成 falsy
            )
            self.assertEqual(init_resp["id"], 0)
            self.assertEqual(init_resp["result"]["protocolVersion"], "2024-11-05")
            self.assertIn("tools", init_resp["result"]["capabilities"])

            # 2. notifications/initialized + 未知 notification（不得有任何响应）
            mcp.send_notification("notifications/initialized")
            mcp.send_notification("notifications/custom_unknown", {"foo": "bar"})

            # 3. ping & 协议版本 2025-03-26 校验
            ping_resp = mcp.request("ping")
            self.assertEqual(ping_resp["result"], {})
            init_2025 = mcp.request(
                "initialize",
                {"protocolVersion": "2025-03-26", "capabilities": {}},
            )
            self.assertEqual(init_2025["result"]["protocolVersion"], "2025-03-26")

            # 4. 错误码校验：未知方法、未知工具、损坏 JSON
            err_method = mcp.request("nonexistent/method")
            self.assertEqual(err_method["error"]["code"], -32601)
            err_tool = mcp.request("tools/call", {"name": "car_not_exist", "arguments": {}})
            self.assertEqual(err_tool["error"]["code"], -32602)
            mcp.send_raw("{broken-json")
            parse_err = mcp.read_response()
            self.assertEqual(parse_err["error"]["code"], -32700)

            # 5. tools/list 校验 15 个工具完整且 schema 合法
            list_resp = mcp.request("tools/list")
            tools = list_resp["result"]["tools"]
            self.assertEqual(len(tools), 15)
            names = {t["name"] for t in tools}
            self.assertEqual(names, EXPECTED_TOOLS)
            pair_schema = next(t for t in tools if t["name"] == "car_pair")["inputSchema"]
            self.assertIn("slot", pair_schema.get("required", []))
            for t in tools:
                self.assertTrue(t.get("description"), f"tool {t['name']} missing description")
                schema = t["inputSchema"]
                self.assertEqual(schema["type"], "object")
                self.assertIsInstance(schema["properties"], dict)
                for req_key in schema.get("required", []):
                    self.assertIn(req_key, schema["properties"], f"{t['name']} required {req_key} not in properties")

            # 6. 未配对时调用 car_shell -> 清晰引导先调 car_pair
            unpaired_shell = mcp.call_tool("car_shell", {"command": "id"})
            self.assertTrue(unpaired_shell.get("isError"))
            unpaired_text = unpaired_shell["content"][0]["text"]
            self.assertIn("car_pair", unpaired_text)

            unpaired_status = mcp.call_tool("car_status")
            self.assertFalse(unpaired_status.get("isError", False))
            status_obj = json.loads(unpaired_status["content"][0]["text"])
            self.assertFalse(status_obj["connected"])

            # 7. Relay 错误密钥校验
            self.state.register_code("K7M9-P4X2")
            bad_secret = mcp.call_tool(
                "car_pair",
                {"slot": "t1", "pair_code": "K7M9-P4X2", "relay_secret": "wrong-secret"},
            )
            self.assertTrue(bad_secret.get("isError"))
            self.assertIn("401", bad_secret["content"][0]["text"])

            # 8. car_pair 配对成功（使用环境变量里的 ws://.../ws/device 与正确密钥）
            pair_ok = mcp.call_tool("car_pair", {"slot": "t1", "pair_code": "k7m9-p4x2"})
            self.assertFalse(pair_ok.get("isError", False))
            pair_data = json.loads(pair_ok["content"][0]["text"])
            self.assertTrue(pair_data["connected"])
            self.assertEqual(pair_data["slot"], "t1")
            self.assertEqual(pair_data["mode"], "relay")
            self.assertTrue(pair_data["redBorderActive"])
            self.assertTrue(self.state.red_border_active)

            # 9. 二次使用同一配对码 -> 必须失败 (410 already_claimed)
            pair_dup = mcp.call_tool("car_pair", {"slot": "t1b", "pair_code": "K7M9P4X2"})
            self.assertTrue(pair_dup.get("isError"))
            dup_data = json.loads(pair_dup["content"][0]["text"])
            self.assertEqual(dup_data["error"], "already_claimed")
            self.assertEqual(dup_data["statusCode"], 410)

            # 10. car_status(include_audit=True)
            st_res = mcp.call_tool("car_status", {"include_audit": True, "audit_limit": 20})
            st_data = json.loads(st_res["content"][0]["text"])
            self.assertTrue(st_data["connected"])
            self.assertEqual(st_data["deviceInfo"]["uid"], 1000)
            self.assertIn("auditLog", st_data)

            # 11. car_shell & car_adb_manage
            sh_res = mcp.call_tool("car_shell", {"command": "getprop ro.build.display.id", "engine": "system_sh"})
            sh_data = json.loads(sh_res["content"][0]["text"])
            self.assertEqual(sh_data["exitCode"], 0)
            self.assertIn("getprop ro.build.display.id", sh_data["stdout"])

            adb_res = mcp.call_tool("car_adb_manage", {"action": "enable_wireless", "port": 5555})
            adb_data = json.loads(adb_res["content"][0]["text"])
            self.assertTrue(adb_data["wirelessEnabled"])

            # 12. car_screenshot：原生 ImageContent + metadata TextContent + save_path 落盘
            save_png = Path(self.tmp_dir.name) / "shot" / "screen.png"
            shot_res = mcp.call_tool(
                "car_screenshot",
                {"format": "png", "scale": 0.5, "save_path": str(save_png)},
            )
            self.assertFalse(shot_res.get("isError", False))
            self.assertEqual(len(shot_res["content"]), 2)
            img_item, meta_item = shot_res["content"]
            self.assertEqual(img_item["type"], "image")
            self.assertEqual(img_item["mimeType"], "image/png")
            decoded_png = base64.b64decode(img_item["data"])
            self.assertEqual(decoded_png, PNG_BYTES)
            self.assertTrue(save_png.is_file())
            self.assertEqual(save_png.read_bytes(), PNG_BYTES)
            meta_obj = json.loads(meta_item["text"])
            self.assertEqual(meta_obj["width"], 960)
            self.assertEqual(meta_obj["height"], 540)
            self.assertEqual(meta_obj["capturePath"], "surface_control")

            # 13. car_ui_tree
            ui_res = mcp.call_tool("car_ui_tree", {"only_interactive": True, "enable_accessibility": True})
            ui_data = json.loads(ui_res["content"][0]["text"])
            self.assertEqual(ui_data["nodes"][0]["text"], "刷新配对码")
            self.assertTrue(ui_data["enableAccessibility"]["enabled"])

            # 14. car_input(screenshot_after=True) + 中文文本输入 + 快捷按键
            inp_res = mcp.call_tool(
                "car_input",
                {
                    "action": "tap",
                    "x": 960,
                    "y": 540,
                    "screenshot_after": True,
                    "after_delay_ms": 10,
                    "screenshot_format": "jpeg",
                },
            )
            self.assertEqual(len(inp_res["content"]), 2)
            self.assertEqual(inp_res["content"][0]["type"], "image")
            self.assertEqual(inp_res["content"][0]["mimeType"], "image/jpeg")
            self.assertEqual(base64.b64decode(inp_res["content"][0]["data"]), JPEG_BYTES)
            inp_meta = json.loads(inp_res["content"][1]["text"])
            self.assertEqual(inp_meta["input"]["method"], "input.tap")
            self.assertEqual(inp_meta["screenshot"]["mimeType"], "image/jpeg")

            txt_res = mcp.call_tool("car_input", {"action": "text", "text": "领克05远程测试", "clear_first": True})
            txt_data = json.loads(txt_res["content"][0]["text"])
            self.assertEqual(txt_data["params"]["text"], "领克05远程测试")

            back_res = mcp.call_tool("car_input", {"action": "back"})
            back_data = json.loads(back_res["content"][0]["text"])
            self.assertEqual(back_data["params"]["key"], "BACK")

            # 15. car_app (list / logcat / install with local_apk_path)
            app_list = json.loads(mcp.call_tool("car_app", {"action": "list", "query": "uestcit"})["content"][0]["text"])
            self.assertEqual(app_list["method"], "app.list")

            logcat = json.loads(mcp.call_tool("car_app", {"action": "logcat", "lines": 50, "filter": "RemoteMcp"})["content"][0]["text"])
            self.assertEqual(logcat["count"], 2)

            fake_apk = Path(self.tmp_dir.name) / "demo.apk"
            fake_apk.write_bytes(b"PK\x03\x04" + os.urandom(4096))
            install_res = json.loads(
                mcp.call_tool("car_app", {"action": "install", "local_apk_path": str(fake_apk)})["content"][0]["text"]
            )
            self.assertTrue(install_res["push"]["verified"])
            self.assertEqual(install_res["install"]["params"]["apkPath"], "/data/local/tmp/demo.apk")

            # 16. car_probe / car_adaptapi / car_reflect / car_watch
            probe_res = json.loads(
                mcp.call_tool("car_probe", {"action": "class_inspect", "class_name": "android.os.Build"})["content"][0]["text"]
            )
            self.assertEqual(probe_res["method"], "probe.class_inspect")
            self.assertEqual(probe_res["echo"]["className"], "android.os.Build")

            adapt_res = json.loads(
                mcp.call_tool(
                    "car_adaptapi",
                    {
                        "action": "batch_scan",
                        "func_ids": ["0x20020100", "0x20020200"],
                        "zones": ["0x80000000"],
                        "include_supported_values": True,
                    },
                )["content"][0]["text"]
            )
            self.assertEqual(adapt_res["method"], "adaptapi.batch_scan")
            self.assertTrue(adapt_res["echo"]["includeSupportedValues"])

            ref_eval = json.loads(
                mcp.call_tool(
                    "car_reflect",
                    {
                        "action": "eval",
                        "root": {"kind": "class_static", "className": "com.ecarx.xui.adaptapi.car.Car", "method": "create"},
                        "save_handle": True,
                    },
                )["content"][0]["text"]
            )
            hid = ref_eval["handleId"]
            self.assertTrue(hid.startswith("h_"))
            ref_list = json.loads(mcp.call_tool("car_reflect", {"action": "handles"})["content"][0]["text"])
            self.assertIn(hid, ref_list["handles"])
            mcp.call_tool("car_reflect", {"action": "release", "handle_id": hid})

            watch_res = json.loads(
                mcp.call_tool(
                    "car_watch",
                    {
                        "kind": "adaptapi_function_watcher",
                        "duration_ms": 1000,
                        "max_events": 10,
                        "func_ids": ["0x20020100"],
                    },
                )["content"][0]["text"]
            )
            self.assertTrue(watch_res["unregistered"])
            self.assertEqual(len(watch_res["events"]), 1)

            # 17. car_file：文本读写 + 大文件多分片 push/pull 字节级往返校验 + 删除
            wt_res = json.loads(
                mcp.call_tool(
                    "car_file",
                    {"action": "write_text", "remote_path": "/sdcard/note.txt", "content": "第一行\n"},
                )["content"][0]["text"]
            )
            self.assertTrue(wt_res["ok"])
            mcp.call_tool(
                "car_file",
                {"action": "write_text", "remote_path": "/sdcard/note.txt", "content": "第二行\n", "append": True},
            )
            rt_res = json.loads(
                mcp.call_tool("car_file", {"action": "read_text", "remote_path": "/sdcard/note.txt"})["content"][0]["text"]
            )
            self.assertEqual(rt_res["content"], "第一行\n第二行\n")

            # 多分片二进制往返测试：600 KiB 经 64 KiB 分片推送再拉回，比对 SHA-256
            src_bin = Path(self.tmp_dir.name) / "payload_src.bin"
            dst_bin = Path(self.tmp_dir.name) / "payload_dst.bin"
            raw_payload = os.urandom(600 * 1024 + 137)
            src_bin.write_bytes(raw_payload)

            push_res = json.loads(
                mcp.call_tool(
                    "car_file",
                    {
                        "action": "push",
                        "local_path": str(src_bin),
                        "remote_path": "/sdcard/payload.bin",
                        "chunk_size": 65536,
                    },
                )["content"][0]["text"]
            )
            self.assertTrue(push_res["verified"])
            self.assertEqual(push_res["bytesTransferred"], len(raw_payload))
            self.assertEqual(push_res["chunks"], 10)

            pull_res = json.loads(
                mcp.call_tool(
                    "car_file",
                    {
                        "action": "pull",
                        "remote_path": "/sdcard/payload.bin",
                        "local_path": str(dst_bin),
                        "chunk_size": 65536,
                    },
                )["content"][0]["text"]
            )
            self.assertTrue(pull_res["verified"])
            self.assertEqual(
                hashlib.sha256(dst_bin.read_bytes()).hexdigest(),
                hashlib.sha256(raw_payload).hexdigest(),
            )

            del_res = json.loads(
                mcp.call_tool("car_file", {"action": "delete", "remote_path": "/sdcard/payload.bin"})["content"][0]["text"]
            )
            self.assertTrue(del_res["deleted"])

            # 18. car_disconnect -> 清空会话、撤掉红框、后续操作报错未配对
            disc = json.loads(mcp.call_tool("car_disconnect")["content"][0]["text"])
            self.assertTrue(disc["wasConnected"])
            self.assertTrue(disc["remoteConfirmed"])
            self.assertFalse(self.state.red_border_active)

            after_disc = mcp.call_tool("car_shell", {"command": "id"})
            self.assertTrue(after_disc.get("isError"))
            self.assertIn("car_pair", after_disc["content"][0]["text"])
        finally:
            mcp.close()

    def test_lan_mode_and_session_expiry_auto_cleanup(self) -> None:
        mcp = StdioMcpHarness()
        try:
            mcp.request("initialize", {"protocolVersion": "2025-03-26"})
            mcp.send_notification("notifications/initialized")

            self.state.register_code("LAN2-8899")
            pair = json.loads(
                mcp.call_tool(
                    "car_pair",
                    {
                        "slot": "lan1",
                        "pair_code": "LAN2-8899",
                        "mode": "lan",
                        "lan_url": f"http://127.0.0.1:{self.port}",
                    },
                )["content"][0]["text"]
            )
            self.assertEqual(pair["mode"], "lan")
            self.assertTrue(pair["connected"])

            sh = json.loads(mcp.call_tool("car_shell", {"command": "uname -a"})["content"][0]["text"])
            self.assertIn("uname -a", sh["stdout"])

            # 模拟车机端主动断线（返回 410），客户端应自动清空会话
            self.state.expire_all_sessions()
            expired_call = mcp.call_tool("car_shell", {"command": "id"})
            self.assertTrue(expired_call.get("isError"))
            self.assertIn("session_expired", expired_call["content"][0]["text"])

            # 本地会话已被自动清空，car_status 返回 connected=false
            st = json.loads(mcp.call_tool("car_status")["content"][0]["text"])
            self.assertFalse(st["connected"])
        finally:
            mcp.close()

    def test_cli_mode_with_state_file(self) -> None:
        state_file = Path(self.tmp_dir.name) / "cli_session.json"
        shot_file = Path(self.tmp_dir.name) / "cli_shot.jpg"
        self.state.register_code("CL12-3456")

        def run_cli(*cli_args: str) -> subprocess.CompletedProcess[bytes]:
            env = os.environ.copy()
            for k in ("CAR_RELAY_URL", "CAR_RELAY_SECRET", "CAR_LAN_URL", "CAR_PAIR_CODE"):
                env.pop(k, None)
            return subprocess.run(
                [sys.executable, str(SERVER_SCRIPT), *cli_args],
                capture_output=True,
                env=env,
                timeout=15,
            )

        # 未传 --state-file 时默认不落盘
        r0 = run_cli("--cli", "car_status")
        self.assertEqual(r0.returncode, 0)
        self.assertFalse(state_file.exists())

        # 1. --cli car_pair 配合 --state-file
        pair_args = json.dumps(
            {
                "slot": "cli1",
                "pair_code": "CL12-3456",
                "mode": "lan",
                "lan_url": f"http://127.0.0.1:{self.port}",
            }
        )
        r1 = run_cli("--state-file", str(state_file), "--cli", "car_pair", pair_args)
        self.assertEqual(r1.returncode, 0, msg=r1.stderr.decode("utf-8", errors="replace"))
        self.assertTrue(state_file.is_file())

        # 2. --cli car_screenshot 复用 state-file 会话并落盘
        shot_args = json.dumps({"format": "jpeg", "save_path": str(shot_file)})
        r2 = run_cli("--state-file", str(state_file), "--cli", "car_screenshot", shot_args)
        self.assertEqual(r2.returncode, 0, msg=r2.stderr.decode("utf-8", errors="replace"))
        r2_json = json.loads(r2.stdout.decode("utf-8"))
        self.assertEqual(r2_json["content"][0]["type"], "image")
        self.assertEqual(shot_file.read_bytes(), JPEG_BYTES)

        # 3. --cli car_disconnect 断开并自动清理 state-file
        r3 = run_cli("--state-file", str(state_file), "--cli", "car_disconnect")
        self.assertEqual(r3.returncode, 0, msg=r3.stderr.decode("utf-8", errors="replace"))
        self.assertFalse(state_file.exists())

    def test_multi_slot_resolve_persist_and_limit(self) -> None:
        """多槽：resolve 规则、断 A 保 B、v1→v2 迁移、槽上限。"""
        self.assertEqual(normalize_slot_name("dcy11"), "dcy11")
        with self.assertRaises(CarClientError):
            normalize_slot_name("bad slot!")

        def fake_session(sid: str) -> CarSession:
            return CarSession(
                mode="lan",
                endpoint=f"http://127.0.0.1:{self.port}",
                session_id=sid,
                session_token=f"tok-{sid}",
                expires_at_ms=int(time.time() * 1000) + 600_000,
                client_name="Test",
                device_meta={"product": sid},
            )

        client = CarClient()
        state_path = Path(self.tmp_dir.name) / "multi_sessions.json"
        client.set_state_file(state_path)

        client._put_session("car_a", fake_session("s_a"))
        # 单槽时可省略 slot
        name, sess = client.resolve_slot(None)
        self.assertEqual(name, "car_a")
        self.assertEqual(sess.session_id, "s_a")

        client._put_session("car_b", fake_session("s_b"))
        with self.assertRaises(CarClientError) as ctx:
            client.resolve_slot(None)
        self.assertEqual(ctx.exception.code, "slot_required")

        name_b, sess_b = client.resolve_slot("car_b")
        self.assertEqual(name_b, "car_b")
        self.assertEqual(sess_b.session_id, "s_b")

        # 持久化为 v2
        self.assertTrue(state_path.is_file())
        raw = json.loads(state_path.read_text(encoding="utf-8"))
        self.assertEqual(raw["version"], 2)
        self.assertIn("car_a", raw["slots"])
        self.assertIn("car_b", raw["slots"])

        # 断 A 不影响 B（仅本地 drop，不走远端）
        client.clear_session("car_a")
        self.assertEqual(client.slot_count, 1)
        name2, _ = client.resolve_slot(None)
        self.assertEqual(name2, "car_b")

        # v1 → v2 迁移
        legacy = Path(self.tmp_dir.name) / "legacy_session.json"
        legacy.write_text(
            json.dumps(fake_session("s_legacy").to_state_dict(), ensure_ascii=False),
            encoding="utf-8",
        )
        client2 = CarClient()
        self.assertTrue(client2.load_state_file(legacy))
        self.assertEqual(client2.slot_count, 1)
        self.assertEqual(client2.resolve_slot(None)[0], client2.default_slot_name)

        # 槽上限
        client3 = CarClient()
        for i in range(MAX_SLOTS):
            client3._put_session(f"s{i}", fake_session(f"id{i}"))
        with self.assertRaises(CarClientError) as lim:
            client3._put_session("overflow", fake_session("idX"))
        self.assertEqual(lim.exception.code, "slot_limit")

    def test_multi_slot_e2e_two_cars(self) -> None:
        """端到端：两槽并行 pair，省略 slot 报错，断一槽后另一槽仍可用。"""
        mcp = StdioMcpHarness()
        try:
            mcp.request("initialize", {"protocolVersion": "2025-03-26"})
            mcp.send_notification("notifications/initialized")

            self.state.register_code("AAA1-1111")
            self.state.register_code("BBB2-2222")
            lan = f"http://127.0.0.1:{self.port}"

            a = json.loads(
                mcp.call_tool(
                    "car_pair",
                    {"slot": "alpha", "pair_code": "AAA1-1111", "mode": "lan", "lan_url": lan},
                )["content"][0]["text"]
            )
            self.assertEqual(a["slot"], "alpha")

            b = json.loads(
                mcp.call_tool(
                    "car_pair",
                    {"slot": "beta", "pair_code": "BBB2-2222", "mode": "lan", "lan_url": lan},
                )["content"][0]["text"]
            )
            self.assertEqual(b["slot"], "beta")

            slots = json.loads(mcp.call_tool("car_slots")["content"][0]["text"])
            self.assertEqual(slots["slotCount"], 2)
            names = {s["slot"] for s in slots["slots"]}
            self.assertEqual(names, {"alpha", "beta"})

            # ≥2 槽省略 slot → 错误
            miss = mcp.call_tool("car_shell", {"command": "id"})
            self.assertTrue(miss.get("isError"))
            self.assertIn("slot_required", miss["content"][0]["text"])

            sh_a = json.loads(
                mcp.call_tool("car_shell", {"slot": "alpha", "command": "echo alpha"})["content"][0]["text"]
            )
            self.assertEqual(sh_a["exitCode"], 0)

            disc_a = json.loads(
                mcp.call_tool("car_disconnect", {"slot": "alpha"})["content"][0]["text"]
            )
            self.assertTrue(disc_a["wasConnected"])
            self.assertEqual(disc_a["slot"], "alpha")

            # beta 仍在，可省略 slot
            st = json.loads(mcp.call_tool("car_status")["content"][0]["text"])
            self.assertTrue(st["connected"])
            self.assertEqual(st["slot"], "beta")
            self.assertEqual(st["slotCount"], 1)
        finally:
            mcp.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
