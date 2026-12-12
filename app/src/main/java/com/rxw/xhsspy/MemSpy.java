package com.rxw.xhsspy;

import android.app.Activity;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * MemSpy —— 在小红书进程里"随便看、随便改"。
 *
 * 都是 Xposed 里能做的事，以前只用来 hook，现在做成可远程调用的工具：
 *
 *   class_info   一个类的父类、字段、方法全签名 —— 找 hook 点从这里开始
 *   obj_find     在整个对象图里找某个类的实例（从 Application / Activity / 根 View 出发 BFS）
 *   obj_fields   把某个对象（句柄）的字段值全打出来
 *   obj_set      改对象的字段值
 *   obj_call     调对象的方法（带参数）
 *   statics      列静态字段，改全局开关就靠它
 *   set_static   改静态字段
 *   hook_method  运行时挂任意方法，入参 / 返回值 / 耗时 / 调用栈写 mem.log
 *   unhook       全撤
 *   threads      所有线程 + 栈，找定时器和死循环
 *   hprof        导堆（能导就导，导不了给提示）
 *
 * 句柄是这么回事：obj_find 找到的实例登记成 h1/h2/...（最多留 200 个，老的自动踢），
 * 后续 obj_fields / obj_set / obj_call 就用这个句柄指过去。
 */
public class MemSpy {

