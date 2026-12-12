package com.rxw.xhsspy;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * SidebarInject —— 把入口塞进小红书「我」页面的侧边栏。
 *
 * 结构（2026-12 实测，详见内置文档 XHS_CORE）：
 *
 *   IndexView(DrawerLayout)
 *     HomeNavigationView 616x1600        ← NavigationView 子类
 *       LinearLayout 616x1600
 *         RecyclerView 616x1199          adapter = MultiTypeAdapter, items=18
 *         ...
 *
 * 思路：不去动它的 MultiTypeAdapter（动那个要写 ItemViewBinder，还容易被刷新冲掉），
 * 直接在承载列表的 LinearLayout 的 index 0 插一行我们自己的 View。
 * 这样它刷新列表、增删条目都伤不到我们，样式也完全自己控。
 *
 * 侧边栏是懒创建的，没被打开过就找不到实例 —— 所以挂一个低频轮询，
 * 出现一次就注入一次，注入过就打 tag 跳过。
 */
public class SidebarInject {

    static final String TAG = "xhsspy:sidebar-entry";
    static volatile boolean sStarted = false;
    static volatile int sInjected = 0;

    /** 启动轮询（幂等） */
    public static void start() {
        if (sStarted) return;
        sStarted = true;
        Thread t = new Thread(() -> {
            while (true) {
                int n = 0;
                try {
                    n = injectAll();
                } catch (Throwable ignored) {
                }
                try {
                    // 已经注入过就慢一点，没注入过就勤一点
                    Thread.sleep(n > 0 ? 5000L : 2000L);
                } catch (Throwable ignored) {
                    return;
                }
            }
        }, "XhsSpySidebar");
        t.setDaemon(true);
        t.start();
        XhsSpy.log("boot", "侧边栏注入线程已启动");
    }

    /** 手动触发一次，给 MCP 的 sidebar 工具用 */
    public static String injectNow() {
        try {
            int n = injectAll();
            if (n > 0) return "已在 " + n + " 个窗口注入侧边栏条目（累计 " + sInjected + " 次）";
            View nav = findNav();
            if (nav == null) {
                return "没找到侧边栏。先把「我」页面打开、把抽屉滑出来，再点一次。\n"
                        + "（可以用 swipe x1=20 y1=800 x2=900 y2=800 ms=300 自己拽）";
            }
            if (nav.findViewWithTag(TAG) != null) return "侧边栏条目已经在了。";
            return "找到侧边栏但插入失败：" + describeNav(nav);
        } catch (Throwable t) {
            return "注入失败: " + t;
        }
    }

    static int injectAll() {
        int n = 0;
        for (View r : UiSpy.roots()) {
            View nav = findNav(r);
            if (nav == null) continue;
            if (nav.findViewWithTag(TAG) != null) continue;
            if (inject(nav)) n++;
        }
        return n;
    }

    static View findNav() {
        for (View r : UiSpy.roots()) {
            View v = findNav(r);
            if (v != null) return v;
        }
        return null;
    }

    static View findNav(View v) {
        if (v == null) return null;
        try {
            if (v.getClass().getName().endsWith(".HomeNavigationView")) return v;
        } catch (Throwable ignored) {
        }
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
                View r = findNav(c);
                if (r != null) return r;
            }
        }
        return null;
    }

    static String describeNav(View nav) {
        StringBuilder sb = new StringBuilder();
        sb.append(nav.getClass().getSimpleName())
                .append(' ').append(nav.getWidth()).append('x').append(nav.getHeight());
        if (nav instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) nav;
            sb.append(" children=").append(g.getChildCount());
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                sb.append("\n  [").append(i).append("] ")
                        .append(c.getClass().getSimpleName())
                        .append(' ').append(c.getWidth()).append('x').append(c.getHeight());
            }
        }
        return sb.toString();
    }

    static boolean inject(final View nav) {
        ViewGroup host = null;
        if (nav instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) nav;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c instanceof LinearLayout) {
                    host = (LinearLayout) c;
                    break;
                }
            }
            if (host == null) {
                for (int i = 0; i < g.getChildCount(); i++) {
                    View c = g.getChildAt(i);
                    if (c instanceof ViewGroup) {
                        host = (ViewGroup) c;
                        break;
                    }
                }
            }
        }
        if (host == null) return false;

        final Context ctx = nav.getContext();
        LinearLayout row = new LinearLayout(ctx);
        row.setTag(TAG);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(ctx, 16);
        row.setPadding(pad, 0, pad, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#FFF5F5F7"));
        bg.setCornerRadius(dp(ctx, 12));
        row.setBackground(bg);

        TextView icon = new TextView(ctx);
        icon.setText("⚙");
        icon.setTextSize(18);
        icon.setTextColor(Color.parseColor("#FF333333"));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ip.rightMargin = dp(ctx, 10);
        row.addView(icon, ip);

        TextView label = new TextView(ctx);
        label.setText("XhsSpy 控制台");
        label.setTextSize(15);
        label.setTextColor(Color.parseColor("#FF333333"));
        row.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openPanel(nav.getContext());
            }
        });

        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, 52));
        rp.leftMargin = dp(ctx, 12);
        rp.rightMargin = dp(ctx, 12);
        rp.topMargin = dp(ctx, 8);
        rp.bottomMargin = dp(ctx, 4);

        try {
            host.addView(row, 0, rp);
            sInjected++;
            XhsSpy.log("boot", "侧边栏条目已插入 " + describeNav(nav).replace("\n", " | "));
            return true;
        } catch (Throwable t) {
            XhsSpy.log("crash", "侧边栏插入失败 " + t);
            return false;
        }
    }

    /** 全屏面板：现在先用 WebView 直接加载模块自带的网页控制台，后面再换自绘 */
    static void openPanel(Context ctx) {
        final Activity a = (ctx instanceof Activity) ? (Activity) ctx : UiAct.act();
        if (a == null) {
            XhsSpy.log("crash", "侧边栏点击：拿不到 Activity");
            return;
        }
        final String url = XhsSpy.sServer == null
                ? "http://127.0.0.1:8686/" : "http://127.0.0.1:" + XhsSpy.sServer.port + "/";
        a.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    Dialog d = new Dialog(a,
                            android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
                    WebView wv = new WebView(a);
                    wv.getSettings().setJavaScriptEnabled(true);
                    wv.getSettings().setDomStorageEnabled(true);
                    wv.setBackgroundColor(Color.WHITE);
                    wv.loadUrl(url);
                    d.setContentView(wv);
                    d.show();
                    XhsSpy.log("boot", "侧边栏面板打开 " + url);
                } catch (Throwable t) {
                    XhsSpy.log("crash", "打开面板失败 " + t);
                }
            }
        });
    }

    static int dp(Context c, int v) {
        try {
            return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                    c.getResources().getDisplayMetrics());
        } catch (Throwable t) {
            return v * 2;
        }
    }
}
