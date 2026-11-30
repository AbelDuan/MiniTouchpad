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

    private static final long CURSOR_IDLE_HIDE_MS = 3500;
    private static final long OBSTRUCTION_DELAY_MS = 100;
    private static final long POLL_MS = 900;
    /** 手势唤醒后，暂不自动隐藏的时长。 */

    private final Handler handler = new Handler(Looper.getMainLooper());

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
    private EvdevTouch evdev;
    private boolean wakeHoldArmed;
    private boolean wakeFollowing;
    private long wakeDownAt;
    private float wakeDownX, wakeDownY;
    private int padRestoreX = Integer.MIN_VALUE, padRestoreY = Integer.MIN_VALUE;

    private float cursorX, cursorY;
    /** 本次板手势落指时的光标位置——瞬间滑动复位要用「手势前原位」，不是滑动后的位置。 */
    private float gestureStartCursorX, gestureStartCursorY;
    private int cursorSizePx;
    private int moveCount;

    // ------------------------------------------------------------- lifecycles
    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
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
        attach();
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
        detach();
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) { }
        }
        try { unregisterReceiver(receiver); } catch (Exception ignored) { }
        instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() { detach(); instance = null; super.onDestroy(); }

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
    private boolean isUnfolded() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        return Math.min(screenW(), screenH()) / dm.density >= 600f;
    }
    private void rebuild() { Logs.w(this,"svc","rebuild"); detach(); attach(); }
    private void rebuildIfResized() {
        int w = measureW(), h = measureH();
        if (w == lastW && h == lastH) return;
        lastW = w; lastH = h; rebuild();
    }
    private void fitToFullScreen(WindowManager.LayoutParams lp) {
        if (Build.VERSION.SDK_INT >= 30) lp.setFitInsetsTypes(0);
    }

    // --------------------------------------------------------------- 挂载窗口
    private void attach() {
        if (!PadPrefs.enabled(this)) return;
        if (PadPrefs.unfoldedOnly(this) && !isUnfolded()) return;
        if (lastW <= 0 || lastH <= 0) { lastW = measureW(); lastH = measureH(); }
        systemObstructed = false;
        addCursorWindow();
        addPadWindow();
        attached = true;
        startEvdev();
        Logs.w(this, "svc", "attached: pad=" + (pad != null) + " collapsed=" + collapsed);
        boardHidden = false;
        scheduleObstructionCheck();
        schedulePoll();
    }

    private void detach() {
        handler.removeCallbacksAndMessages(null);
        removeWin(cursorRoot); cursorRoot = null; cursorDot = null;
        stopEvdev();
        removeWin(pad); pad = null;
        attached = false; systemObstructed = false; padDragging = false;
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
        pad.setLockDrag(collapsed);
        pad.setListener(padListener);
        int winPx = collapsed ? Math.max(1, Math.round(sizePx * COLLAPSED_SCALE)) : sizePx;
        padLp = new WindowManager.LayoutParams(winPx, winPx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        padLp.gravity = Gravity.TOP | Gravity.START;
        fitToFullScreen(padLp);
        int sx = PadPrefs.padX(this), sy = PadPrefs.padY(this);
        padLp.x = sx != Integer.MIN_VALUE ? sx : defaultPadX(winPx);
        padLp.y = sy != Integer.MIN_VALUE ? sy : defaultPadY(winPx);
        if (collapsed) collapsedPos(sizePx);
        clampPad(false);
        wm.addView(pad, padLp);
    }

    private int defaultPadX(int sizePx) { return screenW() - sizePx - (int) dp(16); }
    private int defaultPadY(int sizePx) { return screenH() - sizePx - (int) dp(48); }

    private void clampPad(boolean persist) {
        if (padLp == null) return;
        int w = screenW(), h = screenH();
        padLp.x = Math.max(0, Math.min(padLp.x, w - padLp.width));
        padLp.y = Math.max(0, Math.min(padLp.y, h - padLp.height - (int) dp(8)));
        if (pad != null) { try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { } }
        if (persist) PadPrefs.setPadPos(this, padLp.x, padLp.y);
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
                screenH() - size - (int) dp(8)));
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
    }

    /**
     * 收起：原位缩成小点。
     *
     * 上游的做法是把窗口推到屏幕边缘外、只露出一截圆弧——但那个窗口仍然吃触摸，
     * 会盖住系统侧边手势的感应区，导致右滑返回失效。这里改成「原地缩小」，
     * 位置不动、尺寸变小，既不挡边缘手势，视觉上也还是个小点。
     */
    private void collapsedPos(int fullPx) {
        if (padLp == null) return;
        int small = Math.max(1, Math.round(fullPx * COLLAPSED_SCALE));
        // 围绕收起前的中心缩放，避免看起来「跳」到别处
        int cx = padLp.x + fullPx / 2;
        int cy = padLp.y + fullPx / 2;
        padLp.x = cx - small / 2;
        padLp.y = cy - small / 2;
        // 仍然钳在屏内，但四周留出手势区，绝不贴边
        int margin = (int) dp(24);
        padLp.x = Math.max(margin, Math.min(padLp.x, screenW() - small - margin));
        padLp.y = Math.max(margin, Math.min(padLp.y, screenH() - small - margin - (int) dp(16)));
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
            collapsedPos(sizePx);          // 以原中心算位置（内部按 scale 换算）
            padLp.width = small;
            padLp.height = small;
            pad.setLockDrag(true);
            pad.setAlphaPercent(COLLAPSED_ALPHA);
        } else {
            padLp.width = sizePx;
            padLp.height = sizePx;
            padLp.x = padRestoreX != Integer.MIN_VALUE ? padRestoreX : defaultPadX(sizePx);
            padLp.y = padRestoreY != Integer.MIN_VALUE ? padRestoreY : defaultPadY(sizePx);
            pad.setLockDrag(false);
            pad.setAlphaPercent(PadPrefs.alphaPercent(this));
        }
        try { wm.updateViewLayout(pad, padLp); } catch (Exception ignored) { }
        if (!v) clampPad(false);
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
        return PadPrefs.autoCollapse(this) && !boardHidden && !systemObstructed;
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
        if (hide == systemObstructed) return;
        systemObstructed = hide;
        Logs.w(this, "svc", "obstruct=" + hide + " " + reasons());
        if (hide) {
            handler.removeCallbacks(hideCursor);
            if (cursorDot != null) cursorDot.setVisibility(View.INVISIBLE);
            if (pad != null) pad.setVisibility(View.INVISIBLE);
        } else if (!boardHidden && pad != null) {
            pad.setVisibility(View.VISIBLE);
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
        if (PadPrefs.hideScene(this, 5) && PadPrefs.hiddenApps(this).contains(foregroundPkg)) return true;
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
    private void scanWindows(List<AccessibilityWindowInfo> ws) {
        int h = screenH();
        boolean shade = false, ime = false, bar = false;
        for (AccessibilityWindowInfo w : ws) {
            if (w == null) continue;
            int t = w.getType();
            if (t != AccessibilityWindowInfo.TYPE_SYSTEM && t != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
            w.getBoundsInScreen(bounds);
            if (t == AccessibilityWindowInfo.TYPE_SYSTEM) {
                if (bounds.height() > 0) bar = true;
                if (bounds.height() > h*0.6f) shade = true;
            } else if (bounds.height() > h*0.05f) ime = true;
        }
        winShade = shade; winIme = ime; winSystemBar = bar;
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
            // 进入挪板态（外圈直拖 or 长按解锁）
            padDragging = false;
            Logs.w(PadAccessibilityService.this, "svc", "pad drag start");
        }

        @Override public void onTouchDown() {
            gestureActive = true;
            flickMode = false;
            gestureStartCursorX = cursorX;
            gestureStartCursorY = cursorY;
            handler.removeCallbacks(idleHide);
        }

        @Override public void onCursorShow() {
            if (!systemObstructed && !boardHidden) showCursor();
        }

        @Override public void onCursorHide() {
            hideCursorNow();
        }

        @Override public void onTouchUp() {
            gestureActive = false;
            if (holdStroke != null) endHold(0f, 0f);
            flickMode = false;      // 保持隐藏，等下次手势再决定
            scheduleObstructionCheck();
        }

        @Override public void onIdle() {
            // 60s 兜底（真正按 hide_sec 由 scheduleIdleHide 负责）
            hideBoard("idle fallback");
        }
        @Override public void onMove(float dx, float dy) {
            if (systemObstructed || boardHidden) return;
            if (moveCount++ % 25 == 0)
                Logs.w(PadAccessibilityService.this, "svc", "move d=" + (int)dx+","+(int)dy);
            float k = PadPrefs.speed(PadAccessibilityService.this);
            cursorX += dx*k; cursorY += dy*k;
            int w = screenW(), h = screenH(); float half = cursorSizePx/2f;
            cursorX = Math.max(half, Math.min(cursorX, w-half));
            cursorY = Math.max(half, Math.min(cursorY, h-half));
            if (!flickMode) showCursor();
            scheduleIdleHide();
        }
        @Override public void onClick() {
            if (suppressNextTap) { suppressNextTap = false; return; }
            if (systemObstructed || boardHidden) return;
            showCursor();
            dispatchTap(cursorX, cursorY, 60);
            scheduleIdleHide();
        }
        @Override public void onLongPress() {
            if (systemObstructed || boardHidden) return;
            dispatchLongPress(cursorX, cursorY);
            scheduleIdleHide();
        }

        @Override public void onLongPressDrag(float dx, float dy) {
            if (systemObstructed || boardHidden) return;
            continueHold(dx, dy);
        }

        @Override public void onFlick(int axis, int sign) {
            if (systemObstructed || boardHidden) return;
            // 只有确认是翻页时才藏光标：拖拽期间光标一直在，用户看得到落点。
            Logs.w(PadAccessibilityService.this, "svc", "flick hide cursor, reset to "
                    + (int) gestureStartCursorX + "," + (int) gestureStartCursorY);
            flickMode = true;
            hideCursorNow();
            // 藏起来之后再复位到手势起点——此刻不可见，所以不会看到跳变；
            // 翻完重新显示时光标仍在原处，下一次拖动自然从这里出发。
            cursorX = gestureStartCursorX;
            cursorY = gestureStartCursorY;
            positionCursor();
            dispatchSwipe(axis, sign, new GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gd) { endFlick(); }
                @Override public void onCancelled(GestureDescription gd) { endFlick(); }
            });
            scheduleIdleHide();
        }

        private void endFlick() {
            // 翻页结束后光标保持隐藏：用户要求「不要再冒出来」，下一次手势开始时再决定。
            flickMode = false;
            Logs.w(PadAccessibilityService.this, "svc", "flick done, cursor stays hidden");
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
        dispatchGesture(new GestureDescription.Builder().addStroke(s).build(), null, handler);
    }
    /** 正在持续的长按 stroke：后续拖动用它续接，相当于「按住不放再拖」。 */
    private GestureDescription.StrokeDescription holdStroke;
    private float holdStartX, holdStartY;

    private void dispatchLongPress(float x, float y) {
        holdStroke = null;
        holdStartX = x;
        holdStartY = y;
        Path p = new Path(); p.moveTo(x, y);
        // willContinue = true：这一笔不结束，系统保持「按住」状态，
        // 后面用 continueStroke 接着画，就能实现长按拖拽（移动图片、选文字）。
        GestureDescription.StrokeDescription s =
                new GestureDescription.StrokeDescription(p, 0, 60, true);
        boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(s).build(), null, handler);
        if (ok) holdStroke = s;
        Logs.w(this, "svc", "long press hold started=" + ok);
    }

    /** 长按后的拖动：把手指位移续接到同一个 stroke 上。 */
    private void continueHold(float dx, float dy) {
        if (holdStroke == null) return;
        Path p = new Path();
        p.moveTo(holdStartX + dx, holdStartY + dy);
        GestureDescription.StrokeDescription s = holdStroke.continueStroke(p, 0, 40, true);
        if (!s.equals(holdStroke) && dispatchGesture(
                new GestureDescription.Builder().addStroke(s).build(), null, handler)) {
            holdStroke = s;
        }
    }

    /** 松手：结束这一笔。 */
    private void endHold(float dx, float dy) {
        if (holdStroke == null) return;
        Path p = new Path();
        p.moveTo(holdStartX + dx, holdStartY + dy);
        GestureDescription.StrokeDescription s = holdStroke.continueStroke(p, 0, 1, false);
        dispatchGesture(new GestureDescription.Builder().addStroke(s).build(), null, handler);
        holdStroke = null;
        Logs.w(this, "svc", "long press hold ended");
    }
    /**
     * 瞬间滑动：在光标处沿手指方向注入直线滑动。
     * 整条轨迹按屏幕边界整体平移，避免贴边时轨迹被截短导致翻页被判成拖拽。
     */
    private void dispatchSwipe(int axis, int sign, GestureResultCallback cb) {
        int w = screenW(), h = screenH();
        float len = Math.min(w, h) * 0.38f;
        float half = len/2f;
        float cx = cursorX, cy = cursorY;
        Path p = new Path();
        if (axis == 0) {
            cx = Math.max(half, Math.min(cx, w-half));
            p.moveTo(cx - sign*half, cy); p.lineTo(cx + sign*half, cy);
        } else {
            cy = Math.max(half, Math.min(cy, h-half));
            p.moveTo(cx, cy - sign*half); p.lineTo(cx, cy + sign*half);
        }
        GestureDescription.StrokeDescription s = new GestureDescription.StrokeDescription(p, 0, 220);
        dispatchGesture(new GestureDescription.Builder().addStroke(s).build(), cb, handler);
    }

    // -------------------------------------------------------------------- API
    /** 设置页改样式/尺寸/透明度/热区后调用：立即生效。 */
    static void applyEnabled(Context c) {
        PadAccessibilityService s = instance;
        if (s == null) return;
        // SharedPreferences.apply() 是异步落盘的：立刻 attach 会读到旧值直接 return，
        // 表现就是「开关开了但板没出来」。等一次调度再重建。
        s.handler.post(() -> {
            s.detach();
            s.attach();
        });
    }
    /** 关掉自动收起时，把已经隐藏的板立刻恢复（对齐上游 v1.8.0 的 expandPad）。 */
    static void expandPad(Context c) {
        PadAccessibilityService s = instance;
        if (s != null && s.attached) s.showBoard();
    }

    /** 只更新板的外观，不重建所有窗口。 */
    static void refreshAppearance(Context c) {
        PadAccessibilityService s = instance;
        if (s == null || s.pad == null) return;
        s.pad.setAlphaPercent(PadPrefs.alphaPercent(c));
        s.pad.setStyle(PadPrefs.style(c));
    }
    static boolean serviceEnabled(Context c) {
        String flat = android.provider.Settings.Secure.getString(c.getContentResolver(),
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean on = flat != null && flat.contains(c.getPackageName() + "/" + PadAccessibilityService.class.getName());
        return on || instance != null;
    }
}
