package com.uestcit.download.remote;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 远程 MCP 线程安全 200 条环形审计日志，带实时 UI 监听器。
 */
public final class RemoteAuditLog {

    public static final int MAX_ENTRIES = 200;
    private static final String LOG_TAG = "RemoteMcp";

    public interface Listener {
        void onAuditLogUpdated();
    }

    public static final class Entry {
        public final long timestampMs;
        public final String timeText;
        public final String level;
        public final String source;
        public final String message;

        Entry(long timestampMs, String timeText, String level, String source, String message) {
            this.timestampMs = timestampMs;
            this.timeText = timeText;
            this.level = level;
            this.source = source;
            this.message = message;
        }

        public String formatLine() {
            return "[" + timeText + "] [" + level + "] " + source + " · " + message;
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("timestampMs", timestampMs);
                obj.put("time", timeText);
                obj.put("level", level);
                obj.put("source", source);
                obj.put("message", message);
            } catch (Exception ignored) {
                // ignore
            }
            return obj;
        }
    }

    private final ArrayDeque<Entry> ring = new ArrayDeque<>(MAX_ENTRIES + 1);
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    public void addListener(Listener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(Listener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void info(String source, String message) {
        add("INFO", source, message);
    }

    public void warn(String source, String message) {
        add("WARN", source, message);
    }

    public void error(String source, String message) {
        add("ERR", source, message);
    }

    public void add(String level, String source, String message) {
        long now = System.currentTimeMillis();
        String timeText = formatTime(now);
        String safeLevel = level == null ? "INFO" : level;
        String safeSource = source == null ? "mcp" : source;
        String safeMsg = message == null ? "" : message;
        if (safeMsg.length() > 400) {
            safeMsg = safeMsg.substring(0, 400) + "…";
        }
        Entry entry = new Entry(now, timeText, safeLevel, safeSource, safeMsg);
        synchronized (ring) {
            while (ring.size() >= MAX_ENTRIES) {
                ring.removeFirst();
            }
            ring.addLast(entry);
        }
        try {
            if ("ERR".equals(safeLevel)) {
                Log.e(LOG_TAG, entry.formatLine());
            } else if ("WARN".equals(safeLevel)) {
                Log.w(LOG_TAG, entry.formatLine());
            } else {
                Log.i(LOG_TAG, entry.formatLine());
            }
        } catch (Throwable ignored) {
            // 兼容单元测试环境 android.util.Log stub
        }
        notifyListeners();
    }

    public void clear() {
        synchronized (ring) {
            ring.clear();
        }
        notifyListeners();
    }

    public List<Entry> snapshot(int maxCount) {
        synchronized (ring) {
            List<Entry> all = new ArrayList<>(ring);
            if (maxCount <= 0 || all.size() <= maxCount) {
                return all;
            }
            return new ArrayList<>(all.subList(all.size() - maxCount, all.size()));
        }
    }

    public JSONArray toJsonArray(int maxCount) {
        List<Entry> list = snapshot(maxCount);
        JSONArray arr = new JSONArray();
        for (Entry e : list) {
            arr.put(e.toJson());
        }
        return arr;
    }

    public String formatRecentText(int maxLines) {
        List<Entry> list = snapshot(maxLines);
        if (list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(list.size() * 64);
        for (int i = list.size() - 1; i >= 0; i--) {
            sb.append(list.get(i).formatLine());
            if (i > 0) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            try {
                listener.onAuditLogUpdated();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private static String formatTime(long ms) {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(ms));
    }
}
