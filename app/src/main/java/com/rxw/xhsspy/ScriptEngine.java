package com.rxw.xhsspy;

import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.Function;
import org.mozilla.javascript.Scriptable;
import org.mozilla.javascript.ScriptableObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XposedHelpers;

/**
 * ScriptEngine —— 往进程里打代码，不用出包。
 *
 * 为什么：改一点逻辑就要云端编译 + 下载 + 覆盖安装，一轮五分钟。
 * 现在把 JS 引擎塞进来，MCP 发一段 JS 当场执行；逻辑定型后再翻译成
 * Java 合并进源码出正式包。
 *
 * 脚本里能用的全局对象 Spy：
 *
 *   Spy.log(s)                      写 script.log
 *   Spy.pid() / Spy.port()
 *   Spy.find("类名")                Class
 *   Spy.byClass("类名")             对象图里找第一个实例
 *   Spy.field(o,"name")             读字段
 *   Spy.set(o,"name",v)             写字段
 *   Spy.call(o,"method",a,b)        调方法
 *   Spy.staticCall("类名","m",a)    调静态方法
 *   Spy.roots() / Spy.activities()
 *   Spy.tree(q,max)                 View 树文本
 *   Spy.ui(fn) / Spy.later(ms,fn)   主线程执行
 *   Spy.toast(s)
 *   Spy.hideTab(q) / Spy.showTab(q) / Spy.injectSidebar()
 *
 * 例：Spy.hideTab("市集");
 * 例：var b = Spy.byClass("...tabbar.TabBarView"); Spy.ui(function(){ b.setBackgroundColor(0xFF222222); });
 */
public class ScriptEngine {

    static volatile boolean sBooted = false;

