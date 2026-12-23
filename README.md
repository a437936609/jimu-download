# 积木下载器（`com.uestcit.download`）

面向车机（如领克 820A · Android 9 / API 28）的应用下载、系统管理与 **AI 远程 MCP 调试** 一体化工具。v1.2.0 带来全新 **Obsidian Cockpit Glass 现代深色车机座舱 UI** 与首页直达的 **安全可控远程 MCP 套件**（内置公网转发中继源码 + 纯 Python 零依赖电脑侧 MCP Server）。

---

## 一、核心功能一览

| 模块 | 说明 |
|------|------|
| **现代座舱首页（v1.2.0 重构）** | 全页面统一 `56dp` 顶栏状态栏安全距防叠字；首页 2×4 宽敞 Bento 磁贴 + 卡片化应用清单 + 可折叠底栏日志条 |
| **应用清单与自更新** | 拉取服务端 `apps.json` 一键下载安装，支持 `download/latest.json` 自更新提示 |
| **静默安装** | 优先 `PackageInstaller` 静默会话并等待终态回报；失败自动回退系统安装界面 |
| **应用管理 & 权限承接** | 强停 / 停用·启用 / 清缓存 / 清数据 / 卸载；承接系统「未知来源」「悬浮窗」「通知使用权」「运行时权限」「开机自启」设置入口 |
| **内存分析 & 垃圾清理** | 整机可用内存与各应用 PSS / CPU 排行；一键扫删安装残片与可再生媒体缓存 |
| **二维码传 APK & U 盘安装** | 开启本机热点 + HTTP 手机扫码上传安装；浏览 U 盘目录一键静默安装 |
| **远程 MCP 调试与动态探测（v1.2.0 新增）** | 默认关闭、绝不自启；支持自定义公网转发地址或局域网直连、**8 位一次性配对码 + 二维码**、**连接后全屏红框 + 顶栏「立即断开」浮窗**；供电脑 AI 直接截屏、读无障碍 UI 树、远程触控与中文输入、双引擎 Shell/环回 ADB、推拉文件及动态探测 `AdaptAPI`（内置 1185 条目录）/ 系统隐藏 API / 实时事件监听 |

> **运行前提**：完整系统级能力（静默安装、未知来源/悬浮窗自愈、无线 ADB 5555、无弹窗 `SurfaceControl` 截屏、`InputManager` 触控注入）依赖与目标车机固件一致的 **AOSP test platform** 证书签名与 `sharedUserId=android.uid.system`（UID 1000）。

---

## 二、界面预览（v1.2.0 · 1920×1080 实拍）

| 首页（2×4 Bento 磁贴 + 折叠日志） | 远程 MCP 待配对（一次性配对码 + 二维码） |
|---|---|
| ![首页](docs/screenshots/01-main.webp) | ![远程 MCP 待配对](docs/screenshots/06-remote-mcp-waiting.webp) |

| 远程 MCP 已连接（全屏红框 + 顶栏一键断开） | 设置页（双栏卡片 + 厂内工具） |
|---|---|
| ![全屏红框提醒](docs/screenshots/07-remote-mcp-connected.webp) | ![设置页](docs/screenshots/02-settings.webp) |

| 应用管理 | 内存分析 | 权限管理 |
|---|---|---|
| ![应用管理](docs/screenshots/03-apps.webp) | ![内存分析](docs/screenshots/04-mem.webp) | ![权限管理](docs/screenshots/05-perms.webp) |

---

## 三、仓库目录结构

```text
jimu-download/
├── app/                         # 安卓车机端 APK 源码（Java 17 / API 27-28）
│   └── src/main/
│       ├── assets/invoke-catalog.json        # 1185 条 AdaptAPI 动态探测目录
│       └── java/com/uestcit/download/
│           ├── remote/                       # 远程 MCP 服务、一次性配对、全屏红框、双引擎 ADB、探测与触控引擎
│           ├── perm/                         # AppOps / 通知 / 开机自启权限管理
│           ├── proc/                         # 进程内存与 CPU 采集
│           └── junk/                         # 垃圾清理白名单引擎
├── remote-mcp/
│   ├── relay/                   # Node.js (>=16.17) 公网转发中继服务端（仅依赖 ws）
│   └── mcp-server/              # Python 3 零外部依赖 MCP Server（15 个 AI 工具 + 多槽 + --cli）
├── libs/                        # compileOnly ecarx.adapterapi.jar 编译桩
└── docs/
    ├── remote-mcp-guide.md      # 远程 MCP 完整部署与使用教程
    └── screenshots/             # v1.2.0 实机截图
```

---

## 四、远程 MCP 快速上手教程

完整部署、Nginx 反代与 15 个工具（含多槽）参数示例请看 [**远程 MCP 完整使用教程 (`docs/remote-mcp-guide.md`)**](docs/remote-mcp-guide.md)。以下为 3 分钟速通步骤：

### 第 1 步：车机端开启一次性配对

1. 打开车机上的 **积木下载器** → 点击首页第 8 格 **「远程 MCP」**。
2. 转发模式默认已内置并选中 **「官方免费」**，跨公网 4G 直接免填地址与密钥；同 Wi-Fi / 热点或 USB `adb forward` 调试可一键切至 **「仅局域网」**；若使用自建中继，切至 **「自定义」** 后可用 **「手机扫码填写」** 或 **「剪贴板导入」** 免车机打字写入。
3. 点击 **「开启远程 MCP（生成一次性配对码）」** 并确认安全提示，记下屏幕展示的 **8 位一次性配对码**（例如 `YE6W-VW4A`）。

