package com.uestcit.download.remote.adb;

import android.content.Context;
import android.os.IBinder;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import javax.crypto.Cipher;

/**
 * 环回 ADB RSA-2048 密钥管理与 UID 1000 免弹窗预授权：
 * - 持久化 RSA-2048 密钥对
 * - AOSP 524 字节小端 RSAPublicKey 编码（len=64, n0inv, n[64], rr[64], exponent）
 * - 20 字节 AUTH Token + SHA-1 ASN.1 DigestInfo 签名
 * - UID 1000 免弹窗授权：反射 IUsbManager.allowUsbDebugging(true, pubKey) + 兜底写入 /data/misc/adb/adb_keys
 */
public final class AdbKeyManager {

    public static final int ADB_KEY_BITS = 2048;
    public static final int ADB_MODULUS_WORDS = 64;
    public static final int ADB_MODULUS_BYTES = 256;
    public static final int ADB_PUBLIC_KEY_STRUCT_BYTES = 524;

    /** SHA-1 DigestInfo ASN.1 DER 前缀（15 字节），供 ADB 20 字节随机 Token 签名。 */
    public static final byte[] SHA1_ASN1_PREFIX = new byte[]{
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
    };

    private static final String KEY_COMMENT = "uestcit@remote-mcp";
    private static final String FILE_PRIVATE_KEY = "remote_mcp_adb_key.pk8";
    private static final String FILE_PUBLIC_KEY = "remote_mcp_adb_key.x509";
    private static final String ADB_KEYS_PATH = "/data/misc/adb/adb_keys";

    private final Context context;
    private volatile KeyPair cachedKeyPair;

    public AdbKeyManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public boolean hasPersistedKey() {
        File priv = new File(context.getFilesDir(), FILE_PRIVATE_KEY);
        File pub = new File(context.getFilesDir(), FILE_PUBLIC_KEY);
        return priv.isFile() && pub.isFile();
    }

