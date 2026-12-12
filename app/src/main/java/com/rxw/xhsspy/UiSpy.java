package com.rxw.xhsspy;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * UiSpy —— 让模块能"看"界面，也能"听"界面。
 *
 * 为什么加这套东西：
 *   Debug.getLoadedClasses() 在没开调试的进程里是空的，
 *   一搜 Drawer / Sidebar / Menu 全是 null，等于瞎子。
 *
 * 于是换一条路 —— 不看类名，直接看 View 树：
 *   1. tree   把所有窗口的 View 树摊平打出来（类名 + id + 文字 + 尺寸 + RecyclerView 的 adapter）
 *   2. find   按文字反查（"社区公约" 一搜，那条链上每一层的类名就全暴露了）
 *   3. hook   钩 TextView.setText，谁写的、从哪写的，带调用栈记进 ui.log
 *   4. dex    直接从 dex 里扒类名，不需要 debuggable
 *
 * 核心好处：不依赖任何已知类名。你只要告诉我屏幕上有什么字，我就能顺藤摸到类。
 */
public class UiSpy {

    /** 单次 dump 最多多少个节点，防止主线程卡死 */
    static final int HARD_MAX = 6000;

    static volatile String sHookKey = null;
    static volatile Set<XC_MethodHook.Unhook> sHookUnhooks = null;
    static volatile int sHookHits = 0;

    // ------------------------------------------------------------ 根 View

