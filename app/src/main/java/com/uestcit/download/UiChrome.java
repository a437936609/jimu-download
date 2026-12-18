package com.uestcit.download;

import android.app.Activity;
import android.view.View;
import android.view.Window;

import androidx.annotation.IdRes;
import androidx.core.content.ContextCompat;

/**
 * 车机座舱通用视觉护栏：
 * <ul>
 *   <li>为顶栏保证至少 {@code safe_status_bar_top (56dp)} 顶部安全内边距，
 *       避开 753-820A 车机顶部透明悬浮状态栏（时间 / 4G / 游客），且在有真实系统
 *       WindowInsets 且更大时自动取最大值，绝不因 {@code fitsSystemWindows} 归零或叠倍。</li>
 *   <li>统一状态栏与导航栏深邃黑曜石底色。</li>
 * </ul>
 */
public final class UiChrome {

    private UiChrome() {
    }

    public static void applyCockpitChrome(Activity activity, @IdRes int headerViewId) {
        if (activity == null) {
            return;
        }
        Window window = activity.getWindow();
        if (window != null) {
            window.setStatusBarColor(ContextCompat.getColor(activity, R.color.header_top));
            window.setNavigationBarColor(ContextCompat.getColor(activity, R.color.bg));
        }

        View header = activity.findViewById(headerViewId);
        if (header == null) {
            return;
        }
        final int minTopPx = activity.getResources()
                .getDimensionPixelSize(R.dimen.safe_status_bar_top);
        final int left = header.getPaddingLeft();
        final int right = header.getPaddingRight();
        final int bottom = header.getPaddingBottom();

        if (header.getPaddingTop() < minTopPx) {
            header.setPadding(left, minTopPx, right, bottom);
        }

        header.setOnApplyWindowInsetsListener((v, insets) -> {
            int insetTop = insets.getSystemWindowInsetTop();
            int targetTop = Math.max(minTopPx, insetTop);
            if (v.getPaddingTop() != targetTop) {
                v.setPadding(left, targetTop, right, bottom);
            }
            return insets;
        });
        header.requestApplyInsets();
    }
}