    public synchronized KeyPair getOrCreateKeyPair() throws Exception {
        if (cachedKeyPair != null) {
            return cachedKeyPair;
        }
        File privFile = new File(context.getFilesDir(), FILE_PRIVATE_KEY);
        File pubFile = new File(context.getFilesDir(), FILE_PUBLIC_KEY);
        if (privFile.isFile() && pubFile.isFile()) {
            try {
                byte[] privBytes = readAllBytes(privFile);
                byte[] pubBytes = readAllBytes(pubFile);
                KeyFactory kf = KeyFactory.getInstance("RSA");
                PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(privBytes));
                PublicKey pub = kf.generatePublic(new X509EncodedKeySpec(pubBytes));
                cachedKeyPair = new KeyPair(pub, priv);
                return cachedKeyPair;
            } catch (Exception ignored) {
                // 损坏则重新生成
            }
        }
        KeyPair kp = generateRsa2048KeyPair();
        writeFilePrivate(privFile, kp.getPrivate().getEncoded());
        writeFilePrivate(pubFile, kp.getPublic().getEncoded());
        cachedKeyPair = kp;
        return kp;
    }

    public String getAdbPublicKeyString() throws Exception {
        KeyPair kp = getOrCreateKeyPair();
        return formatAdbPublicKeyString((RSAPublicKey) kp.getPublic(), KEY_COMMENT);
    }

    public byte[] getAdbPublicKeyNullTerminated() throws Exception {
        return AdbProtocol.cString(getAdbPublicKeyString());
    }

    public byte[] signToken(byte[] token) throws Exception {
        KeyPair kp = getOrCreateKeyPair();
        return signAdbToken(kp.getPrivate(), token);
    }

    /**
     * 通过 IUsbManager.allowUsbDebugging(true, pubKey) 执行一次 Binder 调用。
     * 注意：在 Android 9 UsbDebuggingManager 中，当 adbd 正好送出未授权公钥时调用此方法会立即批准并持久化。
     */
    public String allowUsbDebuggingViaBinder() {
        try {
            String pubKey = getAdbPublicKeyString();
            Class<?> smClass = Class.forName("android.os.ServiceManager");
            Method getService = smClass.getMethod("getService", String.class);
            IBinder binder = (IBinder) getService.invoke(null, "usb");
            if (binder == null) {
                return "ServiceManager.getService(\"usb\") 返回 null";
            }
            Class<?> stubClass = Class.forName("android.hardware.usb.IUsbManager$Stub");
            Object usbService = stubClass.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (usbService == null) {
                return "IUsbManager.Stub.asInterface 返回 null";
            }
            Method allowMethod = usbService.getClass().getMethod(
                    "allowUsbDebugging", boolean.class, String.class);
            allowMethod.invoke(usbService, Boolean.TRUE, pubKey);
            return "ok";
        } catch (Throwable t) {
            return "fail: " + WirelessAdbHelper.describeThrowable(t);
        }
    }

    /**
     * 检查本机密钥是否已在 /data/misc/adb/adb_keys 中。
     */
    public boolean isKeyInAdbKeysFile() {
        try {
            String pubKey = getAdbPublicKeyString().trim();
            File file = new File(ADB_KEYS_PATH);
            if (!file.isFile() || !file.canRead()) {
                return false;
            }
            try (BufferedReader br = new BufferedReader(new FileReader(file))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.trim().equals(pubKey)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // ignore
        }
        return false;
    }

    /**
     * UID 1000 免弹窗预授权：
     * 1. 先尝试反射 IUsbManager.allowUsbDebugging(true, pubKey)
     * 2. 再检查/直接追加 /data/misc/adb/adb_keys（UID 1000 即 system 属主）
     */
    public synchronized JSONObject authorizeLocalKey() {
        JSONObject out = new JSONObject();
        try {
            String pubKey = getAdbPublicKeyString();
            String binderResult = allowUsbDebuggingViaBinder();
            boolean inFileBefore = isKeyInAdbKeysFile();
            String fileResult = inFileBefore ? "already_present" : appendToAdbKeysFile(pubKey);
            boolean inFileAfter = isKeyInAdbKeysFile();

            boolean ok = "ok".equals(binderResult)
                    || "already_present".equals(fileResult)
                    || "written".equals(fileResult)
                    || inFileAfter;
            out.put("ok", ok);
            out.put("binderResult", binderResult);
            out.put("fileResult", fileResult);
            out.put("inAdbKeysFile", inFileAfter);
            out.put("keyComment", KEY_COMMENT);
            out.put("message", ok
                    ? "环回 ADB 密钥预授权完成（binder=" + binderResult + ", file=" + fileResult + "）"
                    : "环回 ADB 密钥预授权未完全成功（binder=" + binderResult + ", file=" + fileResult + "）");
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", WirelessAdbHelper.describeThrowable(e));
                out.put("message", "密钥授权异常：" + WirelessAdbHelper.describeThrowable(e));
            } catch (Exception ignored) {
                // ignore
            }
        }
        return out;
    }

    private String appendToAdbKeysFile(String pubKey) {
        File file = new File(ADB_KEYS_PATH);
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                // 不强行创建系统目录失败时忽略
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            boolean existed = file.exists();
            boolean needLeadingNewline = false;
            if (existed && file.length() > 0 && file.canRead()) {
                byte[] existing = readAllBytes(file);
                String text = new String(existing, StandardCharsets.UTF_8);
                for (String line : text.split("\n")) {
                    if (line.trim().equals(pubKey.trim())) {
                        return "already_present";
                    }
                }
                needLeadingNewline = existing[existing.length - 1] != '\n';
            }
            try (FileOutputStream fos = new FileOutputStream(file, true)) {
                if (needLeadingNewline) {
                    fos.write('\n');
                }
                fos.write((pubKey.trim() + "\n").getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            // adbd 以 shell 组读取 0640，尽量确保可读
            try {
                if (!existed) {
                    //noinspection ResultOfMethodCallIgnored
                    file.setReadable(true, false);
                }
            } catch (Throwable ignored) {
                // ignore
            }
            return "written";
        } catch (Throwable t) {
            return "fail: " + WirelessAdbHelper.describeThrowable(t);
        }
    }

    // ==================== 纯 Java 加密与 AOSP 格式编解码（JVM 单测直接覆盖） ====================

    public static KeyPair generateRsa2048KeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(new RSAKeyGenParameterSpec(ADB_KEY_BITS, RSAKeyGenParameterSpec.F4));
        return kpg.generateKeyPair();
    }

    /**
     * 编码为 AOSP 524 字节小端 RSAPublicKey 结构：
     * [0..3]     uint32 len = 64
     * [4..7]     uint32 n0inv = (-1 / N[0]) mod 2^32
     * [8..263]   uint32 n[64]  (little-endian 256 bytes)
     * [264..519] uint32 rr[64] ((2^2048)^2 mod N, little-endian 256 bytes)
     * [520..523] uint32 exponent
     */
    public static byte[] encodeAdbPublicKeyStruct(RSAPublicKey publicKey) {
        BigInteger n = publicKey.getModulus();
        BigInteger e = publicKey.getPublicExponent();
        if (n.bitLength() > ADB_KEY_BITS) {
            throw new IllegalArgumentException("Expected RSA-2048 key, got bits=" + n.bitLength());
        }

        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0 = n.mod(r32);
        BigInteger n0inv = r32.subtract(n0.modInverse(r32));

        // R = 2^2048, RR = R^2 mod N = 2^4096 mod N
        BigInteger rr = BigInteger.ONE.shiftLeft(ADB_KEY_BITS * 2).mod(n);

        ByteBuffer out = ByteBuffer.allocate(ADB_PUBLIC_KEY_STRUCT_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(ADB_MODULUS_WORDS);
        out.putInt(n0inv.intValue());
        out.put(toLittleEndianFixed(n, ADB_MODULUS_BYTES));
        out.put(toLittleEndianFixed(rr, ADB_MODULUS_BYTES));
        out.putInt(e.intValue());
        return out.array();
    }

    public static String formatAdbPublicKeyString(RSAPublicKey publicKey, String comment) {
        byte[] struct = encodeAdbPublicKeyStruct(publicKey);
        String b64 = Base64.getEncoder().encodeToString(struct);
        String tag = (comment == null || comment.trim().isEmpty()) ? KEY_COMMENT : comment.trim();
        return b64 + " " + tag;
    }

    /**
     * 对 ADB AUTH_TOKEN（20 字节）附加 SHA-1 ASN.1 DigestInfo 前缀并用 RSA 私钥签名。
     */
    public static byte[] signAdbToken(PrivateKey privateKey, byte[] token) throws Exception {
        if (token == null || token.length == 0) {
            throw new IllegalArgumentException("ADB auth token is empty");
        }
        byte[] digestInfo = new byte[SHA1_ASN1_PREFIX.length + token.length];
        System.arraycopy(SHA1_ASN1_PREFIX, 0, digestInfo, 0, SHA1_ASN1_PREFIX.length);
        System.arraycopy(token, 0, digestInfo, SHA1_ASN1_PREFIX.length, token.length);
        try {
            Signature sig = Signature.getInstance("NONEwithRSA");
            sig.initSign(privateKey);
            sig.update(digestInfo);
            return sig.sign();
        } catch (Exception fallbackTrigger) {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, privateKey);
            return cipher.doFinal(digestInfo);
        }
    }

    /**
     * 验证由 {@link #signAdbToken} 产生的签名。
     */
    public static boolean verifyAdbTokenSignature(PublicKey publicKey, byte[] token, byte[] signature)
            throws Exception {
        byte[] digestInfo = new byte[SHA1_ASN1_PREFIX.length + token.length];
        System.arraycopy(SHA1_ASN1_PREFIX, 0, digestInfo, 0, SHA1_ASN1_PREFIX.length);
        System.arraycopy(token, 0, digestInfo, SHA1_ASN1_PREFIX.length, token.length);
        try {
            Signature verifier = Signature.getInstance("NONEwithRSA");
            verifier.initVerify(publicKey);
            verifier.update(digestInfo);
            return verifier.verify(signature);
        } catch (Exception fallbackTrigger) {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.DECRYPT_MODE, publicKey);
            byte[] decrypted = cipher.doFinal(signature);
            if (decrypted.length != digestInfo.length) {
                return false;
            }
            int diff = 0;
            for (int i = 0; i < digestInfo.length; i++) {
                diff |= (decrypted[i] ^ digestInfo[i]);
            }
            return diff == 0;
        }
    }

    static byte[] toLittleEndianFixed(BigInteger value, int sizeBytes) {
        byte[] bigEndian = value.toByteArray();
        int srcStart = 0;
        while (srcStart < bigEndian.length && bigEndian[srcStart] == 0) {
            srcStart++;
        }
        int srcLen = bigEndian.length - srcStart;
        if (srcLen > sizeBytes) {
            throw new IllegalArgumentException("BigInteger exceeds " + sizeBytes + " bytes");
        }
        byte[] le = new byte[sizeBytes];
        for (int i = 0; i < srcLen; i++) {
            le[i] = bigEndian[bigEndian.length - 1 - i];
        }
        return le;
    }

    private static byte[] readAllBytes(File file) throws IOException {
        byte[] buf = new byte[(int) file.length()];
        int pos = 0;
        try (FileInputStream fis = new FileInputStream(file)) {
            while (pos < buf.length) {
                int n = fis.read(buf, pos, buf.length - pos);
                if (n < 0) {
                    break;
                }
                pos += n;
            }
        }
        return buf;
    }

    private static void writeFilePrivate(File file, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
            fos.flush();
        }
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setReadable(true, true);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(false, false);
        //noinspection ResultOfMethodCallIgnored
        file.setWritable(true, true);
    }
}
