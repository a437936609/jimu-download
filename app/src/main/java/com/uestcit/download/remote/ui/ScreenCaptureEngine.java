package com.uestcit.download.remote.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;

import com.uestcit.download.remote.ShellBridge;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 车机端画面采集引擎。
 * <p>
 * 主路径优先反射 820A Android 9 实测签名
 * {@code SurfaceControl.screenshot(Rect, int, int, int)}（副屏 {@code displayId > 0} 时尝试
 * {@code getBuiltInDisplay(displayId)} + {@code ImageReader} +
 * {@code screenshot(IBinder, Surface, int, int)}）；失败自动降级到
 * {@link ShellBridge#execRawBinary(String, long)} 执行 {@code screencap -p}。
 */
public class ScreenCaptureEngine {

    private static final long SCREENCAP_TIMEOUT_MS = 10_000L;
    private static final byte[] PNG_MAGIC = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private final Context context;
    private final ShellBridge shell;

    public ScreenCaptureEngine(Context context, ShellBridge shell) {
        this.context = context.getApplicationContext();
        this.shell = shell;
    }

    /**
     * 采集车机画面并返回带 Base64 图像数据与元信息的 JSON。
     */
    public JSONObject capture(JSONObject params) throws Exception {
        CaptureResult r = captureInternal(params);
        JSONObject out = new JSONObject();
        out.put("mime", r.mime);
        out.put("format", r.format);
        out.put("dataBase64", Base64.encodeToString(r.bytes, Base64.NO_WRAP));
        out.put("width", r.width);
        out.put("height", r.height);
        out.put("origWidth", r.origWidth);
        out.put("origHeight", r.origHeight);
        out.put("displayId", r.displayId);
        out.put("capturePath", r.capturePath);
        out.put("elapsedMs", r.elapsedMs);
        return out;
    }

    /**
     * 直接输出编码后的原始图像字节流（供 LAN {@code GET /screenshot}）。
     */
    public byte[] captureBytes(JSONObject params, String[] outMime) throws Exception {
        CaptureResult r = captureInternal(params);
        if (outMime != null && outMime.length > 0) {
            outMime[0] = r.mime;
        }
        return r.bytes;
    }

    private CaptureResult captureInternal(JSONObject params) throws Exception {
        long t0 = SystemClock.elapsedRealtime();
        JSONObject p = params != null ? params : new JSONObject();

        double scale = clampDouble(p.optDouble("scale", 0.5), 0.1, 1.0);
        String rawFmt = p.optString("format", "jpeg").trim().toLowerCase(Locale.US);
        String format = ("png".equals(rawFmt)) ? "png" : "jpeg";
        String mime = "png".equals(format) ? "image/png" : "image/jpeg";
        int quality = clampInt(p.optInt("quality", 75), 10, 100);
        int displayId = p.has("displayId") ? p.optInt("displayId", 0)
                : p.optInt("display_id", 0);
        String method = p.optString("method", "auto").trim().toLowerCase(Locale.US);
        if (method.isEmpty()) {
            method = "auto";
        }

        DisplayInfo info = resolveDisplayInfo(displayId);
        int targetW = Math.max(1, (int) Math.round(info.width * scale));
        int targetH = Math.max(1, (int) Math.round(info.height * scale));

        Bitmap bitmap = null;
        String capturePath = null;
        StringBuilder errors = new StringBuilder();

        try {
            switch (method) {
                case "surface_control":
                    bitmap = captureViaSurfaceControl(displayId, targetW, targetH, info, errors);
                    capturePath = "surface_control";
                    break;
                case "local_adbd":
                    bitmap = captureViaShellBridge(displayId, errors);
                    capturePath = "local_adbd";
                    break;
                case "system_sh":
                    bitmap = captureViaSystemSh(displayId, errors);
                    capturePath = "system_sh";
                    break;
                case "auto":
                default:
                    bitmap = captureViaSurfaceControl(displayId, targetW, targetH, info, errors);
                    if (bitmap != null) {
                        capturePath = "surface_control";
                    } else {
                        bitmap = captureViaShellBridge(displayId, errors);
                        if (bitmap != null) {
                            capturePath = "local_adbd";
                        } else {
                            bitmap = captureViaSystemSh(displayId, errors);
                            if (bitmap != null) {
                                capturePath = "system_sh";
                            }
                        }
                    }
                    break;
            }

            if (bitmap == null) {
                throw new IllegalStateException(
                        "Screen capture failed (method=" + method + "): " + errors);
            }

            bitmap = ensureSoftwareBitmap(bitmap);

            int origW = info.width;
            int origH = info.height;
            if (!"surface_control".equals(capturePath)) {
                origW = bitmap.getWidth();
                origH = bitmap.getHeight();
                targetW = Math.max(1, (int) Math.round(origW * scale));
                targetH = Math.max(1, (int) Math.round(origH * scale));
            }

            if (Math.abs(bitmap.getWidth() - targetW) > 2
                    || Math.abs(bitmap.getHeight() - targetH) > 2) {
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true);
                if (scaled != bitmap) {
                    bitmap.recycle();
                    bitmap = scaled;
                }
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);
            Bitmap.CompressFormat compressFormat = "png".equals(format)
                    ? Bitmap.CompressFormat.PNG
                    : Bitmap.CompressFormat.JPEG;
            if (!bitmap.compress(compressFormat, quality, baos)) {
                throw new IllegalStateException("Bitmap.compress failed for format=" + format);
            }

            CaptureResult res = new CaptureResult();
            res.bytes = baos.toByteArray();
            res.mime = mime;
            res.format = format;
            res.width = bitmap.getWidth();
            res.height = bitmap.getHeight();
            res.origWidth = origW;
            res.origHeight = origH;
            res.displayId = displayId;
            res.capturePath = capturePath;
            res.elapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - t0);
            return res;
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private Bitmap captureViaSurfaceControl(int displayId, int targetW, int targetH,
                                            DisplayInfo info, StringBuilder errors) {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl");
            if (displayId > 0) {
                Bitmap multi = captureSecondaryDisplay(sc, displayId, targetW, targetH, errors);
                if (multi != null) {
                    return multi;
                }
            }

            // Android 9 (API 28) 820A 实测主签名：screenshot(Rect sourceCrop, int width, int height, int rotation)
            try {
                Method m = sc.getMethod("screenshot",
                        Rect.class, int.class, int.class, int.class);
                Object r = m.invoke(null, new Rect(), targetW, targetH, info.rotation);
                if (r instanceof Bitmap) {
                    return (Bitmap) r;
                }
                errors.append("SurfaceControl.screenshot(Rect,w,h,rot)=null; ");
            } catch (NoSuchMethodException ignored) {
                // 尝试旧版签名
            } catch (Throwable t) {
                errors.append("SurfaceControl.screenshot(Rect,w,h,rot): ")
                        .append(shortError(t)).append("; ");
            }

            // Android 8.1 (API 27) 签名：screenshot(int width, int height)
            try {
                Method m = sc.getMethod("screenshot", int.class, int.class);
                Object r = m.invoke(null, targetW, targetH);
                if (r instanceof Bitmap) {
                    return (Bitmap) r;
                }
                errors.append("SurfaceControl.screenshot(w,h)=null; ");
            } catch (NoSuchMethodException ignored) {
                // ignore
            } catch (Throwable t) {
                errors.append("SurfaceControl.screenshot(w,h): ")
                        .append(shortError(t)).append("; ");
            }

            // 备用全参签名：screenshot(Rect, int, int, int, int, boolean, int)
            try {
                Method m = sc.getMethod("screenshot",
                        Rect.class, int.class, int.class, int.class, int.class,
                        boolean.class, int.class);
                Object r = m.invoke(null, new Rect(), targetW, targetH,
                        0, Integer.MAX_VALUE, false, info.rotation);
                if (r instanceof Bitmap) {
                    return (Bitmap) r;
                }
            } catch (Throwable t) {
                errors.append("SurfaceControl.screenshot(7-arg): ")
                        .append(shortError(t)).append("; ");
            }
        } catch (Throwable t) {
            errors.append("SurfaceControl unavailable: ").append(shortError(t)).append("; ");
        }
        return null;
    }

    private Bitmap captureSecondaryDisplay(Class<?> sc, int displayId,
                                           int targetW, int targetH, StringBuilder errors) {
        ImageReader reader = null;
        Image image = null;
        try {
            Method getBuiltIn = sc.getMethod("getBuiltInDisplay", int.class);
            IBinder token = (IBinder) getBuiltIn.invoke(null, displayId);
            if (token == null) {
                errors.append("getBuiltInDisplay(").append(displayId).append(")=null; ");
                return null;
            }
            reader = ImageReader.newInstance(targetW, targetH, PixelFormat.RGBA_8888, 2);
            Surface surface = reader.getSurface();

            boolean invoked = false;
            try {
                Method m = sc.getMethod("screenshot",
                        IBinder.class, Surface.class, int.class, int.class);
                m.invoke(null, token, surface, targetW, targetH);
                invoked = true;
            } catch (NoSuchMethodException e) {
                // 尝试 5/6 参变体 screenshot(IBinder, Surface, Rect, int, int, boolean)
                try {
                    Method m = sc.getMethod("screenshot",
                            IBinder.class, Surface.class, Rect.class, int.class, int.class,
                            boolean.class);
                    m.invoke(null, token, surface, new Rect(), targetW, targetH, false);
                    invoked = true;
                } catch (Throwable inner) {
                    errors.append("screenshot(IBinder,Surface) missing: ")
                            .append(shortError(inner)).append("; ");
                }
            }
            if (!invoked) {
                return null;
            }

            long deadline = SystemClock.elapsedRealtime() + 500L;
            while (image == null && SystemClock.elapsedRealtime() < deadline) {
                image = reader.acquireLatestImage();
                if (image == null) {
                    SystemClock.sleep(15L);
                }
            }
            if (image == null) {
                errors.append("ImageReader acquireLatestImage=null; ");
                return null;
            }

            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length == 0) {
                return null;
            }
            ByteBuffer buffer = planes[0].getBuffer();
            int pixelStride = planes[0].getPixelStride();
            int rowStride = planes[0].getRowStride();
            int rowPadding = rowStride - pixelStride * targetW;
            int paddedWidth = targetW + (pixelStride > 0 ? rowPadding / pixelStride : 0);

            Bitmap raw = Bitmap.createBitmap(paddedWidth, targetH, Bitmap.Config.ARGB_8888);
            raw.copyPixelsFromBuffer(buffer);
            if (paddedWidth != targetW) {
                Bitmap cropped = Bitmap.createBitmap(raw, 0, 0, targetW, targetH);
                raw.recycle();
                return cropped;
            }
            return raw;
        } catch (Throwable t) {
            errors.append("secondaryDisplay(").append(displayId).append("): ")
                    .append(shortError(t)).append("; ");
            return null;
        } finally {
            if (image != null) {
                try {
                    image.close();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    private Bitmap captureViaShellBridge(int displayId, StringBuilder errors) {
        if (shell == null) {
            errors.append("shellBridge=null; ");
            return null;
        }
        String cmd = displayId > 0 ? ("screencap -d " + displayId + " -p") : "screencap -p";
        try {
            byte[] raw = shell.execRawBinary(cmd, SCREENCAP_TIMEOUT_MS);
            Bitmap bmp = decodePngPayload(raw);
            if (bmp != null) {
                return bmp;
            }
            if (displayId > 0) {
                raw = shell.execRawBinary("screencap -p", SCREENCAP_TIMEOUT_MS);
                bmp = decodePngPayload(raw);
                if (bmp != null) {
                    return bmp;
                }
            }
            errors.append("execRawBinary decode null (bytes=")
                    .append(raw == null ? 0 : raw.length).append("); ");
        } catch (Throwable t) {
            errors.append("execRawBinary: ").append(shortError(t)).append("; ");
        }
        return null;
    }

    private Bitmap captureViaSystemSh(int displayId, StringBuilder errors) {
        String cmd = displayId > 0 ? ("screencap -d " + displayId + " -p") : "screencap -p";
        Process proc = null;
        try {
            proc = new ProcessBuilder("/system/bin/sh", "-c", cmd).start();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(256 * 1024);
            final Process p = proc;
            Thread reader = new Thread(() -> {
                try (InputStream in = p.getInputStream()) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                } catch (Throwable ignored) {
                    // ignore
                }
            }, "mcp-screencap-sh");
            reader.start();
            boolean done = proc.waitFor(SCREENCAP_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!done) {
                proc.destroyForcibly();
                errors.append("system_sh screencap timeout; ");
                return null;
            }
            reader.join(1000L);
            byte[] raw = baos.toByteArray();
            Bitmap bmp = decodePngPayload(raw);
            if (bmp == null) {
                errors.append("system_sh decode null (exit=").append(proc.exitValue())
                        .append(", bytes=").append(raw.length).append("); ");
            }
            return bmp;
        } catch (Throwable t) {
            errors.append("system_sh: ").append(shortError(t)).append("; ");
            return null;
        } finally {
            if (proc != null) {
                try {
                    proc.destroy();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    private static Bitmap decodePngPayload(byte[] raw) {
        if (raw == null || raw.length < PNG_MAGIC.length) {
            return null;
        }
        int offset = findPngHeader(raw);
        if (offset >= 0) {
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, offset, raw.length - offset);
            if (bmp != null) {
                return bmp;
            }
        }
        // 回退尝试原始流（非 PNG 格式时）
        return BitmapFactory.decodeByteArray(raw, 0, raw.length);
    }

    private static int findPngHeader(byte[] data) {
        int limit = Math.min(data.length - PNG_MAGIC.length, 512);
        outer:
        for (int i = 0; i <= limit; i++) {
            for (int j = 0; j < PNG_MAGIC.length; j++) {
                if (data[i + j] != PNG_MAGIC[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static Bitmap ensureSoftwareBitmap(Bitmap bmp) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && bmp.getConfig() == Bitmap.Config.HARDWARE) {
            Bitmap soft = bmp.copy(Bitmap.Config.ARGB_8888, false);
            if (soft != null) {
                bmp.recycle();
                return soft;
            }
        }
        return bmp;
    }

    private DisplayInfo resolveDisplayInfo(int displayId) {
        DisplayInfo info = new DisplayInfo();
        try {
            Display display = null;
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                display = dm.getDisplay(displayId);
                if (display == null) {
                    display = dm.getDisplay(Display.DEFAULT_DISPLAY);
                }
            }
            if (display == null) {
                WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) {
                    display = wm.getDefaultDisplay();
                }
            }
            if (display != null) {
                DisplayMetrics metrics = new DisplayMetrics();
                display.getRealMetrics(metrics);
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    info.width = metrics.widthPixels;
                    info.height = metrics.heightPixels;
                }
                info.rotation = display.getRotation();
            }
        } catch (Throwable ignored) {
            // 使用默认车机分辨率 1920x1080
        }
        return info;
    }

    private static double clampDouble(double v, double min, double max) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return min;
        }
        return Math.max(min, Math.min(max, v));
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String shortError(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        String msg = c.getMessage();
        return c.getClass().getSimpleName() + (msg == null || msg.isEmpty() ? "" : (": " + msg));
    }

    private static final class DisplayInfo {
        int width = 1920;
        int height = 1080;
        int rotation = Surface.ROTATION_0;
    }

    private static final class CaptureResult {
        byte[] bytes;
        String mime;
        String format;
        int width;
        int height;
        int origWidth;
        int origHeight;
        int displayId;
        String capturePath;
        long elapsedMs;
    }
}
