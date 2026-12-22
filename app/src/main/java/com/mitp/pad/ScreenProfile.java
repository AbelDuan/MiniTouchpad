package com.mitp.pad;

import android.content.Context;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;

/**
 * 四个可独立记忆位置的屏幕状态：外屏/内屏 × 竖屏/横屏。
 *
 * 折叠屏切换面板时，服务只拿到当前窗口尺寸，系统也不一定把熄灭的另一块屏
 * 列进 DisplayManager.getDisplays()。因此按 Android 的 sw600dp 分界判断：
 * 当前最短边 ≥ 600dp 视为展开内屏，小于 600dp 视为外屏。
 */
final class ScreenProfile {
    static final String OUTER_PORTRAIT = "outer_portrait";
    static final String OUTER_LANDSCAPE = "outer_landscape";
    static final String INNER_PORTRAIT = "inner_portrait";
    static final String INNER_LANDSCAPE = "inner_landscape";
    static final String[] ALL = {
            OUTER_PORTRAIT, OUTER_LANDSCAPE, INNER_PORTRAIT, INNER_LANDSCAPE
    };
    static final String[] SIDES = {"left", "right"};

    private ScreenProfile() {}

    static String key(Context c) {
        boolean inner = true;
        boolean landscape = false;
        try {
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager)
                            c.getSystemService(Context.DISPLAY_SERVICE);
            Display current = null;
            if (dm != null) {
                long best = -1;
                for (Display d : dm.getDisplays()) {
                    if (d == null || d.getState() != Display.STATE_ON) continue;
                    DisplayMetrics m = new DisplayMetrics();
                    d.getRealMetrics(m);
                    long area = (long) m.widthPixels * m.heightPixels;
                    // 折叠态往往只有亮着的外屏；展开态内屏亮、面积更大。
                    if (area > best) { best = area; current = d; }
                }
            }
            if (current == null && wm != null) current = wm.getDefaultDisplay();
            if (current != null) {
                DisplayMetrics cur = new DisplayMetrics();
                current.getRealMetrics(cur);
                landscape = cur.widthPixels > cur.heightPixels;
                float shortestDp = Math.min(cur.widthPixels, cur.heightPixels)
                        / (cur.densityDpi / 160f);
                inner = shortestDp >= 600f;
            }
        } catch (Throwable ignored) { }
        if (inner) return landscape ? INNER_LANDSCAPE : INNER_PORTRAIT;
        return landscape ? OUTER_LANDSCAPE : OUTER_PORTRAIT;
    }

    static String label(String key) {
        if (OUTER_LANDSCAPE.equals(key)) return "外屏横屏";
        if (INNER_PORTRAIT.equals(key)) return "内屏竖屏";
        if (INNER_LANDSCAPE.equals(key)) return "内屏横屏";
        return "外屏竖屏";
    }

    static String withSide(String profile, String side) {
        return profile + "_" + (("left".equals(side)) ? "left" : "right");
    }

    static String sideLabel(String side) {
        return "left".equals(side) ? "左侧" : "右侧";
    }
}
