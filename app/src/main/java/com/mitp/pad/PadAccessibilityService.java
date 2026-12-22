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
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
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

    private boolean suppressNextTap;
    private boolean systemObstructed;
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

    private float cursorX, cursorY;
    /** 本次板手势落指时的光标位置——瞬间滑动复位要用「手势前原位」，不是滑动后的位置。 */
    private float gestureStartCursorX, gestureStartCursorY;
    /** 本次按住开始时指针位置；按住拖动结束后回到这里（用户要求指针不留在拖拽终点）。 */
    private float pressStartCursorX, pressStartCursorY;
    private boolean pressCursorSaved;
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
        lifeHandler.postDelayed(keepAliveTick, 120_000L);
    }

    private void stopKeepAliveWatchdog() {
        keepAliveWatchStarted = false;
        lifeHandler.removeCallbacks(keepAliveTick);
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration nc) {
        super.onConfigurationChanged(nc);
        rebuildIfResized();
    }

    // ------------------------------------------------------------------ 尺寸
    private int screenW() { return lastW; }
    private int screenH() { return lastH; }

    private int measureW() {
        if (Build.VERSION.SDK_INT >= 30) return wm.getCurrentWindowMetrics().getBounds().width();
        DisplayMetrics dm = new DisplayMetrics(); wm.getDefaultDisplay().getRealMetrics(dm);
        return dm.widthPixels;
    }
    private int measureH() {
        if (Build.VERSION.SDK_INT >= 30) return wm.getCurrentWindowMetrics().getBounds().height();
        DisplayMetrics dm = new DisplayMetrics(); wm.getDefaultDisplay().getRealMetrics(dm);
        return dm.heightPixels;
    }
    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }
    private void rebuild() { Logs.w(this,"svc","rebuild"); detach(); attach(); }
    private void rebuildIfResized() {
        refreshInsets();
        int w = measureW(), h = measureH();
        if (w == lastW && h == lastH) return;
        lastW = w; lastH = h; rebuild();
    }
    /**
     * 缓存导航栏高度。触控板窗口如果压到手势条上，系统会先吃掉边缘触摸，
     * 表现就是“板拖不动 / 长按变系统助手”。所有板的位置都按该 insets 避让。
     */
    private void refreshInsets() {
        int bottom = 0;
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
        systemObstructed = false;
        addCursorWindow();
        addPadWindow();
        attached = true;
        startEvdev();
        Logs.w(this, "svc", "attached: pad=" + (pad != null) + " collapsed=" + collapsed);
        boardHidden = false;
        boolean hadPending = PadPrefs.hasPendingShow(this);
        applyPendingShow();
        if (!hadPending && !PadPrefs.hasTempPosition(this)) {
            placeOnProfile(profile, placementSide(), false);
        }
        scheduleObstructionCheck();
        schedulePoll();
        scheduleIdleHide();
    }

    private void detach() {
        handler.removeCallbacksAndMessages(null);
        if (pressing) endPress();
        releaseInject();
        restorePressCursor();
        removeWin(cursorRoot); cursorRoot = null; cursorDot = null;
        stopEvdev();
        removeWin(pad); pad = null;
        attached = false; systemObstructed = false; padDragging = false;
        imeDocked = false;
    }
    private void removeWin(View v) { if (v != null) { try { wm.removeView(v); } catch (Exception ignored) { } } }

    private void addCursorWindow() {
        cursorRoot = new FrameLayout(this);
        cursorRoot.setClipChildren(false);
        cursorDot = new CursorView(this);
        int size = Math.max((int) dp(10), (int)(dp(PadPrefs.sizeDp(this)) * 0.15f));
        cursorSizePx = size;
        cursorRoot.addView(cursorDot, new FrameLayout.LayoutParams(size, size));
        cursorLp = new WindowManager.LayoutParams(size, size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
        pad.setLockDrag(collapsed);
        int winPx = collapsed ? Math.max(1, Math.round(sizePx * COLLAPSED_SCALE)) : sizePx;
        padLp = new WindowManager.LayoutParams(winPx, winPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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
    }

    private void positionCursor() {
        if (cursorLp == null) return;
        float r = cursorSizePx/2f;
        int x = Math.round(cursorX-r), y = Math.round(cursorY-r);
        if (cursorLp.x == x && cursorLp.y == y) return;
        cursorLp.x = x; cursorLp.y = y;
        if (cursorRoot != null) { try { wm.updateViewLayout(cursorRoot, cursorLp); } catch (Exception ignored) { } }
    }

    /** 光标平滑移动：复位这类跳变用 130ms 减速动画，和板体回弹的手感统一。 */
    private ValueAnimator cursorAnim;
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
    private final Runnable hideCursor = () -> {
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
    };

    /** 板手势进行中：期间一切跨进程判定都要让路，否则滑动必然掉帧。 */
    private boolean gestureActive;
    /** 位置录制演示页在前台时暂时收起真实悬浮板，避免遮挡演示圆。 */
    private boolean recordingPaused;

    /** 本次手势已被判定为翻页：期间不显示光标。 */
    private boolean flickMode;
    private long lastObstructionAt;

    /** 光标渐入：透明度从 0 到 1，避免「啪」地出现。 */
    private void fadeCursorIn() {
        if (cursorRoot == null) return;
        cursorRoot.animate().cancel();
        cursorRoot.setAlpha(0f);
        cursorRoot.animate().alpha(1f).setDuration(140).start();
    }

    private void hideCursorNow() {
        handler.removeCallbacks(hideCursor);
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
    }

    // --------------------------------------------------------- 热区手势/唤醒
    /** 显示板与光标（从隐藏态恢复）。 */
    private void showBoard() {
        if (!attached) return;
        boardHidden = false;
        if (collapsed) setCollapsed(false);
        if (pad != null) pad.setVisibility(systemObstructed ? View.INVISIBLE : View.VISIBLE);
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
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
        scheduleIdleHide();
        Logs.w(this, "svc", "place pad side=" + side + " at " + padLp.x + "," + padLp.y);
    }

    /** 关闭/开启后重建窗口；关闭状态下 attach 会直接返回，等于移除全部悬浮层。 */
    private void reopen() {
        detach();
        attach();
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
        if ("toggle".equals(m) && PadPrefs.enabled(c)) {
            PadPrefs.clearPendingShow(c);
            PadPrefs.clearTemporaryState(c);
            PadPrefs.setEnabled(c, false);
            return;
        }
        // 打开：按当前屏幕状态的录制位置显示，服务连接时 attach 应用。
        PadPrefs.clearTempPosition(c);
        if (side != null) PadPrefs.setLastControlSide(c, side);
        PadPrefs.setPendingShow(c, "", Float.NaN, Float.NaN, Float.NaN);
        PadPrefs.setEnabled(c, true);
        // 如果无障碍已开，系统会自行绑定；若没开且已配置自动授权，尝试拉一下。
        if (!PadAccessibilityService.serviceEnabled(c) && PadPrefs.rootEnabled(c)
                && PadPrefs.rootAutoA11y(c)) {
            new Thread(() -> {
                RootBridge.autoEnableAccessibility(c.getApplicationContext());
                RootBridge.keepAlive(c.getApplicationContext());
            }, "edge-enable-a11y").start();
        }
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
        padLp.y = Math.max((int) dp(80), Math.min(padLp.y, h - box - (int) dp(80)));
    }

    /** 展开 / 收起：只改窗口尺寸与位置，不重建 View（重建会丢状态、偶发消失）。 */
    private void setCollapsed(boolean v) {
        if (collapsed == v) return;
        if (v && padLp != null) {
            padRestoreX = padLp.x;
            padRestoreY = padLp.y;
        }
        collapsed = v;
        if (!attached) return;
        Logs.w(this, "svc", "collapsed=" + v);
        if (pad == null || padLp == null) { addPadWindow(); return; }
        int sizePx = (int) dp(PadPrefs.sizeDp(this));
        if (v) {
            int small = Math.max(1, Math.round(sizePx * COLLAPSED_SCALE));
            padLp.width = small;
            padLp.height = small;
            collapsedPos(sizePx);          // 以展开态中心判断最近侧，按小窗口算露出
            pad.setAlphaPercent(COLLAPSED_ALPHA);
        } else {
            padLp.width = sizePx;
            padLp.height = sizePx;
            padLp.x = padRestoreX != Integer.MIN_VALUE ? padRestoreX : defaultPadX(sizePx);
            padLp.y = padRestoreY != Integer.MIN_VALUE ? padRestoreY : defaultPadY(sizePx);
            pad.setAlphaPercent(PadPrefs.alphaPercent(this));
        }
        pad.setLockDrag(v);
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        clampPad(false);
        if (!v) adjustForIme();
    }

    private void hideBoard(String reason) {
        if (boardHidden) return;
        boardHidden = true;
        Logs.w(this, "svc", "hide board: " + reason);
        if (pad != null) pad.setVisibility(View.INVISIBLE);
        if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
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
            setCollapsed(true);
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
        if (hide != systemObstructed) {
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
    }

    /** 只有实际撞到输入法才往上让；本来就悬在键盘上方时原样不动。 */
    private void adjustForIme() {
        if (!attached || padLp == null || pad == null || collapsed) return;
        int gap = (int) dp(8);
        if (winIme && imeTop > 0) {
            int limit = imeTop - gap;
            if (padLp.y + padLp.height > limit) {
                if (!imeDocked) {
                    imeSavedX = padLp.x;
                    imeSavedY = padLp.y;
                    imeDocked = true;
                }
                int ny = Math.max((int) dp(4), limit - padLp.height);
                if (ny != padLp.y) {
                    padLp.y = ny;
                    try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
                    Logs.w(this, "svc", "ime dock up y=" + ny + " imeTop=" + imeTop);
                }
            }
        } else if (!winIme && imeDocked) {
            imeDocked = false;
            padLp.x = Math.max(0, Math.min(imeSavedX, screenW() - padLp.width));
            padLp.y = Math.max(0, Math.min(imeSavedY, screenH() - padLp.height));
            try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
            clampPad(false);
            Logs.w(this, "svc", "ime closed, restore pad");
        }
    }

    private boolean shouldHide(List<AccessibilityWindowInfo> ws) {
        scanWindows(ws);
        if (screenOff && PadPrefs.hideScene(this, 0)) return true;
        if (keyguardLocked() && PadPrefs.hideScene(this, 0)) return true;
        if (shadeOpen && PadPrefs.hideScene(this, 2)) return true;
        if (PadPrefs.hideScene(this, 1) && winIme) return true;
        // 全屏/游戏统一用「状态栏窗口消失或压成 0 高」判定
        if ((PadPrefs.hideScene(this, 3) || PadPrefs.hideScene(this, 4)) && winFullscreen()) return true;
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

    private final PadView.Listener padListener = new PadView.Listener() {
        @Override public void onPadDragStart() {
            // 进入挪板态（任意位置按住解锁）
            padDragging = false;
            suppressNextTap = false;
            Logs.w(PadAccessibilityService.this, "svc", "pad drag start");
        }

        @Override public long pressDelayMs() {
            // 上游 v2.0.0：有直连注入 220ms，没有则回退到 420ms 的系统手势。
            return InjectorClient.ready() ? 220L : 420L;
        }

        @Override public boolean shouldImmediatePress() {
            if (!PadPrefs.tapDrag(PadAccessibilityService.this)) return false;
            long now = SystemClock.uptimeMillis();
            boolean yes = lastTapAt > 0 && now - lastTapAt <= 500L
                    && !systemObstructed && !boardHidden;
            if (lastTapAt > 0) lastTapAt = 0;
            if (yes) Logs.w(PadAccessibilityService.this, "svc",
                    "tap-drag immediate press at " + Math.round(cursorX) + ","
                            + Math.round(cursorY));
            return yes;
        }

        @Override public void onTouchDown() {
            gestureActive = true;
            flickMode = false;
            gestureStartCursorX = cursorX;
            gestureStartCursorY = cursorY;
            if (collapsed) {
                // 与上游一致：碰到靠边收起的小手柄就立即展开，并吃掉这次唤醒抬手，
                // 避免展开后又在光标处误点一下。
                suppressNextTap = true;
                setCollapsed(false);
            }
            handler.removeCallbacks(idleHide);
        }

        @Override public void onCursorShow() {
            if (!systemObstructed && !boardHidden) showCursor();
        }

        @Override public void onTouchUp() {
            gestureActive = false;
            flickMode = false;      // 保持隐藏，等下次手势再决定
            // 每次抬手都重新开始闲置计时：取消触摸、误触、没成立的按等等
            // 不产生 onClick/onMove 的路径也不会让“闲置收起”永远不再触发。
            if (attached && !boardHidden) scheduleIdleHide();
            scheduleObstructionCheck();
        }

        @Override public void onIdle() {
            // 60s 兜底（真正按 hide_sec 由 scheduleIdleHide 负责）
            hideBoard("idle fallback");
        }
        @Override public void onMove(float dx, float dy) {
            if (systemObstructed || boardHidden) return;
            suppressNextTap = false;
            if (moveCount++ % 25 == 0)
                Logs.w(PadAccessibilityService.this, "svc", "move d=" + (int)dx+","+(int)dy);
            float k = PadPrefs.speed(PadAccessibilityService.this);
            if (injecting || pressing) {
                k *= PadPrefs.holdDragSpeedPct(PadAccessibilityService.this) / 100f;
            }
            cursorX += dx*k; cursorY += dy*k;
            int w = screenW(), h = screenH(); float half = cursorSizePx/2f;
            cursorX = Math.max(half, Math.min(cursorX, w-half));
            cursorY = Math.max(half, Math.min(cursorY, h-half));
            // 直连拖动期间系统自己画拖拽影子，光标不抢戏。
            if (injecting) injectMove();
            else if (!flickMode) showCursor();
            scheduleIdleHide();
        }
        @Override public void onClick() {
            if (suppressNextTap) { suppressNextTap = false; return; }
            if (systemObstructed || boardHidden) return;
            if (collapsed) {
                // 闲置收起后，点一下小摇杆即展开唤回；不把这一下注入到下层应用。
                setCollapsed(false);
                scheduleIdleHide();
                return;
            }
            showCursor();
            dispatchTap(cursorX, cursorY, 60);
            // 给「点击后立即按住拖动」留一个很短的衔接窗口。
            lastTapAt = SystemClock.uptimeMillis();
            Logs.w(PadAccessibilityService.this, "svc", "click at "
                    + Math.round(cursorX) + "," + Math.round(cursorY));
            scheduleIdleHide();
        }
        @Override public void onPressStart() {
            if (systemObstructed || boardHidden) return;
            suppressNextTap = false;
            pressStartCursorX = cursorX;
            pressStartCursorY = cursorY;
            pressCursorSaved = true;
            showCursor();
            if (PadPrefs.pressDrag(PadAccessibilityService.this) && InjectorClient.ready()) {
                // 上游 v2.0.0：真 DOWN，随后每帧 MOVE，松手才 UP。
                injecting = true;
                lastInjectMove = 0;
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

        @Override public void onQuickSwipe(float dx, float dy, float speedDp) {
            if (systemObstructed || boardHidden) return;
            suppressNextTap = false;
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
            dispatchQuickSwipe(dx, dy);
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
            padDragging = false;
            clampPad(true);
            if (imeDocked && padLp != null) {
                // 用户在键盘上方手动挪板后，以新位置作为键盘收起后的落点。
                imeSavedX = padLp.x;
                imeSavedY = padLp.y;
            }
            adjustForIme();
            if (padLp != null) {
                Logs.w(PadAccessibilityService.this, "svc",
                        "pad drag end at " + padLp.x + "," + padLp.y);
            }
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
        if (padLp == null || pad == null) return;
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
        InjectorClient.touch(android.view.MotionEvent.ACTION_MOVE, cursorX, cursorY);
    }

    /** 服务拆窗口/停用时补一条 UP，否则系统会一直以为有手指按着。 */
    private void releaseInject() {
        if (!injecting) return;
        injecting = false;
        InjectorClient.touch(android.view.MotionEvent.ACTION_UP, cursorX, cursorY);
        endPadPassThrough();
        Logs.w(this, "svc", "press up (direct) at "
                + Math.round(cursorX) + "," + Math.round(cursorY));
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

    /**
     * 快速滑动：从当前光标位置出发，沿 8 方向向量注入直线滑动。
     *
     * 距离由 quickSwipeDistanceDp 决定，力度由 quickSwipeStrength 映射到持续时间。
     * 轨迹不整体平移（旧版绕光标中点），因为用户要求“在光标显示的位置触发”。
     * 贴边时只截短到屏幕内，避免 dispatchGesture 因越界被系统取消。
     */
    private void dispatchQuickSwipe(float ux, float uy) {
        final float startX = cursorX, startY = cursorY;
        int w = screenW(), h = screenH();
        float margin = dp(2);
        float maxLen = dp(PadPrefs.quickSwipeDistanceDp(this));
        float allowed = maxLen;
        if (ux > 0.0001f) allowed = Math.min(allowed, (w - margin - startX) / ux);
        if (ux < -0.0001f) allowed = Math.min(allowed, (startX - margin) / -ux);
        if (uy > 0.0001f) allowed = Math.min(allowed, (h - margin - startY) / uy);
        if (uy < -0.0001f) allowed = Math.min(allowed, (startY - margin) / -uy);
        allowed = Math.max(0f, allowed);
        final float endX = startX + ux * allowed;
        final float endY = startY + uy * allowed;
        final float gestureLen = allowed;
        Logs.w(this, "svc", "quick swipe inject start=" + Math.round(startX) + ","
                + Math.round(startY) + " end=" + Math.round(endX) + ","
                + Math.round(endY) + " len=" + Math.round(gestureLen) + "px");

        if (gestureLen < dp(6)) {
            // 贴边向外滑，没有可注入的空间；仍按用户选项回到/停到目标点（同点）。
            cursorX = startX; cursorY = startY;
            positionCursor();
            endQuickSwipe();
            return;
        }

        int strength = PadPrefs.quickSwipeStrength(this);
        long duration = 440 - (strength - 1) * 38L;   // 力度1≈440ms，力度10≈98ms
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
        if (s == null) return;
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
    }

    static boolean serviceEnabled(Context c) {
        String flat = android.provider.Settings.Secure.getString(c.getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean on = flat != null && flat.contains(c.getPackageName() + "/" + PadAccessibilityService.class.getName());
        return on || instance != null;
    }
}