### 第 2 步：公网转发（4G / 异地）— 免费公共 或 自建

仅在车机走 4G、与电脑不在同一局域网时需要。同局域网或 USB 可跳过；USB / 模拟器执行一次：

```bash
adb forward tcp:18753 tcp:18753
```

#### 免费公共转发服务（推荐上手）

| 项 | 值 |
|---|---|
| 转发地址 | `https://jimu.uestcit.com/car-relay` |
| 接入密钥 | `e1b299e64cfe205f7451473c390ad5745f3a28f4497390db` |

- **车机**：默认「官方免费」已内置上表节点与密钥（可点「测连通」验证或「同步官方配置」拉取官网最新节点），**无需手动输入**。
- **电脑 MCP**：`CAR_RELAY_URL` / `CAR_RELAY_SECRET` 填同一组。

**注意事项（请务必阅读）：**

1. **仅供学习与个人调试**，无 SLA；高峰可能限流、排队或短暂不可用，地址/密钥若轮换以本 README 为准。
2. **配对码 = 远程控制权**：勿把屏幕上的 8 位码发群、截图外传；认领成功后车机会全屏红框，用完请点「立即断开」或让 AI 调 `car_disconnect`。
3. **接入密钥不是账号密码**：公开写在文档里，用于挡住扫描器乱连；真正会话安全靠一次性配对码 + 限时销毁。
4. **公共中继有并发上限**（全局 / 单 IP）；满员时连接失败属正常，可稍后重试或改用自建。
5. **敏感、长期、多人共用**场景请自建中继（见下），勿依赖公共节点。
6. 同 Wi-Fi / USB 直连时**不要**填公共地址，留空即可，更稳更快。

#### （可选）自建转发中继

详参 [`remote-mcp/relay/README.md`](remote-mcp/relay/README.md)：

```bash
cd remote-mcp/relay
npm install --omit=dev
cp .env.example .env      # 建议配置 RELAY_ACCESS_SECRET + 容量上限
npm start                 # 默认监听 18754，生产环境配 Nginx WSS 反代
```

### 第 3 步：在电脑 AI 客户端配置 MCP Server

电脑端 [`remote-mcp/mcp-server/car_mcp_server.py`](remote-mcp/mcp-server/car_mcp_server.py) 基于纯 Python 3 标准库，**无需 `pip install`**。将以下配置加入 Antigravity / Claude Code / Cursor 的 MCP 配置文件（将路径替换为本地真实路径）：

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

### 第 4 步：把配对码发给 AI 开始调试

直接对 AI 说：

> 「连上我的车机，配对码是 `YE6W-VW4A`，帮我截个图并读取当前页面控件树。」

- AI 自动调用 `car_pair` 完成一次性认领 → 车机屏幕立刻亮起 **全屏红色警戒边框 + 顶部 `[立即断开]` 胶囊** → 原配对码即刻作废不可复用。
- 之后 AI 可直接调用 `car_screenshot`、`car_ui_tree`、`car_input`（含中文输入与语义点击）、`car_shell`（UID 1000 / 环回 UID 2000 双引擎）、`car_adb_manage`、`car_app`、`car_file`、`car_probe`、`car_adaptapi`、`car_reflect`、`car_watch`。
- 调试结束时让 AI 调用 `car_disconnect`，或**随时在车机任意界面点击顶部红条「立即断开」**，全屏红框 1 秒内消失、会话彻底销毁。

---

## 五、从源码构建与测试

### 1. 构建安卓 APK（Java 17 / Android SDK 34）

项目采用**纯 Java 反射与动态代理机制**对接车机系统能力，编译期**零专有二进制依赖**，无需任何厂商特定私有 JAR 包（详见 [`libs/README.md`](libs/README.md)）：

```powershell
# 运行纯 Java 单元测试 + 构建 Debug APK
.\gradlew.bat testDebugUnitTest assembleDebug
# 产物：app\build\outputs\apk\debug\app-debug.apk
```

需要车机系统 UID 1000 能力时，请使用与目标车机固件一致的 **AOSP test platform**（或该固件实际平台）证书经 `apksigner` 补齐干净 `v1 + v2`（`--min-sdk-version 19`）重签后再安装。

### 2. 运行中继服务端与 MCP Server 自动化测试

```bash
# 公网 Relay 集成测试（11 项，Node >= 16.17）
cd remote-mcp/relay && npm install && npm test

# 电脑侧 MCP Server 端到端协议测试（5 组，纯 Python 3）
cd ../mcp-server && python test_mcp.py
```

---

## 六、服务端静态清单约定

下载器通过可配置的 Base URL 访问两类静态清单（字段示例见 [`docs/apps.json.example`](docs/apps.json.example)、[`docs/latest.json.example`](docs/latest.json.example)）：

| 资源 | 用途 |
|------|------|
| `{base}/apps/apps.json` | 可安装应用列表与 APK 地址 |
| `{base}/download/latest.json` | 本包自更新（`versionName` / `versionCode` / `apk` / `whatsNew`） |

---

## 开源协议与第三方声明 (License & Notice)

本项目采用 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 协议开源。

有关本项目使用的第三方开源软件、依赖项与版权说明，请参阅：
- [NOTICE](NOTICE)：第三方开源软件版权与归属声明
- [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)：第三方组件开源许可证全文及详情

> **免责与合规声明**：本软件仅供车机技术研究、个人学习交流与车主本人授权的开发调试使用。在遵守 GPL-3.0 协议条款的同时，严禁任何未经车主明确知情授权的越权访问、远程监控或商业转售行为。
