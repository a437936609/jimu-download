package com.uestcit.download.remote;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.net.wifi.WifiConfiguration;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.uestcit.download.QrBitmapEncoder;
import com.uestcit.download.R;
import com.uestcit.download.SoftApController;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 手机扫码填写自定义转发配置弹窗：
 * - 启动临时一次性 Token 保护的 {@link RelayConfigWebServer}
 * - 车机已连 Wi-Fi/局域网时直接出码；若仅 4G 或不同网段，支持一键开启原车 SoftAp 热点出码
 * - 收到手机提交后自动回调宿主并关闭；退出/销毁时强制停服，且仅关闭由本弹窗开启的热点（绝不改写热点配置）
 */
final class RelayQrConfigDialog {

    private static final String ACTION_WIFI_AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    private static final int WIFI_AP_STATE_ENABLED = 13;
    private static final long IP_POLL_MS = 1500L;

    interface Callback {
        void onConfigReceived(String relayUrl, String relaySecret);
    }

    private final Activity activity;
    private final String initialUrl;
    private final String initialSecret;
    private final Callback callback;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cleanedUp = new AtomicBoolean(false);
    private final SoftApController softAp;

    private AlertDialog dialog;
    private RelayConfigWebServer server;
    private ImageView ivQr;
    private TextView tvQrEmpty;
    private TextView tvUrl;
    private TextView tvStatus;
    private TextView tvHotspotInfo;
    private Button btnHotspot;

    private boolean apReceiverRegistered = false;
    private volatile boolean weEnabledAp = false;
    private WifiConfiguration displayApConfig;
    private String lastQrUrl = "";
    private Bitmap lastQrBitmap;
    private int stablePollHits = 0;

