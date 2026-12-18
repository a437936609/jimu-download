# 车机远程 MCP 公网转发中继服务端 (`uestcit-download/remote-mcp/relay`)

> 与官网部署副本 `jimu-desktop-website/car-remote-relay` 保持同源同步。
>
> **产品定位**：可免费公共提供 — 公开 HTTPS 入口 +（建议）公开/内置的 `RELAY_ACCESS_SECRET` + 并发容量上限。密钥挡扫描器乱连，不是收费鉴权；会话安全仍靠一次性配对码。

轻量级、无状态落盘、纯内存会话管理的 Node.js 公网中继服务端，用于打通 **车机端（`uestcit-download` 远程 MCP 服务）** 与 **电脑侧 AI MCP 客户端（`uestcit-download/remote-mcp/mcp-server`）** 之间的跨公网加密通信。

- **极简依赖**：仅依赖 `ws`（`^8.18.0`），无数据库、无磁盘持久化。
- **运行要求**：Node.js `>= 16.17.0`（兼容 Node 16 / 18 / 20 / 22+）。
- **核心安全机制**：
  - 一次性配对码原子消费，二次重复认领直接返回 `410 already_claimed`。
  - 256-bit 随机 `sessionToken`，采用 `crypto.timingSafeEqual` 常量时间校验。
  - 可选 `RELAY_ACCESS_SECRET` 接入网关密钥（公网免费部署也建议设置，可写进客户端/文档）。
  - 并发容量：`MAX_SESSIONS` / `MAX_SESSIONS_PER_IP` / `MAX_WS_PER_IP` / `MAX_WS_TOTAL`（默认 100 / 5 / 5 / 同会话上限；满则握手 `503` 或 WS `capacity_full`）。
  - 同 IP / 同等待会话防爆破限流（5 次错误触发 `429` 冷却，定向会话攻击向车机发送 `pair_locked`）。
  - 车机断线、客户端主动断开、会话到期（每 5 秒自动巡检）立即销毁映射与令牌，未完成 RPC 立即返回 `410`。
  - 全程不记录配对码、令牌或接入密钥到日志。

---

## 一、快速本地启动

```bash
cd uestcit-download/remote-mcp/relay
npm install
cp .env.example .env
# 按需编辑 .env（公网请设 RELAY_ACCESS_SECRET；容量默认已适合免费公共）
npm start
```

验证服务存活：

```bash
curl http://127.0.0.1:18754/health
# 返回示例：{"ok":true,"waiting":0,"paired":0,"sessions":0,"maxSessions":100,"uptimeSec":12}
```

运行全量自动化集成测试（零外部测试依赖）：

```bash
npm test
# 或 node test-relay.mjs
```

---

## 二、环境变量说明

| 变量名 | 默认值 | 说明 |
| --- | --- | --- |
| `HOST` | `0.0.0.0` | 监听地址。配合本机 Nginx 反代时建议设为 `127.0.0.1` |
| `PORT` | `18754` | 监听端口 |
| `RELAY_ACCESS_SECRET` | 空（不校验） | 接入密钥。非空时 `WS /ws/device` 与 `POST /api/pair/claim` 必须带匹配的 `X-Relay-Secret`。免费公共可公开此值 |
| `MAX_SESSIONS` | `100` | 全局会话上限（waiting+paired）。`0`=不限制 |
| `MAX_SESSIONS_PER_IP` | `5` | 单 IP 会话上限。`0`=不限制 |
| `MAX_WS_PER_IP` | `5` | 单 IP 同时 WebSocket 上限（握手 `503`）。`0`=不限制 |
| `MAX_WS_TOTAL` | 同 `MAX_SESSIONS`（若会话不限则 100） | 全局 WebSocket 上限（含空闲连接；握手 `503`）。`0`=不限制 |
| `TRUST_PROXY` | `false` | 处于 Nginx / Caddy 等可信反代之后时设为 `true`，从 `X-Forwarded-For` / `X-Real-IP` 读取真实客户端 IP |

