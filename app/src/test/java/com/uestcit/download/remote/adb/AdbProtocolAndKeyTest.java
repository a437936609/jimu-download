package com.uestcit.download.remote.adb;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;

import javax.crypto.Cipher;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * ADB 协议与密钥加密单元测试：
 * 覆盖 24 字节小端包头编解码、校验和、shell,v2 跨包拆流、524 字节 AOSP RSAPublicKey 结构与 RSA 签名验签。
 */
public final class AdbProtocolAndKeyTest {

    @Test
    public void testHeaderAndPacketRoundTrip() throws Exception {
        byte[] payload = "host::features=shell_v2,cmd\0".getBytes(StandardCharsets.UTF_8);
        byte[] encoded = AdbProtocol.encodePacket(
                AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, payload);

        assertEquals(AdbProtocol.HEADER_LENGTH + payload.length, encoded.length);

        // 校验 24 字节小端包头各字段
        ByteBuffer hdrBuf = ByteBuffer.wrap(encoded, 0, AdbProtocol.HEADER_LENGTH)
                .order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(AdbProtocol.A_CNXN, hdrBuf.getInt());
        assertEquals(AdbProtocol.A_VERSION, hdrBuf.getInt());
        assertEquals(AdbProtocol.A_MAXDATA, hdrBuf.getInt());
        assertEquals(payload.length, hdrBuf.getInt());
        assertEquals(AdbProtocol.computeChecksum(payload), hdrBuf.getInt());
        assertEquals(AdbProtocol.A_CNXN ^ 0xFFFFFFFF, hdrBuf.getInt());

        // 流式读写 round-trip
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        AdbProtocol.writePacket(baos, AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, payload);
        AdbProtocol.Packet pkt = AdbProtocol.readPacket(
                new ByteArrayInputStream(baos.toByteArray()), true);

        assertEquals(AdbProtocol.A_CNXN, pkt.command());
        assertEquals(AdbProtocol.A_VERSION, pkt.header.arg0);
        assertEquals(AdbProtocol.A_MAXDATA, pkt.header.arg1);
        assertArrayEquals(payload, pkt.payload);
    }

    @Test
    public void testCorruptedMagicAndChecksumRejected() {
        byte[] payload = "hello-adb".getBytes(StandardCharsets.UTF_8);
        byte[] packet = AdbProtocol.encodePacket(AdbProtocol.A_WRTE, 1, 2, payload);

        // 破坏 magic
        byte[] badMagic = packet.clone();
        badMagic[20] ^= 0x01;
        try {
            AdbProtocol.readPacket(new ByteArrayInputStream(badMagic), true);
            fail("Expected IOException for bad magic");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("magic"));
        }

