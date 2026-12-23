package com.uestcit.download.remote;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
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
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.uestcit.download.perm.SpecialAppOps;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * MCP 请求「无线 ADB 5555 / 无障碍 UI 树」时，在车机弹出悬浮授权框，等车主点允许或拒绝。
 * <p>
 * - 已开启的能力跳过弹窗
 * - 本配对会话内点过「允许」的能力不再重复弹（断开会话后清空）
 * - 弹窗走 {@link WindowManager.LayoutParams#TYPE_APPLICATION_OVERLAY}，不依赖 Remote MCP 页面在前台
 */
public final class CapabilityConsentController {

    public static final String ACTION_CONSENT_CHANGED =
            "com.uestcit.download.remote.ACTION_CAPABILITY_CONSENT_CHANGED";

    public static final String EXTRA_KIND = "kind";
    public static final String EXTRA_PENDING = "pending";

    public enum Kind {
        WIRELESS_ADB("wireless_adb", "开启无线 ADB 5555",
                "远程客户端请求开启车机无线 ADB（端口 5555）。\n"
                        + "允许后可通过环回 ADB 执行部分调试命令。\n\n是否授权？"),
        ACCESSIBILITY("accessibility", "开启无障碍 UI 树",
                "远程客户端请求开启无障碍服务以读取界面控件树。\n"
                        + "允许后可抓取 UI 节点并辅助中文输入。\n\n是否授权？");

        public final String id;
        public final String title;
        public final String message;

        Kind(String id, String title, String message) {
            this.id = id;
            this.title = title;
            this.message = message;
        }

        public static Kind fromId(String raw) {
            if (raw == null) {
                return null;
            }
            for (Kind k : values()) {
                if (k.id.equals(raw)) {
                    return k;
                }
            }
            return null;
        }
    }

    public static final class DeniedException extends SecurityException {
        public DeniedException(String message) {
            super(message);
        }
    }

    private static final long DEFAULT_TIMEOUT_MS = 60_000L;

    private final Context context;
    private final WindowManager windowManager;
    private final Handler mainHandler;
    private final RemoteAuditLog auditLog;

    private final Object lock = new Object();
    private final Set<Kind> sessionApproved = EnumSet.noneOf(Kind.class);
    private final Set<Kind> pendingKinds = EnumSet.noneOf(Kind.class);

    private View dialogView;
    private CountDownLatch activeLatch;
    private AtomicReference<Boolean> activeDecision;
    private Kind activeKind;

    public CapabilityConsentController(Context context, RemoteAuditLog auditLog) {
        this.context = context.getApplicationContext();
        this.windowManager = (WindowManager) this.context.getSystemService(Context.WINDOW_SERVICE);
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.auditLog = auditLog;
    }

    public boolean isPending(Kind kind) {
        synchronized (lock) {
            return pendingKinds.contains(kind);
        }
    }

    public boolean isSessionApproved(Kind kind) {
        synchronized (lock) {
            return sessionApproved.contains(kind);
        }
    }

    /** 断开远程会话时清空本会话授权缓存与挂起弹窗。 */
    public void clearSession() {
        synchronized (lock) {
            sessionApproved.clear();
            pendingKinds.clear();
            if (activeLatch != null) {
                if (activeDecision != null) {
                    activeDecision.compareAndSet(null, Boolean.FALSE);
                }
                activeLatch.countDown();
            }
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                dismissDialogOnMain();
            }
        });
        broadcastChanged(null, false);
    }

    /**
     * 阻塞等待车主授权。已会话批准或调用方判定「无需开启」时由调用方自行跳过本方法。
     *
     * @throws DeniedException 拒绝或超时
     */
    public void requireConsent(Kind kind, String peerName) throws DeniedException {
        requireConsent(kind, peerName, DEFAULT_TIMEOUT_MS);
    }

    public void requireConsent(Kind kind, String peerName, long timeoutMs) throws DeniedException {
        if (kind == null) {
            return;
        }
        synchronized (lock) {
            if (sessionApproved.contains(kind)) {
                return;
            }
        }

        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Boolean> decision = new AtomicReference<>(null);
        synchronized (lock) {
            // 若已有同类型或其它弹窗在等，排队：先拒绝旧的再开新的太粗暴；
            // 同会话同时只允许一个授权框，冲突时拒绝后来者快速失败。
            if (activeLatch != null) {
                throw new DeniedException("车机正在等待另一项能力授权，请稍后再请求 "
                        + kind.title);
            }
            activeLatch = latch;
            activeDecision = decision;
            activeKind = kind;
            pendingKinds.add(kind);
        }
        broadcastChanged(kind, true);

        final String peer = (peerName == null || peerName.trim().isEmpty())
                ? "远程客户端" : peerName.trim();
        auditLog.info("consent", "MCP 请求授权：" + kind.title + "（客户端：" + peer + "）");

        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                showDialogOnMain(kind, peer, decision, latch);
            }
        });

        boolean completed;
        try {
            completed = latch.await(Math.max(5_000L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            completed = false;
        }

        Boolean allowed;
        synchronized (lock) {
            allowed = decision.get();
            pendingKinds.remove(kind);
            if (activeLatch == latch) {
                activeLatch = null;
                activeDecision = null;
                activeKind = null;
            }
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                dismissDialogOnMain();
            }
        });
        broadcastChanged(kind, false);

        if (!completed || allowed == null) {
            auditLog.warn("consent", kind.title + " 授权超时未响应");
            throw new DeniedException(kind.title + " 授权超时：请在车机屏幕点「允许」或「拒绝」后重试");
        }
        if (!allowed) {
            auditLog.warn("consent", kind.title + " 已被车主拒绝");
            throw new DeniedException(kind.title + " 已被车主拒绝");
        }
        synchronized (lock) {
            sessionApproved.add(kind);
        }
        auditLog.info("consent", kind.title + " 已获车主授权");
    }

    private void showDialogOnMain(final Kind kind, final String peerName,
                                  final AtomicReference<Boolean> decision,
                                  final CountDownLatch latch) {
        if (windowManager == null) {
            decision.compareAndSet(null, Boolean.FALSE);
            latch.countDown();
            return;
        }
        dismissDialogOnMain();
        ensureOverlayPermissionSelfHeal();

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(22);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(16));
        bg.setColor(0xF2161A22);
        bg.setStroke(dp(2), 0xFFFF5252);
        card.setBackground(bg);
        card.setElevation(dp(12));

        TextView title = new TextView(context);
        title.setText("远程 MCP 请求授权");
        title.setTextColor(0xFFFF8A80);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(title);

        TextView peer = new TextView(context);
        peer.setText(String.format(Locale.US, "客户端：%s", peerName));
        peer.setTextColor(0xFFB0BEC5);
        peer.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        peer.setPadding(0, dp(8), 0, 0);
        card.addView(peer);

        TextView cap = new TextView(context);
        cap.setText(kind.title);
        cap.setTextColor(Color.WHITE);
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        cap.setTypeface(Typeface.DEFAULT_BOLD);
        cap.setPadding(0, dp(12), 0, 0);
        card.addView(cap);

        TextView msg = new TextView(context);
        msg.setText(kind.message);
        msg.setTextColor(0xFFECEFF1);
        msg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        msg.setPadding(0, dp(10), 0, dp(18));
        card.addView(msg);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);

        Button deny = makeActionButton("拒绝", 0xFF455A64, 0xFFCFD8DC);
        Button allow = makeActionButton("允许", 0xFFC62828, Color.WHITE);
        LinearLayout.LayoutParams denyLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        denyLp.rightMargin = dp(12);
        row.addView(deny, denyLp);
        row.addView(allow);
        card.addView(row);

        deny.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (decision.compareAndSet(null, Boolean.FALSE)) {
                    latch.countDown();
                }
                dismissDialogOnMain();
            }
        });
        allow.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (decision.compareAndSet(null, Boolean.TRUE)) {
                    latch.countDown();
                }
                dismissDialogOnMain();
            }
        });

        try {
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(520),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.CENTER;
            lp.dimAmount = 0.55f;
            if (Build.VERSION.SDK_INT >= 28) {
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }
            windowManager.addView(card, lp);
            dialogView = card;
        } catch (Throwable t) {
            auditLog.error("consent", "挂载授权弹窗失败：" + t.getMessage());
            decision.compareAndSet(null, Boolean.FALSE);
            latch.countDown();
        }
    }

    private Button makeActionButton(String text, int bgColor, int textColor) {
        Button btn = new Button(context);
        btn.setText(text);
        btn.setAllCaps(false);
        btn.setTextColor(textColor);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        btn.setMinWidth(dp(120));
        btn.setMinHeight(dp(48));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(dp(10));
        bg.setColor(bgColor);
        btn.setBackground(bg);
        btn.setPadding(dp(18), dp(10), dp(18), dp(10));
        return btn;
    }

    private void dismissDialogOnMain() {
        if (windowManager != null && dialogView != null) {
            try {
                windowManager.removeViewImmediate(dialogView);
            } catch (Throwable ignored) {
                // ignore
            }
        }
        dialogView = null;
    }

    private void ensureOverlayPermissionSelfHeal() {
        try {
            if (Settings.canDrawOverlays(context)) {
                return;
            }
            SpecialAppOps appOps = new SpecialAppOps(context);
            appOps.setAllowed(context.getPackageName(), SpecialAppOps.OVERLAY, true);
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private void broadcastChanged(Kind kind, boolean pending) {
        try {
            Intent i = new Intent(ACTION_CONSENT_CHANGED);
            i.setPackage(context.getPackageName());
            if (kind != null) {
                i.putExtra(EXTRA_KIND, kind.id);
            }
            i.putExtra(EXTRA_PENDING, pending);
            context.sendBroadcast(i);
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private int dp(int value) {
        float density = context.getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }
}
