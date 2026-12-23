package com.mitp.pad;

import android.content.Context;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * root 直连注入客户端：常驻一个 app_process 助手，用管道连续发送触摸事件。
 *
 * 这是上游 v2.0.0 的按住拖动实现：按下是真实 DOWN、移动是连续 MOVE、
 * 松手是真实 UP，文本选择/列表拖动/滚动条都按系统原生手势处理。
 * 无障碍 dispatchGesture 的虚拟手势会被系统在真实手指移动时取消，手感差很多。
 */
final class InjectorClient {

    interface RawListener {
        void onRaw(int session, boolean down, int x, int y, long timeUs);
    }

    private static final Object LOCK = new Object();
    private static final Object QUEUE = new Object();
    private static final Object WRITE = new Object();

    private static Context ctx;
    private static Process proc;
    private static OutputStream out;
    private static boolean starting;

    /** 按下/抬起必须逐个发，不能合并。 */
    private static final ArrayDeque<int[]> EVENTS = new ArrayDeque<>();
    /** MOVE 只保留最新一个，系统本来也会合并。 */
    private static float moveX, moveY;
    private static boolean hasMove;
    private static Thread worker;
    private static volatile RawListener rawListener;

    private InjectorClient() {}

    static boolean ready() {
        synchronized (LOCK) { return out != null; }
    }

    static void setRawListener(RawListener l) {
        rawListener = l;
    }

    static void startRawTracking(boolean inner, int session) {
        writeLine("T 1 " + (inner ? "inner" : "outer") + " " + session);
    }

    static void stopRawTracking() {
        writeLine("T 0");
    }

    /** 幂等启动。失败时保持未就绪，调用方自然退回无障碍手势。 */
    static void ensure(final Context c) {
        synchronized (LOCK) {
            if (out != null || starting) return;
            starting = true;
            ctx = c.getApplicationContext();
        }
        new Thread(() -> {
            try {
                if (!startRoot()) Logs.w(ctx, "inject", "root 直连注入不可用");
            } finally {
                synchronized (LOCK) { starting = false; }
            }
        }, "injector-start").start();
    }

    private static boolean startRoot() {
        try {
            if (RootBridge.suPath() == null && !RootBridge.isAvailable()) return false;
            String su = RootBridge.suPath();
            if (su == null) return false;
            String cmd = "CLASSPATH=" + ctx.getPackageCodePath()
                    + " /system/bin/app_process /system/bin com.mitp.pad.InjectorMain";
            Process p = new ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start();
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String hello = r.readLine(); // 助手起来先回一行 OK
            if (!"OK".equals(hello)) {
                Logs.w(ctx, "inject", "helper said: " + hello);
                p.destroy();
                return false;
            }
            synchronized (LOCK) {
                proc = p;
                out = p.getOutputStream();
            }
            new Thread(() -> drain(p, r), "injector-drain").start();
            Logs.w(ctx, "inject", "backend=root");
            return true;
        } catch (Exception e) {
            Logs.w(ctx, "inject", "root start failed: " + e);
            return false;
        }
    }

    /** 不读助手输出会把它卡死在管道写满上；输出只作诊断日志。 */
    private static void drain(Process p, BufferedReader r) {
        try {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("R ")) {
                    String[] parts = line.split(" ");
                    RawListener l = rawListener;
                    if (l != null && parts.length >= 6) {
                        try {
                            l.onRaw(Integer.parseInt(parts[1]), "1".equals(parts[2]),
                                    Integer.parseInt(parts[3]), Integer.parseInt(parts[4]),
                                    Long.parseLong(parts[5]));
                        } catch (Exception ignored) {
                        }
                    }
                    continue;
                }
                Logs.w(ctx, "inject", line);
            }
        } catch (Exception ignored) {
        } finally {
            RawListener l = rawListener;
            if (l != null) {
                try {
                    l.onRaw(0, false, 0, 0, 0L);
                } catch (Exception ignored) {
                }
            }
            synchronized (LOCK) {
                if (proc == p) {
                    proc = null;
                    out = null;
                }
            }
        }
    }

    /** 主线程只入队；真正写管道在注入线程上。 */
    static void touch(int action, float x, float y) {
        synchronized (QUEUE) {
            if (action == MotionEvent.ACTION_MOVE) {
                moveX = x;
                moveY = y;
                hasMove = true;
            } else {
                // 按下/抬起之前攒着的 MOVE 作废，否则会排到抬起之后。
                hasMove = false;
                EVENTS.add(new int[]{action, Math.round(x), Math.round(y)});
            }
            if (worker == null) {
                worker = new Thread(InjectorClient::loop, "inject-worker");
                worker.setDaemon(true);
                worker.start();
            }
            QUEUE.notifyAll();
        }
    }

    private static void loop() {
        while (true) {
            int action = MotionEvent.ACTION_MOVE, x = 0, y = 0;
            boolean have = false;
            synchronized (QUEUE) {
                if (!EVENTS.isEmpty()) {
                    int[] e = EVENTS.poll();
                    action = e[0];
                    x = e[1];
                    y = e[2];
                    have = true;
                } else if (hasMove) {
                    x = Math.round(moveX);
                    y = Math.round(moveY);
                    hasMove = false;
                    have = true;
                } else {
                    try {
                        QUEUE.wait();
                    } catch (InterruptedException ignored) {
                        // 继续等下一个事件
                    }
                }
            }
            if (have) send(action, x, y);
        }
    }

    private static void send(int action, int x, int y) {
        OutputStream o;
        synchronized (LOCK) { o = out; }
        if (o == null) return;
        char op = action == MotionEvent.ACTION_DOWN ? 'D'
                : action == MotionEvent.ACTION_UP ? 'U' : 'M';
        try {
            synchronized (WRITE) {
                o.write((op + " " + x + " " + y + "\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
        } catch (Exception e) {
            close();
        }
    }

    private static void writeLine(String line) {
        OutputStream o;
        synchronized (LOCK) { o = out; }
        if (o == null) return;
        try {
            synchronized (WRITE) {
                o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                o.flush();
            }
        } catch (Exception e) {
            close();
        }
    }

    /** 断开助手；下次 ensure 会重新起。 */
    static void close() {
        Process p;
        synchronized (LOCK) {
            p = proc;
            proc = null;
            out = null;
        }
        if (p != null) p.destroy();
    }
}