> 提示：直接运行 `node server.mjs` 时会自动读取同目录 `.env` 文件（不会覆盖已注入的系统环境变量）。

---

## 三、VPS 生产部署指南

### 方式 A：使用 `systemd`（推荐）

1. 将本目录（或官网侧 `jimu-desktop-website/car-remote-relay/`）放到服务器，例如 `/opt/car-remote-relay`，安装依赖并创建 `.env`：

```bash
cd /opt/car-remote-relay
npm install --omit=dev
cp .env.example .env
# 生成高强度随机接入密钥
openssl rand -hex 24
```

示例 `/opt/car-remote-relay/.env`：

```dotenv
HOST=127.0.0.1
PORT=18754
RELAY_ACCESS_SECRET=替换为上一步生成的48位十六进制密钥
TRUST_PROXY=true
```

2. 创建 systemd 服务单元 `/etc/systemd/system/car-remote-relay.service`：

```ini
[Unit]
Description=Lynkco Car Remote MCP Relay Server
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=www-data
WorkingDirectory=/opt/car-remote-relay
EnvironmentFile=/opt/car-remote-relay/.env
ExecStart=/usr/bin/node /opt/car-remote-relay/server.mjs
Restart=always
RestartSec=3
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
LimitNOFILE=65535

[Install]
WantedBy=multi-user.target
```

3. 启动并设置开机自启：

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now car-remote-relay
sudo systemctl status car-remote-relay
sudo journalctl -u car-remote-relay -f
```

### 方式 B：使用 `pm2`

```bash
cd /opt/car-remote-relay
npm install --omit=dev
HOST=127.0.0.1 PORT=18754 TRUST_PROXY=true RELAY_ACCESS_SECRET="你的随机密钥" \
  pm2 start server.mjs --name car-remote-relay
pm2 save
pm2 startup
```

---

## 四、Nginx HTTPS / WSS 反向代理配置

公网环境下**严禁**明文 `http://` / `ws://` 裸奔，必须通过 Nginx（或 Caddy）配置 TLS 证书提供 `https://` 与 `wss://` 入口。

完整模板见 [nginx.conf.example](./nginx.conf.example)，关键要点如下：

1. **WebSocket 协议升级**：`/ws/device` 必须配置：
   ```nginx
   proxy_http_version 1.1;
   proxy_set_header Upgrade $http_upgrade;
   proxy_set_header Connection $connection_upgrade;
   ```
2. **长连接防超时断流**：必须显式加大读取与发送超时，避免 Nginx 默认 60s 踢断空闲车机 WebSocket：
   ```nginx
   proxy_read_timeout 3600s;
   proxy_send_timeout 3600s;
   proxy_buffering off;
   ```
3. **大载荷支持**：截图与文件推拉需要较大请求体，建议与服务端对齐设置：
   ```nginx
   client_max_body_size 16m;
   ```
4. **申请免费 SSL 证书（Let's Encrypt）**：
   ```bash
   sudo cp nginx.conf.example /etc/nginx/sites-available/car-remote-relay.conf
   sudo ln -s /etc/nginx/sites-available/car-remote-relay.conf /etc/nginx/sites-enabled/
   sudo certbot --nginx -d relay.example.com
   sudo nginx -t && sudo systemctl reload nginx
   ```

配置完成后：
- **车机端（积木下载器 -> 远程 MCP）**：
  - 自定义转发地址填 `https://relay.example.com`（若使用子路径则填 `https://example.com/car-relay`）
  - 接入密钥填 `.env` 中的 `RELAY_ACCESS_SECRET`
- **电脑端（`remote-mcp/mcp-server`）**：
  - 环境变量配置 `CAR_RELAY_URL=https://relay.example.com` 与 `CAR_RELAY_SECRET=<同上密钥>`

---

## 五、协议接口速查

### 1. 车机侧 WebSocket：`WS /ws/device`

