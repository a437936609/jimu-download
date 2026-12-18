package com.uestcit.download.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Locale;

/**
 * 线程安全内存态一次性配对与会话状态机（纯 Java，零 Android 依赖，便于 JVM 单测）：
 * - 状态：STOPPED / WAITING_PAIR / PAIRED
 * - 8 位防混淆一次性配对码（ABCDEFGHJKMNPQRSTUVWXYZ23456789），显示为 XXXX-XXXX
 * - claim() 原子校验并立即作废配对码，签发 256-bit hex sessionToken 与 sessionId
 * - 已配对或旧码重用返回 ALREADY_CLAIMED（HTTP 410）
 * - 连续失败 5 次自动熔断锁定并刷新配对码（HTTP 429），通知监听器同步 Relay/UI
 * - 常量时间 Token 校验、续期、到期自动清理，绝不落盘任何敏感凭证
 */
public final class PairingSessionManager {

    public enum State {
        STOPPED,
        WAITING_PAIR,
        PAIRED
    }

    public interface Clock {
        long nowMs();
    }

    public interface LockoutListener {
        void onLockoutAndRefreshed(String newRawCode, String newDisplayCode, long expiresAtMs);
    }

    public static final String CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    public static final int CODE_LENGTH = 8;
    public static final int MAX_FAILED_ATTEMPTS = 5;
    public static final long MIN_TTL_MS = 60_000L;
    public static final long MAX_TTL_MS = 7_200_000L; // 2 hours cap
    private static final int MAX_CONSUMED_HISTORY = 64;
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();

    private final Clock clock;
    private final SecureRandom random;
    private final LinkedHashSet<String> consumedCodes = new LinkedHashSet<>();

    private State state = State.STOPPED;
    private String currentPairCode = null;
    private String sessionId = null;
    private String sessionToken = null;
    private String peerName = "";
    private String peerAddr = "";
    private String transportMode = ""; // "lan" or "relay"
    private long expiresAtMs = 0L;
    private long defaultTtlMs = 30 * 60_000L;
    private int failedAttempts = 0;
    private volatile LockoutListener lockoutListener;

    public PairingSessionManager() {
        this(System::currentTimeMillis, new SecureRandom());
    }

    public PairingSessionManager(Clock clock) {
        this(clock, new SecureRandom());
    }

    public PairingSessionManager(Clock clock, SecureRandom random) {
        this.clock = clock;
        this.random = random;
    }

    public void setLockoutListener(LockoutListener listener) {
        this.lockoutListener = listener;
    }

    /**
     * 进入 WAITING_PAIR 并生成全新一次性 8 位配对码。
     */
    public synchronized String startWaiting(long ttlMs) {
        long clampedTtl = clampTtl(ttlMs);
        this.defaultTtlMs = clampedTtl;
        if (this.currentPairCode != null) {
            rememberConsumedCode(this.currentPairCode);
        }
        this.currentPairCode = generateUniqueCode();
        this.sessionId = null;
        this.sessionToken = null;
        this.peerName = "";
        this.peerAddr = "";
        this.transportMode = "";
        this.failedAttempts = 0;
        this.expiresAtMs = clock.nowMs() + clampedTtl;
        this.state = State.WAITING_PAIR;
        return formatCodeDisplay(this.currentPairCode);
    }

    /**
     * 在等待配对态刷新配对码，立即作废旧码。
     */
    public synchronized String refreshPairCode(long ttlMs) {
        if (this.state == State.PAIRED) {
            throw new IllegalStateException("已配对状态不可直接刷新配对码，请先断开当前会话");
        }
        return startWaiting(ttlMs > 0 ? ttlMs : this.defaultTtlMs);
    }

