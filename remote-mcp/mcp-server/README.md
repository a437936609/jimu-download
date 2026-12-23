# 领克车机远程 MCP 服务端 (`remote-mcp/mcp-server`)

纯 **Python 3.13 标准库** 实现的标准 **MCP stdio JSON-RPC 2.0** 服务端，**零外部 `pip install` 依赖**，支持与车机端「积木下载器 · 远程 MCP」安全配对，让 AI（Antigravity / Claude Code / Cursor 等）通过一次性配对码实时看屏、操控界面、执行 Shell/环回 ADB、传输文件、动态探测系统与 AdaptAPI 并监听实时回调。

---

## 核心特性

- **零第三方依赖**：仅使用 Python 3 标准库（兼容协议版本 `2024-11-05` 与 `2025-03-26`）。
- **一次性配对 + 车机全屏红框安全模型**：
  - 车机端启动后生成 8 位一次性配对码（如 `K7M9-P4X2`）；配对成功后该码立即作废，车机同步亮起全屏红色安全提醒边框。
  - 电脑侧 stdio 模式将多槽会话落盘到 `~/.jimu-car-remote/sessions.json`（含 token，仅本机）；`--cli` 未传 `--state-file` 时不落盘。会话断开或超时即刻失效。
- **双模连接**：
  - **自定义公网转发模式 (`relay`)**：经自建 `remote-mcp/relay` 中继服务跨公网连接车机（兼容 `wss://`/`ws://`/`https://`/`http://`，自动去掉尾部 `/ws/device`），支持可选 `X-Relay-Secret`。
  - **局域网 / USB 转发直连模式 (`lan`)**：同局域网直连车机 `http://<车机IP>:18753` 或经 `adb forward tcp:18753 tcp:18753` 访问 `http://127.0.0.1:18753`。
- **原生视觉截图**：`car_screenshot` 与 `car_input(screenshot_after=true)` 直接返回 MCP 原生 `ImageContent`（Base64 PNG/JPEG），AI 可直接看屏定位并连续操作。
- **单 MCP 多槽**：可同时连接多辆不同车（`slot`，上限 8）；stdio 默认落盘 `~/.jimu-car-remote/sessions.json`（v2）。
- **15 个完整工具**：覆盖配对、槽列表、状态、双引擎 Shell、无线 ADB 管理、截屏、UI 树、远程触控/中文输入、应用与日志、分片文件推拉、静态探针、AdaptAPI 探测、通用动态反射与实时回调监听。

---

## 文件清单

| 文件 | 说明 |
| --- | --- |
| `car_client.py` | 统一车机会话客户端（Relay + LAN 双模、URL 规范化、分片文件 `push_file`/`pull_file`、环境变量初始化） |
| `car_mcp_server.py` | 标准 MCP stdio JSON-RPC 2.0 服务端（15 工具注册 + 多槽 + `--cli` 命令行调试模式） |
| `test_mcp.py` | 零依赖端到端自动化测试（内置 Mock Relay/LAN 车机，走真实子进程 stdio） |
| `README.md` | 本配置与使用手册 |

---

## 客户端 MCP 配置模板

> 说明：仅配置 `CAR_RELAY_URL` 而**不配置 `CAR_PAIR_CODE`** 时，MCP 启动零报错，待你在对话中把车机屏幕上的 8 位一次性配对码发给 AI，由 AI 调用 `car_pair` 即可连接。

### 1. Antigravity (`mcp_config.json`)

```json
{
  "mcpServers": {
    "lynkco-car-remote": {
      "command": "python",
      "args": [
        "/path/to/jimu-download/remote-mcp/mcp-server/car_mcp_server.py"
      ],
      "env": {
        "CAR_RELAY_URL": "https://your-relay.example.com",
        "CAR_RELAY_SECRET": "your-optional-relay-secret",
        "CAR_LAN_URL": "http://127.0.0.1:18753",
        "CAR_CLIENT_NAME": "Antigravity"
      }
    }
  }
}
```

### 2. Claude Code (`.mcp.json` 或 `~/.claude.json`)

