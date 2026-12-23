package com.mitp.pad;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * 真正把事件塞进 InputDispatcher 的地方（上游 v2.0.0 同款）。
 *
 * 调用方必须是 root 身份（持有 INJECT_EVENTS）。InputManager 是隐藏 API，
 * 不同 Android 版本入口类名不同，按候选顺序尝试。
 */
final class InjectorCore {

    private static Object manager;
    private static Method inject;
    private static long downTime;
    /**
     * 不用 physical 手指常见的 pointerId=0。触控板本身在屏幕上按住时，
     * 小米多分屏的 InputMonitor 会把真实手指和下发的指针一起跟踪；
     * 下发 pointerId=1 后，它最后记录的 mPointDownId=1，会忽略同时存在的
     * 真实手指 pointerId=0 的事件，只在注入指针上继续拖动分隔条。
     */
    private static final int INJECT_POINTER_ID = 1;

    private InjectorCore() {}

    private static synchronized void init() {
        if (manager != null) return;
        String[][] candidates = {
                {"android.hardware.input.InputManager", "getInstance"},
                {"android.hardware.input.InputManagerGlobal", "getInstance"},
        };
        for (String[] candidate : candidates) {
            try {
                Class<?> c = Class.forName(candidate[0]);
                Object m = c.getMethod(candidate[1]).invoke(null);
                if (m == null) continue;
                manager = m;
                inject = c.getMethod("injectInputEvent", InputEvent.class, int.class);
                System.out.println("INFO using " + candidate[0]);
                System.out.flush();
                return;
            } catch (Throwable ignored) {
                // 换下一个版本入口。
            }
        }
        report("no InputManager");
    }

    static synchronized void touch(int action, float x, float y) {
        init();
        if (inject == null) return;
        try {
            long now = SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN) downTime = now;
            MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
            props[0] = new MotionEvent.PointerProperties();
            props[0].id = INJECT_POINTER_ID;
            props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
            MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
            coords[0] = new MotionEvent.PointerCoords();
            coords[0].x = x;
            coords[0].y = y;
            coords[0].pressure = 1f;
            coords[0].size = 1f;
            MotionEvent e = MotionEvent.obtain(downTime, now, action, 1, props, coords,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC。
            Object ok = inject.invoke(manager, e, 0);
            e.recycle();
            if (!Boolean.TRUE.equals(ok)) report("inject returned " + ok);
        } catch (Throwable t) {
            report("touch failed: " + rootCause(t));
        }
    }

    private static void report(String msg) {
        System.out.println("ERR " + msg);
        System.out.flush();
    }

    private static Throwable rootCause(Throwable t) {
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t;
    }
}
