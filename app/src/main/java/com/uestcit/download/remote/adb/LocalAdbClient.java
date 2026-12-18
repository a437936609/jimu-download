package com.uestcit.download.remote.adb;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 纯 Java 环回 ADB 客户端（127.0.0.1:5555）：
 * 完整实现 CNXN → AUTH（签名 + 公钥 + UID 1000 自动批准）→ OPEN → WRTE/OKAY/CLSE。
 * 每次调用使用短连接（环回握手 <15ms），彻底规避长连接半开与并发流复用死锁。
 */
public final class LocalAdbClient {

    public static final String DEFAULT_HOST = "127.0.0.1";
    public static final int DEFAULT_PORT = 5555;
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int MAX_BINARY_BYTES = 32 * 1024 * 1024;
    private static final String SHELL_V1_EXIT_MARKER = "__UESTCIT_ADB_EXIT__:";

    private final AdbKeyManager keyManager;
    private final String host;
    private final int port;
    private final AtomicInteger localIdSeq = new AtomicInteger(100);

    public LocalAdbClient(AdbKeyManager keyManager) {
        this(keyManager, DEFAULT_HOST, DEFAULT_PORT);
    }

    public LocalAdbClient(AdbKeyManager keyManager, String host, int port) {
        this.keyManager = keyManager;
        this.host = host;
        this.port = port;
    }

    public static final class ShellResult {
        public final int exitCode;
        public final String stdout;
        public final String stderr;
        public final boolean truncated;
        public final String protocolMode;

