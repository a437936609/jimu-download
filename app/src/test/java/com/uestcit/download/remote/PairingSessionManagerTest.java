package com.uestcit.download.remote;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 一次性配对与会话状态机单元测试：
 * 覆盖一次性消费、重复 claim 拒绝、5 次失败熔断自动刷新、过期销毁、Token 校验、Relay 互斥与 URL 规范化。
 */
public final class PairingSessionManagerTest {

    private static final class FakeClock implements PairingSessionManager.Clock {
        long now;

        FakeClock(long startMs) {
            this.now = startMs;
        }

        @Override
        public long nowMs() {
            return now;
        }

        void advance(long deltaMs) {
            now += deltaMs;
        }
    }

    @Test
    public void testOneTimeClaimAndRejectDuplicate() {
        FakeClock clock = new FakeClock(1_700_000_000_000L);
        PairingSessionManager mgr = new PairingSessionManager(clock);

        String display = mgr.startWaiting(30 * 60_000L);
        assertEquals(9, display.length());
        assertEquals('-', display.charAt(4));
        assertEquals(PairingSessionManager.State.WAITING_PAIR, mgr.getState());

        String raw = mgr.getCurrentPairCodeRaw();
        assertNotNull(raw);
        assertEquals(8, raw.length());
        for (int i = 0; i < raw.length(); i++) {
            assertTrue("Unexpected char: " + raw.charAt(i),
                    PairingSessionManager.CODE_ALPHABET.indexOf(raw.charAt(i)) >= 0);
        }

        // 忽略大小写、连字符与空格认领成功
        String messyInput = "  " + display.toLowerCase() + " ";
        PairingSessionManager.ClaimResult ok = mgr.claim(messyInput, "PC-Agent", "192.168.1.50");
        assertTrue(ok.ok);
        assertEquals(200, ok.httpStatus);
        assertTrue(ok.sessionId.startsWith("s_"));
        assertEquals(64, ok.sessionToken.length()); // 256-bit hex
        assertEquals(PairingSessionManager.State.PAIRED, mgr.getState());
        assertNull("配对码必须在认领后立即作废", mgr.getCurrentPairCodeRaw());

        // 二次重复 claim 同一配对码必须拒绝并返回 ALREADY_CLAIMED (410)
        PairingSessionManager.ClaimResult dup = mgr.claim(display, "Attacker", "10.0.0.2");
        assertFalse(dup.ok);
        assertEquals(410, dup.httpStatus);
        assertEquals("ALREADY_CLAIMED", dup.errorCode);

        // Token 校验
        assertTrue(mgr.validateToken(ok.sessionId, ok.sessionToken));
        assertTrue(mgr.validateToken(null, ok.sessionToken));
        assertFalse(mgr.validateToken("s_wrong", ok.sessionToken));
        assertFalse(mgr.validateToken(ok.sessionId, ok.sessionToken.substring(0, 63) + "0"));
        assertFalse(mgr.validateToken(ok.sessionId, ""));
        assertFalse(mgr.validateToken(ok.sessionId, null));
    }

    @Test
    public void testFiveFailedAttemptsTriggerLockoutAndRefreshCode() {
        FakeClock clock = new FakeClock(1_700_000_000_000L);
        PairingSessionManager mgr = new PairingSessionManager(clock);

        final AtomicInteger lockoutCount = new AtomicInteger(0);
        final AtomicReference<String> refreshedRaw = new AtomicReference<>();
        mgr.setLockoutListener(new PairingSessionManager.LockoutListener() {
            @Override
            public void onLockoutAndRefreshed(String newRawCode, String newDisplayCode, long expiresAtMs) {
                lockoutCount.incrementAndGet();
                refreshedRaw.set(newRawCode);
            }
        });

        String originalDisplay = mgr.startWaiting(30 * 60_000L);
        String originalRaw = mgr.getCurrentPairCodeRaw();

        // 前 4 次错误返回 404 INVALID_CODE，配对码尚未变更
        for (int i = 1; i <= 4; i++) {
            PairingSessionManager.ClaimResult r = mgr.claim("ZZZZ-ZZZZ", "BadClient", "1.2.3.4");
            assertFalse(r.ok);
            assertEquals(404, r.httpStatus);
            assertEquals("INVALID_CODE", r.errorCode);
            assertEquals(0, lockoutCount.get());
            assertEquals(originalRaw, mgr.getCurrentPairCodeRaw());
        }

        // 第 5 次错误触发熔断 429 LOCKED_OUT 并自动刷新配对码
        PairingSessionManager.ClaimResult fifth = mgr.claim("ZZZZ-ZZZZ", "BadClient", "1.2.3.4");
        assertFalse(fifth.ok);
        assertEquals(429, fifth.httpStatus);
        assertEquals("LOCKED_OUT", fifth.errorCode);
        assertEquals(1, lockoutCount.get());
        assertNotNull(refreshedRaw.get());
        assertNotEquals(originalRaw, refreshedRaw.get());
        assertEquals(refreshedRaw.get(), mgr.getCurrentPairCodeRaw());

        // 旧码立即作废（返回 ALREADY_CLAIMED 410）
        PairingSessionManager.ClaimResult oldTry = mgr.claim(originalDisplay, "LateClient", "1.2.3.5");
        assertFalse(oldTry.ok);
        assertEquals(410, oldTry.httpStatus);
        assertEquals("ALREADY_CLAIMED", oldTry.errorCode);

        // 新码可正常一次性认领
        PairingSessionManager.ClaimResult newTry = mgr.claim(refreshedRaw.get(), "GoodClient", "1.2.3.6");
        assertTrue(newTry.ok);
        assertEquals(PairingSessionManager.State.PAIRED, mgr.getState());
    }

