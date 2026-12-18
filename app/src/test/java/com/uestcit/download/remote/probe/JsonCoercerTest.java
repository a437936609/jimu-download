package com.uestcit.download.remote.probe;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link JsonCoercer}、{@link ReflectSessionStore} 与 {@link DynamicProbeEngine} 类内省单元测试。
 */
public class JsonCoercerTest {

    private enum SampleMode {
        ECO, COMFORT, SPORT
    }

    private static final class CyclicPojo {
        final String name;
        final int code;
        CyclicPojo next;

        CyclicPojo(String name, int code) {
            this.name = name;
            this.code = code;
        }
    }

    @Test
    public void testResolveTypePrimitivesArraysAndFqcn() throws Exception {
        assertEquals(int.class, JsonCoercer.resolveType("int"));
        assertEquals(long.class, JsonCoercer.resolveType("long"));
        assertEquals(float.class, JsonCoercer.resolveType("float"));
        assertEquals(double.class, JsonCoercer.resolveType("double"));
        assertEquals(boolean.class, JsonCoercer.resolveType("boolean"));
        assertEquals(byte.class, JsonCoercer.resolveType("byte"));
        assertEquals(short.class, JsonCoercer.resolveType("short"));
        assertEquals(String.class, JsonCoercer.resolveType("String"));
        assertEquals(int[].class, JsonCoercer.resolveType("int[]"));
        assertEquals(float[].class, JsonCoercer.resolveType("float[]"));
        assertEquals(String[].class, JsonCoercer.resolveType("String[]"));
        assertEquals(int[][].class, JsonCoercer.resolveType("int[][]"));
        assertEquals(ArrayList.class, JsonCoercer.resolveType("java.util.ArrayList"));
        assertEquals(ArrayList[].class, JsonCoercer.resolveType("java.util.ArrayList[]"));
    }

    @Test
    public void testHexAndDecimalIntegerParsing() throws Exception {
        assertEquals(0x28010100, JsonCoercer.parseIntFlexible("0x28010100"));
        assertEquals(255, JsonCoercer.parseIntFlexible("0Xff"));
        assertEquals(-1, JsonCoercer.parseIntFlexible("0xFFFFFFFF"));
        assertEquals(-16, JsonCoercer.parseIntFlexible("-0x10"));
        assertEquals(12345, JsonCoercer.parseIntFlexible("12345"));
        assertEquals(42, JsonCoercer.parseIntFlexible(42));

        assertEquals(0x100000000L, JsonCoercer.parseLongFlexible("0x100000000"));
        assertEquals(-1L, JsonCoercer.parseLongFlexible("0xFFFFFFFFFFFFFFFF"));

        assertEquals(0x2A, JsonCoercer.coerceArg("0x2A", int.class, null, null));
        assertEquals((short) 0x7F, JsonCoercer.coerceArg("0x7F", short.class, null, null));
        assertEquals((byte) 0x10, JsonCoercer.coerceArg("0x10", byte.class, null, null));
        assertEquals(2.5f, (Float) JsonCoercer.coerceArg("2.5", float.class, null, null), 1e-6f);
        assertEquals(Boolean.TRUE, JsonCoercer.coerceArg("true", boolean.class, null, null));
    }

