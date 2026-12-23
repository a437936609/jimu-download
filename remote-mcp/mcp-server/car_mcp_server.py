#!/usr/bin/env python3
"""
car_mcp_server.py — 领克车机远程 MCP 服务端（纯 Python 3.13 标准库，零外部依赖）

特性：
- 严格遵循 MCP stdio JSON-RPC 2.0 规范（兼容协议版本 2024-11-05 与 2025-03-26）
- 逐行读取 UTF-8 stdin JSON，向 stdout 输出单行 JSON，所有诊断日志仅写入 stderr
- 完整暴露 15 个车机远程运维、可视化控制、文件传输、动态探针与实时监听工具
- 单进程多槽：可同时连接多辆不同车（slot），状态落盘 sessions.json
- 支持 --cli <tool_name> '[json_args]' 与可选 --state-file <path> 命令行调试模式
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import sys
import time
import traceback
from pathlib import Path
from typing import Any, Callable, Optional

# 确保同目录模块可直接导入（即便通过绝对路径从其他工作目录启动）
_SCRIPT_DIR = Path(__file__).resolve().parent
if str(_SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(_SCRIPT_DIR))

from car_client import (  # noqa: E402
    CarClient,
    CarClientError,
    CarNotPairedError,
    DEFAULT_CHUNK_SIZE,
    default_state_file_path,
)

SERVER_NAME = "lynkco-car-remote-mcp"
SERVER_VERSION = "1.1.0"
SUPPORTED_PROTOCOL_VERSIONS = ("2025-03-26", "2024-11-05")
DEFAULT_PROTOCOL_VERSION = "2025-03-26"

SERVER_INSTRUCTIONS = (
    "用于通过一次性配对码安全连接并远程控制/调试领克车机（积木下载器远程 MCP）。"
    "支持单 MCP 多槽：同时连接多辆不同车时，car_pair 必须传 slot（如 dcy11），后续工具在 ≥2 槽时也必须带同名 slot；"
    "仅 1 槽时可省略 slot。可用 car_slots 查看当前槽位。"
    "若尚未连接，请先让用户在车机端「积木下载器 → 远程 MCP」页面获取 8 位一次性配对码，并调用 car_pair(slot=..., pair_code=...)。"
    "连接成功后车机将亮起全屏红框。未让断开不要主动 disconnect；确需断开时对指定 slot 调用 car_disconnect，勿滥用 all=true。"
)

_SLOT_PROP: dict[str, Any] = {
    "type": "string",
    "description": (
        "多车槽名（^[a-zA-Z0-9_-]{1,32}$，如 dcy11、car2）。"
        "仅连接 1 个槽时可省略；已连接 ≥2 个槽时必填。"
    ),
}


def _log(msg: str) -> None:
    """所有诊断日志只写 stderr，绝不污染 stdout JSON-RPC 通道。"""
    try:
        sys.stderr.write(f"[{SERVER_NAME}] {msg}\n")
        sys.stderr.flush()
    except Exception:
        pass


def _json_text(obj: Any) -> str:
    return json.dumps(obj, ensure_ascii=False, indent=2)


def _text_result(obj: Any, is_error: bool = False) -> dict[str, Any]:
    text = obj if isinstance(obj, str) else _json_text(obj)
    res: dict[str, Any] = {
        "content": [{"type": "text", "text": text}],
    }
    if is_error:
        res["isError"] = True
    return res


def _clean_dict(d: dict[str, Any]) -> dict[str, Any]:
    return {k: v for k, v in d.items() if v is not None}


def _as_bool(val: Any, default: bool = False) -> bool:
    if val is None:
        return default
    if isinstance(val, bool):
        return val
    if isinstance(val, str):
        low = val.strip().lower()
        if low in ("true", "1", "yes", "on"):
            return True
        if low in ("false", "0", "no", "off"):
            return False
    return bool(val)


def _as_int(val: Any, default: Optional[int] = None, name: str = "param") -> Optional[int]:
    if val is None:
        return default
    if isinstance(val, bool):
        raise CarClientError(f"参数 {name} 应为整数，不能为布尔值", code="invalid_params")
    try:
        if isinstance(val, str):
            s = val.strip()
            return int(s, 0)
        return int(val)
    except (TypeError, ValueError) as exc:
        raise CarClientError(f"参数 {name} 无法解析为整数: {val!r}", code="invalid_params") from exc


def _as_float(val: Any, default: Optional[float] = None, name: str = "param") -> Optional[float]:
    if val is None:
        return default
    if isinstance(val, bool):
        raise CarClientError(f"参数 {name} 应为数字，不能为布尔值", code="invalid_params")
    try:
        return float(val)
    except (TypeError, ValueError) as exc:
        raise CarClientError(f"参数 {name} 无法解析为数字: {val!r}", code="invalid_params") from exc


def _require_str(args: dict[str, Any], key: str, aliases: tuple[str, ...] = ()) -> str:
    for k in (key, *aliases):
        val = args.get(k)
        if val is not None and str(val).strip():
            return str(val).strip()
    raise CarClientError(f"缺少必填参数: {key}", code="invalid_params")


# ======================================================================
# 15 个 MCP 工具严格 JSON Schema 定义
# ======================================================================

TOOL_DEFINITIONS: list[dict[str, Any]] = [
    {
        "name": "car_pair",
        "description": (
            "使用车机屏幕显示的 8 位一次性配对码建立远程 MCP 会话（支持自定义公网转发 Relay 或局域网/adb forward 直连）。"
            "必须指定 slot 槽名以便多车并行；同名槽会替换本地该槽会话，不影响其它槽。"
            "配对成功后一次性配对码立即作废，且车机将亮起全屏红色安全边框提醒。\n"
            "Pair with the car using the 8-character one-time pair code shown on the car screen "
            "(supports custom relay server or LAN / adb forward direct mode). slot is required for multi-car."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "slot": {
                    "type": "string",
                    "description": "必填槽名（^[a-zA-Z0-9_-]{1,32}$，如 dcy11、car2），用于多车隔离。",
                },
                "pair_code": {
                    "type": "string",
                    "description": "车机屏幕展示的 8 位一次性配对码（如 K7M9-P4X2，忽略大小写与横杠）。",
                },
                "server_url": {
                    "type": "string",
                    "description": "可选自定义公网转发服务器地址（兼容 https/http/wss/ws，自动去除尾部 /ws/device；未填时回退 CAR_RELAY_URL）。",
                },
                "lan_url": {
                    "type": "string",
                    "description": "可选局域网或 adb forward 直连地址（默认 http://127.0.0.1:18753 或 CAR_LAN_URL）。",
                },
                "mode": {
                    "type": "string",
                    "enum": ["auto", "relay", "lan"],
                    "default": "auto",
                    "description": "连接模式：auto（自动判断）、relay（公网转发）或 lan（局域网/USB 转发直连）。",
                },
                "relay_secret": {
                    "type": "string",
                    "description": "可选转发服务器接入密钥 X-Relay-Secret（未填时回退 CAR_RELAY_SECRET）。",
                },
                "client_name": {
                    "type": "string",
                    "description": "显示在车机红框与审计日志中的客户端标识名称（默认 AI-MCP）。",
                },
            },
            "required": ["slot", "pair_code"],
        },
    },
    {
        "name": "car_disconnect",
        "description": (
            "主动断开指定槽（或全部槽）的车机远程 MCP 会话，通知车机立即撤除全屏红框并销毁一次性会话令牌。"
            "多槽时须传 slot 或 all=true；勿在未获用户明示时断开。\n"
            "Disconnect a slot or all car remote sessions."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "slot": dict(_SLOT_PROP),
                "all": {
                    "type": "boolean",
                    "default": False,
                    "description": "为 true 时断开全部槽（慎用；须用户明示）。",
                },
            },
        },
    },
    {
        "name": "car_slots",
        "description": (
            "列出本机 MCP 当前全部车机槽位摘要（slot / sessionId / TTL / deviceMeta），不含 sessionToken。\n"
            "List all active multi-car slots without exposing session tokens."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {},
        },
    },
    {
        "name": "car_status",
        "description": (
            "查询指定槽的 MCP 连接状态、会话剩余时间及车机系统快照（device.info：UID、车型/型号、分辨率、网络、无线 ADB 5555、无障碍状态），"
            "并可选拉取车机端近期审计日志（device.audit_log）。\n"
            "Query connection status, remaining session TTL, live car device.info, and optional device.audit_log."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "include_audit": {
                    "type": "boolean",
                    "default": False,
                    "description": "是否同时拉取车机端近期远程操作审计日志。",
                },
                "audit_limit": {
                    "type": "integer",
                    "default": 50,
                    "minimum": 1,
                    "maximum": 200,
                    "description": "拉取审计日志的最大条数（默认 50）。",
                },
            },
        },
    },
    {
        "name": "car_shell",
        "description": (
            "在车机上执行 Shell / ADB 命令。支持双引擎：UID 1000 system_sh 与车机本机环回 127.0.0.1:5555 local_adbd (UID 2000)。\n"
            "Execute a shell/ADB command on the car using auto, system_sh (UID 1000), or local_adbd (UID 2000)."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "command": {
                    "type": "string",
                    "description": "要在车机执行的 Shell 命令。",
                },
                "engine": {
                    "type": "string",
                    "enum": ["auto", "system_sh", "local_adbd"],
                    "default": "auto",
                    "description": "执行引擎：auto（自动选择与回退）、system_sh（UID 1000）或 local_adbd（环回 ADB UID 2000）。",
                },
                "timeout_ms": {
                    "type": "integer",
                    "default": 15000,
                    "minimum": 1000,
                    "maximum": 120000,
                    "description": "命令执行超时毫秒数（默认 15000）。",
                },
                "max_output_bytes": {
                    "type": "integer",
                    "default": 65536,
                    "minimum": 1024,
                    "maximum": 1048576,
                    "description": "stdout/stderr 最大返回字节数（默认 65536）。",
                },
                "auto_enable_adb": {
                    "type": "boolean",
                    "default": True,
                    "description": "使用 local_adbd 且 5555 未就绪时，是否自动尝试开启车机无线 ADB。",
                },
            },
            "required": ["command"],
        },
    },
    {
        "name": "car_adb_manage",
        "description": (
            "管理车机无线 ADB 5555 端口状态与本机环回 ADB RSA 密钥预授权（支持 UID 1000 免弹窗授权）。\n"
            "Manage car wireless ADB (port 5555) and loopback RSA key authorization."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["status", "enable_wireless", "restore_wireless", "authorize_local_key"],
                    "description": "操作类型：status（查询状态）、enable_wireless（开启无线 ADB 5555）、restore_wireless（恢复原配置）、authorize_local_key（预授权环回 ADB 密钥）。",
                },
                "port": {
                    "type": "integer",
                    "default": 5555,
                    "minimum": 1024,
                    "maximum": 65535,
                    "description": "可选无线 ADB 端口号（默认 5555，仅 enable_wireless 时生效）。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_screenshot",
        "description": (
            "截取车机实时屏幕画面（支持 SurfaceControl 高速截屏与 ADB/Shell 兜底），以 MCP 原生图片（ImageContent）返回供视觉分析，"
            "同时返回分辨率、耗时、采集路径等元信息，可选落盘保存至本地文件。\n"
            "Capture a live car screenshot and return it as native MCP ImageContent plus metadata text (and optional save_path)."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "scale": {
                    "type": "number",
                    "default": 0.5,
                    "minimum": 0.1,
                    "maximum": 1.0,
                    "description": "缩放比例（默认 0.5，对 1920×1080 屏输出 960×540，兼顾清晰度与速度）。",
                },
                "format": {
                    "type": "string",
                    "enum": ["jpeg", "png"],
                    "default": "jpeg",
                    "description": "图像编码格式：jpeg（体积小更快）或 png（无损）。",
                },
                "quality": {
                    "type": "integer",
                    "default": 75,
                    "minimum": 10,
                    "maximum": 100,
                    "description": "JPEG 压缩质量（10~100，默认 75）。",
                },
                "display_id": {
                    "type": "integer",
                    "default": 0,
                    "minimum": 0,
                    "description": "屏幕 Display ID（0 为主中控屏，>0 可尝试副屏/仪表屏）。",
                },
                "method": {
                    "type": "string",
                    "enum": ["auto", "surface_control", "local_adbd", "system_sh"],
                    "default": "auto",
                    "description": "采集路径：auto、surface_control、local_adbd 或 system_sh。",
                },
                "save_path": {
                    "type": "string",
                    "description": "可选电脑本地保存路径；传入后会将截图同步解码写入该文件。",
                },
            },
        },
    },
    {
        "name": "car_ui_tree",
        "description": (
            "获取车机当前实时 UI 控件层级树与前台 Activity（优先走无障碍服务，可选自动启用无障碍服务或使用 uiautomator 兜底）。\n"
            "Inspect the car's live UI accessibility hierarchy tree and foreground Activity."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "only_interactive": {
                    "type": "boolean",
                    "default": False,
                    "description": "是否仅返回可交互（clickable/scrollable/editable/有文本）节点以压缩体积。",
                },
                "max_depth": {
                    "type": "integer",
                    "default": 18,
                    "minimum": 1,
                    "maximum": 64,
                    "description": "最大节点遍历深度（默认 18）。",
                },
                "query_text": {
                    "type": "string",
                    "description": "可选关键词过滤（匹配 text / contentDesc / resourceId）。",
                },
                "include_invisible": {
                    "type": "boolean",
                    "default": False,
                    "description": "是否包含不可见节点（默认 false）。",
                },
                "fallback_uiautomator": {
                    "type": "boolean",
                    "default": False,
                    "description": "无障碍不可用或需要强制校验时，使用 uiautomator dump XML 兜底解析。",
                },
                "enable_accessibility": {
                    "type": "boolean",
                    "default": False,
                    "description": "若为 true，先通过 UID 1000 自动追加启用远程无障碍服务再抓取 UI 树。",
                },
                "foreground_only": {
                    "type": "boolean",
                    "default": False,
                    "description": "若为 true，仅返回当前前台包名与 Activity（调用 ui.foreground）。",
                },
            },
        },
    },
    {
        "name": "car_input",
        "description": (
            "向车机注入远程交互事件：点击、长按、滑动、按键、中文文本输入、按 UI 控件节点精准点击，以及快捷返回/主页/多任务。"
            "支持 screenshot_after=true 在操作完成延迟后自动附带最新屏幕截图 ImageContent。\n"
            "Inject remote input events on the car (tap, long_press, swipe, keyevent, text, click_node, back, home, recents) "
            "with optional automatic post-action screenshot."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": [
                        "tap",
                        "long_press",
                        "swipe",
                        "keyevent",
                        "text",
                        "click_node",
                        "back",
                        "home",
                        "recents",
                    ],
                    "description": "操控动作类型。",
                },
                "x": {"type": "integer", "description": "tap / long_press 的 X 像素坐标（原屏坐标系）。"},
                "y": {"type": "integer", "description": "tap / long_press 的 Y 像素坐标（原屏坐标系）。"},
                "x1": {"type": "integer", "description": "swipe 起点 X 坐标。"},
                "y1": {"type": "integer", "description": "swipe 起点 Y 坐标。"},
                "x2": {"type": "integer", "description": "swipe 终点 X 坐标。"},
                "y2": {"type": "integer", "description": "swipe 终点 Y 坐标。"},
                "duration_ms": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 15000,
                    "description": "按压或滑动持续时长（毫秒；long_press 默认 700，swipe 默认 300）。",
                },
                "steps": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 200,
                    "description": "swipe 插值步数（可选）。",
                },
                "key": {
                    "oneOf": [{"type": "string"}, {"type": "integer"}],
                    "description": "keyevent 按键码或语义名（如 BACK, HOME, ENTER, VOLUME_UP, MEDIA_PLAY_PAUSE 或 4）。",
                },
                "long_press": {
                    "type": "boolean",
                    "default": False,
                    "description": "keyevent 是否长按触发。",
                },
                "text": {
                    "type": "string",
                    "description": "action=text 时要输入的文本（支持中文/Unicode）；action=click_node 时精确匹配节点文本。",
                },
                "clear_first": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=text 时输入前是否先清空输入框内容。",
                },
                "submit": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=text 时输入完毕后是否自动发送回车提交。",
                },
                "text_contains": {
                    "type": "string",
                    "description": "action=click_node 时模糊包含匹配的文本子串。",
                },
                "resource_id": {
                    "type": "string",
                    "description": "action=click_node 时匹配的控件 resourceId。",
                },
                "content_desc": {
                    "type": "string",
                    "description": "action=click_node 时匹配的 contentDescription。",
                },
                "index": {
                    "type": "integer",
                    "default": 0,
                    "minimum": 0,
                    "description": "action=click_node 多匹配时的目标索引（默认 0）。",
                },
                "use_accessibility_action": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=click_node 时是否优先调用无障碍 ACTION_CLICK。",
                },
                "screenshot_after": {
                    "type": "boolean",
                    "default": False,
                    "description": "若为 true，操作完成后等待 after_delay_ms 自动截图并返回 ImageContent。",
                },
                "after_delay_ms": {
                    "type": "integer",
                    "default": 600,
                    "minimum": 0,
                    "maximum": 10000,
                    "description": "screenshot_after=true 时截图前的等待毫秒数（默认 600）。",
                },
                "screenshot_scale": {
                    "type": "number",
                    "default": 0.5,
                    "minimum": 0.1,
                    "maximum": 1.0,
                    "description": "自动附图缩放比例（默认 0.5）。",
                },
                "screenshot_format": {
                    "type": "string",
                    "enum": ["jpeg", "png"],
                    "default": "jpeg",
                    "description": "自动附图格式（默认 jpeg）。",
                },
                "screenshot_quality": {
                    "type": "integer",
                    "default": 75,
                    "minimum": 10,
                    "maximum": 100,
                    "description": "自动附图 JPEG 质量（默认 75）。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_app",
        "description": (
            "车机应用与日志管理：列出已装应用、查询包详情、启动 Activity/Intent、强制停止应用、静默安装 APK（支持直接传本地 APK 自动推送再装）、抓取 Logcat 日志。\n"
            "Manage car apps and logs: list, info, start, stop, install APK, and capture structured logcat."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["list", "info", "start", "stop", "install", "logcat"],
                    "description": "操作类型。",
                },
                "package_name": {
                    "type": "string",
                    "description": "目标应用包名（info/stop 必填，start/logcat 可选）。",
                },
                "query": {
                    "type": "string",
                    "description": "list 时的包名或应用名过滤关键词。",
                },
                "filter": {
                    "type": "string",
                    "description": "list 时按范围过滤（all / third_party / disabled）；logcat 时为关键字或 tag 过滤条件。",
                },
                "include_system": {
                    "type": "boolean",
                    "default": True,
                    "description": "list 时是否包含系统应用（为 false 且未指定 filter 时自动映射为 third_party）。",
                },
                "limit": {
                    "type": "integer",
                    "default": 200,
                    "minimum": 1,
                    "maximum": 2000,
                    "description": "list 返回条数上限。",
                },
                "activity": {
                    "type": "string",
                    "description": "start 时指定的 Activity 类名。",
                },
                "component": {
                    "type": "string",
                    "description": "start 时指定的组件名（如 pkg/cls）。",
                },
                "intent_action": {
                    "type": "string",
                    "description": "start 时的 Intent Action（如 android.intent.action.VIEW）。",
                },
                "categories": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "start 时的可选 Intent Categories 列表。",
                },
                "data_uri": {
                    "type": "string",
                    "description": "start 时的 Intent Data URI。",
                },
                "mime_type": {
                    "type": "string",
                    "description": "start 时的 Intent MIME 类型。",
                },
                "extras": {
                    "type": "object",
                    "description": "start 时的 Intent Extras 键值字典。",
                },
                "flags": {
                    "type": "integer",
                    "description": "start 时的 Intent Flags 整数值。",
                },
                "apk_path": {
                    "type": "string",
                    "description": "install 时车机端 APK 文件路径。",
                },
                "apk_url": {
                    "type": "string",
                    "description": "install 时可选 HTTP/HTTPS 下载链接，由车机端直接下载并安装。",
                },
                "local_apk_path": {
                    "type": "string",
                    "description": "install 时可选电脑本地 APK 路径；传入时自动先分片推送到车机再静默安装。",
                },
                "remote_tmp_path": {
                    "type": "string",
                    "description": "配合 local_apk_path 使用的车机临时存放路径（默认 /data/local/tmp/<文件名>）。",
                },
                "delete_after": {
                    "type": "boolean",
                    "description": "install 完成后是否删除车机临时 APK 文件。",
                },
                "reinstall": {
                    "type": "boolean",
                    "default": True,
                    "description": "install 时是否允许覆盖安装（默认 true）。",
                },
                "grant_permissions": {
                    "type": "boolean",
                    "default": True,
                    "description": "install 时是否尝试自动授予运行时权限（默认 true）。",
                },
                "lines": {
                    "type": "integer",
                    "default": 200,
                    "minimum": 1,
                    "maximum": 5000,
                    "description": "logcat 返回的最近行数（默认 200）。",
                },
                "grep": {
                    "type": "string",
                    "description": "logcat 在车机 Java 侧做大小写无关子串过滤的关键词（若省略且传了 package_name 则自动按包名过滤）。",
                },
                "level": {
                    "type": "string",
                    "enum": ["V", "D", "I", "W", "E", "F"],
                    "description": "logcat 最低日志级别。",
                },
                "clear": {
                    "type": "boolean",
                    "default": False,
                    "description": "logcat 是否清空日志缓冲区。",
                },
                "buffer": {
                    "type": "string",
                    "description": "logcat 指定缓冲区（如 main / system / crash / events / radio / all，兼容别名 buffers）。",
                },
                "buffers": {
                    "type": "string",
                    "description": "buffer 的兼容别名。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_file",
        "description": (
            "车机文件系统操作：列目录、查文件元数据、文本读写、大文件分片推拉（自动校验最终大小）及删除。\n"
            "Manage car files: list, stat, read_text, write_text, chunked binary push/pull with size verification, and delete."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["list", "stat", "read_text", "write_text", "push", "pull", "delete"],
                    "description": "文件操作类型。",
                },
                "remote_path": {
                    "type": "string",
                    "description": "车机端文件或目录路径（也兼容别名 path）。",
                },
                "path": {
                    "type": "string",
                    "description": "remote_path 的兼容别名。",
                },
                "local_path": {
                    "type": "string",
                    "description": "电脑本地文件路径（push / pull 必填）。",
                },
                "content": {
                    "type": "string",
                    "description": "write_text 要写入的文本内容。",
                },
                "encoding": {
                    "type": "string",
                    "default": "utf-8",
                    "description": "read_text / write_text 文本编码（默认 utf-8）。",
                },
                "append": {
                    "type": "boolean",
                    "default": False,
                    "description": "write_text 是否以追加模式写入。",
                },
                "max_bytes": {
                    "type": "integer",
                    "default": 131072,
                    "minimum": 1,
                    "maximum": 4194304,
                    "description": "read_text 最大读取字节数（默认 131072）。",
                },
                "chunk_size": {
                    "type": "integer",
                    "default": DEFAULT_CHUNK_SIZE,
                    "minimum": 4096,
                    "maximum": 4194304,
                    "description": "push / pull 分片大小字节数（默认 262144 = 256KiB）。",
                },
                "recursive": {
                    "type": "boolean",
                    "default": False,
                    "description": "list / delete 是否递归操作。",
                },
                "limit": {
                    "type": "integer",
                    "default": 200,
                    "minimum": 1,
                    "maximum": 5000,
                    "description": "list 返回条目上限。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_probe",
        "description": (
            "车机系统静态与运行时探测（复用 intent-probe 探针能力）：执行只读探针、列出全部系统 Binder 服务、"
            "结构化查询任意 ContentProvider、反射内省任意类方法签名与静态常量、或发送测试广播。\n"
            "Static & runtime car system probing: run probes, service_list, provider_query, class_inspect, and broadcast."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["run", "service_list", "provider_query", "class_inspect", "broadcast"],
                    "description": "探测动作类型。",
                },
                "probe_type": {
                    "type": "string",
                    "description": "action=run 时的探针类型（package, package_scan, binder, class, platform_hint, service, bind_service, provider, receiver, apk_readable, props, network）。",
                },
                "target": {
                    "type": "string",
                    "description": "action=run 时的目标包名/服务名/类名/属性前缀等。",
                },
                "probes": {
                    "type": "array",
                    "items": {"type": "object"},
                    "description": "action=run 时的批量探针配置数组。",
                },
                "params": {
                    "type": "object",
                    "description": "action=run 时的附加透传参数字典。",
                },
                "filter": {
                    "type": "string",
                    "description": "action=service_list 时的服务名过滤子串。",
                },
                "uri": {
                    "type": "string",
                    "description": "action=provider_query 时的 ContentProvider URI（如 content://settings/global）。",
                },
                "projection": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "action=provider_query 返回列名列表。",
                },
                "selection": {
                    "type": "string",
                    "description": "action=provider_query SQL WHERE 过滤条件。",
                },
                "selection_args": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "action=provider_query WHERE 绑定参数数组。",
                },
                "sort_order": {
                    "type": "string",
                    "description": "action=provider_query 排序表达式。",
                },
                "class_name": {
                    "type": "string",
                    "description": "action=class_inspect 要内省的完整类名 FQCN。",
                },
                "member_filter": {
                    "type": "string",
                    "description": "action=class_inspect 成员名称过滤关键词。",
                },
                "include_constants": {
                    "type": "boolean",
                    "default": True,
                    "description": "action=class_inspect 是否提取静态常量值与十六进制表示。",
                },
                "include_inherited": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=class_inspect 是否包含父类继承的方法和字段。",
                },
                "limit": {
                    "type": "integer",
                    "default": 200,
                    "minimum": 1,
                    "maximum": 2000,
                    "description": "provider_query / class_inspect 的最大返回条目数。",
                },
                "intent_action": {
                    "type": "string",
                    "description": "action=broadcast 要发送的广播 Action。",
                },
                "package_name": {
                    "type": "string",
                    "description": "action=broadcast 可选限定目标包名。",
                },
                "component": {
                    "type": "string",
                    "description": "action=broadcast 可选目标组件 pkg/cls。",
                },
                "extras": {
                    "type": "object",
                    "description": "action=broadcast 附加 Extras 键值字典。",
                },
                "flags": {
                    "type": "integer",
                    "description": "action=broadcast 可选 Intent Flags。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_adaptapi",
        "description": (
            "吉利/领克 ECARX AdaptAPI 动态探测与调用：检索 1185 条 invoke-catalog 目录、冒烟测试工厂与子接口、"
            "读写车辆 ICarFunction 功能位、批量扫描功能×区域矩阵、或按目录/自由调用链执行 AdaptAPI 方法。\n"
            "Dynamic ECARX AdaptAPI exploration & invocation: catalog_search, factory_smoke, car_function, batch_scan, invoke."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["catalog_search", "factory_smoke", "car_function", "batch_scan", "invoke"],
                    "description": "AdaptAPI 动作类型。",
                },
                "factory": {
                    "type": "string",
                    "description": "catalog_search 或 factory_smoke 指定的工厂名/类全名。",
                },
                "factories": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "factory_smoke 批量冒烟的工厂列表。",
                },
                "domain": {
                    "type": "string",
                    "description": "catalog_search 领域过滤（如 hvac/car/audio/navi/lighting）。",
                },
                "query": {
                    "type": "string",
                    "description": "catalog_search 关键词搜索。",
                },
                "risk": {
                    "type": "string",
                    "description": "catalog_search 风险等级过滤（如 read_only / low / medium / high）。",
                },
                "trust": {
                    "type": "string",
                    "description": "catalog_search 可信度过滤。",
                },
                "limit": {
                    "type": "integer",
                    "default": 50,
                    "minimum": 1,
                    "maximum": 500,
                    "description": "catalog_search 最大返回条数。",
                },
                "op": {
                    "type": "string",
                    "enum": ["read", "write", "supported", "roundtrip"],
                    "default": "read",
                    "description": "action=car_function 的子操作（write/roundtrip 需车机开启允许写入开关）。",
                },
                "func_id": {
                    "oneOf": [{"type": "string"}, {"type": "integer"}],
                    "description": "ICarFunction 功能 ID（支持 '0x20020100' 十六进制或十进制）。",
                },
                "zone": {
                    "oneOf": [{"type": "string"}, {"type": "integer"}],
                    "description": "可选区域码（如 '0x80000000' 或整数；省略时走无 zone 重载）。",
                },
                "value": {
                    "oneOf": [
                        {"type": "integer"},
                        {"type": "number"},
                        {"type": "boolean"},
                        {"type": "string"},
                    ],
                    "description": "car_function write/roundtrip 要写入的功能值。",
                },
                "customize": {
                    "type": "number",
                    "description": "可选 float 自定义值（用于 get/setCustomizeFunctionValue）。",
                },
                "func_ids": {
                    "type": "array",
                    "items": {"oneOf": [{"type": "string"}, {"type": "integer"}]},
                    "description": "batch_scan 要批量扫描的 funcId 数组。",
                },
                "zones": {
                    "type": "array",
                    "items": {"oneOf": [{"type": "string"}, {"type": "integer"}]},
                    "description": "batch_scan 要交叉扫描的 zone 数组。",
                },
                "include_supported_values": {
                    "type": "boolean",
                    "default": False,
                    "description": "batch_scan 是否一并查询每个功能位支持的候选值列表。",
                },
                "catalog_id": {
                    "type": "string",
                    "description": "action=invoke 按目录 ID 直接调用。",
                },
                "factory_class": {
                    "type": "string",
                    "description": "action=invoke 自由调用时的工厂类全名。",
                },
                "obtain_getters": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "action=invoke 从工厂实例逐级调用的无参 getter 方法名链（如 ['getCarFunction']）。",
                },
                "method": {
                    "type": "string",
                    "description": "action=invoke 要调用的目标方法名。",
                },
                "arg_types": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "action=invoke 参数类型名数组（如 ['int', 'int']）。",
                },
                "args": {
                    "type": "array",
                    "items": {},
                    "description": "action=invoke 参数值数组（支持 '0x...' 与对象句柄 {'$ref': 'h_1'}）。",
                },
                "read_only": {
                    "type": "boolean",
                    "description": "action=invoke 声明是否为只读调用。",
                },
                "save_handle": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=invoke 是否将返回对象存入车机运行时句柄池（返回 h_N）。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_reflect",
        "description": (
            "车机进程内通用动态 Java 反射引擎与对象句柄池管理：支持从类静态方法、Context 系统服务、ServiceManager Binder、"
            "构造器或既有句柄出发进行多步链式调用，并支持保存/列出/释放临时对象句柄。\n"
            "General dynamic Java reflection engine and runtime object handle store (eval, handles, release)."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "action": {
                    "type": "string",
                    "enum": ["eval", "handles", "release"],
                    "description": "反射动作：eval（求值调用）、handles（列出当前句柄）、release（释放句柄）。",
                },
                "root": {
                    "type": "object",
                    "description": (
                        "action=eval 起点定义：{kind: 'class_static'|'context_service'|'service_binder'|'new_instance'|'handle', "
                        "className, serviceName, handleId, method, argTypes, args}。"
                    ),
                },
                "steps": {
                    "type": "array",
                    "items": {"type": "object"},
                    "description": "action=eval 连续链式调用步骤数组：[{method, argTypes, args, saveAs}]。",
                },
                "save_handle": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=eval 是否将最终返回值保存为对象句柄以便后续复用或监听。",
                },
                "read_only": {
                    "type": "boolean",
                    "description": "action=eval 声明是否为只读反射调用。",
                },
                "max_depth": {
                    "type": "integer",
                    "default": 3,
                    "minimum": 1,
                    "maximum": 8,
                    "description": "action=eval 结果序列化最大深度（默认 3）。",
                },
                "handle_id": {
                    "type": "string",
                    "description": "action=release 要释放的句柄 ID（如 'h_1'）。",
                },
                "clear_all": {
                    "type": "boolean",
                    "default": False,
                    "description": "action=release 是否一次性释放全部对象句柄。",
                },
            },
            "required": ["action"],
        },
    },
    {
        "name": "car_watch",
        "description": (
            "车机端实时事件与动态回调监听（按指定时长在车机侧收集事件并自动注销监听器，绝不泄漏）："
            "支持 AdaptAPI 功能值监听、动态 Proxy 接口回调监听、系统广播监听与 ContentObserver 监听。\n"
            "Watch live car events/callbacks with automatic cleanup: adaptapi_function_watcher, proxy_listener, broadcast, content_observer."
        ),
        "inputSchema": {
            "type": "object",
            "properties": {
                "kind": {
                    "type": "string",
                    "enum": [
                        "adaptapi_function_watcher",
                        "proxy_listener",
                        "broadcast",
                        "content_observer",
                    ],
                    "description": "监听类型。",
                },
                "duration_ms": {
                    "type": "integer",
                    "default": 10000,
                    "minimum": 500,
                    "maximum": 30000,
                    "description": "监听持续时间毫秒（默认 10000，上限 30000）。",
                },
                "max_events": {
                    "type": "integer",
                    "default": 100,
                    "minimum": 1,
                    "maximum": 1000,
                    "description": "最多捕获事件条数，达到后提前返回（默认 100）。",
                },
                "func_ids": {
                    "type": "array",
                    "items": {"oneOf": [{"type": "string"}, {"type": "integer"}]},
                    "description": "kind=adaptapi_function_watcher 要监听的功能 ID 数组。",
                },
                "handle_id": {
                    "type": "string",
                    "description": "kind=proxy_listener 的目标宿主对象句柄 ID（如 'h_1'）。",
                },
                "listener_interface": {
                    "type": "string",
                    "description": "kind=proxy_listener 要动态代理的监听接口完整类名 FQCN。",
                },
                "register_method": {
                    "type": "string",
                    "description": "kind=proxy_listener 的注册方法名。",
                },
                "unregister_method": {
                    "type": "string",
                    "description": "kind=proxy_listener 的注销方法名（结束时在 finally 中自动调用）。",
                },
                "extra_register_args": {
                    "type": "array",
                    "items": {},
                    "description": "kind=proxy_listener 注册方法除 listener 外的额外参数（可选）。",
                },
                "extra_register_arg_types": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "kind=proxy_listener 额外参数的类型名列表（可选）。",
                },
                "actions": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "kind=broadcast 要监听的广播 Action 列表。",
                },
                "categories": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "kind=broadcast 可选 Intent Category 列表。",
                },
                "schemes": {
                    "type": "array",
                    "items": {"type": "string"},
                    "description": "kind=broadcast 可选 Data Scheme 列表。",
                },
                "uri": {
                    "type": "string",
                    "description": "kind=content_observer 要监听的 Content URI（如 content://settings/global）。",
                },
                "notify_for_descendants": {
                    "type": "boolean",
                    "default": True,
                    "description": "kind=content_observer 是否监听子 URI 变化（默认 true）。",
                },
            },
            "required": ["kind"],
        },
    },
]

# 除 car_pair / car_disconnect / car_slots 外，其余工具统一注入可选 slot
for _tool in TOOL_DEFINITIONS:
    _name = _tool["name"]
    if _name in ("car_pair", "car_disconnect", "car_slots"):
        continue
    _props = _tool.setdefault("inputSchema", {}).setdefault("properties", {})
    if "slot" not in _props:
        _props["slot"] = dict(_SLOT_PROP)

TOOL_NAMES = {t["name"] for t in TOOL_DEFINITIONS}


def _slot_arg(args: dict[str, Any]) -> Optional[str]:
    """从工具参数取出可选 slot（空串视为未传）。"""
    raw = args.get("slot")
    if raw is None:
        return None
    text = str(raw).strip()
    return text or None


# ======================================================================
# 截图解析与 MCP ImageContent 构造辅助
# ======================================================================

def _build_screenshot_content(
    shot_result: Any,
    fallback_format: str = "jpeg",
    save_path: Optional[str] = None,
) -> tuple[dict[str, Any], dict[str, Any]]:
    """
    从 screen.capture 返回的字典构造：
    (mcp_image_content, clean_metadata_dict)
    """
    if not isinstance(shot_result, dict):
        raise CarClientError("screen.capture 返回格式无效，期望 JSON 对象", code="invalid_screenshot")

    raw_b64 = shot_result.get("dataBase64") or shot_result.get("base64") or shot_result.get("data")
    if not isinstance(raw_b64, str) or not raw_b64.strip():
        raise CarClientError("screen.capture 未返回有效 Base64 图像数据", code="empty_screenshot")

    b64_str = raw_b64.strip()
    mime = shot_result.get("mime") or shot_result.get("mimeType")
    if b64_str.startswith("data:") and "," in b64_str:
        header, b64_str = b64_str.split(",", 1)
        if not mime and ";" in header:
            mime = header[5:].split(";", 1)[0]

    fmt = str(shot_result.get("format") or fallback_format or "jpeg").lower()
    if not mime:
        mime = "image/png" if fmt == "png" else "image/jpeg"

    try:
        img_bytes = base64.b64decode(b64_str, validate=False)
    except Exception as exc:
        raise CarClientError(f"截图 Base64 解码失败: {exc}", code="invalid_base64") from exc
    if not img_bytes:
        raise CarClientError("截图解码结果为空字节", code="empty_screenshot")

    # 重新标准编码确保无换行，符合 MCP ImageContent 要求
    clean_b64 = base64.b64encode(img_bytes).decode("ascii")

    meta: dict[str, Any] = {
        "mimeType": mime,
        "format": fmt,
        "width": shot_result.get("width"),
        "height": shot_result.get("height"),
        "origWidth": shot_result.get("origWidth"),
        "origHeight": shot_result.get("origHeight"),
        "displayId": shot_result.get("displayId", 0),
        "capturePath": shot_result.get("capturePath"),
        "elapsedMs": shot_result.get("elapsedMs"),
        "byteLength": len(img_bytes),
    }

    if save_path and str(save_path).strip():
        target = Path(str(save_path).strip()).expanduser()
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(img_bytes)
        meta["savedPath"] = str(target.resolve())
        meta["savedBytes"] = len(img_bytes)

    image_item = {
        "type": "image",
        "data": clean_b64,
        "mimeType": mime,
    }
    return image_item, _clean_dict(meta)


# ======================================================================
# 15 个工具处理器实现
# ======================================================================

class CarMcpServer:
    """MCP 协议处理器与 15 个车机工具路由中心。"""

    def __init__(self, client: Optional[CarClient] = None) -> None:
        self.client: CarClient = client or CarClient()
        self.initialized: bool = False
        self._handlers: dict[str, Callable[[dict[str, Any]], dict[str, Any]]] = {
            "car_pair": self._tool_car_pair,
            "car_disconnect": self._tool_car_disconnect,
            "car_slots": self._tool_car_slots,
            "car_status": self._tool_car_status,
            "car_shell": self._tool_car_shell,
            "car_adb_manage": self._tool_car_adb_manage,
            "car_screenshot": self._tool_car_screenshot,
            "car_ui_tree": self._tool_car_ui_tree,
            "car_input": self._tool_car_input,
            "car_app": self._tool_car_app,
            "car_file": self._tool_car_file,
            "car_probe": self._tool_car_probe,
            "car_adaptapi": self._tool_car_adaptapi,
            "car_reflect": self._tool_car_reflect,
            "car_watch": self._tool_car_watch,
        }

    def call_tool(self, name: str, arguments: Optional[dict[str, Any]] = None) -> dict[str, Any]:
        handler = self._handlers.get(name)
        if handler is None:
            raise KeyError(f"Unknown tool: {name}")
        args = arguments if isinstance(arguments, dict) else {}
        try:
            return handler(args)
        except CarNotPairedError as exc:
            return _text_result(
                {
                    "ok": False,
                    "error": exc.code,
                    "message": exc.message,
                    "nextStep": "请向用户获取车机屏幕上的 8 位一次性配对码，并调用 car_pair(slot=..., pair_code=...)。",
                },
                is_error=True,
            )
        except CarClientError as exc:
            return _text_result(
                {
                    "ok": False,
                    "error": exc.code,
                    "statusCode": exc.status_code,
                    "message": exc.message,
                    "details": exc.details,
                },
                is_error=True,
            )
        except Exception as exc:
            _log(f"工具 {name} 发生未预期异常: {exc}\n{traceback.format_exc()}")
            return _text_result(
                {
                    "ok": False,
                    "error": "internal_error",
                    "message": f"工具 {name} 执行异常: {exc}",
                },
                is_error=True,
            )

    def _ensure_paired(self) -> None:
        if not self.client.is_connected:
            raise CarNotPairedError()

    def _rpc(
        self,
        args: dict[str, Any],
        method: str,
        params: Optional[dict[str, Any]] = None,
        timeout_s: float = 30.0,
    ) -> Any:
        """带 slot 解析的 RPC 封装。"""
        return self.client.rpc(
            method,
            params,
            timeout_s=timeout_s,
            slot=_slot_arg(args),
        )

    # 1. car_pair
    def _tool_car_pair(self, args: dict[str, Any]) -> dict[str, Any]:
        slot = _require_str(args, "slot")
        pair_code = _require_str(args, "pair_code", aliases=("pairCode",))
        server_url = args.get("server_url") or args.get("relay_url") or args.get("serverUrl")
        lan_url = args.get("lan_url") or args.get("lanUrl")
        mode = str(args.get("mode") or "auto")
        relay_secret = args.get("relay_secret") if "relay_secret" in args else args.get("relaySecret")
        client_name = args.get("client_name") or args.get("clientName")

        session = self.client.pair(
            pair_code=pair_code,
            slot=slot,
            server_url=str(server_url) if server_url else None,
            lan_url=str(lan_url) if lan_url else None,
            mode=mode,
            relay_secret=str(relay_secret) if relay_secret is not None else None,
            client_name=str(client_name) if client_name else None,
        )
        summary = session.public_summary()
        summary["ok"] = True
        summary["connected"] = True
        summary["slot"] = slot
        summary["slotCount"] = self.client.slot_count
        summary["redBorderActive"] = True
        summary["notice"] = (
            f"配对成功（槽 {slot}）！车机已进入全屏红色安全提醒边框状态，该 8 位一次性配对码已即时作废。"
            f"后续工具请带 slot={slot!r}（仅 1 槽时可省略）。未让断开不要主动 disconnect。"
        )
        return _text_result(summary)

    # 2. car_disconnect
    def _tool_car_disconnect(self, args: dict[str, Any]) -> dict[str, Any]:
        res = self.client.disconnect(
            slot=_slot_arg(args),
            all=_as_bool(args.get("all"), False),
        )
        return _text_result(res)

    # 2b. car_slots
    def _tool_car_slots(self, args: dict[str, Any]) -> dict[str, Any]:
        slots = self.client.list_slots()
        return _text_result(
            {
                "ok": True,
                "slotCount": len(slots),
                "slots": slots,
                "hint": (
                    "无活跃槽" if not slots else "操作时请传入对应 slot（仅 1 槽时可省略）。"
                ),
            }
        )

    # 3. car_status
    def _tool_car_status(self, args: dict[str, Any]) -> dict[str, Any]:
        include_audit = _as_bool(args.get("include_audit"), False)
        audit_limit = _as_int(args.get("audit_limit"), 50, "audit_limit") or 50

        if not self.client.is_connected:
            return _text_result(
                {
                    "ok": True,
                    "connected": False,
                    "slotCount": 0,
                    "slots": [],
                    "configuredRelayUrl": self.client.default_relay_url,
                    "configuredLanUrl": self.client.default_lan_url,
                    "hasRelaySecret": bool(self.client.default_relay_secret),
                    "hint": (
                        "当前未连接车机。请让用户在车机「积木下载器 → 远程 MCP」页面启动服务，"
                        "获取 8 位一次性配对码后调用 car_pair(slot=..., pair_code=...)。"
                    ),
                }
            )

        slot_name, sess = self.client.resolve_slot(_slot_arg(args))
        out: dict[str, Any] = {
            "ok": True,
            "connected": True,
            "slot": slot_name,
            "slotCount": self.client.slot_count,
            "session": sess.public_summary(),
            "slots": self.client.list_slots(),
        }
        out["deviceInfo"] = self._rpc(args, "device.info", {}, timeout_s=15.0)
        if include_audit:
            out["auditLog"] = self._rpc(
                args,
                "device.audit_log",
                {"limit": max(1, min(audit_limit, 200))},
                timeout_s=15.0,
            )
        return _text_result(out)

    # 4. car_shell
    def _tool_car_shell(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        command = _require_str(args, "command")
        engine = str(args.get("engine") or "auto")
        if engine not in ("auto", "system_sh", "local_adbd"):
            raise CarClientError(f"无效的 engine={engine!r}", code="invalid_params")
        timeout_ms = max(1000, min(_as_int(args.get("timeout_ms"), 15000, "timeout_ms") or 15000, 120000))
        max_output_bytes = max(
            1024, min(_as_int(args.get("max_output_bytes"), 65536, "max_output_bytes") or 65536, 1048576)
        )
        auto_enable_adb = _as_bool(args.get("auto_enable_adb"), True)

        res = self._rpc(
            args,
            "shell.exec",
            {
                "command": command,
                "engine": engine,
                "timeoutMs": timeout_ms,
                "maxOutputBytes": max_output_bytes,
                "autoEnableAdb": auto_enable_adb,
            },
            timeout_s=max(timeout_ms / 1000.0 + 10.0, 20.0),
        )
        return _text_result(res)

    # 5. car_adb_manage
    def _tool_car_adb_manage(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")
        allowed = {"status", "enable_wireless", "restore_wireless", "authorize_local_key"}
        if action not in allowed:
            raise CarClientError(f"car_adb_manage 不支持的 action={action!r}", code="invalid_params")
        params: dict[str, Any] = {}
        if action == "enable_wireless" and args.get("port") is not None:
            params["port"] = _as_int(args.get("port"), 5555, "port")
        res = self._rpc(args, f"adb.{action}", params, timeout_s=30.0)
        return _text_result(res)

    # 6. car_screenshot
    def _tool_car_screenshot(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        scale = _as_float(args.get("scale"), 0.5, "scale")
        assert scale is not None
        scale = max(0.1, min(scale, 1.0))
        fmt = str(args.get("format") or "jpeg").lower()
        if fmt not in ("jpeg", "png"):
            raise CarClientError(f"不支持的截图格式 format={fmt!r}", code="invalid_params")
        quality = max(10, min(_as_int(args.get("quality"), 75, "quality") or 75, 100))
        display_id = max(0, _as_int(args.get("display_id"), 0, "display_id") or 0)
        method = str(args.get("method") or "auto")
        if method not in ("auto", "surface_control", "local_adbd", "system_sh"):
            raise CarClientError(f"不支持的截屏方式 method={method!r}", code="invalid_params")
        save_path = args.get("save_path")

        shot_res = self._rpc(args, 
            "screen.capture",
            {
                "scale": scale,
                "format": fmt,
                "quality": quality,
                "displayId": display_id,
                "method": method,
            },
            timeout_s=30.0,
        )
        image_item, meta = _build_screenshot_content(
            shot_res,
            fallback_format=fmt,
            save_path=str(save_path) if save_path else None,
        )
        slot_name, _ = self.client.resolve_slot(_slot_arg(args))
        meta["slot"] = slot_name
        return {
            "content": [
                image_item,
                {"type": "text", "text": _json_text(meta)},
            ]
        }

    # 7. car_ui_tree
    def _tool_car_ui_tree(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        enable_a11y = _as_bool(args.get("enable_accessibility"), False)
        foreground_only = _as_bool(args.get("foreground_only"), False)
        slot_name, _ = self.client.resolve_slot(_slot_arg(args))

        enable_res: Any = None
        if enable_a11y:
            enable_res = self._rpc(args, "ui.enable_accessibility", {}, timeout_s=15.0)
            time.sleep(0.35)

        if foreground_only:
            fg = self._rpc(args, "ui.foreground", {}, timeout_s=15.0)
            if enable_res is not None:
                return _text_result(
                    {"slot": slot_name, "enableAccessibility": enable_res, "foreground": fg}
                )
            out_fg = fg if isinstance(fg, dict) else {"foreground": fg}
            if isinstance(out_fg, dict):
                out_fg = dict(out_fg)
                out_fg["slot"] = slot_name
            return _text_result(out_fg)

        params = _clean_dict(
            {
                "onlyInteractive": _as_bool(args.get("only_interactive"), False),
                "maxDepth": max(1, min(_as_int(args.get("max_depth"), 18, "max_depth") or 18, 64)),
                "queryText": str(args["query_text"]) if args.get("query_text") else None,
                "includeInvisible": _as_bool(args.get("include_invisible"), False),
                "fallbackUiautomator": _as_bool(args.get("fallback_uiautomator"), False),
            }
        )
        tree = self._rpc(args, "ui.tree", params, timeout_s=25.0)
        if isinstance(tree, dict):
            tree = dict(tree)
            tree["slot"] = slot_name
            if enable_res is not None:
                tree["enableAccessibility"] = enable_res
        return _text_result(tree)

    # 8. car_input
    def _tool_car_input(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")

        if action == "back":
            rpc_method = "input.keyevent"
            rpc_params: dict[str, Any] = {"key": "BACK", "longPress": False}
        elif action == "home":
            rpc_method = "input.keyevent"
            rpc_params = {"key": "HOME", "longPress": False}
        elif action == "recents":
            rpc_method = "input.keyevent"
            rpc_params = {"key": "RECENTS", "longPress": False}
        elif action == "tap":
            x = _as_int(args.get("x"), None, "x")
            y = _as_int(args.get("y"), None, "y")
            if x is None or y is None:
                raise CarClientError("action=tap 必须提供 x 和 y 坐标", code="invalid_params")
            rpc_method = "input.tap"
            rpc_params = _clean_dict(
                {
                    "x": x,
                    "y": y,
                    "durationMs": _as_int(args.get("duration_ms"), None, "duration_ms"),
                }
            )
        elif action == "long_press":
            x = _as_int(args.get("x"), None, "x")
            y = _as_int(args.get("y"), None, "y")
            if x is None or y is None:
                raise CarClientError("action=long_press 必须提供 x 和 y 坐标", code="invalid_params")
            rpc_method = "input.long_press"
            rpc_params = {
                "x": x,
                "y": y,
                "durationMs": _as_int(args.get("duration_ms"), 700, "duration_ms") or 700,
            }
        elif action == "swipe":
            x1 = _as_int(args.get("x1"), None, "x1")
            y1 = _as_int(args.get("y1"), None, "y1")
            x2 = _as_int(args.get("x2"), None, "x2")
            y2 = _as_int(args.get("y2"), None, "y2")
            if None in (x1, y1, x2, y2):
                raise CarClientError("action=swipe 必须提供 x1, y1, x2, y2 坐标", code="invalid_params")
            rpc_method = "input.swipe"
            rpc_params = _clean_dict(
                {
                    "x1": x1,
                    "y1": y1,
                    "x2": x2,
                    "y2": y2,
                    "durationMs": _as_int(args.get("duration_ms"), 300, "duration_ms"),
                    "steps": _as_int(args.get("steps"), None, "steps"),
                }
            )
        elif action == "keyevent":
            key = args.get("key")
            if key is None or str(key).strip() == "":
                raise CarClientError("action=keyevent 必须提供 key 参数", code="invalid_params")
            rpc_method = "input.keyevent"
            rpc_params = {
                "key": key,
                "longPress": _as_bool(args.get("long_press"), False),
            }
        elif action == "text":
            text_val = args.get("text")
            if text_val is None:
                raise CarClientError("action=text 必须提供 text 参数", code="invalid_params")
            rpc_method = "input.text"
            rpc_params = {
                "text": str(text_val),
                "clearFirst": _as_bool(args.get("clear_first"), False),
                "submit": _as_bool(args.get("submit"), False),
            }
        elif action == "click_node":
            rpc_method = "input.click_node"
            rpc_params = _clean_dict(
                {
                    "text": args.get("text"),
                    "textContains": args.get("text_contains"),
                    "resourceId": args.get("resource_id"),
                    "contentDesc": args.get("content_desc"),
                    "index": _as_int(args.get("index"), 0, "index"),
                    "useAccessibilityAction": _as_bool(args.get("use_accessibility_action"), False),
                }
            )
            if not any(
                rpc_params.get(k) for k in ("text", "textContains", "resourceId", "contentDesc")
            ):
                raise CarClientError(
                    "action=click_node 至少需要提供 text / text_contains / resource_id / content_desc 之一",
                    code="invalid_params",
                )
        else:
            raise CarClientError(f"car_input 不支持的 action={action!r}", code="invalid_params")

        input_res = self._rpc(args, rpc_method, rpc_params, timeout_s=25.0)
        screenshot_after = _as_bool(args.get("screenshot_after"), False)
        if not screenshot_after:
            return _text_result(input_res)

        after_delay_ms = max(0, min(_as_int(args.get("after_delay_ms"), 600, "after_delay_ms") or 0, 10000))
        if after_delay_ms > 0:
            time.sleep(after_delay_ms / 1000.0)

        shot_scale = max(0.1, min(_as_float(args.get("screenshot_scale"), 0.5, "screenshot_scale") or 0.5, 1.0))
        shot_fmt = str(args.get("screenshot_format") or "jpeg").lower()
        shot_quality = max(10, min(_as_int(args.get("screenshot_quality"), 75, "screenshot_quality") or 75, 100))

        try:
            shot_res = self._rpc(args, 
                "screen.capture",
                {
                    "scale": shot_scale,
                    "format": shot_fmt,
                    "quality": shot_quality,
                    "displayId": 0,
                    "method": "auto",
                },
                timeout_s=30.0,
            )
            image_item, meta = _build_screenshot_content(shot_res, fallback_format=shot_fmt)
            slot_name, _ = self.client.resolve_slot(_slot_arg(args))
            meta["slot"] = slot_name
            return {
                "content": [
                    image_item,
                    {
                        "type": "text",
                        "text": _json_text(
                            {"slot": slot_name, "input": input_res, "screenshot": meta}
                        ),
                    },
                ]
            }
        except Exception as exc:
            return _text_result({"input": input_res, "screenshotError": str(exc)})

    # 9. car_app
    def _tool_car_app(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")

        if action == "list":
            include_system = _as_bool(args.get("include_system"), True)
            list_filter = args.get("filter")
            if not list_filter:
                list_filter = "all" if include_system else "third_party"
            params = _clean_dict(
                {
                    "query": args.get("query"),
                    "filter": list_filter,
                    "includeSystem": include_system,
                    "limit": max(1, min(_as_int(args.get("limit"), 200, "limit") or 200, 2000)),
                }
            )
            return _text_result(self._rpc(args, "app.list", params, timeout_s=25.0))

        if action == "info":
            pkg = _require_str(args, "package_name", aliases=("packageName",))
            return _text_result(self._rpc(args, "app.info", {"packageName": pkg}, timeout_s=20.0))

        if action == "stop":
            pkg = _require_str(args, "package_name", aliases=("packageName",))
            return _text_result(self._rpc(args, "app.stop", {"packageName": pkg}, timeout_s=20.0))

        if action == "start":
            data_uri = args.get("data_uri") or args.get("data")
            params = _clean_dict(
                {
                    "packageName": args.get("package_name") or args.get("packageName"),
                    "activity": args.get("activity"),
                    "component": args.get("component"),
                    "action": args.get("intent_action"),
                    "categories": args.get("categories"),
                    "data": data_uri,
                    "dataUri": data_uri,
                    "mimeType": args.get("mime_type"),
                    "extras": args.get("extras"),
                    "flags": _as_int(args.get("flags"), None, "flags"),
                }
            )
            if not any(params.get(k) for k in ("packageName", "component", "action", "data")):
                raise CarClientError(
                    "car_app(action='start') 至少需要 package_name、component、intent_action 或 data_uri 之一",
                    code="invalid_params",
                )
            return _text_result(self._rpc(args, "app.start", params, timeout_s=20.0))

        if action == "install":
            apk_path = args.get("apk_path") or args.get("apkPath")
            apk_url = args.get("apk_url") or args.get("url")
            local_apk = args.get("local_apk_path") or args.get("localApkPath")
            push_info: Optional[dict[str, Any]] = None
            if local_apk:
                src = Path(str(local_apk)).expanduser()
                remote_tmp = str(args.get("remote_tmp_path") or f"/data/local/tmp/{src.name}")
                push_info = self.client.push_file(src, remote_tmp, slot=_slot_arg(args))
                apk_path = remote_tmp
            if not apk_path and not apk_url:
                raise CarClientError(
                    "car_app(action='install') 需要提供 apk_path（车机路径）、local_apk_path（本地路径）或 apk_url",
                    code="invalid_params",
                )
            install_params = _clean_dict(
                {
                    "path": str(apk_path) if apk_path else None,
                    "apkPath": str(apk_path) if apk_path else None,
                    "url": str(apk_url) if apk_url else None,
                    "deleteAfter": (
                        _as_bool(args.get("delete_after"), bool(local_apk))
                        if ("delete_after" in args or local_apk)
                        else None
                    ),
                    "reinstall": _as_bool(args.get("reinstall"), True),
                    "grantPermissions": _as_bool(args.get("grant_permissions"), True),
                }
            )
            install_res = self._rpc(args, "app.install", install_params, timeout_s=90.0)
            if push_info is not None:
                return _text_result({"push": push_info, "install": install_res})
            return _text_result(install_res)

        if action == "logcat":
            buf_val = args.get("buffer") or args.get("buffers")
            pkg_val = args.get("package_name") or args.get("packageName")
            grep_val = args.get("grep") or pkg_val
            params = _clean_dict(
                {
                    "lines": max(1, min(_as_int(args.get("lines"), 200, "lines") or 200, 5000)),
                    "filter": args.get("filter"),
                    "grep": grep_val,
                    "packageName": pkg_val,
                    "level": args.get("level"),
                    "clear": _as_bool(args.get("clear"), False),
                    "buffer": buf_val,
                    "buffers": buf_val,
                }
            )
            return _text_result(self._rpc(args, "shell.logcat", params, timeout_s=25.0))

        raise CarClientError(f"car_app 不支持的 action={action!r}", code="invalid_params")

    # 10. car_file
    def _tool_car_file(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")
        remote_path = _require_str(args, "remote_path", aliases=("path",))

        if action == "list":
            params = {
                "path": remote_path,
                "recursive": _as_bool(args.get("recursive"), False),
                "limit": max(1, min(_as_int(args.get("limit"), 200, "limit") or 200, 5000)),
            }
            return _text_result(self._rpc(args, "file.list", params, timeout_s=25.0))

        if action == "stat":
            return _text_result(self._rpc(args, "file.stat", {"path": remote_path}, timeout_s=15.0))

        if action == "read_text":
            encoding = str(args.get("encoding") or "utf-8")
            max_bytes = max(1, min(_as_int(args.get("max_bytes"), 131072, "max_bytes") or 131072, 4194304))
            chunk_size = _as_int(args.get("chunk_size"), DEFAULT_CHUNK_SIZE, "chunk_size") or DEFAULT_CHUNK_SIZE
            raw, truncated, total_size = self.client.read_bytes(
                remote_path=remote_path,
                max_bytes=max_bytes,
                chunk_size=min(chunk_size, max_bytes),
                slot=_slot_arg(args),
            )
            return _text_result(
                {
                    "ok": True,
                    "slot": _slot_arg(args),
                    "remotePath": remote_path,
                    "encoding": encoding,
                    "bytesRead": len(raw),
                    "totalSize": total_size,
                    "truncated": truncated,
                    "content": raw.decode(encoding, errors="replace"),
                }
            )

        if action == "write_text":
            content = args.get("content")
            if content is None:
                raise CarClientError("car_file(action='write_text') 必须提供 content", code="invalid_params")
            encoding = str(args.get("encoding") or "utf-8")
            append = _as_bool(args.get("append"), False)
            chunk_size = _as_int(args.get("chunk_size"), DEFAULT_CHUNK_SIZE, "chunk_size") or DEFAULT_CHUNK_SIZE
            raw = str(content).encode(encoding)
            return _text_result(
                self.client.write_bytes(
                    remote_path=remote_path,
                    data=raw,
                    append=append,
                    chunk_size=chunk_size,
                    slot=_slot_arg(args),
                )
            )

        if action == "push":
            local_path = _require_str(args, "local_path", aliases=("localPath",))
            chunk_size = _as_int(args.get("chunk_size"), DEFAULT_CHUNK_SIZE, "chunk_size") or DEFAULT_CHUNK_SIZE
            return _text_result(
                self.client.push_file(
                    local_path, remote_path, chunk_size=chunk_size, slot=_slot_arg(args)
                )
            )

        if action == "pull":
            local_path = _require_str(args, "local_path", aliases=("localPath",))
            chunk_size = _as_int(args.get("chunk_size"), DEFAULT_CHUNK_SIZE, "chunk_size") or DEFAULT_CHUNK_SIZE
            return _text_result(
                self.client.pull_file(
                    remote_path, local_path, chunk_size=chunk_size, slot=_slot_arg(args)
                )
            )

        if action == "delete":
            return _text_result(
                self._rpc(args, 
                    "file.delete",
                    {
                        "path": remote_path,
                        "recursive": _as_bool(args.get("recursive"), False),
                    },
                    timeout_s=20.0,
                )
            )

        raise CarClientError(f"car_file 不支持的 action={action!r}", code="invalid_params")

    # 11. car_probe
    def _tool_car_probe(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")

        if action == "run":
            params: dict[str, Any] = {}
            if isinstance(args.get("params"), dict):
                params.update(args["params"])
            if args.get("probe_type"):
                params["type"] = args["probe_type"]
                params["probeType"] = args["probe_type"]
            if args.get("target") is not None:
                params["target"] = args["target"]
            if args.get("probes") is not None:
                params["probes"] = args["probes"]
            return _text_result(self._rpc(args, "probe.run", params, timeout_s=30.0))

        if action == "service_list":
            params = _clean_dict({"filter": args.get("filter")})
            return _text_result(self._rpc(args, "probe.service_list", params, timeout_s=20.0))

        if action == "provider_query":
            uri = _require_str(args, "uri")
            params = _clean_dict(
                {
                    "uri": uri,
                    "projection": args.get("projection"),
                    "selection": args.get("selection"),
                    "selectionArgs": args.get("selection_args"),
                    "sortOrder": args.get("sort_order"),
                    "limit": max(1, min(_as_int(args.get("limit"), 100, "limit") or 100, 2000)),
                }
            )
            return _text_result(self._rpc(args, "probe.provider_query", params, timeout_s=25.0))

        if action == "class_inspect":
            cls_name = _require_str(args, "class_name", aliases=("className",))
            params = _clean_dict(
                {
                    "className": cls_name,
                    "memberFilter": args.get("member_filter"),
                    "includeConstants": _as_bool(args.get("include_constants"), True),
                    "includeInherited": _as_bool(args.get("include_inherited"), False),
                    "limit": max(1, min(_as_int(args.get("limit"), 200, "limit") or 200, 2000)),
                }
            )
            return _text_result(self._rpc(args, "probe.class_inspect", params, timeout_s=25.0))

        if action == "broadcast":
            intent_action = _require_str(args, "intent_action", aliases=("broadcast_action",))
            params = _clean_dict(
                {
                    "action": intent_action,
                    "packageName": args.get("package_name"),
                    "component": args.get("component"),
                    "extras": args.get("extras"),
                    "flags": _as_int(args.get("flags"), None, "flags"),
                }
            )
            return _text_result(self._rpc(args, "probe.broadcast", params, timeout_s=20.0))

        raise CarClientError(f"car_probe 不支持的 action={action!r}", code="invalid_params")

    # 12. car_adaptapi
    def _tool_car_adaptapi(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")

        if action == "catalog_search":
            params = _clean_dict(
                {
                    "factory": args.get("factory"),
                    "domain": args.get("domain"),
                    "query": args.get("query"),
                    "risk": args.get("risk"),
                    "trust": args.get("trust"),
                    "limit": max(1, min(_as_int(args.get("limit"), 50, "limit") or 50, 500)),
                }
            )
            return _text_result(self._rpc(args, "adaptapi.catalog_search", params, timeout_s=20.0))

        if action == "factory_smoke":
            params = _clean_dict(
                {
                    "factory": args.get("factory"),
                    "factories": args.get("factories"),
                }
            )
            return _text_result(self._rpc(args, "adaptapi.factory_smoke", params, timeout_s=30.0))

        if action == "car_function":
            op = str(args.get("op") or "read")
            if op not in ("read", "write", "supported", "roundtrip"):
                raise CarClientError(f"car_function 不支持的 op={op!r}", code="invalid_params")
            func_id = args.get("func_id") if args.get("func_id") is not None else args.get("funcId")
            if func_id is None or str(func_id).strip() == "":
                raise CarClientError("car_adaptapi(action='car_function') 必须提供 func_id", code="invalid_params")
            params = _clean_dict(
                {
                    "op": op,
                    "funcId": func_id,
                    "zone": args.get("zone"),
                    "value": args.get("value"),
                    "customize": _as_float(args.get("customize"), None, "customize"),
                }
            )
            return _text_result(self._rpc(args, "adaptapi.car_function", params, timeout_s=25.0))

        if action == "batch_scan":
            func_ids = args.get("func_ids") if args.get("func_ids") is not None else args.get("funcIds")
            if not isinstance(func_ids, list) or not func_ids:
                raise CarClientError("car_adaptapi(action='batch_scan') 必须提供非空 func_ids 数组", code="invalid_params")
            params = _clean_dict(
                {
                    "funcIds": func_ids,
                    "zones": args.get("zones"),
                    "includeSupportedValues": _as_bool(args.get("include_supported_values"), False),
                }
            )
            return _text_result(self._rpc(args, "adaptapi.batch_scan", params, timeout_s=60.0))

        if action == "invoke":
            params = _clean_dict(
                {
                    "catalogId": args.get("catalog_id") or args.get("catalogId"),
                    "factoryClass": args.get("factory_class") or args.get("factoryClass"),
                    "obtainGetters": args.get("obtain_getters") or args.get("obtainGetters"),
                    "method": args.get("method"),
                    "argTypes": args.get("arg_types") or args.get("argTypes"),
                    "args": args.get("args"),
                    "readOnly": args.get("read_only") if "read_only" in args else args.get("readOnly"),
                    "saveHandle": _as_bool(args.get("save_handle"), False),
                }
            )
            if not params.get("catalogId") and not (params.get("factoryClass") and params.get("method")):
                raise CarClientError(
                    "car_adaptapi(action='invoke') 需要提供 catalog_id，或同时提供 factory_class 与 method",
                    code="invalid_params",
                )
            return _text_result(self._rpc(args, "adaptapi.invoke", params, timeout_s=30.0))

        raise CarClientError(f"car_adaptapi 不支持的 action={action!r}", code="invalid_params")

    # 13. car_reflect
    def _tool_car_reflect(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        action = _require_str(args, "action")

        if action == "eval":
            root = args.get("root")
            if not isinstance(root, dict) or not root:
                raise CarClientError("car_reflect(action='eval') 必须提供 root 对象定义", code="invalid_params")
            params = _clean_dict(
                {
                    "root": root,
                    "steps": args.get("steps"),
                    "saveHandle": _as_bool(args.get("save_handle"), False),
                    "readOnly": args.get("read_only") if "read_only" in args else args.get("readOnly"),
                    "maxDepth": max(1, min(_as_int(args.get("max_depth"), 3, "max_depth") or 3, 8)),
                }
            )
            return _text_result(self._rpc(args, "reflect.eval", params, timeout_s=30.0))

        if action == "handles":
            return _text_result(self._rpc(args, "reflect.handles", {}, timeout_s=15.0))

        if action == "release":
            params = _clean_dict(
                {
                    "handleId": args.get("handle_id") or args.get("handleId"),
                    "clearAll": _as_bool(args.get("clear_all"), False),
                }
            )
            return _text_result(self._rpc(args, "reflect.release", params, timeout_s=15.0))

        raise CarClientError(f"car_reflect 不支持的 action={action!r}", code="invalid_params")

    # 14. car_watch
    def _tool_car_watch(self, args: dict[str, Any]) -> dict[str, Any]:
        self._ensure_paired()
        kind = _require_str(args, "kind")
        allowed = {"adaptapi_function_watcher", "proxy_listener", "broadcast", "content_observer"}
        if kind not in allowed:
            raise CarClientError(f"car_watch 不支持的 kind={kind!r}", code="invalid_params")

        duration_ms = max(500, min(_as_int(args.get("duration_ms"), 10000, "duration_ms") or 10000, 30000))
        max_events = max(1, min(_as_int(args.get("max_events"), 100, "max_events") or 100, 1000))

        params = _clean_dict(
            {
                "kind": kind,
                "durationMs": duration_ms,
                "maxEvents": max_events,
                "funcIds": args.get("func_ids") or args.get("funcIds"),
                "handleId": args.get("handle_id") or args.get("handleId"),
                "listenerInterface": args.get("listener_interface") or args.get("listenerInterface"),
                "registerMethod": args.get("register_method") or args.get("registerMethod"),
                "unregisterMethod": args.get("unregister_method") or args.get("unregisterMethod"),
                "extraRegisterArgs": args.get("extra_register_args"),
                "extraRegisterArgTypes": args.get("extra_register_arg_types"),
                "actions": args.get("actions"),
                "categories": args.get("categories"),
                "schemes": args.get("schemes"),
                "uri": args.get("uri"),
                "notifyForDescendants": (
                    _as_bool(args.get("notify_for_descendants"), True)
                    if kind == "content_observer"
                    else None
                ),
            }
        )

        # 阻塞等待时长需显著大于 duration_ms，避免 HTTP 侧提前超时
        http_timeout_s = max(duration_ms / 1000.0 + 15.0, 25.0)
        return _text_result(self._rpc(args, "watch.events", params, timeout_s=http_timeout_s))

    # ==================================================================
    # MCP JSON-RPC 2.0 协议分发
    # ==================================================================

    def handle_jsonrpc_message(self, msg: Any) -> Optional[dict[str, Any]]:
        """处理单条 JSON-RPC 2.0 消息；对 notification 返回 None。"""
        if not isinstance(msg, dict):
            return self._error_response(None, -32600, "Invalid Request: expected JSON object")

        has_id = "id" in msg and msg["id"] is not None
        req_id = msg.get("id")
        method = msg.get("method")

        if not isinstance(method, str) or not method:
            if not has_id:
                return None
            return self._error_response(req_id, -32600, "Invalid Request: missing method")

        params = msg.get("params")
        if params is None:
            params = {}
        elif not isinstance(params, dict):
            if not has_id:
                return None
            return self._error_response(req_id, -32602, "Invalid params: expected object")

        # Notification（无 id）：静默处理，绝不返回响应
        if not has_id:
            if method == "notifications/initialized":
                self.initialized = True
                _log("收到 notifications/initialized")
            else:
                _log(f"忽略 notification: {method}")
            return None

        # Request（带 id）
        if method == "initialize":
            client_version = str(params.get("protocolVersion") or "")
            negotiated = (
                client_version
                if client_version in SUPPORTED_PROTOCOL_VERSIONS
                else DEFAULT_PROTOCOL_VERSION
            )
            return self._ok_response(
                req_id,
                {
                    "protocolVersion": negotiated,
                    "capabilities": {
                        "tools": {
                            "listChanged": False,
                        }
                    },
                    "serverInfo": {
                        "name": SERVER_NAME,
                        "version": SERVER_VERSION,
                    },
                    "instructions": SERVER_INSTRUCTIONS,
                },
            )

        if method == "ping":
            return self._ok_response(req_id, {})

        if method == "tools/list":
            return self._ok_response(req_id, {"tools": TOOL_DEFINITIONS})

        if method == "tools/call":
            tool_name = params.get("name")
            if not isinstance(tool_name, str) or not tool_name:
                return self._error_response(req_id, -32602, "Invalid params: missing tool name")
            if tool_name not in TOOL_NAMES:
                return self._error_response(req_id, -32602, f"Unknown tool: {tool_name}")
            arguments = params.get("arguments")
            if arguments is not None and not isinstance(arguments, dict):
                return self._error_response(req_id, -32602, "Invalid params: arguments must be an object")
            result = self.call_tool(tool_name, arguments or {})
            return self._ok_response(req_id, result)

        if method == "resources/list":
            return self._ok_response(req_id, {"resources": []})

        if method == "prompts/list":
            return self._ok_response(req_id, {"prompts": []})

        return self._error_response(req_id, -32601, f"Method not found: {method}")

    @staticmethod
    def _ok_response(req_id: Any, result: Any) -> dict[str, Any]:
        return {"jsonrpc": "2.0", "id": req_id, "result": result}

    @staticmethod
    def _error_response(req_id: Any, code: int, message: str, data: Any = None) -> dict[str, Any]:
        err: dict[str, Any] = {"code": code, "message": message}
        if data is not None:
            err["data"] = data
        return {"jsonrpc": "2.0", "id": req_id, "error": err}

    def serve_stdio(self) -> int:
        """运行标准 MCP stdio JSON-RPC 2.0 主循环。"""
        _log(
            f"启动 MCP stdio 服务 v{SERVER_VERSION} "
            f"(relay={self.client.default_relay_url or '未配置'}, lan={self.client.default_lan_url})"
        )
        # 若环境变量显式配置了 CAR_PAIR_CODE，尝试自动配对；未配置时静默零报错等待 car_pair
        self.client.auto_pair_from_env()

        stdin_buf = sys.stdin.buffer
        stdout_buf = sys.stdout.buffer

        while True:
            raw_line = stdin_buf.readline()
            if not raw_line:
                break
            line = raw_line.decode("utf-8", errors="replace").strip()
            if not line:
                continue

            try:
                decoded = json.loads(line)
            except json.JSONDecodeError as exc:
                resp = self._error_response(None, -32700, f"Parse error: {exc.msg}")
                self._write_line(stdout_buf, resp)
                continue

            if isinstance(decoded, list):
                if not decoded:
                    self._write_line(stdout_buf, self._error_response(None, -32600, "Invalid Request: empty batch"))
                    continue
                batch_responses = []
                for item in decoded:
                    r = self.handle_jsonrpc_message(item)
                    if r is not None:
                        batch_responses.append(r)
                if batch_responses:
                    self._write_line(stdout_buf, batch_responses)
            else:
                resp = self.handle_jsonrpc_message(decoded)
                if resp is not None:
                    self._write_line(stdout_buf, resp)

        _log("stdin 关闭，MCP 服务正常退出")
        return 0

    @staticmethod
    def _write_line(stdout_buf: Any, payload: Any) -> None:
        encoded = (json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        stdout_buf.write(encoded)
        stdout_buf.flush()


# ======================================================================
# CLI 入口（stdio 服务模式 & --cli 调试模式）
# ======================================================================

def _parse_cli_args(argv: list[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        prog="car_mcp_server.py",
        description="领克车机远程 MCP 服务端（默认 stdio JSON-RPC 2.0，支持 --cli 便捷调试）",
    )
    parser.add_argument(
        "--cli",
        nargs="+",
        metavar=("TOOL_NAME", "JSON_ARGS"),
        help="命令行单次调用指定 MCP 工具，例如: --cli car_status '{}' 或 --cli car_pair '{\"pair_code\":\"K7M9-P4X2\"}'",
    )
    parser.add_argument(
        "--args-file",
        help="配合 --cli 使用：从 JSON 文件读取工具参数（避免终端引号转义问题）。",
    )
    parser.add_argument(
        "--state-file",
        help="可选会话临时持久化文件路径（仅显式传入时读写，用于 --cli 多次调用间保持会话；默认绝不落盘）。",
    )
    parser.add_argument(
        "--list-tools",
        action="store_true",
        help="打印全部已注册的 MCP 工具摘要并退出。",
    )
    return parser.parse_args(argv)


def main(argv: Optional[list[str]] = None) -> int:
    ns = _parse_cli_args(sys.argv[1:] if argv is None else argv)

    if ns.list_tools:
        summary = [
            {
                "name": t["name"],
                "required": t["inputSchema"].get("required", []),
                "description": t["description"].splitlines()[0],
            }
            for t in TOOL_DEFINITIONS
        ]
        try:
            sys.stdout.buffer.write((json.dumps(summary, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))
            sys.stdout.buffer.flush()
        except BrokenPipeError:
            pass
        return 0

    client = CarClient()
    server = CarMcpServer(client)

    if ns.cli:
        tool_name = ns.cli[0]
        raw_args_str = " ".join(ns.cli[1:]).strip() if len(ns.cli) > 1 else ""

        if ns.args_file:
            try:
                tool_args = json.loads(Path(ns.args_file).read_text(encoding="utf-8"))
            except Exception as exc:
                _log(f"读取 --args-file 失败: {exc}")
                return 2
        elif raw_args_str:
            try:
                tool_args = json.loads(raw_args_str)
            except json.JSONDecodeError as exc:
                _log(f"解析 JSON 参数失败: {exc} (原始输入: {raw_args_str!r})")
                return 2
        else:
            tool_args = {}

        if not isinstance(tool_args, dict):
            _log("工具参数必须是 JSON 对象")
            return 2

        if tool_name not in TOOL_NAMES:
            _log(f"未知工具: {tool_name}，可用工具: {', '.join(sorted(TOOL_NAMES))}")
            return 2

        if ns.state_file:
            client.load_state_file(ns.state_file)

        result = server.call_tool(tool_name, tool_args)

        if ns.state_file:
            client.save_state_file(ns.state_file)

        sys.stdout.buffer.write((json.dumps(result, ensure_ascii=False, indent=2) + "\n").encode("utf-8"))
        sys.stdout.buffer.flush()
        return 1 if result.get("isError") else 0

    # 标准 MCP stdio 模式：默认持久化多槽会话到 ~/.jimu-car-remote/sessions.json
    stdio_state_file = (
        ns.state_file
        or os.environ.get("CAR_STATE_FILE")
        or str(default_state_file_path())
    )
    client.set_state_file(stdio_state_file)
    client.load_state_file(stdio_state_file)
    try:
        return server.serve_stdio()
    finally:
        client.save_state_file(stdio_state_file)


if __name__ == "__main__":
    raise SystemExit(main())
