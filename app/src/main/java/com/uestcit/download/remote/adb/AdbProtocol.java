package com.uestcit.download.remote.adb;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/**
 * AOSP ADB TCP 传输层协议编解码（纯 Java，零 Android 依赖便于 JVM 单测）：
 * - 24 字节小端包头（command / arg0 / arg1 / data_length / data_crc32 / magic）
 * - AOSP payload 校验和（无符号 32 位字节累加和，协议规范字段名为 data_crc32）
 * - shell,v2（stdout=1 / stderr=2 / exit=3）跨包安全拆流器
 * - shell: v1 与 exec: 服务目标串构造
 */
public final class AdbProtocol {

    public static final int HEADER_LENGTH = 24;

    public static final int A_SYNC = 0x434e5953; // "SYNC"
    public static final int A_CNXN = 0x4e584e43; // "CNXN"
    public static final int A_AUTH = 0x48545541; // "AUTH"
    public static final int A_OPEN = 0x4e45504f; // "OPEN"
    public static final int A_OKAY = 0x59414b4f; // "OKAY"
    public static final int A_CLSE = 0x45534c43; // "CLSE"
    public static final int A_WRTE = 0x45545257; // "WRTE"

    public static final int A_VERSION = 0x01000000;
    public static final int A_VERSION_SKIP_CHECKSUM = 0x01000001;
    public static final int A_MAXDATA = 256 * 1024;
    public static final int MAX_ACCEPTABLE_PAYLOAD = 16 * 1024 * 1024;

    public static final int AUTH_TOKEN = 1;
    public static final int AUTH_SIGNATURE = 2;
    public static final int AUTH_RSAPUBLICKEY = 3;

    public static final int SHELL_V2_STDIN = 0;
    public static final int SHELL_V2_STDOUT = 1;
    public static final int SHELL_V2_STDERR = 2;
    public static final int SHELL_V2_EXIT = 3;
    public static final int SHELL_V2_CLOSE_STDIN = 4;
    public static final int SHELL_V2_WINDOW_SIZE_CHANGE = 5;

    public static final byte[] EMPTY_BYTES = new byte[0];

    private AdbProtocol() {
    }

    /**
     * AOSP ADB payload 校验和（protocol.txt 字段名 data_crc32，实际实现为字节无符号 32 位和）。
     */
    public static int computeChecksum(byte[] payload) {
        if (payload == null || payload.length == 0) {
            return 0;
        }
        return computeChecksum(payload, 0, payload.length);
    }

    public static int computeChecksum(byte[] payload, int offset, int length) {
        int sum = 0;
        int end = offset + length;
        for (int i = offset; i < end; i++) {
            sum += (payload[i] & 0xFF);
        }
        return sum;
    }

    public static int computeMagic(int command) {
        return command ^ 0xFFFFFFFF;
    }