    @Test
    public void testCoerceArraysEnumsAndHandleRefs() throws Exception {
        // 数组转换（支持十六进制元素）
        int[] intArr = (int[]) JsonCoercer.coerceArg(
                Arrays.asList("0x10", 32, "0xFF"), int[].class, null, null);
        assertArrayEquals(new int[]{16, 32, 255}, intArr);

        float[] floatArr = (float[]) JsonCoercer.coerceArg(
                Arrays.asList(1.5, "2.25"), float[].class, null, null);
        assertArrayEquals(new float[]{1.5f, 2.25f}, floatArr, 1e-6f);

        String[] strArr = (String[]) JsonCoercer.coerceArg(
                Arrays.asList("a", 123, "中文"), String[].class, null, null);
        assertArrayEquals(new String[]{"a", "123", "中文"}, strArr);

        // byte[] Base64 转换
        Map<String, Object> b64Obj = Collections.singletonMap("$base64", "AQID");
        byte[] bytes = (byte[]) JsonCoercer.coerceArg(b64Obj, byte[].class, null, null);
        assertArrayEquals(new byte[]{1, 2, 3}, bytes);

        // 枚举转换（精确名 / 忽略大小写 / ordinal）
        assertEquals(SampleMode.SPORT,
                JsonCoercer.coerceArg("SPORT", SampleMode.class, null, null));
        assertEquals(SampleMode.COMFORT,
                JsonCoercer.coerceArg("comfort", SampleMode.class, null, null));
        assertEquals(SampleMode.ECO,
                JsonCoercer.coerceArg(0, SampleMode.class, null, null));

        // 对象句柄引用转换
        ReflectSessionStore store = new ReflectSessionStore();
        StringBuilder sb = new StringBuilder("hello-car");
        String handleId = store.put(sb, "demo");
        assertEquals("h_1", handleId);

        Map<String, Object> refMap = Collections.singletonMap("$ref", handleId);
        Object resolved = JsonCoercer.coerceArg(refMap, CharSequence.class, null, store);
        assertSame(sb, resolved);

        // 释放后引用应失败
        assertTrue(store.release(handleId));
        assertNull(store.get(handleId));
        try {
            JsonCoercer.coerceArg(refMap, CharSequence.class, null, store);
            fail("Expected expired/released handle to throw");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(handleId));
        }
    }

    @Test
    public void testReflectSessionStoreCapacityEvictionAndClear() {
        ReflectSessionStore store = new ReflectSessionStore(60_000L, 3);
        String h1 = store.put("one", "first");
        String h2 = store.put("two", "second");
        String h3 = store.put("three", "third");
        assertEquals(3, store.size());

        // 访问 h1 刷新访问序，再插入 h4 时应淘汰最久未用的 h2
        assertEquals("one", store.get(h1));
        String h4 = store.put("four", "fourth");
        assertEquals(3, store.size());
        assertNull(store.get(h2));
        assertEquals("one", store.get(h1));
        assertEquals("three", store.get(h3));
        assertEquals("four", store.get(h4));
        assertEquals(3, store.listEntries().size());

        store.clear();
        assertEquals(0, store.size());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testSerializeResultPrimitivesArraysCyclesAndTruncation() {
        // 整数附带十六进制表示
        Map<String, Object> intSer = (Map<String, Object>) JsonCoercer.serializeToRaw(0x28010100, 3);
        assertEquals(0x28010100, intSer.get("value"));
        assertEquals("0x28010100", intSer.get("hex"));

        // int[] 展开 + hexItems
        Map<String, Object> arrSer = (Map<String, Object>)
                JsonCoercer.serializeToRaw(new int[]{10, 255}, 3);
        assertEquals("int[]", arrSer.get("type"));
        assertEquals(2, arrSer.get("length"));
        assertEquals(Arrays.asList("0xA", "0xFF"), arrSer.get("hexItems"));

        // byte[] 展开 hexPreview + base64
        Map<String, Object> byteSer = (Map<String, Object>)
                JsonCoercer.serializeToRaw(new byte[]{0x01, 0x0A, (byte) 0xFF}, 3);
        assertEquals("010AFF", byteSer.get("hexPreview"));
        assertNotNull(byteSer.get("base64"));

        // 非有限浮点数安全序列化
        assertEquals("NaN", JsonCoercer.serializeToRaw(Float.NaN, 2));
        assertEquals("Infinity", JsonCoercer.serializeToRaw(Double.POSITIVE_INFINITY, 2));

        // 循环引用 POJO 安全阻断不栈溢出
        CyclicPojo a = new CyclicPojo("nodeA", 0x1F);
        CyclicPojo b = new CyclicPojo("nodeB", 0x2F);
        a.next = b;
        b.next = a;

        Map<String, Object> pojoSer = (Map<String, Object>) JsonCoercer.serializeToRaw(a, 5);
        assertEquals(CyclicPojo.class.getName(), pojoSer.get("type"));
        Map<String, Object> aFields = (Map<String, Object>) pojoSer.get("fields");
        assertEquals("nodeA", aFields.get("name"));
        Map<String, Object> bSer = (Map<String, Object>) aFields.get("next");
        Map<String, Object> bFields = (Map<String, Object>) bSer.get("fields");
        Object backRef = bFields.get("next");
        assertTrue("Expected cyclic-ref marker, got: " + backRef,
                backRef instanceof String && ((String) backRef).startsWith("<cyclic-ref:"));

        // 超大集合自动截断
        List<Integer> bigList = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            bigList.add(i);
        }
        Map<String, Object> listSer = (Map<String, Object>) JsonCoercer.serializeToRaw(bigList, 3);
        assertEquals(Boolean.TRUE, listSer.get("truncated"));
        assertEquals(200, listSer.get("size"));
        assertEquals(128, ((List<?>) listSer.get("items")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testClassInspectStandardJdkClasses() throws Exception {
        // 内省 java.lang.Integer：父类、接口、方法与静态常量（含 hex）
        Map<String, Object> intInfo = DynamicProbeEngine.inspectClassRaw(
                "java.lang.Integer", "", true, false, 200);
        assertEquals(Boolean.TRUE, intInfo.get("ok"));
        assertEquals("java.lang.Integer", intInfo.get("className"));
        assertEquals("java.lang.Number", intInfo.get("superClass"));
        List<String> ifaces = (List<String>) intInfo.get("interfaces");
        assertTrue(ifaces.contains("java.lang.Comparable"));

        List<Map<String, Object>> constants = (List<Map<String, Object>>) intInfo.get("constants");
        assertNotNull(constants);
        Map<String, Map<String, Object>> constByName = new LinkedHashMap<>();
        for (Map<String, Object> c : constants) {
            constByName.put((String) c.get("name"), c);
        }
        assertTrue(constByName.containsKey("MAX_VALUE"));
        assertEquals(Integer.MAX_VALUE, constByName.get("MAX_VALUE").get("value"));
        assertEquals("0x7FFFFFFF", constByName.get("MAX_VALUE").get("hex"));
        assertTrue(constByName.containsKey("MIN_VALUE"));
        assertEquals("0x80000000", constByName.get("MIN_VALUE").get("hex"));

        // 按关键字过滤方法
        Map<String, Object> filtered = DynamicProbeEngine.inspectClassRaw(
                "java.lang.Integer", "parseInt", false, false, 50);
        assertFalse(filtered.containsKey("constants"));
        List<Map<String, Object>> methods = (List<Map<String, Object>>) filtered.get("methods");
        assertFalse(methods.isEmpty());
        for (Map<String, Object> m : methods) {
            assertTrue(((String) m.get("name")).toLowerCase().contains("parseint"));
        }

        // 内省枚举类
        Map<String, Object> enumInfo = DynamicProbeEngine.inspectClassRaw(
                "java.lang.Thread$State", "", true, false, 50);
        assertEquals(Boolean.TRUE, enumInfo.get("isEnum"));

        // 若运行环境具备真实 org.json 实现，额外验证 JSONObject/JSONArray 链路
        if (isOrgJsonAvailable()) {
            JSONObject refJson = new JSONObject();
            ReflectSessionStore store = new ReflectSessionStore();
            String hid = store.put("json-ref-val");
            refJson.put("$ref", hid);
            assertEquals("json-ref-val",
                    JsonCoercer.coerceArg(refJson, String.class, null, store));

            JSONArray arr = new JSONArray();
            arr.put("0x10");
            arr.put("0x20");
            int[] parsed = (int[]) JsonCoercer.coerceArg(arr, int[].class, null, null);
            assertArrayEquals(new int[]{16, 32}, parsed);

            DynamicProbeEngine engine = new DynamicProbeEngine(null);
            JSONObject p = new JSONObject();
            p.put("className", "java.lang.Integer");
            p.put("memberFilter", "MAX_VALUE");
            JSONObject res = engine.dispatch("probe.class_inspect", p, false);
            assertTrue(res.optBoolean("ok"));
            assertEquals("java.lang.Integer", res.optString("className"));
        }
    }

    @Test
    public void testReflectEvalEndToEndWhenOrgJsonPresent() throws Exception {
        if (!isOrgJsonAvailable()) {
            return;
        }
        DynamicProbeEngine engine = new DynamicProbeEngine(null);

        // 1. write 门闸校验：未声明 readOnly 且 allowWrite=false 必须拒绝
        JSONObject blocked = new JSONObject();
        JSONObject blockedRoot = new JSONObject();
        blockedRoot.put("kind", "class_static");
        blockedRoot.put("className", "java.lang.Math");
        blockedRoot.put("method", "max");
        blockedRoot.put("argTypes", new JSONArray(Arrays.asList("int", "int")));
        blockedRoot.put("args", new JSONArray(Arrays.asList("0x10", 5)));
        blocked.put("root", blockedRoot);
        try {
            engine.dispatch("reflect.eval", blocked, false);
            fail("Expected SecurityException when allowWrite=false and readOnly=false");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("allowWrite"));
        }

        // 2. readOnly=true 调用静态方法并校验 hex 返回值
        blocked.put("readOnly", true);
        JSONObject mathRes = engine.dispatch("reflect.eval", blocked, false);
        assertTrue(mathRes.optBoolean("ok"));
        assertEquals(16, mathRes.getJSONObject("result").getInt("value"));
        assertEquals("0x10", mathRes.getJSONObject("result").getString("hex"));

        // 3. new_instance + 多步 steps + saveHandle + handle 复用 + release
        JSONObject sbEval = new JSONObject();
        JSONObject sbRoot = new JSONObject();
        sbRoot.put("kind", "new_instance");
        sbRoot.put("className", "java.lang.StringBuilder");
        sbRoot.put("argTypes", new JSONArray(Collections.singletonList("String")));
        sbRoot.put("args", new JSONArray(Collections.singletonList("Lynkco")));
        sbEval.put("root", sbRoot);
        JSONArray steps = new JSONArray();
        JSONObject s1 = new JSONObject();
        s1.put("method", "append");
        s1.put("argTypes", new JSONArray(Collections.singletonList("String")));
        s1.put("args", new JSONArray(Collections.singletonList("-05")));
        steps.put(s1);
        sbEval.put("steps", steps);
        sbEval.put("saveHandle", true);

        JSONObject sbRes = engine.dispatch("reflect.eval", sbEval, true);
        assertTrue(sbRes.optBoolean("ok"));
        String hid = sbRes.getString("handleId");
        assertEquals("h_1", hid);

        JSONObject handlesRes = engine.dispatch("reflect.handles", new JSONObject(), false);
        assertEquals(1, handlesRes.getInt("count"));

        JSONObject readBack = new JSONObject();
        JSONObject hRoot = new JSONObject();
        hRoot.put("kind", "handle");
        hRoot.put("handleId", hid);
        hRoot.put("method", "toString");
        readBack.put("root", hRoot);
        readBack.put("readOnly", true);
        JSONObject strRes = engine.dispatch("reflect.eval", readBack, false);
        assertEquals("Lynkco-05", strRes.getString("result"));

        JSONObject relParams = new JSONObject();
        relParams.put("handleId", hid);
        JSONObject relRes = engine.dispatch("reflect.release", relParams, false);
        assertTrue(relRes.getBoolean("released"));
        assertEquals(0, relRes.getInt("remaining"));
    }

    private static boolean isOrgJsonAvailable() {
        try {
            JSONObject test = new JSONObject();
            test.put("probe", "ok");
            return "ok".equals(test.optString("probe"));
        } catch (Throwable t) {
            return false;
        }
    }
}
