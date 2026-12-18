package com.uestcit.download.remote;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * 公网自定义转发服务器 WebSocket 客户端（OkHttp 4.12.0）：
 * - 自动将用户填写的 https://host/prefix → wss://host/prefix/ws/device（http → ws，保留 /ws/device）
 * - 支持可选 X-Relay-Secret 接入密钥头、20s ping 心跳、指数退避自动重连
 * - 完整实现 Relay 协议帧：
 *   register_pair / refresh_pair / extend_ttl / waiting_pair / ttl_extended /
 *   peer_paired / peer_disconnected / session_expired / pair_locked /
 *   rpc_request / rpc_response / device_disconnect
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

    private static final long PING_INTERVAL_SEC = 20L;
    private static final long INITIAL_BACKOFF_MS = 2_000L;
    private static final long MAX_BACKOFF_MS = 30_000L;

    private final RemoteAuditLog auditLog;
    private final Listener listener;
    private final OkHttpClient okHttpClient;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService rpcPool = Executors.newCachedThreadPool();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile String wsUrl = "";
    private volatile String relaySecret = "";
    private volatile WebSocket activeSocket;
    private volatile Status status = Status.DISABLED;
    private volatile String statusDetail = "未配置公网转发";
    private ScheduledFuture<?> reconnectFuture;
    private long currentBackoffMs = INITIAL_BACKOFF_MS;
    private boolean autoReconnect = false;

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

        String normalized = RemoteMcpConfig.normalizeRelayWsUrl(rawUrl);
        this.wsUrl = normalized;
        this.relaySecret = secret == null ? "" : secret.trim();

        if (normalized.isEmpty()) {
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
        currentBackoffMs = INITIAL_BACKOFF_MS;
        openSocketLocked();
    }

    public synchronized void disconnect(String reason) {
        autoReconnect = false;
        cancelReconnectLocked();
        if (activeSocket != null) {
            sendDeviceDisconnect(reason);
        }
        closeSocketLocked(1000, reason == null ? "disconnect" : reason);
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
        }
        scheduler.shutdownNow();
        rpcPool.shutdownNow();
        try {
            okHttpClient.dispatcher().executorService().shutdown();
            okHttpClient.connectionPool().evictAll();
        } catch (Throwable ignored) {
            // ignore
        }
    }

    public void sendRefreshPair(String newRawPairCode, int ttlSec) {
        if (newRawPairCode == null || newRawPairCode.isEmpty()) {
            return;
        }
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "refresh_pair");
            msg.put("pairCode", newRawPairCode);
            msg.put("ttlSec", Math.max(60, Math.min(7200, ttlSec)));
            sendJson(msg);
        } catch (Exception ignored) {
            // ignore
        }
    }

    public void sendExtendTtl(int ttlSec) {
        try {
            JSONObject msg = new JSONObject();
            msg.put("type", "extend_ttl");
            msg.put("ttlSec", Math.max(60, Math.min(7200, ttlSec)));
            sendJson(msg);
        } catch (Exception ignored) {
            // ignore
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
                onSocketLost(webSocket, "连接关闭(" + code + (reason.isEmpty() ? "" : ": " + reason) + ")");
            }

            @Override
            public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t, @Nullable Response response) {
                String extra = response != null ? (" HTTP " + response.code()) : "";
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                onSocketLost(webSocket, "连接失败" + extra + "：" + msg);
            }
        });
        activeSocket = created;
    }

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
                    updateStatus(Status.CONNECTED_PAIRED, "公网转发已配对：" + clientName);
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

    private void onSocketLost(WebSocket ws, String reason) {
        boolean notifyPairedLost = false;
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
            } else {
                long delayMs = currentBackoffMs;
                currentBackoffMs = Math.min(MAX_BACKOFF_MS, currentBackoffMs * 2L);
                auditLog.warn("relay", reason + "，" + (delayMs / 1000L) + "s 后自动重连");
                updateStatus(Status.RECONNECTING, reason + "（" + (delayMs / 1000L) + "s 后重连）");
                cancelReconnectLocked();
                reconnectFuture = scheduler.schedule(new Runnable() {
                    @Override
                    public void run() {
                        synchronized (RelayWsClient.this) {
                            if (!closed.get() && autoReconnect && activeSocket == null) {
                                openSocketLocked();
                            }
                        }
                    }
                }, delayMs, TimeUnit.MILLISECONDS);
            }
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
}
