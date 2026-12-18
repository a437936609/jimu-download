package com.uestcit.download.remote.probe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 强类型参数解析、对象强制转换与安全浅层结果序列化工具。
 * <p>
 * 支持：
 * <ul>
 *   <li>类型解析：{@code int/long/float/double/boolean/byte/short/char/String/Context}、
 *       数组（{@code int[]/float[]/String[]/任意 FQCN[]}）及任意完整类名</li>
 *   <li>参数转换：{@code "0x..."} 十六进制、{@code {"$ref":"h_1"}} 句柄引用、枚举名/序号、
 *       {@link Bundle}/{@link Intent} JSON 结构、任意类型数组</li>
 *   <li>安全序列化：整型附十六进制表示、数组展开、Collection/Map/POJO 浅层展开、
 *       循环引用检测与超大集合/字符串截断</li>
 * </ul>
 */
public final class JsonCoercer {

    private static final int MAX_ARRAY_ITEMS = 256;
    private static final int MAX_COLLECTION_ITEMS = 128;
    private static final int MAX_MAP_ENTRIES = 128;
    private static final int MAX_POJO_FIELDS = 40;
    private static final int MAX_STRING_LEN = 2048;
    private static final int MAX_BYTE_PREVIEW = 64;
    private static final int MAX_BYTE_BASE64 = 8192;

    private JsonCoercer() {
    }

    /**
     * 将类型名解析为 {@link Class} 对象。
     */
    public static Class<?> resolveType(String typeName) throws ClassNotFoundException {
        if (typeName == null) {
            throw new ClassNotFoundException("null typeName");
        }
        String t = typeName.trim();
        if (t.isEmpty()) {
            throw new ClassNotFoundException("empty typeName");
        }
        if (t.endsWith("[]")) {
            Class<?> elem = resolveType(t.substring(0, t.length() - 2));
            return Array.newInstance(elem, 0).getClass();
        }
        switch (t) {
            case "int":
                return int.class;
            case "long":
                return long.class;
            case "float":
                return float.class;
            case "double":
                return double.class;
            case "boolean":
                return boolean.class;
            case "byte":
                return byte.class;
            case "short":
                return short.class;
            case "char":
                return char.class;
            case "void":
                return void.class;
            case "String":
            case "java.lang.String":
                return String.class;
            case "CharSequence":
            case "java.lang.CharSequence":
                return CharSequence.class;
            case "Object":
            case "java.lang.Object":
                return Object.class;
            case "Integer":
            case "java.lang.Integer":
                return Integer.class;
            case "Long":
            case "java.lang.Long":
                return Long.class;
            case "Float":
            case "java.lang.Float":
                return Float.class;
            case "Double":
            case "java.lang.Double":
                return Double.class;
            case "Boolean":
            case "java.lang.Boolean":
                return Boolean.class;
            case "Byte":
            case "java.lang.Byte":
                return Byte.class;
            case "Short":
            case "java.lang.Short":
                return Short.class;
            case "Character":
            case "java.lang.Character":
                return Character.class;
            case "Class":
            case "java.lang.Class":
                return Class.class;
            case "List":
            case "java.util.List":
                return List.class;
            case "Map":
            case "java.util.Map":
                return Map.class;
            case "Set":
            case "java.util.Set":
                return Set.class;
            case "Context":
            case "android.content.Context":
                return Context.class;
            case "Intent":
            case "android.content.Intent":
                return Intent.class;
            case "Bundle":
            case "android.os.Bundle":
                return Bundle.class;
            case "Uri":
            case "android.net.Uri":
                return Uri.class;
            case "ComponentName":
            case "android.content.ComponentName":
                return ComponentName.class;
            case "IBinder":
            case "android.os.IBinder":
                return IBinder.class;
            default:
                return loadClassFlexible(t);
        }
    }

