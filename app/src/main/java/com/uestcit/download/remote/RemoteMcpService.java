package com.uestcit.download.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.uestcit.download.R;
import com.uestcit.download.remote.adb.AdbKeyManager;
import com.uestcit.download.remote.adb.DualCommandExecutor;
import com.uestcit.download.remote.adb.WirelessAdbHelper;

import org.json.JSONObject;
import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 远程 MCP 核心前台服务（仅手动启动，绝无开机自启）：
 * - 统一编排一次性配对状态机、局域网 HTTP 服务、自定义公网转发 WSS 客户端、
 *   全屏红框警戒控制器、双引擎 Shell/ADB 与动态探测 RPC 路由器
 * - 实时同步 {@link RemoteMcpStatus} 并发送本包广播 {@link RemoteMcpStatus#ACTION_STATE_CHANGED}
 */
public final class RemoteMcpService extends Service {

    public static final String ACTION_START = "com.uestcit.download.remote.action.START";
    public static final String ACTION_STOP = "com.uestcit.download.remote.action.STOP";
    public static final String ACTION_REFRESH_CODE = "com.uestcit.download.remote.action.REFRESH_CODE";
    public static final String ACTION_EXTEND_TTL = "com.uestcit.download.remote.action.EXTEND_TTL";
    public static final String ACTION_RECONNECT_RELAY = "com.uestcit.download.remote.action.RECONNECT_RELAY";

    public static final String EXTRA_MINUTES = "minutes";

    private static final String CHANNEL_ID = "remote_mcp_fg";
    private static final int NOTIFICATION_ID = 18753;

    private static final RemoteAuditLog SHARED_AUDIT_LOG = new RemoteAuditLog();
    private static volatile RemoteMcpService activeInstance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();

    private RemoteMcpConfig config;
    private PairingSessionManager sessionManager;
    private WirelessAdbHelper wirelessAdb;
    private AdbKeyManager adbKeyManager;
    private DualCommandExecutor dualExecutor;
    private CapabilityConsentController capabilityConsent;
    private RemoteRpcDispatcher dispatcher;
    private RedBorderOverlayController redBorderController;
    private LocalMcpHttpServer lanHttpServer;
    private RelayWsClient relayWsClient;

    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private boolean networkCallbackRegistered = false;
    private volatile boolean stopping = false;

    private final Runnable expiryWatchdog = new Runnable() {
        @Override
        public void run() {
            if (stopping) {
                return;
            }
            if (sessionManager != null && sessionManager.expireIfNeeded()) {
                SHARED_AUDIT_LOG.info("service", "远程 MCP 会话到期，自动断开并关闭");
                stopSessionAndSelf("session_expired");
                return;
            }
            mainHandler.postDelayed(this, 1000L);
        }
    };

    public static RemoteAuditLog getSharedAuditLog() {
        return SHARED_AUDIT_LOG;
    }

    /** 供 Remote MCP 页展示「待授权」状态；服务未运行时返回 null。 */
    public static CapabilityConsentController getCapabilityConsent() {
        RemoteMcpService inst = activeInstance;
        return inst == null ? null : inst.capabilityConsent;
    }

    @Nullable
    public static RemoteMcpService getActiveInstance() {
        return activeInstance;
    }

    public static void requestStart(Context context) {
        Intent intent = new Intent(context.getApplicationContext(), RemoteMcpService.class);
        intent.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            context.getApplicationContext().startForegroundService(intent);
        } else {
            context.getApplicationContext().startService(intent);
        }
    }

    public static void requestStop(Context context) {
        RemoteMcpService inst = activeInstance;
        if (inst != null) {
            inst.stopSessionAndSelf("user_stop");
            return;
        }
        Intent intent = new Intent(context.getApplicationContext(), RemoteMcpService.class);
        intent.setAction(ACTION_STOP);
        try {
            context.getApplicationContext().startService(intent);
        } catch (Throwable ignored) {
            // 服务未运行
        }
    }

    public static void requestRefreshCode(Context context) {
        Intent intent = new Intent(context.getApplicationContext(), RemoteMcpService.class);
        intent.setAction(ACTION_REFRESH_CODE);
        context.getApplicationContext().startService(intent);
    }

    public static void requestExtendTtl(Context context, int minutes) {
        Intent intent = new Intent(context.getApplicationContext(), RemoteMcpService.class);
        intent.setAction(ACTION_EXTEND_TTL);
        intent.putExtra(EXTRA_MINUTES, minutes);
        context.getApplicationContext().startService(intent);
    }

    public static void requestReconnectRelay(Context context) {
        RemoteMcpService inst = activeInstance;
        if (inst != null) {
            inst.reconnectRelayWithCurrentConfig();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            HiddenApiBypass.addHiddenApiExemptions("");
        } catch (Throwable ignored) {
            // 仅在 Android P+ 生效，忽略兼容环境异常
        }

        activeInstance = this;
        createNotificationChannel();

        config = new RemoteMcpConfig(this);
        sessionManager = new PairingSessionManager();
        wirelessAdb = new WirelessAdbHelper(this);
        adbKeyManager = new AdbKeyManager(this);
        dualExecutor = new DualCommandExecutor(this, wirelessAdb, adbKeyManager);
        capabilityConsent = new CapabilityConsentController(this, SHARED_AUDIT_LOG);
        dualExecutor.setCapabilityConsent(capabilityConsent, new DualCommandExecutor.PeerNameProvider() {
            @Override
            public String getPeerName() {
                return sessionManager == null ? "" : sessionManager.snapshot().peerName;
            }
        });
        dispatcher = new RemoteRpcDispatcher(
                this, config, sessionManager, SHARED_AUDIT_LOG, wirelessAdb, adbKeyManager,
                dualExecutor, capabilityConsent);

        redBorderController = new RedBorderOverlayController(this, SHARED_AUDIT_LOG,
                new RedBorderOverlayController.Callback() {
                    @Override
                    public void onDisconnectClicked() {
                        SHARED_AUDIT_LOG.warn("overlay", "用户点击顶部红框「立即断开」");
                        stopSessionAndSelf("overlay_disconnect");
                    }
                });

        sessionManager.setLockoutListener(new PairingSessionManager.LockoutListener() {
            @Override
            public void onLockoutAndRefreshed(String newRawCode, String newDisplayCode, long expiresAtMs) {
                SHARED_AUDIT_LOG.warn("pair", "配对码连续失败 5 次触发熔断，已自动刷新配对码");
                if (relayWsClient != null) {
                    relayWsClient.sendRefreshPair(newRawCode, sessionManager.getRemainingSeconds());
                }
                publishStatusAndNotification();
            }
        });

        relayWsClient = new RelayWsClient(SHARED_AUDIT_LOG, createRelayListener());
        registerNetworkCallback();
    }

    @Override
    public int onStartCommand(@Nullable Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            SHARED_AUDIT_LOG.info("service", "收到停止指令，断开远程 MCP 会话");
            stopSessionAndSelf("action_stop");
            return START_NOT_STICKY;
        }

        // 确保前台服务承诺第一时间满足（Android 8+ 5s 限制）
        startForeground(NOTIFICATION_ID, buildNotification());

        if (ACTION_REFRESH_CODE.equals(action)) {
            handleRefreshCode();
        } else if (ACTION_EXTEND_TTL.equals(action)) {
            int minutes = intent != null
                    ? intent.getIntExtra(EXTRA_MINUTES, config.getTtlMinutes())
                    : config.getTtlMinutes();
            handleExtendTtl(minutes);
        } else if (ACTION_RECONNECT_RELAY.equals(action)) {
            reconnectRelayWithCurrentConfig();
        } else {
            handleStart();
        }
        return START_NOT_STICKY;
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopping = true;
        mainHandler.removeCallbacks(expiryWatchdog);
        unregisterNetworkCallback();
        if (redBorderController != null) {
            redBorderController.hide();
        }
        if (dispatcher != null) {
            dispatcher.clearSessionState();
        }
        if (lanHttpServer != null) {
            lanHttpServer.stop();
            lanHttpServer = null;
        }
        if (relayWsClient != null) {
            relayWsClient.shutdown();
            relayWsClient = null;
        }
        if (sessionManager != null) {
            sessionManager.clear();
        }
        bgExecutor.shutdownNow();
        RemoteMcpStatus.reset();
        sendStateChangedBroadcast();
        if (activeInstance == this) {
            activeInstance = null;
        }
        super.onDestroy();
    }

    // ==================== 供 Activity 查询的实时只读接口 ====================

    public PairingSessionManager.Snapshot getSessionSnapshot() {
        return sessionManager.snapshot();
    }

    public int getLanBoundPort() {
        return lanHttpServer != null && lanHttpServer.isRunning()
                ? lanHttpServer.getBoundPort() : -1;
    }

    public RelayWsClient.Status getRelayStatus() {
        return relayWsClient != null ? relayWsClient.getStatus() : RelayWsClient.Status.DISABLED;
    }

    public String getRelayStatusDetail() {
        return relayWsClient != null ? relayWsClient.getStatusDetail() : "";
    }

    // ==================== 核心生命周期操作 ====================

    private void handleStart() {
        if (sessionManager.getState() != PairingSessionManager.State.STOPPED) {
            publishStatusAndNotification();
            return;
        }
        stopping = false;
        String displayCode = sessionManager.startWaiting(config.getTtlMs());
        SHARED_AUDIT_LOG.info("service", "远程 MCP 已开启，生成一次性配对码（有效期 "
                + config.getTtlMinutes() + " 分钟）");

        startLanServerIfNeeded();
        reconnectRelayWithCurrentConfig();

        mainHandler.removeCallbacks(expiryWatchdog);
        mainHandler.postDelayed(expiryWatchdog, 1000L);
        publishStatusAndNotification();
    }

    private void handleRefreshCode() {
        PairingSessionManager.State st = sessionManager.getState();
        if (st == PairingSessionManager.State.PAIRED) {
            SHARED_AUDIT_LOG.warn("pair", "已配对状态不可直接刷新配对码，请先断开");
            return;
        }
        sessionManager.refreshPairCode(config.getTtlMs());
        SHARED_AUDIT_LOG.info("pair", "已手动刷新一次性配对码（旧码已立即作废）");
        if (relayWsClient != null && !config.getRelayUrl().isEmpty()) {
            String raw = sessionManager.getCurrentPairCodeRaw();
            if (relayWsClient.getStatus() == RelayWsClient.Status.CONNECTED_WAITING) {
                relayWsClient.sendRefreshPair(raw, sessionManager.getRemainingSeconds());
            } else {
                relayWsClient.reconnectNow();
            }
        }
        publishStatusAndNotification();
    }

    private void handleExtendTtl(int minutes) {
        if (sessionManager.getState() == PairingSessionManager.State.STOPPED) {
            return;
        }
        long newExpires = sessionManager.extendTtl(minutes);
        SHARED_AUDIT_LOG.info("service", "会话已续期 +" + minutes + " 分钟");
        if (redBorderController.isShowing()) {
            redBorderController.updateExpiresAt(newExpires);
        }
        if (relayWsClient != null && !config.getRelayUrl().isEmpty()) {
            relayWsClient.sendExtendTtl(Math.max(1, minutes) * 60);
        }
        publishStatusAndNotification();
    }

    private void reconnectRelayWithCurrentConfig() {
        if (stopping || relayWsClient == null) {
            return;
        }
        if (sessionManager.getState() == PairingSessionManager.State.PAIRED) {
            return;
        }
        final String modeLabel = config.getRelayModeLabel();
        final String url = config.getRelayUrl();
        final String secret = config.getRelaySecret();
        if (url.isEmpty()) {
            SHARED_AUDIT_LOG.info("relay", "转发模式=" + modeLabel + "，不建立公网转发连接");
        } else {
            SHARED_AUDIT_LOG.info("relay", "转发模式=" + modeLabel + "，目标="
                    + RemoteMcpConfig.normalizeRelayHttpBase(url));
        }
        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                if (!stopping && relayWsClient != null) {
                    relayWsClient.connect(url, secret);
                }
            }
        });
    }

    private void startLanServerIfNeeded() {
        if (lanHttpServer != null && lanHttpServer.isRunning()) {
            return;
        }
        final int port = config.getLanPort();
        lanHttpServer = new LocalMcpHttpServer(port, SHARED_AUDIT_LOG, createLanCallbacks());
        try {
            lanHttpServer.start();
        } catch (Exception e) {
            SHARED_AUDIT_LOG.error("lan-http", "启动局域网端口 " + port + " 失败：" + e.getMessage());
        }
    }

    private void onEnteredPairedState(String transport, String peerName, String peerAddr, long expiresAtMs) {
        SHARED_AUDIT_LOG.info("pair", "已配对连接 [" + transport + "] 客户端=" + peerName
                + (peerAddr == null || peerAddr.isEmpty() ? "" : (" (" + peerAddr + ")")));
        // 立即亮起全屏红框警戒 + 顶部断开胶囊！
        redBorderController.show(peerName, expiresAtMs);
        publishStatusAndNotification();
    }

    private void stopSessionAndSelf(final String reason) {
        if (stopping) {
            return;
        }
        stopping = true;
        mainHandler.removeCallbacks(expiryWatchdog);
        // 立刻在主线程撤除红框（<100ms 响应）
        if (redBorderController != null) {
            redBorderController.hide();
        }
        if (dispatcher != null) {
            dispatcher.clearSessionState();
        }
        if (sessionManager != null) {
            sessionManager.clear();
        }
        RemoteMcpStatus.reset();
        sendStateChangedBroadcast();

        bgExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    if (relayWsClient != null) {
                        relayWsClient.disconnect(reason);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
                try {
                    if (lanHttpServer != null) {
                        lanHttpServer.stop();
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            stopForeground(true);
                        } catch (Throwable ignored) {
                            // ignore
                        }
                        stopSelf();
                    }
                });
            }
        });
    }

    private LocalMcpHttpServer.Callbacks createLanCallbacks() {
        return new LocalMcpHttpServer.Callbacks() {
            @Override
            public JSONObject getDeviceMeta() {
                return dispatcher.buildDeviceMeta();
            }

            @Override
            public PairingSessionManager.ClaimResult onLanPairClaim(
                    String pairCode, String clientName, String peerAddr) {
                PairingSessionManager.ClaimResult res =
                        sessionManager.claim(pairCode, clientName, peerAddr);
                if (res.ok) {
                    // 局域网配对成功：立刻注销 Relay 上等待中的同一配对码，严防二次认领
                    if (relayWsClient != null) {
                        relayWsClient.disconnect("paired_via_lan");
                    }
                    onEnteredPairedState("lan", clientName, peerAddr, res.expiresAtMs);
                } else {
                    SHARED_AUDIT_LOG.warn("lan-pair", "认领失败 (" + res.errorCode + ") 来自 "
                            + peerAddr + "：" + res.errorMessage);
                    publishStatusAndNotification();
                }
                return res;
            }

            @Override
            public boolean validateLanToken(String token) {
                return sessionManager.validateToken(null, token);
            }

            @Override
            public JSONObject executeRpc(String method, JSONObject params) throws Exception {
                return dispatcher.dispatch(method, params);
            }

            @Override
            public byte[] captureScreenshot(JSONObject params, String[] outMime) throws Exception {
                return dispatcher.captureScreenshotBytes(params, outMime);
            }

            @Override
            public void onLanClientDisconnect() {
                SHARED_AUDIT_LOG.info("lan-http", "电脑端请求断开局域网会话");
                stopSessionAndSelf("lan_client_disconnect");
            }

            @Override
            public String getCurrentStateName() {
                return sessionManager.snapshot().stateName();
            }

            @Override
            public long getSessionExpiresAtMs() {
                return sessionManager.getExpiresAtMs();
            }
        };
    }

    private RelayWsClient.Listener createRelayListener() {
        return new RelayWsClient.Listener() {
            @Override
            public String getCurrentPairCodeRaw() {
                return sessionManager.getCurrentPairCodeRaw();
            }

            @Override
            public int getRemainingTtlSeconds() {
                return sessionManager.getRemainingSeconds();
            }

            @Override
            public boolean isWaitingForPair() {
                return sessionManager.getState() == PairingSessionManager.State.WAITING_PAIR;
            }

            @Override
            public JSONObject getDeviceMeta() {
                return dispatcher.buildDeviceMeta();
            }

            @Override
            public void onRelayStatusChanged(RelayWsClient.Status status, String detail) {
                sendStateChangedBroadcast();
            }

            @Override
            public void onWaitingPairConfirmed(String relaySessionId, long expiresAtMs) {
                if (expiresAtMs > 0L) {
                    sessionManager.syncExpiresAt(expiresAtMs);
                }
                publishStatusAndNotification();
            }

            @Override
            public void onTtlExtended(long expiresAtMs) {
                if (expiresAtMs > 0L) {
                    sessionManager.syncExpiresAt(expiresAtMs);
                    if (redBorderController.isShowing()) {
                        redBorderController.updateExpiresAt(expiresAtMs);
                    }
                }
                publishStatusAndNotification();
            }

            @Override
            public void onPeerPaired(String relaySessionId, String clientName,
                                     String peerAddr, long expiresAtMs) {
                boolean ok = sessionManager.markRelayPaired(
                        relaySessionId, clientName, peerAddr, expiresAtMs);
                if (ok) {
                    PairingSessionManager.Snapshot snap = sessionManager.snapshot();
                    onEnteredPairedState("relay", snap.peerName, snap.peerAddr, snap.expiresAtMs);
                } else {
                    // 本地已非等待配对态（例如刚被局域网抢先配对），主动断开转发避免双连
                    SHARED_AUDIT_LOG.warn("relay", "收到 peer_paired 但本地已非等待配对态，拒绝重复配对");
                    if (relayWsClient != null) {
                        relayWsClient.disconnect("already_paired_locally");
                    }
                }
            }

            @Override
            public void onPeerDisconnected(String reason) {
                stopSessionAndSelf("relay_peer_disconnected:" + reason);
            }

            @Override
            public void onSessionExpired() {
                stopSessionAndSelf("relay_session_expired");
            }

            @Override
            public void onPairLocked(String reason) {
                if (sessionManager.getState() == PairingSessionManager.State.WAITING_PAIR) {
                    sessionManager.refreshPairCode(config.getTtlMs());
                    SHARED_AUDIT_LOG.warn("relay", "转发端配对熔断，已自动刷新配对码");
                    if (relayWsClient != null) {
                        relayWsClient.sendRefreshPair(
                                sessionManager.getCurrentPairCodeRaw(),
                                sessionManager.getRemainingSeconds());
                    }
                    publishStatusAndNotification();
                }
            }

            @Override
            public JSONObject executeRpc(String method, JSONObject params) throws Exception {
                if (sessionManager.getState() != PairingSessionManager.State.PAIRED) {
                    throw new IllegalStateException("会话未处于已配对状态");
                }
                return dispatcher.dispatch(method, params);
            }
        };
    }

    private void publishStatusAndNotification() {
        PairingSessionManager.Snapshot snap = sessionManager.snapshot();
        int statusState;
        String shortHint;
        if (snap.state == PairingSessionManager.State.PAIRED) {
            statusState = RemoteMcpStatus.STATE_PAIRED;
            shortHint = "已连接 · " + (snap.peerName.isEmpty() ? "Remote" : snap.peerName);
        } else if (snap.state == PairingSessionManager.State.WAITING_PAIR) {
            statusState = RemoteMcpStatus.STATE_WAITING_PAIR;
            shortHint = "配对码 " + snap.pairCodeDisplay;
        } else {
            statusState = RemoteMcpStatus.STATE_STOPPED;
            shortHint = "已关闭";
        }
        RemoteMcpStatus.update(statusState, shortHint, snap.pairCodeDisplay, snap.peerName, snap.expiresAtMs);
        sendStateChangedBroadcast();

        if (!stopping && snap.state != PairingSessionManager.State.STOPPED) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIFICATION_ID, buildNotification());
            }
        }
    }

    private void sendStateChangedBroadcast() {
        try {
            Intent intent = new Intent(RemoteMcpStatus.ACTION_STATE_CHANGED);
            intent.setPackage(getPackageName());
            sendBroadcast(intent);
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.remote_notif_channel_name),
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription(getString(R.string.remote_notif_channel_desc));
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        PairingSessionManager.Snapshot snap = sessionManager != null
                ? sessionManager.snapshot() : null;

        String title;
        String text;
        if (snap != null && snap.state == PairingSessionManager.State.PAIRED) {
            title = getString(R.string.remote_notif_title_paired);
            text = "客户端：" + (snap.peerName.isEmpty() ? "Remote-MCP" : snap.peerName)
                    + " · 剩余 " + snap.formatRemainingMmSs() + "（全屏红框已开启）";
        } else if (snap != null && snap.state == PairingSessionManager.State.WAITING_PAIR) {
            title = getString(R.string.remote_notif_title_waiting);
            text = "一次性配对码：" + snap.pairCodeDisplay + " · 剩余 " + snap.formatRemainingMmSs();
        } else {
            title = getString(R.string.remote_mcp_title);
            text = "正在初始化远程调试服务…";
        }

        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }

        Intent openIntent = new Intent(this, RemoteMcpActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(this, 1, openIntent, piFlags);

        Intent stopIntent = new Intent(this, RemoteMcpService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stopIntent, piFlags);

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        builder.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(contentPi)
                .addAction(new Notification.Action.Builder(
                        0,
                        getString(R.string.remote_btn_disconnect_now),
                        stopPi).build());

        if (snap != null && snap.state == PairingSessionManager.State.PAIRED) {
            builder.setColor(0xFFFF2D2D);
        }
        return builder.build();
    }

    private void registerNetworkCallback() {
        try {
            connectivityManager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (connectivityManager == null) {
                return;
            }
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    if (!stopping
                            && sessionManager != null
                            && sessionManager.getState() == PairingSessionManager.State.WAITING_PAIR
                            && relayWsClient != null
                            && !config.getRelayUrl().isEmpty()
                            && relayWsClient.getStatus() != RelayWsClient.Status.CONNECTED_WAITING) {
                        SHARED_AUDIT_LOG.info("net", "检测到网络可用，触发转发重连");
                        relayWsClient.reconnectNow();
                    }
                    sendStateChangedBroadcast();
                }
            };
            connectivityManager.registerNetworkCallback(
                    new NetworkRequest.Builder().build(), networkCallback);
            networkCallbackRegistered = true;
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private void unregisterNetworkCallback() {
        if (networkCallbackRegistered && connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (Throwable ignored) {
                // ignore
            }
        }
        networkCallbackRegistered = false;
    }
}
