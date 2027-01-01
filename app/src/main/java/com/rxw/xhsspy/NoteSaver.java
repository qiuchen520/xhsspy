package com.rxw.xhsspy;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * NoteSaver —— 笔记详情页的两件事：复制正文、保存原图。
 *
 * 关键认知（踩过坑才明白）：
 *   小红书的图片下载下来是 .enc 密文，抓 URL 没用；
 *   但**内存里解码后的 Bitmap 是干净的**。
 *   所以不碰网络、不解密，直接从对象图里把 Bitmap 捞出来存进相册。
 *
 * 捞法：从详情页每个 ImageView 的 Drawable 出发，沿字段做 BFS，
 * 找 android.graphics.Bitmap 且宽度 >= 400 的实例。
 * Fresco 的 DraweeDrawable → Controller → ImageInfo → CloseableStaticBitmap
 * → Bitmap 这条链走 5~7 层能到。
 *
 * 正文同理：作者开的"禁止复制"只是不给选择菜单，文字本来就在 TextView 里，
 * 直接 getText() 拼起来写剪贴板。
 */
public class NoteSaver {

    static final int MIN_W = 400;

    /** 找当前详情页 Activity（小红书有两个：NoteDetailActivity / DetailFeedActivity） */
    static Activity detailAct() {
        try {
            List<Activity> as = UiSpy.activities();
            for (Activity a : as) {
                String n = a.getClass().getName();
                if (n.contains("NoteDetail") || n.contains("detail.activity.DetailFeed")) return a;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------ 正文

    public static String copyText() {
        Activity a = detailAct();
        if (a == null || a.getWindow() == null) return "当前不在笔记详情页";
        final String best = longestText(a.getWindow().getDecorView());
        if (best == null || best.length() < 5) return "没找到正文";
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    a.getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("xhs", best));
            return "已复制 " + best.length() + " 字\n" + clip(best, 80);
        } catch (Throwable t) {
            return "写剪贴板失败: " + t;
        }
    }

    static String longestText(View root) {
        final String[] best = new String[]{""};
        walk(root, new Walker() {
            @Override
            public void onView(View v) {
                if (!(v instanceof TextView)) return;
                CharSequence c = ((TextView) v).getText();
                if (c == null) return;
                String s = c.toString().trim();
                if (s.length() > best[0].length()) best[0] = s;
            }
        });
        return best[0];
    }

    // ------------------------------------------------------------ 图片

    /** 详情页里所有大于 400px 的 Bitmap */
    public static List<Bitmap> bitmaps() {
        final List<View> seeds = new ArrayList<>();
        Activity a = detailAct();
        if (a == null || a.getWindow() == null) return new ArrayList<>();
        walk(a.getWindow().getDecorView(), new Walker() {
            @Override
            public void onView(View v) {
                String cn = v.getClass().getName();
                if (cn.contains("ImageView") || cn.contains("Drawee") || cn.contains("PhotoView")) {
                    seeds.add(v);
                }
            }
        });
        List<Bitmap> out = new ArrayList<>();
        IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
        List<Object[]> q = new ArrayList<>();
        for (View v : seeds) {
            Object d = null;
            try {
                d = XposedHelpersProxy.getDrawable(v);
            } catch (Throwable ignored) {
            }
            if (d != null && seen.put(d, Boolean.TRUE) == null) q.add(new Object[]{d, 0});
        }
        int head = 0;
        while (head < q.size() && head < 20000 && out.size() < 20) {
            Object[] cur = q.get(head++);
            Object o = cur[0];
            int depth = (Integer) cur[1];
            try {
                if (o instanceof Bitmap) {
                    Bitmap b = (Bitmap) o;
                    if (b.getWidth() >= MIN_W && !out.contains(b)) out.add(b);
                    continue;
                }
                if (depth >= 8) continue;
                for (Object ch : childrenOf(o)) {
                    if (ch == null) continue;
                    if (seen.put(ch, Boolean.TRUE) == null) q.add(new Object[]{ch, depth + 1});
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 沿字段往下走一层，只走对象类型，跳过基本类型和字符串 */
    static List<Object> childrenOf(Object o) {
        List<Object> out = new ArrayList<>();
        try {
            Class<?> c = o.getClass();
            int k = 0;
            while (c != null && c != Object.class && k < 4) {
                java.lang.reflect.Field[] fs;
                try {
                    fs = c.getDeclaredFields();
                } catch (Throwable t) {
                    fs = new java.lang.reflect.Field[0];
                }
                for (java.lang.reflect.Field f : fs) {
                    try {
                        if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                        Class<?> t = f.getType();
                        if (t.isPrimitive() || t == String.class) continue;
                        if (t.getName().startsWith("java.lang.")) continue;
                        f.setAccessible(true);
                        Object v = f.get(o);
                        if (v != null && v != o) out.add(v);
                    } catch (Throwable ignored) {
                    }
                }
                c = c.getSuperclass();
                k++;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** 把详情页里的大图按顺序存进相册 */
    public static String saveImages() {
        Activity a = detailAct();
        if (a == null) return "当前不在笔记详情页";
        List<Bitmap> bs = bitmaps();
        if (bs.isEmpty()) return "没捞到 Bitmap（把图片翻到可见再试，或详情页还没加载完）";
        StringBuilder sb = new StringBuilder();
        int ok = 0;
        for (int i = 0; i < bs.size(); i++) {
            String r = saveOne(a, bs.get(i), i);
            if (r.startsWith("OK")) {
                ok++;
                sb.append(r.substring(2)).append('\n');
            } else {
                sb.append("第 ").append(i + 1).append(" 张失败: ").append(r).append('\n');
            }
        }
        return "共 " + bs.size() + " 张，成功 " + ok + " 张，存到相册 Pictures/XhsSpy/\n" + sb;
    }

    static String saveOne(Context ctx, Bitmap b, int idx) {
        Uri uri = null;
        OutputStream os = null;
        try {
            String name = "xhs_" + System.currentTimeMillis() + "_" + idx + ".jpg";
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= 29) {
                v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/XhsSpy");
            }
            uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return "insert 失败";
            os = ctx.getContentResolver().openOutputStream(uri);
            if (os == null) return "openOutputStream 失败";
            b.compress(Bitmap.CompressFormat.JPEG, 95, os);
            os.flush();
            return "OK " + name + "  " + b.getWidth() + "x" + b.getHeight();
        } catch (Throwable t) {
            return String.valueOf(t);
        } finally {
            if (os != null) try {
                os.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 诊断：看看能捞到几张、多大 */
    public static String report() {
        Activity a = detailAct();
        if (a == null) return "当前不在笔记详情页（进一篇笔记再试）";
        List<Bitmap> bs = bitmaps();
        StringBuilder sb = new StringBuilder();
        sb.append("页面: ").append(a.getClass().getSimpleName()).append('\n');
        sb.append("捞到 ").append(bs.size()).append(" 张图\n");
        for (int i = 0; i < bs.size(); i++) {
            Bitmap b = bs.get(i);
            sb.append("  [").append(i).append("] ").append(b.getWidth()).append('x').append(b.getHeight())
                    .append("  ").append(b.getConfig())
                    .append("  ").append(b.getByteCount() / 1024).append("KB\n");
        }
        String txt = longestText(a.getWindow().getDecorView());
        sb.append("正文 ").append(txt == null ? 0 : txt.length()).append(" 字\n");
        return sb.toString();
    }

    // ------------------------------------------------------------ 小工具

    interface Walker {
        void onView(View v);
    }

    static void walk(View v, Walker w) {
        if (v == null) return;
        try {
            w.onView(v);
        } catch (Throwable ignored) {
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n;
            try {
                n = g.getChildCount();
            } catch (Throwable t) {
                return;
            }
            for (int i = 0; i < n; i++) {
                View c;
                try {
                    c = g.getChildAt(i);
                } catch (Throwable t) {
                    continue;
                }
                walk(c, w);
            }
        }
    }

    static String clip(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n) + "…";
    }

    /** 隔离一下 View.getDrawable，避免直接引用 ImageView 子类 */
    static class XposedHelpersProxy {
        static Object getDrawable(View v) {
            try {
                return de.robv.android.xposed.XposedHelpers.callMethod(v, "getDrawable");
            } catch (Throwable t) {
                return null;
            }
        }
    }
}
