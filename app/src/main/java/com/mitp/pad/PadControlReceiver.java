package com.mitp.pad;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * HyperEdge 等外部模块调用触控板的稳定接口。
 *
 * 推荐用显式 Intent 发到本 Receiver，兼容 Android 8+ 的后台广播限制：
 *
 *   Intent i = new Intent("com.mitp.pad.action.CONTROL")
 *       .setComponent(new ComponentName("com.mitp.pad", "com.mitp.pad.PadControlReceiver"));
 *   i.putExtra(PadControlReceiver.EXTRA_MODE, "toggle");   // 默认
 *   i.putExtra(PadControlReceiver.EXTRA_SIDE, "right");    // left / right
 *   context.sendBroadcast(i);
 *
 * 位置由应用内「位置记忆」的 4 屏幕状态 × 左右槽决定。SIDE 同时决定落点用
 * 左/右位置槽，以及“同侧再触发=关闭”；X/Y/Y_FRACTION 保留兼容，只用于没有
 * SIDE 时推断触发侧，不再作为精确落点。
 */
public class PadControlReceiver extends BroadcastReceiver {

    public static final String ACTION_CONTROL = "com.mitp.pad.action.CONTROL";

    /** toggle（默认）/ show / hide / enable / disable / move。 */
    public static final String EXTRA_MODE = "com.mitp.pad.extra.MODE";
    /** left / right。省略时用 X 推断。 */
    public static final String EXTRA_SIDE = "com.mitp.pad.extra.SIDE";
    /** 手势触点物理像素坐标（当前显示屏坐标系）；仅用于推断左右触发侧。 */
    public static final String EXTRA_X = "com.mitp.pad.extra.X";
    public static final String EXTRA_Y = "com.mitp.pad.extra.Y";
    /** 纵向归一化锚点 0..1；保留兼容，不再用于落点。 */
    public static final String EXTRA_Y_FRACTION = "com.mitp.pad.extra.Y_FRACTION";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        String action = intent.getAction();
        if (action != null && !ACTION_CONTROL.equals(action)) return;
        Bundle b = intent.getExtras();
        String mode = b == null ? null : stringExtra(b, EXTRA_MODE);
        if (mode == null || mode.trim().isEmpty()) mode = "toggle";
        String side = b == null ? null : stringExtra(b, EXTRA_SIDE);
        float x = b == null ? Float.NaN : floatExtra(b, EXTRA_X);
        float y = b == null ? Float.NaN : floatExtra(b, EXTRA_Y);
        float yf = b == null ? Float.NaN : floatExtra(b, EXTRA_Y_FRACTION);
        Logs.w(context, "control", "receive mode=" + mode + " side=" + side
                + " x=" + x + " y=" + y + " yf=" + yf);
        PadAccessibilityService.handleControl(context.getApplicationContext(),
                mode, side, x, y, yf);
    }

    private static String stringExtra(Bundle b, String key) {
        Object v = b.get(key);
        if (v == null) return null;
        return String.valueOf(v);
    }

    private static float floatExtra(Bundle b, String key) {
        Object v = b.get(key);
        if (v instanceof Number) return ((Number) v).floatValue();
        if (v instanceof String) {
            try { return Float.parseFloat((String) v); } catch (Exception ignored) { }
        }
        return Float.NaN;
    }
}