    /**
     * 局域网/直连认领配对码：原子校验并立即作废配对码，签发一次性 256-bit hex sessionToken。
     */
    public ClaimResult claim(String rawInputCode, String clientName, String peerAddr) {
        LockoutListener notifyListener = null;
        String notifyRaw = null;
        String notifyDisplay = null;
        long notifyExpires = 0L;
        ClaimResult result;

        synchronized (this) {
            expireIfNeededLocked();

            if (state == State.STOPPED) {
                return ClaimResult.failure("STOPPED", 410, "远程 MCP 服务未开启或会话已过期");
            }
            if (state == State.PAIRED) {
                return ClaimResult.failure("ALREADY_CLAIMED", 410, "当前会话已被配对，一次性配对码已失效");
            }

            String normalized = normalizeCode(rawInputCode);
            if (!normalized.isEmpty() && consumedCodes.contains(normalized)) {
                return ClaimResult.failure("ALREADY_CLAIMED", 410, "该一次性配对码已被使用并作废");
            }

            boolean matched = currentPairCode != null
                    && !normalized.isEmpty()
                    && constantTimeEquals(currentPairCode, normalized);

            if (!matched) {
                failedAttempts++;
                if (failedAttempts >= MAX_FAILED_ATTEMPTS) {
                    if (currentPairCode != null) {
                        rememberConsumedCode(currentPairCode);
                    }
                    long remaining = Math.max(MIN_TTL_MS, expiresAtMs - clock.nowMs());
                    currentPairCode = generateUniqueCode();
                    failedAttempts = 0;
                    expiresAtMs = clock.nowMs() + remaining;
                    notifyListener = this.lockoutListener;
                    notifyRaw = currentPairCode;
                    notifyDisplay = formatCodeDisplay(currentPairCode);
                    notifyExpires = expiresAtMs;
                    result = ClaimResult.failure("LOCKED_OUT", 429,
                            "连续失败 5 次，已触发安全熔断并自动刷新配对码");
                } else {
                    int left = MAX_FAILED_ATTEMPTS - failedAttempts;
                    result = ClaimResult.failure("INVALID_CODE", 404,
                            "配对码错误或已失效（还可尝试 " + left + " 次）");
                }
            } else {
                // 原子消费并立即作废一次性配对码
                rememberConsumedCode(currentPairCode);
                currentPairCode = null;
                sessionId = "s_" + randomHex(8);
                sessionToken = randomHex(32); // 256-bit hex (64 chars)
                this.peerName = (clientName == null || clientName.trim().isEmpty())
                        ? "Remote-MCP" : clientName.trim();
                this.peerAddr = peerAddr == null ? "" : peerAddr.trim();
                this.transportMode = "lan";
                this.failedAttempts = 0;
                this.state = State.PAIRED;
                result = ClaimResult.success(sessionId, sessionToken, expiresAtMs);
            }
        }

        if (notifyListener != null) {
            try {
                notifyListener.onLockoutAndRefreshed(notifyRaw, notifyDisplay, notifyExpires);
            } catch (Throwable ignored) {
                // 防止回调异常影响调用方返回 429
            }
        }
        return result;
    }

    /**
     * 当公网自定义转发服务器通知 peer_paired 时，原子进入 PAIRED 并立刻销毁本地一次性配对码，
     * 确保同一配对码绝不可再经局域网被二次认领。
     */
    public synchronized boolean markRelayPaired(String relaySessionId, String clientName,
                                                String peerAddr, long newExpiresAtMs) {
        expireIfNeededLocked();
        if (state != State.WAITING_PAIR) {
            return false;
        }
        if (currentPairCode != null) {
            rememberConsumedCode(currentPairCode);
            currentPairCode = null;
        }
        this.sessionId = (relaySessionId == null || relaySessionId.trim().isEmpty())
                ? ("s_" + randomHex(8)) : relaySessionId.trim();
        this.sessionToken = null; // Relay 通道鉴权由 Relay 端完成，车机端不接受 LAN token 访问
        this.peerName = (clientName == null || clientName.trim().isEmpty())
                ? "Relay-MCP" : clientName.trim();
        this.peerAddr = peerAddr == null ? "" : peerAddr.trim();
        this.transportMode = "relay";
        this.failedAttempts = 0;
        if (newExpiresAtMs > clock.nowMs()) {
            this.expiresAtMs = Math.min(newExpiresAtMs, clock.nowMs() + MAX_TTL_MS);
        }
        this.state = State.PAIRED;
        return true;
    }

