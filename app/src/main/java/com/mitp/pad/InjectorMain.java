package com.mitp.pad;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * root 后台注入进程。由 InjectorClient 以 app_process 启动，stdin/stdout 走管道。
 * 注入协议：D x y 按下 / M x y 移动 / U x y 抬起。
 * 原始触摸协议：T 1 inner|outer session 开始，T 0 停止；助手输出
 * R session down x y timeUs。原始触摸只读，不接管系统分发。
 */
public final class InjectorMain {
    private static final Object OUT = new Object();
    private static final EvdevTouch[] RAW = new EvdevTouch[2];
    private static volatile int rawDevice = -1;
    private static volatile int rawSession = 0;

    public static void main(String[] args) {
        synchronized (OUT) {
            System.out.println("OK");
            System.out.flush();
        }
        startRawReaders();
        BufferedReader r = new BufferedReader(new InputStreamReader(System.in));
        while (true) {
            try {
                String line = r.readLine();
                if (line == null) return; // app 侧断开，本进程退出
                if (line.length() < 2) continue;
                char op = line.charAt(0);
                if (op == 'T') {
                    handleTrack(line);
                    continue;
                }
                String[] p = line.substring(1).trim().split(" ");
                int action = op == 'D' ? 0 : op == 'U' ? 1 : 2;
                InjectorCore.touch(action, Float.parseFloat(p[0]), Float.parseFloat(p[1]));
            } catch (Exception e) {
                synchronized (OUT) {
                    System.out.println("ERR " + e);
                    System.out.flush();
                }
            }
        }
    }

    private static void startRawReaders() {
        for (int i = 0; i < 2; i++) {
            try {
                java.io.File dev = EvdevTouch.findTouchDevice(i);
                if (dev == null) continue;
                final int index = i;
                EvdevTouch t = new EvdevTouch();
                t.setRawListener((down, x, y, timeUs) -> emitRaw(index, down, x, y, timeUs));
                if (t.start(dev)) RAW[i] = t;
            } catch (Throwable ignored) {
                // 原始触摸助手不可用时，调用方仍可按原路径触摸；不阻塞注入助手自身。
            }
        }
    }

    private static void emitRaw(int index, boolean down, int x, int y, long timeUs) {
        if (rawDevice != index || rawSession == 0) return;
        int session = rawSession;
        synchronized (OUT) {
            System.out.println("R " + session + " " + (down ? 1 : 0) + " "
                    + x + " " + y + " " + timeUs);
            System.out.flush();
        }
    }

    private static void handleTrack(String line) {
        String[] p = line.trim().split(" ");
        if (p.length < 2 || !"1".equals(p[1])) {
            rawDevice = -1;
            rawSession = 0;
            return;
        }
        if (p.length < 4) return;
        int idx = p[2].startsWith("outer") ? 1 : 0;
        int session;
        try {
            session = Integer.parseInt(p[3]);
        } catch (Exception e) {
            return;
        }
        if (session <= 0) return;
        rawSession = session;
        rawDevice = idx;
        EvdevTouch t = RAW[idx];
        if (t != null) t.emitRawSnapshot();
    }
}
