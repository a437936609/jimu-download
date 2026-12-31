# 积木下载器 · 远程 MCP 调试与动态探测完整使用教程

> 适用版本：**积木下载器 v1.2.0+**（Android 9 / API 28，建议 AOSP 平台签名 + `sharedUserId=android.uid.system`）。

远程 MCP 模块让电脑端 AI（Antigravity / Claude Code / Cursor 等）能够在**车主完全知情且可控**的前提下，直接查看车机画面与 UI 控件树、模拟触控与中文输入、执行双引擎 Shell/环回 ADB 命令、推拉文件，并动态探测车机系统服务与 `AdaptAPI` 信号。

---

## 一、安全设计与架构总览

```text
[电脑 AI (Antigravity / Claude / Cursor)]
        │  MCP stdio (JSON-RPC 2.0，原生 ImageContent 视觉截图)
        ▼
[remote-mcp/mcp-server]  (纯 Python 3.13 标准库，零 pip 依赖)
        │
        ├── 模式 A（局域网 / USB 直连）──► http://<车机IP或127.0.0.1>:18753
        │
        └── 模式 B（4G / 异地跨公网）────► [免费公共转发 或 自建 remote-mcp/relay] ◄══ WSS 长连接 ══ [车机 积木下载器]
```

为彻底杜绝「隐蔽后台/常驻后门」风险，全链路坚持以下硬性安全约束：

1. **默认完全关闭、绝不开机自启**：不注册任何 `BOOT_COMPLETED` 监听；每次必须由车主在首页点击 **「远程 MCP」** 并确认安全弹窗后才会启动前台服务。
2. **严格一次性配对码（纯内存，不落盘）**：每次开启现生成 8 位防混淆随机配对码（如 `YE6W-VW4A`）及二维码；电脑认领一次即刻作废，同一会话只允许 1 个活跃连接；连续输错 5 次自动熔断锁定。
3. **连接后全屏红框强提醒**：电脑配对成功的瞬间，车机屏幕四周立即亮起**鲜红内发光警戒边框**（触摸 100% 穿透，不挡正常使用）+ **屏幕顶部居中红条**（显示客户端名、剩余倒计时、`[日志]`、`[立即断开]`；**仅顶条自身可点，其余区域触摸穿透到下层 UI**），车主在车机任意界面点一下 `[立即断开]` 即可 1 秒切断连接、销毁会话与配对码。
4. **可自定义转发地址**：不硬编码强制远端；可填**免费公共转发**或自建 `remote-mcp/relay`；留空仅局域网/USB 直连。
5. **三项实时权限门闸 & 限时自动销毁**：车机页面提供独立开关实时启停 `Shell/ADB`、`远程触控`、`系统写入/装包/AdaptAPI 写`，默认 30 分钟（可选 15 / 30 / 60 分钟）到期自动断开。

---

## 二、车机端准备工作

1. 在车机上打开 **积木下载器**，点击首页「常用功能」第 8 格 **「远程 MCP」**（或进入「设置 → 厂内工具 → 远程 MCP 调试」）。
2. 左下角 **「网络连接与公网转发」** 提供三档一键切换（**官方免费** / **仅局域网** / **自定义**）：
   - 默认已选中 **「官方免费」**（内置官方节点与密钥，免填直接开箱用；支持「测连通」与「同步官方配置」）；
   - 同 Wi-Fi / 热点或 USB 模拟器请一键切至 **「仅局域网」**（不清空已存自定义配置）；
   - 自建转发中继切至 **「自定义」**，点击 **「手机扫码填写」**（支持同 Wi-Fi 或一键开热点）或 **「剪贴板导入」**（支持整段粘贴 `jimu-relay://`、`mcp_config.json`、`.env` 或 `地址|密钥`），免去车机触屏输入。
