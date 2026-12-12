package com.rxw.xhsspy;

import android.view.View;
import android.view.ViewGroup;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HideTab —— 把底部导航的某个 tab 直接藏掉，比如「市集」。
 *
 * 结构（2026-12 实测）：
 *
 *   ConstraintLayout
 *     TabBarView   com.xingin.xhs.homepage.tabbar.TabBarView   2560x90
 *       TabView    com.xingin.xhs.homepage.tabbar.TabView     id=index_store
 *         HomeTokenTextView "市集"
 *
 * 每个 TabView 都带资源 id（index_store / index_home / index_message /
 * index_profile / index_publish ...），所以按 id 名匹配最稳，按文字匹配兜底。
 *
 * TabBarView 会跟着页面切换重建，所以不能只改一次 —— 挂个低频轮询，
 * 每次看到目标 tab 又冒出来就再藏一次。
 *
 * 想藏谁：hide_tab q=市集   或   hide_tab q=index_store
 * 想还原：show_tab q=市集
 * 看清单：hidden_tabs
 */
public class HideTab {

    static final Set<String> sTargets = ConcurrentHashMap.newKeySet();
    static volatile boolean sStarted = false;
    static volatile int sHideCount = 0;

    static File file() {
        return new File(XhsSpy.outDir(), "hide_tabs.txt");
    }

