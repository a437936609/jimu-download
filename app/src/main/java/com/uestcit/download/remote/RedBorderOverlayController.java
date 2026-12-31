package com.uestcit.download.remote;

import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.uestcit.download.perm.SpecialAppOps;

import java.util.Locale;

/**
 * 远程 MCP 已连接态全屏红框警戒控制器（核心安全可视化提醒）：
 * <p>
 * - 展示前调用 {@link SpecialAppOps#setAllowed(String, SpecialAppOps.Kind, boolean)} 自愈悬浮窗权限
 * - 窗口 1（全屏红框 {@link RedBorderView}）：MATCH_PARENT × MATCH_PARENT，TYPE_APPLICATION_OVERLAY，
 *   FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE | FLAG_LAYOUT_IN_SCREEN | FLAG_LAYOUT_NO_LIMITS，
 *   四周 7dp 鲜红实线边框（#FF2D2D）+ 内侧 12dp 柔和红色内发光渐变，触摸 100% 穿透
 * - 窗口 2（顶部居中红色警戒胶囊）：显示「● 远程 MCP 已连接  剩余 mm:ss」+ [日志] + [立即断开]；
 *   FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN，
 *   胶囊内可点，窗外触摸穿透到下层（缺 NOT_TOUCH_MODAL 时 Android 会吞掉窗外触摸，表现为半死机）
 * - 仅在 PAIRED 态展示，所有 WindowManager 操作均严格派发至主线程，彻底防止 Window 泄漏
 */
public final class RedBorderOverlayController {

    public interface Callback {
        void onDisconnectClicked();
    }

    private final Context context;
    private final WindowManager windowManager;
    private final Handler mainHandler;
    private final RemoteAuditLog auditLog;
    private final Callback callback;

    private RedBorderView borderView;
    private LinearLayout pillView;
    private WindowManager.LayoutParams pillLayoutParams;
    private TextView statusLabel;

    private volatile boolean showing = false;
    private volatile long expiresAtMs = 0L;
    private volatile String peerName = "";

    private final Runnable countdownTicker = new Runnable() {
        @Override
        public void run() {
            if (!showing) {
                return;
            }
            updateStatusTextOnMain();
            mainHandler.postDelayed(this, 1000L);
        }
    };

    public RedBorderOverlayController(Context context, RemoteAuditLog auditLog, Callback callback) {
        this.context = context.getApplicationContext();
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.auditLog = auditLog;
        this.callback = callback;
    }

    public boolean isShowing() {
        return showing;
    }

    public void show(final String newPeerName, final long newExpiresAtMs) {
        this.peerName = newPeerName == null ? "" : newPeerName.trim();
        this.expiresAtMs = newExpiresAtMs;
        runOnMain(new Runnable() {
            @Override
            public void run() {
                showOnMain();
            }
        });
    }