    /** 句柄表，太老的自动淘汰，别把进程撑爆 */
    static final LinkedHashMap<String, Object> OBJ =
            new LinkedHashMap<String, Object>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object> e) {
                    return size() > 200;
                }
            };
    static int sSeq = 0;

    static final Map<Class<?>, Field[]> sFieldCache = new HashMap<>();

    static final Map<String, Set<XC_MethodHook.Unhook>> sHooks =
            new LinkedHashMap<String, Set<XC_MethodHook.Unhook>>();
    static volatile long sHookCount = 0;
    static volatile long sHookLimit = 3000;
    /** 每个方法每秒最多记多少条，超了直接丢 —— 不然热方法能把手机写死 */
    static volatile long sWin = 0;
    static volatile long sWinCnt = 0;
    /** hook 挂上后多久自动撤 */
    static volatile int sHookTtlSec = 180;

    static boolean allow() {
        long now = System.currentTimeMillis();
        synchronized (MemSpy.class) {
            if (now - sWin > 1000) {
                sWin = now;
                sWinCnt = 0;
            }
            return sWinCnt++ < 60;
        }
    }

    // ------------------------------------------------------------ 类加载器 / 类查找

    static List<ClassLoader> loaders() {
        List<ClassLoader> ls = new ArrayList<>();
        try {
            if (XhsSpy.sApp != null) {
                for (ClassLoader c = XhsSpy.sApp.getClassLoader(); c != null; c = c.getParent()) {
                    if (!ls.contains(c)) ls.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            for (ClassLoader c = Thread.currentThread().getContextClassLoader(); c != null; c = c.getParent()) {
                if (!ls.contains(c)) ls.add(c);
            }
        } catch (Throwable ignored) {
        }
        try {
            for (Activity a : UiSpy.activities()) {
                ClassLoader c = a.getClassLoader();
                if (c != null && !ls.contains(c)) ls.add(c);
            }
        } catch (Throwable ignored) {
        }
        ClassLoader own = MemSpy.class.getClassLoader();
        if (own != null && !ls.contains(own)) ls.add(own);
        return ls;
    }

    /** 支持全名，也支持简名（自动在 dex 类表里找后缀匹配） */
    static Class<?> findCls(String name) {
        if (name == null) return null;
        String n = name.trim();
        if (n.isEmpty()) return null;
        for (ClassLoader l : loaders()) {
            try {
                Class<?> c = XposedHelpers.findClass(n, l);
                if (c != null) return c;
            } catch (Throwable ignored) {
            }
        }
        try {
            return Class.forName(n);
        } catch (Throwable ignored) {
        }
        if (n.indexOf('.') < 0) {
            String hit = null;
            int cnt = 0;
            for (String s : UiSpy.dexNames()) {
                if (!s.equals(n) && !s.endsWith("." + n)) continue;
                hit = s;
                if (++cnt > 1 && !s.equals(n)) break;
            }
            if (hit != null) {
                for (ClassLoader l : loaders()) {
                    try {
                        Class<?> c = XposedHelpers.findClass(hit, l);
                        if (c != null) return c;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    /** 本类 + 所有父类的字段 */
    static Field[] fieldsOf(Class<?> c) {
        Field[] c0 = sFieldCache.get(c);
        if (c0 != null) return c0;
        List<Field> out = new ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Field[] fs;
            try {
                fs = k.getDeclaredFields();
            } catch (Throwable t) {
                continue;
            }
            for (Field f : fs) out.add(f);
        }
        Field[] arr = out.toArray(new Field[0]);
        try {
            sFieldCache.put(c, arr);
        } catch (Throwable ignored) {
        }
        return arr;
    }

    static Field fieldOf(Class<?> c, String name) {
        for (Field f : fieldsOf(c)) if (f.getName().equals(name)) return f;
        return null;
    }

    static Object getFld(Object o, Field f) {
        try {
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable t) {
            try {
                return XposedHelpers.getObjectField(o, f.getName());
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    static String shortType(Object v) {
        if (v == null) return "null";
        String n = v.getClass().getName();
        if (v instanceof String) return "String";
        int i = n.lastIndexOf('.');
        return i < 0 ? n : n.substring(i + 1);
    }

    /** 值 -> 一行可读文本，长字符串截断，对象只给类名和 identityHash */
    static String show(Object v) {
        if (v == null) return "null";
        try {
            if (v instanceof String) {
                String s = (String) v;
                return "\"" + (s.length() > 120 ? s.substring(0, 120) + "…" : s) + "\"";
            }
            if (v instanceof CharSequence) {
                String s = v.toString();
                return "\"" + (s.length() > 120 ? s.substring(0, 120) + "…" : s) + "\"";
            }
            if (v instanceof Number || v instanceof Boolean || v instanceof Character) return String.valueOf(v);
            if (v.getClass().isArray()) return shortType(v) + "[len=" + java.lang.reflect.Array.getLength(v) + "]";
            if (v instanceof Collection) return shortType(v) + "[size=" + ((Collection<?>) v).size() + "]";
            if (v instanceof Map) return shortType(v) + "[size=" + ((Map<?, ?>) v).size() + "]";
        } catch (Throwable ignored) {
        }
        return shortType(v) + "@" + Integer.toHexString(System.identityHashCode(v));
    }

    // ------------------------------------------------------------ 句柄

    static String reg(Object o) {
        synchronized (OBJ) {
            for (Map.Entry<String, Object> e : OBJ.entrySet()) {
                if (e.getValue() == o) return e.getKey();
            }
            String k = "h" + (++sSeq);
            OBJ.put(k, o);
            return k;
        }
    }

    static Object of(String handle) {
        if (handle == null) return null;
        String h = handle.trim();
        synchronized (OBJ) {
            Object o = OBJ.get(h);
            if (o != null) return o;
        }
        for (Map.Entry<String, Object> e : new ArrayList<>(OBJ.entrySet())) {
            if (e.getKey().equalsIgnoreCase(h)) return e.getValue();
        }
        return null;
    }

    // ------------------------------------------------------------ class_info

    public static String classInfo(String spec, String q) {
        Class<?> c = findCls(spec);
        if (c == null) return "找不到类: " + spec + "\n（给全名，或者先用 dex_classes 搜）";
        String key = q == null ? "" : q.trim().toLowerCase(java.util.Locale.US);
        StringBuilder sb = new StringBuilder();
        sb.append(c.getName()).append('\n');
        sb.append("  修饰: ").append(Modifier.toString(c.getModifiers())).append('\n');
        Class<?> sup = c.getSuperclass();
        sb.append("  父类: ").append(sup == null ? "-" : sup.getName()).append('\n');
        try {
            Class<?>[] is = c.getInterfaces();
            if (is.length > 0) {
                sb.append("  接口:");
                for (Class<?> i : is) sb.append(' ').append(i.getName());
                sb.append('\n');
            }
        } catch (Throwable ignored) {
        }
        sb.append("---- 字段 ----\n");
        int nf = 0;
        for (Field f : fieldsOf(c)) {
            String line = (Modifier.isStatic(f.getModifiers()) ? "static " : "") + f.getType().getSimpleName() + " " + f.getName();
            if (!key.isEmpty() && !line.toLowerCase(java.util.Locale.US).contains(key)) continue;
            sb.append("  ").append(line).append('\n');
            if (++nf > 400) {
                sb.append("  …\n");
                break;
            }
        }
        sb.append("---- 方法 ----\n");
        int nm = 0;
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            Method[] ms;
            try {
                ms = k.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }
            for (Method m : ms) {
                StringBuilder l = new StringBuilder();
                l.append(Modifier.isStatic(m.getModifiers()) ? "static " : "")
                        .append(m.getReturnType().getSimpleName()).append(' ').append(m.getName()).append('(');
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (i > 0) l.append(", ");
                    l.append(ps[i].getSimpleName());
                }
                l.append(')');
                String line = l.toString();
                if (!key.isEmpty() && !line.toLowerCase(java.util.Locale.US).contains(key)) continue;
                sb.append("  ").append(line).append('\n');
                if (++nm > 500) {
                    sb.append("  …\n");
                    break;
                }
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ obj_find（对象图 BFS）

    static List<Object> seeds() {
        List<Object> s = new ArrayList<>();
        try {
            android.content.Context app = XhsSpy.sApp;
            if (app != null) s.add(app);
        } catch (Throwable ignored) {
        }
        try {
            s.addAll(UiSpy.activities());
        } catch (Throwable ignored) {
        }
        try {
            s.addAll(UiSpy.roots());
        } catch (Throwable ignored) {
        }
        synchronized (OBJ) {
            s.addAll(OBJ.values());
        }
        return s;
    }

    /**
     * 从种子对象出发，沿字段往下走，把目标类的实例全揪出来。
     * depth 控制走多深（默认 4），cap 控制总共碰多少个对象（默认 30000）。
     */
    public static String objFind(String spec, int depth, int cap, int max) {
        Class<?> target = findCls(spec);
        if (target == null) return "找不到类: " + spec;
        if (depth <= 0) depth = 4;
        if (depth > 8) depth = 8;
        if (cap <= 0) cap = 30000;
        if (max <= 0) max = 40;
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        Deque<Object[]> q = new ArrayDeque<>();
        for (Object s : seeds()) {
            if (s != null && seen.put(s, Boolean.TRUE) == null) q.add(new Object[]{s, 0});
        }
        List<Object> hits = new ArrayList<>();
        int visited = 0;
        while (!q.isEmpty() && visited < cap && hits.size() < max) {
            Object[] cur = q.poll();
            Object o = cur[0];
            int d = (Integer) cur[1];
            visited++;
            try {
                if (target.isInstance(o)) hits.add(o);
            } catch (Throwable ignored) {
            }
            if (d >= depth) continue;
            for (Object child : childrenOf(o)) {
                if (child == null) continue;
                if (seen.put(child, Boolean.TRUE) == null) q.add(new Object[]{child, d + 1});
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("目标 ").append(target.getName()).append(" 命中 ").append(hits.size())
                .append(" 个（走过 ").append(visited).append(" 个对象，深度 ").append(depth).append("）\n");
        for (Object o : hits) {
            sb.append(reg(o)).append("  ").append(show(o)).append('\n');
        }
        if (hits.isEmpty()) sb.append("(没命中：加深 depth，或者先把相关页面打开再找)\n");
        return sb.toString();
    }

    /** 一个对象能"往下走"的引用：字段值 + 集合元素 + Map 的 value */
    static List<Object> childrenOf(Object o) {
        List<Object> out = new ArrayList<>();
        try {
            if (o instanceof Collection) {
                Collection<?> c = (Collection<?>) o;
                if (c.size() <= 500) for (Object e : c) if (e != null) out.add(e);
                return out;
            }
            if (o instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) o;
                if (m.size() <= 500) for (Object v : m.values()) if (v != null) out.add(v);
                return out;
            }
            if (o.getClass().isArray()) {
                int n = java.lang.reflect.Array.getLength(o);
                if (n <= 500) {
                    for (int i = 0; i < n; i++) {
                        Object e = java.lang.reflect.Array.get(o, i);
                        if (e != null) out.add(e);
                    }
                }
                return out;
            }
            Class<?> k = o.getClass();
            String kn = k.getName();
            if (kn.startsWith("java.lang.") || kn.startsWith("android.text.Spannable")) return out;
            for (Field f : fieldsOf(k)) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> t = f.getType();
                if (t.isPrimitive() || t == String.class || t == Integer.class || t == Long.class
                        || t == Boolean.class || t == Float.class || t == Double.class) continue;
                Object v = getFld(o, f);
                if (v != null && v != o) out.add(v);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 只要第一个实例，给脚本桥用 */
    static Object firstInstance(Class<?> target, int depth) {
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        Deque<Object[]> q = new ArrayDeque<>();
        for (Object s0 : seeds()) {
            if (s0 != null && seen.put(s0, Boolean.TRUE) == null) q.add(new Object[]{s0, 0});
        }
        int visited = 0;
        while (!q.isEmpty() && visited < 30000) {
            Object[] cur = q.poll();
            Object o = cur[0];
            int d = (Integer) cur[1];
            visited++;
            try {
                if (target.isInstance(o)) return o;
            } catch (Throwable ignored) {
            }
            if (d >= depth) continue;
            for (Object ch : childrenOf(o)) {
                if (ch != null && seen.put(ch, Boolean.TRUE) == null) q.add(new Object[]{ch, d + 1});
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 句柄上的读写

    public static String objFields(String handle, String filter, int depth) {
        Object o = of(handle);
        if (o == null) return "句柄不存在: " + handle + "（先 obj_find）";
        String key = filter == null ? "" : filter.trim().toLowerCase(java.util.Locale.US);
        StringBuilder sb = new StringBuilder();
        sb.append(handle).append(" = ").append(o.getClass().getName())
                .append('@').append(Integer.toHexString(System.identityHashCode(o))).append('\n');
        dumpObj(o, key, "", depth <= 0 ? 0 : Math.min(depth, 3), sb, new int[]{0});
        return sb.toString();
    }

    static void dumpObj(Object o, String key, String prefix, int depth, StringBuilder sb, int[] lines) {
        for (Field f : fieldsOf(o.getClass())) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            String nm = f.getName();
            if (!key.isEmpty() && !nm.toLowerCase(java.util.Locale.US).contains(key)) continue;
            Object v = getFld(o, f);
            sb.append("  ").append(prefix).append(nm).append(" = ").append(show(v)).append('\n');
            if (++lines[0] > 600) return;
            if (depth > 0 && v != null && !v.getClass().getName().startsWith("java.") && !(v instanceof CharSequence)
                    && !v.getClass().isArray() && !(v instanceof Collection) && !(v instanceof Map)) {
                dumpObj(v, key, prefix + "  ", depth - 1, sb, lines);
                if (lines[0] > 600) return;
            }
        }
    }

    static Object conv(Class<?> t, String v) {
        if (v == null) return null;
        String s = v.trim();
        if ("null".equalsIgnoreCase(s)) return null;
        try {
            if (t == int.class || t == Integer.class) return Integer.valueOf(s);
            if (t == long.class || t == Long.class) return Long.valueOf(s);
            if (t == boolean.class || t == Boolean.class) return Boolean.valueOf(s);
            if (t == float.class || t == Float.class) return Float.valueOf(s);
            if (t == double.class || t == Double.class) return Double.valueOf(s);
            if (t == short.class || t == Short.class) return Short.valueOf(s);
            if (t == byte.class || t == Byte.class) return Byte.valueOf(s);
            if (t == char.class || t == Character.class) return s.charAt(0);
            if (t == String.class || t == CharSequence.class) return s;
            if (t.isEnum()) {
                for (Object e : t.getEnumConstants()) if (String.valueOf(e).equals(s)) return e;
                return null;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static boolean setFld(Object o, Field f, Object val) {
        try {
            f.setAccessible(true);
            if (f.getType() == int.class) f.setInt(o, ((Number) val).intValue());
            else if (f.getType() == long.class) f.setLong(o, ((Number) val).longValue());
            else if (f.getType() == boolean.class) f.setBoolean(o, (Boolean) val);
            else if (f.getType() == float.class) f.setFloat(o, ((Number) val).floatValue());
            else if (f.getType() == double.class) f.setDouble(o, ((Number) val).doubleValue());
            else if (f.getType() == short.class) f.setShort(o, ((Number) val).shortValue());
            else if (f.getType() == byte.class) f.setByte(o, ((Number) val).byteValue());
            else if (f.getType() == char.class) f.setChar(o, (Character) val);
            else f.set(o, val);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String objSet(String handle, String field, String value) {
        Object o = of(handle);
        if (o == null) return "句柄不存在: " + handle;
        Field f = fieldOf(o.getClass(), field);
        if (f == null) return "对象里没有字段 " + field + "（先 obj_fields 看看）";
        Object old = getFld(o, f);
        Object val = conv(f.getType(), value);
        if (!setFld(o, f, val)) return "写入失败（类型不对？字段是 " + f.getType().getSimpleName() + "）";
        return handle + "." + field + " : " + show(old) + " -> " + show(getFld(o, f));
    }

    public static String objCall(String handle, String method, String args) {
        Object o = of(handle);
        if (o == null) return "句柄不存在: " + handle;
        Object[] a = parseArgs(args);
        Method best = null;
        int bestScore = -1;
        for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
            Method[] ms;
            try {
                ms = k.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }
            for (Method m : ms) {
                if (!m.getName().equals(method)) continue;
                if (m.getParameterTypes().length != a.length) continue;
                int score = 0;
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (a[i] == null) score++;
                    else if (ps[i].isInstance(a[i])) score += 2;
                }
                if (score > bestScore) {
                    best = m;
                    bestScore = score;
                }
            }
        }
        if (best == null) return "找不到方法 " + method + "(" + a.length + " 个参数)";
        try {
            best.setAccessible(true);
            // 参数都是字符串进来的，按形参类型现转一次，不然 openDrawer(3) 这种必炸
            Class<?>[] ps = best.getParameterTypes();
            Object[] real = new Object[a.length];
            for (int i = 0; i < a.length; i++) {
                Object v = a[i];
                if (v == null) {
                    real[i] = null;
                    continue;
                }
                if (ps[i].isInstance(v)) {
                    real[i] = v;
                    continue;
                }
                Object c2 = conv(ps[i], String.valueOf(v));
                real[i] = c2 != null ? c2 : v;
            }
            Object r = best.invoke(o, real);
            return "返回: " + show(r);
        } catch (Throwable t) {
            Throwable c = t.getCause() == null ? t : t.getCause();
            return "调用抛异常: " + c;
        }
    }

    static Object[] parseArgs(String args) {
        if (args == null || args.trim().isEmpty()) return new Object[0];
        String[] parts = args.split("\\|");
        Object[] out = new Object[parts.length];
        for (int i = 0; i < parts.length; i++) {
            out[i] = conv(String.class, parts[i].trim());
        }
        return out;
    }

    // ------------------------------------------------------------ 静态字段

    public static String statics(String spec, String filter) {
        Class<?> c = findCls(spec);
        if (c == null) return "找不到类: " + spec;
        String key = filter == null ? "" : filter.trim().toLowerCase(java.util.Locale.US);
        StringBuilder sb = new StringBuilder();
        sb.append(c.getName()).append(" 静态字段\n");
        int n = 0;
        for (Field f : fieldsOf(c)) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            String nm = f.getName();
            if (!key.isEmpty() && !nm.toLowerCase(java.util.Locale.US).contains(key)) continue;
            sb.append("  ").append(f.getType().getSimpleName()).append(' ').append(nm)
                    .append(" = ").append(show(getFld(null, f))).append('\n');
            if (++n > 300) {
                sb.append("  …\n");
                break;
            }
        }
        if (n == 0) sb.append("  (没有命中的静态字段)\n");
        return sb.toString();
    }

    public static String setStatic(String spec, String field, String value) {
        Class<?> c = findCls(spec);
        if (c == null) return "找不到类: " + spec;
        Field f = fieldOf(c, field);
        if (f == null) return "没有字段 " + field;
        Object old = getFld(null, f);
        Object val = conv(f.getType(), value);
        if (!setFld(null, f, val))
            return "写入失败（" + f.getType().getSimpleName() + " 还是 final？）";
        return c.getSimpleName() + "." + field + " : " + show(old) + " -> " + show(getFld(null, f));
    }

    // ------------------------------------------------------------ hook 任意方法

    public static String hookMethod(String spec, String filter) {
        int hash = spec == null ? -1 : spec.indexOf('#');
        if (hash <= 0) return "格式: 类名#方法名，例如 com.xingin.xhs.Foo#bar";
        String clsName = spec.substring(0, hash).trim();
        String mn = spec.substring(hash + 1).trim();
        if (mn.isEmpty()) return "方法名不能空";
        Class<?> c = findCls(clsName);
        if (c == null) return "找不到类: " + clsName;
        if (sHooks.containsKey(spec)) return "已经挂着了: " + spec + "（要重挂先 unhook）";
        final String key = filter == null ? "" : filter.trim();
        final String tag = c.getSimpleName() + "#" + mn;
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (sHookCount > sHookLimit || !allow()) return;
                try {
                    if (!key.isEmpty()) {
                        StringBuilder all = new StringBuilder();
                        for (Object a : p.args) all.append(show(a)).append(' ');
                        if (!all.toString().contains(key)) return;
                    }
                    sHookCount++;
                    StringBuilder sb = new StringBuilder();
                    sb.append('[').append(sHookCount).append("] ").append(tag).append(' ');
                    Object self = p.thisObject;
                    if (self != null) sb.append("self=").append(show(self)).append(' ');
                    Object[] as = p.args;
                    for (int i = 0; i < as.length; i++) sb.append("a").append(i).append('=').append(show(as[i])).append(' ');
                    sb.append('\n');
                    XhsSpy.log("mem", sb.toString());
                } catch (Throwable ignored) {
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                if (sHookCount > sHookLimit || !allow()) return;
                try {
                    if (!key.isEmpty()) {
                        StringBuilder all = new StringBuilder();
                        for (Object a : p.args) all.append(show(a)).append(' ');
                        if (!all.toString().contains(key)) return;
                    }
                    XhsSpy.log("mem", "    -> " + (p.hasThrowable()
                            ? "throw " + p.getThrowable() : show(p.getResult())) + '\n');
                } catch (Throwable ignored) {
                }
            }
        };
        try {
            Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(c, mn, cb);
            if (set == null || set.isEmpty()) return "没挂上，类里没有方法 " + mn;
            sHooks.put(spec, set);
            // 到点自己撤，别指望人记得
            final String key2 = spec;
            final Set<XC_MethodHook.Unhook> mine = set;
            Thread ttl = new Thread(() -> {
                try {
                    Thread.sleep(sHookTtlSec * 1000L);
                } catch (Throwable ignored) {
                    return;
                }
                if (sHooks.get(key2) != mine) return;
                sHooks.remove(key2);
                for (XC_MethodHook.Unhook u : mine) {
                    try {
                        u.unhook();
                    } catch (Throwable ignored) {
                    }
                }
                XhsSpy.log("mem", "hook 到点自动撤: " + key2);
            }, "XhsSpyHookTTL");
            ttl.setDaemon(true);
            ttl.start();
            return "已挂上 " + clsName + "#" + mn + "（" + set.size() + " 个重载）"
                    + (key.isEmpty() ? "" : " 关键词=" + key)
                    + "\n看 tail_log name=mem；" + sHookTtlSec + " 秒后自动撤，也能 unhook 手动清。上限 " + sHookLimit + " 条，每秒最多 60 条。";
        } catch (Throwable t) {
            return "挂钩失败: " + t;
        }
    }

    public static String unhook() {
        int n = 0;
        for (Set<XC_MethodHook.Unhook> set : sHooks.values()) {
            for (XC_MethodHook.Unhook u : set) {
                try {
                    u.unhook();
                    n++;
                } catch (Throwable ignored) {
                }
            }
        }
        sHooks.clear();
        long hits = sHookCount;
        sHookCount = 0;
        return "已撤 " + n + " 个 hook，期间累计记录 " + hits + " 条。";
    }

    public static String hookList() {
        if (sHooks.isEmpty()) return "当前没有挂着的 hook。累计 " + sHookCount + " 条。";
        StringBuilder sb = new StringBuilder("已挂 " + sHooks.size() + " 个，累计记录 " + sHookCount + " 条:\n");
        for (Map.Entry<String, Set<XC_MethodHook.Unhook>> e : sHooks.entrySet()) {
            sb.append("  ").append(e.getKey()).append(" (").append(e.getValue().size()).append(")\n");
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 线程

    public static String threads(String filter) {
        String key = filter == null ? "" : filter.trim().toLowerCase(java.util.Locale.US);
        StringBuilder sb = new StringBuilder();
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        sb.append("进程 pid=").append(android.os.Process.myPid())
                .append(" 线程数=").append(all.size()).append('\n');
        for (Map.Entry<Thread, StackTraceElement[]> e : all.entrySet()) {
            Thread t = e.getKey();
            if (!key.isEmpty() && !t.getName().toLowerCase(java.util.Locale.US).contains(key)) continue;
            sb.append("\n[").append(t.getId()).append("] ").append(t.getName())
                    .append("  ").append(t.getState());
            StackTraceElement[] st = e.getValue();
            int n = 0;
            for (StackTraceElement s : st) {
                String cn = s.getClassName();
                if (cn.startsWith("java.lang.Thread") || cn.startsWith("com.rxw.xhsspy")) continue;
                sb.append("\n    at ").append(cn).append('.').append(s.getMethodName())
                        .append('(').append(s.getFileName()).append(':').append(s.getLineNumber()).append(')');
                if (++n >= 10) break;
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 堆

    public static String hprof() {
        java.io.File f = new java.io.File(XhsSpy.outDir(), "heap.hprof");
        try {
            android.os.Debug.dumpHprofData(f.getAbsolutePath());
            return "已导出 " + f.getAbsolutePath() + "（" + (f.length() / 1024 / 1024) + " MB）\n"
                    + "拿不到文件的话说明这进程不是 debuggable，别折腾了。";
        } catch (Throwable t) {
            Runtime r = Runtime.getRuntime();
            return "dump 失败: " + t + "\n（非 debuggable 进程导不了堆）\n"
                    + "能看的是：已分配 " + (r.totalMemory() / 1048576) + "MB / 上限 "
                    + (r.maxMemory() / 1048576) + "MB / 空闲 " + (r.freeMemory() / 1048576) + "MB";
        }
    }
}
