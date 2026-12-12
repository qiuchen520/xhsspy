package com.rxw.xhsspy;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * ProcHub —— 把小红书的每个进程都串起来。
 *
 * 原理：模块对 com.xingin.xhs 的每个进程都会加载（主进程、:push、:remote ...），
 * 每个进程里都有一份 MiniServer。所以"掌控全部进程"不需要什么黑科技，
 * 只要让它们互相认识、并且能互相调用就行：
 *
 *   1. 每个进程启动成功后，把自己的 pid / 进程名 / 端口 写进
 *      files/XhsSpy/procs/<pid>.json，并且每 60 秒刷新一次时间戳（心跳）
 *   2. 任何进程都能读这个目录，于是知道"现在有哪些进程、各自在哪个端口"
 *   3. 每个进程暴露一个 POST /call 端点：{tool, args} -> 直接在该进程里执行工具
 *
 * 于是你在一个 MCP 连接上（连的是哪个进程无所谓）就能：
 *   proc_list                          看有哪些进程
 *   proc_call proc=:push tool=...      指定进程跑
 *   任意工具加 proc=xxx 参数            自动转发到那个进程
 *   proc_all tool=ui_find args=...     所有进程一起跑，结果拼起来
 */
public class ProcHub {

    /** 心跳超过这个时间就当它死了 */
    static final long TTL = 10 * 60 * 1000L;