    public static byte[] encodeHeader(int command, int arg0, int arg1, byte[] payload) {
        int len = payload == null ? 0 : payload.length;
        int checksum = computeChecksum(payload);
        ByteBuffer buf = ByteBuffer.allocate(HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(command);
        buf.putInt(arg0);
        buf.putInt(arg1);
        buf.putInt(len);
        buf.putInt(checksum);
        buf.putInt(computeMagic(command));
        return buf.array();
    }

    public static byte[] encodePacket(int command, int arg0, int arg1, byte[] payload) {
        int len = payload == null ? 0 : payload.length;
        byte[] header = encodeHeader(command, arg0, arg1, payload);
        if (len == 0) {
            return header;
        }
        byte[] packet = new byte[HEADER_LENGTH + len];
        System.arraycopy(header, 0, packet, 0, HEADER_LENGTH);
        System.arraycopy(payload, 0, packet, HEADER_LENGTH, len);
        return packet;
    }

    public static Header decodeHeader(byte[] headerBytes) throws IOException {
        if (headerBytes == null || headerBytes.length < HEADER_LENGTH) {
            throw new IOException("ADB header too short");
        }
        ByteBuffer buf = ByteBuffer.wrap(headerBytes, 0, HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN);
        int command = buf.getInt();
        int arg0 = buf.getInt();
        int arg1 = buf.getInt();
        int dataLength = buf.getInt();
        int dataChecksum = buf.getInt();
        int magic = buf.getInt();
        if (magic != computeMagic(command)) {
            throw new IOException(String.format(
                    "Invalid ADB header magic: cmd=0x%08x magic=0x%08x", command, magic));
        }
        if (dataLength < 0 || dataLength > MAX_ACCEPTABLE_PAYLOAD) {
            throw new IOException("Invalid ADB payload length: " + dataLength);
        }
        return new Header(command, arg0, arg1, dataLength, dataChecksum, magic);
    }

    public static void writePacket(OutputStream out, int command, int arg0, int arg1, byte[] payload)
            throws IOException {
        byte[] header = encodeHeader(command, arg0, arg1, payload);
        out.write(header);
        if (payload != null && payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    public static Packet readPacket(InputStream in, boolean strictChecksum) throws IOException {
        byte[] headerBytes = new byte[HEADER_LENGTH];
        readFully(in, headerBytes, 0, HEADER_LENGTH);
        Header header = decodeHeader(headerBytes);
        byte[] payload;
        if (header.dataLength > 0) {
            payload = new byte[header.dataLength];
            readFully(in, payload, 0, header.dataLength);
            if (strictChecksum && header.dataChecksum != 0) {
                int expected = computeChecksum(payload);
                if (expected != header.dataChecksum) {
                    throw new IOException(String.format(
                            "ADB payload checksum mismatch: expected=0x%08x actual=0x%08x",
                            expected, header.dataChecksum));
                }
            }
        } else {
            payload = EMPTY_BYTES;
        }
        return new Packet(header, payload);
    }

    private static void readFully(InputStream in, byte[] buf, int offset, int len) throws IOException {
        int remaining = len;
        int pos = offset;
        while (remaining > 0) {
            int n = in.read(buf, pos, remaining);
            if (n < 0) {
                throw new EOFException("Unexpected EOF while reading ADB stream");
            }
            pos += n;
            remaining -= n;
        }
    }

    public static byte[] cString(String text) {
        byte[] raw = text == null ? EMPTY_BYTES : text.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[raw.length + 1];
        System.arraycopy(raw, 0, out, 0, raw.length);
        out[raw.length] = 0;
        return out;
    }

    public static byte[] buildCnxnBanner() {
        return cString("host::features=shell_v2,cmd");
    }

    public static byte[] buildShellV2Destination(String command) {
        return cString("shell,v2,TERM=dumb:" + (command == null ? "" : command));
    }

    public static byte[] buildShellV1Destination(String command) {
        return cString("shell:" + (command == null ? "" : command));
    }

    public static byte[] buildExecDestination(String command) {
        return cString("exec:" + (command == null ? "" : command));
    }

    public static String commandName(int command) {
        byte[] b = new byte[]{
                (byte) (command & 0xFF),
                (byte) ((command >>> 8) & 0xFF),
                (byte) ((command >>> 16) & 0xFF),
                (byte) ((command >>> 24) & 0xFF)
        };
        return new String(b, StandardCharsets.US_ASCII);
    }

    public static final class Header {
        public final int command;
        public final int arg0;
        public final int arg1;
        public final int dataLength;
        public final int dataChecksum;
        public final int magic;

        public Header(int command, int arg0, int arg1, int dataLength, int dataChecksum, int magic) {
            this.command = command;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.dataLength = dataLength;
            this.dataChecksum = dataChecksum;
            this.magic = magic;
        }
    }

    public static final class Packet {
        public final Header header;
        public final byte[] payload;

        public Packet(Header header, byte[] payload) {
            this.header = header;
            this.payload = payload == null ? EMPTY_BYTES : payload;
        }

        public int command() {
            return header.command;
        }
    }

    /**
     * shell,v2 帧编码辅助（用于单测或 stdin 发送）。
     */
    public static byte[] encodeShellV2Frame(int id, byte[] data) {
        int len = data == null ? 0 : data.length;
        ByteBuffer buf = ByteBuffer.allocate(5 + len).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) (id & 0xFF));
        buf.putInt(len);
        if (len > 0) {
            buf.put(data);
        }
        return buf.array();
    }

    /**
     * shell,v2 跨包安全拆流器：支持帧头或帧体被任意拆分到多个 ADB WRTE 包中。
     */
    public static final class ShellV2Demuxer {

        private final int maxOutputBytes;
        private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        private final byte[] frameHeaderBuf = new byte[5];

        private int frameHeaderPos = 0;
        private boolean readingPayload = false;
        private int currentId = -1;
        private int currentRemaining = 0;
        private Integer exitCode = null;
        private boolean truncated = false;

        public ShellV2Demuxer(int maxOutputBytes) {
            this.maxOutputBytes = Math.max(1024, maxOutputBytes);
        }

        public void feed(byte[] chunk) {
            if (chunk == null || chunk.length == 0) {
                return;
            }
            feed(chunk, 0, chunk.length);
        }

        public void feed(byte[] chunk, int offset, int length) {
            int pos = offset;
            int end = offset + length;
            while (pos < end) {
                if (!readingPayload) {
                    int need = 5 - frameHeaderPos;
                    int take = Math.min(need, end - pos);
                    System.arraycopy(chunk, pos, frameHeaderBuf, frameHeaderPos, take);
                    frameHeaderPos += take;
                    pos += take;
                    if (frameHeaderPos == 5) {
                        currentId = frameHeaderBuf[0] & 0xFF;
                        currentRemaining = (frameHeaderBuf[1] & 0xFF)
                                | ((frameHeaderBuf[2] & 0xFF) << 8)
                                | ((frameHeaderBuf[3] & 0xFF) << 16)
                                | ((frameHeaderBuf[4] & 0xFF) << 24);
                        frameHeaderPos = 0;
                        if (currentRemaining < 0) {
                            // 防异常负长度导致死循环
                            currentRemaining = 0;
                        }
                        readingPayload = currentRemaining > 0;
                    }
                } else {
                    int take = Math.min(currentRemaining, end - pos);
                    consumeFramePayload(currentId, chunk, pos, take);
                    pos += take;
                    currentRemaining -= take;
                    if (currentRemaining == 0) {
                        readingPayload = false;
                    }
                }
            }
        }

        private void consumeFramePayload(int id, byte[] data, int offset, int len) {
            switch (id) {
                case SHELL_V2_STDOUT:
                    appendLimited(stdout, data, offset, len);
                    break;
                case SHELL_V2_STDERR:
                    appendLimited(stderr, data, offset, len);
                    break;
                case SHELL_V2_EXIT:
                    if (len >= 1) {
                        exitCode = data[offset] & 0xFF;
                    }
                    break;
                default:
                    break;
            }
        }

        private void appendLimited(ByteArrayOutputStream target, byte[] data, int offset, int len) {
            int totalUsed = stdout.size() + stderr.size();
            int avail = maxOutputBytes - totalUsed;
            if (avail <= 0) {
                truncated = true;
                return;
            }
            if (len > avail) {
                target.write(data, offset, avail);
                truncated = true;
            } else {
                target.write(data, offset, len);
            }
        }

        public byte[] getStdoutBytes() {
            return stdout.toByteArray();
        }

        public byte[] getStderrBytes() {
            return stderr.toByteArray();
        }

        public String getStdoutUtf8() {
            return new String(stdout.toByteArray(), StandardCharsets.UTF_8);
        }

        public String getStderrUtf8() {
            return new String(stderr.toByteArray(), StandardCharsets.UTF_8);
        }

        public Integer getExitCode() {
            return exitCode;
        }

        public boolean isTruncated() {
            return truncated;
        }
    }
}