    @Test
    public void testExpiryDestroysSessionAndToken() {
        FakeClock clock = new FakeClock(1_700_000_000_000L);
        PairingSessionManager mgr = new PairingSessionManager(clock);

        String code = mgr.startWaiting(15 * 60_000L);
        PairingSessionManager.ClaimResult res = mgr.claim(code, "AI-MCP", "127.0.0.1");
        assertTrue(res.ok);
        assertTrue(mgr.validateToken(res.sessionId, res.sessionToken));

        // 续期 +30 分钟（累计 45 分钟，未达 2 小时上限）
        long extended = mgr.extendTtl(30);
        assertEquals(clock.now + 45 * 60_000L, extended);

        // 前进 44 分钟仍有效
        clock.advance(44 * 60_000L);
        assertFalse(mgr.expireIfNeeded());
        assertTrue(mgr.validateToken(res.sessionId, res.sessionToken));

        // 再前进 2 分钟 → 过期自动销毁
        clock.advance(2 * 60_000L);
        assertTrue(mgr.expireIfNeeded());
        assertEquals(PairingSessionManager.State.STOPPED, mgr.getState());
        assertFalse(mgr.validateToken(res.sessionId, res.sessionToken));
        assertNull(mgr.getCurrentPairCodeRaw());
    }

    @Test
    public void testRelayPairedInvalidatesLocalPairCode() {
        FakeClock clock = new FakeClock(1_700_000_000_000L);
        PairingSessionManager mgr = new PairingSessionManager(clock);

        String code = mgr.startWaiting(30 * 60_000L);
        assertTrue(mgr.markRelayPaired("s_relay1234", "Cloud-AI", "203.0.113.5", clock.now + 1800_000L));
        assertEquals(PairingSessionManager.State.PAIRED, mgr.getState());
        assertNull(mgr.getCurrentPairCodeRaw());

        // 同码再经 LAN 认领必须拒绝
        PairingSessionManager.ClaimResult lanAttempt = mgr.claim(code, "LanClient", "192.168.1.9");
        assertFalse(lanAttempt.ok);
        assertEquals(410, lanAttempt.httpStatus);
        assertEquals("ALREADY_CLAIMED", lanAttempt.errorCode);
    }

    @Test
    public void testRelayUrlNormalization() {
        assertEquals("wss://relay.example.com/prefix/ws/device",
                RemoteMcpConfig.normalizeRelayWsUrl("https://relay.example.com/prefix/"));
        assertEquals("ws://192.168.1.10:18754/ws/device",
                RemoteMcpConfig.normalizeRelayWsUrl("http://192.168.1.10:18754"));
        assertEquals("wss://relay.example.com/ws/device",
                RemoteMcpConfig.normalizeRelayWsUrl("wss://relay.example.com/ws/device"));
        assertEquals("https://relay.example.com/prefix",
                RemoteMcpConfig.normalizeRelayHttpBase("wss://relay.example.com/prefix/ws/device"));
        assertEquals("", RemoteMcpConfig.normalizeRelayWsUrl("   "));
    }
}
