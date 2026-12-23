package com.uestcit.download.remote.adb;

import android.content.Context;

import com.uestcit.download.remote.CapabilityConsentController;
import com.uestcit.download.remote.ShellBridge;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 双引擎命令执行器（实现 {@link ShellBridge}）：
 * - {@code system_sh}：UID 1000 进程直跑 /system/bin/sh
 * - {@code local_adbd}：UID 2000 经环回 127.0.0.1:5555 adbd 执行（规避 system_app SELinux 限制）
 * - {@code auto}：5555 可用时优先 local_adbd，失败自动回退 system_sh；支持自动开启无线 ADB
 * - 结构化 logcat 采集
 */
public final class DualCommandExecutor implements ShellBridge {

    public static final String ENGINE_AUTO = "auto";
    public static final String ENGINE_SYSTEM_SH = "system_sh";
    public static final String ENGINE_LOCAL_ADBD = "local_adbd";

    private static final int DEFAULT_MAX_OUTPUT_BYTES = 256 * 1024;
    private static final long DEFAULT_TIMEOUT_MS = 15_000L;
    private static final int MAX_BINARY_BYTES = 32 * 1024 * 1024;

    public interface PeerNameProvider {
        String getPeerName();
    }

    private final Context context;
    private final WirelessAdbHelper wirelessAdb;
    private final AdbKeyManager keyManager;
    private final LocalAdbClient localAdbClient;
    private volatile CapabilityConsentController capabilityConsent;
    private volatile PeerNameProvider peerNameProvider;

    public DualCommandExecutor(Context context, WirelessAdbHelper wirelessAdb, AdbKeyManager keyManager) {
        this.context = context.getApplicationContext();
        this.wirelessAdb = wirelessAdb;
        this.keyManager = keyManager;
        this.localAdbClient = new LocalAdbClient(keyManager);
    }

    /** 由 RemoteMcpService 注入：自动开无线 ADB 前先走车机授权弹窗。 */
    public void setCapabilityConsent(CapabilityConsentController consent, PeerNameProvider peerNameProvider) {
        this.capabilityConsent = consent;
        this.peerNameProvider = peerNameProvider;
    }

    public LocalAdbClient getLocalAdbClient() {
        return localAdbClient;
    }

    @Override
    public JSONObject exec(String command, String engine, long timeoutMs,
                           int maxOutputBytes, boolean autoEnableAdb) throws Exception {
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("command 不能为空");
        }
        String mode = (engine == null || engine.trim().isEmpty())
                ? ENGINE_AUTO
                : engine.trim().toLowerCase(Locale.US);
        long timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(1000L, Math.min(120_000L, timeoutMs));
        int maxBytes = maxOutputBytes <= 0 ? DEFAULT_MAX_OUTPUT_BYTES
                : Math.max(4096, Math.min(4 * 1024 * 1024, maxOutputBytes));

        long startMs = System.currentTimeMillis();

        if (ENGINE_SYSTEM_SH.equals(mode)) {
            return execSystemSh(command, timeout, maxBytes, startMs, null);
        }

        if (ENGINE_LOCAL_ADBD.equals(mode)) {
            ensureLocalAdbIfRequested(autoEnableAdb);
            return execLocalAdbd(command, timeout, maxBytes, startMs);
        }

