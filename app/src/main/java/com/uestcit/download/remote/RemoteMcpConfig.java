package com.uestcit.download.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.util.Locale;

/**
 * 远程 MCP 非敏感配置持久化。
 * <p>
 * 安全红线：仅保存转发模式、自定义转发 URL/可选接入密钥、官方公共节点缓存、LAN 端口、
 * 会话时长、三项权限开关与设备名；绝不保存任何一次性配对码或 sessionToken！
 */
public final class RemoteMcpConfig {

    public static final int DEFAULT_LAN_PORT = 18753;
    public static final int DEFAULT_TTL_MINUTES = 30;
    public static final int[] SUPPORTED_TTL_MINUTES = {15, 30, 60};

    /** 转发模式：官方免费公益转发（默认，免输入开箱即用）。 */
    public static final String RELAY_MODE_OFFICIAL = "official";
    /** 转发模式：仅局域网 / USB 直连（不连接公网转发，保留已存自定义配置）。 */
    public static final String RELAY_MODE_LAN = "lan";
    /** 转发模式：用户自定义转发服务器。 */
    public static final String RELAY_MODE_CUSTOM = "custom";

    /** 内置免费公共转发兜底配置（挡扫描器用，会话安全仍由一次性配对码与全屏红框保障）。 */
    public static final String OFFICIAL_DEFAULT_RELAY_URL = "https://jimu.uestcit.com/car-relay";
    public static final String OFFICIAL_DEFAULT_RELAY_SECRET =
            "e1b299e64cfe205f7451473c390ad5745f3a28f4497390db";
    public static final String OFFICIAL_DEFAULT_NOTICE =
            "仅供个人学习调试，含并发上限；同 Wi-Fi / USB 建议切「仅局域网」";
    /** 官网动态配置 JSON 地址（可选部署；404 或离线时静默回落上方内置值）。 */
    public static final String OFFICIAL_CONFIG_JSON_URL =
            "https://jimu.uestcit.com/download/relay.json";

    private static final String PREFS_NAME = "remote_mcp_config";
    private static final String KEY_RELAY_MODE = "relay_mode";
    private static final String KEY_RELAY_URL = "relay_url";
    private static final String KEY_RELAY_SECRET = "relay_secret";
    private static final String KEY_OFFICIAL_RELAY_URL = "official_relay_url";
    private static final String KEY_OFFICIAL_RELAY_SECRET = "official_relay_secret";
    private static final String KEY_OFFICIAL_RELAY_NOTICE = "official_relay_notice";
    private static final String KEY_OFFICIAL_SYNCED_AT = "official_relay_synced_at";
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

    /**
     * 当前生效的转发模式；首次读取旧版本升级配置时自动执行无损迁移：
     * - 原先填了自建转发地址 → 自动保持 {@link #RELAY_MODE_CUSTOM}
     * - 原先填了官方公共地址或留空（含全新安装）→ 默认 {@link #RELAY_MODE_OFFICIAL}
     */
    public String getRelayMode() {
        String saved = prefs.getString(KEY_RELAY_MODE, null);
        if (isValidRelayMode(saved)) {
            return saved;
        }
        String resolved = resolveInitialRelayMode(saved, getCustomRelayUrl());
        prefs.edit().putString(KEY_RELAY_MODE, resolved).apply();
        return resolved;
    }

    public void setRelayMode(String mode) {
        String normalized = isValidRelayMode(mode) ? mode : RELAY_MODE_OFFICIAL;
        prefs.edit().putString(KEY_RELAY_MODE, normalized).apply();
    }

    public boolean isOfficialRelayMode() {
        return RELAY_MODE_OFFICIAL.equals(getRelayMode());
    }

    public boolean isLanOnlyMode() {
        return RELAY_MODE_LAN.equals(getRelayMode());
    }

    public boolean isCustomRelayMode() {
        return RELAY_MODE_CUSTOM.equals(getRelayMode());
    }

    /**
     * 当前生效的转发地址（按当前模式自动返回官方 / 自定义 / 空串）。
     * 供 {@link RemoteMcpService}、{@link RemoteRpcDispatcher} 与配对二维码统一读取。
     */
    public String getRelayUrl() {
        String mode = getRelayMode();
        if (RELAY_MODE_LAN.equals(mode)) {
            return "";
        }
        if (RELAY_MODE_CUSTOM.equals(mode)) {
            return getCustomRelayUrl();
        }
        return getOfficialRelayUrl();
    }

    /**
     * 当前生效的接入密钥（按当前模式自动返回官方 / 自定义 / 空串）。
     */
    public String getRelaySecret() {
        String mode = getRelayMode();
        if (RELAY_MODE_LAN.equals(mode)) {
            return "";
        }
        if (RELAY_MODE_CUSTOM.equals(mode)) {
            return getCustomRelaySecret();
        }
        return getOfficialRelaySecret();
    }

