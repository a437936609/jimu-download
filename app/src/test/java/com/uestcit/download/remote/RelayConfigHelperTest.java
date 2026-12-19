package com.uestcit.download.remote;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 远程 MCP 转发配置简化套件单元测试：
 * - {@link RelayConfigParser} 多格式解析
 * - {@link RemoteMcpConfig#resolveInitialRelayMode(String, String)} 无损升级迁移
 * - {@link OfficialRelaySync#parseConfigJson(String)} 官方动态配置校验
 * - {@link RelayHealthChecker#buildFinalResult(long, int, int, int)} 密钥/延迟结果归类
 * - {@link RelayConfigWebServer} 真实回环 HTTP 端到端提交与 Token 校验
 */
public class RelayConfigHelperTest {

    @Test
    public void testParserJimuRelayQueryAndBase64() {
        RelayConfigParser.ParseResult qRes = RelayConfigParser.parse(
                "jimu-relay://config?url=https%3A%2F%2Frelay.demo.com%2Fcar-relay&secret=sec123456");
        assertTrue(qRes.ok);
        assertEquals("https://relay.demo.com/car-relay", qRes.relayUrl);
        assertEquals("sec123456", qRes.relaySecret);
        assertTrue(qRes.hasSecret);

        String json = "{\"relayUrl\":\"wss://relay.demo.com/ws/device\",\"relaySecret\":\"my_sec_88\"}";
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        RelayConfigParser.ParseResult bRes = RelayConfigParser.parse("jimu-relay://" + b64);
        assertTrue(bRes.ok);
        assertEquals("https://relay.demo.com", bRes.relayUrl);
        assertEquals("my_sec_88", bRes.relaySecret);
    }

    @Test
    public void testParserNestedMcpJson() {
        String mcpJson = "{\n"
                + "  \"mcpServers\": {\n"
                + "    \"jimu-car-remote\": {\n"
                + "      \"command\": \"python\",\n"
                + "      \"env\": {\n"
                + "        \"CAR_RELAY_URL\": \"https://my.relay.org/path/\",\n"
                + "        \"CAR_RELAY_SECRET\": \"abcd1234ef56\"\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "}";
        RelayConfigParser.ParseResult res = RelayConfigParser.parse(mcpJson);
        assertTrue(res.ok);
        assertEquals("https://my.relay.org/path", res.relayUrl);
        assertEquals("abcd1234ef56", res.relaySecret);
        assertEquals("json", res.sourceFormat);
    }

    @Test
    public void testParserEnvAndMarkdownTableAndChineseLabels() {
        String envText = "export CAR_RELAY_URL=\"https://env.relay.net\"\n"
                + "RELAY_ACCESS_SECRET='env_secret_99'\n";
        RelayConfigParser.ParseResult envRes = RelayConfigParser.parse(envText);
        assertTrue(envRes.ok);
        assertEquals("https://env.relay.net", envRes.relayUrl);
        assertEquals("env_secret_99", envRes.relaySecret);

        String mdTable = "| 项 | 值 |\n"
                + "|---|---|\n"
                + "| 转发地址 | `https://jimu.uestcit.com/car-relay` |\n"
                + "| 接入密钥 | `e1b299e64cfe205f7451473c390ad5745f3a28f4497390db` |\n";
        RelayConfigParser.ParseResult mdRes = RelayConfigParser.parse(mdTable);
        assertTrue(mdRes.ok);
        assertEquals("https://jimu.uestcit.com/car-relay", mdRes.relayUrl);
        assertEquals("e1b299e64cfe205f7451473c390ad5745f3a28f4497390db", mdRes.relaySecret);
    }

    @Test
    public void testParserUrlFragmentDelimitedMultilineAndSingleUrl() {
        RelayConfigParser.ParseResult hashRes = RelayConfigParser.parse(
                "https://frag.example.com/relay#secret=hashSec01");
        assertTrue(hashRes.ok);
        assertEquals("https://frag.example.com/relay", hashRes.relayUrl);
        assertEquals("hashSec01", hashRes.relaySecret);

        RelayConfigParser.ParseResult pipeRes = RelayConfigParser.parse(
                "https://pipe.example.com | pipeSec02");
        assertTrue(pipeRes.ok);
        assertEquals("https://pipe.example.com", pipeRes.relayUrl);
        assertEquals("pipeSec02", pipeRes.relaySecret);

        RelayConfigParser.ParseResult multiRes = RelayConfigParser.parse(
                "http://192.168.1.20:18754\nlineSec03");
        assertTrue(multiRes.ok);
        assertEquals("http://192.168.1.20:18754", multiRes.relayUrl);
        assertEquals("lineSec03", multiRes.relaySecret);

        RelayConfigParser.ParseResult singleRes = RelayConfigParser.parse(
                "https://nosecret.example.com/ws/device");
        assertTrue(singleRes.ok);
        assertEquals("https://nosecret.example.com", singleRes.relayUrl);
        assertEquals("", singleRes.relaySecret);
        assertFalse(singleRes.hasSecret);

        RelayConfigParser.ParseResult badRes = RelayConfigParser.parse("hello world 12345");
        assertFalse(badRes.ok);
    }

    @Test
    public void testInitialRelayModeMigration() {
        // 新装或旧版留空 -> 默认官方免费转发
        assertEquals(RemoteMcpConfig.RELAY_MODE_OFFICIAL,
                RemoteMcpConfig.resolveInitialRelayMode(null, ""));
        assertEquals(RemoteMcpConfig.RELAY_MODE_OFFICIAL,
                RemoteMcpConfig.resolveInitialRelayMode("", "https://jimu.uestcit.com/car-relay/"));

        // 旧版已配置自建地址 -> 无损迁移到自定义模式
        assertEquals(RemoteMcpConfig.RELAY_MODE_CUSTOM,
                RemoteMcpConfig.resolveInitialRelayMode(null, "https://my-vps.example.com"));

        // 显式保存的模式始终优先
        assertEquals(RemoteMcpConfig.RELAY_MODE_LAN,
                RemoteMcpConfig.resolveInitialRelayMode(RemoteMcpConfig.RELAY_MODE_LAN, "https://my-vps.example.com"));
    }

    @Test
    public void testOfficialRelayJsonParsingAndSecurityGuard() {
        OfficialRelaySync.ParsedOfficialConfig ok = OfficialRelaySync.parseConfigJson(
                "{\"relayUrl\":\"https://jimu.uestcit.com/car-relay/\",\"relaySecret\":\"newSec01\",\"notice\":\"公益节点\"}");
        assertTrue(ok.ok);
        assertEquals("https://jimu.uestcit.com/car-relay", ok.relayUrl);
        assertEquals("newSec01", ok.relaySecret);
        assertEquals("公益节点", ok.notice);

        // 下划线别名兼容
        OfficialRelaySync.ParsedOfficialConfig snake = OfficialRelaySync.parseConfigJson(
                "{\"relay_url\":\"wss://relay2.uestcit.com/ws/device\",\"relay_secret\":\"s2\"}");
        assertTrue(snake.ok);
        assertEquals("https://relay2.uestcit.com", snake.relayUrl);
        assertEquals("s2", snake.relaySecret);

        // 拒绝明文 http 降级
        OfficialRelaySync.ParsedOfficialConfig insecure = OfficialRelaySync.parseConfigJson(
                "{\"relayUrl\":\"http://evil.example.com\",\"relaySecret\":\"x\"}");
        assertFalse(insecure.ok);

        // 非法 JSON 容错
        assertFalse(OfficialRelaySync.parseConfigJson("not json").ok);
    }

    @Test
    public void testHealthCheckerResultClassification() {
        RelayHealthChecker.CheckResult ok = RelayHealthChecker.buildFinalResult(38, 2, 100, 400);
        assertTrue(ok.reachable);
        assertTrue(ok.secretOk);
        assertTrue(ok.summary.contains("密钥校验通过"));
        assertTrue(ok.summary.contains("2/100"));

        RelayHealthChecker.CheckResult badSec = RelayHealthChecker.buildFinalResult(45, 1, 100, 401);
        assertTrue(badSec.reachable);
        assertFalse(badSec.secretOk);
        assertTrue(badSec.summary.contains("密钥不匹配"));

        RelayHealthChecker.CheckResult limited = RelayHealthChecker.buildFinalResult(50, 5, 100, 429);
        assertTrue(limited.reachable);
        assertTrue(limited.summary.contains("429"));

        RelayHealthChecker.CheckResult dual = RelayHealthChecker.buildFinalResult(22, 1, 100, 400, true);
        assertTrue(dual.supportsHttpTransport);
        assertTrue(dual.summary.contains("HTTPS/WSS"));

        // WSS 握手失败回落纯 HTTPS 长轮询判断
        assertTrue(RelayWsClient.shouldFallbackToHttpPolling(404));
        assertTrue(RelayWsClient.shouldFallbackToHttpPolling(400));
        assertTrue(RelayWsClient.shouldFallbackToHttpPolling(426));
        assertTrue(RelayWsClient.shouldFallbackToHttpPolling(502));
        assertFalse(RelayWsClient.shouldFallbackToHttpPolling(401));
        assertFalse(RelayWsClient.shouldFallbackToHttpPolling(503));
        assertFalse(RelayWsClient.shouldFallbackToHttpPolling(-1));
    }

    @Test
    public void testRelayConfigWebServerEndToEnd() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<String> gotUrl = new AtomicReference<>("");
        final AtomicReference<String> gotSecret = new AtomicReference<>("");

        RelayConfigWebServer server = new RelayConfigWebServer(0,
                "https://old.example.com", "oldSec",
                new RelayConfigWebServer.Listener() {
                    @Override
                    public void onConfigSubmitted(String relayUrl, String relaySecret) {
                        gotUrl.set(relayUrl);
                        gotSecret.set(relaySecret);
                        latch.countDown();
                    }
                });
        server.start();
        try {
            int port = server.getBoundPort();
            assertTrue(port > 0);
            String token = server.getToken();

            // 1. 缺少 Token 必须返回 403
            HttpResult r403 = httpRequest("GET", "http://127.0.0.1:" + port + "/config", null);
            assertEquals(403, r403.status);

            // 2. 带正确 Token 获取移动端 HTML 页
            HttpResult rHtml = httpRequest("GET", "http://127.0.0.1:" + port + "/config?t=" + token, null);
            assertEquals(200, rHtml.status);
            assertTrue(rHtml.body.contains("转发配置助手"));
            assertTrue(rHtml.body.contains("https://old.example.com"));

            // 3. POST rawText 智能解析（含 mcp_config.json / env 文本）
            String payload = "{\"relayUrl\":\"\",\"relaySecret\":\"\",\"rawText\":\"CAR_RELAY_URL=https://new.relay.dev\\nCAR_RELAY_SECRET=newSec999\"}";
            HttpResult rPost = httpRequest("POST", "http://127.0.0.1:" + port + "/config?t=" + token, payload);
            assertEquals(200, rPost.status);
            assertTrue(rPost.body.contains("\"ok\":true"));

            assertTrue(latch.await(3, TimeUnit.SECONDS));
            assertEquals("https://new.relay.dev", gotUrl.get());
            assertEquals("newSec999", gotSecret.get());

            // 4. 提交无效地址返回 400
            HttpResult rBad = httpRequest("POST", "http://127.0.0.1:" + port + "/config?t=" + token,
                    "{\"relayUrl\":\"not a url\",\"relaySecret\":\"\"}");
            assertEquals(400, rBad.status);
        } finally {
            server.stop();
        }
    }

    private static final class HttpResult {
        final int status;
        final String body;

        HttpResult(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static HttpResult httpRequest(String method, String urlStr, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        conn.setRequestMethod(method);
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        int status = conn.getResponseCode();
        InputStream in = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            in.close();
        }
        conn.disconnect();
        return new HttpResult(status, new String(bos.toByteArray(), StandardCharsets.UTF_8));
    }
}