    private final BroadcastReceiver apStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            int state = intent.getIntExtra("wifi_state", 0);
            if (state == WIFI_AP_STATE_ENABLED) {
                stablePollHits = 0;
                refreshQrUi();
            }
        }
    };

    RelayQrConfigDialog(Activity activity, String initialUrl, String initialSecret,
                        Callback callback) {
        this.activity = activity;
        this.initialUrl = initialUrl == null ? "" : initialUrl.trim();
        this.initialSecret = initialSecret == null ? "" : initialSecret.trim();
        this.callback = callback;
        this.softAp = new SoftApController(activity);
    }

    void show() {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        View content = LayoutInflater.from(activity)
                .inflate(R.layout.dialog_relay_qr_config, null, false);

        ivQr = content.findViewById(R.id.iv_cfg_qr);
        tvQrEmpty = content.findViewById(R.id.tv_cfg_qr_empty);
        tvUrl = content.findViewById(R.id.tv_cfg_url);
        tvStatus = content.findViewById(R.id.tv_cfg_status);
        tvHotspotInfo = content.findViewById(R.id.tv_cfg_hotspot_info);
        btnHotspot = content.findViewById(R.id.btn_cfg_hotspot);
        Button btnClose = content.findViewById(R.id.btn_cfg_close);

        displayApConfig = softAp.getApConfiguration();
        updateHotspotUi();

        btnHotspot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                enableHotspot();
            }
        });
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismissSafely();
            }
        });

        dialog = new AlertDialog.Builder(activity)
                .setView(content)
                .setCancelable(true)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                cleanup();
            }
        });
        dialog.show();

        // 横屏座舱下给予充足宽度，确保左右分栏舒适显示
        Window win = dialog.getWindow();
        if (win != null) {
            int maxWidth = (int) (activity.getResources().getDisplayMetrics().widthPixels * 0.72f);
            win.setLayout(maxWidth, WindowManager.LayoutParams.WRAP_CONTENT);
        }

        try {
            activity.registerReceiver(apStateReceiver, new IntentFilter(ACTION_WIFI_AP_STATE));
            apReceiverRegistered = true;
        } catch (Throwable ignored) {
            // ignore
        }

        startTempServer();
    }

    void dismissSafely() {
        if (dialog != null && dialog.isShowing()) {
            try {
                dialog.dismiss();
            } catch (Throwable ignored) {
                cleanup();
            }
        } else {
            cleanup();
        }
    }

    private void startTempServer() {
        server = new RelayConfigWebServer(initialUrl, initialSecret,
                new RelayConfigWebServer.Listener() {
                    @Override
                    public void onConfigSubmitted(final String relayUrl, final String relaySecret) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (cleanedUp.get() || activity.isFinishing()) {
                                    return;
                                }
                                if (callback != null) {
                                    callback.onConfigReceived(relayUrl, relaySecret);
                                }
                                dismissSafely();
                            }
                        });
                    }
                });
        final RelayConfigWebServer s = server;
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    s.start();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!cleanedUp.get()) {
                                refreshQrUi();
                            }
                        }
                    });
                } catch (final Exception e) {
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!cleanedUp.get()) {
                                tvStatus.setText("启动临时配置服务失败：" + e.getMessage());
                            }
                        }
                    });
                }
            }
        });
    }

    private void enableHotspot() {
        if (softAp.isApEnabled()) {
            displayApConfig = softAp.getApConfiguration();
            updateHotspotUi();
            stablePollHits = 0;
            refreshQrUi();
            return;
        }
        btnHotspot.setEnabled(false);
        tvStatus.setText("正在开启车机热点…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final boolean ok = softAp.setApEnabled(true);
                if (ok) {
                    weEnabledAp = true;
                }
                displayApConfig = softAp.getApConfiguration();
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (cleanedUp.get()) {
                            return;
                        }
                        btnHotspot.setEnabled(true);
                        updateHotspotUi();
                        if (ok) {
                            tvStatus.setText("热点已开启，正在等待局域网地址就绪…");
                            stablePollHits = 0;
                            mainHandler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    if (!cleanedUp.get()) {
                                        refreshQrUi();
                                    }
                                }
                            }, 1200L);
                        } else {
                            tvStatus.setText("自动开热点失败，请手动打开车机热点或连同一 Wi-Fi");
                            refreshQrUi();
                        }
                    }
                });
            }
        });
    }

    private void updateHotspotUi() {
        boolean apOn = softAp.isApEnabled();
        if (apOn) {
            String ssid = SoftApController.displaySsid(displayApConfig);
            String pass = SoftApController.displayPassword(displayApConfig);
            if (pass.isEmpty()) {
                pass = "（请看系统热点设置）";
            }
            tvHotspotInfo.setVisibility(View.VISIBLE);
            tvHotspotInfo.setText("车机热点：" + ssid + "   密码：" + pass);
            btnHotspot.setText(R.string.remote_qr_cfg_btn_hotspot_on);
        } else {
            tvHotspotInfo.setVisibility(View.GONE);
            btnHotspot.setText(R.string.remote_qr_cfg_btn_hotspot);
        }
    }

    private void refreshQrUi() {
        if (cleanedUp.get() || activity.isFinishing() || server == null || !server.isRunning()) {
            return;
        }
        boolean apOn = softAp.isApEnabled();
        if (apOn) {
            displayApConfig = softAp.getApConfiguration();
        }
        updateHotspotUi();

        String ip = pickBestConfigIp(apOn);
        if (ip == null || ip.isEmpty()) {
            stablePollHits = 0;
            ivQr.setImageDrawable(null);
            tvQrEmpty.setVisibility(View.VISIBLE);
            tvUrl.setText("");
            tvStatus.setText(apOn
                    ? "等待热点网关 IP 就绪…"
                    : "当前车机无局域网 IP（可能正在使用 4G），请点击「开启车机热点」");
            schedulePoll(IP_POLL_MS);
            return;
        }

        tvQrEmpty.setVisibility(View.GONE);
        String url = server.buildUrl(ip);
        tvUrl.setText("http://" + ip + ":" + server.getBoundPort() + "/config");

        if (!url.equals(lastQrUrl)) {
            stablePollHits = 0;
            lastQrUrl = url;
            try {
                Bitmap bmp = QrBitmapEncoder.encode(url, 420);
                Bitmap prev = lastQrBitmap;
                lastQrBitmap = bmp;
                ivQr.setImageBitmap(bmp);
                if (prev != null && !prev.isRecycled()) {
                    prev.recycle();
                }
                if (apOn) {
                    String ssid = SoftApController.displaySsid(displayApConfig);
                    tvStatus.setText("手机连接热点「" + ssid + "」后扫码填写配置");
                } else {
                    tvStatus.setText("手机连接同一 Wi-Fi 后扫码填写（不在同网可点下方开热点）");
                }
            } catch (Exception e) {
                tvStatus.setText("生成二维码失败：" + e.getMessage());
            }
        } else {
            stablePollHits++;
        }

        if (stablePollHits < 3) {
            schedulePoll(IP_POLL_MS * 2);
        }
    }

    private void schedulePoll(long delayMs) {
        mainHandler.removeCallbacksAndMessages(null);
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                refreshQrUi();
            }
        }, delayMs);
    }

    private void cleanup() {
        if (!cleanedUp.compareAndSet(false, true)) {
            return;
        }
        mainHandler.removeCallbacksAndMessages(null);
        if (apReceiverRegistered) {
            try {
                activity.unregisterReceiver(apStateReceiver);
            } catch (Throwable ignored) {
                // ignore
            }
            apReceiverRegistered = false;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
        if (weEnabledAp) {
            weEnabledAp = false;
            try {
                softAp.setApEnabled(false);
            } catch (Throwable ignored) {
                // ignore
            }
        }
        if (lastQrBitmap != null && !lastQrBitmap.isRecycled()) {
            lastQrBitmap.recycle();
            lastQrBitmap = null;
        }
        io.shutdownNow();
    }

    /**
     * 选取最适合手机局域网扫码访问的车机 IPv4：
     * - 排除 loopback / link-local / 蜂窝 rmnet/ccmni/v4-/dummy 网卡
     * - 热点开启时优先 SoftAp 接口与典型热点网段；否则优先 wlan / eth 局域网 IP
     */
    private static String pickBestConfigIp(boolean preferSoftAp) {
        String bestIp = null;
        int bestScore = Integer.MIN_VALUE;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return null;
            }
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName() == null ? "" : nif.getName().toLowerCase(Locale.US);
                if (name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("v4-") || name.contains("dummy")
                        || name.startsWith("tun") || name.startsWith("ppp")) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (ip == null || ip.startsWith("127.") || ip.startsWith("169.254.")) {
                        continue;
                    }
                    int score = scoreCandidate(name, ip, preferSoftAp);
                    if (score > bestScore) {
                        bestScore = score;
                        bestIp = ip;
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return bestScore > 0 ? bestIp : null;
    }

    private static int scoreCandidate(String ifaceLower, String ip, boolean preferSoftAp) {
        int score = 0;
        boolean isApIface = ifaceLower.equals("ap0")
                || ifaceLower.startsWith("softap")
                || ifaceLower.startsWith("swlan")
                || ifaceLower.equals("wlan1")
                || ifaceLower.contains("ap0");
        boolean isApSubnet = ip.startsWith("192.168.43.")
                || ip.startsWith("192.168.42.")
                || ip.startsWith("192.168.137.");
        boolean isPrivate = ip.startsWith("192.168.")
                || ip.startsWith("10.")
                || ip.matches("^172\\.(1[6-9]|2\\d|3[0-1])\\..*");

        if (!isPrivate) {
            return -100;
        }
        if (preferSoftAp) {
            if (isApIface) {
                score += 120;
            } else if (ifaceLower.startsWith("wlan")) {
                score += 40;
            } else if (ifaceLower.startsWith("eth")) {
                score += 10;
            }
            if (isApSubnet) {
                score += 80;
            } else if (ip.startsWith("192.168.")) {
                score += 30;
            } else {
                score += 10;
            }
            return score;
        }

        // 普通局域网优先 wlan > ap > eth
        if (ifaceLower.startsWith("wlan")) {
            score += 100;
        } else if (isApIface) {
            score += 80;
        } else if (ifaceLower.startsWith("eth")) {
            score += 60;
        } else {
            score += 20;
        }
        if (ip.startsWith("192.168.")) {
            score += 30;
        } else {
            score += 15;
        }
        return score;
    }
}