    static File dir() {
        File d = new File(XhsSpy.outDir(), "procs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File mine() {
        return new File(dir(), android.os.Process.myPid() + ".json");
    }

    /** 注册自己 + 起心跳线程 */
    static void register(int port, String name) {
        write(port, name);
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(300000L);
                } catch (Throwable ignored) {
                    return;
                }
                write(port, name);
            }
        }, "XhsSpyHeartbeat");
        t.setDaemon(true);
        t.start();
    }

    static void write(int port, String name) {
        try {
            JSONObject o = new JSONObject();
            o.put("pid", android.os.Process.myPid());
            o.put("name", name == null ? "" : name);
            o.put("port", port);
            o.put("ts", System.currentTimeMillis());
            FileOutputStream os = new FileOutputStream(mine());
            os.write(o.toString().getBytes("UTF-8"));
            os.close();
        } catch (Throwable ignored) {
        }
    }

    /** 下线时把自己摘掉 */
    static void unregister() {
        try {
            File f = mine();
            if (f.exists()) f.delete();
        } catch (Throwable ignored) {
        }
    }

    public static class Proc {
        public int pid;
        public int port;
        public String name = "";
        public long ts;

        public String label() {
            return (name == null || name.isEmpty() ? "?" : name) + " (pid " + pid + ":" + port + ")";
        }
    }

    public static List<Proc> list() {
        List<Proc> out = new ArrayList<>();
        File[] fs = dir().listFiles();
        if (fs == null) return out;
        long now = System.currentTimeMillis();
        for (File f : fs) {
            if (!f.getName().endsWith(".json")) continue;
            try {
                JSONObject o = new JSONObject(readAll(f));
                Proc p = new Proc();
                p.pid = o.optInt("pid");
                p.port = o.optInt("port");
                p.name = o.optString("name", "");
                p.ts = o.optLong("ts");
                if (p.pid <= 0 || p.port <= 0) continue;
                if (now - p.ts > TTL) continue;
                // 进程真死了就把条子撕了
                if (!new File("/proc/" + p.pid).exists()) {
                    try {
                        f.delete();
                    } catch (Throwable ignored) {
                    }
                    continue;
                }
                out.add(p);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 按 pid、端口或进程名片段找 */
    static Proc pick(String key) {
        if (key == null) return null;
        String k = key.trim();
        if (k.isEmpty()) return null;
        List<Proc> all = list();
        for (Proc p : all) {
            if (String.valueOf(p.pid).equals(k) || String.valueOf(p.port).equals(k)) return p;
        }
        for (Proc p : all) {
            if (p.name != null && p.name.equals(k)) return p;
        }
        for (Proc p : all) {
            if (p.name != null && p.name.toLowerCase(java.util.Locale.US)
                    .contains(k.toLowerCase(java.util.Locale.US))) return p;
        }
        return null;
    }

    // ------------------------------------------------------------ 远程调用

    /** 在本机某个端口上跑一个工具，返回纯文本 */
    public static String callOn(int port, String tool, JSONObject args, int timeoutMs) {
        try {
            JSONObject req = new JSONObject();
            req.put("tool", tool);
            JSONObject a = args == null ? new JSONObject() : new JSONObject(args.toString());
            a.remove("proc");
            req.put("args", a);
            String body = post("http://127.0.0.1:" + port + "/call",
                    req.toString().getBytes("UTF-8"), timeoutMs);
            return textOf(body);
        } catch (Throwable t) {
            return "转发失败: " + t;
        }
    }

    /** 按 pid / 端口 / 进程名调一个工具 */
    public static String callProc(String key, String tool, JSONObject args) {
        Proc p = pick(key);
        if (p == null) return "没有这个进程: " + key + "（先 proc_list）";
        return callOn(p.port, tool, args, 30000);
    }

    /** 所有进程同一个工具跑一遍 */
    public static String callAll(String tool, JSONObject args) {
        List<Proc> ps = list();
        StringBuilder sb = new StringBuilder();
        sb.append("进程 ").append(ps.size()).append(" 个\n");
        for (Proc p : ps) {
            sb.append("\n==== ").append(p.label()).append(" ====\n");
            String r = callOn(p.port, tool, args, 30000);
            sb.append(r == null ? "(没响应)" : r.trim()).append('\n');
        }
        if (ps.isEmpty()) sb.append("(还没有子进程注册，重启一下小红书让每个进程都跑一遍)\n");
        return sb.toString();
    }

    static String post(String url, byte[] body, int timeoutMs) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(800);
            c.setReadTimeout(timeoutMs);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.getOutputStream().write(body);
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is == null) return null;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) try {
                c.disconnect();
            } catch (Throwable ignored) {
            }
        }
    }

    /** /call 返回的是 MCP 那套 {content:[{text}]}，扒出纯文本 */
    static String textOf(String json) {
        if (json == null) return null;
        try {
            JSONObject o = new JSONObject(json);
            JSONArray a = o.optJSONArray("content");
            if (a != null && a.length() > 0) {
                JSONObject c0 = a.optJSONObject(0);
                if (c0 != null) return c0.optString("text", "");
            }
            return o.toString();
        } catch (Throwable t) {
            return json;
        }
    }

    /** "a=1&b=2" 或 {"a":"1"} 都认 */
    public static JSONObject parseArgs(String s) {
        JSONObject o = new JSONObject();
        if (s == null || s.trim().isEmpty()) return o;
        String t = s.trim();
        try {
            if (t.startsWith("{")) return new JSONObject(t);
        } catch (Throwable ignored) {
        }
        for (String kv : t.split("[&,]")) {
            int i = kv.indexOf('=');
            if (i <= 0) continue;
            try {
                o.put(kv.substring(0, i).trim(), kv.substring(i + 1).trim());
            } catch (Throwable ignored) {
            }
        }
        return o;
    }

    // ------------------------------------------------------------ 给工具层用的几个入口

    /** 除了自己以外所有已注册进程的端口（给 tree/dex 这种聚合工具用） */
    public static java.util.List<Integer> otherPorts() {
        java.util.List<Integer> out = new ArrayList<>();
        int me = XhsSpy.sServer == null ? -1 : XhsSpy.sServer.port;
        for (Proc p : list()) if (p.port != me) out.add(p.port);
        return out;
    }

    public static String procs() {
        List<Proc> ps = list();
        StringBuilder sb = new StringBuilder();
        sb.append("本进程 pid=").append(android.os.Process.myPid());
        if (XhsSpy.sServer != null) sb.append(" port=").append(XhsSpy.sServer.port);
        sb.append('\n');
        sb.append("已注册进程 ").append(ps.size()).append(" 个（心跳 ").append(TTL / 60000).append(" 分钟内有效）\n");
        for (Proc p : ps) {
            boolean me = p.pid == android.os.Process.myPid();
            sb.append("  ").append(p.label()).append(me ? "  ← 本进程" : "").append('\n');
        }
        if (ps.size() <= 1) {
            sb.append("\n只有自己：别的进程可能是重启后还没起来。把小红书彻底关掉重开一次，\n")
              .append("让每个进程都跑过 handleLoadPackage，它们就会各自注册。\n");
        }
        return sb.toString();
    }

    static String readAll(File f) throws Exception {
        java.io.FileInputStream is = new java.io.FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } finally {
            try {
                is.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
