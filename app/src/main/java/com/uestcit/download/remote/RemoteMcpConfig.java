package com.uestcit.download.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Locale;

/**
 * 远程 MCP 非敏感配置持久化。
 * <p>
 * 安全红线：仅保存转发 URL、可选接入密钥、LAN 端口、会话时长、三项权限开关与设备名；
 * 绝不保存任何一次性配对码或 sessionToken！
 */
public final class RemoteMcpConfig {

    public static final int DEFAULT_LAN_PORT = 18753;
    public static final int DEFAULT_TTL_MINUTES = 30;
    public static final int[] SUPPORTED_TTL_MINUTES = {15, 30, 60};

    private static final String PREFS_NAME = "remote_mcp_config";
    private static final String KEY_RELAY_URL = "relay_url";
    private static final String KEY_RELAY_SECRET = "relay_secret";
    private static final String KEY_LAN_PORT = "lan_port";
    private static final String KEY_TTL_MINUTES = "ttl_minutes";
    private static final String KEY_ALLOW_SHELL = "allow_shell";
    private static final String KEY_ALLOW_INPUT = "allow_input";
    private static final String KEY_ALLOW_WRITE = "allow_write";
    private static final String KEY_DEVICE_NAME = "device_name";
    private static final String KEY_FIRST_CONFIRM_ACCEPTED = "first_confirm_accepted";

    private final SharedPreferences prefs;

    public RemoteMcpConfig(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public String getRelayUrl() {
        return prefs.getString(KEY_RELAY_URL, "").trim();
    }

    public void setRelayUrl(String url) {
        prefs.edit().putString(KEY_RELAY_URL, url == null ? "" : url.trim()).apply();
    }

    public String getRelaySecret() {
        return prefs.getString(KEY_RELAY_SECRET, "").trim();
    }

    public void setRelaySecret(String secret) {
        prefs.edit().putString(KEY_RELAY_SECRET, secret == null ? "" : secret.trim()).apply();
    }

    public int getLanPort() {
        int port = prefs.getInt(KEY_LAN_PORT, DEFAULT_LAN_PORT);
        if (port < 1024 || port > 65535) {
            return DEFAULT_LAN_PORT;
        }
        return port;
    }

    public void setLanPort(int port) {
        int clamped = (port < 1024 || port > 65535) ? DEFAULT_LAN_PORT : port;
        prefs.edit().putInt(KEY_LAN_PORT, clamped).apply();
    }

    public int getTtlMinutes() {
        int mins = prefs.getInt(KEY_TTL_MINUTES, DEFAULT_TTL_MINUTES);
        if (mins == 15 || mins == 30 || mins == 60) {
            return mins;
        }
        return DEFAULT_TTL_MINUTES;
    }

    public void setTtlMinutes(int minutes) {
        int valid = (minutes == 15 || minutes == 30 || minutes == 60)
                ? minutes : DEFAULT_TTL_MINUTES;
        prefs.edit().putInt(KEY_TTL_MINUTES, valid).apply();
    }

    public long getTtlMs() {
        return getTtlMinutes() * 60_000L;
    }

    public int getTtlSeconds() {
        return getTtlMinutes() * 60;
    }

    public boolean isAllowShell() {
        return prefs.getBoolean(KEY_ALLOW_SHELL, true);
    }

    public void setAllowShell(boolean allow) {
        prefs.edit().putBoolean(KEY_ALLOW_SHELL, allow).apply();
    }

    public boolean isAllowInput() {
        return prefs.getBoolean(KEY_ALLOW_INPUT, true);
    }

    public void setAllowInput(boolean allow) {
        prefs.edit().putBoolean(KEY_ALLOW_INPUT, allow).apply();
    }

    public boolean isAllowWrite() {
        return prefs.getBoolean(KEY_ALLOW_WRITE, true);
    }

    public void setAllowWrite(boolean allow) {
        prefs.edit().putBoolean(KEY_ALLOW_WRITE, allow).apply();
    }

    public String getDeviceName() {
        String saved = prefs.getString(KEY_DEVICE_NAME, "").trim();
        if (!saved.isEmpty()) {
            return saved;
        }
        String mfr = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        if (mfr.isEmpty() && model.isEmpty()) {
            return "Lynkco-Car";
        }
        if (model.toLowerCase(Locale.US).startsWith(mfr.toLowerCase(Locale.US))) {
            return model;
        }
        return (mfr + " " + model).trim();
    }

    public void setDeviceName(String name) {
        prefs.edit().putString(KEY_DEVICE_NAME, name == null ? "" : name.trim()).apply();
    }

    public boolean isFirstConfirmAccepted() {
        return prefs.getBoolean(KEY_FIRST_CONFIRM_ACCEPTED, false);
    }

    public void setFirstConfirmAccepted(boolean accepted) {
        prefs.edit().putBoolean(KEY_FIRST_CONFIRM_ACCEPTED, accepted).apply();
    }

    /**
     * 将用户填写的自定义转发地址规范化为 WebSocket 接入地址：
     * - {@code https://host/prefix} → {@code wss://host/prefix/ws/device}
     * - {@code http://host:18754} → {@code ws://host:18754/ws/device}
     * - 已以 {@code /ws/device} 结尾则保留
     * - 未填协议头默认按 {@code wss://}
     */
    public static String normalizeRelayWsUrl(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String s = rawUrl.trim();
        if (s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("https://")) {
            s = "wss://" + s.substring("https://".length());
        } else if (lower.startsWith("http://")) {
            s = "ws://" + s.substring("http://".length());
        } else if (!lower.startsWith("wss://") && !lower.startsWith("ws://")) {
            s = "wss://" + s;
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (!s.toLowerCase(Locale.US).endsWith("/ws/device")) {
            s = s + "/ws/device";
        }
        return s;
    }

    /**
     * 规范化为供电脑侧 MCP 使用的 HTTP(S) 基址（自动去除 /ws/device）。
     */
    public static String normalizeRelayHttpBase(String rawUrl) {
        if (rawUrl == null) {
            return "";
        }
        String s = rawUrl.trim();
        if (s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.US);
        if (lower.startsWith("wss://")) {
            s = "https://" + s.substring("wss://".length());
        } else if (lower.startsWith("ws://")) {
            s = "http://" + s.substring("ws://".length());
        } else if (!lower.startsWith("https://") && !lower.startsWith("http://")) {
            s = "https://" + s;
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.toLowerCase(Locale.US).endsWith("/ws/device")) {
            s = s.substring(0, s.length() - "/ws/device".length());
        }
        return s;
    }
}
