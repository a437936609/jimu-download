package com.uestcit.download.remote.probe;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 线程安全的运行时对象句柄池（用于 {@code reflect.eval} 与 {@code watch.events} 跨 RPC 引用对象）。
 * <p>
 * 默认 TTL 5 分钟自动清理、上限 64 个句柄（满额时按最旧条目淘汰）。
 */
public class ReflectSessionStore {

    public static final long DEFAULT_TTL_MS = 5L * 60L * 1000L;
    public static final int DEFAULT_MAX_HANDLES = 64;

    private final long ttlMs;
    private final int maxHandles;
    private final LinkedHashMap<String, Entry> store = new LinkedHashMap<>(16, 0.75f, true);
    private long seq = 0L;

    public ReflectSessionStore() {
        this(DEFAULT_TTL_MS, DEFAULT_MAX_HANDLES);
    }

    public ReflectSessionStore(long ttlMs, int maxHandles) {
        this.ttlMs = Math.max(1000L, ttlMs);
        this.maxHandles = Math.max(1, maxHandles);
    }

    /**
     * 存入运行时对象并返回句柄 ID（如 {@code "h_1"}）。
     */
    public synchronized String put(Object obj) {
        return put(obj, null);
    }

    /**
     * 存入运行时对象（附带可读标签）并返回句柄 ID。
     */
    public synchronized String put(Object obj, String label) {
        if (obj == null) {
            throw new IllegalArgumentException("Cannot store null object in ReflectSessionStore");
        }
        long now = System.currentTimeMillis();
        purgeExpiredLocked(now);
        while (store.size() >= maxHandles) {
            Iterator<String> it = store.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }
        String id = "h_" + (++seq);
        store.put(id, new Entry(id, obj, label, now, now + ttlMs));
        return id;
    }

    /**
     * 按句柄 ID 读取对象；不存在或已过期返回 {@code null}。访问成功会刷新过期时间。
     */
    public synchronized Object get(String handleId) {
        if (handleId == null || handleId.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        purgeExpiredLocked(now);
        Entry e = store.get(handleId);
        if (e == null) {
            return null;
        }
        if (e.expiresAtMs <= now) {
            store.remove(handleId);
            return null;
        }
        e.expiresAtMs = now + ttlMs;
        return e.object;
    }

    /**
     * 释放单个句柄。
     */
    public synchronized boolean release(String handleId) {
        if (handleId == null || handleId.isEmpty()) {
            return false;
        }
        purgeExpiredLocked(System.currentTimeMillis());
        return store.remove(handleId) != null;
    }

    /**
     * 列出所有活跃句柄的纯 Java 视图（便于单测与 JSON 包装）。
     */
    public synchronized List<Map<String, Object>> listEntries() {
        long now = System.currentTimeMillis();
        purgeExpiredLocked(now);
        List<Map<String, Object>> out = new ArrayList<>(store.size());
        for (Entry e : store.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("handleId", e.id);
            m.put("className", e.object.getClass().getName());
            m.put("label", e.label == null ? "" : e.label);
            m.put("createdAtMs", e.createdAtMs);
            m.put("expiresAtMs", e.expiresAtMs);
            m.put("remainingMs", Math.max(0L, e.expiresAtMs - now));
            m.put("preview", safePreview(e.object));
            out.add(m);
        }
        return out;
    }

    /**
     * 列出所有活跃句柄的 {@link JSONArray}。
     */
    public synchronized JSONArray list() {
        JSONArray arr = new JSONArray();
        for (Map<String, Object> entry : listEntries()) {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, Object> kv : entry.entrySet()) {
                try {
                    o.put(kv.getKey(), kv.getValue());
                } catch (Throwable ignored) {
                    // ignore
                }
            }
            arr.put(o);
        }
        return arr;
    }

    /**
     * 清空句柄池（断开会话时调用，防止持有外部 Service/Binder/对象引用导致内存泄漏）。
     */
    public synchronized void clear() {
        store.clear();
    }

    public synchronized int size() {
        purgeExpiredLocked(System.currentTimeMillis());
        return store.size();
    }

    public long getTtlMs() {
        return ttlMs;
    }

    public int getMaxHandles() {
        return maxHandles;
    }

    private void purgeExpiredLocked(long now) {
        Iterator<Map.Entry<String, Entry>> it = store.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> kv = it.next();
            if (kv.getValue().expiresAtMs <= now) {
                it.remove();
            }
        }
    }

    private static String safePreview(Object obj) {
        try {
            String s = String.valueOf(obj);
            if (s.length() > 160) {
                return s.substring(0, 160) + "…";
            }
            return s;
        } catch (Throwable t) {
            return obj.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(obj));
        }
    }

    private static final class Entry {
        final String id;
        final Object object;
        final String label;
        final long createdAtMs;
        long expiresAtMs;

        Entry(String id, Object object, String label, long createdAtMs, long expiresAtMs) {
            this.id = id;
            this.object = object;
            this.label = label;
            this.createdAtMs = createdAtMs;
            this.expiresAtMs = expiresAtMs;
        }
    }
}