    static File dir() {
        File d = new File(XhsSpy.outDir(), "scripts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // ------------------------------------------------------------ 给 JS 的桥

    public static class Bridge {
        public void log(String s) {
            XhsSpy.log("script", String.valueOf(s));
        }

        public int pid() {
            return android.os.Process.myPid();
        }

        public int port() {
            return XhsSpy.sServer == null ? -1 : XhsSpy.sServer.port;
        }

        public Object find(String cls) {
            return MemSpy.findCls(cls);
        }

        public Object byClass(String cls) {
            Class<?> c = MemSpy.findCls(cls);
            if (c == null) return null;
            return MemSpy.firstInstance(c, 5);
        }

        public Object field(Object o, String name) {
            try {
                return XposedHelpers.getObjectField(o, name);
            } catch (Throwable t) {
                return null;
            }
        }

        public boolean set(Object o, String name, Object v) {
            try {
                XposedHelpers.setObjectField(o, name, v);
                return true;
            } catch (Throwable t) {
                return false;
            }
        }

        public Object call(Object o, String m, Object... args) {
            try {
                return XposedHelpers.callMethod(o, m, args);
            } catch (Throwable t) {
                return "ERR " + t;
            }
        }

        public Object staticCall(String cls, String m, Object... args) {
            try {
                Class<?> c = MemSpy.findCls(cls);
                if (c == null) return "ERR 找不到类 " + cls;
                return XposedHelpers.callStaticMethod(c, m, args);
            } catch (Throwable t) {
                return "ERR " + t;
            }
        }

        public Object roots() {
            return UiSpy.roots();
        }

        public Object activities() {
            return UiSpy.activities();
        }

        public String tree(String q, int max) {
            return UiSpy.tree(q, max <= 0 ? 400 : max);
        }

        public String hideTab(String q) {
            return HideTab.hide(q);
        }

        public String showTab(String q) {
            return HideTab.show(q);
        }

        public String noteCopy() {
            return NoteSaver.copyText();
        }

        public String noteSave() {
            return NoteSaver.saveImages();
        }

        public String noteReport() {
            return NoteSaver.report();
        }

        public String injectSidebar() {
            return SidebarInject.injectNow();
        }

        public void toast(final String s) {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Toast.makeText(XhsSpy.sApp, s, Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }

        public void ui(final Function f) {
            final Scriptable scope = f.getParentScope();
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    Context cx = Context.enter();
                    try {
                        cx.setOptimizationLevel(-1);
                        f.call(cx, scope, scope, new Object[0]);
                    } catch (Throwable t) {
                        XhsSpy.log("script", "ui() 出错: " + t);
                    } finally {
                        Context.exit();
                    }
                }
            });
        }

        public void later(int ms, final Function f) {
            final Scriptable scope = f.getParentScope();
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    Context cx = Context.enter();
                    try {
                        cx.setOptimizationLevel(-1);
                        f.call(cx, scope, scope, new Object[0]);
                    } catch (Throwable t) {
                        XhsSpy.log("script", "later() 出错: " + t);
                    } finally {
                        Context.exit();
                    }
                }
            }, Math.max(0, ms));
        }
    }

    // ------------------------------------------------------------ 执行

    public static String run(String code) {
        if (code == null || code.trim().isEmpty()) return "空脚本";
        Context cx = null;
        try {
            cx = Context.enter();
            cx.setOptimizationLevel(-1);   // Android 上必须走解释模式
            cx.setLanguageVersion(Context.VERSION_ES6);
            Scriptable scope = cx.initStandardObjects();
            ScriptableObject.putProperty(scope, "Spy", Context.javaToJS(new Bridge(), scope));
            Object r = cx.evaluateString(scope, code, "spy.js", 1, null);
            String out = Context.toString(r);
            return (out == null || "undefined".equals(out)) ? "执行完成（无返回值）" : out;
        } catch (Throwable t) {
            String msg = String.valueOf(t);
            XhsSpy.log("script", "脚本异常: " + msg);
            return "脚本出错: " + msg;
        } finally {
            if (cx != null) Context.exit();
        }
    }

    // ------------------------------------------------------------ 存盘 / 自启

    static String safeName(String name) {
        String n = name == null ? "" : name.trim().replaceAll("[^a-zA-Z0-9_-]", "");
        return n.isEmpty() ? "script" : n;
    }

    public static String save(String name, String code) {
        String n = safeName(name);
        try {
            if (!XhsSpy.outDir().exists()) XhsSpy.outDir().mkdirs();
            FileOutputStream os = new FileOutputStream(new File(dir(), n + ".js"));
            os.write(code == null ? new byte[0] : code.getBytes("UTF-8"));
            os.close();
            return "已保存 scripts/" + n + ".js（重启小红书后自动执行）";
        } catch (Throwable t) {
            return "保存失败: " + t;
        }
    }

    public static String list() {
        File[] fs = dir().listFiles();
        if (fs == null || fs.length == 0) return "scripts 目录是空的";
        StringBuilder sb = new StringBuilder("scripts " + fs.length + " 个：\n");
        for (File f : fs) {
            if (!f.getName().endsWith(".js")) continue;
            sb.append("  ").append(f.getName()).append("  ").append(f.length()).append(" B\n");
        }
        return sb.toString();
    }

    public static String del(String name) {
        File f = new File(dir(), safeName(name) + ".js");
        return f.exists() && f.delete() ? "已删 " + f.getName() : "没有这个脚本";
    }

    public static String runFile(String name) {
        File f = new File(dir(), safeName(name) + ".js");
        if (!f.exists()) return "没有这个脚本: " + f.getName();
        return run(read(f));
    }

    static String read(File f) {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        } catch (Throwable ignored) {
        } finally {
            if (br != null) try {
                br.close();
            } catch (Throwable ignored) {
            }
        }
        return sb.toString();
    }

    /** 开机把 scripts/*.js 全跑一遍 */
    public static void bootRun() {
        if (sBooted) return;
        sBooted = true;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(6000L);   // 等界面起来
            } catch (Throwable ignored) {
            }
            File[] fs = dir().listFiles();
            if (fs == null) return;
            List<String> names = new ArrayList<>();
            for (File f : fs) if (f.getName().endsWith(".js")) names.add(f.getName());
            for (String n : names) {
                String code = read(new File(dir(), n));
                if (code.trim().isEmpty()) continue;
                try {
                    XhsSpy.log("script", "自启 " + n + " -> " + run(code));
                } catch (Throwable e) {
                    XhsSpy.log("script", "自启 " + n + " 失败 " + e);
                }
            }
        }, "XhsSpyScriptBoot");
        t.setDaemon(true);
        t.start();
    }
}
