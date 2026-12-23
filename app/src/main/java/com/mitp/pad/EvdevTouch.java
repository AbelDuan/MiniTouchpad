package com.mitp.pad;

import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 直接读触摸屏的 evdev 节点，拿到手指坐标——**不经过任何窗口，因此完全不拦截触摸**。
 *
 * 这是唯一能同时满足「知道手指在哪」和「不影响其它应用」的做法：
 * 覆盖层会吃掉触摸，无障碍旁听拿不到坐标，只有内核事件流是纯只读的。
 *
 * 根注入助手以 root 打开 /dev/input/eventN，不改设备权限；应用进程里的可选
 * 长按唤醒仍需要单独授权读取节点。
 *
 * 解析 MT 协议 B：ABS_MT_SLOT / ABS_MT_TRACKING_ID / ABS_MT_POSITION_X|Y。
 */
final class EvdevTouch {

    private static final String TAG = "EvdevTouch";

    private static final int EV_SYN = 0;
    private static final int EV_ABS = 3;
    private static final int SYN_REPORT = 0;
    private static final int ABS_MT_SLOT = 0x2f;
    private static final int ABS_MT_POSITION_X = 0x35;
    private static final int ABS_MT_POSITION_Y = 0x36;
    private static final int ABS_MT_TRACKING_ID = 0x39;

    interface Listener {
        /** 第一根手指按下，坐标已换算成屏幕像素。 */
        void onDown(float x, float y);
        /** 手指仍在屏幕上移动。 */
        void onMove(float x, float y);
        /** 所有手指都离开了。 */
        void onUp();
    }

    /** 根助手里使用的原始触摸回调：坐标仍是 evdev 原始值，不做缩放。 */
    interface RawListener {
        /** timeUs 来自 input_event 时间戳，用于保持按动速度增益连续。 */
        void onRaw(boolean down, int x, int y, long timeUs);
    }

    private static final int EVENT_SIZE = 24;   // 64 位 input_event

    private Thread thread;
    private volatile boolean running;
    private Listener listener;
    private volatile RawListener rawListener;
    private volatile boolean cacheDown;
    private volatile int cacheX, cacheY;
    private volatile long cacheTimeUs;
    /** 坐标缩放：evdev 上报值 → 屏幕像素。默认按物理分辨率直通。 */
    private float scaleX = 1f, scaleY = 1f;
    private int maxRawX = -1, maxRawY = -1;

    void setListener(Listener l) { listener = l; }
    void setRawListener(RawListener l) { rawListener = l; }

    /**
     * 找出能用的触摸屏节点。
     *
     * 注意用「真正 open 一次」来判断权限，不能用 File.canRead()——
     * 后者走 access(2)，会被 SELinux 拒掉，而 open/read 其实是允许的，
     * 结果就是明明能读却判断成读不了。
     */
    static File findTouchDevice() {
        for (int i = 0; i <= 20; i++) {
            String name = deviceName(i);
            if (name == null) continue;
            String n = name.toLowerCase();
            if ((n.contains("touch") || n.contains("touchscreen")) && canOpen(i)) {
                return new File("/dev/input/event" + i);
            }
        }
        for (int i = 0; i <= 20; i++) {
            if (canOpen(i)) return new File("/dev/input/event" + i);
        }
        return null;
    }

    /**
     * 按屏幕面板选择触摸节点：Xiaomi_Touch_Input_0 是内屏，_1 是外屏。
     * 只用于注入助手读取原始事件；找不到时返回 null。
     */
    static File findTouchDevice(int which) {
        for (int i = 0; i <= 20; i++) {
            String name = deviceName(i);
            if (name == null) continue;
            String n = name.toLowerCase();
            if ((n.contains("touch") || n.contains("touchscreen"))
                    && (n.endsWith("_" + which) || n.contains("input_" + which))
                    && canOpen(i)) {
                return new File("/dev/input/event" + i);
            }
        }
        return null;
    }

    private static boolean canOpen(int idx) {
        try (FileInputStream in = new FileInputStream("/dev/input/event" + idx)) {
            return true;
        } catch (Exception e) {
            Log.w(TAG, "open event" + idx + " failed: " + e);
            return false;
        }
    }

    private static String deviceName(int idx) {
        try {
            File sys = new File("/sys/class/input/event" + idx + "/device/name");
            if (!sys.exists()) return null;
            try (FileInputStream in = new FileInputStream(sys)) {
                byte[] b = new byte[128];
                int n = in.read(b);
                if (n <= 0) return null;
                return new String(b, 0, n).trim();
            }
        } catch (Exception e) {
            return null;
        }
    }

