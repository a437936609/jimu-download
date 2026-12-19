package com.uestcit.download.remote;

import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 官方免费公共转发节点动态配置同步器：
 * - 拉取 {@link RemoteMcpConfig#OFFICIAL_CONFIG_JSON_URL}（4s 连接 / 5s 读取超时）
 * - 支持后续官网轮换公共地址或防扫描密钥时免升级 APK 自动更新
 * - 强安全约束：仅接受 https:// 或 wss://，拒绝明文降级；404 或离线时静默保留内置/缓存值
 */
public final class OfficialRelaySync {

    /** 自动同步冷却间隔（6 小时）。 */
    public static final long AUTO_SYNC_INTERVAL_MS = 6L * 60L * 60L * 1000L;

    public static final class ParsedOfficialConfig {
        public final boolean ok;
        public final String relayUrl;
        public final String relaySecret;
        public final String notice;
        public final String error;

        private ParsedOfficialConfig(boolean ok, String relayUrl, String relaySecret,
                                     String notice, String error) {
            this.ok = ok;
            this.relayUrl = relayUrl == null ? "" : relayUrl;
            this.relaySecret = relaySecret == null ? "" : relaySecret;
            this.notice = notice == null ? "" : notice;
            this.error = error == null ? "" : error;
        }

        public static ParsedOfficialConfig success(String url, String secret, String notice) {
            return new ParsedOfficialConfig(true, url, secret, notice, "");
        }

        public static ParsedOfficialConfig fail(String error) {
            return new ParsedOfficialConfig(false, "", "", "", error);
        }
    }

    public static final class SyncResult {
        public final boolean ok;
        public final boolean changed;
        public final boolean notPublished;
        public final String relayUrl;
        public final String message;

        private SyncResult(boolean ok, boolean changed, boolean notPublished,
                           String relayUrl, String message) {
            this.ok = ok;
            this.changed = changed;
            this.notPublished = notPublished;
            this.relayUrl = relayUrl == null ? "" : relayUrl;
            this.message = message == null ? "" : message;
        }
    }

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .build();

    private OfficialRelaySync() {
    }

    public static boolean shouldAutoSync(RemoteMcpConfig config, long nowMs) {
        if (config == null || !config.isOfficialRelayMode()) {
            return false;
        }
        long last = config.getOfficialSyncedAtMs();
        return last <= 0L || (nowMs - last) >= AUTO_SYNC_INTERVAL_MS;
    }

    /**
     * 后台线程同步官网 {@code relay.json}；成功则写入 {@link RemoteMcpConfig} 缓存。
     */
    public static SyncResult syncNow(RemoteMcpConfig config) {
        return syncNow(config, RemoteMcpConfig.OFFICIAL_CONFIG_JSON_URL);
    }

    public static SyncResult syncNow(RemoteMcpConfig config, String jsonUrl) {
        if (config == null) {
            return new SyncResult(false, false, false, "", "配置实例为空");
        }
        String target = (jsonUrl == null || jsonUrl.trim().isEmpty())
                ? RemoteMcpConfig.OFFICIAL_CONFIG_JSON_URL : jsonUrl.trim();
        Request req = new Request.Builder()
                .url(target)
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache")
                .get()
                .build();
        try (Response resp = HTTP.newCall(req).execute()) {
            int code = resp.code();
            if (code == 404) {
                return new SyncResult(false, false, true, config.getOfficialRelayUrl(),
                        "官网暂未发布动态配置，继续使用内置官方节点");
            }
            if (code < 200 || code >= 300) {
                return new SyncResult(false, false, false, config.getOfficialRelayUrl(),
                        "拉取官方配置返回 HTTP " + code + "，继续使用当前节点");
            }
            ResponseBody bodyObj = resp.body();
            String body = bodyObj == null ? "" : bodyObj.string();
            ParsedOfficialConfig parsed = parseConfigJson(body);
            if (!parsed.ok) {
                return new SyncResult(false, false, false, config.getOfficialRelayUrl(),
                        "官方配置格式无效（" + parsed.error + "），继续使用当前节点");
            }

            String prevUrl = RemoteMcpConfig.normalizeRelayHttpBase(config.getOfficialRelayUrl());
            String prevSecret = config.getOfficialRelaySecret();
            String nextUrl = parsed.relayUrl;
            String nextSecret = parsed.relaySecret;
            boolean changed = !prevUrl.equalsIgnoreCase(nextUrl) || !prevSecret.equals(nextSecret);

            config.saveOfficialSyncedConfig(nextUrl, nextSecret, parsed.notice, System.currentTimeMillis());
            String msg = changed ? "已同步官方最新转发配置" : "官方转发配置已是最新";
            return new SyncResult(true, changed, false, nextUrl, msg);
        } catch (Exception e) {
            String err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new SyncResult(false, false, false, config.getOfficialRelayUrl(),
                    "同步官方配置失败（" + err + "），继续使用内置节点");
        }
    }

    /**
     * 纯静态解析与安全校验（零网络/Android 依赖，供单元测试与运行时共用）。
     */
    public static ParsedOfficialConfig parseConfigJson(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return ParsedOfficialConfig.fail("响应体为空");
        }
        String trimmed = rawJson.trim();
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) {
            return ParsedOfficialConfig.fail("JSON 解析失败");
        }
        try {
            java.util.Map<String, String> fields = RelayConfigParser.extractJsonStringFields(trimmed);
            if (fields == null) {
                return ParsedOfficialConfig.fail("JSON 解析失败");
            }
            String rawUrl = firstNonEmpty(fields, "relayurl", "relay_url", "url");
            if (rawUrl.isEmpty()) {
                return ParsedOfficialConfig.fail("缺少 relayUrl 字段");
            }
            String lower = rawUrl.toLowerCase(Locale.US);
            if (!lower.startsWith("https://") && !lower.startsWith("wss://")) {
                return ParsedOfficialConfig.fail("官方节点仅允许 https/wss 地址");
            }
            String httpBase = RemoteMcpConfig.normalizeRelayHttpBase(rawUrl);
            if (!isValidHttpsHost(httpBase)) {
                return ParsedOfficialConfig.fail("relayUrl 主机名无效");
            }
            String secret = firstNonEmpty(fields, "relaysecret", "relay_secret", "secret");
            String notice = firstNonEmpty(fields, "notice", "message");
            return ParsedOfficialConfig.success(httpBase, secret, notice);
        } catch (Exception e) {
            return ParsedOfficialConfig.fail("JSON 解析失败");
        }
    }

    private static String firstNonEmpty(java.util.Map<String, String> map, String... keys) {
        for (String k : keys) {
            String v = map.get(k);
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }

    private static boolean isValidHttpsHost(String httpBase) {
        if (httpBase == null || !httpBase.toLowerCase(Locale.US).startsWith("https://")) {
            return false;
        }
        String rest = httpBase.substring("https://".length());
        int slash = rest.indexOf('/');
        String authority = slash >= 0 ? rest.substring(0, slash) : rest;
        if (authority.isEmpty() || authority.contains(" ") || authority.contains("@")) {
            return false;
        }
        int colon = authority.indexOf(':');
        String host = colon >= 0 ? authority.substring(0, colon) : authority;
        return !host.isEmpty() && host.contains(".");
    }
}