        public ShellResult(int exitCode, String stdout, String stderr,
                           boolean truncated, String protocolMode) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.truncated = truncated;
            this.protocolMode = protocolMode;
        }
    }

    private static final class HandshakeInfo {
        final int peerVersion;
        final int maxData;
        final String banner;
        final boolean supportsShellV2;
        final boolean strictChecksum;

        HandshakeInfo(int peerVersion, int maxData, String banner) {
            this.peerVersion = peerVersion;
            this.maxData = Math.max(4096, Math.min(AdbProtocol.A_MAXDATA, maxData));
            this.banner = banner == null ? "" : banner;
            this.supportsShellV2 = this.banner.contains("shell_v2");
            this.strictChecksum = peerVersion < AdbProtocol.A_VERSION_SKIP_CHECKSUM;
        }
    }

    /**
     * 通过环回 adbd 执行 Shell 命令（优先 shell,v2 拆流，兜底 shell: v1）。
     */
    public ShellResult execShell(String command, long timeoutMs, int maxOutputBytes)
            throws Exception {
        long clampedTimeout = Math.max(1000L, Math.min(120_000L, timeoutMs));
        int clampedMaxBytes = Math.max(4096, Math.min(4 * 1024 * 1024, maxOutputBytes));
        long deadlineMs = System.currentTimeMillis() + clampedTimeout;

        try (Socket socket = openConnectedSocket(clampedTimeout)) {
            InputStream in = new BufferedInputStream(socket.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 65536);

            HandshakeInfo hs = performHandshake(socket, in, out, deadlineMs);
            if (hs.supportsShellV2) {
                return runShellV2(socket, in, out, hs, command, clampedMaxBytes, deadlineMs);
            }
            return runShellV1(socket, in, out, hs, command, clampedMaxBytes, deadlineMs);
        }
    }

    /**
     * 通过环回 adbd 的 exec: 通道执行返回原始二进制流的命令（例如 screencap -p）。
     */
    public byte[] execRawBinary(String command, long timeoutMs) throws Exception {
        long clampedTimeout = Math.max(1000L, Math.min(120_000L, timeoutMs));
        long deadlineMs = System.currentTimeMillis() + clampedTimeout;

        try (Socket socket = openConnectedSocket(clampedTimeout)) {
            InputStream in = new BufferedInputStream(socket.getInputStream(), 65536);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 65536);

            HandshakeInfo hs = performHandshake(socket, in, out, deadlineMs);
            int localId = nextLocalId();
            AdbProtocol.writePacket(out, AdbProtocol.A_OPEN, localId, 0,
                    AdbProtocol.buildExecDestination(command));

            int remoteId = awaitOpenOkay(socket, in, hs, localId, deadlineMs);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
            while (true) {
                updateRemainingSoTimeout(socket, deadlineMs);
                AdbProtocol.Packet pkt = AdbProtocol.readPacket(in, hs.strictChecksum);
                int cmd = pkt.command();
                if (cmd == AdbProtocol.A_WRTE && pkt.header.arg1 == localId) {
                    if (baos.size() + pkt.payload.length > MAX_BINARY_BYTES) {
                        throw new IOException("ADB binary response exceeded " + MAX_BINARY_BYTES + " bytes");
                    }
                    baos.write(pkt.payload);
                    AdbProtocol.writePacket(out, AdbProtocol.A_OKAY, localId, remoteId, null);
                } else if (cmd == AdbProtocol.A_CLSE && pkt.header.arg1 == localId) {
                    AdbProtocol.writePacket(out, AdbProtocol.A_CLSE, localId, remoteId, null);
                    break;
                } else if (cmd == AdbProtocol.A_CLSE && pkt.header.arg0 == remoteId) {
                    break;
                }
            }
            return baos.toByteArray();
        }
    }

    /**
     * 测试环回 5555 能否完成 CNXN + AUTH 握手。
     */
    public boolean pingHandshake(long timeoutMs) {
        try (Socket socket = openConnectedSocket(timeoutMs)) {
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 8192);
            performHandshake(socket, in, out, System.currentTimeMillis() + Math.max(1500L, timeoutMs));
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private Socket openConnectedSocket(long timeoutMs) throws IOException {
        Socket socket = new Socket();
        socket.setTcpNoDelay(true);
        int connectMs = (int) Math.min(CONNECT_TIMEOUT_MS, Math.max(500L, timeoutMs));
        socket.connect(new InetSocketAddress(host, port), connectMs);
        socket.setSoTimeout((int) Math.max(1000L, Math.min(Integer.MAX_VALUE, timeoutMs)));
        return socket;
    }

    private HandshakeInfo performHandshake(Socket socket, InputStream in, OutputStream out,
                                           long deadlineMs) throws Exception {
        AdbProtocol.writePacket(out, AdbProtocol.A_CNXN,
                AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, AdbProtocol.buildCnxnBanner());

        boolean sentSignature = false;
        boolean sentPublicKey = false;

        while (true) {
            updateRemainingSoTimeout(socket, deadlineMs);
            AdbProtocol.Packet pkt = AdbProtocol.readPacket(in, false);
            int cmd = pkt.command();
            if (cmd == AdbProtocol.A_CNXN) {
                String banner = new String(pkt.payload, StandardCharsets.UTF_8).replace("\0", "");
                return new HandshakeInfo(pkt.header.arg0, pkt.header.arg1, banner);
            }
            if (cmd == AdbProtocol.A_AUTH && pkt.header.arg0 == AdbProtocol.AUTH_TOKEN) {
                if (!sentSignature) {
                    byte[] signature = keyManager.signToken(pkt.payload);
                    AdbProtocol.writePacket(out, AdbProtocol.A_AUTH,
                            AdbProtocol.AUTH_SIGNATURE, 0, signature);
                    sentSignature = true;
                } else if (!sentPublicKey) {
                    byte[] pubKeyBytes = keyManager.getAdbPublicKeyNullTerminated();
                    AdbProtocol.writePacket(out, AdbProtocol.A_AUTH,
                            AdbProtocol.AUTH_RSAPUBLICKEY, 0, pubKeyBytes);
                    sentPublicKey = true;
                    // adbd 此时已将公钥发给 UsbDebuggingManager；UID 1000 异步自动批准实现免弹窗
                    triggerAsyncAutoApprove();
                } else {
                    throw new IOException("ADB 密钥认证被拒绝（请先执行 authorize_local_key）");
                }
            } else {
                throw new IOException("Unexpected ADB packet during handshake: "
                        + AdbProtocol.commandName(cmd));
            }
        }
    }

    private void triggerAsyncAutoApprove() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(180L);
                    keyManager.allowUsbDebuggingViaBinder();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }, "adb-auto-approve");
        t.setDaemon(true);
        t.start();
    }

    private ShellResult runShellV2(Socket socket, InputStream in, OutputStream out,
                                   HandshakeInfo hs, String command,
                                   int maxOutputBytes, long deadlineMs) throws IOException {
        int localId = nextLocalId();
        AdbProtocol.writePacket(out, AdbProtocol.A_OPEN, localId, 0,
                AdbProtocol.buildShellV2Destination(command));
        int remoteId = awaitOpenOkay(socket, in, hs, localId, deadlineMs);

        AdbProtocol.ShellV2Demuxer demuxer = new AdbProtocol.ShellV2Demuxer(maxOutputBytes);
        while (true) {
            updateRemainingSoTimeout(socket, deadlineMs);
            AdbProtocol.Packet pkt = AdbProtocol.readPacket(in, hs.strictChecksum);
            int cmd = pkt.command();
            if (cmd == AdbProtocol.A_WRTE && pkt.header.arg1 == localId) {
                demuxer.feed(pkt.payload);
                AdbProtocol.writePacket(out, AdbProtocol.A_OKAY, localId, remoteId, null);
            } else if (cmd == AdbProtocol.A_CLSE && pkt.header.arg1 == localId) {
                AdbProtocol.writePacket(out, AdbProtocol.A_CLSE, localId, remoteId, null);
                break;
            } else if (cmd == AdbProtocol.A_CLSE && pkt.header.arg0 == remoteId) {
                break;
            }
        }
        int exitCode = demuxer.getExitCode() != null ? demuxer.getExitCode() : 0;
        return new ShellResult(
                exitCode,
                demuxer.getStdoutUtf8(),
                demuxer.getStderrUtf8(),
                demuxer.isTruncated(),
                "shell_v2");
    }

    private ShellResult runShellV1(Socket socket, InputStream in, OutputStream out,
                                   HandshakeInfo hs, String command,
                                   int maxOutputBytes, long deadlineMs) throws IOException {
        int localId = nextLocalId();
        String wrapped = (command == null ? "" : command)
                + "; printf '\\n" + SHELL_V1_EXIT_MARKER + "%d' $?";
        AdbProtocol.writePacket(out, AdbProtocol.A_OPEN, localId, 0,
                AdbProtocol.buildShellV1Destination(wrapped));
        int remoteId = awaitOpenOkay(socket, in, hs, localId, deadlineMs);

        ByteArrayOutputStream baos = new ByteArrayOutputStream(4096);
        boolean truncated = false;
        while (true) {
            updateRemainingSoTimeout(socket, deadlineMs);
            AdbProtocol.Packet pkt = AdbProtocol.readPacket(in, hs.strictChecksum);
            int cmd = pkt.command();
            if (cmd == AdbProtocol.A_WRTE && pkt.header.arg1 == localId) {
                int avail = maxOutputBytes - baos.size();
                if (avail > 0) {
                    int writeLen = Math.min(avail, pkt.payload.length);
                    baos.write(pkt.payload, 0, writeLen);
                    if (writeLen < pkt.payload.length) {
                        truncated = true;
                    }
                } else {
                    truncated = true;
                }
                AdbProtocol.writePacket(out, AdbProtocol.A_OKAY, localId, remoteId, null);
            } else if (cmd == AdbProtocol.A_CLSE && pkt.header.arg1 == localId) {
                AdbProtocol.writePacket(out, AdbProtocol.A_CLSE, localId, remoteId, null);
                break;
            } else if (cmd == AdbProtocol.A_CLSE && pkt.header.arg0 == remoteId) {
                break;
            }
        }

        String raw = new String(baos.toByteArray(), StandardCharsets.UTF_8);
        int exitCode = 0;
        int markerIdx = raw.lastIndexOf(SHELL_V1_EXIT_MARKER);
        if (markerIdx >= 0) {
            String codePart = raw.substring(markerIdx + SHELL_V1_EXIT_MARKER.length()).trim();
            try {
                exitCode = Integer.parseInt(codePart);
            } catch (NumberFormatException ignored) {
                // ignore
            }
            raw = raw.substring(0, markerIdx);
            if (raw.endsWith("\r\n")) {
                raw = raw.substring(0, raw.length() - 2);
            } else if (raw.endsWith("\n")) {
                raw = raw.substring(0, raw.length() - 1);
            }
        }
        return new ShellResult(exitCode, raw, "", truncated, "shell_v1");
    }

    private int awaitOpenOkay(Socket socket, InputStream in, HandshakeInfo hs,
                              int localId, long deadlineMs) throws IOException {
        while (true) {
            updateRemainingSoTimeout(socket, deadlineMs);
            AdbProtocol.Packet pkt = AdbProtocol.readPacket(in, hs.strictChecksum);
            int cmd = pkt.command();
            if (cmd == AdbProtocol.A_OKAY && pkt.header.arg1 == localId) {
                return pkt.header.arg0;
            }
            if (cmd == AdbProtocol.A_CLSE && pkt.header.arg1 == localId) {
                throw new IOException("ADB stream rejected immediately (CLSE)");
            }
        }
    }

    private static void updateRemainingSoTimeout(Socket socket, long deadlineMs) throws IOException {
        long rem = deadlineMs - System.currentTimeMillis();
        if (rem <= 0L) {
            throw new IOException("ADB command timed out");
        }
        socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, Math.max(200L, rem)));
    }

    private int nextLocalId() {
        int id = localIdSeq.incrementAndGet();
        if (id > 0x3FFFFFFF) {
            localIdSeq.set(100);
            return 101;
        }
        return id;
    }
}
