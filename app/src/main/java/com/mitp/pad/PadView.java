package com.mitp.pad;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 迷你触控板本体：外圈底座 + 内圈摇杆帽，四档 MIUIX 质感。
 *
 * 本版相对上游的重点改造：
 *  1. 长按判定时长由 PadPrefs.longPressMs 决定（250~650ms，默认 380）。
 *  2. 瞬间滑动阈值由 PadPrefs 决定；甩动成功后回调 onFlick，由服务端在页面
 *     滑动完成后把光标复位到滑动前的位置（PadPrefs.cursorRestoreAfterFlick）。
 *  3. 新增「从板边缘甩向屏幕边缘」检测 onEdgeFlingToScreen —— 服务端据此隐藏板。
 *  4. 外圈长按挪板保留（3 秒 + 振动）。
 */
class PadView extends View {

    interface Listener {
        void onMove(float dx, float dy);
        void onClick();
        void onLongPress();
        /** 长按成立后继续拖动：模拟「按住 + 拖动」。dx/dy 为相对按下点的位移。 */
        void onLongPressDrag(float dx, float dy);
        /** axis 0 横 / 1 纵，sign 为注入滑动方向。 */
        void onFlick(int axis, int sign);
        void onPadDragStart();
        void onPadDrag(float totalDx, float totalDy);
        void onPadDragEnd();
        /** 落指。 */
        void onTouchDown();
        /** 抬手/取消：手势结束，服务端恢复被暂停的检测。 */
        void onTouchUp();
        /** 已确认是慢速拖动，允许显示光标。 */
        void onCursorShow();
        /** 落指瞬间先藏光标，避免快速滑动时看到它跟着走。 */
        void onCursorHide();
        void onIdle();
    }

    static final int STYLE_GLASS = 0;
    static final int STYLE_NEUMO = 1;
    static final int STYLE_MATTE = 2;
    static final int STYLE_LINE = 3;

    /** 外圈按住多久进入挪板（3 秒，有振动提示）。 */
    /** 按住板边缘走出这么多 dp 就进入拖板。 */
    private static final float DRAG_START_DP = 3f;
    private static final float SLOP_DP = 3.5f;
    private static final float TAP_SLOP_DP = 20f;
    private static final long TAP_MAX_MS = 280;
    private static final float DRAG_SLOP_DP = 6f;
    /** 内圈（摇杆帽）占比：越小外圈越大。0.38 时外圈占半径外侧 62%，按边缘更容易命中。 */
    private static final float KNOB_RATIO = 0.38f;
    private static final float KNOB_TRAVEL = 0.30f;

    private final java.util.List<Layer> layers = new java.util.ArrayList<>();
    private final Path clip = new Path();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float slop, tapSlop, density;
    private Listener listener;
    private int alphaPercent;
    /** 外圈环的独立透明度（百分比）。 */
    private int ringAlphaPercent = 100;
    private int style;
    private float radius;
    private float knobDx, knobDy;
    private float springFromX, springFromY;
    private static final DecelerateInterpolator DECEL = new DecelerateInterpolator();
    private ValueAnimator spring;
    // 隐藏计时完全由服务端按 hide_sec 负责（含 0=永不隐藏）。
    // PadView 不再自己触发 onIdle —— 否则 60s 兜底会违反「永不隐藏」设置。

    private float downX, downY, lastX, lastY;
    /** 上一帧的时间，用来算瞬时速度。 */
    private long lastMoveTime;
    /** 攒起来的未提交位移（噪声帧不丢，见 MOVE 分支）。 */
    private float pendDx, pendDy;
    /** 本次手势是否已确认「不是快速滑动」，确认后才允许显示光标。 */
    private boolean cursorAllowed;
    /** 本次手势出现过高速帧：不再显示光标，且抬手按翻页处理。 */
    private boolean fastSeen;
    /** 外圈按住/拖动时的高亮笔。 */
    private final Paint edgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** 最近一帧的原始坐标，解锁拖板时用它当基准，避免解锁瞬间板「跳」一下。 */
    private float lastRawX, lastRawY, dragBaseRawX, dragBaseRawY;
    private float downRawX, downRawY;
    private float maxDisp;
    private long downTime;
    private boolean moved, draggingPad, holdArmed;
    private boolean multiFinger;
    private VelocityTracker vt;
    private boolean edgeHoldPending;
    private boolean lockDrag;

