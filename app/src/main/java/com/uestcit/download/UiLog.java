package com.uestcit.download;

import android.os.Handler;
import android.os.Looper;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/**
 * 主屏 / U 盘页日志：带时间戳、最新在上；写入后滚到顶部。
 * 行数上限避免 TextView 过大卡顿。
 */
public final class UiLog {

    private static final int MAX_LINES = 200;

    private final TextView textView;
    private final ScrollView scrollView;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 队头 = 最新一行（渲染时先输出队头）。 */
    private final ArrayDeque<String> lines = new ArrayDeque<>();
    private final SimpleDateFormat timeFmt =
            new SimpleDateFormat("HH:mm:ss", Locale.US);

    public UiLog(TextView textView, ScrollView scrollView) {
        this.textView = textView;
        this.scrollView = scrollView;
    }

    /**
     * 追加一条（可含多行）。每一物理行单独入队头，保证整页从上到下为新→旧。
     * 同一条多行消息内部仍保持原文先后（先出现的行在上）。
     */
    public void log(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            appendNow(text);
        } else {
            main.post(() -> appendNow(text));
        }
    }

    private void appendNow(String text) {
        String stamp = timeFmt.format(new Date());
        // 多行压成少量行；过长截断，避免 HTML/堆栈刷屏
        String normalized = text.replace("\r", "").trim();
        if (normalized.isEmpty()) {
            return;
        }
        String[] parts = normalized.split("\n");
        int limit = Math.min(parts.length, 4);
        // 先收集本条有效行（原文顺序），再逆序 addFirst，使队头仍是本条第一行
        String[] batch = new String[limit + 1];
        int n = 0;
        for (int i = 0; i < limit; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) {
                continue;
            }
            if (part.length() > 160) {
                part = part.substring(0, 160) + "…";
            }
            batch[n++] = "[" + stamp + "] " + part;
        }
        if (parts.length > 4) {
            batch[n++] = "[" + stamp + "] …共 " + parts.length + " 行已截断";
        }
        if (n == 0) {
            return;
        }
        // 逆序入队头：batch[0] 最终在最前（本条最新块的顶行）
        for (int i = n - 1; i >= 0; i--) {
            lines.addFirst(batch[i]);
        }
        while (lines.size() > MAX_LINES) {
            lines.removeLast();
        }
        StringBuilder all = new StringBuilder();
        for (String line : lines) {
            if (all.length() > 0) {
                all.append('\n');
            }
            all.append(line);
        }
        textView.setText(all.toString());
        // fullScroll 在高度未就绪时不可靠；强制滚到顶以露出最新行
        scrollView.post(() -> {
            scrollView.scrollTo(0, 0);
            scrollView.fullScroll(ScrollView.FOCUS_UP);
        });
    }
}