3. 点击顶部绿色按钮 **「开启远程 MCP（生成一次性配对码）」**，阅读安全提示并点 **「确认开启」**。
4. 车机屏幕左侧即刻展示 **8 位一次性配对码**（如 `DM2T-KNZV`）与二维码，右上角显示 `等待配对`（如已配转发服务器会同时亮起绿标 `转发在线`）。
5. （按需）右侧 **「车机底层调试能力」** 可一键完成三项底层准备（也可以连接后让 AI 自动调用工具开启）：
   - **开启无线 ADB 5555**：免 `Settings.apk` 直写调试字段并拉起 `adbd` 5555 监听；**若由 MCP 远程请求开启**，车机会弹出悬浮授权框，状态显示「待授权」，需车主点「允许」后才真正开启（本配对会话内通过后不再重复弹）。
   - **授权环回 ADB 密钥**：通过 UID 1000 `IUsbManager.allowUsbDebugging` + `/data/misc/adb/adb_keys` 免弹窗预授权本机环回 RSA 公钥；
   - **开启无障碍 UI 树**：通过 UID 1000 无损追加启用内置 `RemoteAccessibilityService`；**MCP 远程请求时同样弹出授权框**，车主确认后才写入启用名单。

---

## 三、模式 A：局域网 / USB 直连（零服务器部署，最快上手）

适合车机与电脑在同一 Wi-Fi / 手机热点，或电脑通过 USB / `adb` 连着车机或 AAOS 模拟器：

- **同一局域网 / 手机热点**：记下车机页面左下角显示的 `LAN: http://192.168.x.x:18753` 与 8 位配对码。
- **USB / 模拟器 `adb forward`**：在电脑终端执行一次端口转发即可通过 `http://127.0.0.1:18753` 直连：
  ```bash
  adb forward tcp:18753 tcp:18753
  ```

接下来直接跳到「第五节：电脑侧 AI 接入配置」。

---

## 四、模式 B：公网转发（4G / 异地跨网连接）

适合车机使用 4G、电脑不在同一局域网的场景。可先用免费公共节点上手；敏感/长期调试再自建（源码在 [`remote-mcp/relay/`](../remote-mcp/relay/)）。

### 0. 免费公共转发服务

| 项 | 值 |
|---|---|
| 转发地址 | `https://jimu.uestcit.com/car-relay` |
| 接入密钥 | `e1b299e64cfe205f7451473c390ad5745f3a28f4497390db` |

**注意事项：**

1. **学习 / 个人调试用途**，无可用性承诺；满员、限流或维护时请稍后重试或改自建。
2. **配对码勿外传**——认领成功即远程可控车机；看清全屏红框，用完立刻断开。
3. **接入密钥可公开**（挡扫描器用），不是按用户计费的账号；会话安全靠一次性配对码。
4. 公共节点有**全局 / 单 IP 并发上限**；局域网或 USB 场景请留空转发，勿走公共节点。
5. 地址或密钥若有调整，以开源 README / 本教程最新正文为准。

车机端默认「官方免费」模式已内置上表节点与密钥（免手填）；电脑侧 MCP 环境变量填同一组即可：

```json
"CAR_RELAY_URL": "https://jimu.uestcit.com/car-relay",
"CAR_RELAY_SECRET": "e1b299e64cfe205f7451473c390ad5745f3a28f4497390db"
```

### 1. （可选）自建服务器启动（Node.js >= 16.17）

```bash
cd remote-mcp/relay
npm install --omit=dev
cp .env.example .env
```

编辑 `.env`（强烈建议设置一个强随机 `RELAY_ACCESS_SECRET` 防止公网陌生人蹭带宽）：

```env
HOST=127.0.0.1
PORT=18754
RELAY_ACCESS_SECRET=replace-with-your-random-secret
TRUST_PROXY=true
```

使用 `pm2` 或 `systemd` 常驻运行（完整配置模板见 [`remote-mcp/relay/README.md`](../remote-mcp/relay/README.md)）：

```bash
pm2 start server.mjs --name jimu-car-relay
pm2 save
```

### 2. Nginx HTTPS / WSS 反代

参考 [`remote-mcp/relay/nginx.conf.example`](../remote-mcp/relay/nginx.conf.example) 为你的域名（如 `relay.example.com`）配置 TLS 与 WebSocket 升级（关键参数：`proxy_read_timeout 3600s`、`client_max_body_size 16m`）。

验证服务在线：

```bash
curl https://relay.example.com/health
# {"ok":true,"waiting":0,"paired":0,"uptimeSec":18}
```

---

## 五、电脑侧 AI 客户端 MCP 配置（Python 3，零 `pip install` 依赖）

电脑侧 MCP Server 位于本仓库 [`remote-mcp/mcp-server/car_mcp_server.py`](../remote-mcp/mcp-server/car_mcp_server.py)，仅使用 Python 3 标准库（推荐 Python 3.10+ / 3.13），无需安装任何第三方包。

