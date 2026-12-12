package com.rxw.xhsspy;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import de.robv.android.xposed.XposedHelpers;

/**
 * UiAct —— 不光能看，还能动手。
 *
 *   tap_text / tap_xy   模拟点击（先 performClick，不行再往窗口里塞触摸事件）
 *   input_text          往输入框里写字
 *   shot                截一张图存成 png，我能直接看
 *   sp_list / sp_dump / sp_set   SharedPreferences 直读直写
 *   mmkv_list / mmkv_set        MMKV 直读直写（小红书的开关很多藏这儿）
 *   mem                Java 堆用量
 */
public class UiAct {

    // ------------------------------------------------------------ 线程 / 窗口

    static Activity act() {
        List<Activity> as = UiSpy.activities();
        for (Activity a : as) {
            try {
                if (a != null && !a.isFinishing()) return a;
            } catch (Throwable ignored) {
            }
        }
        return as.isEmpty() ? null : as.get(0);
    }

    static boolean onUi(Runnable r, long timeoutMs) {
        Activity a = act();
        if (a == null) return false;
        final CountDownLatch l = new CountDownLatch(1);
        try {
            a.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable ignored) {
                    } finally {
                        l.countDown();
                    }
                }
            });
        } catch (Throwable t) {
            return false;
        }
        try {
            return l.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------ 找控件

    static String rawText(View v) {
        try {
            if (v instanceof TextView) {
                CharSequence c = ((TextView) v).getText();
                if (c != null && c.length() > 0) return c.toString();
            }
        } catch (Throwable ignored) {
        }
        try {
            CharSequence d = v.getContentDescription();
            if (d != null) return d.toString();
        } catch (Throwable ignored) {
        }
        return "";
    }

    static View findByText(View v, String key) {
        if (v == null) return null;
        try {
            if (v.getVisibility() != View.VISIBLE) return null;
        } catch (Throwable ignored) {
        }
        if (key.equals(rawText(v))) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) {
                View c;
                try {
                    c = g.getChildAt(i);
                } catch (Throwable ignored) {
                    continue;
                }
                View r = findByText(c, key);
                if (r != null) return r;
            }
        }
        return null;
    }

    static View findByTextLoose(View v, String key) {
        if (v == null) return null;
        try {
            if (v.getVisibility() != View.VISIBLE) return null;
        } catch (Throwable ignored) {
        }
        String t = rawText(v);
        if (!t.isEmpty() && t.toLowerCase(Locale.US).contains(key.toLowerCase(Locale.US))) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) {
                View c;
                try {
                    c = g.getChildAt(i);
                } catch (Throwable ignored) {
                    continue;
                }
                View r = findByTextLoose(c, key);
                if (r != null) return r;
            }
        }
        return null;
    }

    static boolean clickable(View v) {
        View t = v;
        for (int i = 0; i < 10 && t != null; i++) {
            try {
                if (t.isClickable() && t.isEnabled()) return t.performClick();
            } catch (Throwable ignored) {
            }
            if (!(t.getParent() instanceof View)) break;
            t = (View) t.getParent();
        }
        return false;
    }

    static boolean injectTap(float screenX, float screenY) {
        Activity a = act();
        if (a == null || a.getWindow() == null) return false;
        View deco = a.getWindow().getDecorView();
        if (deco == null) return false;
        int[] loc = new int[2];
        deco.getLocationOnScreen(loc);
        float x = screenX - loc[0];
        float y = screenY - loc[1];
        long t = SystemClock.uptimeMillis();
        try {
            MotionEvent d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0);
            deco.dispatchTouchEvent(d);
            deco.dispatchTouchEvent(u);
            d.recycle();
            u.recycle();
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    static boolean centerTap(View v) {
        int[] loc = new int[2];
        try {
            v.getLocationOnScreen(loc);
            return injectTap(loc[0] + v.getWidth() / 2f, loc[1] + v.getHeight() / 2f);
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------ 对外：点击

    public static String tapText(String q) {
        final String key = q == null ? "" : q.trim();
        if (key.isEmpty()) return "说明要点的字：q=社区公约";
        final View[] hit = new View[1];
        final boolean[] ok = new boolean[1];
        onUi(new Runnable() {
            @Override
            public void run() {
                for (View r : UiSpy.roots()) {
                    View v = findByText(r, key);
                    if (v == null) v = findByTextLoose(r, key);
                    if (v != null) {
                        hit[0] = v;
                        break;
                    }
                }
                if (hit[0] != null) ok[0] = clickable(hit[0]);
            }
        }, 2500);
        if (hit[0] == null) return "没找到文字是「" + key + "」的控件（先把那个页面打开）";
        final String info = UiSpy.describe(hit[0]);
        if (ok[0]) return "已点击（performClick）\n" + info;
        final boolean[] ok2 = new boolean[1];
        onUi(new Runnable() {
            @Override
            public void run() {
                ok2[0] = centerTap(hit[0]);
            }
        }, 1500);
        return (ok2[0] ? "performClick 没吃，已改注触摸事件，大概率生效\n" : "点了但没反应，控件可能不吃触摸\n") + info;
    }

    public static String tapXY(String xs, String ys) {
        float x, y;
        try {
            x = Float.parseFloat(xs.trim());
            y = Float.parseFloat(ys.trim());
        } catch (Throwable t) {
            return "坐标要数字，比如 x=540 y=1200";
        }
        final float fx = x, fy = y;
        final boolean[] ok = new boolean[1];
        onUi(new Runnable() {
            @Override
            public void run() {
                ok[0] = injectTap(fx, fy);
            }
        }, 1500);
        return ok[0] ? "已点 (" + x + "," + y + ")" : "注入失败（没有 Activity？）";
    }

    public static String swipe(String x1s, String y1s, String x2s, String y2s, String mss) {
        float x1, y1, x2, y2;
        int ms;
        try {
            x1 = Float.parseFloat(x1s.trim());
            y1 = Float.parseFloat(y1s.trim());
            x2 = Float.parseFloat(x2s.trim());
            y2 = Float.parseFloat(y2s.trim());
            ms = Integer.parseInt(mss.trim());
            if (ms <= 0) ms = 250;
        } catch (Throwable t) {
            return "参数要数字：x1=.. y1=.. x2=.. y2=.. ms=250";
        }
        final float fx1 = x1, fy1 = y1, fx2 = x2, fy2 = y2;
        final int fms = ms;
        final boolean[] ok = new boolean[1];
        onUi(new Runnable() {
            @Override
            public void run() {
                ok[0] = injectSwipe(fx1, fy1, fx2, fy2, fms);
            }
        }, 3000);
        return ok[0] ? "已滑动 (" + x1 + "," + y1 + ") -> (" + x2 + "," + y2 + ") " + ms + "ms"
                : "滑动失败（没有 Activity？）";
    }

    static boolean injectSwipe(float x1, float y1, float x2, float y2, int ms) {
        Activity a = act();
        if (a == null || a.getWindow() == null) return false;
        View deco = a.getWindow().getDecorView();
        if (deco == null) return false;
        int[] loc = new int[2];
        deco.getLocationOnScreen(loc);
        long t0 = SystemClock.uptimeMillis();
        int steps = 14;
        try {
            MotionEvent d = MotionEvent.obtain(t0, t0, MotionEvent.ACTION_DOWN,
                    x1 - loc[0], y1 - loc[1], 0);
            deco.dispatchTouchEvent(d);
            d.recycle();
            for (int i = 1; i <= steps; i++) {
                float k = i / (float) steps;
                float x = x1 + (x2 - x1) * k;
                float y = y1 + (y2 - y1) * k;
                long tt = t0 + (long) (ms * k);
                MotionEvent m = MotionEvent.obtain(t0, tt, MotionEvent.ACTION_MOVE,
                        x - loc[0], y - loc[1], 0);
                deco.dispatchTouchEvent(m);
                m.recycle();
                try {
                    Thread.sleep(8);
                } catch (Throwable ignored) {
                }
            }
            long te = t0 + ms;
            MotionEvent u = MotionEvent.obtain(t0, te, MotionEvent.ACTION_UP,
                    x2 - loc[0], y2 - loc[1], 0);
            deco.dispatchTouchEvent(u);
            u.recycle();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String inputText(String text) {
        final String s = text == null ? "" : text;
        final View[] found = new View[1];
        final boolean[] ok = new boolean[1];
        onUi(new Runnable() {
            @Override
            public void run() {
                Activity a = act();
                if (a == null) return;
                View f = null;
                try {
                    f = a.getCurrentFocus();
                } catch (Throwable ignored) {
                }
                if (!(f instanceof EditText)) {
                    for (View r : UiSpy.roots()) {
                        View e = findEdit(r);
                        if (e != null) {
                            f = e;
                            break;
                        }
                    }
                }
                if (f instanceof EditText) {
                    found[0] = f;
                    ((EditText) f).setText(s);
                    ((EditText) f).setSelection(s.length());
                    ok[0] = true;
                }
            }
        }, 2000);
        if (!ok[0]) return "没找到输入框（先把光标点进去）";
        return "已填入: " + s + "\n" + UiSpy.describe(found[0]);
    }

    static View findEdit(View v) {
        if (v == null) return null;
        if (v instanceof EditText) {
            try {
                if (v.getVisibility() == View.VISIBLE) return v;
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findEdit(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    // ------------------------------------------------------------ 对外：截图

    /** PixelCopy：能拍到 SurfaceView / Flutter / 视频层，View.draw 拍不到的它都能拍 */
    static Bitmap pixelCopy(Activity a) {
        try {
            if (android.os.Build.VERSION.SDK_INT < 24) return null;
            final View d = a.getWindow().getDecorView();
            if (d == null) return null;
            int w = d.getWidth(), h = d.getHeight();
            if (w <= 0 || h <= 0) return null;
            final Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            final CountDownLatch l = new CountDownLatch(1);
            final int[] res = new int[1];
            android.view.PixelCopy.request(a.getWindow(), b,
                    new android.view.PixelCopy.OnPixelCopyFinishedListener() {
                        @Override
                        public void onPixelCopyFinished(int r) {
                            res[0] = r;
                            l.countDown();
                        }
                    }, new android.os.Handler(android.os.Looper.getMainLooper()));
            if (l.await(2500, TimeUnit.MILLISECONDS) && res[0] == 0) return b;
        } catch (Throwable ignored) {
        }
        return null;
    }

    static Bitmap drawShot(Activity a) {
        final Bitmap[] bmp = new Bitmap[1];
        onUi(new Runnable() {
            @Override
            public void run() {
                try {
                    Activity act = act();
                    if (act == null || act.getWindow() == null) return;
                    View d = act.getWindow().getDecorView();
                    if (d == null) return;
                    int w = d.getWidth(), h = d.getHeight();
                    if (w <= 0 || h <= 0) return;
                    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(b);
                    d.draw(c);
                    bmp[0] = b;
                } catch (Throwable ignored) {
                }
            }
        }, 3000);
        return bmp[0];
    }

    public static String shot(String name) {
        Activity a = act();
        if (a == null) return "没有 Activity，界面不在这个进程";
        String how = "PixelCopy";
        Bitmap b = pixelCopy(a);
        if (b == null) {
            b = drawShot(a);
            how = "View.draw（拍不到自绘层）";
        }
        if (b == null) return "截图失败：界面可能还没画出来";
        Bitmap show = b;
        try {
            int maxW = 1080;
            if (b.getWidth() > maxW) {
                int w2 = maxW, h2 = Math.max(1, b.getHeight() * maxW / b.getWidth());
                show = Bitmap.createScaledBitmap(b, w2, h2, true);
            }
        } catch (Throwable ignored) {
        }
        String nm = (name == null || name.trim().isEmpty()) ? "shot" : name.trim().replaceAll("[^a-zA-Z0-9_-]", "");
        File f = new File(XhsSpy.outDir(), nm + ".png");
        try {
            f.getParentFile().mkdirs();
            FileOutputStream os = new FileOutputStream(f);
            show.compress(Bitmap.CompressFormat.PNG, 100, os);
            os.flush();
            os.close();
            return "已存 " + f.getAbsolutePath() + " (" + show.getWidth() + "x" + show.getHeight()
                    + ", " + (f.length() / 1024) + " KB, " + how + ")\n用 read_image 打开这个路径就能看。";
        } catch (Throwable t) {
            return "存图失败: " + t;
        }
    }

    // ------------------------------------------------------------ SharedPreferences

    static List<String> spNames() {
        List<String> out = new ArrayList<>();
        try {
            File d = new File("/data/data/com.xingin.xhs/shared_prefs");
            File[] fs = d.listFiles();
            if (fs == null) return out;
            for (File f : fs) {
                String n = f.getName();
                if (n.endsWith(".xml")) out.add(n.substring(0, n.length() - 4));
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    static SharedPreferences sp(String name) {
        Context c = XhsSpy.sApp;
        if (c == null) return null;
        try {
            return c.getSharedPreferences(name, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            return null;
        }
    }

    public static String spList(String q) {
        String key = q == null ? "" : q.trim().toLowerCase(Locale.US);
        List<String> ns = spNames();
        StringBuilder sb = new StringBuilder("shared_prefs 共 " + ns.size() + " 个\n");
        for (String n : ns) {
            if (!key.isEmpty() && !n.toLowerCase(Locale.US).contains(key)) continue;
            sb.append("  ").append(n).append('\n');
        }
        return sb.toString();
    }

    public static String spDump(String name, String q) {
        SharedPreferences p = sp(name);
        if (p == null) return "打不开 " + name;
        String key = q == null ? "" : q.trim().toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder(name + " 共 " + p.getAll().size() + " 项\n");
        int n = 0;
        for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
            if (!key.isEmpty() && !e.getKey().toLowerCase(Locale.US).contains(key)) continue;
            Object v = e.getValue();
            String s = String.valueOf(v);
            if (s.length() > 200) s = s.substring(0, 200) + "…";
            sb.append("  ").append(e.getKey()).append(" = ").append(s).append('\n');
            if (++n > 400) {
                sb.append("  …\n");
                break;
            }
        }
        return sb.toString();
    }

    public static String spSet(String name, String key, String value) {
        SharedPreferences p = sp(name);
        if (p == null) return "打不开 " + name;
        String v = value == null ? "" : value;
        boolean ok;
        if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) ok = p.edit().putBoolean(key, v.equalsIgnoreCase("true")).commit();
        else {
            try {
                ok = p.edit().putInt(key, (int) Long.parseLong(v)).commit();
            } catch (Throwable t) {
                ok = p.edit().putString(key, v).commit();
            }
        }
        return (ok ? "已写 " : "写失败 ") + name + ":" + key + " = " + v;
    }

    // ------------------------------------------------------------ MMKV

    static Object mmkv(String id) {
        Class<?> c = MemSpy.findCls("com.tencent.mmkv.MMKV");
        if (c == null) return null;
        String[] ids = {id, "xhs_" + id, "mmkv_" + id};
        for (String s : ids) {
            try {
                Object kv = XposedHelpers.callStaticMethod(c, "mmkvWithID", s, 1);
                if (kv != null) return kv;
            } catch (Throwable ignored) {
            }
            try {
                Object kv = XposedHelpers.callStaticMethod(c, "mmkvWithID", s);
                if (kv != null) return kv;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    public static String mmkvList(String id, String q) {
        if (id == null || id.trim().isEmpty()) {
            // 没给 id 就把 mmkv 目录里的文件列出来
            StringBuilder sb = new StringBuilder();
            File d = new File("/data/data/com.xingin.xhs/files/mmkv");
            File[] fs = d.listFiles();
            sb.append("文件 ").append(fs == null ? 0 : fs.length).append(" 个\n");
            if (fs != null) for (File f : fs) sb.append("  ").append(f.getName()).append("  ").append(f.length() / 1024).append("KB\n");
            return sb.toString();
        }
        Object kv = mmkv(id);
        if (kv == null) return "拿不到 MMKV: " + id + "（先 mmkv_list 留空看看有哪些）";
        String key = q == null ? "" : q.trim().toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder();
        try {
            Object all = XposedHelpers.callMethod(kv, "getAll");
            if (!(all instanceof Map)) return "getAll 没给 Map: " + all;
            Map<?, ?> m = (Map<?, ?>) all;
            sb.append(id).append(" 共 ").append(m.size()).append(" 项\n");
            int n = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!key.isEmpty() && !String.valueOf(e.getKey()).toLowerCase(Locale.US).contains(key)) continue;
                String s = String.valueOf(e.getValue());
                if (s.length() > 200) s = s.substring(0, 200) + "…";
                sb.append("  ").append(e.getKey()).append(" = ").append(s).append('\n');
                if (++n > 400) {
                    sb.append("  …\n");
                    break;
                }
            }
        } catch (Throwable t) {
            return "读 MMKV 出错: " + t;
        }
        return sb.toString();
    }

    public static String mmkvSet(String id, String key, String value) {
        if (id == null || id.trim().isEmpty() || key == null || key.isEmpty()) return "要 id 和 key";
        Object kv = mmkv(id);
        if (kv == null) return "拿不到 MMKV: " + id;
        try {
            XposedHelpers.callMethod(kv, "encode", key, value == null ? "" : value);
            Object back = XposedHelpers.callMethod(kv, "decodeString", key, "");
            return "已写 " + id + ":" + key + " = " + back;
        } catch (Throwable t) {
            return "写入失败: " + t;
        }
    }

    // ------------------------------------------------------------ 内存

    public static String mem() {
        Runtime r = Runtime.getRuntime();
        long tot = r.totalMemory(), free = r.freeMemory(), max = r.maxMemory();
        StringBuilder sb = new StringBuilder();
        sb.append("pid ").append(android.os.Process.myPid()).append('\n');
        sb.append("已分配 ").append(tot / 1048576).append("MB / 上限 ").append(max / 1048576)
                .append("MB / 已用 ").append((tot - free) / 1048576).append("MB\n");
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    XhsSpy.sApp.getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            sb.append("系统可用 ").append(mi.availMem / 1048576).append("MB / 总 ")
                    .append(mi.totalMem / 1048576).append("MB / 低内存=").append(mi.lowMemory).append('\n');
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }
}
