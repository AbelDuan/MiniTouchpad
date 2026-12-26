package com.mitp.pad;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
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
    private static Set<String> hiddenCache;      // 黑名单：任何情况下强制隐藏的应用
    private static Set<String> forceShowCache;   // 白名单：隐藏场景下仍强制显示的应用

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
    private static final String ENABLED_OUTER = "enabled_outer";
    private static final String ENABLED_INNER = "enabled_inner";

    /**
     * 内、外屏各记一份开关状态，完全独立；不再用“仅在展开大屏显示”这种一刀切的开关。
     * 升级时从旧的单一 enabled 值各复制一份，之后每次只改当前屏幕那一份。
     */
    private static void migratePanelEnabled(Context c) {
        SharedPreferences s = sp(c);
        if (!s.contains(ENABLED_OUTER) && !s.contains(ENABLED_INNER)) {
            if (s.contains("enabled")) {
                // 旧版单开关升级：保持旧值，不在升级时改变用户状态。
                boolean old = s.getBoolean("enabled", true);
                s.edit().putBoolean(ENABLED_OUTER, old)
                        .putBoolean(ENABLED_INNER, old).commit();
            } else {
                // 全新安装的默认：外屏关、内屏开（与 3.2.2 定稿配置一致）。
                s.edit().putBoolean(ENABLED_OUTER, false)
                        .putBoolean(ENABLED_INNER, true).commit();
            }
        }
    }
    private static String enabledKey(Context c) {
        return ScreenProfile.key(c).startsWith("inner") ? ENABLED_INNER : ENABLED_OUTER;
    }
    public static boolean enabled(Context c) {
        migratePanelEnabled(c);
        return sp(c).getBoolean(enabledKey(c), false);
    }
    public static void setEnabled(Context c, boolean v) {
        migratePanelEnabled(c);
        put(c, enabledKey(c), v);
    }

    /** 光标相对手指倍率，1.0 + progress/100*3。 */
    public static float speed(Context c) { return 1f + speedProgress(c) / 100f * 3f; }
    public static int speedProgress(Context c) { return sp(c).getInt("speed", 34); }
    public static void setSpeedProgress(Context c, int v) { put(c, "speed", v); }

    /** 触控板直径 dp。 */
    /** 运行日志开关；默认关闭，关闭时不写文件并跳过高频日志字符串构造。 */
    public static boolean logsEnabled(Context c) {
        return sp(c).getBoolean("logs_enabled", false);
    }
    public static void setLogsEnabled(Context c, boolean v) { put(c, "logs_enabled", v); }

    /** 悬浮板/摇杆整体尺寸：60–500dp；中心小摇杆的可见内圈约为窗口的 38%。 */
    public static int sizeDp(Context c) {
        return Math.max(60, Math.min(500, sp(c).getInt("size", 166)));
    }
    public static void setSizeDp(Context c, int v) {
        put(c, "size", Math.max(60, Math.min(500, v)));
    }

    /** 不透明度 20~95。 */
    public static int alphaPercent(Context c) {
        return Math.max(10, Math.min(100, sp(c).getInt("alpha", 17)));
    }
    public static void setAlphaPercent(Context c, int v) { put(c, "alpha", v); }

    /**
     * 质感 / 外观风格。MIUIX 四档：
     * 0 玻璃（默认） 1 拟物凹陷 2 哑光深灰 3 极简线性
     */
    /** 0 = 立体中心小摇杆，1 = 透明按钮，2 = 立体双环。 */
    public static int style(Context c) {
        return Math.max(0, Math.min(2, sp(c).getInt("style", 0)));
    }
    public static void setStyle(Context c, int v) { put(c, "style", v); }

    public static int edgeRevealPercent(Context c) { return sp(c).getInt("edge_reveal", 30); }
    public static void setEdgeRevealPercent(Context c, int v) { put(c, "edge_reveal", v); }

    public static int padX(Context c) { return sp(c).getInt("pad_x", Integer.MIN_VALUE); }
    public static int padY(Context c) { return sp(c).getInt("pad_y", Integer.MIN_VALUE); }
    public static void setPadPos(Context c, int x, int y) {
        sp(c).edit().putInt("pad_x", x).putInt("pad_y", y).apply();
    }

    // ------------------------------------------------- 多屏位置记忆 / 临时位置
    /** 本次唤出后用户手动拖到的位置；完全隐藏或切换屏幕状态后失效。 */
    public static boolean hasTempPosition(Context c) {
        return sp(c).getBoolean("temp_pos", false);
    }
    public static void setTempPosition(Context c, int x, int y) {
        sp(c).edit().putInt("pad_x", x).putInt("pad_y", y)
                .putBoolean("temp_pos", true).commit();
    }
    public static void clearTempPosition(Context c) {
        sp(c).edit().remove("temp_pos").remove("pad_x").remove("pad_y").commit();
    }
    /** 程序按档案/默认位置放置，不当作“用户临时拖动”。 */
    public static void setRuntimePlacement(Context c, int x, int y) {
        sp(c).edit().putInt("pad_x", x).putInt("pad_y", y)
                .putBoolean("temp_pos", false).commit();
    }

    private static String pk(String profile, String suffix) {
        return "pos_" + profile + "_" + suffix;
    }
    public static boolean hasProfilePosition(Context c, String profile) {
        return !Float.isNaN(sp(c).getFloat(pk(profile, "xf"), Float.NaN))
                || DEFAULT_PROFILE_POS.containsKey(profile);
    }
    public static float profileXf(Context c, String profile) {
        float v = sp(c).getFloat(pk(profile, "xf"), Float.NaN);
        if (!Float.isNaN(v)) return v;
        float[] d = DEFAULT_PROFILE_POS.get(profile);
        return d == null ? Float.NaN : d[0];
    }
    public static float profileYf(Context c, String profile) {
        float v = sp(c).getFloat(pk(profile, "yf"), Float.NaN);
        if (!Float.isNaN(v)) return v;
        float[] d = DEFAULT_PROFILE_POS.get(profile);
        return d == null ? Float.NaN : d[1];
    }
    public static void setProfilePosition(Context c, String profile, float xf, float yf) {
        sp(c).edit().putFloat(pk(profile, "xf"), clamp01(xf))
                .putFloat(pk(profile, "yf"), clamp01(yf)).commit();
    }
    public static void clearProfilePosition(Context c, String profile) {
        sp(c).edit().remove(pk(profile, "xf")).remove(pk(profile, "yf"))
                .remove(pk(profile, "px")).remove(pk(profile, "py")).commit();
    }
    // 录制页会同时写入绝对屏幕中心（像素）。服务优先使用像素值，避免再做任何
    // 归一化换算或缩放；旧的 xf/yf 仅作为历史数据兼容读取。
    public static boolean hasProfilePixel(Context c, String profile) {
        return sp(c).contains(pk(profile, "px")) && sp(c).contains(pk(profile, "py"));
    }
    public static int profilePixelX(Context c, String profile) {
        return sp(c).getInt(pk(profile, "px"), 0);
    }
    public static int profilePixelY(Context c, String profile) {
        return sp(c).getInt(pk(profile, "py"), 0);
    }
    public static void setProfilePixel(Context c, String profile, int x, int y) {
        sp(c).edit().putInt(pk(profile, "px"), x).putInt(pk(profile, "py"), y).commit();
    }
    private static float clamp01(float v) {
        return Math.max(0.05f, Math.min(0.95f, v));
    }

    /**
     * 3.2.2 定稿的八个位置档案（归一化中心坐标）。
     * 新安装没有录制值时使用这些默认值；首次放置或打开录制页会按当前屏幕换算成像素。
     * 顺序与 ScreenProfile 的四状态 × 左右两侧一致。
     */
    private static final Map<String, float[]> DEFAULT_PROFILE_POS = new LinkedHashMap<>();
    static {
        DEFAULT_PROFILE_POS.put("outer_portrait_left", new float[]{0.22945206f, 0.62792057f});
        DEFAULT_PROFILE_POS.put("outer_portrait_right", new float[]{0.7628425f, 0.62091124f});
        DEFAULT_PROFILE_POS.put("outer_landscape_left", new float[]{0.14626168f, 0.5145206f});
        DEFAULT_PROFILE_POS.put("outer_landscape_right", new float[]{0.8449766f, 0.5504795f});
        DEFAULT_PROFILE_POS.put("inner_portrait_left", new float[]{0.2111244f, 0.6912013f});
        DEFAULT_PROFILE_POS.put("inner_portrait_right", new float[]{0.81758374f, 0.6878172f});
        DEFAULT_PROFILE_POS.put("inner_landscape_left", new float[]{0.14340098f, 0.60466504f});
        DEFAULT_PROFILE_POS.put("inner_landscape_right", new float[]{0.8625212f, 0.61064595f});
    }

    /** 收起侧边图标在本屏幕状态 + 左侧/右侧槽位下的纵向位置（像素）；-1=未记忆。 */
    public static int collapsedY(Context c, String slot) {
        return sp(c).getInt("collapsed_y_" + slot, -1);
    }
    public static void setCollapsedY(Context c, String slot, int y) {
        put(c, "collapsed_y_" + slot, y);
    }
    /** 上次 attach 时的屏幕状态；用来判断“内外屏/横竖屏切换”并清掉临时位置。 */
    public static String lastProfile(Context c) {
        return sp(c).getString("last_profile", "");
    }
    public static void setLastProfile(Context c, String profile) {
        put(c, "last_profile", profile == null ? "" : profile);
    }

    /** HyperEdge 手势来源侧；决定“同侧再触发=关闭”，与录像位置本身是哪一侧解耦。 */
    public static String lastControlSide(Context c) {
        return sp(c).getString("last_control_side", "");
    }
    public static void setLastControlSide(Context c, String side) {
        put(c, "last_control_side", side == null ? "" : side);
    }

    /** 完全隐藏时清掉临时位置；靠边/闲置收起不会调用这里。触发侧记忆保留，供磁贴继续使用。 */
    public static void clearTemporaryState(Context c) {
        sp(c).edit().remove("temp_pos").remove("pad_x").remove("pad_y").commit();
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
    public static int collapseSeconds(Context c) { return sp(c).getInt("collapse_sec", 10); }
    public static void setCollapseSeconds(Context c, int v) { put(c, "collapse_sec", v); }

    /** 进入全屏/游戏全屏后延迟多久再隐藏（秒）；0=立即，默认 5 秒。 */
    public static int fullscreenHideDelaySec(Context c) {
        return Math.max(0, Math.min(30, sp(c).getInt("fullscreen_hide_delay", 5)));
    }
    public static void setFullscreenHideDelaySec(Context c, int v) {
        put(c, "fullscreen_hide_delay", Math.max(0, Math.min(30, v)));
    }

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
    public static int cursorSpeedPct(Context c) { return sp(c).getInt("cursor_speed", 250); }
    public static void setCursorSpeedPct(Context c, int v) { put(c, "cursor_speed", v); }

    /** 光标样式：0 经典实心，1 冰透玻璃，2 墨色鼠标箭头。 */
    public static int cursorStyle(Context c) {
        return Math.max(0, Math.min(CursorView.STYLE_COUNT - 1,
                sp(c).getInt("cursor_style", CursorView.STYLE_CLASSIC)));
    }
    public static void setCursorStyle(Context c, int v) { put(c, "cursor_style", v); }

    /** 旧版没有独立光标尺寸时按触控板 15% 显示；首次迁移沿用当时的显示大小。 */
    private static int legacyCursorSizeDp(Context c) {
        return Math.max(10, Math.min(96, Math.round(sizeDp(c) * 0.15f)));
    }

    /** 光标尺寸单独设置（dp），一旦迁移保存就不再跟随悬浮板尺寸缩放。 */
    public static int cursorSizeDp(Context c) {
        return Math.max(10, Math.min(96,
                sp(c).getInt("cursor_size", legacyCursorSizeDp(c))));
    }
    public static void setCursorSizeDp(Context c, int v) {
        put(c, "cursor_size", Math.max(10, Math.min(96, v)));
    }
    /** 在创建光标窗口时把旧版推导值落成独立偏好；之后改板尺寸不会影响光标。 */
    public static void ensureCursorSize(Context c) {
        SharedPreferences s = sp(c);
        if (s.contains("cursor_size")) return;
        s.edit().putInt("cursor_size", legacyCursorSizeDp(c)).commit();
    }

    /** 光标整体透明度 20~100%。 */
    public static int cursorOpacityPercent(Context c) {
        return Math.max(20, Math.min(100, sp(c).getInt("cursor_alpha", 66)));
    }
    public static void setCursorOpacityPercent(Context c, int v) { put(c, "cursor_alpha", v); }

    /** 外圈环透明度（百分比），与内圈摇杆帽分开调。 */
    public static int ringAlphaPercent(Context c) {
        return Math.max(10, Math.min(100, sp(c).getInt("ring_alpha", 50)));
    }
    public static void setRingAlphaPercent(Context c, int v) { put(c, "ring_alpha", v); }

    /** 长按外圈多久解锁「拖动整块板」ms。 */
    public static int padDragUnlockMs(Context c) { return sp(c).getInt("drag_unlock", 1960); }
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
    public static int longPressMs(Context c) { return sp(c).getInt("long_ms", 420); }
    public static void setLongPressMs(Context c, int v) { put(c, "long_ms", v); }

    /** 按住拖动使用 root 直连注入（上游同款）。关掉后走无障碍按住手势。 */
    public static boolean pressDrag(Context c) {
        return sp(c).getBoolean("press_drag", true);
    }
    public static void setPressDrag(Context c, boolean v) { put(c, "press_drag", v); }

    /** 点击后短时间内再次按住，直接以按下状态开始，可接着拖选。 */
    public static boolean tapDrag(Context c) {
        return sp(c).getBoolean("tap_drag", true);
    }
    public static void setTapDrag(Context c, boolean v) { put(c, "tap_drag", v); }

    /** 按住拖到屏幕边缘并保持时，继续沿该方向拖动（不限制在屏幕边缘）。 */
    public static boolean edgeScrollEnabled(Context c) {
        return sp(c).getBoolean("edge_scroll_on", false);
    }
    public static void setEdgeScrollEnabled(Context c, boolean v) {
        put(c, "edge_scroll_on", v);
    }

    /** 直连注入移动帧率。 */
    public static int injectHz(Context c) {
        return Math.max(30, Math.min(240, sp(c).getInt("inject_hz", 120)));
    }
    public static void setInjectHz(Context c, int v) {
        put(c, "inject_hz", Math.max(30, Math.min(240, v)));
    }

    /**
     * 按住拖动的位移效率（相对正常移光标）。100 = 与正常移动同速；
     * 服务端同时乘上正常光标的灵敏度，保证长按拖动不会只有普通移动一半速度。
     */
    public static int holdDragSpeedPct(Context c) {
        return Math.max(40, Math.min(300, sp(c).getInt("hold_drag_pct", 140)));
    }
    public static void setHoldDragSpeedPct(Context c, int v) {
        put(c, "hold_drag_pct", Math.max(40, Math.min(300, v)));
    }

    /** 按住后多久开始在光标处按下并进入拖动；无 Root 回退时实际至少 420ms。 */
    public static int holdDragDelayMs(Context c) {
        return Math.max(100, Math.min(800, sp(c).getInt("hold_drag_delay", 220)));
    }
    public static void setHoldDragDelayMs(Context c, int v) {
        put(c, "hold_drag_delay", Math.max(100, Math.min(800, v)));
    }

    /** 瞬间滑动最小位移 dp（上下/斜向主轴）。 */
    public static int flickDistDp(Context c) {
        return Math.max(14, Math.min(80, sp(c).getInt("flick_dp", 22)));
    }
    public static void setFlickDistDp(Context c, int v) {
        put(c, "flick_dp", Math.max(14, Math.min(80, v)));
    }

    /** 左右快速滑动单独用更短的最小距离；上下仍沿用 flickDistDp。 */
    public static int flickDistHorizontalDp(Context c) {
        return Math.max(10, Math.min(80, sp(c).getInt("flick_dp_h", 15)));
    }
    public static void setFlickDistHorizontalDp(Context c, int v) {
        put(c, "flick_dp_h", Math.max(10, Math.min(80, v)));
    }

    /** 快速扫动的过程峰值速度门槛 dp/s。 */
    public static int flickVelDp(Context c) {
        return Math.max(400, Math.min(2000, sp(c).getInt("flick_vel", 732)));
    }
    public static void setFlickVelDp(Context c, int v) {
        put(c, "flick_vel", Math.max(400, Math.min(2000, v)));
    }

    /**
     * 快速滑动的新默认触发速度：没有改过旧「扫动峰值速度」时用 650；
     * 改过的旧配置继续沿用旧值，避免升级后突然改变手感。
     */
    private static int quickSwipeLegacyVelocityDp(Context c) {
        return sp(c).contains("flick_vel") ? flickVelDp(c) : 650;
    }

    /** 左右触发速度；未单独设置时沿用旧配置或新默认 650。 */
    public static int flickVelHorizontalDp(Context c) {
        return Math.max(400, Math.min(2000,
                sp(c).getInt("flick_vel_h", quickSwipeLegacyVelocityDp(c))));
    }
    public static void setFlickVelHorizontalDp(Context c, int v) {
        put(c, "flick_vel_h", Math.max(400, Math.min(2000, v)));
    }

    /** 上下触发速度；未单独设置时沿用旧配置或新默认 650。 */
    public static int flickVelVerticalDp(Context c) {
        return Math.max(400, Math.min(2000,
                sp(c).getInt("flick_vel_v", quickSwipeLegacyVelocityDp(c))));
    }
    public static void setFlickVelVerticalDp(Context c, int v) {
        put(c, "flick_vel_v", Math.max(400, Math.min(2000, v)));
    }

    /** 整体滑动灵敏度（%）：同时作用于快速滑动距离/力度和按住拖动的移动距离。 */
    public static int swipeSensitivityPct(Context c) {
        return Math.max(20, Math.min(300, sp(c).getInt("swipe_sensitivity", 100)));
    }
    public static void setSwipeSensitivityPct(Context c, int v) {
        put(c, "swipe_sensitivity", Math.max(20, Math.min(300, v)));
    }

    /**
     * 多分屏边缘移动速度（%）。100 为改动前的基准，默认 70（稍慢）；
     * 3 个活跃 stage 影响三指平移的持续时间和间隔，更多 stage 影响离屏单步间隔。
     */
    public static int multiSplitExploreSpeedPct(Context c) {
        return Math.max(30, Math.min(150,
                sp(c).getInt("multi_split_explore_speed", 70)));
    }
    public static void setMultiSplitExploreSpeedPct(Context c, int v) {
        put(c, "multi_split_explore_speed", Math.max(30, Math.min(150, v)));
    }

    // ------------------------------------------------------------ 快速滑动
    /** 快速滑动总开关。关掉后快速手势按普通移光标处理。 */
    public static boolean quickSwipeEnabled(Context c) {
        return sp(c).getBoolean("quick_swipe_on", true);
    }
    public static void setQuickSwipeEnabled(Context c, boolean v) { put(c, "quick_swipe_on", v); }

    /** 快速滑动注入的滑动距离，单位 dp。 */
    public static int quickSwipeDistanceDp(Context c) {
        return sp(c).getInt("quick_swipe_distance", 292);
    }
    public static void setQuickSwipeDistanceDp(Context c, int v) {
        put(c, "quick_swipe_distance", Math.max(40, Math.min(520, v)));
    }

    /** 左右快速滑动注入距离；未单独设置时沿用旧的基础滑动距离。 */
    public static int quickSwipeDistanceHorizontalDp(Context c) {
        return Math.max(40, Math.min(520,
                sp(c).getInt("quick_swipe_distance_h", quickSwipeDistanceDp(c))));
    }
    public static void setQuickSwipeDistanceHorizontalDp(Context c, int v) {
        put(c, "quick_swipe_distance_h", Math.max(40, Math.min(520, v)));
    }

    /** 上下快速滑动注入距离；未单独设置时沿用旧的基础滑动距离。 */
    public static int quickSwipeDistanceVerticalDp(Context c) {
        return Math.max(40, Math.min(520,
                sp(c).getInt("quick_swipe_distance_v", quickSwipeDistanceDp(c))));
    }
    public static void setQuickSwipeDistanceVerticalDp(Context c, int v) {
        put(c, "quick_swipe_distance_v", Math.max(40, Math.min(520, v)));
    }

    /**
     * 旧版「基础触发力度」1~10 级换算成百分比，作为新速度设置的默认值；
     * 只有用户从未改过力度时才落到默认 100%，改过的旧配置仍保持原注入时长。
     */
    private static int legacyQuickSwipeSpeedPct(Context c) {
        int strength = quickSwipeStrength(c);
        long oldBaseDuration = 440L - (strength - 1) * 38L;
        return Math.max(40, Math.min(400,
                Math.round(36400f / Math.max(1L, oldBaseDuration))));
    }

    /** 左右快速滑动注入速度（%）。速度越高，注入持续时间越短。 */
    public static int quickSwipeSpeedHorizontalPct(Context c) {
        return Math.max(40, Math.min(400,
                sp(c).getInt("quick_swipe_speed_h", legacyQuickSwipeSpeedPct(c))));
    }
    public static void setQuickSwipeSpeedHorizontalPct(Context c, int v) {
        put(c, "quick_swipe_speed_h", Math.max(40, Math.min(400, v)));
    }

    /** 上下快速滑动注入速度（%）。速度越高，注入持续时间越短。 */
    public static int quickSwipeSpeedVerticalPct(Context c) {
        return Math.max(40, Math.min(400,
                sp(c).getInt("quick_swipe_speed_v", legacyQuickSwipeSpeedPct(c))));
    }
    public static void setQuickSwipeSpeedVerticalPct(Context c, int v) {
        put(c, "quick_swipe_speed_v", Math.max(40, Math.min(400, v)));
    }

    /**
     * 触发力度 1~10。数值越大，注入手势持续时间越短（等效滑动速度越大）。
     * 不参与位移计算，方便用户把“滑多远”和“甩多快”分开调。
     */
    public static int quickSwipeStrength(Context c) {
        return Math.max(1, Math.min(10, sp(c).getInt("quick_swipe_strength", 3)));
    }
    public static void setQuickSwipeStrength(Context c, int v) {
        put(c, "quick_swipe_strength", Math.max(1, Math.min(10, v)));
    }

    /**
     * 短接触发滑动的最大触控时长（ms）。从落指到抬手不超过该时长，
     * 且已经产生指向性移动时，直接按快速滑动处理，不再要求常规距离/速度门槛。
     */
    public static int shortTouchSwipeMs(Context c) {
        return Math.max(60, Math.min(500, sp(c).getInt("short_touch_swipe_ms", 200)));
    }
    public static void setShortTouchSwipeMs(Context c, int v) {
        put(c, "short_touch_swipe_ms", Math.max(60, Math.min(500, v)));
    }

    /** 光标移动后手指几乎静止，等待多久自动在光标处单击。 */
    public static boolean clickHoldEnabled(Context c) {
        return sp(c).getBoolean("click_hold_enabled", true);
    }
    public static void setClickHoldEnabled(Context c, boolean v) {
        put(c, "click_hold_enabled", v);
    }
    public static int clickHoldDelayMs(Context c) {
        return Math.max(500, Math.min(3000, sp(c).getInt("click_hold_delay_ms", 1000)));
    }
    public static void setClickHoldDelayMs(Context c, int v) {
        put(c, "click_hold_delay_ms", Math.max(500, Math.min(3000, v)));
    }

    /**
     * 快速滑动结束后光标停在哪里：
     * false = 回到触发起始点（旧版行为），true = 停在动作终点。
     */
    public static boolean quickSwipeCursorAtEnd(Context c) {
        return sp(c).getBoolean("quick_swipe_at_end", false);
    }
    public static void setQuickSwipeCursorAtEnd(Context c, boolean v) {
        put(c, "quick_swipe_at_end", v);
    }

    // --------------------------------------------------------- 黑名单 / 白名单
    /**
     * 旧版「应用名单」只有一个名单 + 黑白模式开关：白名单模式（只有名单内显示）
     * 现在统一迁移为「白名单（隐藏场景下仍显示）」，其余应用改走正常场景判定。
     */
    private static void migrateLegacyAppList(Context c) {
        SharedPreferences s = sp(c);
        if (!s.getBoolean("app_list_whitelist", false)) return;
        Set<String> legacyWhite = parseSet(s.getString("hidden_apps", ""));
        Set<String> white = parseSet(s.getString("force_show_apps", ""));
        white.addAll(legacyWhite);
        s.edit().putString("force_show_apps", join(white))
                .remove("hidden_apps")
                .putBoolean("app_list_whitelist", false)
                .commit();
        hiddenCache = null;
        forceShowCache = null;
    }

    /** 兼容旧调用：迁移后不再有单独的名单模式开关。 */
    public static boolean appListWhitelist(Context c) {
        migrateLegacyAppList(c);
        return false;
    }

    // -------------------------------------------------- 侧边手势控制的待处理请求
    /**
     * HyperEdge 在无障碍服务还没连接时发来控制请求，先把“下次显示到哪”记下来，
     * 等服务连接/窗口重建时应用，避免开关状态改了但触控板出现在旧位置。
     */
    public static boolean hasPendingShow(Context c) { return sp(c).getBoolean("pending_show", false); }
    public static String pendingSide(Context c) { return sp(c).getString("pending_side", ""); }
    public static float pendingX(Context c) { return sp(c).getFloat("pending_x", Float.NaN); }
    public static float pendingY(Context c) { return sp(c).getFloat("pending_y", Float.NaN); }
    public static float pendingYFraction(Context c) { return sp(c).getFloat("pending_yf", Float.NaN); }
    public static void setPendingShow(Context c, String side, float x, float y, float yf) {
        sp(c).edit().putBoolean("pending_show", true)
                .putString("pending_side", side == null ? "" : side)
                .putFloat("pending_x", x).putFloat("pending_y", y).putFloat("pending_yf", yf)
                .commit();
    }
    public static void clearPendingShow(Context c) {
        sp(c).edit().remove("pending_show").remove("pending_side")
                .remove("pending_x").remove("pending_y").remove("pending_yf").commit();
    }

    // ------------------------------------------------------- 界面分类自动隐藏
    /**
     * 位掩码，哪些场景自动隐藏触控板：
     * bit0 锁屏  bit1 输入法  bit2 通知栏/控制中心  bit3 全屏  bit4 旧游戏全屏（迁移用）  bit5 旧应用名单
     * 位3/位4 按 OR 合并成一个全屏开关；黑名单/白名单始终生效，不受 bit5 控制。
     * 默认 57：锁屏、全屏、旧游戏位、旧应用名单位开启；输入法与通知栏不隐藏。
     */
    public static int hideScenes(Context c) { return sp(c).getInt("hide_scenes", 57); }
    public static void setHideScenes(Context c, int mask) { put(c, "hide_scenes", mask); }
    public static boolean hideScene(Context c, int bit) { return (hideScenes(c) & (1 << bit)) != 0; }

    /** 全屏（视频、游戏等任何全屏界面）统一判定；旧版两个开关按 OR 合并。 */
    public static boolean hideInFullscreen(Context c) {
        return hideScene(c, 3) || hideScene(c, 4);
    }
    /** 兼容旧调用：游戏全屏已并入统一全屏判定。 */
    public static boolean hideInGame(Context c) { return hideInFullscreen(c); }

    /** 自动隐藏应用名单（与热区黑名单相互独立）。 */
    /** 黑名单：名单内应用任何情况下都直接隐藏，无视其它隐藏/显示判定。 */
    public static Set<String> hiddenApps(Context c) {
        migrateLegacyAppList(c);
        if (hiddenCache != null) return hiddenCache;
        hiddenCache = parseSet(sp(c).getString("hidden_apps", ""));
        return hiddenCache;
    }
    public static void setHiddenApps(Context c, Set<String> apps) {
        put(c, "hidden_apps", join(apps));
        hiddenCache = null;
    }

    /**
     * 白名单：这些应用即使处于全屏（含视频/游戏）、输入法、通知栏等隐藏条件，
     * 也继续显示悬浮球。黑名单优先于白名单；屏幕关闭/锁屏仍然隐藏。
     */
    public static Set<String> forceShowApps(Context c) {
        migrateLegacyAppList(c);
        if (forceShowCache != null) return forceShowCache;
        forceShowCache = parseSet(sp(c).getString("force_show_apps", ""));
        return forceShowCache;
    }
    public static void setForceShowApps(Context c, Set<String> apps) {
        put(c, "force_show_apps", join(apps));
        forceShowCache = null;
    }

    // ----------------------------------------------------------- Root 增强层
    /** Root 增强总开关（无 Root 时显示不可用）。 */
    public static boolean rootEnabled(Context c) { return sp(c).getBoolean("root_on", true); }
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