### 1. 在 Antigravity / Claude Code / Cursor 中注册 MCP

> 将下面路径替换为你本地克隆仓库后的实际绝对路径。无需预设配对码，启动零报错。

```json
{
  "mcpServers": {
    "jimu-car-remote": {
      "command": "python",
      "args": [
        "/path/to/jimu-download/remote-mcp/mcp-server/car_mcp_server.py"
      ],
      "env": {
        "CAR_RELAY_URL": "https://jimu.uestcit.com/car-relay",
        "CAR_RELAY_SECRET": "e1b299e64cfe205f7451473c390ad5745f3a28f4497390db",
        "CAR_LAN_URL": "http://127.0.0.1:18753",
        "CAR_CLIENT_NAME": "AI-Agent"
      }
    }
  }
}
```

### 2. 多车多槽（单 MCP）

同一条 `jimu-car-remote` 可并行连接多辆不同车（上限 8 槽）。状态默认落在 `~/.jimu-car-remote/sessions.json`（v2）；旧单文件 `session.json` 启动时自动迁入槽 `default`。

| 规则 | 说明 |
|---|---|
| `car_pair` | **必填** `slot`（如 `dcy11`、`car2`，`^[a-zA-Z0-9_-]{1,32}$`） |
| 其它工具 | 仅 1 槽时可省略 `slot`；≥2 槽必须显式传入 |
| `car_slots` | 列出当前全部槽摘要（不含 token） |
| `car_disconnect` | 传 `slot` 断单车；`all=true` 断全部（慎用） |

多 Cursor 窗口可共用这一条 MCP：各窗 `car_pair(slot=不同名, ...)` 即可，无需在 `mcp.json` 里复制多份配置。

### 3. 对话式配对与操控示例

配置完成后，直接在 AI 对话中发出自然语言指令即可：

- **公网模式配对**：
  > 「连一下我的车机，槽名 `dcy11`，一次性配对码是 `DM2T-KNZV`，帮我截一张当前屏幕并看看前台是什么应用。」
- **多车并行**：
  > 「窗口 A 用槽 `dcy11` 配对码 …；窗口 B 用槽 `ip749` 配对码 …；之后操作都带对应 slot。」
- **局域网直连配对**：
  > 「用局域网 `http://192.168.1.50:18753` 连车机，slot=`lab`，配对码 `YE6W-VW4A`，打开设置页并帮我查一下 `BCM_FUNC_WINDOW_POS` 的 AdaptAPI 支持情况。」
- **结束调试**：
  > 「调试完了，断开槽 `dcy11`。」（AI 调用 `car_disconnect(slot=...)`，或你直接在车机屏幕顶部红条点击 **「立即断开」**，全屏红框 1 秒内消失。）

### 4. 命令行 `--cli` 独立调试模式（可选）

不接 AI 时也可以直接在电脑终端通过 `--cli` 调用全部工具：

```bash
cd remote-mcp/mcp-server

# 列出全部工具
python car_mcp_server.py --list-tools

# 1. 配对（slot 必填；显式 --state-file 时临时记录会话）
python car_mcp_server.py --state-file .tmp_car.json --cli car_pair '{"slot":"lab","pair_code":"YE6W-VW4A","mode":"lan","lan_url":"http://127.0.0.1:18753"}'

# 2. 截屏并保存到本地
python car_mcp_server.py --state-file .tmp_car.json --cli car_screenshot '{"slot":"lab","scale":0.5,"format":"jpeg","save_path":"car.jpg"}'

# 3. 执行车机 Shell 命令
python car_mcp_server.py --state-file .tmp_car.json --cli car_shell '{"slot":"lab","command":"id && getprop ro.build.version.release"}'

# 4. 断开指定槽并在无剩余槽时自动删除临时状态文件
python car_mcp_server.py --state-file .tmp_car.json --cli car_disconnect '{"slot":"lab"}'
```

---

## 六、15 个 MCP 工具能力速查