    static void load() {
        File f = file();
        if (!f.exists()) return;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) {
                String s = line.trim();
                if (!s.isEmpty()) sTargets.add(s);
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) try {
                br.close();
            } catch (Throwable ignored) {
            }
        }
    }

    static void save() {
        try {
            if (!XhsSpy.outDir().exists()) XhsSpy.outDir().mkdirs();
            FileOutputStream os = new FileOutputStream(file());
            StringBuilder sb = new StringBuilder();
            for (String s : sTargets) sb.append(s).append('\n');
            os.write(sb.toString().getBytes("UTF-8"));
            os.close();
        } catch (Throwable ignored) {
        }
    }

    public static void start() {
        if (sStarted) return;
        sStarted = true;
        load();
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    if (!sTargets.isEmpty()) apply();
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(1500L);
                } catch (Throwable ignored) {
                    return;
                }
            }
        }, "XhsSpyHideTab");
        t.setDaemon(true);
        t.start();
    }

    public static String hide(String q) {
        String k = q == null ? "" : q.trim();
        if (k.isEmpty()) return "要藏哪个？q=市集 或 q=index_store";
        sTargets.add(k);
        save();
        int n = apply();
        return "已记下要藏「" + k + "」，本次立刻藏掉 " + n + " 个（重建后会自动再藏）。\n"
                + "还原：show_tab q=" + k;
    }

    public static String show(String q) {
        String k = q == null ? "" : q.trim();
        if (k.isEmpty()) return "要还原哪个？";
        boolean had = sTargets.remove(k);
        save();
        int n = 0;
        for (View r : UiSpy.roots()) n += restoreIn(r, k);
        return (had ? "已从清单移除" : "清单里本来就没有") + "，本次恢复 " + n + " 个。";
    }

    public static String list() {
        StringBuilder sb = new StringBuilder("隐藏清单 " + sTargets.size() + " 项：\n");
        for (String s : sTargets) sb.append("  ").append(s).append('\n');
        if (sTargets.isEmpty()) sb.append("  （空）\n");
        sb.append("累计隐藏动作 ").append(sHideCount).append(" 次\n");
        // 顺手把当前 tab 栏打出来，方便确认 id
        View bar = findBar();
        if (bar == null) return sb.append("(当前界面上没有 TabBarView)").toString();
        sb.append("\n当前 TabBarView:\n");
        if (bar instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) bar;
            for (int i = 0; i < g.getChildCount(); i++) {
                View t = g.getChildAt(i);
                sb.append("  [").append(i).append("] ").append(t.getClass().getSimpleName())
                        .append(" id=").append(idName(t))
                        .append(" ").append(t.getWidth()).append('x').append(t.getHeight())
                        .append(" vis=").append(t.getVisibility() == View.VISIBLE ? "vis" : "hidden")
                        .append(" \"").append(textOf(t)).append("\"\n");
            }
        }
        return sb.toString();
    }

    static int apply() {
        int n = 0;
        for (View r : UiSpy.roots()) n += hideIn(r);
        return n;
    }

    static int hideIn(View v) {
        if (v == null) return 0;
        try {
            if (v.getClass().getName().endsWith(".TabBarView")) return hideBarChildren(v, true);
        } catch (Throwable ignored) {
        }
        int n = 0;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) n += hideIn(g.getChildAt(i));
        }
        return n;
    }

    static int restoreIn(View v, String key) {
        if (v == null) return 0;
        try {
            if (v.getClass().getName().endsWith(".TabBarView")) return restoreBarChildren(v, key);
        } catch (Throwable ignored) {
        }
        int n = 0;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) n += restoreIn(g.getChildAt(i), key);
        }
        return n;
    }

    static int hideBarChildren(View bar, boolean hide) {
        if (!(bar instanceof ViewGroup)) return 0;
        ViewGroup g = (ViewGroup) bar;
        int n = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View tab = g.getChildAt(i);
            if (!match(tab)) continue;
            if (tab.getVisibility() != View.GONE) {
                tab.setVisibility(View.GONE);
                sHideCount++;
                n++;
            }
        }
        if (n > 0) relayout(bar);
        return n;
    }

    /**
     * TabBarView 是手动 onLayout 的，藏掉几个之后剩下的还按原来的槽位站，
     * 中间就空出一块。这里把还活着的 tab 重新均匀铺开。
     *
     * 用 translationX 而不是改 layoutParams：父容器的 onLayout 只改 left/top，
     * 不会清 translation，所以每次布局之后都在，轮询再纠正一次就稳了。
     */
    static void relayout(View bar) {
        if (!(bar instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) bar;
        java.util.List<View> vis = new java.util.ArrayList<View>();
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.getVisibility() == View.VISIBLE) vis.add(c);
        }
        int n = vis.size();
        int W = bar.getWidth();
        if (n == 0 || W <= 0) return;
        float each = W / (float) n;
        for (int i = 0; i < n; i++) {
            View k = vis.get(i);
            float target = i * each + (each - k.getWidth()) / 2f;
            k.setTranslationX(target - k.getLeft());
        }
    }

    static int restoreBarChildren(View bar, String key) {
        if (!(bar instanceof ViewGroup)) return 0;
        ViewGroup g = (ViewGroup) bar;
        int n = 0;
        for (int i = 0; i < g.getChildCount(); i++) {
            View tab = g.getChildAt(i);
            String id = idName(tab), t = textOf(tab);
            if (!(id.contains(key) || t.contains(key))) continue;
            tab.setVisibility(View.VISIBLE);
            try {
                ViewGroup.LayoutParams lp = tab.getLayoutParams();
                if (lp != null && lp.width == 0) {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                    tab.setLayoutParams(lp);
                }
            } catch (Throwable ignored) {
            }
            n++;
        }
        if (n > 0) relayout(bar);
        return n;
    }

    static boolean match(View tab) {
        String id = idName(tab);
        String t = textOf(tab);
        for (String k : sTargets) {
            if (!k.isEmpty() && (id.contains(k) || t.contains(k))) return true;
        }
        return false;
    }

    static View findBar() {
        for (View r : UiSpy.roots()) {
            View v = findBar(r);
            if (v != null) return v;
        }
        return null;
    }

    static View findBar(View v) {
        if (v == null) return null;
        try {
            if (v.getClass().getName().endsWith(".TabBarView")) return v;
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findBar(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    static String idName(View v) {
        try {
            int id = v.getId();
            if (id == View.NO_ID || id == 0) return "";
            return v.getResources().getResourceEntryName(id);
        } catch (Throwable t) {
            return "";
        }
    }

    static String textOf(View v) {
        try {
            return UiSpy.textOf(v);
        } catch (Throwable t) {
            return "";
        }
    }
}