    /** 兼容旧调用方：写入自定义转发地址。 */
    public void setRelayUrl(String url) {
        setCustomRelayUrl(url);
    }

    /** 兼容旧调用方：写入自定义转发密钥。 */
    public void setRelaySecret(String secret) {
        setCustomRelaySecret(secret);
    }

    /** 读取用户独立保存的自定义转发地址（切换至官方/局域网模式时不会丢失）。 */
    public String getCustomRelayUrl() {
        return prefs.getString(KEY_RELAY_URL, "").trim();
    }

    public void setCustomRelayUrl(String url) {
        prefs.edit().putString(KEY_RELAY_URL, url == null ? "" : url.trim()).apply();
    }

    /** 读取用户独立保存的自定义接入密钥。 */
    public String getCustomRelaySecret() {
        return prefs.getString(KEY_RELAY_SECRET, "").trim();
    }

    public void setCustomRelaySecret(String secret) {
        prefs.edit().putString(KEY_RELAY_SECRET, secret == null ? "" : secret.trim()).apply();
    }

    /** 当前官方免费转发地址（优先使用官网动态同步缓存，无缓存时使用内置默认值）。 */
    public String getOfficialRelayUrl() {
        String cached = prefs.getString(KEY_OFFICIAL_RELAY_URL, "").trim();
        return cached.isEmpty() ? OFFICIAL_DEFAULT_RELAY_URL : cached;
    }

    /** 当前官方免费转发接入密钥（优先使用官网动态同步缓存，无缓存时使用内置默认值）。 */
    public String getOfficialRelaySecret() {
        if (hasOfficialSyncedOverride()) {
            return prefs.getString(KEY_OFFICIAL_RELAY_SECRET, "").trim();
        }
        return OFFICIAL_DEFAULT_RELAY_SECRET;
    }

    /** 官方节点说明文案。 */
    public String getOfficialRelayNotice() {
        String cached = prefs.getString(KEY_OFFICIAL_RELAY_NOTICE, "").trim();
        return cached.isEmpty() ? OFFICIAL_DEFAULT_NOTICE : cached;
    }

    public long getOfficialSyncedAtMs() {
        return prefs.getLong(KEY_OFFICIAL_SYNCED_AT, 0L);
    }

    public boolean hasOfficialSyncedOverride() {
        return !prefs.getString(KEY_OFFICIAL_RELAY_URL, "").trim().isEmpty();
    }

    public void saveOfficialSyncedConfig(String url, String secret, String notice, long syncedAtMs) {
        String cleanUrl = url == null ? "" : url.trim();
        if (cleanUrl.isEmpty()) {
            return;
        }
        SharedPreferences.Editor ed = prefs.edit();
        ed.putString(KEY_OFFICIAL_RELAY_URL, cleanUrl);
        ed.putString(KEY_OFFICIAL_RELAY_SECRET, secret == null ? "" : secret.trim());
        if (notice != null && !notice.trim().isEmpty()) {
            ed.putString(KEY_OFFICIAL_RELAY_NOTICE, notice.trim());
        }
        ed.putLong(KEY_OFFICIAL_SYNCED_AT, Math.max(0L, syncedAtMs));
        ed.apply();
    }

    public String getRelayModeLabel() {
        String mode = getRelayMode();
        if (RELAY_MODE_LAN.equals(mode)) {
            return "仅局域网直连";
        }
        if (RELAY_MODE_CUSTOM.equals(mode)) {
            return "自定义转发";
        }
        return "官方免费转发";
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

    public static boolean isValidRelayMode(String mode) {
        return RELAY_MODE_OFFICIAL.equals(mode)
                || RELAY_MODE_LAN.equals(mode)
                || RELAY_MODE_CUSTOM.equals(mode);
    }

    /**
     * 纯函数迁移决策（便于 JVM 单元测试）：
     * - 已有合法模式则直接保留
     * - 旧版本升级时，若历史 URL 非空且不是官方默认地址 → 保留为 {@link #RELAY_MODE_CUSTOM}
     * - 其余情况（全新安装、旧版留空、或旧版填的就是官方地址）→ 默认 {@link #RELAY_MODE_OFFICIAL}
     */
    public static String resolveInitialRelayMode(String savedMode, String legacyUrl) {
        if (isValidRelayMode(savedMode)) {
            return savedMode;
        }
        String legacyBase = normalizeRelayHttpBase(legacyUrl);
        if (!legacyBase.isEmpty()) {
            String officialBase = normalizeRelayHttpBase(OFFICIAL_DEFAULT_RELAY_URL);
            if (!legacyBase.equalsIgnoreCase(officialBase)) {
                return RELAY_MODE_CUSTOM;
            }
        }
        return RELAY_MODE_OFFICIAL;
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
