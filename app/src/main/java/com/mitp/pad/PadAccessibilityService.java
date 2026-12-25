package com.mitp.pad;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.FrameLayout;
import android.view.animation.DecelerateInterpolator;

import java.util.Collections;
import java.util.List;

/**
 * 无障碍基础层（免 Root 完整可用）。
 *
 * 相对上游 v1.7.2 的重点改造：
 *  - 唤出：屏幕左右边缘热区，按住 + 朝内滑才唤出（防误触），唤出后进入「手势唤醒」
 *    状态，此状态下跳过场景自动隐藏；
 *  - 隐藏：闲置时间可调；板边缘碰屏幕边缘 / 从边缘甩向屏幕边缘都直接隐藏；
 *  - 瞬间滑动：flick 注入翻页后，按设置把光标复位到滑动前的位置；
 *  - 场景：锁屏 / 输入法 / 通知栏 / 全屏视频 / 游戏 / 指定应用 分位独立开关。
 *
 * 前台/全屏判定完全靠无障碍窗口列表 + 900ms 轮询兜底。
 * Root 增强不在此类，而在 RootBridge（自动开无障碍 + 保活）。
 */
public class PadAccessibilityService extends AccessibilityService {

    static volatile PadAccessibilityService instance;

    private static final long CURSOR_IDLE_HIDE_MS = 4000;
    private static final long OBSTRUCTION_DELAY_MS = 100;
    private static final long POLL_MS = 900;
    /** 手势唤醒后，暂不自动隐藏的时长。 */

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** 无障碍保活定时器单独一个 Handler，避免 detach() 清掉主手势 Handler 时把保活也清掉。 */
    private final Handler lifeHandler = new Handler(Looper.getMainLooper());
    private boolean keepAliveWatchStarted;

    private WindowManager wm;
    private WindowManager.LayoutParams cursorLp, padLp;
    private FrameLayout cursorRoot;
    private CursorView cursorDot;
    private PadView pad;
    private boolean attached;
    private int lastW, lastH;

    private boolean systemObstructed;
    /** attach 时如果已经处于全屏隐藏场景，不再给“进入全屏”的延迟宽限，直接隐藏。 */
    private boolean skipFullscreenGraceOnce;
    /** 进入全屏/游戏全屏的时刻；0 表示当前不在等待隐藏。 */
    private long fullscreenHideSince;
    private final Runnable fullscreenHideCheck = this::updateObstruction;
    private boolean shadeOpen;
    private boolean screenOff;
    private String foregroundPkg = "";
    /** 板是否被用户主动隐藏（隐藏后板/光标窗口移除，仅留热区）。 */
    private boolean boardHidden;
    /** 收起成贴边小点（上游 v1.7.2 起的行为）。 */
    private boolean collapsed;
    /** 系统底部导航栏 / 手势条高度（px）。触控板与安全操作要避开它们。 */
    private int navInsetBottom;
    private EvdevTouch evdev;
    private boolean wakeHoldArmed;
    private boolean wakeFollowing;
    private long wakeDownAt;
    private float wakeDownX, wakeDownY;
    private int padRestoreX = Integer.MIN_VALUE, padRestoreY = Integer.MIN_VALUE;
    /** 收起态触控代理：只覆盖图标附近的紧凑区域，视觉板本身保持不可触摸。 */
    private View collapsedTouchProxy;
    private WindowManager.LayoutParams collapsedTouchLp;
    /** 键盘与透明触控板窗口重叠时的紧凑触摸代理；视觉窗口保持不可触摸。 */
    private View padKeyProxy;
    private WindowManager.LayoutParams padKeyLp;
    /** 收起/展开几何动画；用序号丢弃被取消动画的迟到回调。 */
    private ValueAnimator padAnim;
    private int padAnimSeq;
    private static final long PAD_ANIM_MS = 220L;
    /** 收起态图标被上下拖动后的独立纵坐标；按屏幕状态记忆，不影响展开位置。 */
    private final java.util.HashMap<String, Integer> collapsedAnchorY =
            new java.util.HashMap<>();
    private int collapsedDragBaseY;

    private float cursorX, cursorY;
    /** 正常推光标时过滤后的手指速度（dp/s），用于慢速精细移动增益。 */
    private float cursorSpeedFilteredDp;
    /** 按住拖动开始后过滤后的手指速度（dp/s），用于速度→距离增益。 */
    private float pressSpeedFilteredDp;
    /** 本次板手势落指时的光标位置——瞬间滑动复位要用「手势前原位」，不是滑动后的位置。 */
    private float gestureStartCursorX, gestureStartCursorY;
    /** 本次按住开始时指针位置；按住拖动结束后回到这里（用户要求指针不留在拖拽终点）。 */
    private float pressStartCursorX, pressStartCursorY;
    private boolean pressCursorSaved;
    /** 直连按住拖动的注入坐标；可越过屏幕边缘继续延伸。 */
    private float pressInjectX, pressInjectY;
    private boolean edgeScrollActive;
    private float edgeScrollDirX, edgeScrollDirY;
    private long edgeScrollReadyAt, edgeScrollLastFrameNs;
    private float edgeScrollSpeedPxPerSec;
    /** ≥3 分屏普通光标顶边探索：通过 WMSHELL 单步移动离屏 stage。 */
    private boolean layoutExploreActive;
    /** 只有 3 个活跃 stage 时没有可移动的离屏 stage，改用系统三指横滑平移布局。 */
    private boolean layoutExploreThreeFinger;
    private boolean layoutExploreStepRunning;
    private boolean layoutExploreGestureRunning;
    private boolean layoutExploreBlocked;
    private float layoutExploreMoveDir;
    private float layoutExploreSwipeDir;
    private int layoutExploreSeq;
    private int layoutExploreStepCount;
    private int layoutExploreSwipeCount;
    private int cursorEdgePushDir;
    private long cursorEdgePushSince;
    private boolean cursorEdgeCheckRequested;
    /** 板手势落指后是否让根助手输出该屏原始触摸；按住拖动被系统取走时继续跟随。 */
    private boolean rawTrackingWanted;
    private boolean rawInjected;
    private boolean rawHaveSample;
    private int rawSessionId;
    private int rawLastX, rawLastY;
    private long rawLastSampleUs;
    private static final float RAW_TOUCH_UNITS_PER_PX = 100f;
    private volatile boolean multiSplitCheckDone = true;
    private volatile int multiSplitStageCount;
    private volatile int multiSplitCheckSeq;
    private static final long EDGE_SCROLL_START_DELAY_MS = 150L;
    private static final float EDGE_SCROLL_SPEED_DP = 420f;
    private static final long LAYOUT_EXPLORE_STEP_MS = 560L;
    private static final int LAYOUT_EXPLORE_MAX_STEPS = 8;
    private static final long LAYOUT_EXPLORE_SWIPE_MS = 320L;
    private static final long LAYOUT_EXPLORE_GAP_MS = 260L;
    private static final int LAYOUT_EXPLORE_MAX_SWIPES = 8;
    private static final long CURSOR_EDGE_PUSH_DELAY_MS = 150L;
    private int cursorSizePx;
    private int moveCount;
    /** 上次真正派发了点击的时间，用于衔接“点击后立即按住拖动”。 */
    private long lastTapAt;
    /** root 直连注入的按下是否还在保持。 */
    private boolean injecting;
    private long lastInjectMove;
    /** 无障碍回退的按住 stroke。 */
    private boolean pressing;
    private GestureDescription.StrokeDescription pressStroke;

    // ------------------------------------------------------------- lifecycles
    @Override public void onCreate() {
        super.onCreate();
        // 系统可能在 onServiceConnected 之前派发配置变化（折叠/旋转），
        // 这里必须先拿到 WindowManager，否则 measureW() 会空指针并让整个服务崩溃。
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        refreshInsets();
        lastW = measureW(); lastH = measureH();
        Logs.w(this, "svc", "connected " + Build.MODEL + " / Android " + Build.VERSION.RELEASE
                + " / " + lastW + "x" + lastH);
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        try { displayManager.registerDisplayListener(displayListener, handler); } catch (Exception ignored) { }
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        try { registerReceiver(receiver, f); } catch (Exception ignored) { }
        if (PadPrefs.pressDrag(this)) InjectorClient.ensure(this);
        InjectorClient.setRawListener((session, down, x, y, timeUs) ->
                handler.post(() -> onRawTouch(session, down, x, y, timeUs)));
        attach();
        startKeepAliveWatchdog();
    }