```json
{
  "mcpServers": {
    "lynkco-car-remote": {
      "type": "stdio",
      "command": "python",
      "args": [
        "/path/to/jimu-download/remote-mcp/mcp-server/car_mcp_server.py"
      ],
      "env": {
        "CAR_RELAY_URL": "https://your-relay.example.com",
        "CAR_RELAY_SECRET": "your-optional-relay-secret",
        "CAR_CLIENT_NAME": "Claude-Code"
      }
    }
  }
}
```

### 3. Cursor (`.cursor/mcp.json`)

```json
{
  "mcpServers": {
    "lynkco-car-remote": {
      "command": "python",
      "args": [
        "/path/to/jimu-download/remote-mcp/mcp-server/car_mcp_server.py"
      ],
      "env": {
        "CAR_LAN_URL": "http://127.0.0.1:18753",
        "CAR_CLIENT_NAME": "Cursor"
      }
    }
  }
}
```

### 可选环境变量一览

| 变量名 | 说明 | 默认值 |
| --- | --- | --- |
| `CAR_RELAY_URL` | 自定义公网转发服务器地址（兼容 `wss://`/`https://` 及 `/ws/device` 后缀） | 空 |
| `CAR_RELAY_SECRET` | 可选转发接入密钥（对应服务端 `RELAY_ACCESS_SECRET`） | 空 |
| `CAR_LAN_URL` | 局域网或 `adb forward` 直连地址 | `http://127.0.0.1:18753` |
| `CAR_PAIR_CODE` | 可选启动自动配对码（通常留空，由 AI 调 `car_pair` 传入） | 空 |
| `CAR_CLIENT_NAME` | 显示在车机全屏红框状态条与审计日志中的名称 | `AI-MCP` |
| `CAR_INSECURE_TLS` | 设为 `1` 时允许自签名 HTTPS 转发证书（仅测试用） | 未启用 |

---

## 两种连接模式操作步骤

### 模式 A：自定义公网转发模式 (`relay`)

1. 按 `remote-mcp/relay/README.md` 启动转发中继服务（如 `https://car-relay.example.com`）。
2. 在车机上打开 **积木下载器 → 远程 MCP**，填入转发地址（与可选接入密钥），点击开启服务。
3. 车机屏幕显示 8 位一次性配对码（如 `K7M9-P4X2`）。
4. 在 AI 对话中告知配对码，AI 调用 `car_pair`：
   ```json
   {
     "pair_code": "K7M9-P4X2",
     "server_url": "https://car-relay.example.com",
     "mode": "relay"
   }
   ```
5. 车机立即进入 **全屏红框接管提醒态**，配对码作废。操作完成后调用 `car_disconnect` 即可撤除红框。

### 模式 B：局域网 / USB `adb forward` 直连模式 (`lan`)

1. **USB 线直连（推荐本地开发）**：
   ```powershell
   adb forward tcp:18753 tcp:18753
   ```
   或确保电脑与车机在同一 Wi-Fi 局域网，记下车机页面显示的局域网地址（如 `http://192.168.1.88:18753`）。
2. 在车机端 **积木下载器 → 远程 MCP** 开启服务，获取 8 位一次性配对码。
3. 调用 `car_pair`：
   ```json
   {
     "pair_code": "K7M9-P4X2",
     "lan_url": "http://127.0.0.1:18753",
     "mode": "lan"
   }
   ```

---

## 15 个 MCP 工具一览与调用示例