    PadView(Context c, int alphaPercent, int style) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        slop = SLOP_DP * density;
        tapSlop = TAP_SLOP_DP * density;
        this.alphaPercent = Math.max(20, Math.min(95, alphaPercent));
        this.ringAlphaPercent = Math.max(0, Math.min(100,
                PadPrefs.ringAlphaPercent(c)));
        this.style = style;
        buildShaders();
    }

    void setListener(Listener l) { listener = l; }
    void setLockDrag(boolean v) { lockDrag = v; }

    /** 外圈独立透明度：0 = 只看得到内圈摇杆帽。 */
    void setRingAlphaPercent(int v) {
        int n = Math.max(0, Math.min(100, v));
        if (n == ringAlphaPercent) return;
        ringAlphaPercent = n;
        buildShaders();
        invalidate();
    }

    void setAlphaPercent(int v) {
        int a = Math.max(20, Math.min(95, v));
        if (a == alphaPercent) return;
        alphaPercent = a;
        buildShaders();
        invalidate();
    }

    void setStyle(int s) {
        if (s == style) return;
        style = s;
        buildShaders();
        invalidate();
    }

    // ---------------------------------------------------------------- 材质
    /**
     * 材质只保留两层：外圈边缘（用于长按拖板）与 摇杆帽。
     * 早期玻璃质感叠了 5 层渐变+高光+内外阴影，透明度怎么调都不干净，
     * 现在两层各自独立可控，外圈可以彻底透明。
     */
    private void buildShaders() {
        radius = Math.min(getWidth(), getHeight()) / 2f;
        if (radius <= 0) return;
        layers.clear();
        knobDx = 0f; knobDy = 0f;      // 重建后手柄必须回到中心
        final float cx = getWidth() / 2f, cy = getHeight() / 2f;
        final float r = radius;
        final float kr = r * KNOB_RATIO;

        float aKnob = alphaPercent / 100f;
        float aRing = ringAlphaPercent / 100f;          // 外圈完全独立：0 = 看不见
        boolean dark = style == STYLE_MATTE;

        // ① 外圈边缘：一条细环，越往外越淡，给「按住边缘拖板」一个明确的可触摸边界
        if (aRing > 0.01f) {
            // 外圈就是「摇杆帽以外」的整个环，宽度 = r - kr，和 onEdgeRing 的判定一致；
            // 这样视觉上的外圈 = 实际能长按拖板的区域，不会出现「中间空一环」。
            float ringW = Math.max(6f, r - kr);
            // 整个环带一点底色，外沿再描一道亮边，范围一眼可见
            ring(cx, cy, kr + ringW / 2f, ringW,
                    dark ? g(255, 255, 255, .22f * aRing) : g(255, 255, 255, .42f * aRing), false);
            ring(cx, cy, r - Math.max(1.5f, r * 0.018f), Math.max(2f, r * 0.036f),
                    dark ? g(255, 255, 255, .40f * aRing) : g(255, 255, 255, .65f * aRing), false);
        }

        // ② 摇杆帽：一层实心圆（轻微径向渐变只为不显得死板）
        if (aKnob > 0.01f) {
            if (dark) {
                fill(cx, cy, kr, kr, true,
                        new int[]{g(96, 100, 112, aKnob), g(58, 62, 72, aKnob)}, new float[]{0f, 1f});
            } else {
                fill(cx, cy, kr, kr, true,
                        new int[]{g(255, 255, 255, aKnob), g(206, 211, 222, aKnob)},
                        new float[]{0f, 1f});
            }
        }
    }

    private static final class Layer {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float cx, cy, radius;
        boolean knob;
    }

    private static int g(int red, int green, int blue, float alpha) {
        float a = Math.max(0f, Math.min(1f, alpha));
        return Color.argb((int) (255 * a + .5f), red, green, blue);
    }

    private void fill(float scx, float scy, float sradius, float maskR, boolean knob,
                      int[] colors, float[] stops) {
        fill(getWidth() / 2f, getHeight() / 2f, maskR, scx, scy, sradius, knob, colors, stops);
    }

    private void fill(float mcx, float mcy, float maskR, float scx, float scy, float sradius,
                      boolean knob, int[] colors, float[] stops) {
        Layer l = new Layer();
        l.paint.setShader(new RadialGradient(scx, scy, sradius, colors, stops, Shader.TileMode.CLAMP));
        l.cx = mcx; l.cy = mcy; l.radius = maskR; l.knob = knob;
        layers.add(l);
    }

    private void ring(float cx, float cy, float ringR, float t, int color, boolean knob) {
        Layer l = new Layer();
        l.paint.setColor(color);
        l.paint.setStyle(Paint.Style.STROKE);
        l.paint.setStrokeWidth(t);
        l.cx = cx; l.cy = cy; l.radius = ringR; l.knob = knob;
        layers.add(l);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        float rr = Math.min(w, h) / 2f;
        clip.reset();
        clip.addCircle(w/2f, h/2f, rr, Path.Direction.CW);
        buildShaders();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float r = radius;
        if (r <= 0) { r = Math.min(getWidth(), getHeight())/2f; radius = r; }
        canvas.save();
        canvas.clipPath(clip);
        for (int i=0; i<layers.size(); i++) {
            Layer l = layers.get(i);
            canvas.save();
            if (l.knob) canvas.translate(knobDx, knobDy);
            canvas.drawCircle(l.cx, l.cy, l.radius, l.paint);
            canvas.restore();
        }
        canvas.restore();
    }

    // ---------------------------------------------------------------- 倾摆
    private void leanTo(float x, float y) {
        float cx = getWidth()/2f, cy = getHeight()/2f;
        float max = Math.min(getWidth(), getHeight())/2f * KNOB_TRAVEL;
        float dx = x-cx, dy = y-cy;
        float d = (float) Math.hypot(dx, dy);
        if (d > max && d > 0) { dx = dx/d*max; dy = dy/d*max; }
        // 位移不到半个像素就不重绘：高频 MOVE 下能省掉大量无意义的重绘
        if (Math.abs(dx - knobDx) < 0.5f && Math.abs(dy - knobDy) < 0.5f) return;
        knobDx = dx; knobDy = dy;
        invalidate();
    }

    private void springBack() {
        if (knobDx == 0f && knobDy == 0f) return;
        if (spring == null) {
            spring = ValueAnimator.ofFloat(0f, 1f);
            spring.setDuration(200);
            spring.setInterpolator(DECEL);
            spring.addUpdateListener(an -> {
                float t = 1f - an.getAnimatedFraction();
                knobDx = springFromX*t; knobDy = springFromY*t;
                invalidate();
            });
        }
        spring.cancel();
        springFromX = knobDx; springFromY = knobDy;
        spring.start();
    }

    private final Runnable holdRunnable = () -> {
        if (!moved && !draggingPad) holdArmed = true;
    };

    /** 解锁拖板时给一声明确振动（overlay 窗口上 performHapticFeedback 常常静默）。 */
    private void buzz(int ms) {
        try {
            android.os.Vibrator v = (android.os.Vibrator)
                    getContext().getSystemService(android.content.Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                v.vibrate(android.os.VibrationEffect.createOneShot(ms,
                        android.os.VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(ms);
            }
        } catch (Exception ignored) { }
    }

    private final Runnable edgeHoldRunnable = () -> {
        if (draggingPad) return;
        edgeHoldPending = false;
        draggingPad = true;              // 解锁：此后移动即拖动整块板
        // 以「此刻手指位置」为拖动基准：按住那 2 秒里手指可能已经移动过，
        // 若仍拿按下点当基准，解锁瞬间板会突然跳一大段，看起来像没响应。
        dragBaseRawX = lastRawX;
        dragBaseRawY = lastRawY;
        android.util.Log.i("PadView", "UNLOCK drag base=" + (int) dragBaseRawX + "," + (int) dragBaseRawY);
        invalidate();
        buzz(45);                        // 长振 = 已解锁，可以拖了
        if (listener != null) listener.onPadDragStart();
    };

    /** 按住过半时轻振一下，告诉用户「继续按住就能拖」。 */
    private final Runnable edgeHintRunnable = () -> {
        if (!edgeHoldPending || draggingPad) return;
        buzz(18);
    };

    private boolean insideCircle(float x, float y) {
        float cx = getWidth()/2f, cy = getHeight()/2f;
        float dx = x-cx, dy = y-cy;
        return dx*dx + dy*dy <= Math.min(cx,cy)*Math.min(cx,cy);
    }

    private boolean onEdgeRing(float x, float y) {
        float cx = getWidth()/2f, cy = getHeight()/2f;
        return (float) Math.hypot(x-cx, y-cy) > Math.min(cx,cy)*KNOB_RATIO;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (vt != null) vt.addMovement(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                if (!insideCircle(e.getX(), e.getY())) return false;
                if (vt == null) vt = VelocityTracker.obtain();
                vt.clear(); vt.addMovement(e);
                multiFinger = false;
                if (listener != null) listener.onTouchDown();
                // 落指先藏光标：快速滑动时就不会出现「光标跟着走一段再消失」
                cursorAllowed = false;
                fastSeen = false;
                if (listener != null) listener.onCursorHide();
                if (spring != null) spring.cancel();
                downX = lastX = e.getX(); downY = lastY = e.getY();
                downRawX = e.getRawX(); downRawY = e.getRawY();
                lastRawX = downRawX; lastRawY = downRawY;
                dragBaseRawX = downRawX; dragBaseRawY = downRawY;
                downTime = e.getEventTime(); maxDisp = 0f;
                lastMoveTime = e.getEventTime();
                moved = false; draggingPad = false; holdArmed = false;
                boolean onEdge = !lockDrag && onEdgeRing(e.getX(), e.getY());
                // 手指大部分压在外圈上（越过 85% 半径）＝ 明确想拖板，直接进入拖动，
                // 不用再等那 2 秒；靠内侧按住的仍走「按住解锁」，避免误触。
                float dist0 = (float) Math.hypot(e.getX() - getWidth() / 2f,
                        e.getY() - getHeight() / 2f);
                boolean deepEdge = !lockDrag
                        && dist0 > Math.min(getWidth() / 2f, getHeight() / 2f) * 0.70f;
                android.util.Log.i("PadView", "DOWN lockDrag=" + lockDrag + " onEdge=" + onEdge
                        + " dist=" + Math.round(Math.hypot(e.getX()-getWidth()/2f, e.getY()-getHeight()/2f))
                        + " ring=" + Math.round(Math.min(getWidth()/2f, getHeight()/2f)*KNOB_RATIO));
                edgeHoldPending = onEdge && !deepEdge;
                if (deepEdge) {
                    draggingPad = true;
                    dragBaseRawX = downRawX; dragBaseRawY = downRawY;
                    buzz(30);
                    invalidate();
                    if (listener != null) listener.onPadDragStart();
                } else if (onEdge) {
                    buzz(12);                 // 命中边缘的即时确认
                    long unlock = PadPrefs.padDragUnlockMs(getContext());
                    handler.postDelayed(edgeHoldRunnable, unlock);
                    handler.postDelayed(edgeHintRunnable, Math.max(200, unlock * 55 / 100));
                    invalidate();
                } else {
                    leanTo(e.getX(), e.getY());
                    handler.postDelayed(holdRunnable, PadPrefs.longPressMs(getContext()));
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                multiFinger = true;
                handler.removeCallbacks(holdRunnable);
                return true;
            case MotionEvent.ACTION_MOVE: {
                lastRawX = e.getRawX(); lastRawY = e.getRawY();
                if (holdArmed) {
                    // 长按已成立：把后续移动交给「长按拖动」，模拟按住不放再拖动
                    // 长按拖动也要一点容错，免得手抖就整段拖动
                    if (maxDisp > Math.max(6f, PadPrefs.cursorDeadzoneDp(getContext()) * 4f) * density) {
                        if (listener != null)
                            listener.onLongPressDrag(e.getX() - downX, e.getY() - downY);
                    }
                    return true;
                }
                if (draggingPad) {
                    if (knobDx != 0f || knobDy != 0f) {
                        if (spring != null) spring.cancel();
                        knobDx = 0f; knobDy = 0f; invalidate();
                    }
                    if (listener != null)
                        listener.onPadDrag(e.getRawX()-dragBaseRawX, e.getRawY()-dragBaseRawY);
                    return true;
                }
                float x = e.getX(), y = e.getY();
                float dx = x-lastX, dy = y-lastY;
                lastX = x; lastY = y;
                maxDisp = Math.max(maxDisp, (float) Math.hypot(x-downX, y-downY));
                if (edgeHoldPending) {
                    // 外圈按住 2 秒解锁拖动。计时期间**不因为手指移动而取消**——
                    // 真人按住 2 秒不可能一动不动，之前一移动就撤掉计时，所以永远解不开。
                    // 解锁前外圈照常移光标。
                    if (maxDisp > slop && !moved) {
                        moved = true;
                        lastX = x; lastY = y;
                        return true;
                    }
                    if (moved) {
                        long now2 = e.getEventTime();
                        float dt2 = Math.max(1f, now2 - lastMoveTime);
                        lastMoveTime = now2;
                        float sp = (float) Math.hypot(dx, dy) / dt2 * 1000f / density;
                        float noise2 = PadPrefs.cursorDeadzoneDp(getContext()) * 8f;
                        if (noise2 <= 0f || sp >= noise2) {
                            float mul = PadPrefs.cursorSpeedPct(getContext()) / 100f;
                            if (listener != null) listener.onMove(dx * mul, dy * mul);
                        }
                    }
                    return true;
                }
                leanTo(x, y);
                if (maxDisp > slop) {
                    if (!moved) {
                        moved = true;
                        handler.removeCallbacks(holdRunnable);
                        lastX = x; lastY = y;
                        return true;
                    }
                    // 防抖用「速度」而不是「位移累积」：位移累积会让慢速滑动变成
                    // 一卡一卡（要攒够阈值才动一次）。这里逐帧都提交，
                    // 只有瞬时速度低到像是手抖/静止噪声时才丢掉这一帧。
                    long now = e.getEventTime();
                    float dt = Math.max(1f, now - lastMoveTime);
                    lastMoveTime = now;
                    float speedDp = (float) Math.hypot(dx, dy) / dt * 1000f / density;
                    float noise = PadPrefs.cursorDeadzoneDp(getContext()) * 8f;   // 阈值≈噪声速度

                    // 噪声帧不提交，但**位移必须攒着**：直接丢掉会让来回滑动积累偏差，
                    // 表现为「手回原位了光标却越走越偏」。攒到位移里下次一起发。
                    // 只要出现过一帧高速，就认定这次是滑动：全程不显示光标，
                    // 否则连续快速滑动时中间来一帧慢速，光标就冒出来并开始移动了。
                    if (speedDp >= PadPrefs.flickVelDp(getContext()) * 0.5f) fastSeen = true;
                    if (!cursorAllowed && !fastSeen && e.getEventTime() - downTime >= 40
                            && speedDp < PadPrefs.flickVelDp(getContext()) * 0.6f) {
                        cursorAllowed = true;
                        if (listener != null) listener.onCursorShow();
                    }
                    if (!cursorAllowed) return true;

                    if (noise > 0f && speedDp < noise) {
                        pendDx += dx;
                        pendDy += dy;
                    } else {
                        float mx = dx + pendDx;
                        float my = dy + pendDy;
                        pendDx = 0f;
                        pendDy = 0f;
                        float speed = PadPrefs.cursorSpeedPct(getContext()) / 100f;
                                if (listener != null) listener.onMove(mx * speed, my * speed);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                holdArmed = false;
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                handler.removeCallbacks(holdRunnable);
                handler.removeCallbacks(edgeHoldRunnable);
                handler.removeCallbacks(edgeHintRunnable);
                float vx = 0f, vy = 0f;
                if (vt != null) {
                    vt.computeCurrentVelocity(1000);
                    vx = vt.getXVelocity(); vy = vt.getYVelocity();
                    vt.recycle(); vt = null;
                }
                boolean canceled = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                boolean wasDragging = draggingPad, wasArmed = holdArmed, wasEdgePending = edgeHoldPending;
                draggingPad = false; holdArmed = false; edgeHoldPending = false;
                if (listener != null) listener.onTouchUp();
                springBack();
                if (canceled) return true;
                if (wasDragging) {
                    if (listener != null) listener.onPadDragEnd();
                } else if (wasArmed) {
                    if (listener != null) listener.onLongPress();
                } else if (wasEdgePending) {
                    // 外圈短按仍算一次单击
                    if (maxDisp <= tapSlop && e.getEventTime()-downTime <= TAP_MAX_MS) {
                        if (listener != null) listener.onClick();
                    }
                } else if (moved) {
                    boolean flick = isFlick(vx, vy)
                            || (fastSeen && maxDisp > 18f * density);
                    if (!flick && !cursorAllowed && listener != null) {
                        listener.onCursorShow();
                    }
                    if (flick) {
                        // 真·翻页：注入滚动，光标由服务端藏起来并复位到起点
                        int axis = Math.abs(vx) >= Math.abs(vy) ? 0 : 1;
                        int sign = (axis == 0 ? vx : vy) > 0 ? 1 : -1;
                        if (listener != null) listener.onFlick(axis, sign);
                    }
                } else if (!moved && maxDisp <= tapSlop
                        && e.getEventTime()-downTime <= TAP_MAX_MS) {
                    if (listener != null) listener.onClick();
                }
                return true;
            }
        }
        return super.onTouchEvent(e);
    }

    /** 是否满足瞬间滑动门槛（位移 + 速度）。 */
    private boolean isFlick(float vx, float vy) {
        if (multiFinger) return false;
        if (maxDisp < PadPrefs.flickDistDp(getContext()) * density) return false;
        return (float) Math.hypot(vx, vy) / density >= PadPrefs.flickVelDp(getContext());
    }

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null);
        if (spring != null) spring.cancel();
        super.onDetachedFromWindow();
    }
}