        // 破坏 payload 触发严格校验和失败
        byte[] badPayload = packet.clone();
        badPayload[AdbProtocol.HEADER_LENGTH] ^= 0x01;
        try {
            AdbProtocol.readPacket(new ByteArrayInputStream(badPayload), true);
            fail("Expected IOException for checksum mismatch");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("checksum"));
        }
    }

    @Test
    public void testShellV2DemuxerArbitraryChunkSplitsAndTruncation() {
        byte[] f1 = AdbProtocol.encodeShellV2Frame(
                AdbProtocol.SHELL_V2_STDOUT, "hello ".getBytes(StandardCharsets.UTF_8));
        byte[] f2 = AdbProtocol.encodeShellV2Frame(
                AdbProtocol.SHELL_V2_STDERR, "warn!\n".getBytes(StandardCharsets.UTF_8));
        byte[] f3 = AdbProtocol.encodeShellV2Frame(
                AdbProtocol.SHELL_V2_STDOUT, "车机世界\n".getBytes(StandardCharsets.UTF_8));
        byte[] f4 = AdbProtocol.encodeShellV2Frame(
                AdbProtocol.SHELL_V2_EXIT, new byte[]{42});

        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        combined.write(f1, 0, f1.length);
        combined.write(f2, 0, f2.length);
        combined.write(f3, 0, f3.length);
        combined.write(f4, 0, f4.length);
        byte[] stream = combined.toByteArray();

        // 极端场景：按每次 3 字节切碎喂入，验证帧头/帧体跨包完全无误
        AdbProtocol.ShellV2Demuxer demuxer = new AdbProtocol.ShellV2Demuxer(4096);
        for (int i = 0; i < stream.length; i += 3) {
            int len = Math.min(3, stream.length - i);
            demuxer.feed(stream, i, len);
        }

        assertEquals("hello 车机世界\n", demuxer.getStdoutUtf8());
        assertEquals("warn!\n", demuxer.getStderrUtf8());
        assertEquals(Integer.valueOf(42), demuxer.getExitCode());
        assertFalse(demuxer.isTruncated());

        // 截断上限验证
        AdbProtocol.ShellV2Demuxer capped = new AdbProtocol.ShellV2Demuxer(1024);
        byte[] big = new byte[2048];
        for (int i = 0; i < big.length; i++) {
            big[i] = 'A';
        }
        capped.feed(AdbProtocol.encodeShellV2Frame(AdbProtocol.SHELL_V2_STDOUT, big));
        assertEquals(1024, capped.getStdoutBytes().length);
        assertTrue(capped.isTruncated());
    }

    @Test
    public void testAdb524BytePublicKeyStructAndTokenSignature() throws Exception {
        KeyPair kp = AdbKeyManager.generateRsa2048KeyPair();
        RSAPublicKey pub = (RSAPublicKey) kp.getPublic();

        byte[] struct = AdbKeyManager.encodeAdbPublicKeyStruct(pub);
        assertEquals(AdbKeyManager.ADB_PUBLIC_KEY_STRUCT_BYTES, struct.length);

        ByteBuffer buf = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN);
        int lenWords = buf.getInt();
        int n0inv = buf.getInt();
        byte[] nLe = new byte[AdbKeyManager.ADB_MODULUS_BYTES];
        byte[] rrLe = new byte[AdbKeyManager.ADB_MODULUS_BYTES];
        buf.get(nLe);
        buf.get(rrLe);
        int exponent = buf.getInt();

        assertEquals(64, lenWords);
        assertEquals(pub.getPublicExponent().intValue(), exponent);

        // 还原小端 modulus N 并校验与原始 RSAPublicKey 完全一致
        BigInteger decodedN = fromLittleEndianUnsigned(nLe);
        assertEquals(pub.getModulus(), decodedN);

        // 校验 n0inv 满足 (N[0] * n0inv) ≡ -1 (mod 2^32)
        long n0 = decodedN.mod(BigInteger.ONE.shiftLeft(32)).longValue();
        long n0invUnsigned = n0inv & 0xFFFFFFFFL;
        assertEquals(0xFFFFFFFFL, (n0 * n0invUnsigned) & 0xFFFFFFFFL);

        // 校验 rr == (2^2048)^2 mod N
        BigInteger decodedRr = fromLittleEndianUnsigned(rrLe);
        BigInteger expectedRr = BigInteger.ONE.shiftLeft(4096).mod(pub.getModulus());
        assertEquals(expectedRr, decodedRr);

        // 校验格式化后的公钥字符串 Base64 能无损还原 524 字节
        String pubStr = AdbKeyManager.formatAdbPublicKeyString(pub, "test@car");
        String[] parts = pubStr.split(" ");
        assertEquals(2, parts.length);
        assertEquals("test@car", parts[1]);
        assertArrayEquals(struct, Base64.getDecoder().decode(parts[0]));

        // 校验 20 字节 ADB Token RSA 签名与验签（含 SHA-1 ASN.1 DigestInfo 精确字节还原）
        byte[] token = new byte[20];
        new SecureRandom().nextBytes(token);
        byte[] sig = AdbKeyManager.signAdbToken(kp.getPrivate(), token);
        assertNotNull(sig);
        assertEquals(256, sig.length);
        assertTrue(AdbKeyManager.verifyAdbTokenSignature(pub, token, sig));

        // 篡改 token 后验签必须失败
        byte[] tamperedToken = token.clone();
        tamperedToken[0] ^= 0xFF;
        assertFalse(AdbKeyManager.verifyAdbTokenSignature(pub, tamperedToken, sig));

        // 用公钥直接 RSA PKCS1 解密验证完整 35 字节 SHA-1 ASN.1 DigestInfo + token
        Cipher decryptCipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        decryptCipher.init(Cipher.DECRYPT_MODE, pub);
        byte[] decrypted = decryptCipher.doFinal(sig);
        byte[] expectedDigestInfo = new byte[AdbKeyManager.SHA1_ASN1_PREFIX.length + token.length];
        System.arraycopy(AdbKeyManager.SHA1_ASN1_PREFIX, 0,
                expectedDigestInfo, 0, AdbKeyManager.SHA1_ASN1_PREFIX.length);
        System.arraycopy(token, 0,
                expectedDigestInfo, AdbKeyManager.SHA1_ASN1_PREFIX.length, token.length);
        assertArrayEquals(expectedDigestInfo, decrypted);
    }

    private static BigInteger fromLittleEndianUnsigned(byte[] le) {
        byte[] be = new byte[le.length];
        for (int i = 0; i < le.length; i++) {
            be[i] = le[le.length - 1 - i];
        }
        return new BigInteger(1, be);
    }
}
