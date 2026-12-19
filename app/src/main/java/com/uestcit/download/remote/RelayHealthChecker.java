package com.uestcit.download.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 转发服务器一键连通性与密钥校验器：
 * 1. {@code GET <base>/health?_=<ts>} 探测 TLS/连通性、延迟、在线会话数及支持的通道（WSS / 纯 HTTPS），
 *    带时间戳查询参数避免被前置 CDN 缓存；
 * 2. {@code POST <base>/api/pair/claim}（带 {@code X-Relay-Secret} 与空 {@code pairCode}）：
 *    服务端先校验密钥（错返 401）再校验配对码格式（空码返 400 且不计入防爆破限流），
 *    因此可无副作用验证接入密钥是否匹配！
 */
public final class RelayHealthChecker {

    private static final MediaType JSON_MEDIA =
            MediaType.parse("application/json; charset=utf-8");

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .followRedirects(true)
            .build();

    public static final class CheckResult {
        public final boolean reachable;
        public final boolean secretOk;
        public final boolean supportsHttpTransport;
        public final long latencyMs;
        public final int sessions;
        public final int maxSessions;
        public final String summary;

        private CheckResult(boolean reachable, boolean secretOk, boolean supportsHttpTransport,
                            long latencyMs, int sessions, int maxSessions, String summary) {
            this.reachable = reachable;
            this.secretOk = secretOk;
            this.supportsHttpTransport = supportsHttpTransport;
            this.latencyMs = latencyMs;
            this.sessions = sessions;
            this.maxSessions = maxSessions;
            this.summary = summary == null ? "" : summary;
        }
    }

    private RelayHealthChecker() {
    }

    public static CheckResult check(String rawUrl, String secret) {
        if (!RelayConfigParser.isLikelyValidRelayUrl(rawUrl)) {
            return new CheckResult(false, false, false, -1L, 0, 0, "请先填写有效的转发服务器地址");
        }
        String base = RemoteMcpConfig.normalizeRelayHttpBase(rawUrl);
        String healthUrl = base + "/health?_=" + System.currentTimeMillis();

        long t0 = System.nanoTime();
        try {
            Request healthReq = new Request.Builder()
                    .url(healthUrl)
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .get()
                    .build();
            try (Response resp = HTTP.newCall(healthReq).execute()) {
                long latencyMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
                int code = resp.code();
                if (code < 200 || code >= 300) {
                    return new CheckResult(false, false, false, latencyMs, 0, 0,
                            "节点健康检查失败（HTTP " + code + "）");
                }
                ResponseBody bodyObj = resp.body();
                String bodyText = bodyObj == null ? "" : bodyObj.string();
                JSONObject json = new JSONObject(bodyText);
                if (!json.optBoolean("ok", false)) {
                    return new CheckResult(false, false, false, latencyMs, 0, 0,
                            "节点返回异常健康状态");
                }
                int sessions = json.optInt("sessions", -1);
                int maxSessions = json.optInt("maxSessions", -1);
                boolean supportsHttp = hasHttpTransport(json.optJSONArray("transports"));

                // 无副作用验证 X-Relay-Secret 是否被服务端接受
                int authCode = probeRelaySecret(base, secret);
                return buildFinalResult(latencyMs, sessions, maxSessions, authCode, supportsHttp);
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new CheckResult(false, false, false, -1L, 0, 0, "无法连接转发节点：" + msg);
        }
    }

    private static boolean hasHttpTransport(JSONArray transports) {
        if (transports == null) {
            return false;
        }
        for (int i = 0; i < transports.length(); i++) {
            if ("http".equalsIgnoreCase(transports.optString(i, ""))) {
                return true;
            }
        }
        return false;
    }

    private static int probeRelaySecret(String httpBase, String secret) {
        try {
            Request.Builder rb = new Request.Builder()
                    .url(httpBase + "/api/pair/claim")
                    .header("Accept", "application/json")
                    .header("Cache-Control", "no-cache")
                    .post(RequestBody.create("{\"pairCode\":\"\"}", JSON_MEDIA));
            String trimmedSecret = secret == null ? "" : secret.trim();
            if (!trimmedSecret.isEmpty()) {
                rb.header("X-Relay-Secret", trimmedSecret);
            }
            try (Response resp = HTTP.newCall(rb.build()).execute()) {
                return resp.code();
            }
        } catch (Exception e) {
            return -1;
        }
    }

    static CheckResult buildFinalResult(long latencyMs, int sessions, int maxSessions, int authCode) {
        return buildFinalResult(latencyMs, sessions, maxSessions, authCode, false);
    }

    static CheckResult buildFinalResult(long latencyMs, int sessions, int maxSessions,
                                        int authCode, boolean supportsHttpTransport) {
        String loadPart = "";
        if (sessions >= 0 && maxSessions > 0) {
            loadPart = " · 在线 " + sessions + "/" + maxSessions;
        } else if (sessions >= 0) {
            loadPart = " · 在线 " + sessions;
        }
        String transportTag = supportsHttpTransport ? "（HTTPS/WSS）" : "";

        if (authCode == 401 || authCode == 403) {
            return new CheckResult(true, false, supportsHttpTransport,
                    latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                    "节点可达" + transportTag + "（" + latencyMs + "ms" + loadPart + "），但接入密钥不匹配 (HTTP " + authCode + ")");
        }
        if (authCode == 400) {
            return new CheckResult(true, true, supportsHttpTransport,
                    latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                    "连通正常" + transportTag + " · 密钥校验通过（" + latencyMs + "ms" + loadPart + "）");
        }
        if (authCode == 429) {
            return new CheckResult(true, true, supportsHttpTransport,
                    latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                    "节点可达" + transportTag + "（" + latencyMs + "ms" + loadPart + "），当前 IP 处于限流冷却中 (HTTP 429)");
        }
        return new CheckResult(true, true, supportsHttpTransport,
                latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                "节点可达" + transportTag + "（" + latencyMs + "ms" + loadPart + "）");
    }
}