    /** 所有已挂到 WindowManager 的根 View（Dialog / Popup / Drawer 都在里面） */
    static List<View> roots() {
        List<View> out = new ArrayList<>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = XposedHelpers.callStaticMethod(wmg, "getInstance");
            Object views = XposedHelpers.getObjectField(inst, "mViews");
            if (views instanceof List) {
                for (Object o : (List<?>) views) {
                    if (o instanceof View && !out.contains(o)) out.add((View) o);
                }
            }
        } catch (Throwable ignored) {
        }
        // 光靠 WindowManagerGlobal 会漏：小红书的界面有时挂在别的窗口上，
        // 以前只有 mViews 为空才去问 Activity，结果只看到悬浮窗那一层。
        // 现在两边都收，按对象去重。
        for (Activity a : activities()) {
            try {
                View d = a.getWindow() == null ? null : a.getWindow().getDecorView();
                if (d == null) continue;
                boolean dup = false;
                for (View x : out) if (x == d) { dup = true; break; }
                if (!dup) out.add(d);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 当前进程里活着的 Activity（ActivityThread.mActivities 里翻） */
    static List<Activity> activities() {
        List<Activity> out = new ArrayList<>();
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object cur = XposedHelpers.callStaticMethod(at, "currentActivityThread");
            Object map = XposedHelpers.getObjectField(cur, "mActivities");
            if (map instanceof java.util.Map) {
                for (Object rec : ((java.util.Map<?, ?>) map).values()) {
                    if (rec == null) continue;
                    Object a = XposedHelpers.getObjectField(rec, "activity");
                    if (a instanceof Activity) out.add((Activity) a);
                }
            }
        } catch (Throwable ignored) {
        }
        if (out.isEmpty() && XhsSpy.sActivity != null) out.add(XhsSpy.sActivity);
        return out;
    }

    // ------------------------------------------------------------ 单节点描述

    static String idOf(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID || id == 0) return "";
            try {
                if (v.getResources() != null) return v.getResources().getResourceEntryName(id);
            } catch (Throwable ignored) {
            }
            return "0x" + Integer.toHexString(id);
        } catch (Throwable ignored) {
        }
        return "";
    }

    static String textOf(View v) {
        StringBuilder t = new StringBuilder();
        try {
            if (v instanceof TextView) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null) t.append(cs);
            }
        } catch (Throwable ignored) {
        }
        try {
            CharSequence cd = v.getContentDescription();
            if (cd != null && cd.length() > 0) {
                if (t.length() > 0) t.append(" | ");
                t.append("desc=").append(cd);
            }
        } catch (Throwable ignored) {
        }
        String s = t.toString().replace('\n', ' ').replace('\r', ' ').trim();
        if (s.length() > 90) s = s.substring(0, 90) + "…";
        return s;
    }

    /** RecyclerView / ListView 就把 adapter 类名和条目数一起吐出来，这是定位侧边栏的关键 */
    static String adapterOf(View v) {
        String cn = v.getClass().getName().toLowerCase(Locale.US);
        try {
            if (cn.contains("recyclerview")) {
                Object ad = XposedHelpers.callMethod(v, "getAdapter");
                if (ad == null) return "  adapter=null";
                int n = -1;
                try {
                    Object c = XposedHelpers.callMethod(ad, "getItemCount");
                    if (c instanceof Integer) n = (Integer) c;
                } catch (Throwable ignored) {
                }
                return "  adapter=" + ad.getClass().getName() + " items=" + n;
            }
            if (cn.contains("listview")) {
                Object ad = XposedHelpers.callMethod(v, "getAdapter");
                if (ad == null) return "  adapter=null";
                int n = ((android.widget.ListView) v).getCount();
                return "  adapter=" + ad.getClass().getName() + " items=" + n;
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    static String describe(View v) {
        StringBuilder l = new StringBuilder();
        l.append(v.getClass().getName());
        String id = idOf(v);
        if (!id.isEmpty()) l.append(" #").append(id);
        int vis = v.getVisibility();
        if (vis != View.VISIBLE) l.append(" vis=").append(vis == View.INVISIBLE ? "invis" : "gone");
        int w = v.getWidth(), h = v.getHeight();
        if (w > 0 || h > 0) l.append(' ').append(w).append('x').append(h);
        String t = textOf(v);
        if (!t.isEmpty()) l.append(" \"").append(t).append('"');
        l.append(adapterOf(v));
        return l.toString();
    }

    /** 摊平成 "深度:描述" 的行，方便后面按关键词过滤还能挂上祖先 */
    static void flat(View v, int depth, List<String> out, int max) {
        if (v == null || out.size() >= max) return;
        out.add(depth + ":" + describe(v));
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            for (int i = 0; i < n && out.size() < max; i++) {
                View c;
                try {
                    c = g.getChildAt(i);
                } catch (Throwable ignored) {
                    continue;
                }
                flat(c, depth + 1, out, max);
            }
        }
    }

    static int depthOf(String s) {
        int i = s.indexOf(':');
        try {
            return Integer.parseInt(s.substring(0, i));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    static String bodyOf(String s) {
        int i = s.indexOf(':');
        return i < 0 ? s : s.substring(i + 1);
    }

    static String pad(int d) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < d && i < 40; i++) sb.append("  ");
        return sb.toString();
    }

    /** 这个根 View 属于哪个 Activity，方便对号入座 */
    static String ownerOf(View root) {
        try {
            for (Activity a : activities()) {
                if (a.getWindow() != null && a.getWindow().getDecorView() == root) {
                    return "  <- " + a.getClass().getName();
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    // ------------------------------------------------------------ 对外：整棵树

    /** 全量 View 树。q 为空就全打，非空只打命中行 + 它的祖先链 */
    public static String tree(String q, int max) {
        if (max <= 0 || max > HARD_MAX) max = 1500;
        String key = q == null ? "" : q.trim();
        StringBuilder sb = new StringBuilder();
        List<View> rs = roots();
        sb.append("pid=").append(android.os.Process.myPid())
                .append(" 窗口=").append(rs.size());
        if (!key.isEmpty()) sb.append(" 过滤=\"").append(key).append('"');
        sb.append('\n');
        if (rs.isEmpty()) {
            sb.append("(这个进程没有窗口，可能在后台 —— 切进程或打开页面再试)\n");
            return sb.toString();
        }
        String lk = key.toLowerCase(Locale.US);
        for (int i = 0; i < rs.size(); i++) {
            List<String> lines = new ArrayList<>();
            try {
                flat(rs.get(i), 0, lines, max);
            } catch (Throwable t) {
                sb.append("窗口 ").append(i).append(" 遍历失败: ").append(t).append('\n');
                continue;
            }
            sb.append("==== 窗口 ").append(i).append(" (").append(lines.size()).append(" 节点)")
                    .append(ownerOf(rs.get(i))).append(" ====\n");
            if (key.isEmpty()) {
                for (String s : lines) sb.append(pad(depthOf(s))).append(bodyOf(s)).append('\n');
            } else {
                sb.append(filtered(lines, lk));
            }
        }
        return sb.toString();
    }

    /** 只留命中行和它们的祖先，祖先挂上了才知道往哪钩 */
    static String filtered(List<String> lines, String key) {
        boolean[] keep = new boolean[lines.size()];
        int hits = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (!bodyOf(lines.get(i)).toLowerCase(Locale.US).contains(key)) continue;
            hits++;
            keep[i] = true;
            int d = depthOf(lines.get(i));
            for (int j = i - 1; j >= 0 && d > 0; j--) {
                int dj = depthOf(lines.get(j));
                if (dj < d) {
                    keep[j] = true;
                    d = dj;
                }
            }
        }
        if (hits == 0) return "(没命中，这个窗口里没有这几个字)\n";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (keep[i]) sb.append(pad(depthOf(lines.get(i)))).append(bodyOf(lines.get(i))).append('\n');
        }
        sb.append("命中 ").append(hits).append(" 处\n");
        return sb.toString();
    }

    /** 本机 + 所有上报过端口的小红书进程，一起扫 */
    public static String treeAll(String q, int max) {
        StringBuilder sb = new StringBuilder();
        sb.append("== 本进程 ==").append('\n').append(tree(q, max));
        for (int p : ProcHub.otherPorts()) {
            String body = XhsSpy.httpGet("http://127.0.0.1:" + p + "/uitree?max=" + max
                    + "&q=" + enc(q == null ? "" : q), 15000);
            if (body == null || body.trim().isEmpty()) continue;
            sb.append("== 端口 ").append(p).append(" ==").append('\n').append(body).append('\n');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 对外：按文字找

    public static String find(String q) {
        String key = q == null ? "" : q.trim();
        if (key.isEmpty()) return "给我一段界面上的文字，比如 ui_find q=社区公约";
        return tree(key, 4000);
    }

    // ------------------------------------------------------------ 对外：监听 setText

    public static String hookText(String q) {
        String key = q == null ? "" : q.trim();
        if (key.isEmpty() || "off".equalsIgnoreCase(key)) {
            Set<XC_MethodHook.Unhook> set = sHookUnhooks;
            sHookUnhooks = null;
            sHookKey = null;
            if (set != null) {
                for (XC_MethodHook.Unhook u : set) {
                    try {
                        u.unhook();
                    } catch (Throwable ignored) {
                    }
                }
            }
            return "已关闭 TextView 监听，期间累计命中 " + sHookHits + " 次。";
        }
        if (sHookUnhooks != null) hookText("off");
        sHookKey = key.toLowerCase(Locale.US);
        sHookHits = 0;
        try {
            Set<XC_MethodHook.Unhook> set = XposedBridge.hookAllMethods(
                    android.widget.TextView.class, "setText", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam p) {
                            String k = sHookKey;
                            if (k == null) return;
                            try {
                                if (p.args == null || p.args.length == 0) return;
                                Object o = p.args[0];
                                if (o == null) return;
                                String s = String.valueOf(o);
                                if (s.length() < 2) return;
                                if (!s.toLowerCase(Locale.US).contains(k)) return;
                                sHookHits++;
                                XhsSpy.log("ui", "setText#" + sHookHits + " \"" + s + "\"\n" + stack());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            sHookUnhooks = set;
            // 60 秒后自动关，免得人忘了撤，setText 被钩着不放
            final Set<XC_MethodHook.Unhook> mine = set;
            Thread ttl = new Thread(() -> {
                try {
                    Thread.sleep(60000L);
                } catch (Throwable ignored) {
                    return;
                }
                if (sHookUnhooks == mine) hookText("off");
            }, "XhsSpyTextTTL");
            ttl.setDaemon(true);
            ttl.start();
            return "已监听 TextView.setText，关键词 \"" + key + "\"。触发一次就记一条到 ui.log，\n"
                    + "看完用 tail_log name=ui，60 秒后自动关；也可以 hook_text q=off 立刻关。";
        } catch (Throwable t) {
            return "挂钩失败: " + t;
        }
    }

    static String stack() {
        StackTraceElement[] st = new Throwable().getStackTrace();
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (StackTraceElement e : st) {
            String c = e.getClassName();
            if (c.startsWith("com.rxw.xhsspy") || c.startsWith("de.robv")
                    || c.startsWith("java.lang.Throwable") || c.startsWith("android.widget.TextView")) continue;
            sb.append("    at ").append(c).append('.').append(e.getMethodName())
                    .append('(').append(e.getFileName()).append(':').append(e.getLineNumber()).append(")\n");
            if (++n >= 16) break;
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 对外：dex 扒类名

    /** 不走 Debug，直接读 dex 的类表。App 没开调试也能用 */
    public static LinkedHashSet<String> dexNames() {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        // 1) 先试 BaseDexClassLoader —— 快且全
        List<ClassLoader> loads = new ArrayList<>();
        try {
            for (ClassLoader c = Thread.currentThread().getContextClassLoader(); c != null; c = c.getParent()) {
                loads.add(c);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (XhsSpy.sApp != null) {
                for (ClassLoader c = XhsSpy.sApp.getClassLoader(); c != null; c = c.getParent()) {
                    if (!loads.contains(c)) loads.add(c);
                }
            }
        } catch (Throwable ignored) {
        }
        loads.add(UiSpy.class.getClassLoader());
        for (ClassLoader c : loads) {
            if (c == null) continue;
            try {
                Object pl = XposedHelpers.getObjectField(c, "pathList");
                Object els = XposedHelpers.getObjectField(pl, "dexElements");
                if (!(els instanceof Object[])) continue;
                for (Object el : (Object[]) els) {
                    if (el == null) continue;
                    Object dex;
                    try {
                        dex = XposedHelpers.getObjectField(el, "dexFile");
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (dex == null) continue;
                    Object en = XposedHelpers.callMethod(dex, "entries");
                    if (!(en instanceof Enumeration)) continue;
                    Enumeration<?> e = (Enumeration<?>) en;
                    while (e.hasMoreElements()) {
                        Object o = e.nextElement();
                        if (o != null) names.add(String.valueOf(o));
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (!names.isEmpty()) return names;
        // 2) 兜底：把 apk 里的 dex 抠出来扫字符串表
        try {
            List<File> apks = new ArrayList<>();
            if (XhsSpy.sApp != null) {
                android.content.pm.ApplicationInfo ai = XhsSpy.sApp.getApplicationInfo();
                if (ai.sourceDir != null) apks.add(new File(ai.sourceDir));
                if (ai.splitSourceDirs != null) {
                    for (String s : ai.splitSourceDirs) if (s != null) apks.add(new File(s));
                }
            }
            for (File f : apks) {
                if (f == null || !f.exists()) continue;
                ZipFile zf = null;
                try {
                    zf = new ZipFile(f);
                    Enumeration<? extends ZipEntry> en = zf.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        if (e.getName() == null || !e.getName().endsWith(".dex")) continue;
                        InputStream is = null;
                        try {
                            is = zf.getInputStream(e);
                            scanDex(readAll(is), names);
                        } finally {
                            if (is != null) try {
                                is.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } finally {
                    if (zf != null) try {
                        zf.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return names;
    }

    static void scanDex(byte[] b, Set<String> out) {
        if (b == null) return;
        for (int i = 0; i + 4 < b.length; i++) {
            if (b[i] != 'L') continue;
            int j = i + 1;
            while (j < b.length) {
                byte c = b[j];
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                        || (c >= '0' && c <= '9') || c == '/' || c == '_' || c == '$' || c == '.';
                if (!ok) break;
                j++;
            }
            if (j > i + 4 && j < b.length && b[j] == ';') {
                String s = new String(b, i + 1, j - i - 1, Charset.forName("UTF-8"));
                if (s.indexOf('/') > 0) out.add(s.replace('/', '.'));
            }
        }
    }

    static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    public static String dexClasses(String q) {
        String key = q == null ? "" : q.trim().toLowerCase(Locale.US);
        LinkedHashSet<String> all = dexNames();
        if (all.isEmpty()) return "(扒不到类表，可能 ClassLoader 被壳替换了)";
        StringBuilder sb = new StringBuilder();
        int hit = 0;
        for (String n : all) {
            if (!key.isEmpty() && !n.toLowerCase(Locale.US).contains(key)) continue;
            hit++;
            if (hit <= 800) sb.append(n).append('\n');
        }
        if (hit > 800) sb.append("…（还有 ").append(hit - 800).append(" 条没显示，关键词再收窄一点）\n");
        return "总数=" + all.size() + " 命中=" + hit + (key.isEmpty() ? "" : " q=" + key) + '\n'
                + (hit == 0 ? "(没有命中，换个关键词)\n" : sb.toString());
    }

    public static String dexClassesAll(String q) {
        StringBuilder sb = new StringBuilder();
        sb.append("== 本进程 ==").append('\n').append(dexClasses(q));
        for (int p : ProcHub.otherPorts()) {
            String body = XhsSpy.httpGet("http://127.0.0.1:" + p + "/dexcls?q=" + enc(q == null ? "" : q), 30000);
            if (body == null || body.trim().isEmpty()) continue;
            sb.append("== 端口 ").append(p).append(" ==").append('\n').append(body).append('\n');
        }
        return sb.toString();
    }

    static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }
}