        // auto 模式：优先 5555 环回 adbd（若已监听或允许自动开启），失败自动回退 system_sh
        String fallbackReason = null;
        boolean portOpen = WirelessAdbHelper.isPort5555Open();
        if (!portOpen && autoEnableAdb) {
            ensureLocalAdbIfRequested(true);
            portOpen = WirelessAdbHelper.isPort5555Open();
        }
        if (portOpen) {
            try {
                return execLocalAdbd(command, timeout, maxBytes, startMs);
            } catch (Exception adbErr) {
                fallbackReason = "local_adbd_failed: " + WirelessAdbHelper.describeThrowable(adbErr);
            }
        }
        return execSystemSh(command, timeout, maxBytes, startMs, fallbackReason);
    }

    @Override
    public byte[] execRawBinary(String command, long timeoutMs) throws Exception {
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("command 不能为空");
        }
        long timeout = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : Math.max(1000L, Math.min(120_000L, timeoutMs));

        if (WirelessAdbHelper.isPort5555Open()) {
            try {
                byte[] data = localAdbClient.execRawBinary(command, timeout);
                if (data != null && data.length > 0) {
                    return data;
                }
            } catch (Exception ignored) {
                // 回落 system_sh
            }
        }
        return execSystemShRawBinary(command, timeout);
    }

    /**
     * 结构化 logcat 采集（防命令注入，Java 侧做 grep 过滤）。
     */
    public JSONObject logcat(JSONObject params) throws Exception {
        JSONObject p = params == null ? new JSONObject() : params;
        int lines = Math.max(1, Math.min(2000, p.optInt("lines", 200)));
        String buffer = p.optString("buffer", "main").trim().toLowerCase(Locale.US);
        String tagFilter = p.optString("filter", p.optString("tag", "")).trim();
        String grep = p.optString("grep", "").trim();
        String engine = p.optString("engine", ENGINE_AUTO);
        long timeoutMs = p.optLong("timeoutMs", p.optLong("timeout_ms", 12_000L));
        boolean clear = p.optBoolean("clear", false);

        if (!isValidBuffer(buffer)) {
            buffer = "main";
        }

        if (clear) {
            return exec("/system/bin/logcat -b " + buffer + " -c", engine, timeoutMs, 16384, false);
        }

        StringBuilder cmd = new StringBuilder("/system/bin/logcat -d -v threadtime -b ")
                .append(buffer)
                .append(" -t ")
                .append(lines);
        if (!tagFilter.isEmpty()) {
            // 只允许安全的 logcat filterSpec 字符
            String safeFilter = tagFilter.replaceAll("[^a-zA-Z0-9_.*:\\s\\-]", "");
            if (!safeFilter.isEmpty()) {
                cmd.append(" ").append(safeFilter);
            }
        }

        JSONObject raw = exec(cmd.toString(), engine, timeoutMs, 1024 * 1024, false);
        String stdout = raw.optString("stdout", "");
        String[] split = stdout.isEmpty() ? new String[0] : stdout.split("\\r?\\n");
        List<String> matched = new ArrayList<>();
        String grepLower = grep.toLowerCase(Locale.US);
        for (String line : split) {
            if (grep.isEmpty() || line.toLowerCase(Locale.US).contains(grepLower)) {
                matched.add(line);
            }
        }

        JSONObject out = new JSONObject();
        out.put("ok", raw.optBoolean("ok", true));
        out.put("engineUsed", raw.optString("engineUsed", ""));
        out.put("exitCode", raw.optInt("exitCode", 0));
        out.put("buffer", buffer);
        out.put("lineCount", matched.size());
        out.put("truncated", raw.optBoolean("truncated", false));
        out.put("elapsedMs", raw.optLong("elapsedMs", 0L));
        if (p.optBoolean("asArray", false)) {
            JSONArray arr = new JSONArray();
            for (String line : matched) {
                arr.put(line);
            }
            out.put("lines", arr);
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < matched.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(matched.get(i));
            }
            out.put("stdout", sb.toString());
        }
        String stderr = raw.optString("stderr", "");
        if (!stderr.isEmpty()) {
            out.put("stderr", stderr);
        }
        return out;
    }

    private void ensureLocalAdbIfRequested(boolean autoEnableAdb) {
        if (!autoEnableAdb) {
            return;
        }
        if (!WirelessAdbHelper.isPort5555Open()) {
            CapabilityConsentController consent = this.capabilityConsent;
            if (consent != null) {
                String peer = "";
                PeerNameProvider provider = this.peerNameProvider;
                if (provider != null) {
                    try {
                        peer = provider.getPeerName();
                    } catch (Throwable ignored) {
                        // ignore
                    }
                }
                consent.requireConsent(CapabilityConsentController.Kind.WIRELESS_ADB, peer);
            }
            wirelessAdb.enableWireless();
        }
        if (!keyManager.isKeyInAdbKeysFile()) {
            keyManager.authorizeLocalKey();
        }
    }

    private JSONObject execLocalAdbd(String command, long timeoutMs, int maxBytes, long startMs)
            throws Exception {
        LocalAdbClient.ShellResult res = localAdbClient.execShell(command, timeoutMs, maxBytes);
        JSONObject out = new JSONObject();
        out.put("ok", res.exitCode == 0);
        out.put("engineUsed", ENGINE_LOCAL_ADBD);
        out.put("protocolMode", res.protocolMode);
        out.put("exitCode", res.exitCode);
        out.put("stdout", res.stdout);
        out.put("stderr", res.stderr);
        out.put("truncated", res.truncated);
        out.put("elapsedMs", System.currentTimeMillis() - startMs);
        return out;
    }

    private JSONObject execSystemSh(String command, long timeoutMs, int maxBytes,
                                    long startMs, String fallbackReason) throws Exception {
        Process process = new ProcessBuilder("/system/bin/sh", "-c", command).start();
        final ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream(4096);
        final ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream(1024);
        final AtomicBoolean truncated = new AtomicBoolean(false);

        Thread outThread = startDrainThread(process.getInputStream(), stdoutBuf, maxBytes, truncated, "sh-out");
        Thread errThread = startDrainThread(process.getErrorStream(), stderrBuf, maxBytes / 2, truncated, "sh-err");

        boolean finished;
        try {
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
            }
            outThread.join(1500L);
            errThread.join(1500L);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }

        int exitCode = finished ? process.exitValue() : -1;
        JSONObject out = new JSONObject();
        out.put("ok", finished && exitCode == 0);
        out.put("engineUsed", ENGINE_SYSTEM_SH);
        out.put("exitCode", exitCode);
        out.put("timedOut", !finished);
        out.put("stdout", new String(stdoutBuf.toByteArray(), StandardCharsets.UTF_8));
        out.put("stderr", new String(stderrBuf.toByteArray(), StandardCharsets.UTF_8));
        out.put("truncated", truncated.get());
        out.put("elapsedMs", System.currentTimeMillis() - startMs);
        if (fallbackReason != null) {
            out.put("fallbackFrom", fallbackReason);
        }
        return out;
    }

    private byte[] execSystemShRawBinary(String command, long timeoutMs) throws Exception {
        Process process = new ProcessBuilder("/system/bin/sh", "-c", command).start();
        final ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream(65536);
        final ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream(1024);
        final AtomicBoolean truncated = new AtomicBoolean(false);

        Thread outThread = startDrainThread(process.getInputStream(), stdoutBuf, MAX_BINARY_BYTES, truncated, "sh-bin-out");
        Thread errThread = startDrainThread(process.getErrorStream(), stderrBuf, 65536, truncated, "sh-bin-err");

        boolean finished;
        try {
            finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                throw new IOException("system_sh binary command timed out");
            }
            outThread.join(2000L);
            errThread.join(1000L);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        byte[] bytes = stdoutBuf.toByteArray();
        if (bytes.length == 0 && process.exitValue() != 0) {
            String err = new String(stderrBuf.toByteArray(), StandardCharsets.UTF_8).trim();
            throw new IOException("system_sh failed (exit=" + process.exitValue() + "): " + err);
        }
        return bytes;
    }

    private static Thread startDrainThread(final InputStream in,
                                           final ByteArrayOutputStream sink,
                                           final int limitBytes,
                                           final AtomicBoolean truncated,
                                           String name) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] buf = new byte[8192];
                try {
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        int remain = limitBytes - sink.size();
                        if (remain > 0) {
                            int take = Math.min(remain, n);
                            sink.write(buf, 0, take);
                            if (take < n) {
                                truncated.set(true);
                            }
                        } else {
                            truncated.set(true);
                        }
                    }
                } catch (IOException ignored) {
                    // process closed
                }
            }
        }, name);
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static boolean isValidBuffer(String buffer) {
        return "main".equals(buffer)
                || "system".equals(buffer)
                || "radio".equals(buffer)
                || "events".equals(buffer)
                || "crash".equals(buffer)
                || "all".equals(buffer)
                || "default".equals(buffer);
    }
}