| # | 工具名 | 核心能力 |
| --- | --- | --- |
| 1 | `car_pair` | 使用 8 位一次性配对码建立远程会话（**必填 `slot`**；`relay`/`lan`/`auto`） |
| 2 | `car_disconnect` | 断开指定槽或全部槽，并立即撤除对应车机全屏红框 |
| 3 | `car_slots` | 列出本机全部活跃槽摘要（脱敏，不含 token） |
| 4 | `car_status` | 查询连接状态、剩余时长、`device.info` 与可选 `device.audit_log` |
| 5 | `car_shell` | 双引擎 Shell/ADB 命令执行（`auto`/`system_sh`/`local_adbd`） |
| 6 | `car_adb_manage` | 车机无线 ADB 5555 与本机环回 RSA 密钥免弹窗预授权 |
| 7 | `car_screenshot` | 实时截屏，返回 MCP 原生 `ImageContent` + 元信息，可选 `save_path` 落盘 |
| 8 | `car_ui_tree` | 获取实时无障碍 UI 控件树与前台 Activity（支持自启无障碍与 `uiautomator` 兜底） |
| 9 | `car_input` | 点击/长按/滑动/按键/中文文本/按节点点击，支持 `screenshot_after=true` 操作后附图 |
| 10 | `car_app` | 应用列表/详情/启动/强停/静默安装（支持本地 APK 自动推送再装）/抓取 Logcat |
| 11 | `car_file` | 列目录/stat/文本读写/大文件分片 `push` & `pull`（自动校验大小）/删除 |
| 12 | `car_probe` | 系统只读探针、Binder 服务列表、ContentProvider 查询、类反射内省、测试广播 |
| 13 | `car_adaptapi` | ECARX AdaptAPI 目录检索、工厂冒烟、`ICarFunction` 读写、矩阵扫描、动态调用 |
| 14 | `car_reflect` | 通用进程内动态 Java 反射链式求值与运行时对象句柄池管理 |
| 15 | `car_watch` | 实时事件/回调监听（AdaptAPI Watcher / Proxy 监听 / 广播 / ContentObserver） |

### 典型调用示例

**1. 截屏并同时落盘保存 (`car_screenshot`)**
```json
{
  "scale": 0.5,
  "format": "jpeg",
  "quality": 75,
  "save_path": "./tmp_car.jpg"
}
```

**2. 精准点击文字按钮并在 600ms 后自动返回最新截图 (`car_input`)**
```json
{
  "action": "click_node",
  "text_contains": "系统设置",
  "screenshot_after": true,
  "after_delay_ms": 600
}
```

**3. 批量扫描 AdaptAPI 功能位矩阵 (`car_adaptapi`)**
```json
{
  "action": "batch_scan",
  "func_ids": ["0x20020100", "0x20020200"],
  "zones": ["0x80000000"],
  "include_supported_values": true
}
```

**4. 动态反射获取句柄 + Proxy 回调监听 (`car_reflect` → `car_watch`)**
```json
{
  "action": "eval",
  "root": {
    "kind": "class_static",
    "className": "com.ecarx.xui.adaptapi.car.Car",
    "method": "create",
    "argTypes": ["Context"],
    "args": ["$context"]
  },
  "steps": [{"method": "getCarFunction"}],
  "save_handle": true
}
```
```json
{
  "kind": "adaptapi_function_watcher",
  "func_ids": ["0x20020100"],
  "duration_ms": 10000,
  "max_events": 50
}
```

**5. 分片推送大文件到车机 (`car_file`)**
```json
{
  "action": "push",
  "local_path": "./demo.xtz",
  "remote_path": "/sdcard/Download/demo.xtz",
  "chunk_size": 262144
}
```

---

## CLI 命令行调试模式

无需接入 AI 客户端即可直接用命令行脚本联调（会话仅在显式传入 `--state-file` 时临时保存，默认绝不落盘）：

```powershell
# 查看全部工具摘要
python car_mcp_server.py --list-tools

# 1. 配对并临时保存会话到状态文件（slot 必填）
python car_mcp_server.py --state-file .tmp_session.json --cli car_pair '{"slot":"lab","pair_code":"K7M9-P4X2","mode":"lan","lan_url":"http://127.0.0.1:18753"}'

# 2. 截屏并保存到本地
python car_mcp_server.py --state-file .tmp_session.json --cli car_screenshot '{"slot":"lab","format":"png","save_path":"car_screen.png"}'

# 3. 执行 Shell
python car_mcp_server.py --state-file .tmp_session.json --cli car_shell '{"slot":"lab","command":"id && getprop ro.product.model"}'

# 4. 断开指定槽（无剩余槽时自动删除 .tmp_session.json）
python car_mcp_server.py --state-file .tmp_session.json --cli car_disconnect '{"slot":"lab"}'
```

---

## 自动化测试

运行零外部依赖端到端协议与工具测试：

```powershell
cd remote-mcp/mcp-server
python test_mcp.py
```