    /**
     * 常量时间校验 sessionToken（若提供非空 sessionId 亦做常量时间校验）。
     */
    public synchronized boolean validateToken(String expectedSessionId, String token) {
        expireIfNeededLocked();
        if (state != State.PAIRED || sessionToken == null || token == null || token.isEmpty()) {
            return false;
        }
        if (expectedSessionId != null && !expectedSessionId.isEmpty()) {
            if (sessionId == null || !constantTimeEquals(sessionId, expectedSessionId)) {
                return false;
            }
        }
        return constantTimeEquals(sessionToken, token);
    }

    /**
     * 延长当前会话有效期（上限距当前时间 2 小时）。
     */
    public synchronized long extendTtl(int minutes) {
        expireIfNeededLocked();
        if (state == State.STOPPED) {
            return 0L;
        }
        long now = clock.nowMs();
        long addMs = Math.max(1, minutes) * 60_000L;
        long base = Math.max(now, expiresAtMs);
        long maxAllowed = now + MAX_TTL_MS;
        expiresAtMs = Math.min(maxAllowed, base + addMs);
        return expiresAtMs;
    }

    public synchronized void syncExpiresAt(long newExpiresAtMs) {
        if (state != State.STOPPED && newExpiresAtMs > clock.nowMs()) {
            expiresAtMs = Math.min(newExpiresAtMs, clock.nowMs() + MAX_TTL_MS);
        }
    }

    /**
     * 若当前已超时则立即销毁全部内存态凭证并切回 STOPPED。
     *
     * @return true 表示刚刚触发了超时销毁
     */
    public synchronized boolean expireIfNeeded() {
        return expireIfNeededLocked();
    }

    private boolean expireIfNeededLocked() {
        if (state != State.STOPPED && expiresAtMs > 0L && clock.nowMs() >= expiresAtMs) {
            clearLocked();
            return true;
        }
        return false;
    }

    /**
     * 彻底清空当前会话（断开/停止/注销）。
     */
    public synchronized void clear() {
        clearLocked();
    }

    private void clearLocked() {
        if (currentPairCode != null) {
            rememberConsumedCode(currentPairCode);
            currentPairCode = null;
        }
        sessionId = null;
        sessionToken = null;
        peerName = "";
        peerAddr = "";
        transportMode = "";
        expiresAtMs = 0L;
        failedAttempts = 0;
        state = State.STOPPED;
    }

    public synchronized Snapshot snapshot() {
        expireIfNeededLocked();
        long now = clock.nowMs();
        long remainingMs = (state == State.STOPPED || expiresAtMs <= now)
                ? 0L : (expiresAtMs - now);
        return new Snapshot(
                state,
                currentPairCode,
                currentPairCode == null ? "" : formatCodeDisplay(currentPairCode),
                sessionId == null ? "" : sessionId,
                peerName,
                peerAddr,
                transportMode,
                expiresAtMs,
                remainingMs,
                failedAttempts);
    }

    public synchronized State getState() {
        expireIfNeededLocked();
        return state;
    }

    public synchronized String getCurrentPairCodeRaw() {
        expireIfNeededLocked();
        return currentPairCode;
    }

    public synchronized String getCurrentPairCodeDisplay() {
        expireIfNeededLocked();
        return currentPairCode == null ? "" : formatCodeDisplay(currentPairCode);
    }

    public synchronized long getExpiresAtMs() {
        expireIfNeededLocked();
        return expiresAtMs;
    }

    public synchronized int getRemainingSeconds() {
        expireIfNeededLocked();
        if (state == State.STOPPED) {
            return 0;
        }
        long diff = expiresAtMs - clock.nowMs();
        return diff <= 0L ? 0 : (int) Math.min(Integer.MAX_VALUE, (diff + 999L) / 1000L);
    }

