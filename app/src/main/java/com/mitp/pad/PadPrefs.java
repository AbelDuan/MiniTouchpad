package com.mitp.pad;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 唯一设置存储。
 *
 * 两层能力的所有开关都在这里：
 *  - 基础层（无障碍，免 Root）：光标 / 板体 / 闲置隐藏 / 长按 / 瞬间滑动 / 场景
 *  - Root 增强层：自动开启无障碍、保活
 *
 * 进程内复用同一个 SharedPreferences 实例：拖动手势与遮挡轮询都会读设置，
 * 省掉每次 find 的开销。
 */
public final class PadPrefs {

    private static final String FILE = "pad";
    private static SharedPreferences instance;
    private static Set<String> hiddenCache;      // 自动隐藏应用名单

    private PadPrefs() {}

    private static SharedPreferences sp(Context c) {
        if (instance == null) {
            instance = c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
        }
        return instance;
    }

    private static void put(Context c, String key, Object v) {
        SharedPreferences.Editor e = sp(c).edit();
        if (v instanceof Integer) e.putInt(key, (Integer) v);
        else if (v instanceof Boolean) e.putBoolean(key, (Boolean) v);
        else if (v instanceof String) e.putString(key, (String) v);
        // 同步提交：apply() 异步落盘，紧接着重建服务会读到旧值，
        // 表现就是「开关开了但悬浮板没出来」。这里几毫秒换确定性。
        e.commit();
    }

    // ------------------------------------------------------------------ 基础
    public static boolean enabled(Context c) { return sp(c).getBoolean("enabled", true); }
    public static void setEnabled(Context c, boolean v) { put(c, "enabled", v); }

    /** 光标相对手指倍率，1.0 + progress/100*3。 */
    public static float speed(Context c) { return 1f + speedProgress(c) / 100f * 3f; }
    public static int speedProgress(Context c) { return sp(c).getInt("speed", 34); }
    public static void setSpeedProgress(Context c, int v) { put(c, "speed", v); }

    /** 触控板直径 dp。 */
    public static int sizeDp(Context c) { return sp(c).getInt("size", 148); }
    public static void setSizeDp(Context c, int v) { put(c, "size", v); }

    /** 不透明度 20~95。 */
    public static int alphaPercent(Context c) { return sp(c).getInt("alpha", 72); }
    public static void setAlphaPercent(Context c, int v) { put(c, "alpha", v); }

    /**
     * 质感 / 外观风格。MIUIX 四档：
     * 0 玻璃（默认） 1 拟物凹陷 2 哑光深灰 3 极简线性
     */
    public static int style(Context c) { return sp(c).getInt("style", 0); }
    public static void setStyle(Context c, int v) { put(c, "style", v); }

    public static int edgeRevealPercent(Context c) { return sp(c).getInt("edge_reveal", 22); }
    public static void setEdgeRevealPercent(Context c, int v) { put(c, "edge_reveal", v); }

    public static boolean unfoldedOnly(Context c) { return sp(c).getBoolean("unfolded_only", true); }
    public static void setUnfoldedOnly(Context c, boolean v) { put(c, "unfolded_only", v); }

    public static int padX(Context c) { return sp(c).getInt("pad_x", Integer.MIN_VALUE); }
    public static int padY(Context c) { return sp(c).getInt("pad_y", Integer.MIN_VALUE); }
    public static void setPadPos(Context c, int x, int y) {
        sp(c).edit().putInt("pad_x", x).putInt("pad_y", y).apply();
    }

    public static boolean excludeRecents(Context c) { return sp(c).getBoolean("exclude_recents", true); }
    public static void setExcludeRecents(Context c, boolean v) { put(c, "exclude_recents", v); }
    public static boolean guided(Context c) { return sp(c).getBoolean("guided", false); }
    public static void setGuided(Context c, boolean v) { put(c, "guided", v); }

    // ---------------------------------------------------------- 隐藏 / 收起
    /** 闲置多少秒后自动隐藏。0 = 永不（等价于关掉自动隐藏）。 */
    public static int hideTimeoutSec(Context c) { return collapseSeconds(c); }
    public static void setHideTimeoutSec(Context c, int v) { setCollapseSeconds(c, v); }

    // 以下两项对齐上游 v1.8.0 的语义：autoCollapse 控制「闲下来要不要收」，
    // collapseSeconds 是收起的等待时长。
    /** 闲置多久自动收起/隐藏，单位秒（3 ~ 60）。 */
    public static int collapseSeconds(Context c) { return sp(c).getInt("collapse_sec", 12); }
    public static void setCollapseSeconds(Context c, int v) { put(c, "collapse_sec", v); }

    // ------------------------------------------- 长按唤醒（evdev 旁路，不拦截触摸）
    /** 是否启用从触摸设备旁路读取来实现长按唤醒。 */
    public static boolean evdevWakeEnabled(Context c) { return sp(c).getBoolean("evdev_on", false); }
    public static void setEvdevWakeEnabled(Context c, boolean v) { put(c, "evdev_on", v); }

    /** 按住多久唤出 ms。 */
    public static int evdevHoldMs(Context c) { return sp(c).getInt("evdev_ms", 600); }
    public static void setEvdevHoldMs(Context c, int v) { put(c, "evdev_ms", v); }

    /** 长按的晃动容错 dp。 */
    public static int evdevSlopDp(Context c) { return sp(c).getInt("evdev_slop", 16); }
    public static void setEvdevSlopDp(Context c, int v) { put(c, "evdev_slop", v); }