    boolean start(File dev) {
        if (running) return true;
        running = true;
        thread = new Thread(() -> loop(dev), "evdev-touch");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    void stop() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
    }

    /** 跟踪启用时立刻回传缓存状态，避免等手指下一次移动。 */
    void emitRawSnapshot() {
        RawListener r = rawListener;
        if (r == null) return;
        long t = cacheTimeUs > 0 ? cacheTimeUs : System.currentTimeMillis() * 1000L;
        if (cacheDown) r.onRaw(true, cacheX, cacheY, t);
        else r.onRaw(false, 0, 0, t);
    }

    private void loop(File dev) {
        List<Integer> slots = new ArrayList<>();
        int cur = 0;
        int[] rawX = new int[16], rawY = new int[16];
        boolean[] active = new boolean[16];
        int downCount = 0;
        int lastX = -1, lastY = -1;
        int rawLastX = -1, rawLastY = -1;

        try (FileInputStream in = new FileInputStream(dev)) {
            byte[] buf = new byte[EVENT_SIZE * 64];
            while (running) {
                int n = in.read(buf);
                if (n <= 0) continue;
                for (int off = 0; off + EVENT_SIZE <= n; off += EVENT_SIZE) {
                    long timeUs = eventTimeUs(buf, off);
                    int type = u16(buf, off + 16);
                    int code = u16(buf, off + 18);
                    int value = s32(buf, off + 20);

                    if (type == EV_ABS) {
                        switch (code) {
                            case ABS_MT_SLOT:
                                if (value >= 0 && value < rawX.length) cur = value;
                                break;
                            case ABS_MT_TRACKING_ID:
                                if (value >= 0) {
                                    active[cur] = true;
                                    downCount++;
                                } else {
                                    active[cur] = false;
                                    if (downCount > 0) downCount--;
                                }
                                break;
                            case ABS_MT_POSITION_X:
                                rawX[cur] = value;
                                break;
                            case ABS_MT_POSITION_Y:
                                rawY[cur] = value;
                                break;
                            default:
                                break;
                        }
                    } else if (type == EV_SYN && code == SYN_REPORT) {
                        Listener l = listener;
                        RawListener raw = rawListener;
                        if (downCount <= 0) {
                            boolean wasRawDown = cacheDown;
                            cacheDown = false;
                            if (raw != null && (wasRawDown || rawLastX >= 0)) {
                                rawLastX = rawLastY = -1;
                                raw.onRaw(false, 0, 0, timeUs);
                            }
                            if (l != null && lastX >= 0) {
                                lastX = lastY = -1;
                                l.onUp();
                            }
                            continue;
                        }
                        if (!active[cur]) continue;
                        int rx = rawX[cur], ry = rawY[cur];
                        if (rx > maxRawX) maxRawX = rx;
                        if (ry > maxRawY) maxRawY = ry;
                        int sx = Math.round(rx * scaleX);
                        int sy = Math.round(ry * scaleY);
                        cacheDown = true;
                        cacheX = sx; cacheY = sy;
                        cacheTimeUs = timeUs;
                        if (raw != null && (sx != rawLastX || sy != rawLastY)) {
                            rawLastX = sx; rawLastY = sy;
                            raw.onRaw(true, sx, sy, timeUs);
                        }
                        if (l != null) {
                            if (lastX < 0) {
                                lastX = sx; lastY = sy;
                                l.onDown(sx, sy);
                            } else if (sx != lastX || sy != lastY) {
                                lastX = sx; lastY = sy;
                                l.onMove(sx, sy);
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "evdev loop ended: " + e);
            cacheDown = false;
            RawListener raw = rawListener;
            if (raw != null) {
                raw.onRaw(false, 0, 0, System.currentTimeMillis() * 1000L);
            }
        }
    }

    /** 实测到的原始坐标上限，用于判断是否需要缩放。 */
    int observedMaxX() { return maxRawX; }
    int observedMaxY() { return maxRawY; }

    void setScreenSize(int w, int h) {
        // 手机上报值一般就是物理像素；只有明显超出时才按实测峰值缩放
        if (maxRawX > w * 1.2f && maxRawX > 0) scaleX = (float) w / (maxRawX + 1);
        if (maxRawY > h * 1.2f && maxRawY > 0) scaleY = (float) h / (maxRawY + 1);
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int s32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | (b[off + 3] << 24);
    }

    /** input_event.time 是 64 位 timeval（秒、微秒）；取低 32 位足够做相对时钟。 */
    private static long eventTimeUs(byte[] b, int off) {
        long sec = s32(b, off) & 0xffffffffL;
        long usec = s32(b, off + 8) & 0xffffffffL;
        return sec * 1_000_000L + usec;
    }
}