    public static String normalizeCode(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '-' || c == '_' || Character.isWhitespace(c)) {
                continue;
            }
            sb.append(Character.toUpperCase(c));
        }
        return sb.toString();
    }

    public static String formatCodeDisplay(String raw) {
        String norm = normalizeCode(raw);
        if (norm.length() == CODE_LENGTH) {
            return norm.substring(0, 4) + "-" + norm.substring(4);
        }
        return norm;
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    private String generateUniqueCode() {
        for (int attempt = 0; attempt < 32; attempt++) {
            StringBuilder sb = new StringBuilder(CODE_LENGTH);
            for (int i = 0; i < CODE_LENGTH; i++) {
                sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
            }
            String candidate = sb.toString();
            if (!consumedCodes.contains(candidate) && !candidate.equals(currentPairCode)) {
                return candidate;
            }
        }
        StringBuilder sb = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) {
            sb.append(CODE_ALPHABET.charAt(random.nextInt(CODE_ALPHABET.length())));
        }
        return sb.toString();
    }

    private String randomHex(int numBytes) {
        byte[] bytes = new byte[numBytes];
        random.nextBytes(bytes);
        char[] out = new char[numBytes * 2];
        for (int i = 0; i < numBytes; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0F];
        }
        return new String(out);
    }

    private void rememberConsumedCode(String code) {
        if (code == null || code.isEmpty()) {
            return;
        }
        consumedCodes.add(code);
        while (consumedCodes.size() > MAX_CONSUMED_HISTORY) {
            Iterator<String> it = consumedCodes.iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
    }

    private static long clampTtl(long ttlMs) {
        if (ttlMs < MIN_TTL_MS) {
            return MIN_TTL_MS;
        }
        if (ttlMs > MAX_TTL_MS) {
            return MAX_TTL_MS;
        }
        return ttlMs;
    }

    public static final class Snapshot {
        public final State state;
        public final String pairCodeRaw;
        public final String pairCodeDisplay;
        public final String sessionId;
        public final String peerName;
        public final String peerAddr;
        public final String transportMode;
        public final long expiresAtMs;
        public final long remainingMs;
        public final int failedAttempts;

        Snapshot(State state, String pairCodeRaw, String pairCodeDisplay, String sessionId,
                 String peerName, String peerAddr, String transportMode,
                 long expiresAtMs, long remainingMs, int failedAttempts) {
            this.state = state;
            this.pairCodeRaw = pairCodeRaw;
            this.pairCodeDisplay = pairCodeDisplay;
            this.sessionId = sessionId;
            this.peerName = peerName;
            this.peerAddr = peerAddr;
            this.transportMode = transportMode;
            this.expiresAtMs = expiresAtMs;
            this.remainingMs = remainingMs;
            this.failedAttempts = failedAttempts;
        }

        public String stateName() {
            switch (state) {
                case WAITING_PAIR:
                    return "waiting_pair";
                case PAIRED:
                    return "paired";
                case STOPPED:
                default:
                    return "stopped";
            }
        }

        public String formatRemainingMmSs() {
            long totalSec = Math.max(0L, (remainingMs + 999L) / 1000L);
            long min = totalSec / 60L;
            long sec = totalSec % 60L;
            return String.format(Locale.US, "%02d:%02d", min, sec);
        }
    }

    public static final class ClaimResult {
        public final boolean ok;
        public final int httpStatus;
        public final String errorCode;
        public final String errorMessage;
        public final String sessionId;
        public final String sessionToken;
        public final long expiresAtMs;

        private ClaimResult(boolean ok, int httpStatus, String errorCode, String errorMessage,
                            String sessionId, String sessionToken, long expiresAtMs) {
            this.ok = ok;
            this.httpStatus = httpStatus;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
            this.sessionId = sessionId;
            this.sessionToken = sessionToken;
            this.expiresAtMs = expiresAtMs;
        }

        public static ClaimResult success(String sessionId, String sessionToken, long expiresAtMs) {
            return new ClaimResult(true, 200, "", "", sessionId, sessionToken, expiresAtMs);
        }

        public static ClaimResult failure(String errorCode, int httpStatus, String errorMessage) {
            return new ClaimResult(false, httpStatus, errorCode, errorMessage, "", "", 0L);
        }
    }
}