    private static Class<?> loadClassFlexible(String name) throws ClassNotFoundException {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException first) {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            if (cl != null) {
                try {
                    return Class.forName(name, false, cl);
                } catch (ClassNotFoundException ignored) {
                    // continue
                }
            }
            throw first;
        }
    }

    /**
     * 将 JSON（或纯 Java Map/List/基本类型）实参强转为指定目标 Java 类型。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Object coerceArg(Object jsonVal, Class<?> targetType,
                                   Context ctx, ReflectSessionStore handles) throws Exception {
        if (targetType == null) {
            targetType = Object.class;
        }

        // 先解开 {"$ref": "h_1"} 句柄引用（同时兼容 org.json.JSONObject 与 java.util.Map）
        String refId = extractSpecialStringField(jsonVal, "$ref");
        if (refId != null) {
            if (handles == null) {
                throw new IllegalArgumentException("Handle store unavailable for $ref=" + refId);
            }
            Object resolved = handles.get(refId);
            if (resolved == null) {
                throw new IllegalArgumentException("Handle not found or expired: " + refId);
            }
            if (targetType != Object.class
                    && !targetType.isPrimitive()
                    && !targetType.isInstance(resolved)) {
                throw new IllegalArgumentException("Handle " + refId + " ("
                        + resolved.getClass().getName() + ") is not assignable to "
                        + targetType.getName());
            }
            return resolved;
        }

        // 支持 Context 自动注入（null 或 "$context"）
        if (Context.class.isAssignableFrom(targetType)) {
            if (isJsonNull(jsonVal) || "$context".equals(jsonVal)) {
                return ctx == null ? null : ctx.getApplicationContext();
            }
            if (targetType.isInstance(jsonVal)) {
                return jsonVal;
            }
            throw new IllegalArgumentException("Cannot coerce " + jsonVal + " to Context");
        }

        if (isJsonNull(jsonVal)) {
            if (targetType.isPrimitive()) {
                throw new IllegalArgumentException(
                        "Cannot coerce null to primitive " + targetType.getName());
            }
            return null;
        }

        // 如果实参本身已经是目标类型（且无需解析特殊包装）
        if (targetType != Object.class && targetType.isInstance(jsonVal)) {
            return jsonVal;
        }

        // 基本类型与包装类型
        if (targetType == int.class || targetType == Integer.class) {
            return parseIntFlexible(jsonVal);
        }
        if (targetType == long.class || targetType == Long.class) {
            return parseLongFlexible(jsonVal);
        }
        if (targetType == short.class || targetType == Short.class) {
            return (short) parseIntFlexible(jsonVal);
        }
        if (targetType == byte.class || targetType == Byte.class) {
            return (byte) parseIntFlexible(jsonVal);
        }
        if (targetType == float.class || targetType == Float.class) {
            return parseFloatFlexible(jsonVal);
        }
        if (targetType == double.class || targetType == Double.class) {
            return parseDoubleFlexible(jsonVal);
        }
        if (targetType == boolean.class || targetType == Boolean.class) {
            return parseBooleanFlexible(jsonVal);
        }
        if (targetType == char.class || targetType == Character.class) {
            if (jsonVal instanceof Character) {
                return jsonVal;
            }
            if (jsonVal instanceof Number) {
                return (char) ((Number) jsonVal).intValue();
            }
            String s = String.valueOf(jsonVal);
            if (s.isEmpty()) {
                throw new IllegalArgumentException("Empty string cannot be coerced to char");
            }
            return s.charAt(0);
        }

        if (targetType == String.class || targetType == CharSequence.class) {
            return String.valueOf(jsonVal);
        }

        if (targetType == Class.class) {
            return resolveType(String.valueOf(jsonVal));
        }

        // 枚举（支持精确名、忽略大小写名、以及 ordinal 序号）
        if (targetType.isEnum()) {
            return coerceEnum(jsonVal, (Class<? extends Enum>) targetType);
        }

        // 数组（支持 byte[] Base64、JSONArray、List）
        if (targetType.isArray()) {
            return coerceArray(jsonVal, targetType.getComponentType(), ctx, handles);
        }

        // Android 常见结构体：Uri / ComponentName / Bundle / Intent
        if (targetType == Uri.class) {
            return Uri.parse(String.valueOf(jsonVal));
        }
        if (targetType == ComponentName.class) {
            return coerceComponentName(jsonVal);
        }
        if (targetType == Bundle.class) {
            return coerceBundle(jsonVal);
        }
        if (targetType == Intent.class) {
            return coerceIntent(jsonVal);
        }

        // 集合与 Map
        if (List.class.isAssignableFrom(targetType)) {
            return toJavaList(jsonVal);
        }
        if (Set.class.isAssignableFrom(targetType)) {
            return new LinkedHashSet<>(toJavaList(jsonVal));
        }
        if (Map.class.isAssignableFrom(targetType)) {
            return toJavaMap(jsonVal);
        }

        // Object.class：把 JSONObject/JSONArray 转为可读对象或透传
        if (targetType == Object.class) {
            if (jsonVal instanceof String) {
                String s = ((String) jsonVal).trim();
                if ("$context".equals(s) && ctx != null) {
                    return ctx.getApplicationContext();
                }
            }
            return jsonVal;
        }

        throw new IllegalArgumentException("Cannot coerce value of type "
                + jsonVal.getClass().getName() + " to " + targetType.getName());
    }

    /**
     * 安全序列化任意运行时对象为 {@code org.json} 结构（或基本类型/String），
     * 整数附十六进制表示，防止循环引用与超大截断。
     */
    public static Object serializeResult(Object value, int maxDepth) {
        Object raw = serializeToRaw(value, maxDepth);
        return toJsonValue(raw);
    }

    /**
     * 安全序列化为纯 Java 对象（{@link Map}/{@link List}/基本类型/String），
     * 既供 {@link #serializeResult(Object, int)} 转换，也支持纯 JVM 单元测试。
     */
    public static Object serializeToRaw(Object value, int maxDepth) {
        int clampedDepth = Math.max(0, Math.min(maxDepth, 8));
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        return serializeInternal(value, 0, clampedDepth, visited);
    }

    private static Object serializeInternal(Object value, int depth, int maxDepth,
                                            IdentityHashMap<Object, Boolean> visited) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean) {
            return value;
        }
        if (value instanceof String || value instanceof CharSequence) {
            return capString(value.toString());
        }
        if (value instanceof Character) {
            return String.valueOf(value);
        }
        if (value instanceof Integer || value instanceof Long
                || value instanceof Short || value instanceof Byte) {
            long lv = ((Number) value).longValue();
            Map<String, Object> num = new LinkedHashMap<>();
            num.put("type", value.getClass().getSimpleName());
            num.put("value", value);
            num.put("hex", formatHex(value, lv));
            return num;
        }
        if (value instanceof Float) {
            float fv = (Float) value;
            if (Float.isNaN(fv) || Float.isInfinite(fv)) {
                return String.valueOf(fv);
            }
            return fv;
        }
        if (value instanceof Double) {
            double dv = (Double) value;
            if (Double.isNaN(dv) || Double.isInfinite(dv)) {
                return String.valueOf(dv);
            }
            return dv;
        }
        if (value instanceof Enum<?>) {
            Enum<?> e = (Enum<?>) value;
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("type", e.getDeclaringClass().getName());
            em.put("name", e.name());
            em.put("ordinal", e.ordinal());
            return em;
        }
        if (value instanceof Class<?>) {
            return ((Class<?>) value).getName();
        }

        // 循环引用检测
        if (visited.containsKey(value)) {
            return "<cyclic-ref:" + value.getClass().getName()
                    + "@" + Integer.toHexString(System.identityHashCode(value)) + ">";
        }
        visited.put(value, Boolean.TRUE);
        try {
            Class<?> cls = value.getClass();

            // 数组展开
            if (cls.isArray()) {
                return serializeArray(value, depth, maxDepth, visited);
            }

            // Android Bundle / Intent 专用安全展开
            if (value instanceof Bundle) {
                return serializeBundle((Bundle) value, depth, maxDepth, visited);
            }
            if (value instanceof Intent) {
                return serializeIntent((Intent) value, depth, maxDepth, visited);
            }

            // Collection
            if (value instanceof Collection<?>) {
                Collection<?> col = (Collection<?>) value;
                List<Object> items = new ArrayList<>();
                int count = 0;
                boolean truncated = false;
                for (Object elem : col) {
                    if (count >= MAX_COLLECTION_ITEMS) {
                        truncated = true;
                        break;
                    }
                    items.add(depth >= maxDepth
                            ? safeShortString(elem)
                            : serializeInternal(elem, depth + 1, maxDepth, visited));
                    count++;
                }
                if (!truncated) {
                    return items;
                }
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("type", cls.getName());
                wrapped.put("size", col.size());
                wrapped.put("truncated", true);
                wrapped.put("items", items);
                return wrapped;
            }

            // Map
            if (value instanceof Map<?, ?>) {
                Map<?, ?> src = (Map<?, ?>) value;
                Map<String, Object> out = new LinkedHashMap<>();
                int count = 0;
                boolean truncated = false;
                for (Map.Entry<?, ?> kv : src.entrySet()) {
                    if (count >= MAX_MAP_ENTRIES) {
                        truncated = true;
                        break;
                    }
                    String k = kv.getKey() == null ? "null" : String.valueOf(kv.getKey());
                    Object v = depth >= maxDepth
                            ? safeShortString(kv.getValue())
                            : serializeInternal(kv.getValue(), depth + 1, maxDepth, visited);
                    out.put(k, v);
                    count++;
                }
                if (truncated) {
                    out.put("__truncated__", true);
                    out.put("__totalSize__", src.size());
                }
                return out;
            }

            // 超过最大深度：安全 toString 截断
            if (depth >= maxDepth) {
                return safeShortString(value);
            }

            // Binder 代理或系统不透明句柄只做摘要，避免无意义反射大量内部状态
            if (value instanceof IBinder) {
                Map<String, Object> bm = new LinkedHashMap<>();
                bm.put("type", cls.getName());
                bm.put("toString", safeShortString(value));
                try {
                    bm.put("interfaceDescriptor", ((IBinder) value).getInterfaceDescriptor());
                    bm.put("isBinderAlive", ((IBinder) value).isBinderAlive());
                } catch (Throwable ignored) {
                    // ignore
                }
                return bm;
            }

            // 常规 POJO：浅层展开非静态字段
            return serializePojo(value, depth, maxDepth, visited);
        } finally {
            visited.remove(value);
        }
    }

    private static Object serializeArray(Object arr, int depth, int maxDepth,
                                         IdentityHashMap<Object, Boolean> visited) {
        int len = Array.getLength(arr);
        if (arr instanceof byte[]) {
            byte[] b = (byte[]) arr;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "byte[]");
            m.put("length", len);
            int hexLen = Math.min(len, MAX_BYTE_PREVIEW);
            StringBuilder hex = new StringBuilder(hexLen * 2);
            for (int i = 0; i < hexLen; i++) {
                hex.append(String.format(Locale.US, "%02X", b[i] & 0xFF));
            }
            m.put("hexPreview", hex.toString());
            if (len > MAX_BYTE_PREVIEW) {
                m.put("hexTruncated", true);
            }
            int b64Len = Math.min(len, MAX_BYTE_BASE64);
            String b64 = null;
            try {
                b64 = Base64.encodeToString(b, 0, b64Len, Base64.NO_WRAP);
            } catch (Throwable ignored) {
                // fallback below
            }
            if (b64 == null) {
                byte[] slice = new byte[b64Len];
                System.arraycopy(b, 0, slice, 0, b64Len);
                b64 = java.util.Base64.getEncoder().encodeToString(slice);
            }
            m.put("base64", b64);
            if (len > MAX_BYTE_BASE64) {
                m.put("base64Truncated", true);
            }
            return m;
        }

        boolean isIntLike = (arr instanceof int[]) || (arr instanceof long[])
                || (arr instanceof short[]);
        int take = Math.min(len, MAX_ARRAY_ITEMS);
        List<Object> items = new ArrayList<>(take);
        List<String> hexItems = isIntLike ? new ArrayList<>(take) : null;
        for (int i = 0; i < take; i++) {
            Object elem = Array.get(arr, i);
            if (isIntLike && elem instanceof Number) {
                items.add(elem);
                hexItems.add(formatHex(elem, ((Number) elem).longValue()));
            } else if (elem instanceof Number || elem instanceof Boolean || elem instanceof String
                    || elem == null) {
                if (elem instanceof Float) {
                    float f = (Float) elem;
                    items.add((Float.isNaN(f) || Float.isInfinite(f)) ? String.valueOf(f) : f);
                } else if (elem instanceof Double) {
                    double d = (Double) elem;
                    items.add((Double.isNaN(d) || Double.isInfinite(d)) ? String.valueOf(d) : d);
                } else {
                    items.add(elem instanceof String ? capString((String) elem) : elem);
                }
            } else {
                items.add(depth >= maxDepth
                        ? safeShortString(elem)
                        : serializeInternal(elem, depth + 1, maxDepth, visited));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", arr.getClass().getComponentType().getSimpleName() + "[]");
        m.put("length", len);
        if (len > take) {
            m.put("truncated", true);
        }
        m.put("items", items);
        if (hexItems != null) {
            m.put("hexItems", hexItems);
        }
        return m;
    }

    private static Map<String, Object> serializeBundle(Bundle b, int depth, int maxDepth,
                                                       IdentityHashMap<Object, Boolean> visited) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "android.os.Bundle");
        Map<String, Object> entries = new LinkedHashMap<>();
        try {
            Set<String> keys = b.keySet();
            if (keys != null) {
                int count = 0;
                for (String k : keys) {
                    if (count >= MAX_MAP_ENTRIES) {
                        out.put("truncated", true);
                        break;
                    }
                    Object v = b.get(k);
                    entries.put(k, depth >= maxDepth
                            ? safeShortString(v)
                            : serializeInternal(v, depth + 1, maxDepth, visited));
                    count++;
                }
            }
        } catch (Throwable t) {
            out.put("error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        out.put("entries", entries);
        return out;
    }

    private static Map<String, Object> serializeIntent(Intent intent, int depth, int maxDepth,
                                                       IdentityHashMap<Object, Boolean> visited) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "android.content.Intent");
        out.put("action", intent.getAction());
        out.put("package", intent.getPackage());
        out.put("component", intent.getComponent() == null
                ? null : intent.getComponent().flattenToString());
        out.put("data", intent.getDataString());
        out.put("mimeType", intent.getType());
        out.put("flags", intent.getFlags());
        out.put("flagsHex", String.format(Locale.US, "0x%X", intent.getFlags()));
        Bundle extras = intent.getExtras();
        if (extras != null) {
            out.put("extras", serializeBundle(extras, depth + 1, maxDepth, visited));
        }
        return out;
    }

    private static Map<String, Object> serializePojo(Object obj, int depth, int maxDepth,
                                                     IdentityHashMap<Object, Boolean> visited) {
        Class<?> cls = obj.getClass();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", cls.getName());
        out.put("toString", safeShortString(obj));

        Map<String, Object> fieldsMap = new LinkedHashMap<>();
        int count = 0;
        boolean truncated = false;
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            Field[] declared;
            try {
                declared = cur.getDeclaredFields();
            } catch (Throwable t) {
                break;
            }
            for (Field f : declared) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod) || f.isSynthetic()) {
                    continue;
                }
                if (count >= MAX_POJO_FIELDS) {
                    truncated = true;
                    break;
                }
                String fname = f.getName();
                if (fieldsMap.containsKey(fname)) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object fv = f.get(obj);
                    fieldsMap.put(fname, depth + 1 >= maxDepth
                            ? serializeLeafOrShort(fv)
                            : serializeInternal(fv, depth + 1, maxDepth, visited));
                    count++;
                } catch (Throwable ignored) {
                    // 跳过不可访问字段（如 JDK 模块限制或隐藏字段）
                }
            }
            if (truncated) {
                break;
            }
            cur = cur.getSuperclass();
        }
        if (!fieldsMap.isEmpty()) {
            out.put("fields", fieldsMap);
        }
        if (truncated) {
            out.put("fieldsTruncated", true);
        }
        return out;
    }

    private static Object serializeLeafOrShort(Object fv) {
        if (fv == null || fv instanceof Boolean || fv instanceof String) {
            return fv instanceof String ? capString((String) fv) : fv;
        }
        if (fv instanceof Integer || fv instanceof Long
                || fv instanceof Short || fv instanceof Byte) {
            long lv = ((Number) fv).longValue();
            Map<String, Object> num = new LinkedHashMap<>();
            num.put("type", fv.getClass().getSimpleName());
            num.put("value", fv);
            num.put("hex", formatHex(fv, lv));
            return num;
        }
        if (fv instanceof Float) {
            float f = (Float) fv;
            return (Float.isNaN(f) || Float.isInfinite(f)) ? String.valueOf(f) : f;
        }
        if (fv instanceof Double) {
            double d = (Double) fv;
            return (Double.isNaN(d) || Double.isInfinite(d)) ? String.valueOf(d) : d;
        }
        return safeShortString(fv);
    }

    /**
     * 递归把纯 Java {@link Map}/{@link List} 转为 {@link JSONObject}/{@link JSONArray}。
     */
    public static Object toJsonValue(Object raw) {
        if (raw == null) {
            return JSONObject.NULL;
        }
        if (raw instanceof JSONObject || raw instanceof JSONArray) {
            return raw;
        }
        if (raw instanceof Map<?, ?>) {
            JSONObject obj = new JSONObject();
            for (Map.Entry<?, ?> kv : ((Map<?, ?>) raw).entrySet()) {
                String k = kv.getKey() == null ? "null" : String.valueOf(kv.getKey());
                try {
                    obj.put(k, toJsonValue(kv.getValue()));
                } catch (JSONException ignored) {
                    // ignore
                }
            }
            return obj;
        }
        if (raw instanceof List<?>) {
            JSONArray arr = new JSONArray();
            for (Object item : (List<?>) raw) {
                arr.put(toJsonValue(item));
            }
            return arr;
        }
        if (raw instanceof Float) {
            float f = (Float) raw;
            return (Float.isNaN(f) || Float.isInfinite(f)) ? String.valueOf(f) : f;
        }
        if (raw instanceof Double) {
            double d = (Double) raw;
            return (Double.isNaN(d) || Double.isInfinite(d)) ? String.valueOf(d) : d;
        }
        return raw;
    }

    /**
     * 灵活解析整数（支持十进制、{@code "0x..."}、{@code "-0x..."}、无符号 32 位十六进制）。
     */
    public static int parseIntFlexible(Object raw) {
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("Empty int value");
        }
        boolean neg = false;
        if (s.startsWith("-")) {
            neg = true;
            s = s.substring(1).trim();
        } else if (s.startsWith("+")) {
            s = s.substring(1).trim();
        }
        long val;
        if (s.startsWith("0x") || s.startsWith("0X")) {
            val = Long.parseLong(s.substring(2), 16);
        } else {
            val = Long.parseLong(s, 10);
        }
        return (int) (neg ? -val : val);
    }

    /**
     * 灵活解析长整数（支持十进制、{@code "0x..."}、{@code "-0x..."}、无符号 64 位十六进制）。
     */
    public static long parseLongFlexible(Object raw) {
        if (raw instanceof Number) {
            return ((Number) raw).longValue();
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("Empty long value");
        }
        boolean neg = false;
        if (s.startsWith("-")) {
            neg = true;
            s = s.substring(1).trim();
        } else if (s.startsWith("+")) {
            s = s.substring(1).trim();
        }
        long val;
        if (s.startsWith("0x") || s.startsWith("0X")) {
            val = Long.parseUnsignedLong(s.substring(2), 16);
        } else {
            val = Long.parseLong(s, 10);
        }
        return neg ? -val : val;
    }

    public static float parseFloatFlexible(Object raw) {
        if (raw instanceof Number) {
            return ((Number) raw).floatValue();
        }
        return Float.parseFloat(String.valueOf(raw).trim());
    }

    public static double parseDoubleFlexible(Object raw) {
        if (raw instanceof Number) {
            return ((Number) raw).doubleValue();
        }
        return Double.parseDouble(String.valueOf(raw).trim());
    }

    public static boolean parseBooleanFlexible(Object raw) {
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof Number) {
            return ((Number) raw).intValue() != 0;
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.US);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) {
            return true;
        }
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) {
            return false;
        }
        throw new IllegalArgumentException("Cannot coerce '" + raw + "' to boolean");
    }

    public static String formatHex(Object boxed, long v) {
        if (boxed instanceof Byte) {
            return String.format(Locale.US, "0x%02X", (int) (v & 0xFFL));
        }
        if (boxed instanceof Short) {
            return String.format(Locale.US, "0x%X", (int) (v & 0xFFFFL));
        }
        if (boxed instanceof Integer) {
            return "0x" + Integer.toHexString((int) v).toUpperCase(Locale.US);
        }
        return "0x" + Long.toHexString(v).toUpperCase(Locale.US);
    }

    // ---- coercion helpers ----

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object coerceEnum(Object raw, Class<? extends Enum> enumClass) {
        Enum<?>[] constants = enumClass.getEnumConstants();
        if (constants == null) {
            throw new IllegalArgumentException("No enum constants on " + enumClass.getName());
        }
        if (raw instanceof Number) {
            int ord = ((Number) raw).intValue();
            if (ord >= 0 && ord < constants.length) {
                return constants[ord];
            }
            throw new IllegalArgumentException("Enum ordinal out of range: " + ord
                    + " for " + enumClass.getName());
        }
        String name = String.valueOf(raw).trim();
        for (Enum<?> c : constants) {
            if (c.name().equals(name)) {
                return c;
            }
        }
        for (Enum<?> c : constants) {
            if (c.name().equalsIgnoreCase(name)) {
                return c;
            }
        }
        try {
            int ord = parseIntFlexible(name);
            if (ord >= 0 && ord < constants.length) {
                return constants[ord];
            }
        } catch (IllegalArgumentException ignored) {
            // ignore
        }
        throw new IllegalArgumentException("Unknown enum constant '" + name
                + "' for " + enumClass.getName());
    }

    private static Object coerceArray(Object raw, Class<?> componentType,
                                      Context ctx, ReflectSessionStore handles) throws Exception {
        if (componentType == byte.class) {
            String b64 = extractSpecialStringField(raw, "$base64");
            if (b64 != null) {
                try {
                    byte[] decoded = Base64.decode(b64, Base64.DEFAULT);
                    if (decoded != null) {
                        return decoded;
                    }
                } catch (Throwable ignored) {
                    // JVM stub fallback
                }
                return java.util.Base64.getDecoder().decode(b64);
            }
        }
        List<Object> elems = toJavaList(raw);
        Object arr = Array.newInstance(componentType, elems.size());
        for (int i = 0; i < elems.size(); i++) {
            Array.set(arr, i, coerceArg(elems.get(i), componentType, ctx, handles));
        }
        return arr;
    }

    private static ComponentName coerceComponentName(Object raw) throws Exception {
        if (raw instanceof String) {
            ComponentName cn = ComponentName.unflattenFromString((String) raw);
            if (cn == null) {
                throw new IllegalArgumentException("Invalid ComponentName: " + raw);
            }
            return cn;
        }
        Map<String, Object> m = toJavaMap(raw);
        String pkg = stringOrEmpty(m.get("package"));
        if (pkg.isEmpty()) {
            pkg = stringOrEmpty(m.get("packageName"));
        }
        String cls = stringOrEmpty(m.get("class"));
        if (cls.isEmpty()) {
            cls = stringOrEmpty(m.get("className"));
        }
        if (pkg.isEmpty() || cls.isEmpty()) {
            throw new IllegalArgumentException("ComponentName requires package and class");
        }
        if (cls.startsWith(".")) {
            cls = pkg + cls;
        }
        return new ComponentName(pkg, cls);
    }

    public static Bundle coerceBundle(Object raw) throws Exception {
        Bundle b = new Bundle();
        Map<String, Object> map = toJavaMap(raw);
        for (Map.Entry<String, Object> kv : map.entrySet()) {
            String key = kv.getKey();
            Object val = kv.getValue();
            if (isJsonNull(val)) {
                b.putString(key, null);
            } else if (val instanceof Boolean) {
                b.putBoolean(key, (Boolean) val);
            } else if (val instanceof Integer) {
                b.putInt(key, (Integer) val);
            } else if (val instanceof Long) {
                b.putLong(key, (Long) val);
            } else if (val instanceof Float) {
                b.putFloat(key, (Float) val);
            } else if (val instanceof Double) {
                b.putDouble(key, (Double) val);
            } else if (val instanceof String) {
                b.putString(key, (String) val);
            } else if (val instanceof JSONObject || val instanceof Map<?, ?>) {
                b.putBundle(key, coerceBundle(val));
            } else if (val instanceof JSONArray || val instanceof List<?>) {
                List<Object> list = toJavaList(val);
                boolean allInt = !list.isEmpty();
                for (Object item : list) {
                    if (!(item instanceof Integer)) {
                        allInt = false;
                        break;
                    }
                }
                if (allInt) {
                    int[] arr = new int[list.size()];
                    for (int i = 0; i < list.size(); i++) {
                        arr[i] = (Integer) list.get(i);
                    }
                    b.putIntArray(key, arr);
                } else {
                    String[] arr = new String[list.size()];
                    for (int i = 0; i < list.size(); i++) {
                        arr[i] = list.get(i) == null ? null : String.valueOf(list.get(i));
                    }
                    b.putStringArray(key, arr);
                }
            } else {
                b.putString(key, String.valueOf(val));
            }
        }
        return b;
    }

    public static Intent coerceIntent(Object raw) throws Exception {
        Intent intent = new Intent();
        if (raw instanceof String) {
            intent.setAction((String) raw);
            return intent;
        }
        Map<String, Object> m = toJavaMap(raw);
        String action = stringOrEmpty(m.get("action"));
        if (!action.isEmpty()) {
            intent.setAction(action);
        }
        String pkg = stringOrEmpty(m.get("package"));
        if (pkg.isEmpty()) {
            pkg = stringOrEmpty(m.get("packageName"));
        }
        if (!pkg.isEmpty()) {
            intent.setPackage(pkg);
        }
        Object comp = m.get("component");
        if (!isJsonNull(comp)) {
            if (comp instanceof String && !((String) comp).trim().isEmpty()) {
                intent.setComponent(coerceComponentName(comp));
            } else if (comp instanceof Map<?, ?> || comp instanceof JSONObject) {
                intent.setComponent(coerceComponentName(comp));
            }
        }
        String data = stringOrEmpty(m.get("data"));
        String type = stringOrEmpty(m.get("type"));
        if (!data.isEmpty() && !type.isEmpty()) {
            intent.setDataAndType(Uri.parse(data), type);
        } else if (!data.isEmpty()) {
            intent.setData(Uri.parse(data));
        } else if (!type.isEmpty()) {
            intent.setType(type);
        }
        Object flags = m.get("flags");
        if (!isJsonNull(flags)) {
            intent.setFlags(parseIntFlexible(flags));
        }
        Object cats = m.get("categories");
        if (!isJsonNull(cats)) {
            for (Object c : toJavaList(cats)) {
                if (!isJsonNull(c)) {
                    intent.addCategory(String.valueOf(c));
                }
            }
        }
        Object extras = m.get("extras");
        if (!isJsonNull(extras)) {
            intent.putExtras(coerceBundle(extras));
        }
        return intent;
    }

    private static String extractSpecialStringField(Object obj, String field) {
        if (obj instanceof JSONObject) {
            JSONObject jo = (JSONObject) obj;
            if (jo.has(field) && !jo.isNull(field)) {
                return jo.optString(field, null);
            }
        } else if (obj instanceof Map<?, ?>) {
            Map<?, ?> m = (Map<?, ?>) obj;
            Object v = m.get(field);
            if (v != null) {
                return String.valueOf(v);
            }
        }
        return null;
    }

    private static List<Object> toJavaList(Object raw) throws Exception {
        if (raw instanceof JSONArray) {
            JSONArray ja = (JSONArray) raw;
            List<Object> out = new ArrayList<>(ja.length());
            for (int i = 0; i < ja.length(); i++) {
                Object v = ja.get(i);
                out.add(isJsonNull(v) ? null : v);
            }
            return out;
        }
        if (raw instanceof List<?>) {
            return new ArrayList<>((List<?>) raw);
        }
        if (raw instanceof Collection<?>) {
            return new ArrayList<>((Collection<?>) raw);
        }
        if (raw.getClass().isArray()) {
            int len = Array.getLength(raw);
            List<Object> out = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                out.add(Array.get(raw, i));
            }
            return out;
        }
        throw new IllegalArgumentException("Expected array/list, got " + raw.getClass().getName());
    }

    private static Map<String, Object> toJavaMap(Object raw) throws Exception {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof JSONObject) {
            JSONObject jo = (JSONObject) raw;
            Iterator<String> it = jo.keys();
            if (it != null) {
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = jo.opt(k);
                    out.put(k, isJsonNull(v) ? null : v);
                }
            }
            return out;
        }
        if (raw instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> kv : ((Map<?, ?>) raw).entrySet()) {
                out.put(String.valueOf(kv.getKey()), kv.getValue());
            }
            return out;
        }
        throw new IllegalArgumentException("Expected object/map, got " + raw.getClass().getName());
    }

    private static boolean isJsonNull(Object o) {
        return o == null || (JSONObject.NULL != null && JSONObject.NULL.equals(o));
    }

    private static String stringOrEmpty(Object o) {
        return isJsonNull(o) ? "" : String.valueOf(o).trim();
    }

    private static String capString(String s) {
        if (s == null) {
            return null;
        }
        if (s.length() <= MAX_STRING_LEN) {
            return s;
        }
        return s.substring(0, MAX_STRING_LEN) + "…(truncated,len=" + s.length() + ")";
    }

    private static String safeShortString(Object o) {
        if (o == null) {
            return null;
        }
        try {
            return capString(String.valueOf(o));
        } catch (Throwable t) {
            return o.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(o));
        }
    }
}