    private DisplayManager displayManager;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { }
        @Override public void onDisplayRemoved(int id) { }
        @Override public void onDisplayChanged(int id) { rebuildIfResized(); }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (i == null) return;
            String a = i.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(a)) {
                shadeOpen = false; screenOff = true;
                scheduleObstructionCheck(); schedulePoll();
            } else {
                screenOff = false;
                scheduleObstructionCheck(); schedulePoll();
            }
        }
    };

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        // 手势进行中：事件一律不处理，避免主线程被判定逻辑打断导致掉帧
        if (gestureActive) return;

        CharSequence cn = event.getClassName();
        String cls = cn == null ? "" : cn.toString();
        CharSequence pkg = event.getPackageName();
        String p = pkg == null ? "" : pkg.toString();
        if ("com.android.systemui".equals(p)
                && (cls.contains("Shade") || cls.contains("ControlCenter") || cls.contains("QuickSettings"))) {
            shadeOpen = event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
            scheduleObstructionCheck();
            return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // 列表滚动时窗口事件极密，250ms 内只认一次，否则主线程被判定占满
            long now = System.currentTimeMillis();
            if (now - lastObstructionAt < 250) return;
            lastObstructionAt = now;
            scheduleObstructionCheck(); return;
        }
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (shadeOpen && !"com.android.systemui".equals(p)) shadeOpen = false;
            if (!p.isEmpty() && !p.equals(getPackageName())) foregroundPkg = p;
            scheduleObstructionCheck();
        }
    }

    @Override public void onInterrupt() { }

    @Override public boolean onUnbind(Intent intent) {
        stopKeepAliveWatchdog();
        detach();
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) { }
        }
        try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        stopKeepAliveWatchdog();
        detach();
        InjectorClient.close();
        instance = null;
        super.onDestroy();
    }

    /**
     * 任务卡片被划掉时系统不应该拆掉无障碍服务；这里再补一次 oom/白名单保活。
     * 是否拆服务由系统决定，但我们绝不主动 detach。
     */
    @Override public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        Logs.w(this, "svc", "task removed, keep pad service alive");
        if (PadPrefs.rootEnabled(this) && PadPrefs.rootKeepAlive(this)) {
            final Context app = getApplicationContext();
            new Thread(() -> RootBridge.ensureAccessibilityAndKeepAlive(app),
                    "task-removed-keepalive").start();
        }
    }

    private final Runnable keepAliveTick = new Runnable() {
        @Override public void run() {
            if (!keepAliveWatchStarted) return;
            if (PadPrefs.rootEnabled(PadAccessibilityService.this)
                    && (PadPrefs.rootKeepAlive(PadAccessibilityService.this)
                    || PadPrefs.rootAutoA11y(PadAccessibilityService.this))) {
                final Context app = getApplicationContext();
                new Thread(() -> RootBridge.ensureAccessibilityAndKeepAlive(app),
                        "a11y-keepalive").start();
            }
            lifeHandler.postDelayed(this, 120_000L);
        }
    };

    private void startKeepAliveWatchdog() {
        if (keepAliveWatchStarted) return;
        keepAliveWatchStarted = true;
        lifeHandler.removeCallbacks(keepAliveTick);
        // 连接后先立刻跑一次（之前等 120 秒，刚连接就遇到低内存就保不上），之后每 120 秒一轮。
        lifeHandler.post(keepAliveTick);
    }

    private void stopKeepAliveWatchdog() {
        keepAliveWatchStarted = false;
        lifeHandler.removeCallbacks(keepAliveTick);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration nc) {
        super.onConfigurationChanged(nc);
        if (wm != null) rebuildIfResized();
    }

    // ------------------------------------------------------------------ 尺寸
    private int screenW() { return lastW; }
    private int screenH() { return lastH; }

    private int measureW() {
        if (wm == null) return getResources().getDisplayMetrics().widthPixels;
        if (Build.VERSION.SDK_INT >= 30) return wm.getCurrentWindowMetrics().getBounds().width();
        DisplayMetrics dm = new DisplayMetrics(); wm.getDefaultDisplay().getRealMetrics(dm);
        return dm.widthPixels;
    }
    private int measureH() {
        if (wm == null) return getResources().getDisplayMetrics().heightPixels;
        if (Build.VERSION.SDK_INT >= 30) return wm.getCurrentWindowMetrics().getBounds().height();
        DisplayMetrics dm = new DisplayMetrics(); wm.getDefaultDisplay().getRealMetrics(dm);
        return dm.heightPixels;
    }
    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
    private void rebuild() { Logs.w(this,"svc","rebuild"); detach(); attach(); }
    private void rebuildIfResized() {
        if (wm == null) return;
        refreshInsets();
        int w = measureW(), h = measureH();
        if (w == lastW && h == lastH) return;
        lastW = w; lastH = h;
        // 服务尚未连接完成时只记录新尺寸；等 onServiceConnected 统一挂载，
        // 避免配置变化早于连接时提前 attach 或反复重建窗口。
        if (attached) rebuild();
    }
    /**
     * 缓存导航栏高度。触控板窗口如果压到手势条上，系统会先吃掉边缘触摸，
     * 表现就是“板拖不动 / 长按变系统助手”。所有板的位置都按该 insets 避让。
     */
    private void refreshInsets() {
        int bottom = 0;
        if (wm == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsets wi = wm.getCurrentWindowMetrics().getWindowInsets();
                bottom = wi.getInsets(WindowInsets.Type.navigationBars()).bottom;
            } else {
                int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
                if (id > 0) bottom = getResources().getDimensionPixelSize(id);
            }
        } catch (Exception e) {
            bottom = 0;
        }
        navInsetBottom = Math.max(0, bottom);
    }
    private int padBottomLimit() {
        return navInsetBottom + (int) dp(8);
    }
    private void fitToFullScreen(WindowManager.LayoutParams lp) {
        if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0);
    }

    // --------------------------------------------------------------- 挂载窗口
    private void attach() {
        if (!PadPrefs.enabled(this)) return;
        if (recordingPaused) return;
        if (lastW <= 0 || lastH <= 0) { lastW = measureW(); lastH = measureH(); }
        String profile = ScreenProfile.key(this);
        String lastProfile = PadPrefs.lastProfile(this);
        boolean profileChanged = !profile.equals(lastProfile);
        if (profileChanged) {
            // 换到另一块屏/另一方向：临时拖动位置不跨状态复用，也不会带到新屏幕；
            // 直接跳到该状态、该侧录制的位置（未录制则用对应侧的默认舒适位）。
            PadPrefs.clearTempPosition(this);
            PadPrefs.setLastProfile(this, profile);
            collapsed = false;
        }
        // 侧边手势要求“显示”时，即使之前自动收起成小点，也直接展开到目标位置。
        if (PadPrefs.hasPendingShow(this)) collapsed = false;
        fullscreenHideSince = 0;
        boardHidden = false;
        addCursorWindow();
        addPadWindow();
        attached = true;
        startEvdev();
        Logs.w(this, "svc", "attached: pad=" + (pad != null) + " collapsed=" + collapsed);
        boolean hadPending = PadPrefs.hasPendingShow(this);
        applyPendingShow();
        if (!collapsed && !hadPending && !PadPrefs.hasTempPosition(this)) {
            placeOnProfile(profile, placementSide(), false);
        }
        // 立刻按当前窗口状态判定一次，避免 attach 后先闪一下悬浮板/收起半圆再被隐藏。
        skipFullscreenGraceOnce = true;
        updateObstruction();
        skipFullscreenGraceOnce = false;
        schedulePoll();
        scheduleIdleHide();
    }

    private void detach() {
        handler.removeCallbacksAndMessages(null);
        cancelPadAnim();
        removeCollapsedTouchProxy();
        removePadKeyProxy();
        if (pressing) endPress();
        releaseInject();
        restorePressCursor();
        removeWin(cursorRoot); cursorRoot = null; cursorDot = null;
        stopEvdev();
        removeWin(pad); pad = null;
        attached = false; padDragging = false;
        imeDocked = false;
        fullscreenHideSince = 0;
    }
    private void removeWin(View v) { if (v != null) { try { wm.removeView(v); } catch (Exception ignored) { } } }

    private void addCursorWindow() {
        PadPrefs.ensureCursorSize(this);
        cursorRoot = new FrameLayout(this);
        cursorRoot.setClipChildren(false);
        cursorDot = new CursorView(this);
        cursorDot.setCursorStyle(PadPrefs.cursorStyle(this));
        cursorDot.setCursorOpacity(PadPrefs.cursorOpacityPercent(this));
        int size = Math.max(1, (int) dp(PadPrefs.cursorSizeDp(this)));
        cursorSizePx = size;
        cursorRoot.addView(cursorDot, new FrameLayout.LayoutParams(size, size));
        cursorLp = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        cursorLp.gravity = Gravity.TOP | Gravity.START;
        fitToFullScreen(cursorLp);
        wm.addView(cursorRoot, cursorLp);
        cursorX = screenW()/2f; cursorY = screenH()/2f;
        cursorDot.setVisibility(View.INVISIBLE);
        positionCursor();
    }

    private void addPadWindow() {
        int sizePx = (int) dp(PadPrefs.sizeDp(this));
        pad = new PadView(this,
                collapsed ? COLLAPSED_ALPHA : PadPrefs.alphaPercent(this),
                PadPrefs.style(this));
        pad.setListener(padListener);
        pad.setCollapsed(collapsed);
        int winPx = collapsed ? Math.max(1, Math.round(sizePx * COLLAPSED_SCALE)) : sizePx;
        int padFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (collapsed) padFlags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        padLp = new WindowManager.LayoutParams(winPx, winPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, padFlags,
                PixelFormat.TRANSLUCENT);
        padLp.gravity = Gravity.TOP | Gravity.START;
        fitToFullScreen(padLp);
        int sx = PadPrefs.hasTempPosition(this) ? PadPrefs.padX(this) : Integer.MIN_VALUE;
        int sy = PadPrefs.hasTempPosition(this) ? PadPrefs.padY(this) : Integer.MIN_VALUE;
        padLp.x = sx != Integer.MIN_VALUE ? sx : defaultPadX(winPx);
        padLp.y = sy != Integer.MIN_VALUE ? sy : defaultPadY(winPx);
        if (collapsed) collapsedPos(sizePx);
        clampPad(false);
        wm.addView(pad, padLp);
        // 场景隐藏期间新建的窗口也必须是不可见的，不能等下一次遮挡轮询再藏。
        if (systemObstructed || boardHidden) pad.setVisibility(View.INVISIBLE);
    }

    private int edgeMargin() { return (int) dp(16); }
    private int defaultPadX(int sizePx) { return screenW() - sizePx - edgeMargin(); }
    private int defaultPadY(int sizePx) {
        return Math.max(0, screenH() - sizePx - padBottomLimit() - (int) dp(40));
    }

    /** 当前应使用哪一侧的位置：最近一次触发侧；否则按当前板中心；最后默认右侧。 */
    private String placementSide() {
        String s = PadPrefs.lastControlSide(this);
        if (s != null && !s.isEmpty()) return s;
        s = currentPadSide();
        return (s == null || s.isEmpty()) ? "right" : s;
    }

    /**
     * 按“屏幕状态 + 左右侧”放置。已录制用录制值，否则左 20% / 右 80%、高度 72%。
     * 不改变 padLp 的尺寸；收起态也能调用（保持小窗尺寸）。
     */
    private void placeOnProfile(String profile, String side, boolean showIfHidden) {
        if (!attached || padLp == null || pad == null) return;
        // 收起态的位置由 collapsedPos() 管理；这里移动窗口会把它从贴边位置
        // 拉到录制位置，同时仍保持小窗口尺寸，造成位置/触摸区域错乱。
        if (collapsed) return;
        if (side == null || side.isEmpty()) side = placementSide();
        String key = ScreenProfile.withSide(profile, side);
        float xf = "left".equals(side) ? 0.20f : 0.80f;
        float yf = 0.72f;
        boolean recorded = false;
        int w = screenW(), h = screenH(), size = padLp.width;
        boolean pixel = PadPrefs.hasProfilePixel(this, key);
        if (pixel) {
            // 录制页保存的是绝对屏幕中心像素，服务直接使用，不再归一化换算。
            recorded = true;
        } else if (PadPrefs.hasProfilePosition(this, key)) {
            xf = PadPrefs.profileXf(this, key);
            yf = PadPrefs.profileYf(this, key);
            recorded = true;
            // 旧版本只有归一化坐标；第一次真正用到这个槽位时固化为绝对像素。
            PadPrefs.setProfilePixel(this, key, Math.round(xf * w), Math.round(yf * h));
        }
        float centerX = pixel ? PadPrefs.profilePixelX(this, key) : xf * w;
        float centerY = pixel ? PadPrefs.profilePixelY(this, key) : yf * h;
        padLp.x = Math.round(centerX - size / 2f);
        padLp.y = Math.round(centerY - size / 2f);
        clampPad(false);
        PadPrefs.setRuntimePlacement(this, padLp.x, padLp.y);
        if (showIfHidden && !systemObstructed) {
            pad.setVisibility(View.VISIBLE);
            boardHidden = false;
        }
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        Logs.w(this, "svc", "profile placement " + key + " -> " + padLp.x + "," + padLp.y
                + " recorded=" + recorded);
    }

    private void clampPad(boolean persist) {
        if (padLp == null) return;
        // 收起态就是故意停在屏幕外，不能再被普通夹紧拉回屏内。
        if (collapsed) return;
        int w = screenW(), h = screenH();
        float half = padLp.width / 2f;
        // 只显示中心摇杆时外圈是透明的，窗口可伸出屏幕，只要摇杆本身完整可见；
        // 双环/透明按钮则整圆必须在屏内。记录页与这里使用完全相同的夹紧规则。
        float visible = half * PadView.visibleRadiusRatio(PadPrefs.style(this));
        float cx = padLp.x + half, cy = padLp.y + half;
        cx = Math.max(visible, Math.min(cx, w - visible));
        cy = Math.max(visible, Math.min(cy, h - visible - padBottomLimit()));
        padLp.x = Math.round(cx - half);
        padLp.y = Math.round(cy - half);
        if (pad != null) { try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { } }
        if (persist) PadPrefs.setTempPosition(this, padLp.x, padLp.y);
        syncPadKeyProxy();
    }

    /** 箭头样式的点击热点在窗口左上角的箭头尖端，圆形样式在圆心。 */
    private void clampCursor() {
        int style = PadPrefs.cursorStyle(this);
        float left, top, right, bottom;
        if (CursorView.isPointerStyle(style)) {
            // 箭头主体可以伸出屏幕，尖端仍能到边缘；窗口本身不可触摸。
            left = top = right = bottom = 0f;
        } else {
            left = top = right = bottom = cursorSizePx / 2f;
        }
        int w = screenW(), h = screenH();
        cursorX = Math.max(left, Math.min(cursorX, w - right));
        cursorY = Math.max(top, Math.min(cursorY, h - bottom));
    }

    private void positionCursor() {
        if (cursorLp == null) return;
        int style = PadPrefs.cursorStyle(this);
        float hot = CursorView.isPointerStyle(style)
                ? dp(CursorView.ARROW_TIP_DP) : cursorSizePx / 2f;
        int x = Math.round(cursorX - hot), y = Math.round(cursorY - hot);
        if (cursorLp.x == x && cursorLp.y == y) return;
        cursorLp.x = x; cursorLp.y = y;
        if (cursorRoot != null) { try { wm.updateViewLayout(cursorRoot, cursorLp); } catch (Exception ignored) { } }
    }

    /** 光标平滑移动：复位这类跳变用 130ms 减速动画，和板体回弹的手感统一。 */
    private ValueAnimator cursorAnim;
    private int cursorFadeSeq;
    private void animateCursorTo(float tx, float ty) {
        if (cursorAnim != null) cursorAnim.cancel();
        final float fx = cursorX, fy = cursorY;
        if (Math.abs(tx - fx) < 1f && Math.abs(ty - fy) < 1f) {
            cursorX = tx; cursorY = ty; positionCursor(); return;
        }
        cursorAnim = ValueAnimator.ofFloat(0f, 1f);
        cursorAnim.setDuration(130);
        cursorAnim.setInterpolator(new DecelerateInterpolator());
        cursorAnim.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            cursorX = fx + (tx - fx) * t;
            cursorY = fy + (ty - fy) * t;
            positionCursor();
        });
        cursorAnim.start();
    }

    private void showCursor() {
        if (cursorDot == null || systemObstructed) return;
        if (flickMode) return;          // 仅在翻页注入的那一小段时间内不显示
        if (cursorDot.getVisibility() != View.VISIBLE) {
            cursorDot.setVisibility(View.VISIBLE);
            fadeCursorIn();
        }
        // 定时器只重置一次，不必每次 MOVE 都 remove+post
        handler.removeCallbacks(hideCursor);
        handler.postDelayed(hideCursor, CURSOR_IDLE_HIDE_MS);
        positionCursor();
    }
    private final Runnable hideCursor = this::fadeCursorOutAndHide;

    /** 板手势进行中：期间一切跨进程判定都要让路，否则滑动必然掉帧。 */
    private boolean gestureActive;
    /** 位置录制演示页在前台时暂时收起真实悬浮板，避免遮挡演示圆。 */
    private boolean recordingPaused;

    /** 本次手势已被判定为翻页：期间不显示光标。 */
    private boolean flickMode;
    private long lastObstructionAt;

    /** 光标淡入并轻微放大；快速滑动结束等场景也统一走这里。 */
    private void fadeCursorIn() {
        if (cursorRoot == null) return;
        cursorFadeSeq++;
        cursorRoot.animate().cancel();
        cursorRoot.setAlpha(0f);
        cursorRoot.setScaleX(0.90f);
        cursorRoot.setScaleY(0.90f);
        cursorRoot.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(160).start();
    }

    /** 光标淡出并轻微缩小，结束后才真正设为 INVISIBLE。 */
    private void fadeCursorOutAndHide() {
        if (cursorDot == null) return;
        if (cursorRoot == null) {
            cursorDot.setVisibility(View.INVISIBLE);
            return;
        }
        final int seq = ++cursorFadeSeq;
        cursorRoot.animate().cancel();
        cursorRoot.animate().alpha(0f).scaleX(0.92f).scaleY(0.92f)
                .setDuration(100)
                .withEndAction(() -> {
                    if (seq != cursorFadeSeq || cursorRoot == null || cursorDot == null) return;
                    cursorDot.setVisibility(View.INVISIBLE);
                })
                .start();
    }

    private void hideCursorNow() {
        handler.removeCallbacks(hideCursor);
        fadeCursorOutAndHide();
    }

    // --------------------------------------------------------- 热区手势/唤醒
    /** 显示板与光标（从隐藏态恢复）。 */
    private void showBoard() {
        if (!attached) return;
        boardHidden = false;
        if (collapsed) setCollapsed(false);
        if (pad != null) pad.setVisibility(systemObstructed ? View.INVISIBLE : View.VISIBLE);
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
        syncPadKeyProxy();
        scheduleIdleHide();
    }

    // ------------------------------------------------------ 侧边手势控制接口
    /**
     * 服务内处理控制请求。必须运行在主线程。
     *
     * 位置策略（v3.1）：任何唤醒都落在当前屏幕状态（外/内屏 × 横/竖）和触发侧
     * 对应的录制位置，未录制时用该侧默认位置。左右触发侧同时决定开关：
     *  - 关闭时触发：按该状态、该侧录制位置打开；
     *  - 已打开且手势与悬浮板当前所在侧相同：完全关闭（清临时位置）；
     *  - 已打开且从另一侧触发：移到该状态那一侧的录制位置。
     */
    private void handleControlRequest(String rawMode, String rawSide,
                                      float x, float y, float yFraction) {
        String mode = rawMode == null ? "toggle" : rawMode.trim().toLowerCase(
                java.util.Locale.US);
        String side = normalizeSide(rawSide);
        if (side == null && !Float.isNaN(x) && x >= 0f) {
            side = x < screenW() / 2f ? "left" : "right";
        }
        boolean on = PadPrefs.enabled(this);

        if ("disable".equals(mode) || "hide".equals(mode) || "off".equals(mode)) {
            fullHideFromControl();
            Logs.w(this, "svc", "control disable via edge");
            return;
        }
        if ("enable".equals(mode) || "show".equals(mode) || "on".equals(mode)
                || "move".equals(mode)) {
            showAtProfile(side);
            Logs.w(this, "svc", "control " + mode + " side=" + side);
            return;
        }

        // 默认 toggle。先处理关闭态 -> 打开。
        if (!on) {
            showAtProfile(side);
            Logs.w(this, "svc", "control toggle OFF -> ON side=" + side);
            return;
        }

        // 当前打开：以悬浮板实际所在侧判断同侧/异侧；手动拖到另一侧也按新位置算。
        String cur = currentPadSide();
        if (cur == null || cur.isEmpty()) cur = PadPrefs.lastControlSide(this);
        Logs.w(this, "svc", "control toggle current=" + cur + " requested=" + side
                + " attached=" + attached);
        if (side == null || cur == null || cur.equals(side)) {
            fullHideFromControl();
            Logs.w(this, "svc", "control toggle ON -> OFF");
            return;
        }
        // 异侧：落到当前屏幕状态、该侧的录制位置。
        showAtProfile(side);
        Logs.w(this, "svc", "control opposite side -> profile position, trigger side=" + side);
    }

    /** 关闭态或“显示”请求：完全打开到当前状态、该侧录制位置。 */
    private void showAtProfile(String triggerSide) {
        String useSide = triggerSide == null ? placementSide() : triggerSide;
        PadPrefs.clearTempPosition(this);
        PadPrefs.setLastControlSide(this, useSide);
        PadPrefs.setPendingShow(this, "", Float.NaN, Float.NaN, Float.NaN);
        PadPrefs.setEnabled(this, true);
        if (attached) applyPendingShow(); else reopen();
    }

    /** 完全隐藏：清掉临时拖动位置，保留触发侧记忆；下次按该侧录制位置出现。 */
    private void fullHideFromControl() {
        PadPrefs.clearPendingShow(this);
        PadPrefs.clearTemporaryState(this);
        PadPrefs.setEnabled(this, false);
        reopen();
    }

    private static String normalizeSide(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(java.util.Locale.US);
        if (s.equals("left") || s.equals("l") || s.equals("0")) return "left";
        if (s.equals("right") || s.equals("r") || s.equals("1")) return "right";
        return null;
    }

    /** 板当前所在边。优先窗口位置，服务未挂载时退回上次持久化位置。 */
    private String currentPadSide() {
        int w = screenW();
        if (w <= 0) return null;
        if (padLp != null) {
            return padLp.x + padLp.width / 2f < w / 2f ? "left" : "right";
        }
        int sx = PadPrefs.padX(this);
        if (sx != Integer.MIN_VALUE) {
            int size = (int) dp(PadPrefs.sizeDp(this));
            return sx + size / 2f < w / 2f ? "left" : "right";
        }
        return null;
    }

    /**
     * 服务还没挂载时的待显示目标：attach 期间窗口已经创建，这里一次性落位。
     * 没有位置信息时仍展开到上次位置，不做“从屏幕上一闪而过”的跳变。
     */
    private void applyPendingShow() {
        if (!PadPrefs.hasPendingShow(this)) return;
        if (!attached || padLp == null || pad == null) return;
        String side = PadPrefs.pendingSide(this);
        float x = PadPrefs.pendingX(this);
        float y = PadPrefs.pendingY(this);
        float yf = PadPrefs.pendingYFraction(this);
        boolean hasPos = !Float.isNaN(x) || !Float.isNaN(y) || !Float.isNaN(yf)
                || (side != null && !side.isEmpty());
        if (hasPos) {
            boolean hasX = !Float.isNaN(x);
            boolean hasY = !Float.isNaN(y);
            boolean hasYf = !Float.isNaN(yf);
            if (side == null || side.isEmpty()) side = hasX
                    ? (x < screenW() / 2f ? "left" : "right") : currentPadSide();
            moveOrShowAt(side, hasX, x, hasY, y, hasYf, yf);
        } else {
            if (collapsed) setCollapsed(false);
            showBoard();
            // 没有手势坐标的显示请求（磁贴 / 内部 show）落到当前屏幕状态、当前侧
            // 的录制位置；未录制时用该侧默认位置。
            placeOnProfile(ScreenProfile.key(this), placementSide(), true);
        }
        PadPrefs.clearPendingShow(this);
    }

    /** 按边与纵向锚点放置板，并确保展开、可见。 */
    private void moveOrShowAt(String side, boolean hasX, float x,
                              boolean hasY, float y, boolean hasYFraction, float yFraction) {
        if (!attached || padLp == null || pad == null) return;
        if (side == null) side = currentPadSide();
        if (side == null) side = "right";
        if (collapsed) setCollapsed(false);
        int size = (int) dp(PadPrefs.sizeDp(this));
        int w = screenW(), h = screenH();
        float cy;
        if (hasYFraction) cy = yFraction * h;
        else if (hasY) cy = y;
        else cy = h * 0.66f;      // 只给边、不给纵向锚点时，默认落在下 1/3 的中部
        int top = Math.round(cy - size / 2f);
        int bottomLimit = h - size - padBottomLimit();
        top = Math.max(0, Math.min(top, Math.max(0, bottomLimit)));
        padLp.x = "left".equals(side) ? edgeMargin() : w - size - edgeMargin();
        padLp.y = top;
        padLp.width = size;
        padLp.height = size;
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        if (!systemObstructed) pad.setVisibility(View.VISIBLE);
        boardHidden = false;
        PadPrefs.setRuntimePlacement(this, padLp.x, padLp.y);
        syncPadKeyProxy();
        scheduleIdleHide();
        Logs.w(this, "svc", "place pad side=" + side + " at " + padLp.x + "," + padLp.y);
    }

    /** 关闭/开启后重建窗口；关闭状态下 attach 会直接返回，等于移除全部悬浮层。 */
    private void reopen() {
        detach();
        attach();
    }

    /** 无障碍服务当前是否由系统绑定着（只有绑定后 instance 才非空）。 */
    static boolean isServiceBound() { return instance != null; }

    private static final Object REBIND_LOCK = new Object();
    private static final long REBIND_SPACING_MS = 2500L;
    private static long lastEnsureBoundAt;

    /**
     * 唤醒自愈：服务没绑定时（系统把它记进 Crashed services，或启用项被清掉），
     * 先补 root 保活，再把启用列表里自己的条目「摘掉→写回」，让系统重新读取并绑定。
     * 已绑定（instance 非空）时什么都不做。
     */
    static void ensureBound(Context c) {
        if (c == null || instance != null) return;
        final Context app = c.getApplicationContext();
        synchronized (REBIND_LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (now - lastEnsureBoundAt < REBIND_SPACING_MS) return;
            lastEnsureBoundAt = now;
        }
        new Thread(() -> {
            try {
                if (instance != null) return;
                // 保活单独起线程：su 探测慢/未授权时不能拖住后面的无障碍重绑。
                if (PadPrefs.rootEnabled(app) && PadPrefs.rootKeepAlive(app)) {
                    new Thread(() -> RootBridge.keepAlive(app), "a11y-keepalive").start();
                }
                if (!RootBridge.isAccessibilityEnabled(app)) {
                    if (PadPrefs.rootEnabled(app) && PadPrefs.rootAutoA11y(app)) {
                        RootBridge.autoEnableAccessibility(app);
                        Logs.w(app, "svc", "ensureBound: not listed, re-enabled in a11y list");
                    }
                    return;
                }
                // 在启用列表里但没绑定：Crashed services 不会因为原样写回而消失。
                // 必须先把本应用条目摘掉、等系统处理，再写回，才能清掉 crashed 并重新绑定。
                String cur = Settings.Secure.getString(app.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                String without = RootBridge.withoutOwnAccessibility(app, cur);
                boolean r1 = RootBridge.writeEnabledAccessibilityServices(app, without);
                Thread.sleep(800L);
                String me = app.getPackageName() + "/" + PadAccessibilityService.class.getName();
                String back = without.isEmpty() ? me : without + ":" + me;
                boolean r2 = RootBridge.writeEnabledAccessibilityServices(app, back);
                RootBridge.enableAccessibilitySwitch(app);
                Logs.w(app, "svc", "ensureBound: a11y list rewritten r1=" + r1 + " r2=" + r2);
            } catch (Throwable t) {
                Logs.w(app, "svc", "ensureBound failed: " + t);
            }
        }, "a11y-ensure-bound").start();
    }

    /** 由 Receiver / ToggleActivity 调用；服务不在时也可排队等待。 */
    static void handleControl(Context c, String mode, String side,
                              float x, float y, float yFraction) {
        PadAccessibilityService s = instance;
        if (s != null) {
            s.handler.post(() -> s.handleControlRequest(mode, side, x, y, yFraction));
            return;
        }
        String m = mode == null ? "toggle" : mode.toLowerCase(java.util.Locale.US);
        if ("disable".equals(m) || "hide".equals(m) || "off".equals(m)) {
            PadPrefs.clearPendingShow(c);
            PadPrefs.clearTemporaryState(c);
            PadPrefs.setEnabled(c, false);
            return;
        }
        // 服务没绑定 = 板现在根本没显示（PadPrefs.enabled 可能还是旧的 true）。
        // 除明确的关闭请求外，一律按“打开”处理，不能因为旧值把唤醒请求翻转成关闭。
        PadPrefs.clearTempPosition(c);
        if (side != null) PadPrefs.setLastControlSide(c, side);
        PadPrefs.setPendingShow(c, "", Float.NaN, Float.NaN, Float.NaN);
        PadPrefs.setEnabled(c, true);
        ensureBound(c);
    }

    /** 完全隐藏板与光标，只留透明热区，实现「不用时无感」。 */
    // --------------------------------------------------- 长按唤醒（evdev 旁路）
    private void startEvdev() {
        if (!PadPrefs.evdevWakeEnabled(this)) return;
        java.io.File dev = EvdevTouch.findTouchDevice();
        if (dev == null) {
            Logs.w(this, "svc", "evdev: no readable touch device (need chmod)");
            return;
        }
        evdev = new EvdevTouch();
        evdev.setListener(evdevListener);
        evdev.start(dev);
        Logs.w(this, "svc", "evdev: reading " + dev.getAbsolutePath());
    }

    private void stopEvdev() {
        if (evdev != null) { evdev.stop(); evdev = null; }
    }

    private final EvdevTouch.Listener evdevListener = new EvdevTouch.Listener() {
        @Override public void onDown(float x, float y) {
            wakeDownX = x;
            wakeDownY = y;
            wakeDownAt = System.currentTimeMillis();
            wakeHoldArmed = true;
            wakeFollowing = false;
            handler.removeCallbacks(wakeFire);
            handler.postDelayed(wakeFire, PadPrefs.evdevHoldMs(PadAccessibilityService.this));
        }

        @Override public void onMove(float x, float y) {
            if (wakeFollowing) {
                movePadTo(x, y);              // 已唤醒：板跟着手指走
                return;
            }
            if (!wakeHoldArmed) return;
            float slop = PadPrefs.evdevSlopDp(PadAccessibilityService.this)
                    * getResources().getDisplayMetrics().density;
            if ((float) Math.hypot(x - wakeDownX, y - wakeDownY) > slop) {
                wakeHoldArmed = false;        // 明显移动 → 不是长按
                handler.removeCallbacks(wakeFire);
            }
        }

        @Override public void onUp() {
            handler.removeCallbacks(wakeFire);
            wakeHoldArmed = false;
            if (wakeFollowing) {
                wakeFollowing = false;
                Logs.w(PadAccessibilityService.this, "svc", "evdev wake end, pad fixed");
                scheduleIdleHide();
            }
        }
    };

    private final Runnable wakeFire = () -> {
        if (!wakeHoldArmed) return;
        wakeHoldArmed = false;
        wakeFollowing = true;
        Logs.w(this, "svc", "evdev wake at " + (int) wakeDownX + "," + (int) wakeDownY);
        if (boardHidden) showBoard();
        if (collapsed) setCollapsed(false);
        movePadTo(wakeDownX, wakeDownY);
        scheduleIdleHide();
    };

    /** 把板挪到手指处（居中并钳进屏内）。 */
    private void movePadTo(float xo, float yo) {
        if (padLp == null || pad == null) return;
        int size = padLp.width;
        padLp.x = Math.max(0, Math.min(Math.round(xo - size / 2f), screenW() - size));
        padLp.y = Math.max(0, Math.min(Math.round(yo - size / 2f),
                screenH() - size - padBottomLimit()));
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        syncPadKeyProxy();
    }

    /**
     * 收起：整块板滑到最近的左右竖边外面，只露出放行比例指定的可见部分。
     * 这是上游 v2.0.0 的贴边收边；露出比例按「屏幕里实际可见的圆」计算，
     * 样式0只画摇杆时不会因为透明外边距把整个手柄藏到屏外。
     */
    private void collapsedPos(int fullPx) {
        if (padLp == null) return;
        int w = screenW(), h = screenH();
        int box = padLp.width;
        boolean left = padLp.x + box / 2 < w / 2;
        float shapeRatio = PadView.visibleRadiusRatio(PadPrefs.style(this));
        float percent = Math.max(1, Math.min(100, PadPrefs.edgeRevealPercent(this))) / 100f;
        // 透明边距 + 可见圆的指定比例；样式0不会整颗摇杆都藏在屏外。
        float visibleFrac = (1f - shapeRatio) / 2f + shapeRatio * percent;
        int visible = Math.max(1, Math.round(box * visibleFrac));
        padLp.x = left ? visible - box : w - visible;
        int minY = (int) dp(80);
        int maxY = Math.max(minY, h - box - (int) dp(80));
        String profile = ScreenProfile.key(this);
        String slot = ScreenProfile.withSide(profile, left ? "left" : "right");
        Integer savedY = collapsedAnchorY.get(slot);
        if (savedY == null) {
            int persisted = PadPrefs.collapsedY(this, slot);
            // 兼容 3.2.17 及更早的按屏幕状态单槽记录；迁移到当前侧别后
            // 后续都按“屏幕状态 + 左右侧”独立记忆。
            if (persisted < 0) persisted = PadPrefs.collapsedY(this, profile);
            if (persisted >= 0) {
                savedY = persisted;
                collapsedAnchorY.put(slot, savedY);
            }
        }
        int y = savedY != null ? savedY : padLp.y;
        padLp.y = Math.max(minY, Math.min(y, maxY));
        PadPrefs.setCollapsedY(this, slot, padLp.y);
    }

    /** 展开 / 收起。默认立即完成；侧边闲置收起和唤出使用带动画的版本。 */
    private void setCollapsed(boolean v) { setCollapsed(v, false); }

    private void setCollapsed(boolean v, boolean animate) {
        if (collapsed == v) return;
        int startW = 0, startH = 0, startX = 0, startY = 0, startAlpha = 0;
        if (padLp != null) {
            startW = padLp.width;
            startH = padLp.height;
            startX = padLp.x;
            startY = padLp.y;
        }
        if (pad != null) startAlpha = pad.getAlphaPercent();
        if (v && padLp != null) {
            // 键盘临时把板顶上去时，展开位置仍记键盘弹出前的坐标，避免把避让位置当成新默认位置。
            padRestoreX = imeDocked ? imeSavedX : padLp.x;
            padRestoreY = imeDocked ? imeSavedY : padLp.y;
        }
        cancelPadAnim();
        removeCollapsedTouchProxy();
        removePadKeyProxy();
        collapsed = v;
        if (!attached) return;
        Logs.w(this, "svc", "collapsed=" + v);
        if (pad == null || padLp == null) {
            addPadWindow();
            syncCollapsedTouchProxy();
            return;
        }
        int sizePx = (int) dp(PadPrefs.sizeDp(this));
        int targetW, targetH, targetX, targetY, targetAlpha;
        if (v) {
            int small = Math.max(1, Math.round(sizePx * COLLAPSED_SCALE));
            padLp.width = small;
            padLp.height = small;
            padLp.x = startX;
            padLp.y = startY;
            collapsedPos(sizePx);          // 以展开态中心判断最近侧，按小窗口算露出
            targetW = small;
            targetH = small;
            targetX = padLp.x;
            targetY = padLp.y;
            targetAlpha = COLLAPSED_ALPHA;
        } else {
            targetW = sizePx;
            targetH = sizePx;
            targetX = padRestoreX != Integer.MIN_VALUE ? padRestoreX : defaultPadX(sizePx);
            targetY = padRestoreY != Integer.MIN_VALUE ? padRestoreY : defaultPadY(sizePx);
            padLp.width = sizePx;
            padLp.height = sizePx;
            padLp.x = targetX;
            padLp.y = targetY;
            targetAlpha = PadPrefs.alphaPercent(this);
        }
        pad.setCollapsed(v);

        boolean canAnimate = animate && startW > 0 && startH > 0;
        if (canAnimate) {
            // 动画期间视觉板不可触摸；结束收起时再挂上紧凑代理，结束展开时恢复触摸。
            padLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            padLp.width = startW;
            padLp.height = startH;
            padLp.x = startX;
            padLp.y = startY;
            pad.setAlphaPercent(startAlpha);
            try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
            startPadAnim(v, startX, startY, startW, startH, startAlpha,
                    targetX, targetY, targetW, targetH, targetAlpha);
            return;
        }

        padLp.flags = v
                ? (padLp.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                : (padLp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        padLp.width = targetW;
        padLp.height = targetH;
        padLp.x = targetX;
        padLp.y = targetY;
        pad.setAlphaPercent(targetAlpha);
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        clampPad(false);
        if (!v) adjustForIme();
        if (v) syncCollapsedTouchProxy();
        syncPadKeyProxy();
    }

    private void startPadAnim(boolean toCollapsed,
                              int sx, int sy, int sw, int sh, int sa,
                              int tx, int ty, int tw, int th, int ta) {
        final int seq = ++padAnimSeq;
        padAnim = ValueAnimator.ofFloat(0f, 1f);
        padAnim.setDuration(PAD_ANIM_MS);
        padAnim.setInterpolator(new DecelerateInterpolator());
        padAnim.addUpdateListener(a -> {
            if (seq != padAnimSeq) return;
            float f = (float) a.getAnimatedValue();
            padLp.x = Math.round(sx + (tx - sx) * f);
            padLp.y = Math.round(sy + (ty - sy) * f);
            padLp.width = Math.max(1, Math.round(sw + (tw - sw) * f));
            padLp.height = Math.max(1, Math.round(sh + (th - sh) * f));
            pad.setAlphaPercent(Math.round(sa + (ta - sa) * f));
            try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        });
        padAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (seq != padAnimSeq) return;
                padAnim = null;
                finishPadAnim(toCollapsed, tx, ty, tw, th, ta);
            }
        });
        padAnim.start();
    }

    private void finishPadAnim(boolean toCollapsed,
                               int tx, int ty, int tw, int th, int ta) {
        if (!attached || pad == null || padLp == null) return;
        padLp.x = tx;
        padLp.y = ty;
        padLp.width = tw;
        padLp.height = th;
        pad.setAlphaPercent(ta);
        if (toCollapsed) {
            padLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        } else {
            padLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        }
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        if (toCollapsed) {
            syncCollapsedTouchProxy();
        } else {
            clampPad(false);
            adjustForIme();
        }
        syncPadKeyProxy();
    }

    private void cancelPadAnim() {
        padAnimSeq++;
        if (padAnim != null) {
            ValueAnimator a = padAnim;
            padAnim = null;
            a.cancel();
        }
    }

    private void removeCollapsedTouchProxy() {
        if (collapsedTouchProxy == null) return;
        removeWin(collapsedTouchProxy);
        collapsedTouchProxy = null;
        collapsedTouchLp = null;
    }

    private void removePadKeyProxy() {
        if (padKeyProxy != null) removeWin(padKeyProxy);
        padKeyProxy = null;
        padKeyLp = null;
    }

    private boolean padVisualCanBeTouchable() {
        return attached && !collapsed && !boardHidden && !systemObstructed && padAnim == null
                && pad != null && padLp != null && pad.getVisibility() == View.VISIBLE
                && injectionPassThroughCount <= 0;
    }

    private boolean padNeedsKeyProxy() {
        return attached && !collapsed && !boardHidden && !systemObstructed && padAnim == null
                && pad != null && padLp != null && pad.getVisibility() == View.VISIBLE
                && winIme && imeTop > 0 && padLp.y + padLp.height > imeTop;
    }

    private void setPadWindowTouchableFlag(boolean touchable) {
        if (padLp == null) return;
        int flags = padLp.flags;
        int next = touchable ? (flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                : (flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        if (next == flags) return;
        padLp.flags = next;
        if (pad != null) {
            try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        }
    }

    private void setPadKeyProxyTouchableFlag(boolean touchable) {
        if (padKeyProxy == null || padKeyLp == null) return;
        int flags = padKeyLp.flags;
        int next = touchable ? (flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                : (flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        if (next == flags) return;
        padKeyLp.flags = next;
        try { wm.updateViewLayout(padKeyProxy, padKeyLp); } catch (Exception ignored) { }
    }

    /**
     * 键盘弹起时，触控板透明窗口可能伸进键盘区域。视觉窗口保持不可触摸，
     * 只用一个贴着可见手柄外接方框的小窗口接手势；代理下缘不会低于键盘上缘。
     * 只有窗口真的和键盘相交才启用，键盘退出后恢复原窗口的触摸。
     */
    private void syncPadKeyProxy() {
        boolean need = padNeedsKeyProxy();
        if (!need) {
            if (padKeyProxy != null) removePadKeyProxy();
            setPadWindowTouchableFlag(padVisualCanBeTouchable());
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        float visibleR = PadView.visibleRadiusPx(PadPrefs.style(this),
                padLp.width, padLp.height, density);
        int size = Math.max(1, Math.round(visibleR * 2f));
        int x = Math.round(padLp.x + padLp.width / 2f - visibleR);
        int y = Math.round(padLp.y + padLp.height / 2f - visibleR);
        if (padKeyProxy == null) {
            PadTouchProxy proxy = new PadTouchProxy(this, this::forwardPadProxyTouch);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    size, size, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = x;
            lp.y = y;
            fitToFullScreen(lp);
            try {
                wm.addView(proxy, lp);
            } catch (Exception e) {
                Logs.w(this, "svc", "keyboard touch proxy add failed");
                setPadWindowTouchableFlag(padVisualCanBeTouchable());
                return;
            }
            padKeyProxy = proxy;
            padKeyLp = lp;
        } else {
            WindowManager.LayoutParams lp = padKeyLp;
            if (lp.width != size || lp.height != size || lp.x != x || lp.y != y) {
                lp.width = size;
                lp.height = size;
                lp.x = x;
                lp.y = y;
                try { wm.updateViewLayout(padKeyProxy, lp); } catch (Exception ignored) { }
            }
        }
        setPadWindowTouchableFlag(false);
        setPadKeyProxyTouchableFlag(injectionPassThroughCount <= 0);
    }

    private void forwardPadProxyTouch(MotionEvent e) {
        if (pad == null || padLp == null || padKeyLp == null) return;
        MotionEvent copy = MotionEvent.obtain(e);
        copy.offsetLocation(padKeyLp.x - padLp.x, padKeyLp.y - padLp.y);
        try {
            pad.dispatchTouchEvent(copy);
        } finally {
            copy.recycle();
        }
    }

    /**
     * 收起时视觉板整窗不可触摸；再挂一个只覆盖图标附近的紧凑透明代理。
     * 目标上下各留可见图标高度的 10%（总共约 20%），其他侧边区域完全不拦截。
     */
    private void syncCollapsedTouchProxy() {
        removeCollapsedTouchProxy();
        if (!attached || !collapsed || boardHidden || systemObstructed
                || pad == null || padLp == null
                || pad.getVisibility() != View.VISIBLE) return;

        int box = padLp.width;
        if (box <= 1) return;
        boolean left = padLp.x + box / 2f < screenW() / 2f;
        int visible = left ? padLp.x + box : screenW() - padLp.x;
        visible = Math.max(0, Math.min(box, visible));

        float halfBox = box / 2f;
        float shapeRadius = halfBox * PadView.visibleRadiusRatio(PadPrefs.style(this));
        float d = visible - halfBox;
        float halfHeight;
        if (d >= shapeRadius) halfHeight = shapeRadius;
        else if (d <= -shapeRadius) return;
        else halfHeight = (float) Math.sqrt(Math.max(0f,
                shapeRadius * shapeRadius - d * d));

        float visLeft = left ? box - visible : 0f;
        float visRight = left ? box : visible;
        float x1 = Math.max(halfBox - shapeRadius, visLeft);
        float x2 = Math.min(halfBox + shapeRadius, visRight);
        if (halfHeight < 0.5f || x2 <= x1) return;

        float iconHeight = halfHeight * 2f;
        float extraY = iconHeight * 0.20f;     // 上、下各 10%
        float targetH = Math.min(box, Math.max(iconHeight + extraY, dp(24)));
        float targetW = Math.min(box, Math.max(x2 - x1, dp(18)));
        int w = Math.max(1, Math.round(targetW));
        int h = Math.max(1, Math.round(targetH));
        int x = left ? 0 : Math.max(0, screenW() - w);
        int y = Math.round(padLp.y + halfBox - h / 2f);
        y = Math.max(0, Math.min(y, Math.max(0, screenH() - h)));

        CollapsedTouchView.Listener l = new CollapsedTouchView.Listener() {
            @Override public void onSummon() { summonFromCollapsed(); }
            @Override public void onMoveReady() { dragReadyHaptic(); }
            @Override public void onVerticalDragStart() { collapsedDragStart(); }
            @Override public void onVerticalDrag(float totalDy) { collapsedDrag(totalDy); }
            @Override public void onVerticalDragEnd() { collapsedDragEnd(); }
        };
        CollapsedTouchView proxy = new CollapsedTouchView(this, left,
                PadPrefs.padDragUnlockMs(this), l);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = x;
        lp.y = y;
        fitToFullScreen(lp);
        wm.addView(proxy, lp);
        collapsedTouchProxy = proxy;
        collapsedTouchLp = lp;
    }

    /** 代理点按或朝屏幕内侧滑出时唤出；其余动作在代理里已经吞掉。 */
    private void summonFromCollapsed() {
        if (!attached) return;
        if (collapsed) setCollapsed(false, true);
        scheduleIdleHide();
    }

    private void collapsedDragStart() {
        collapsedDragBaseY = padLp != null ? padLp.y : 0;
    }

    /** 上下拖动只移动当前收起窗口和代理；展开目标仍使用原来的 padRestoreY。 */
    private void collapsedDrag(float totalDy) {
        if (!attached || !collapsed || padLp == null || pad == null) return;
        int minY = (int) dp(80);
        int maxY = Math.max(minY, screenH() - padLp.height - (int) dp(80));
        int newY = Math.max(minY, Math.min(maxY,
                Math.round(collapsedDragBaseY + totalDy)));
        int delta = newY - padLp.y;
        if (delta == 0) return;
        padLp.y = newY;
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        if (collapsedTouchProxy != null && collapsedTouchLp != null) {
            collapsedTouchLp.y += delta;
            try { wm.updateViewLayout(collapsedTouchProxy, collapsedTouchLp); }
            catch (Exception ignored) { }
        }
        collapsedAnchorY.put(collapsedLocationSlot(), newY);
    }

    private void collapsedDragEnd() {
        // 位置已在拖动中更新；不要改 padRestoreY，点击展开仍回原来的展开位置。
        if (padLp == null) return;
        String slot = collapsedLocationSlot();
        collapsedAnchorY.put(slot, padLp.y);
        PadPrefs.setCollapsedY(this, slot, padLp.y);
    }

    private String collapsedLocationSlot() {
        String profile = ScreenProfile.key(this);
        boolean left = padLp != null
                && padLp.x + padLp.width / 2f < screenW() / 2f;
        return ScreenProfile.withSide(profile, left ? "left" : "right");
    }

    private void hideBoard(String reason) {
        if (boardHidden) return;
        boardHidden = true;
        resetEdgeScroll();
        Logs.w(this, "svc", "hide board: " + reason);
        if (pad != null) pad.setVisibility(View.INVISIBLE);
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
        removeCollapsedTouchProxy();
        removePadKeyProxy();
        handler.removeCallbacks(idleHide);
    }

    private void scheduleIdleHide() {
        handler.removeCallbacks(idleHide);
        // 手指还按在板上/内容按住进行中时不排闲置贴边；松手后再重新计时。
        if (gestureActive || injecting || pressing) return;
        if (!PadPrefs.autoCollapse(this)) return;      // 关掉自动收起就不排期
        int sec = PadPrefs.collapseSeconds(this);
        if (sec > 0) handler.postDelayed(idleHide, sec * 1000L);
    }
    private final Runnable idleHide = () -> {
        if (!autoCollapseAllowed()) return;
        if (pad != null && pad.getVisibility() == View.VISIBLE) {
            Logs.w(this, "svc", "idle -> collapse");
            setCollapsed(true, true);
        }
    };

    /** 场景隐藏期间不自动收起；关掉自动收起时也不收。 */
    private boolean autoCollapseAllowed() {
        return PadPrefs.autoCollapse(this) && !boardHidden && !systemObstructed
                && !gestureActive && !injecting && !pressing;
    }

    // --------------------------------------------------------------- 遮挡判定
    private void scheduleObstructionCheck() {
        if (gestureActive) return;   // 手势期间不排期
        handler.removeCallbacks(recheckObstruction);
        handler.postDelayed(recheckObstruction, OBSTRUCTION_DELAY_MS);
    }
    private final Runnable recheckObstruction = this::updateObstruction;

    private final Runnable pollObstruction = new Runnable() {
        @Override public void run() { updateObstruction(); schedulePoll(); }
    };
    /** 全屏/游戏判定靠轮询状态栏窗口；关掉这两项场景后完全不排期，省电。 */
    private void schedulePoll() {
        handler.removeCallbacks(pollObstruction);
        if (!attached || screenOff || gestureActive) return;
        // 只有全屏/游戏判定需要轮询状态栏窗口；其余判据都有无障碍事件驱动
        if (!PadPrefs.hideScene(this, 3) && !PadPrefs.hideScene(this, 4)) return;
        handler.postDelayed(pollObstruction, POLL_MS);
    }

    private void updateObstruction() {
        if (!attached) return;
        // 手指还按在板上时不做窗口判定：getWindows()/keyguard 都是跨进程调用，
        // 在滑动过程中跑它们正是掉帧的根源。
        if (gestureActive) return;
        List<AccessibilityWindowInfo> ws = safeWindows();
        boolean hide = shouldHide(ws);
        boolean obstructionChanged = hide != systemObstructed;
        if (obstructionChanged) {
            systemObstructed = hide;
            Logs.w(this, "svc", "obstruct=" + hide + " " + reasons());
            if (hide) {
                handler.removeCallbacks(hideCursor);
                if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
                if (pad != null) pad.setVisibility(View.INVISIBLE);
            } else if (!boardHidden && pad != null) {
                pad.setVisibility(View.VISIBLE);
                // 之前被场景遮挡时 idleHide 可能已经取消/过期；恢复可见后重新计时。
                scheduleIdleHide();
            }
        }
        if (!hide && !boardHidden) adjustForIme();
        if (obstructionChanged) syncCollapsedTouchProxy();
        syncPadKeyProxy();
    }

    /**
     * 输入法避让只看实际画出来的手柄（不是包含透明边的窗口）：
     *  - 可见边缘没有碰到键盘：完全不动；
     *  - 有交集：只上移到手柄下缘与键盘上缘对齐，不额外留缝；
     *  - 键盘变矮时回落到刚好不相交的最低位置，但不会低于键盘弹出前的位置。
     * 键盘关闭后回到原来的位置。
     */
    private void adjustForIme() {
        if (!attached || padLp == null || pad == null || collapsed) return;
        float density = getResources().getDisplayMetrics().density;
        float visibleR = PadView.visibleRadiusPx(PadPrefs.style(this),
                padLp.width, padLp.height, density);
        float visibleBottomOffset = padLp.height / 2f + visibleR;
        if (winIme && imeTop > 0) {
            if (!imeDocked) {
                if (padLp.y + visibleBottomOffset <= imeTop) return;
                imeSavedX = padLp.x;
                imeSavedY = padLp.y;
                imeDocked = true;
            }
            int edgeY = Math.round(imeTop - visibleBottomOffset);
            int ny = Math.max(0, Math.min(imeSavedY, edgeY));
            if (ny != padLp.y) {
                padLp.y = ny;
                try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
                Logs.w(this, "svc", "ime align y=" + ny + " imeTop=" + imeTop);
            }
        } else if (!winIme && imeDocked) {
            imeDocked = false;
            padLp.x = Math.max(0, Math.min(imeSavedX, screenW() - padLp.width));
            padLp.y = Math.max(0, Math.min(imeSavedY, screenH() - padLp.height));
            try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
            clampPad(false);
            Logs.w(this, "svc", "ime closed, restore pad");
        }
        syncPadKeyProxy();
    }

    private void scheduleFullscreenHide(long delayMs) {
        handler.removeCallbacks(fullscreenHideCheck);
        if (delayMs > 0) handler.postDelayed(fullscreenHideCheck, delayMs);
    }

    private boolean shouldHide(List<AccessibilityWindowInfo> ws) {
        scanWindows(ws);
        boolean forceShow = !foregroundPkg.isEmpty()
                && PadPrefs.forceShowApps(this).contains(foregroundPkg);
        // 全屏/游戏统一用「状态栏窗口消失或压成 0 高」判定
        boolean fullscreenWanted = (PadPrefs.hideScene(this, 3) || PadPrefs.hideScene(this, 4))
                && winFullscreen() && !forceShow;
        if (!fullscreenWanted) {
            fullscreenHideSince = 0;
            scheduleFullscreenHide(0);
        } else if (fullscreenHideSince == 0) {
            long now = SystemClock.uptimeMillis();
            int delaySec = PadPrefs.fullscreenHideDelaySec(this);
            fullscreenHideSince = skipFullscreenGraceOnce && delaySec > 0
                    ? now - delaySec * 1000L : now;
        }

        if (screenOff && PadPrefs.hideScene(this, 0)) return true;
        if (keyguardLocked() && PadPrefs.hideScene(this, 0)) return true;
        // 现有「应用名单」的单独隐藏保持最高优先级；额外显示白名单不覆盖它。
        if (PadPrefs.hideScene(this, 5)) {
            java.util.Set<String> listed = PadPrefs.hiddenApps(this);
            if (PadPrefs.appListWhitelist(this)) {
                // 白名单：只显示名单内应用。桌面/系统界面/自己的设置页不参与判定。
                if (!foregroundPkg.isEmpty()
                        && !foregroundPkg.equals(getPackageName())
                        && !"com.android.systemui".equals(foregroundPkg)
                        && !listed.contains(foregroundPkg)) return true;
            } else if (listed.contains(foregroundPkg)) {
                return true;
            }
        }
        // 额外显示白名单：跳过输入法/通知栏/全屏视频/游戏这些场景隐藏。
        if (forceShow) return false;
        if (shadeOpen && PadPrefs.hideScene(this, 2)) return true;
        if (PadPrefs.hideScene(this, 1) && winIme) return true;

        if (fullscreenWanted) {
            int delaySec = PadPrefs.fullscreenHideDelaySec(this);
            if (delaySec <= 0) return true;
            long now = SystemClock.uptimeMillis();
            long remain = fullscreenHideSince + delaySec * 1000L - now;
            if (remain > 0) {
                scheduleFullscreenHide(remain);
                return false;
            }
            return true;
        }
        return false;
    }

    private String reasons() {
        return "off=" + screenOff + " shade=" + shadeOpen + " ime=" + winIme
                + " bar=" + winSystemBar + " fg=" + foregroundPkg
                ;
    }

    private boolean keyguardLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }
    private final Rect bounds = new Rect();
    private boolean winShade, winIme, winSystemBar;
    /** 输入法窗口顶边（物理像素）。只有悬浮板与它实际重叠时才会避让。 */
    private int imeTop;
    /** 当前是自动避让到输入法上方；关闭键盘后要回到 imeSaved 的位置。 */
    private boolean imeDocked;
    private int imeSavedX, imeSavedY;
    private void scanWindows(List<AccessibilityWindowInfo> ws) {
        int h = screenH();
        boolean shade = false, ime = false, bar = false;
        int itop = h;
        for (AccessibilityWindowInfo w : ws) {
            if (w == null) continue;
            int t = w.getType();
            if (t != AccessibilityWindowInfo.TYPE_SYSTEM && t != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
            w.getBoundsInScreen(bounds);
            if (t == AccessibilityWindowInfo.TYPE_SYSTEM) {
                if (bounds.height() > 0) bar = true;
                if (bounds.height() > h*0.6f) shade = true;
            } else if (bounds.height() > h*0.05f) {
                ime = true;
                itop = Math.min(itop, bounds.top);
            }
        }
        winShade = shade; winIme = ime; winSystemBar = bar;
        imeTop = ime ? itop : h;
    }
    /** 状态栏窗口消失/压成 0 高 → 全屏。 */
    private boolean winFullscreen() { return !winSystemBar; }

    private List<AccessibilityWindowInfo> safeWindows() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            return ws != null ? ws : Collections.emptyList();
        } catch (Exception e) { return Collections.emptyList(); }
    }

    // ------------------------------------------------------------------- 板手势
    private boolean padDragging;
    private int padDragStartX, padDragStartY;
    private static final float COLLAPSED_SCALE = 0.7071f;
    private static final int COLLAPSED_ALPHA = 35;

    /**
     * 在光标处单击。physical=true 是用户手点，会开启「点击后立即按住拖动」的短窗口；
     * 移动后静止自动单击不开启该窗口，避免下一次轻点被当成按压而震动/双击失效。
     */
    private void performCursorClick(boolean physical) {
        if (systemObstructed || boardHidden) return;
        if (collapsed) {
            // 闲置收起后，点一下小摇杆即展开唤回；不把这一下注入到下层应用。
            if (physical) {
                setCollapsed(false, true);
                scheduleIdleHide();
            }
            return;
        }
        showCursor();
        dispatchTap(cursorX, cursorY, 60);
        if (physical) {
            // 给「点击后立即按住拖动」留一个很短的衔接窗口。
            lastTapAt = SystemClock.uptimeMillis();
        } else {
            lastTapAt = 0;
        }
        Logs.w(this, "svc", (physical ? "click at " : "dwell click at ")
                + Math.round(cursorX) + "," + Math.round(cursorY));
        scheduleIdleHide();
    }

    private final PadView.Listener padListener = new PadView.Listener() {
        @Override public void onPadDragStart() {
            // 进入挪板态（任意位置按住解锁）
            padDragging = false;
            Logs.w(PadAccessibilityService.this, "svc", "pad drag start");
        }

        @Override public long pressDelayMs() {
            long configured = PadPrefs.holdDragDelayMs(PadAccessibilityService.this);
            // 直连注入按用户设置；无障碍回退必须等系统长按成立，至少 420ms。
            return InjectorClient.ready() ? configured : Math.max(420L, configured);
        }

        @Override public boolean shouldImmediatePress() {
            if (!PadPrefs.tapDrag(PadAccessibilityService.this)) return false;
            long now = SystemClock.uptimeMillis();
            boolean yes = lastTapAt > 0 && now - lastTapAt <= 500L
                    && !systemObstructed && !boardHidden;
            if (lastTapAt > 0) lastTapAt = 0;
            if (yes) Logs.w(PadAccessibilityService.this, "svc",
                    "tap-drag pending at " + Math.round(cursorX) + ","
                            + Math.round(cursorY));
            return yes;
        }

        @Override public void onTouchDown() {
            gestureActive = true;
            cursorSpeedFilteredDp = 0f;
            pressSpeedFilteredDp = 0f;
            resetCursorEdgePush(true);
            resetEdgeScroll();
            flickMode = false;
            gestureStartCursorX = cursorX;
            gestureStartCursorY = cursorY;
            startRawTouchTracking();
            handler.removeCallbacks(idleHide);
        }

        @Override public void onCursorShow() {
            if (!systemObstructed && !boardHidden) showCursor();
        }

        @Override public void onTouchUp() {
            PadAccessibilityService.this.finishCursorTouch();
        }

        @Override public void onTouchCanceled() {
            if (layoutExploreActive && layoutExploreThreeFinger
                    && rawTrackingWanted && !injecting && !pressing) {
                // 三指布局手势的 pilfer 会取消板窗口的触摸；物理手指仍在板上，
                // 原始触摸会继续告诉我们何时真正抬手，期间保持布局探索。
                return;
            }
            PadAccessibilityService.this.finishCursorTouch();
        }

        @Override public void onIdle() {
            // 60s 兜底（真正按 hide_sec 由 scheduleIdleHide 负责）
            hideBoard("idle fallback");
        }
        @Override public void onMove(float dx, float dy, float speedDp) {
            if (systemObstructed || boardHidden) return;
            if (moveCount++ % 25 == 0 && Logs.isEnabled(PadAccessibilityService.this)) {
                Logs.w(PadAccessibilityService.this, "svc", "move d=" + (int)dx+","+(int)dy);
            }
            float k = PadPrefs.speed(PadAccessibilityService.this);
            if (injecting || pressing) {
                // 按住拖动：先做一点速度平滑，再让滑动越快移动越远。
                if (pressSpeedFilteredDp <= 0f) {
                    pressSpeedFilteredDp = Math.max(0f, speedDp);
                } else {
                    pressSpeedFilteredDp += (Math.max(0f, speedDp) - pressSpeedFilteredDp) * 0.3f;
                }
                float pressRef = Math.max(220f, PadPrefs.flickVelDp(PadAccessibilityService.this) * 0.5f);
                k *= PadPrefs.holdDragSpeedPct(PadAccessibilityService.this) / 100f;
                k *= gestureSpeedGain(pressSpeedFilteredDp, pressRef);
            } else {
                // 普通推光标：手指越慢，光标倍率越低，便于精细定位。
                float rawSpeed = Math.max(0f, speedDp);
                if (cursorSpeedFilteredDp <= 0f) cursorSpeedFilteredDp = rawSpeed;
                else cursorSpeedFilteredDp += (rawSpeed - cursorSpeedFilteredDp) * 0.35f;
                k *= cursorPrecisionGain(cursorSpeedFilteredDp);
            }
            float stepX = dx * k, stepY = dy * k;
            if (injecting) {
                pressInjectX += stepX;
                pressInjectY += stepY;
            }
            cursorX += stepX; cursorY += stepY;
            clampCursor();
            if (!injecting && !pressing) updateCursorEdgeExplore(stepX, stepY);
            // 直连拖动期间系统自己画拖拽影子，光标不抢戏。
            if (injecting) {
                injectMove();
                updateEdgeScroll();
            } else if (!flickMode) showCursor();
            scheduleIdleHide();
        }
        @Override public void onClick() { performCursorClick(true); }
        @Override public void onDwellClick() { performCursorClick(false); }
        @Override public void onPressStart() {
            if (systemObstructed || boardHidden) return;
            pressSpeedFilteredDp = 0f;
            pressStartCursorX = cursorX;
            pressStartCursorY = cursorY;
            pressCursorSaved = true;
            pressInjectX = cursorX;
            pressInjectY = cursorY;
            resetCursorEdgePush(true);
            resetEdgeScroll();
            showCursor();
            if (PadPrefs.pressDrag(PadAccessibilityService.this) && InjectorClient.ready()) {
                // 上游 v2.0.0：真 DOWN，随后每帧 MOVE，松手才 UP。
                injecting = true;
                lastInjectMove = 0;
                if (!rawTrackingWanted) startRawTouchTracking();
                // 注入的“手指”就落在光标上；自身板窗口必须暂时不接触摸，
                // 否则事件会被自己吃掉（也会形成光标甩飞的正反馈）。
                beginPressUntouchable();
                haptic();
                hideCursorNow();
                InjectorClient.touch(android.view.MotionEvent.ACTION_DOWN, cursorX, cursorY);
                Logs.w(PadAccessibilityService.this, "svc", "press down (direct) at "
                        + Math.round(cursorX) + "," + Math.round(cursorY));
                scheduleIdleHide();
                return;
            }
            startPress();
        }

        @Override public void onPressEnd() {
            if (injecting) {
                releaseInject();
                restorePressCursor();
                showCursor();
                scheduleIdleHide();
                return;
            }
            endPress();
            restorePressCursor();
            scheduleIdleHide();
        }

        @Override public void onPressCancel() {
            if (injecting && rawTrackingWanted && rawHaveSample) {
                // 分隔条拖拽会让 WMSHELL 接管真实手指并给板窗口发 CANCEL。
                // 注入指针已经是独立 pointerId=1，真实手指后续位置由根助手
                // 从 evdev 提供给服务；不能在这里按普通取消立刻抬起注入指针。
                rawInjected = true;
                return;
            }
            onPressEnd();
        }

        @Override public void onQuickSwipe(float dx, float dy, float speedDp) {
            if (systemObstructed || boardHidden) return;
            Logs.w(PadAccessibilityService.this, "svc", "quick swipe dir="
                    + String.format(java.util.Locale.US, "%.2f,%.2f", dx, dy)
                    + " speed=" + Math.round(speedDp));
            flickMode = true;
            hideCursorNow();
            // 快速滑动期间光标可能已跟着手指挪动；动作必须从“触发这次手势前的光标位置”开始，
            // 否则默认“结束后回起点”时，用户会看到动作发生在别处。抬手时先把它藏回去。
            cursorX = gestureStartCursorX;
            cursorY = gestureStartCursorY;
            positionCursor();
            dispatchQuickSwipe(dx, dy, speedDp);
            scheduleIdleHide();
        }

        @Override public void onPadDrag(float tdx, float tdy) {
            if (padLp == null) return;
            if (!padDragging) {
                padDragging = true;
                padDragStartX = padLp.x; padDragStartY = padLp.y;
            }
            padLp.x = padDragStartX + (int) tdx;
            padLp.y = padDragStartY + (int) tdy;
            clampPad(false);
        }
        @Override public void onPadDragEnd() {
            if (padLp == null) {
                padDragging = false;
                adjustForIme();
                return;
            }
            boolean moved = padDragging
                    && Math.hypot(padLp.x - padDragStartX, padLp.y - padDragStartY) >= dp(2f);
            if (moved) {
                clampPad(true);
                if (imeDocked) {
                    // 只有真正拖动了板，才把新位置作为键盘收起后的落点。
                    imeSavedX = padLp.x;
                    imeSavedY = padLp.y;
                }
            } else if (padDragging) {
                // 长按成立后手指只抖了不到 2dp：还原，不算挪板，不写临时位置。
                padLp.x = padDragStartX;
                padLp.y = padDragStartY;
                try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
            }
            padDragging = false;
            adjustForIme();
            Logs.w(PadAccessibilityService.this, "svc",
                    "pad drag end at " + padLp.x + "," + padLp.y + " moved=" + moved);
        }
    };

    // ------------------------------------------------------------------ 手势注入
    private void dispatchTap(float x, float y, long durationMs) {
        Path p = new Path(); p.moveTo(x, y);
        GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, durationMs);
        dispatchWithPassThrough(new GestureDescription.Builder().addStroke(s).build(), null);
    }

    /** 光标是否在悬浮板窗口内。注入的点击会被最上层窗口吃掉，此时需要穿透。 */
    private boolean cursorUnderPad() {
        if (padLp == null || pad == null || pad.getVisibility() != View.VISIBLE) return false;
        return cursorX >= padLp.x && cursorX < padLp.x + padLp.width
                && cursorY >= padLp.y && cursorY < padLp.y + padLp.height;
    }

    private void beginPadPassThrough() {
        injectionPassThroughCount++;
        if (injectionPassThroughCount == 1) {
            setPadTouchable(false);
            Logs.w(this, "svc", "inject gesture through pad at " + Math.round(cursorX)
                    + "," + Math.round(cursorY));
        }
    }

    /** 真按住期间板必须不接新触摸，否则注入的后续 DOWN/MOVE 会被自己吃到。 */
    private void beginPressUntouchable() {
        injectionPassThroughCount++;
        if (injectionPassThroughCount == 1) {
            setPadTouchable(false);
            Logs.w(this, "svc", "press makes pad untouchable");
        }
    }

    private void endPadPassThrough() {
        if (injectionPassThroughCount <= 0) return;
        injectionPassThroughCount--;
        if (injectionPassThroughCount == 0) setPadTouchable(true);
    }

    private void setPadTouchable(boolean touchable) {
        if (padKeyProxy != null && padKeyLp != null) {
            int flags = padKeyLp.flags;
            int next = touchable ? (flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                    : (flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            if (next == flags) return;
            padKeyLp.flags = next;
            try { wm.updateViewLayout(padKeyProxy, padKeyLp); } catch (Exception ignored) { }
            return;
        }
        if (padLp == null || pad == null || collapsed) return;
        int flags = padLp.flags;
        int next = touchable ? (flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                : (flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        if (next == flags) return;
        padLp.flags = next;
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
    }

    /**
     * 用户抬手后触发点击/长按/快速滑动时，如果光标在板下面，注入的触摸会
     * 先命中板本身。这里临时加 FLAG_NOT_TOUCHABLE，让事件落到下层应用，
     * 手势完成或取消后立刻恢复板可触摸。
     */
    private boolean dispatchWithPassThrough(GestureDescription gesture,
                                            GestureResultCallback callback) {
        final boolean through = cursorUnderPad();
        if (!through) return dispatchGesture(gesture, callback, handler);
        beginPadPassThrough();
        GestureResultCallback wrapped = new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription gd) {
                endPadPassThrough();
                if (callback != null) callback.onCompleted(gd);
            }
            @Override public void onCancelled(GestureDescription gd) {
                endPadPassThrough();
                if (callback != null) callback.onCancelled(gd);
            }
        };
        // 窗口触摸标志的更新经 WindowManager 异步到 InputManager；等一小段再注入，
        // 否则手势可能仍被旧的可触摸窗口吃掉。
        handler.postDelayed(() -> {
            boolean ok = dispatchGesture(gesture, wrapped, handler);
            if (!ok) {
                endPadPassThrough();
                if (callback != null) callback.onCancelled(gesture);
            }
        }, 32L);
        return true;
    }
    /** 光标落在板窗口内时，注入手势期间临时让板不拦截触摸。 */
    private int injectionPassThroughCount;
    /** 无障碍回退的按住 stroke 每 40ms 续一段，兼容没有 root 的设备。 */
    private static final long PRESS_TICK_MS = 40;
    private static final long PRESS_STROKE_MS = 200;
    private final Runnable pressTick = new Runnable() {
        @Override public void run() {
            if (!pressing || pressStroke == null) return;
            Path p = new Path();
            p.moveTo(cursorX, cursorY);
            pressStroke = pressStroke.continueStroke(p, 0, PRESS_STROKE_MS, true);
            if (!dispatchGesture(new GestureDescription.Builder().addStroke(pressStroke).build(),
                    null, handler)) {
                pressing = false;
                pressStroke = null;
                return;
            }
            handler.postDelayed(this, PRESS_TICK_MS);
        }
    };

    private void startPress() {
        if (pressing) return;
        Path p = new Path();
        p.moveTo(cursorX, cursorY);
        pressStroke = new GestureDescription.StrokeDescription(p, 0, PRESS_STROKE_MS, true);
        if (!dispatchGesture(new GestureDescription.Builder().addStroke(pressStroke).build(),
                null, handler)) {
            pressStroke = null;
            return;
        }
        pressing = true;
        Logs.w(this, "svc", "press down (a11y fallback) at "
                + Math.round(cursorX) + "," + Math.round(cursorY));
        handler.postDelayed(pressTick, PRESS_TICK_MS);
    }

    private void endPress() {
        if (!pressing || pressStroke == null) return;
        pressing = false;
        handler.removeCallbacks(pressTick);
        Path p = new Path();
        p.moveTo(cursorX, cursorY);
        GestureDescription.StrokeDescription up = pressStroke.continueStroke(p, 0, 1, false);
        dispatchGesture(new GestureDescription.Builder().addStroke(up).build(), null, handler);
        pressStroke = null;
        Logs.w(this, "svc", "press up (a11y fallback)");
    }

    /** 直连注入按下期间把光标移到系统：一帧 MOVE 就是一次采样。 */
    private void injectMove() {
        if (!injecting) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastInjectMove < injectIntervalMs()) return;
        lastInjectMove = now;
        InjectorClient.touch(android.view.MotionEvent.ACTION_MOVE, pressInjectX, pressInjectY);
    }

    /**
     * 板窗口开始接收手指时，让根助手旁听这份原始触摸。
     * 普通推光标和按住拖动都只更新基准坐标；只有板窗口被 WMSHELL 取走触摸、
     * 注入指针已经建立之后才用原始坐标继续驱动注入指针。
     */
    private void startRawTouchTracking() {
        if (!PadPrefs.pressDrag(this) || !InjectorClient.ready()) return;
        stopRawTouchTracking();
        rawSessionId++;
        if (rawSessionId <= 0) rawSessionId = 1;
        rawTrackingWanted = true;
        rawInjected = false;
        rawHaveSample = false;
        rawLastSampleUs = 0L;
        InjectorClient.startRawTracking(ScreenProfile.key(this).startsWith("inner"), rawSessionId);
    }

    private void stopRawTouchTracking() {
        if (!rawTrackingWanted) return;
        rawTrackingWanted = false;
        rawInjected = false;
        rawHaveSample = false;
        rawLastSampleUs = 0L;
        InjectorClient.stopRawTracking();
    }

    /** 板窗口触摸结束（抬手或系统取消）后的统一收尾。 */
    private void finishCursorTouch() {
        gestureActive = false;
        cursorSpeedFilteredDp = 0f;
        pressSpeedFilteredDp = 0f;
        resetCursorEdgePush(true);
        resetEdgeScroll();
        flickMode = false;      // 保持隐藏，等下次手势再决定
        if (!injecting) stopRawTouchTracking();
        // 每次抬手都重新开始闲置计时：取消触摸、误触、没成立的按等等
        // 不产生 onClick/onMove 的路径也不会让“闲置收起”永远不再触发。
        if (attached && !boardHidden) scheduleIdleHide();
        scheduleObstructionCheck();
    }

    /**
     * 根助手从 /dev/input 读到的真实手指事件。WMSHELL 的 InputMonitor.pilferPointers
     * 会取消板窗口的触摸，但注入的 pointerId=1 已经建立分隔条/应用内拖动，继续发送
     * 注入 MOVE 即可；这里只读取事件，不抢占系统触摸分发。
     */
    private void onRawTouch(int session, boolean down, int x, int y, long timeUs) {
        if (!attached) return;
        if (session == 0) {
            rawInjected = false;
            if (layoutExploreActive) {
                finishCursorTouch();
                return;
            }
            if (injecting) {
                releaseInject();
                restorePressCursor();
                showCursor();
                scheduleIdleHide();
            } else {
                stopRawTouchTracking();
            }
            return;
        }
        if (!rawTrackingWanted || session != rawSessionId) return;
        if (!down) {
            rawHaveSample = false;
            if (layoutExploreActive && layoutExploreThreeFinger && !injecting) {
                // 板窗口已被三指手势的 pilfer 取消，真实抬手只能从原始触摸得知。
                finishCursorTouch();
                return;
            }
            if (rawInjected && injecting) {
                rawInjected = false;
                releaseInject();
                restorePressCursor();
                showCursor();
                scheduleIdleHide();
            }
            return;
        }
        if (!rawHaveSample) {
            rawLastX = x;
            rawLastY = y;
            rawLastSampleUs = timeUs;
            rawHaveSample = true;
            return;
        }
        int drx = x - rawLastX;
        int dry = y - rawLastY;
        long dtUs = timeUs > rawLastSampleUs ? timeUs - rawLastSampleUs : 0L;
        rawLastX = x;
        rawLastY = y;
        rawLastSampleUs = timeUs;
        if (!rawInjected || !injecting || (drx == 0 && dry == 0)) return;

        int rotation = 0;
        try { rotation = wm.getDefaultDisplay().getRotation(); } catch (Throwable ignored) { }
        float dx, dy;
        switch (rotation) {
            case 1: dx = dry; dy = -drx; break;       // ROTATION_90
            case 2: dx = -drx; dy = -dry; break;      // ROTATION_180
            case 3: dx = -dry; dy = drx; break;       // ROTATION_270
            default: dx = drx; dy = dry; break;
        }
        dx /= RAW_TOUCH_UNITS_PER_PX;
        dy /= RAW_TOUCH_UNITS_PER_PX;
        float density = getResources().getDisplayMetrics().density;
        float dtMs = dtUs > 0L ? dtUs / 1000f : 16f;
        float speedDp = (float) Math.hypot(dx, dy) / density
                * 1000f / Math.max(1f, dtMs);
        float speed = PadPrefs.cursorSpeedPct(this) / 100f;
        applyRawInjectedMove(dx * speed, dy * speed, speedDp);
    }

    /** 与 PadView 按住移动→onMove 的拖动倍率保持一致；dx/dy 为屏幕像素位移。 */
    private void applyRawInjectedMove(float dx, float dy, float speedDp) {
        if (!injecting) return;
        float k = PadPrefs.speed(this);
        if (pressSpeedFilteredDp <= 0f) {
            pressSpeedFilteredDp = Math.max(0f, speedDp);
        } else {
            pressSpeedFilteredDp += (Math.max(0f, speedDp) - pressSpeedFilteredDp) * 0.3f;
        }
        float pressRef = Math.max(220f, PadPrefs.flickVelDp(this) * 0.5f);
        k *= PadPrefs.holdDragSpeedPct(this) / 100f;
        k *= gestureSpeedGain(pressSpeedFilteredDp, pressRef);
        float stepX = dx * k;
        float stepY = dy * k;
        pressInjectX += stepX;
        pressInjectY += stepY;
        cursorX += stepX;
        cursorY += stepY;
        clampCursor();
        injectMove();
        updateEdgeScroll();
        scheduleIdleHide();
    }

    /** 服务拆窗口/停用时补一条 UP，否则系统会一直以为有手指按着。 */
    private void releaseInject() {
        resetCursorEdgePush(true);
        resetEdgeScroll();
        stopRawTouchTracking();
        if (!injecting) return;
        injecting = false;
        InjectorClient.touch(android.view.MotionEvent.ACTION_UP, pressInjectX, pressInjectY);
        endPadPassThrough();
        Logs.w(this, "svc", "press up (direct) at "
                + Math.round(pressInjectX) + "," + Math.round(pressInjectY));
    }

    /** 拖选结束后把可见指针放回按住前的位置；拖拽事件本身已在终点 UP。 */
    private void restorePressCursor() {
        if (!pressCursorSaved) return;
        pressCursorSaved = false;
        cursorX = pressStartCursorX;
        cursorY = pressStartCursorY;
        positionCursor();
        Logs.w(this, "svc", "press end restore cursor=" + Math.round(cursorX)
                + "," + Math.round(cursorY));
    }

    private long injectIntervalMs() {
        return Math.max(4, 1000L / PadPrefs.injectHz(this));
    }

    private void beginMultiSplitCheck() {
        final int seq = ++multiSplitCheckSeq;
        multiSplitCheckDone = false;
        new Thread(() -> {
            int count = RootBridge.multipleSplitStageCount();
            if (seq == multiSplitCheckSeq) {
                multiSplitStageCount = count;
                multiSplitCheckDone = true;
                Logs.w(this, "svc", "multiSplit stages=" + count);
                handler.post(this::maybeStartLayoutExploreFromHold);
            }
        }, "mtp-msplit").start();
    }

    /**
     * 普通推光标到左右边缘后，手指继续朝边缘推或停在边缘按住都会触发多分屏布局探索。
     * 顶边/底边、反方向拉动或抬手才会结束；不再要求持续产生 onMove。
     */
    private void updateCursorEdgeExplore(float stepX, float stepY) {
        int w = screenW();
        float margin = CursorView.isPointerStyle(PadPrefs.cursorStyle(this))
                ? 0f : cursorSizePx / 2f;
        boolean atLeft = cursorX <= margin + 0.55f;
        boolean atRight = cursorX >= w - margin - 0.55f;
        int dir = 0;
        if (atLeft && stepX < -0.001f) dir = -1;
        else if (atRight && stepX > 0.001f) dir = 1;
        if (dir == 0) {
            // 顶到边缘后停住不松手时没有新的横向位移；保留已经确认的方向。
            // 只有明显往反方向拉走才结束，避免手指轻微抖动把探索停掉。
            boolean pullingAway = (atLeft && stepX > 0.001f)
                    || (atRight && stepX < -0.001f);
            if (!pullingAway) {
                if (atLeft && cursorEdgePushDir == -1) dir = -1;
                else if (atRight && cursorEdgePushDir == 1) dir = 1;
            }
        }
        if (dir == 0) {
            if (cursorEdgePushDir != 0 || cursorEdgeCheckRequested || layoutExploreActive) {
                resetCursorEdgePush(true);
            }
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (dir != cursorEdgePushDir) {
            cursorEdgePushDir = dir;
            cursorEdgePushSince = now;
            cursorEdgeCheckRequested = false;
            // 改变方向或重新顶边：旧查询和旧布局手势立即失效。
            stopLayoutExplore();
            multiSplitCheckSeq++;
        }
        if (!cursorEdgeCheckRequested) {
            cursorEdgeCheckRequested = true;
            beginMultiSplitCheck();
        }
        maybeStartLayoutExploreFromHold();
        if (!layoutExploreActive) {
            handler.removeCallbacks(cursorEdgeHold);
            handler.postDelayed(cursorEdgeHold, CURSOR_EDGE_PUSH_DELAY_MS);
        }
    }

    private boolean cursorAtEdge(int dir) {
        int w = screenW();
        float margin = CursorView.isPointerStyle(PadPrefs.cursorStyle(this))
                ? 0f : cursorSizePx / 2f;
        return dir < 0 ? cursorX <= margin + 0.55f
                : cursorX >= w - margin - 0.55f;
    }

    /**
     * 光标在边缘、手指仍按在板上时，不要求继续产生 onMove。
     * 查询完成后由 hold 定时器或查询线程回调这里启动布局探索。
     */
    private void maybeStartLayoutExploreFromHold() {
        if (layoutExploreActive || !gestureActive || injecting || pressing) return;
        if (systemObstructed || boardHidden) return;
        if (cursorEdgePushDir == 0 || !cursorAtEdge(cursorEdgePushDir)) return;
        if (!multiSplitCheckDone || multiSplitStageCount < 3) return;
        if (SystemClock.uptimeMillis() - cursorEdgePushSince
                < CURSOR_EDGE_PUSH_DELAY_MS) return;
        startLayoutExplore(cursorEdgePushDir);
    }

    private final Runnable cursorEdgeHold = new Runnable() {
        @Override public void run() {
            if (!gestureActive || injecting || pressing) return;
            if (cursorEdgePushDir == 0) return;
            if (!cursorAtEdge(cursorEdgePushDir)) {
                resetCursorEdgePush(true);
                return;
            }
            if (!multiSplitCheckDone) {
                handler.postDelayed(this, 50L);
                return;
            }
            if (multiSplitStageCount < 3) {
                resetCursorEdgePush(true);
                return;
            }
            maybeStartLayoutExploreFromHold();
        }
    };

    private void resetCursorEdgePush(boolean stopExplore) {
        cursorEdgePushDir = 0;
        cursorEdgePushSince = 0L;
        cursorEdgeCheckRequested = false;
        handler.removeCallbacks(cursorEdgeHold);
        multiSplitCheckSeq++;
        if (stopExplore) stopLayoutExplore();
    }

    /** 可见光标到达屏幕边缘时，准备沿该方向继续注入拖动。 */
    private void updateEdgeScroll() {
        if (!injecting || !PadPrefs.edgeScrollEnabled(this)) {
            resetEdgeScroll();
            return;
        }
        int w = screenW(), h = screenH();
        float margin = CursorView.isPointerStyle(PadPrefs.cursorStyle(this))
                ? 0f : cursorSizePx / 2f;
        boolean left = cursorX <= margin + 0.55f;
        boolean right = cursorX >= w - margin - 0.55f;
        boolean top = cursorY <= margin + 0.55f;
        boolean bottom = cursorY >= h - margin - 0.55f;
        if (!left && !right && !top && !bottom) {
            resetEdgeScroll();
            return;
        }
        float dx = left ? -1f : right ? 1f : 0f;
        float dy = top ? -1f : bottom ? 1f : 0f;
        float len = (float) Math.hypot(dx, dy);
        edgeScrollDirX = dx / len;
        edgeScrollDirY = dy / len;
        if (!edgeScrollActive) {
            edgeScrollActive = true;
            edgeScrollRuntimeArmed = false;
            edgeScrollReadyAt = SystemClock.uptimeMillis() + EDGE_SCROLL_START_DELAY_MS;
            edgeScrollLastFrameNs = 0L;
            edgeScrollSpeedPxPerSec = dp(EDGE_SCROLL_SPEED_DP)
                    * PadPrefs.swipeSensitivityPct(this) / 100f;
            Choreographer.getInstance().removeFrameCallback(edgeScrollFrame);
            Choreographer.getInstance().postFrameCallback(edgeScrollFrame);
            Logs.w(this, "svc", "edge scroll arm dir=" + edgeScrollDirX + ","
                    + edgeScrollDirY);
        }
    }

    private boolean edgeScrollRuntimeArmed;

    private void resetEdgeScroll() {
        boolean was = edgeScrollActive;
        edgeScrollActive = false;
        edgeScrollRuntimeArmed = false;
        edgeScrollDirX = 0f;
        edgeScrollDirY = 0f;
        edgeScrollLastFrameNs = 0L;
        Choreographer.getInstance().removeFrameCallback(edgeScrollFrame);
        if (was) Logs.w(this, "svc", "edge scroll stop");
    }

    /**
     * 跟随本机 VSYNC 逐帧推进，而不是固定 16ms 定时器；屏幕 60/120Hz 时
     * 注入频率会自动匹配当前刷新率，帧时间差用来计算这一帧的位移。
     */
    private final Choreographer.FrameCallback edgeScrollFrame = new Choreographer.FrameCallback() {
        @Override public void doFrame(long frameTimeNanos) {
            if (!edgeScrollActive) return;
            if (!injecting || !attached || boardHidden || systemObstructed
                    || !PadPrefs.edgeScrollEnabled(PadAccessibilityService.this)) {
                resetEdgeScroll();
                return;
            }
            long nowMs = SystemClock.uptimeMillis();
            if (nowMs < edgeScrollReadyAt) {
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            if (!edgeScrollRuntimeArmed) {
                edgeScrollRuntimeArmed = true;
                edgeScrollLastFrameNs = frameTimeNanos;
                Logs.w(PadAccessibilityService.this, "svc", "edge scroll start dir="
                        + edgeScrollDirX + "," + edgeScrollDirY);
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            long dtNs = frameTimeNanos - edgeScrollLastFrameNs;
            edgeScrollLastFrameNs = frameTimeNanos;
            if (dtNs <= 0L) {
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            // 偶发卡顿时不用把积压时间一次性灌入，避免页面猛跳。
            float dt = Math.max(0.001f, Math.min(0.050f, dtNs / 1000000000f));
            float step = edgeScrollSpeedPxPerSec * dt;
            pressInjectX += edgeScrollDirX * step;
            pressInjectY += edgeScrollDirY * step;
            InjectorClient.touch(android.view.MotionEvent.ACTION_MOVE,
                    pressInjectX, pressInjectY);
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /**
     * 光标顶在屏幕边缘并按住后进入布局探索。
     *
     * 只有 3 个活跃 stage 时没有离屏 stage，WMSHELL 的
     * moveOffscreenStageToScreen 会直接拒绝；这时模拟系统三指横滑，
     * 让整个布局平移（与用户手动三指一致）。超过 3 个 stage 时仍走
     * WMSHELL 的单步离屏移动，避免物理手指干扰。
     */
    private void startLayoutExplore(int edgeDir) {
        if (layoutExploreActive) return;
        layoutExploreActive = true;
        layoutExploreStepRunning = false;
        layoutExploreGestureRunning = false;
        layoutExploreBlocked = false;
        layoutExploreStepCount = 0;
        layoutExploreSwipeCount = 0;
        layoutExploreSeq++;
        handler.removeCallbacks(layoutExploreNext);
        if (multiSplitStageCount > 3) {
            layoutExploreThreeFinger = false;
            // 左边缘继续向左：布局向右移动，从左侧拉入离屏 stage。
            layoutExploreMoveDir = edgeDir < 0 ? 1f : -1f;
            handler.postDelayed(layoutExploreNext, 20L);
            Logs.w(this, "svc", "layout explore start shell moveDir="
                    + layoutExploreMoveDir);
        } else {
            layoutExploreThreeFinger = true;
            // 左边缘继续向左：三指向右滑，布局向右平移。
            layoutExploreSwipeDir = edgeDir < 0 ? 1f : -1f;
            handler.postDelayed(layoutExploreNext, 80L);
            Logs.w(this, "svc", "layout explore start three-finger swipeDir="
                    + layoutExploreSwipeDir);
        }
    }

    private final Runnable layoutExploreNext = new Runnable() {
        @Override public void run() {
            if (!layoutExploreActive) return;
            if (layoutExploreThreeFinger) dispatchLayoutExploreSwipe(layoutExploreSeq);
            else requestLayoutExploreStep();
        }
    };

    /** 多分屏探索速度：100% 是旧基准，数值越小每一步越慢。 */
    private long layoutExploreDelay(long baseMs) {
        int pct = PadPrefs.multiSplitExploreSpeedPct(this);
        return Math.max(40L, Math.round(baseMs * 100f / Math.max(30, pct)));
    }

    private void requestLayoutExploreStep() {
        if (!layoutExploreActive || layoutExploreThreeFinger || layoutExploreBlocked
                || layoutExploreStepRunning) return;
        layoutExploreStepRunning = true;
        final int seq = layoutExploreSeq;
        final boolean leftSide = layoutExploreMoveDir > 0f;
        new Thread(() -> {
            int index = RootBridge.multipleSplitOffscreenIndex(leftSide);
            boolean moved = index >= 0 && RootBridge.moveMultipleSplitStage(index);
            handler.post(() -> {
                if (!layoutExploreActive || seq != layoutExploreSeq) return;
                layoutExploreStepRunning = false;
                if (!moved) {
                    layoutExploreBlocked = true;
                    Logs.w(this, "svc", "layout explore no offscreen stage side="
                            + (leftSide ? "left" : "right") + " index=" + index);
                    return;
                }
                if (++layoutExploreStepCount >= LAYOUT_EXPLORE_MAX_STEPS) {
                    layoutExploreBlocked = true;
                    return;
                }
                handler.removeCallbacks(layoutExploreNext);
                handler.postDelayed(layoutExploreNext, layoutExploreDelay(LAYOUT_EXPLORE_STEP_MS));
            });
        }, "mtp-msplit-step").start();
    }

    /** 模拟系统三指横滑；物理手指仍按在板上时，由原始触摸负责判断何时真正抬手。 */
    private void dispatchLayoutExploreSwipe(final int seq) {
        if (!layoutExploreActive || !layoutExploreThreeFinger || seq != layoutExploreSeq
                || layoutExploreGestureRunning || layoutExploreBlocked || !attached) return;
        float w = screenW(), h = screenH();
        if (w <= 0f || h <= 0f) return;
        float dir = layoutExploreSwipeDir;
        float startX = dir > 0f ? w * 0.35f : w * 0.65f;
        float travel = dir * w * 0.30f;
        float spread = w * 0.08f;
        float[] xs = {startX - spread, startX, startX + spread};
        float[] ys = {h * 0.45f, h * 0.50f, h * 0.55f};
        GestureDescription.Builder builder = new GestureDescription.Builder();
        for (int i = 0; i < 3; i++) {
            Path p = new Path();
            p.moveTo(xs[i], ys[i]);
            p.lineTo(xs[i] + travel, ys[i]);
            builder.addStroke(new GestureDescription.StrokeDescription(
                    p, 0L, layoutExploreDelay(LAYOUT_EXPLORE_SWIPE_MS)));
        }
        layoutExploreGestureRunning = true;
        GestureResultCallback callback = new GestureResultCallback() {
            private void finish(boolean cancelled) {
                layoutExploreGestureRunning = false;
                if (!layoutExploreActive || seq != layoutExploreSeq
                        || !layoutExploreThreeFinger) return;
                if (++layoutExploreSwipeCount >= LAYOUT_EXPLORE_MAX_SWIPES) {
                    layoutExploreBlocked = true;
                    Logs.w(PadAccessibilityService.this, "svc",
                            "layout explore three-finger limit");
                    return;
                }
                handler.removeCallbacks(layoutExploreNext);
                handler.postDelayed(layoutExploreNext,
                        cancelled ? 160L
                                : layoutExploreDelay(LAYOUT_EXPLORE_GAP_MS));
            }
            @Override public void onCompleted(GestureDescription gesture) { finish(false); }
            @Override public void onCancelled(GestureDescription gesture) { finish(true); }
        };
        if (!dispatchGesture(builder.build(), callback, handler)) {
            layoutExploreGestureRunning = false;
            if (++layoutExploreSwipeCount < LAYOUT_EXPLORE_MAX_SWIPES) {
                handler.postDelayed(layoutExploreNext, 220L);
            } else {
                layoutExploreBlocked = true;
            }
        }
    }

    private void stopLayoutExplore() {
        if (!layoutExploreActive) return;
        layoutExploreActive = false;
        layoutExploreThreeFinger = false;
        layoutExploreSeq++;
        layoutExploreStepRunning = false;
        layoutExploreGestureRunning = false;
        layoutExploreBlocked = false;
        handler.removeCallbacks(layoutExploreNext);
        Logs.w(this, "svc", "layout explore stop");
    }

    private void haptic() {
        try {
            android.os.Vibrator v = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 29) {
                v.vibrate(android.os.VibrationEffect.createPredefined(
                        android.os.VibrationEffect.EFFECT_CLICK));
            } else {
                v.vibrate(android.os.VibrationEffect.createOneShot(
                        12, android.os.VibrationEffect.DEFAULT_AMPLITUDE));
            }
        } catch (Exception ignored) { }
    }

    /** 进入可拖动状态时的反馈，和 PadView 长按解锁的 45ms 振动保持一致。 */
    private void dragReadyHaptic() {
        try {
            android.os.Vibrator v = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(android.os.VibrationEffect.createOneShot(45,
                        android.os.VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(45);
            }
        } catch (Exception ignored) { }
    }

    /**
     * 速度→输出倍率。1 倍速（referenceDp）在灵敏度 100% 时保持基础值；
     * 越快越远/力越大，灵敏度整体放大或缩小这个效果。
     */
    private float gestureSpeedGain(float speedDp, float referenceDp) {
        float ratio = Math.max(0.5f, Math.min(2.5f,
                speedDp / Math.max(1f, referenceDp)));
        float sensitivity = PadPrefs.swipeSensitivityPct(this) / 100f;
        float speedCurve = 1f + (ratio - 1f) * 0.5f;
        return Math.max(0.45f, Math.min(2.2f, speedCurve * sensitivity));
    }

    /**
     * 快速滑动距离倍率：平均速度 = 触控板上的位移 / 实际扫动时间。
     * 以 650dp/s 为基准：越快越远，滑动灵敏度整体放大。
     * 时间越短、同一段扫动距离产生的平均速度越高。
     */
    private float quickSwipeGain(float avgSpeedDp) {
        float ratio = avgSpeedDp / 650f;
        float sensitivity = PadPrefs.swipeSensitivityPct(this) / 100f;
        return Math.max(0.35f, Math.min(4.0f, ratio * sensitivity));
    }

    /** 慢速精细移动：40dp/s 以下降到 32%，200dp/s 以上恢复全速，中间平滑过渡。 */
    private float cursorPrecisionGain(float speedDp) {
        final float slow = 40f, fast = 200f, minGain = 0.32f;
        if (speedDp <= slow) return minGain;
        if (speedDp >= fast) return 1f;
        float t = (speedDp - slow) / (fast - slow);
        t = t * t * (3f - 2f * t);
        return minGain + (1f - minGain) * t;
    }

    /**
     * 快速滑动：从当前光标位置出发，沿 8 方向向量注入直线滑动。
     *
     * 左右/上下分别取基础距离、触发速度和注入速度百分比；
     * 实际距离仍会按本次扫动速度与滑动灵敏度缩放。
     * 轨迹不整体平移（旧版绕光标中点），因为用户要求“在光标显示的位置触发”。
     * 贴边时只截短到屏幕内，避免 dispatchGesture 因越界被系统取消。
     */
    private void dispatchQuickSwipe(float ux, float uy, float speedDp) {
        final float startX = cursorX, startY = cursorY;
        int w = screenW(), h = screenH();
        float margin = dp(2);
        boolean horizontal = Math.abs(ux) >= Math.abs(uy);
        int baseDistanceDp = horizontal
                ? PadPrefs.quickSwipeDistanceHorizontalDp(this)
                : PadPrefs.quickSwipeDistanceVerticalDp(this);
        int speedPct = horizontal ? PadPrefs.quickSwipeSpeedHorizontalPct(this)
                : PadPrefs.quickSwipeSpeedVerticalPct(this);
        float speedGain = quickSwipeGain(speedDp);
        float maxLen = dp(baseDistanceDp) * speedGain;
        float allowed = maxLen;
        if (ux > 0.0001f) allowed = Math.min(allowed, (w - margin - startX) / ux);
        if (ux < -0.0001f) allowed = Math.min(allowed, (startX - margin) / -ux);
        if (uy > 0.0001f) allowed = Math.min(allowed, (h - margin - startY) / uy);
        if (uy < -0.0001f) allowed = Math.min(allowed, (startY - margin) / -uy);
        allowed = Math.max(0f, allowed);
        final float endX = startX + ux * allowed;
        final float endY = startY + uy * allowed;
        final float gestureLen = allowed;
        // 默认 100% 速度对应旧版力度 3（364ms）；旧版力度值已在读取新速度设置时迁移。
        long baseDuration = 364L;
        float speedScale = speedPct / 100f;
        long duration = Math.max(50L, Math.min(1500L,
                Math.round(baseDuration
                        / Math.max(0.1f, speedGain * speedScale))));
        Logs.w(this, "svc", "quick swipe inject start=" + Math.round(startX) + ","
                + Math.round(startY) + " end=" + Math.round(endX) + ","
                + Math.round(endY) + " len=" + Math.round(gestureLen) + "px speed="
                + Math.round(speedDp) + " axis=" + (horizontal ? "h" : "v")
                + " baseDp=" + baseDistanceDp + " speedPct=" + speedPct
                + " gain=" + String.format(java.util.Locale.US, "%.2f", speedGain)
                + " duration=" + duration);

        if (gestureLen < dp(6)) {
            // 贴边向外滑，没有可注入的空间；仍按用户选项回到/停到目标点（同点）。
            cursorX = startX; cursorY = startY;
            positionCursor();
            endQuickSwipe();
            return;
        }

        Path p = new Path();
        p.moveTo(startX, startY);
        p.lineTo(endX, endY);
        GestureDescription.StrokeDescription s =
                new GestureDescription.StrokeDescription(p, 0, duration);
        boolean ok = dispatchWithPassThrough(
                new GestureDescription.Builder().addStroke(s).build(),
                new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription gd) {
                        finishQuickSwipe(startX, startY, endX, endY);
                    }
                    @Override public void onCancelled(GestureDescription gd) {
                        finishQuickSwipe(startX, startY, endX, endY);
                    }
                });
        if (!ok) finishQuickSwipe(startX, startY, endX, endY);
    }

    /** 滑动结束：按设置把光标放在起点或终点，再恢复可见。 */
    private void finishQuickSwipe(float startX, float startY, float endX, float endY) {
        boolean atEnd = PadPrefs.quickSwipeCursorAtEnd(this);
        cursorX = atEnd ? endX : startX;
        cursorY = atEnd ? endY : startY;
        positionCursor();
        endQuickSwipe();
    }

    /** 快速滑动结束：解除 flickMode，并把光标显示到 finishQuickSwipe 选定的位置。 */
    private void endQuickSwipe() {
        flickMode = false;
        Logs.w(this, "svc", "quick swipe done, cursor at "
                + (int) cursorX + "," + (int) cursorY);
        if (!systemObstructed && !boardHidden) showCursor();
    }

    // -------------------------------------------------------------------- API
    /** 设置页改样式/尺寸/透明度/热区后调用：立即生效。 */
    static void applyEnabled(Context c) {
        PadAccessibilityService s = instance;
        if (s == null) {
            if (PadPrefs.enabled(c)) {
                ensureBound(c);
            } else {
                PadPrefs.clearPendingShow(c);
                PadPrefs.clearTemporaryState(c);
            }
            return;
        }
        if (!PadPrefs.enabled(c)) {
            // 当前屏幕的总开关关闭属于“完全隐藏”：临时拖动位置失效，
            // 下次打开回到当前屏幕状态/该侧录制的位置。闲置靠边收起不走这里。
            PadPrefs.clearPendingShow(c);
            PadPrefs.clearTemporaryState(c);
        }
        // SharedPreferences.apply() 是异步落盘的：立刻 attach 会读到旧值直接 return，
        // 表现就是「开关开了但板没出来」。等一次调度再重建。
        s.handler.post(() -> {
            s.detach();
            s.attach();
        });
    }

    /** 仅按新的贴边等待时长重排闲置计时，不重建窗口、不改变收起位置。 */
    static void rescheduleIdle(Context c) {
        PadAccessibilityService s = instance;
        if (s == null || !s.attached) return;
        s.handler.post(s::scheduleIdleHide);
    }

    /** 位置录制演示页临时暂停/恢复真实悬浮板；不改该屏幕的开关记忆。 */
    static void setRecordingPaused(Context c, boolean paused) {
        PadAccessibilityService s = instance;
        if (s == null) return;
        s.handler.post(() -> {
            if (s.recordingPaused == paused) return;
            s.recordingPaused = paused;
            if (paused) s.detach();
            else if (PadPrefs.enabled(s)) s.attach();
        });
    }
    /** 关掉自动收起时，把已经隐藏的板立刻恢复（对齐上游 v1.8.0 的 expandPad）。 */
    static void expandPad(Context c) {
        PadAccessibilityService s = instance;
        if (s != null && s.attached) s.showBoard();
    }

    /** 设置页拖动「贴边后露出比例」时，让已贴边的板立刻按新比例重排。 */
    static void previewEdgeReveal(Context c) {
        PadAccessibilityService s = instance;
        if (s == null || !s.attached || s.padLp == null || !s.collapsed) return;
        s.handler.post(() -> {
            if (s.padLp == null || !s.collapsed) return;
            s.collapsedPos((int) s.dp(PadPrefs.sizeDp(s)));
            try { s.wm.updateViewLayout(s.pad, s.padLp); } catch (Exception ignored) { }
            s.syncCollapsedTouchProxy();
        });
    }

    /** 关闭直连注入开关时，先补 UP，避免系统一直以为有手指按着。 */
    static void releasePressNow(Context c) {
        PadAccessibilityService s = instance;
        if (s == null) return;
        s.handler.post(() -> {
            if (s.injecting) {
                s.releaseInject();
                s.restorePressCursor();
                s.showCursor();
            } else if (s.pressing) {
                s.endPress();
                s.restorePressCursor();
            }
            s.scheduleIdleHide();
        });
    }

    /** 只刷新屏幕光标；样式、尺寸和透明度改变时立即生效，不重建窗口。 */
    static void refreshCursorAppearance(Context c) {
        PadAccessibilityService s = instance;
        if (s == null || s.cursorDot == null) return;
        int size = Math.max(1, (int) s.dp(PadPrefs.cursorSizeDp(c)));
        if (size != s.cursorSizePx) s.resizeCursor(size);
        s.cursorDot.setCursorStyle(PadPrefs.cursorStyle(c));
        s.cursorDot.setCursorOpacity(PadPrefs.cursorOpacityPercent(c));
        s.clampCursor();
        s.positionCursor();
    }

    /** 光标窗口本身就是绘制尺寸；独立调节时同步改子视图和窗口大小。 */
    private void resizeCursor(int size) {
        if (cursorDot == null || cursorRoot == null || cursorLp == null) return;
        cursorSizePx = size;
        FrameLayout.LayoutParams child = (FrameLayout.LayoutParams) cursorDot.getLayoutParams();
        if (child != null) {
            child.width = size;
            child.height = size;
            cursorDot.setLayoutParams(child);
        }
        cursorLp.width = size;
        cursorLp.height = size;
        try { wm.updateViewLayout(cursorRoot, cursorLp); } catch (Exception ignored) { }
        cursorDot.invalidate();
        clampCursor();
        positionCursor();
    }

    /** 只更新板的外观，不重建所有窗口。 */
    static void refreshAppearance(Context c) {
        PadAccessibilityService s = instance;
        if (s == null || s.pad == null) return;
        s.pad.setAlphaPercent(s.collapsed ? COLLAPSED_ALPHA : PadPrefs.alphaPercent(c));
        s.pad.setStyle(PadPrefs.style(c));
        if (s.collapsed && s.padLp != null) {
            s.collapsedPos((int) s.dp(PadPrefs.sizeDp(s)));
            try { s.wm.updateViewLayout(s.pad, s.padLp); } catch (Exception ignored) { }
        }
        s.clampPad(false);
        s.syncCollapsedTouchProxy();
        s.syncPadKeyProxy();
    }

    static boolean serviceEnabled(Context c) {
        String flat = android.provider.Settings.Secure.getString(c.getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean on = flat != null && flat.contains(c.getPackageName() + "/" + PadAccessibilityService.class.getName());
        return on || instance != null;
    }
}
