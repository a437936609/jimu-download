package com.uestcit.download.remote;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * 公网转发客户端（OkHttp 4.12.0，双通道自动回落）：
 * 1. 优先尝试原生 WebSocket（{@code wss://host/prefix/ws/device}），零开销全双工；
 * 2. 当 CDN / 反向代理不支持 WebSocket（握手返回 HTTP 404/400/405/426/501/502/200）时，
 *    自动无缝降级为纯 HTTPS {@code POST} 长轮询通道（{@code /api/device/{register,poll,reply,refresh,extend,disconnect}}），
 *    天然穿透阿里云普通 CDN 与任意纯 HTTPS 反代；
 * 3. 支持可选 {@code X-Relay-Secret} 接入密钥头、指数退避自动重连与完整 Relay 协议帧。
 */
public final class RelayWsClient {

    public enum Status {
        DISABLED,
        CONNECTING,
        CONNECTED_WAITING,
        CONNECTED_PAIRED,
        RECONNECTING,
        ERROR
    }

    public interface Listener {
        String getCurrentPairCodeRaw();

        int getRemainingTtlSeconds();

        boolean isWaitingForPair();

        JSONObject getDeviceMeta();

        void onRelayStatusChanged(Status status, String detail);

        void onWaitingPairConfirmed(String relaySessionId, long expiresAtMs);

        void onTtlExtended(long expiresAtMs);

        void onPeerPaired(String relaySessionId, String clientName, String peerAddr, long expiresAtMs);

        void onPeerDisconnected(String reason);

        void onSessionExpired();

        void onPairLocked(String reason);

        JSONObject executeRpc(String method, JSONObject params) throws Exception;
    }

    private static final MediaType JSON_MEDIA =
            MediaType.parse("application/json; charset=utf-8");
    private static final long PING_INTERVAL_SEC = 20L;
    private static final long INITIAL_BACKOFF_MS = 2_000L;
    private static final long MAX_BACKOFF_MS = 30_000L;
    private static final int DEFAULT_HTTP_POLL_WAIT_MS = 20_000;
    private static final int MAX_PAIRED_POLL_RETRIES = 2;

    private final RemoteAuditLog auditLog;
    private final Listener listener;
    private final OkHttpClient okHttpClient;
    private final OkHttpClient httpPollClient;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService rpcPool = Executors.newCachedThreadPool();
    private final ExecutorService httpPollExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile String wsUrl = "";
    private volatile String httpBaseUrl = "";
    private volatile String relaySecret = "";
    private volatile WebSocket activeSocket;
    private volatile Status status = Status.DISABLED;
    private volatile String statusDetail = "未配置公网转发";
    private ScheduledFuture<?> reconnectFuture;
    private long currentBackoffMs = INITIAL_BACKOFF_MS;
    private boolean autoReconnect = false;

    // 纯 HTTPS 长轮询状态（受 synchronized(this) 或 generation 保护）
    private volatile boolean useHttpPolling = false;
    private volatile long httpGeneration = 0L;
    private volatile String httpSessionId = "";
    private volatile String httpDeviceToken = "";
    private volatile Call activePollCall;

    public RelayWsClient(RemoteAuditLog auditLog, Listener listener) {
        this.auditLog = auditLog;
        this.listener = listener;
        this.okHttpClient = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(PING_INTERVAL_SEC, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
        this.httpPollClient = new OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(35, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build();
    }

    public Status getStatus() {
        return status;
    }

    public String getStatusDetail() {
        return statusDetail;
    }

    public synchronized void connect(String rawUrl, String secret) {
        if (closed.get()) {
            return;
        }
        cancelReconnectLocked();
        closeSocketLocked(1000, "reconnect");
        stopHttpPollingLocked(false, "reconnect");

        String normalizedWs = RemoteMcpConfig.normalizeRelayWsUrl(rawUrl);
        String normalizedHttp = RemoteMcpConfig.normalizeRelayHttpBase(rawUrl);
        this.wsUrl = normalizedWs;
        this.httpBaseUrl = normalizedHttp;
        this.relaySecret = secret == null ? "" : secret.trim();
        this.useHttpPolling = false;

        if (normalizedWs.isEmpty()) {
            this.autoReconnect = false;
            updateStatus(Status.DISABLED, "仅局域网直连（未配置公网转发地址）");
            return;
        }

        this.autoReconnect = true;
        this.currentBackoffMs = INITIAL_BACKOFF_MS;
        openSocketLocked();
    }

    public synchronized void reconnectNow() {
        if (closed.get() || !autoReconnect || wsUrl.isEmpty()) {
            return;
        }
        cancelReconnectLocked();
        closeSocketLocked(1000, "network_reconnect");
        stopHttpPollingLocked(false, "network_reconnect");
        currentBackoffMs = INITIAL_BACKOFF_MS;
        if (useHttpPolling) {
            startHttpPollingLocked();
        } else {
            openSocketLocked();
        }
    }

    public synchronized void disconnect(String reason) {
        autoReconnect = false;
        cancelReconnectLocked();
        if (activeSocket != null) {
            sendDeviceDisconnect(reason);
        }
        closeSocketLocked(1000, reason == null ? "disconnect" : reason);
        stopHttpPollingLocked(true, reason == null ? "disconnect" : reason);
        updateStatus(Status.DISABLED, "已断开公网转发");
    }

    public void shutdown() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        synchronized (this) {
            autoReconnect = false;
            cancelReconnectLocked();
            if (activeSocket != null) {
                sendDeviceDisconnect("service_stop");
            }
            closeSocketLocked(1000, "service_stop");
            stopHttpPollingLocked(true, "service_stop");
        }
        scheduler.shutdownNow();
        httpPollExecutor.shutdownNow();
        rpcPool.shutdownNow();
        try {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
            httpPollClient.dispatcher().executorService().shutdown();
            httpPollClient.connectionPool().evictAll();
        } catch (Throwable ignored) {
            // ignore
        }
    }

    public void sendRefreshPair(final String newRawPairCode, final int ttlSec) {
        if (newRawPairCode == null || newRawPairCode.isEmpty()) {
            return;
        }
        final int clampedTtl = Math.max(60, Math.min(7200, ttlSec));
        if (useHttpPolling) {
            final String sid = httpSessionId;
            final String tok = httpDeviceToken;
            final String base = httpBaseUrl;
            if (sid.isEmpty() || tok.isEmpty() || base.isEmpty()) {
                return;
            }
            rpcPool.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONObject body = new JSONObject();
                        body.put("sessionId", sid);
                        body.put("pairCode", newRawPairCode);
                        body.put("ttlSec", clampedTtl);
                        body.put("deviceMeta", listener.getDeviceMeta());
                        HttpPostResult res = postJson(base + "/api/device/refresh", body, tok, null);
                        if (res.code == 200 && res.json != null) {
                            long exp = res.json.optLong("expiresAt", 0L);
                            listener.onWaitingPairConfirmed(sid, exp);
                        } else if (res.code == 410 || res.code == 401) {
                            reconnectNow();
                        }
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
            });
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "refresh_pair");
            msg.put("pairCode", newRawPairCode);
            msg.put("ttlSec", clampedTtl);
            sendJson(msg);
        } catch (Exception ignored) {
            // ignore
        }
    }

    public void sendExtendTtl(final int addTtlSec) {
        final int clampedTtl = Math.max(60, Math.min(7200, addTtlSec));
        if (useHttpPolling) {
            final String sid = httpSessionId;
            final String tok = httpDeviceToken;
            final String base = httpBaseUrl;
            if (sid.isEmpty() || tok.isEmpty() || base.isEmpty()) {
                auditLog.warn("relay", "HTTPS 续期失败：当前转发会话未就绪（sessionId/token 为空）");
                return;
            }
            rpcPool.execute(new Runnable() {
                @Override
                public void run() {
                    final int maxAttempts = 3;
                    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                        try {
                            JSONObject body = new JSONObject();
                            body.put("sessionId", sid);
                            body.put("ttlSec", clampedTtl);
                            HttpPostResult res = postJson(base + "/api/device/extend", body, tok, null);
                            if (res.code == 200 && res.json != null) {
                                long exp = res.json.optLong("expiresAt", 0L);
                                if (exp > 0L) {
                                    listener.onTtlExtended(exp);
                                }
                                auditLog.info("relay", "HTTPS 转发续期成功（+" + (clampedTtl / 60) + " 分钟）");
                                return;
                            }
                            String errMsg = res.json != null ? res.json.optString("error", "") : "";
                            if (res.code == 401 || res.code == 410) {
                                auditLog.warn("relay", "HTTPS 转发续期被拒（HTTP " + res.code
                                        + (errMsg.isEmpty() ? "" : ": " + errMsg) + "）");
                                return;
                            }
                            auditLog.warn("relay", "HTTPS 转发续期返回 HTTP " + res.code
                                    + (errMsg.isEmpty() ? "" : ": " + errMsg)
                                    + "（第 " + attempt + "/" + maxAttempts + " 次）");
                        } catch (Throwable t) {
                            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                            auditLog.warn("relay", "HTTPS 转发续期异常：" + msg
                                    + "（第 " + attempt + "/" + maxAttempts + " 次）");
                        }
                        if (attempt < maxAttempts) {
                            sleepQuietly(1000L);
                        }
                    }
                }
            });
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "extend_ttl");
            msg.put("ttlSec", clampedTtl);
            boolean sent = sendJson(msg);
            if (!sent) {
                auditLog.warn("relay", "WebSocket 续期发送失败：当前连接未就绪");
            }
        } catch (Exception e) {
            auditLog.warn("relay", "WebSocket 续期构造失败：" + e.getMessage());
        }
    }

    public void sendDeviceDisconnect(String reason) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "device_disconnect");
            msg.put("reason", reason == null ? "device_disconnect" : reason);
            sendJson(msg);
        } catch (Exception ignored) {
            // ignore
        }
    }

    // ==================== WebSocket 主通道 ====================

    private void sendRegisterPair() {
        if (!listener.isWaitingForPair()) {
            return;
        }
        String rawCode = listener.getCurrentPairCodeRaw();
        if (rawCode == null || rawCode.isEmpty()) {
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "register_pair");
            msg.put("pairCode", rawCode);
            msg.put("ttlSec", Math.max(60, Math.min(7200, listener.getRemainingTtlSeconds())));
            msg.put("deviceMeta", listener.getDeviceMeta());
            sendJson(msg);
        } catch (Exception e) {
            auditLog.error("relay", "发送 register_pair 失败：" + e.getMessage());
        }
    }

    private void sendRpcResponse(String reqId, boolean ok, Object result, String error) {
        if (useHttpPolling) {
            sendHttpRpcResponse(reqId, ok, result, error);
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "rpc_response");
            msg.put("reqId", reqId);
            msg.put("ok", ok);
            if (ok) {
                msg.put("result", result == null ? new JSONObject() : result);
            } else {
                msg.put("error", error == null ? "rpc_error" : error);
            }
            sendJson(msg);
        } catch (Exception e) {
            auditLog.error("relay", "发送 rpc_response 失败：" + e.getMessage());
        }
    }

    private void sendHttpRpcResponse(String reqId, boolean ok, Object result, String error) {
        String sid = httpSessionId;
        String tok = httpDeviceToken;
        String base = httpBaseUrl;
        if (sid.isEmpty() || tok.isEmpty() || base.isEmpty()) {
            return;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("sessionId", sid);
            body.put("reqId", reqId);
            body.put("ok", ok);
            if (ok) {
                body.put("result", result == null ? new JSONObject() : result);
            } else {
                body.put("error", error == null ? "rpc_error" : error);
            }
            HttpPostResult res = postJson(base + "/api/device/reply", body, tok, null);
            if (res.code < 200 || res.code >= 300) {
                auditLog.warn("relay", "HTTPS 回传 rpc_response 返回 HTTP " + res.code);
            }
        } catch (Exception e) {
            auditLog.error("relay", "HTTPS 回传 rpc_response 失败：" + e.getMessage());
        }
    }

    private boolean sendJson(JSONObject msg) {
        WebSocket ws = activeSocket;
        return ws != null && ws.send(msg.toString());
    }

    private void openSocketLocked() {
        if (closed.get() || wsUrl.isEmpty()) {
            return;
        }
        updateStatus(Status.CONNECTING, "正在连接转发服务器：" + wsUrl);
        Request.Builder rb = new Request.Builder().url(wsUrl);
        if (!relaySecret.isEmpty()) {
            rb.header("X-Relay-Secret", relaySecret);
        }
        final WebSocket created = okHttpClient.newWebSocket(rb.build(), new WebSocketListener() {
            @Override
            public void onOpen(@NonNull WebSocket webSocket, @NonNull Response response) {
                if (webSocket != activeSocket) {
                    webSocket.close(1000, "superseded");
                    return;
                }
                synchronized (RelayWsClient.this) {
                    currentBackoffMs = INITIAL_BACKOFF_MS;
                }
                auditLog.info("relay", "转发 WebSocket 已连接：" + wsUrl);
                sendRegisterPair();
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull String text) {
                if (webSocket != activeSocket) {
                    return;
                }
                handleIncomingFrame(text);
            }

            @Override
            public void onClosing(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                webSocket.close(code, reason);
            }

            @Override
            public void onClosed(@NonNull WebSocket webSocket, int code, @NonNull String reason) {
                onSocketLost(webSocket, "连接关闭(" + code + (reason.isEmpty() ? "" : ": " + reason) + ")", -1);
            }

            @Override
            public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t, @Nullable Response response) {
                int httpCode = response != null ? response.code() : -1;
                String extra = httpCode > 0 ? (" HTTP " + httpCode) : "";
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                onSocketLost(webSocket, "连接失败" + extra + "：" + msg, httpCode);
            }
        });
        activeSocket = created;
    }

    // ==================== 纯 HTTPS 长轮询自动回落通道 ====================

    static boolean shouldFallbackToHttpPolling(int wsFailureHttpCode) {
        return wsFailureHttpCode == 404
                || wsFailureHttpCode == 400
                || wsFailureHttpCode == 405
                || wsFailureHttpCode == 426
                || wsFailureHttpCode == 501
                || wsFailureHttpCode == 502
                || wsFailureHttpCode == 200;
    }

    private void startHttpPollingLocked() {
        if (closed.get() || !autoReconnect || httpBaseUrl.isEmpty()) {
            return;
        }
        final long gen = ++httpGeneration;
        httpSessionId = "";
        httpDeviceToken = "";
        cancelActivePollCallLocked();
        updateStatus(Status.CONNECTING, "正在使用纯 HTTPS 通道连接转发：" + httpBaseUrl);
        httpPollExecutor.execute(new Runnable() {
            @Override
            public void run() {
                runHttpPollingLoop(gen);
            }
        });
    }

    private void runHttpPollingLoop(final long gen) {
        if (!isHttpGenActive(gen)) {
            return;
        }
        if (!listener.isWaitingForPair()) {
            return;
        }
        String rawCode = listener.getCurrentPairCodeRaw();
        if (rawCode == null || rawCode.isEmpty()) {
            return;
        }

        String base = httpBaseUrl;
        String secret = relaySecret;
        int pollWaitMs = DEFAULT_HTTP_POLL_WAIT_MS;

        // 1. POST /api/device/register
        try {
            JSONObject regBody = new JSONObject();
            regBody.put("pairCode", rawCode);
            regBody.put("ttlSec", Math.max(60, Math.min(7200, listener.getRemainingTtlSeconds())));
            regBody.put("deviceMeta", listener.getDeviceMeta());

            HttpPostResult regRes = postJson(base + "/api/device/register", regBody, null, secret);
            if (!isHttpGenActive(gen)) {
                return;
            }
            if (regRes.code != 200 || regRes.json == null || !regRes.json.optBoolean("ok", false)) {
                String errCode = regRes.json != null ? regRes.json.optString("error", "") : "";
                String reason;
                if (regRes.code == 401) {
                    reason = "转发鉴权失败（HTTP 401，请检查接入密钥）";
                } else if (regRes.code == 404) {
                    reason = "服务端暂未开启纯 HTTPS 转发通道（HTTP 404），请更新中继 server.mjs";
                } else if (regRes.code == 503) {
                    reason = "转发节点已满载（HTTP 503" + (errCode.isEmpty() ? "" : ": " + errCode) + "）";
                } else {
                    reason = "HTTPS 注册失败（HTTP " + regRes.code
                            + (errCode.isEmpty() ? "" : ": " + errCode) + "）";
                }
                onHttpLoopLost(gen, reason, false);
                return;
            }

            String sid = regRes.json.optString("sessionId", "");
            String tok = regRes.json.optString("deviceToken", "");
            long expiresAt = regRes.json.optLong("expiresAt", 0L);
            pollWaitMs = Math.max(5_000, Math.min(25_000,
                    regRes.json.optInt("pollWaitMs", DEFAULT_HTTP_POLL_WAIT_MS)));

            if (sid.isEmpty() || tok.isEmpty()) {
                onHttpLoopLost(gen, "HTTPS 注册响应缺少 sessionId/deviceToken", false);
                return;
            }

            synchronized (this) {
                if (!isHttpGenActive(gen)) {
                    return;
                }
                httpSessionId = sid;
                httpDeviceToken = tok;
                currentBackoffMs = INITIAL_BACKOFF_MS;
            }
            auditLog.info("relay", "纯 HTTPS 长轮询转发已连接：" + base);
            updateStatus(Status.CONNECTED_WAITING, "HTTPS 转发已在线，等待一次性配对");
            listener.onWaitingPairConfirmed(sid, expiresAt);
        } catch (Exception e) {
            if (!isHttpGenActive(gen)) {
                return;
            }
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            onHttpLoopLost(gen, "HTTPS 注册连接失败：" + msg, false);
            return;
        }

        // 2. 持续 POST /api/device/poll 长轮询接收下行事件
        int pairedTransientErrors = 0;
        while (isHttpGenActive(gen)) {
            String sid = httpSessionId;
            String tok = httpDeviceToken;
            if (sid.isEmpty() || tok.isEmpty()) {
                break;
            }
            try {
                JSONObject pollBody = new JSONObject();
                pollBody.put("sessionId", sid);
                pollBody.put("waitMs", pollWaitMs);

                Request req = new Request.Builder()
                        .url(base + "/api/device/poll")
                        .header("Authorization", "Bearer " + tok)
                        .header("Accept", "application/json")
                        .header("Cache-Control", "no-cache")
                        .post(RequestBody.create(pollBody.toString(), JSON_MEDIA))
                        .build();
                Call call = httpPollClient.newCall(req);
                synchronized (this) {
                    if (!isHttpGenActive(gen)) {
                        return;
                    }
                    activePollCall = call;
                }

                try (Response resp = call.execute()) {
                    synchronized (this) {
                        if (activePollCall == call) {
                            activePollCall = null;
                        }
                    }
                    if (!isHttpGenActive(gen)) {
                        return;
                    }

                    int code = resp.code();
                    ResponseBody bodyObj = resp.body();
                    String bodyStr = bodyObj == null ? "" : bodyObj.string();

                    if (code == 200) {
                        pairedTransientErrors = 0;
                        JSONObject json = bodyStr.trim().isEmpty()
                                ? new JSONObject() : new JSONObject(bodyStr);
                        JSONArray events = json.optJSONArray("events");
                        if (events != null) {
                            for (int i = 0; i < events.length(); i++) {
                                JSONObject evt = events.optJSONObject(i);
                                if (evt != null && isHttpGenActive(gen)) {
                                    handleIncomingFrame(evt.toString());
                                }
                            }
                        }
                        if (json.optBoolean("closed", false)) {
                            return;
                        }
                        continue;
                    }

                    if (code == 410 || code == 401) {
                        boolean wasPaired = (status == Status.CONNECTED_PAIRED);
                        onHttpLoopLost(gen, "HTTPS 转发会话已结束（HTTP " + code + "）", wasPaired);
                        return;
                    }

                    // 其它 5xx / 代理瞬时错误
                    if (status == Status.CONNECTED_PAIRED && pairedTransientErrors < MAX_PAIRED_POLL_RETRIES) {
                        pairedTransientErrors++;
                        auditLog.warn("relay", "HTTPS 轮询瞬时返回 HTTP " + code + "，第 "
                                + pairedTransientErrors + " 次快速重试");
                        sleepQuietly(1000L);
                        continue;
                    }
                    onHttpLoopLost(gen, "HTTPS 轮询失败（HTTP " + code + "）",
                            status == Status.CONNECTED_PAIRED);
                    return;
                }
            } catch (Exception e) {
                if (!isHttpGenActive(gen)) {
                    return;
                }
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (status == Status.CONNECTED_PAIRED && pairedTransientErrors < MAX_PAIRED_POLL_RETRIES) {
                    pairedTransientErrors++;
                    auditLog.warn("relay", "HTTPS 轮询网络波动（" + msg + "），第 "
                            + pairedTransientErrors + " 次快速重试");
                    sleepQuietly(1000L);
                    continue;
                }
                onHttpLoopLost(gen, "HTTPS 轮询中断：" + msg, status == Status.CONNECTED_PAIRED);
                return;
            }
        }
    }

    private boolean isHttpGenActive(long gen) {
        return !closed.get() && autoReconnect && useHttpPolling && httpGeneration == gen;
    }

    private void onHttpLoopLost(long gen, String reason, boolean pairedLost) {
        boolean notifyPaired = false;
        synchronized (this) {
            if (httpGeneration != gen || closed.get() || !autoReconnect) {
                return;
            }
            cancelActivePollCallLocked();
            httpSessionId = "";
            httpDeviceToken = "";
            if (pairedLost || status == Status.CONNECTED_PAIRED) {
                autoReconnect = false;
                notifyPaired = true;
            } else {
                scheduleReconnectLocked(reason);
            }
        }
        if (notifyPaired) {
            auditLog.warn("relay", "HTTPS 转发在已配对态中断，会话已结束：" + reason);
            updateStatus(Status.DISABLED, "转发连接中断，已自动断开");
            try {
                listener.onPeerDisconnected("relay_http_lost: " + reason);
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private void stopHttpPollingLocked(boolean notifyServer, final String reason) {
        httpGeneration++;
        cancelActivePollCallLocked();
        final String sid = httpSessionId;
        final String tok = httpDeviceToken;
        final String base = httpBaseUrl;
        httpSessionId = "";
        httpDeviceToken = "";
        if (notifyServer && !sid.isEmpty() && !tok.isEmpty() && !base.isEmpty()) {
            try {
                JSONObject body = new JSONObject();
                body.put("sessionId", sid);
                body.put("reason", reason == null ? "device_disconnect" : reason);
                postJson(base + "/api/device/disconnect", body, tok, null);
            } catch (Throwable ignored) {
                // ignore best-effort disconnect
            }
        }
    }

    private void cancelActivePollCallLocked() {
        Call c = activePollCall;
        activePollCall = null;
        if (c != null) {
            try {
                c.cancel();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private static final class HttpPostResult {
        final int code;
        final JSONObject json;

        HttpPostResult(int code, JSONObject json) {
            this.code = code;
            this.json = json;
        }
    }

    private HttpPostResult postJson(String url, JSONObject body,
                                    @Nullable String bearerToken,
                                    @Nullable String secretHeader) throws IOException {
        Request.Builder rb = new Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .post(RequestBody.create(body.toString(), JSON_MEDIA));
        if (bearerToken != null && !bearerToken.isEmpty()) {
            rb.header("Authorization", "Bearer " + bearerToken);
        }
        if (secretHeader != null && !secretHeader.isEmpty()) {
            rb.header("X-Relay-Secret", secretHeader);
        }
        try (Response resp = httpPollClient.newCall(rb.build()).execute()) {
            int code = resp.code();
            ResponseBody bodyObj = resp.body();
            String raw = bodyObj == null ? "" : bodyObj.string();
            JSONObject parsed = null;
            if (!raw.trim().isEmpty()) {
                try {
                    parsed = new JSONObject(raw);
                } catch (Exception ignored) {
                    // ignore non-json
                }
            }
            return new HttpPostResult(code, parsed);
        }
    }

    // ==================== 协议帧统一分发（WSS / HTTPS 共用） ====================

    private void handleIncomingFrame(String text) {
        try {
            JSONObject frame = new JSONObject(text);
            String type = frame.optString("type", "");
            switch (type) {
                case "waiting_pair": {
                    String sid = frame.optString("sessionId", "");
                    long expiresAt = frame.optLong("expiresAt", 0L);
                    updateStatus(Status.CONNECTED_WAITING, "转发已在线，等待一次性配对");
                    listener.onWaitingPairConfirmed(sid, expiresAt);
                    break;
                }
                case "ttl_extended": {
                    long expiresAt = frame.optLong("expiresAt", 0L);
                    listener.onTtlExtended(expiresAt);
                    break;
                }
                case "peer_paired": {
                    String sid = frame.optString("sessionId", "");
                    String clientName = frame.optString("clientName", "Relay-MCP");
                    String peerAddr = frame.optString("peerAddr", "");
                    long expiresAt = frame.optLong("expiresAt", 0L);
                    String prefix = useHttpPolling ? "HTTPS 公网转发已配对：" : "公网转发已配对：";
                    updateStatus(Status.CONNECTED_PAIRED, prefix + clientName);
                    listener.onPeerPaired(sid, clientName, peerAddr, expiresAt);
                    break;
                }
                case "peer_disconnected": {
                    String reason = frame.optString("reason", "peer_disconnected");
                    auditLog.info("relay", "电脑端已断开连接：" + reason);
                    listener.onPeerDisconnected(reason);
                    break;
                }
                case "session_expired": {
                    auditLog.info("relay", "转发服务器通知会话已过期");
                    listener.onSessionExpired();
                    break;
                }
                case "pair_locked": {
                    String reason = frame.optString("reason", "pair_locked");
                    auditLog.warn("relay", "转发服务器触发配对熔断锁定：" + reason);
                    listener.onPairLocked(reason);
                    break;
                }
                case "rpc_request": {
                    final String reqId = frame.optString("reqId", "");
                    final String method = frame.optString("method", "");
                    final JSONObject params = frame.optJSONObject("params");
                    if (reqId.isEmpty() || method.isEmpty()) {
                        return;
                    }
                    rpcPool.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                JSONObject result = listener.executeRpc(
                                        method, params == null ? new JSONObject() : params);
                                sendRpcResponse(reqId, true, result, null);
                            } catch (Throwable t) {
                                String err = t.getMessage() == null
                                        ? t.getClass().getSimpleName() : t.getMessage();
                                sendRpcResponse(reqId, false, null, err);
                            }
                        }
                    });
                    break;
                }
                case "error": {
                    String errMsg = frame.optString("error", frame.optString("message", text));
                    auditLog.error("relay", "转发服务器错误：" + errMsg);
                    updateStatus(Status.ERROR, "转发错误：" + errMsg);
                    break;
                }
                default:
                    break;
            }
        } catch (Exception e) {
            auditLog.error("relay", "解析转发消息失败：" + e.getMessage());
        }
    }

    private void onSocketLost(WebSocket ws, String reason, int httpCode) {
        boolean notifyPairedLost = false;
        boolean triggerHttpFallback = false;
        synchronized (this) {
            if (ws != activeSocket) {
                return;
            }
            activeSocket = null;
            if (closed.get() || !autoReconnect) {
                return;
            }
            if (status == Status.CONNECTED_PAIRED) {
                autoReconnect = false;
                notifyPairedLost = true;
            } else if (!useHttpPolling
                    && status != Status.CONNECTED_WAITING
                    && shouldFallbackToHttpPolling(httpCode)
                    && !httpBaseUrl.isEmpty()) {
                // CDN / 纯 HTTPS 反代剥离 Upgrade 导致 WSS 握手 404/400/426 等：立即无缝切纯 HTTPS 长轮询
                useHttpPolling = true;
                currentBackoffMs = INITIAL_BACKOFF_MS;
                triggerHttpFallback = true;
            } else {
                scheduleReconnectLocked(reason);
            }
        }
        if (triggerHttpFallback) {
            auditLog.info("relay", "WSS 握手返回 HTTP " + httpCode
                    + "（CDN/反代未开启 WebSocket），自动切换为纯 HTTPS 长轮询通道");
            synchronized (this) {
                startHttpPollingLocked();
            }
            return;
        }
        if (notifyPairedLost) {
            auditLog.warn("relay", "转发连接在已配对态中断，会话已结束：" + reason);
            updateStatus(Status.DISABLED, "转发连接中断，已自动断开");
            try {
                listener.onPeerDisconnected("relay_connection_lost: " + reason);
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private void scheduleReconnectLocked(String reason) {
        long delayMs = currentBackoffMs;
        currentBackoffMs = Math.min(MAX_BACKOFF_MS, currentBackoffMs * 2L);
        auditLog.warn("relay", reason + "，" + (delayMs / 1000L) + "s 后自动重连");
        updateStatus(Status.RECONNECTING, reason + "（" + (delayMs / 1000L) + "s 后重连）");
        cancelReconnectLocked();
        reconnectFuture = scheduler.schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (RelayWsClient.this) {
                    if (closed.get() || !autoReconnect) {
                        return;
                    }
                    if (useHttpPolling) {
                        startHttpPollingLocked();
                    } else if (activeSocket == null) {
                        openSocketLocked();
                    }
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void cancelReconnectLocked() {
        if (reconnectFuture != null) {
            reconnectFuture.cancel(false);
            reconnectFuture = null;
        }
    }

    private void closeSocketLocked(int code, String reason) {
        if (activeSocket != null) {
            try {
                activeSocket.close(code, reason);
            } catch (Throwable ignored) {
                // ignore
            }
            activeSocket = null;
        }
    }

    private void updateStatus(Status newStatus, String detail) {
        this.status = newStatus;
        this.statusDetail = detail == null ? "" : detail;
        try {
            listener.onRelayStatusChanged(this.status, this.statusDetail);
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