    /** 光标灵敏度：手指移动 1dp，光标移动多少 dp（乘 10 存整数）。 */
    public static int cursorSpeedPct(Context c) { return sp(c).getInt("cursor_speed", 100); }
    public static void setCursorSpeedPct(Context c, int v) { put(c, "cursor_speed", v); }

    /** 外圈环透明度（百分比），与内圈摇杆帽分开调。 */
    public static int ringAlphaPercent(Context c) { return sp(c).getInt("ring_alpha", 100); }
    public static void setRingAlphaPercent(Context c, int v) { put(c, "ring_alpha", v); }

    /** 长按外圈多久解锁「拖动整块板」ms。 */
    public static int padDragUnlockMs(Context c) { return sp(c).getInt("drag_unlock", 2000); }
    public static void setPadDragUnlockMs(Context c, int v) { put(c, "drag_unlock", v); }

    /** 光标死区 dp：小于它的抖动直接忽略（默认 2dp，0 关闭过滤）。 */
    public static int cursorDeadzoneDp(Context c) { return sp(c).getInt("cursor_dead", 2); }
    public static void setCursorDeadzoneDp(Context c, int v) { put(c, "cursor_dead", v); }

    /** 是否启用闲置自动收起。关掉之后触控板一直停在原位。 */
    public static boolean autoCollapse(Context c) { return sp(c).getBoolean("auto_collapse", true); }
    public static void setAutoCollapse(Context c, boolean v) { put(c, "auto_collapse", v); }

    // ------------------------------------------------------------ 长按 / 甩动
    /**
     * 长按判定时长 ms。滑块范围 250~650，舒适区 320~450。
     * 原写死 420ms，这里交给用户。
     */
    public static int longPressMs(Context c) { return sp(c).getInt("long_ms", 380); }
    public static void setLongPressMs(Context c, int v) { put(c, "long_ms", v); }

    /** 瞬间滑动最小位移 dp。 */
    public static int flickDistDp(Context c) { return sp(c).getInt("flick_dp", 36); }
    public static void setFlickDistDp(Context c, int v) { put(c, "flick_dp", v); }

    /** 瞬间滑动最小松手速度 dp/s。 */
    public static int flickVelDp(Context c) { return sp(c).getInt("flick_vel", 820); }
    public static void setFlickVelDp(Context c, int v) { put(c, "flick_vel", v); }

    /**
     * 快速滑动期间冻结光标：判定为翻页手势时不推光标、也不弹回，
     * 光标就停在原位（旧做法是跟随后复位，看起来乱跳）。
     */
    public static boolean flickFreezeCursor(Context c) {
        return sp(c).getBoolean("flick_freeze", true);
    }
    public static void setFlickFreezeCursor(Context c, boolean v) { put(c, "flick_freeze", v); }

    // ------------------------------------------------------- 界面分类自动隐藏
    /**
     * 位掩码，哪些场景自动隐藏触控板：
     * bit0 锁屏  bit1 输入法  bit2 通知栏/控制中心  bit3 全屏视频  bit4 游戏  bit5 指定应用名单
     * 默认除「游戏」外全开（游戏识别不可靠，用户可自行打开或加名单）。
     */
    public static int hideScenes(Context c) { return sp(c).getInt("hide_scenes", 0b10_1111); }
    public static void setHideScenes(Context c, int mask) { put(c, "hide_scenes", mask); }
    public static boolean hideScene(Context c, int bit) { return (hideScenes(c) & (1 << bit)) != 0; }

    public static boolean hideInFullscreen(Context c) { return hideScene(c, 3); }
    public static boolean hideInGame(Context c) { return hideScene(c, 4); }

    /** 自动隐藏应用名单（与热区黑名单相互独立）。 */
    public static Set<String> hiddenApps(Context c) {
        if (hiddenCache != null) return hiddenCache;
        hiddenCache = parseSet(sp(c).getString("hidden_apps", ""));
        return hiddenCache;
    }
    public static void setHiddenApps(Context c, Set<String> apps) {
        put(c, "hidden_apps", join(apps));
        hiddenCache = null;
    }

    // ----------------------------------------------------------- Root 增强层
    /** Root 增强总开关（无 Root 时显示不可用）。 */
    public static boolean rootEnabled(Context c) { return sp(c).getBoolean("root_on", false); }
    public static void setRootEnabled(Context c, boolean v) { put(c, "root_on", v); }

    /** 用 Root 自动写入无障碍设置，免除手动去系统设置里打开。 */
    public static boolean rootAutoA11y(Context c) { return sp(c).getBoolean("root_a11y", true); }
    public static void setRootAutoA11y(Context c, boolean v) { put(c, "root_a11y", v); }

    /** 用 Root 调整 oom_score_adj + deviceidle 白名单做保活。 */
    public static boolean rootKeepAlive(Context c) { return sp(c).getBoolean("root_keep", true); }
    public static void setRootKeepAlive(Context c, boolean v) { put(c, "root_keep", v); }

    /**
     * 是否已经做过「首次探测到 Root 就自动开增强」这一步。
     * 只做一次：用户之后手动关掉总开关，不再被强行打开。
     */
    public static boolean rootAutoArmed(Context c) { return sp(c).getBoolean("root_armed", false); }
    public static void setRootAutoArmed(Context c, boolean v) { put(c, "root_armed", v); }

    // ------------------------------------------------------------------ 工具
    private static Set<String> parseSet(String raw) {
        Set<String> s = new LinkedHashSet<>();
        if (raw != null && !raw.isEmpty()) {
            for (String p : raw.split(",")) if (!p.trim().isEmpty()) s.add(p.trim());
        }
        return s;
    }

    private static String join(Set<String> apps) {
        return apps == null ? "" : String.join(",", apps);
    }
}