    public void updateExpiresAt(final long newExpiresAtMs) {
        this.expiresAtMs = newExpiresAtMs;
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (showing) {
                    updateStatusTextOnMain();
                }
            }
        });
    }

    public void hide() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                hideOnMain();
            }
        });
    }

    private void showOnMain() {
        if (windowManager == null) {
            auditLog.error("overlay", "WindowManager 不可用，无法显示全屏红框");
            return;
        }
        ensureOverlayPermissionSelfHeal();
        if (!Settings.canDrawOverlays(context)) {
            auditLog.warn("overlay", "悬浮窗权限未授予，尝试继续挂载全屏红框");
        }

        if (showing && borderView != null && pillView != null) {
            updateStatusTextOnMain();
            return;
        }

        // 先确保没有残留半挂载窗口
        removeViewsQuietlyOnMain();

        try {
            RedBorderView border = new RedBorderView(context);
            WindowManager.LayoutParams borderParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            borderParams.gravity = Gravity.TOP | Gravity.START;
            if (Build.VERSION.SDK_INT >= 28) {
                borderParams.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            windowManager.addView(border, borderParams);
            borderView = border;

            LinearLayout pill = buildTopWarningPill();
            // 先填入真实状态文本并按 UNSPECIFIED 预测量精确宽度，确保右侧「立即断开」完整无裁切
            updateStatusTextOnMain();
            pill.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            WindowManager.LayoutParams pillParams = new WindowManager.LayoutParams(
                    pill.getMeasuredWidth(),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            pillParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            pillParams.y = dp(8);
            if (Build.VERSION.SDK_INT >= 28) {
                pillParams.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            windowManager.addView(pill, pillParams);
            pillView = pill;
            pillLayoutParams = pillParams;

            showing = true;
            mainHandler.removeCallbacks(countdownTicker);
            mainHandler.postDelayed(countdownTicker, 1000L);
            auditLog.info("overlay", "全屏红框警戒与顶部断开胶囊已显示");
        } catch (Throwable t) {
            removeViewsQuietlyOnMain();
            showing = false;
            auditLog.error("overlay", "挂载全屏红框失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage()));
        }
    }

    private void hideOnMain() {
        mainHandler.removeCallbacks(countdownTicker);
        boolean wasShowing = showing || borderView != null || pillView != null;
        showing = false;
        removeViewsQuietlyOnMain();
        if (wasShowing) {
            auditLog.info("overlay", "全屏红框警戒已撤除");
        }
    }

    private void removeViewsQuietlyOnMain() {
        if (windowManager != null) {
            if (pillView != null) {
                try {
                    windowManager.removeViewImmediate(pillView);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            if (borderView != null) {
                try {
                    windowManager.removeViewImmediate(borderView);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
        pillView = null;
        pillLayoutParams = null;
        borderView = null;
        statusLabel = null;
    }

    private void ensureOverlayPermissionSelfHeal() {
        try {
            if (Settings.canDrawOverlays(context)) {
                return;
            }
            SpecialAppOps appOps = new SpecialAppOps(context);
            String res = appOps.setAllowed(context.getPackageName(), SpecialAppOps.OVERLAY, true);
            auditLog.info("overlay", "自愈悬浮窗权限：" + res);
        } catch (Throwable t) {
            auditLog.warn("overlay", "自愈悬浮窗权限异常：" + t.getMessage());
        }
    }

    private LinearLayout buildTopWarningPill() {
        LinearLayout container = new LinearLayout(context);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);
        container.setPadding(dp(18), dp(8), dp(12), dp(8));

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(26));
        bg.setColor(0xEB991B1B); // 高饱和暗红底，高对比
        bg.setStroke(dp(2), 0xFFFF5252);
        container.setBackground(bg);
        container.setElevation(dp(8));

        TextView label = new TextView(context);
        label.setTextColor(Color.WHITE);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        label.setMaxWidth(dp(460));
        statusLabel = label;
        container.addView(label);

        TextView logBtn = buildPillButton("日志", 0x33FFFFFF, Color.WHITE, dp(14), dp(72));
        logBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent intent = new Intent(context, RemoteMcpActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    context.startActivity(intent);
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        });
        container.addView(logBtn);

        TextView disconnectBtn = buildPillButton("立即断开", 0xFFFFFFFF, 0xFFB91C1C, dp(8), dp(128));
        disconnectBtn.setTypeface(Typeface.DEFAULT_BOLD);
        disconnectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hideOnMain();
                if (callback != null) {
                    callback.onDisconnectClicked();
                }
            }
        });
        container.addView(disconnectBtn);

        return container;
    }

    private TextView buildPillButton(String text, int bgColor, int textColor,
                                     int marginStartPx, int minWidthPx) {
        TextView btn = new TextView(context);
        btn.setText(text);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        btn.setGravity(Gravity.CENTER);
        btn.setSingleLine(true);
        btn.setMinWidth(minWidthPx);
        btn.setPadding(dp(14), dp(6), dp(14), dp(6));

        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setCornerRadius(dp(18));
        shape.setColor(bgColor);
        btn.setBackground(shape);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(marginStartPx);
        btn.setLayoutParams(lp);
        btn.setClickable(true);
        return btn;
    }

    private void updateStatusTextOnMain() {
        if (statusLabel == null) {
            return;
        }
        long remMs = Math.max(0L, expiresAtMs - System.currentTimeMillis());
        long totalSec = (remMs + 999L) / 1000L;
        long mm = totalSec / 60L;
        long ss = totalSec % 60L;
        String shortPeer = peerName;
        if (shortPeer.length() > 14) {
            shortPeer = shortPeer.substring(0, 13) + "…";
        }
        String peerSuffix = shortPeer.isEmpty() ? "" : (" · " + shortPeer);
        statusLabel.setText(String.format(Locale.US,
                "● 远程 MCP 已连接%s  %02d:%02d", peerSuffix, mm, ss));
        if (showing && pillView != null && pillLayoutParams != null && windowManager != null) {
            try {
                pillView.measure(
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                pillLayoutParams.width = pillView.getMeasuredWidth();
                windowManager.updateViewLayout(pillView, pillLayoutParams);
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private void runOnMain(Runnable runnable) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run();
        } else {
            mainHandler.post(runnable);
        }
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    /**
     * 全屏红框自定义视图：四周 7dp #FF2D2D 鲜红实线边框 + 内侧 12dp 柔和红色内发光渐变，零每帧分配。
     */
    private static final class RedBorderView extends View {

        private static final int BORDER_COLOR = 0xFFFF2D2D;
        private static final int GLOW_START_COLOR = 0x88FF2D2D;
        private static final int GLOW_END_COLOR = 0x00FF2D2D;

        private final float borderPx;
        private final float glowPx;
        private final Paint borderPaint;
        private final Paint topGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bottomGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint leftGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rightGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        RedBorderView(Context context) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            this.borderPx = Math.max(2f, 7f * density);
            this.glowPx = Math.max(4f, 12f * density);
            this.borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.borderPaint.setColor(BORDER_COLOR);
            this.borderPaint.setStyle(Paint.Style.FILL);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (w <= 0 || h <= 0) {
                return;
            }
            float b = borderPx;
            float g = glowPx;
            topGlowPaint.setShader(new LinearGradient(
                    0f, b, 0f, b + g, GLOW_START_COLOR, GLOW_END_COLOR, Shader.TileMode.CLAMP));
            bottomGlowPaint.setShader(new LinearGradient(
                    0f, h - b, 0f, h - b - g, GLOW_START_COLOR, GLOW_END_COLOR, Shader.TileMode.CLAMP));
            leftGlowPaint.setShader(new LinearGradient(
                    b, 0f, b + g, 0f, GLOW_START_COLOR, GLOW_END_COLOR, Shader.TileMode.CLAMP));
            rightGlowPaint.setShader(new LinearGradient(
                    w - b, 0f, w - b - g, 0f, GLOW_START_COLOR, GLOW_END_COLOR, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) {
                return;
            }
            float b = borderPx;
            float g = glowPx;

            // 内侧 12dp 柔和红色内发光
            canvas.drawRect(b, b, w - b, b + g, topGlowPaint);
            canvas.drawRect(b, h - b - g, w - b, h - b, bottomGlowPaint);
            canvas.drawRect(b, b, b + g, h - b, leftGlowPaint);
            canvas.drawRect(w - b - g, b, w - b, h - b, rightGlowPaint);

            // 四周 7dp 醒目鲜红实线边框
            canvas.drawRect(0f, 0f, w, b, borderPaint);
            canvas.drawRect(0f, h - b, w, h, borderPaint);
            canvas.drawRect(0f, b, b, h - b, borderPaint);
            canvas.drawRect(w - b, b, w, h - b, borderPaint);
        }
    }
}