| 工具名 | 核心能力 | 典型场景 |
|---|---|---|
| `car_pair` | 使用车机 8 位一次性配对码建链（必填 `slot`；支持 `relay` / `lan` / `auto`） | 多车会话起点，成功后车机立刻亮起全屏红框 |
| `car_disconnect` | 断开指定槽或全部槽，销毁对应 `sessionToken` | 结束调试、秒撤车机红框 |
| `car_slots` | 列出本机全部活跃槽摘要（脱敏） | 多窗核对当前连了哪些车 |
| `car_status` | 查询会话剩余时间、车机 UID/分辨率/网络/5555/无障碍与审计日志 | 核对连接与权限状态 |
| `car_shell` | 双引擎执行 Shell/ADB（`system_sh` UID 1000、`local_adbd` UID 2000 环回 5555、`auto` 智能回退） | 查 `dumpsys`/`getprop`/`ps`/系统文件 |
| `car_adb_manage` | 查看/开启/恢复无线 ADB 5555 与一键预授权环回密钥 | 免 `Settings.apk` 开无线 ADB |
| `car_screenshot` | `SurfaceControl` 极速免弹窗截屏（`screencap` 兜底），返回原生 `ImageContent` | 让 AI 直接看见车机当前画面 |
| `car_ui_tree` | 无障碍实时 JSON 控件树 + 前台 Activity（`uiautomator` 兜底） | 精准获取按钮坐标、ID、文案与勾选态 |
| `car_input` | `InputManager` 点/长按/滑/按键、无障碍+剪贴板中文输入、`click_node` 语义点击（支持 `screenshot_after`） | AI 自动操作界面与填写中文 |
| `car_app` | 应用列表、详情、Intent 启动、强停、静默装包、`logcat` 抓取 | 远程装测 APK、拉崩溃日志 |
| `car_file` | 目录列举、文本读写、大文件自动分片 `push`/`pull`、删除 | 远程推 APK/主题包、拉取日志/jar |
| `car_probe` | 12 类静态探针、`service_list`（全部 Binder）、`provider_query`、`class_inspect`（运行时类方法与常量内省）、广播 | 摸清车机运行时隐藏类与服务签名 |
| `car_adaptapi` | 检索内置 1185 条 `invoke-catalog.json`、工厂冒烟、`ICarFunction` 读写/回读、`batch_scan` 多区域矩阵扫描、任意反射调用 | 批量探测车窗/空调/灯光/主题信号 |
| `car_reflect` | 跨调用对象句柄池（TTL 5 分钟）+ 多步通用 Java 反射链 | 动态探测 `CarProperty`/`CarSignal`/`VehicleAPI` 等 |
| `car_watch` | `IFunctionValueWatcher` / `java.lang.reflect.Proxy` 任意接口代理 / 广播 / `ContentObserver` 限时抓事件流 | 实车操作按钮或车窗时抓取实时回调 |

---

## 七、常见问题（FAQ）

- **Q：重复使用同一个配对码时提示 `410 already_claimed`？**  
  A：正常安全行为。每个配对码严格只能使用一次；若需重新连接，在车机页面点击「刷新配对码」或重新开启服务即可生成新码。
- **Q：车机红框没有弹出？**  
  A：请确认安装包使用与车机固件一致的 AOSP 平台签名并运行在 `UID 1000`（首页顶部与远程 MCP 页可核对），应用会自动通过 `SpecialAppOps` 自愈悬浮窗权限；普通调试签名包需手动授权悬浮窗权限。
- **Q：远程 MCP 连接后屏幕摸不动（半死机）？**  
  A：先点顶部红条 **「立即断开」**（或让 AI 调 `car_disconnect`）撤除警戒层，触摸应立刻恢复；**请先抓 log / 反馈包，再重启**，否则冻结现场会被冲掉。1.2.6+ 已修复顶栏红条误吞窗外触摸；若仍复现请带未重启前的 logcat 反馈。
- **Q：`local_adbd` 提示 `127.0.0.1:5555` 连接被拒？**  
  A：先在车机右侧点「开启无线 ADB 5555」与「授权环回 ADB 密钥」，或让 AI 调 `car_adb_manage(action="enable_wireless")`；在部分 QEMU 模拟器上 `adbd` 走 `qemu_pipe` 不绑 TCP 5555，改用默认 `engine="system_sh"` 即可。
- **Q：如何验证本地中继与 MCP 脚本环境正常？**  
  A：分别执行 `cd remote-mcp/relay && npm test` 与 `cd remote-mcp/mcp-server && python test_mcp.py`，全部用例通过即环境就绪。
