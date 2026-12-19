package com.uestcit.download.remote;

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
 * 1. {@code GET <base>/health} 探测 TLS/连通性、延迟与在线会话数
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
        public final long latencyMs;
        public final int sessions;
        public final int maxSessions;
        public final String summary;

        private CheckResult(boolean reachable, boolean secretOk, long latencyMs,
                            int sessions, int maxSessions, String summary) {
            this.reachable = reachable;
            this.secretOk = secretOk;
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
            return new CheckResult(false, false, -1L, 0, 0, "请先填写有效的转发服务器地址");
        }
        String base = RemoteMcpConfig.normalizeRelayHttpBase(rawUrl);
        String healthUrl = base + "/health";

        long t0 = System.nanoTime();
        try {
            Request healthReq = new Request.Builder()
                    .url(healthUrl)
                    .header("Accept", "application/json")
                    .get()
                    .build();
            try (Response resp = HTTP.newCall(healthReq).execute()) {
                long latencyMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
                int code = resp.code();
                if (code < 200 || code >= 300) {
                    return new CheckResult(false, false, latencyMs, 0, 0,
                            "节点健康检查失败（HTTP " + code + "）");
                }
                ResponseBody bodyObj = resp.body();
                String bodyText = bodyObj == null ? "" : bodyObj.string();
                JSONObject json = new JSONObject(bodyText);
                if (!json.optBoolean("ok", false)) {
                    return new CheckResult(false, false, latencyMs, 0, 0,
                            "节点返回异常健康状态");
                }
                int sessions = json.optInt("sessions", -1);
                int maxSessions = json.optInt("maxSessions", -1);

                // 无副作用验证 X-Relay-Secret 是否被服务端接受
                int authCode = probeRelaySecret(base, secret);
                return buildFinalResult(latencyMs, sessions, maxSessions, authCode);
            }
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new CheckResult(false, false, -1L, 0, 0, "无法连接转发节点：" + msg);
        }
    }

    private static int probeRelaySecret(String httpBase, String secret) {
        try {
            Request.Builder rb = new Request.Builder()
                    .url(httpBase + "/api/pair/claim")
                    .header("Accept", "application/json")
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
        String loadPart = "";
        if (sessions >= 0 && maxSessions > 0) {
            loadPart = " · 在线 " + sessions + "/" + maxSessions;
        } else if (sessions >= 0) {
            loadPart = " · 在线 " + sessions;
        }

        if (authCode == 401 || authCode == 403) {
            return new CheckResult(true, false, latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                    "节点可达（" + latencyMs + "ms" + loadPart + "），但接入密钥不匹配 (HTTP " + authCode + ")");
        }
        if (authCode == 400) {
            return new CheckResult(true, true, latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                    "连通正常 · 密钥校验通过（" + latencyMs + "ms" + loadPart + "）");
        }
        if (authCode == 429) {
            return new CheckResult(true, true, latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                    "节点可达（" + latencyMs + "ms" + loadPart + "），当前 IP 处于限流冷却中 (HTTP 429)");
        }
        return new CheckResult(true, true, latencyMs, Math.max(0, sessions), Math.max(0, maxSessions),
                "节点可达（" + latencyMs + "ms" + loadPart + "）");
    }
}