- 若配置了 `RELAY_ACCESS_SECRET`，握手必须带 `X-Relay-Secret` 请求头。
- 最大单帧载荷：`16 MiB`；服务端每 `25s` 发送 WebSocket `ping` 巡检存活。

| 方向 | `type` | 说明 |
| --- | --- | --- |
| 车机 -> Relay | `register_pair` | `{ pairCode, ttlSec(60..7200), deviceMeta }`，注册等待配对会话 |
| Relay -> 车机 | `waiting_pair` | `{ sessionId, expiresAt }`，确认进入等待配对态 |
| 车机 -> Relay | `refresh_pair` | `{ pairCode, ttlSec? }`，仅未配对态允许，立刻作废旧配对码 |
| 车机 -> Relay | `extend_ttl` | `{ ttlSec }`，延长当前会话有效期（上限距当前 7200s） |
| Relay -> 车机 | `ttl_extended` | `{ sessionId, expiresAt }` |
| Relay -> 车机 | `peer_paired` | `{ sessionId, clientName, peerAddr, expiresAt }`，触发车机全屏红框 |
| Relay -> 车机 | `pair_locked` | `{ sessionId, reason }`，定向试错超限通知车机作废并刷新配对码 |
| Relay -> 车机 | `rpc_request` | `{ reqId, method, params }`，转发电脑端 RPC 调用 |
| 车机 -> Relay | `rpc_response` | `{ reqId, ok, result?, error? }`，回传 RPC 结果 |
| Relay -> 车机 | `peer_disconnected` | `{ reason: "client_disconnect" }`，电脑端主动断开 |
| Relay -> 车机 | `session_expired` | `{ sessionId, reason: "expired" }`，会话到期后关闭 WS |
| 车机 -> Relay | `device_disconnect` | `{ reason }`，车机主动断开，立刻清理会话与未完成 RPC |

### 2. 电脑侧 HTTP API

| 接口 | 鉴权 | 说明 |
| --- | --- | --- |
| `GET /health` | 无 | 返回 `{ ok, waiting, paired, sessions, maxSessions, uptimeSec }`，不泄露密钥/配对码 |
| `POST /api/pair/claim` | 可选 `X-Relay-Secret` | Body `{ pairCode, clientName?, sessionId? }`，成功返回 `200` 及 `sessionId`/`sessionToken`/`expiresAt`/`deviceMeta`；重复认领 `410`；不存在 `404`；连续失败 5 次 `429` |
| `POST /api/sessions/:id/rpc` | `Bearer <sessionToken>` | Body `{ method, params?, timeoutMs?(1000..120000) }`，返回 `200 { ok, result, error }`；超时 `504`；已销毁/断线 `410`；Token 错误 `401` |
| `GET /api/sessions/:id/screenshot` | `Bearer <sessionToken>` | 透传 `scale`/`format`/`quality`/`displayId`/`method` 调用 `screen.capture`，直接返回 `image/jpeg` 或 `image/png` 二进制流 |
| `POST /api/sessions/:id/disconnect` | `Bearer <sessionToken>` | 通知车机 `peer_disconnected`，立刻销毁会话与令牌并返回 `200 { ok: true }` |

---

## 六、免费公共部署建议

1. **强制启用 TLS（HTTPS / WSS）**：防止公网链路窃听密钥、配对码、`sessionToken` 以及截图与 Shell 输出。
2. **设置并可公开 `RELAY_ACCESS_SECRET`**：挡扫描器乱连；写进积木下载器默认值 / MCP 文档即可，无需按用户计费鉴权。
3. **保留默认容量上限**（或按机器调大）：满载时握手 `503 capacity_full` / `ip_capacity_full`，避免被空连接占坑。
4. **本机监听 `127.0.0.1`**：Nginx 反代，勿把 18754 直接暴露公网；仅开放 80/443。
5. **仅在有反代时开启 `TRUST_PROXY=true`**：避免伪造 `X-Forwarded-For` 绕过 IP 限流与每 IP 容量。
6. **用完即断**：车机配对后全屏红框；会话默认约 30 分钟，调试完及时断开。
