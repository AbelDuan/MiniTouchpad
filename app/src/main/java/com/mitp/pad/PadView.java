package com.mitp.pad;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Region;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * 迷你触控板本体。默认只画中心的小实心摇杆手柄，可切换回「外环 + 摇杆柄」。
 *
 * 本版相对上游的重点改造：
 *  1. 按住语义与上游 v2.0.0 一致：到阈值立刻按下，移动就是拖动，松手抬起；
 *     有直连注入时 220ms，没有时 420ms。点击后短时间内按住可直接开始。
 *  2. 快速滑动按整段运动的峰值速度判定；瞬时短扫可用较低的有效位移门槛，
 *     慢而匀速的光标移动不会被误当成扫动。触发后同样走 8 方向 onQuickSwipe。
 *     由服务端按设置注入滑动，并把光标放到起点或终点。
 *  3. 外圈按住满解锁时间且没有远距离移动，振动后即可拖动整块板；
 *     内圈是按住内容。收起态禁用挪板，碰一下先展开。
 */
class PadView extends View {

    interface Listener {
        /** 按住多久后才开始按下：有直连注入 220ms，无注入 420ms（上游同款）。 */
        long pressDelayMs();
        /** 刚点击完，下一指可以立即以按下状态开始，用于点击后拖选。 */
        boolean shouldImmediatePress();
        /** 按住成立：立即在光标处 DOWN；之后移动就是原生拖拽。 */
        void onPressStart();
        /** 按住结束：直接 UP。取消/多指也要补 UP。 */
        void onPressEnd();
        /** PadView 被系统取走触摸时的取消；由服务决定是否交给原始触摸续拖。 */
        void onPressCancel();
        void onMove(float dx, float dy, float speedDp);
        /** 物理点按（正常单击）。 */
        void onClick();
        /** 移动后静止达到延迟的自动单击。 */
        void onDwellClick();
        /**
         * 快速滑动。dx/dy 是已经吸附到 8 个方向（水平/垂直/对角）的单位向量，
         * speed 是松手时的速度（dp/s）。具体滑动距离和力度由服务端按设置注入。
         */
        void onQuickSwipe(float dx, float dy, float speed);
        void onPadDragStart();
        void onPadDrag(float totalDx, float totalDy);
        void onPadDragEnd();
        /** 落指。 */
        void onTouchDown();
        /** 抬手/取消：手势结束，服务端恢复被暂停的检测。 */
        void onTouchUp();
        /** 系统取走触摸（例如多分屏三指手势 pilfer）；服务端决定是否继续跟踪原始手指。 */
        void onTouchCanceled();
        /** 已确认是慢速拖动，允许显示光标。 */
        void onCursorShow();
        void onIdle();
    }

    /** 0 = 立体中心小摇杆，1 = 透明按钮，2 = 立体双环。 */
    static final int STYLE_KNOB = 0;
    static final int STYLE_FLAT_BUTTON = 1;
    static final int STYLE_DUAL = 2;

    private static final float SLOP_DP = 3.5f;
    /** 长按挪板允许的手指微动；超过它才算“明显拖动”，取消长按。 */
    private static final float PAD_HOLD_SLOP_DP = 12f;
    private static final float TAP_SLOP_DP = 20f;
    private static final long TAP_MAX_MS = 300;
    /** 移动后静止单击：手指相对静止锚点的允许抖动，超过才算又移动了。 */
    private static final float CLICK_HOLD_SLOP_DP = 6f;
    /** 只显示中心手柄时用 0.38；双环时内圈放大到 0.62，外圈不再占掉大半。 */
    private static final float KNOB_RATIO_SINGLE = 0.38f;
    private static final float KNOB_RATIO_DUAL = 0.62f;
    private static final float KNOB_TRAVEL = 0.30f;

    /** 实际可见半径 / 整个窗口半径。只显示中心摇杆时外圈不可见，可以伸出屏幕。 */
    static float visibleRadiusRatio(int style) {
        return style == STYLE_KNOB ? KNOB_RATIO_SINGLE : 1f;
    }

    /** 当前外观真正画出来的可见半径（像素）。输入法避让按这个边界判断，不能按透明窗口算。 */
    static float visibleRadiusPx(int style, float width, float height, float density) {
        float r = Math.min(width, height) / 2f;
        if (style == STYLE_KNOB) return r * KNOB_RATIO_SINGLE;
        if (style == STYLE_FLAT_BUTTON) {
            return Math.max(1f, r - Math.max(3f * density, r * 0.055f));
        }
        return r;
    }
    static float knobRatio(int style) {
        return style == STYLE_DUAL ? KNOB_RATIO_DUAL : KNOB_RATIO_SINGLE;
    }

    private final java.util.List<Layer> layers = new java.util.ArrayList<>();
    private final Path clip = new Path();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float slop, tapSlop, density;
    private Listener listener;
    private int alphaPercent;
    /** 外圈环的独立透明度（百分比）。 */
    private int ringAlphaPercent = 100;
    private int style;
    private Object touchRegionListener;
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

    /** 最近一帧的原始坐标，解锁拖板时用它当基准，避免解锁瞬间板「跳」一下。 */
    private float lastRawX, lastRawY, dragBaseRawX, dragBaseRawY;
    private float downRawX, downRawY;
    private float maxDisp;
    private long downTime;
    private boolean moved, draggingPad, holdArmed;
    /** 外圈（大于内圈 62%）长按挪板：保留原有挪板功能，但内容操作只认中间摇杆。 */
    private static final float PAD_MOVE_EDGE_RATIO = 0.62f;
    private boolean padHoldPending;
    private boolean edgeTouch;
    /** 当前为侧边收起态：只接受一下点按来展开，其余触摸全部吞掉。 */
    private boolean collapsedMode;
    private boolean collapsedTouch;
    private boolean collapsedMoved;
    /** 本次内容手势开始明显移动的时刻；只用于触发滑动后的注入速度换算。 */
    private long flickMoveStartTime;
    private boolean multiFinger;
    /** 移动后静止单击：手指停住后延迟到点在光标处单击。 */
    private final float clickHoldSlop;
    private boolean clickHoldPending;
    private boolean clickHoldFired;
    private float clickHoldAnchorX, clickHoldAnchorY;
    /** 点击后 500ms 内的下一指：先按普通点击观察，只有真正拖动才进入立即按压，避免双击被当成按压震动。 */
    private boolean tapDragPending;

    PadView(Context c, int alphaPercent, int style) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        slop = SLOP_DP * density;
        tapSlop = TAP_SLOP_DP * density;
        clickHoldSlop = CLICK_HOLD_SLOP_DP * density;
        this.alphaPercent = Math.max(10, Math.min(100, alphaPercent));
        this.ringAlphaPercent = Math.max(10, Math.min(100,
                PadPrefs.ringAlphaPercent(c)));
        this.style = style;
        buildShaders();
        touchRegionListener = TouchRegionBridge.install(this, () -> {
            int w = getWidth(), h = getHeight();
            Region r = new Region();
            if (w > 0 && h > 0) {
                float radius = visibleRadiusPx(style, w, h, density);
                Path path = new Path();
                path.addCircle(w / 2f, h / 2f, radius, Path.Direction.CW);
                r.setPath(path, new Region(0, 0, w, h));
            }
            return r;
        });
    }

    void setListener(Listener l) { listener = l; }
    /** 切换收起态的触摸模式；收起态下只有点按能够唤出展开。 */
    void setCollapsed(boolean v) {
        if (collapsedMode == v) return;
        collapsedMode = v;
        collapsedTouch = false;
        collapsedMoved = false;
    }

    /** 外圈独立透明度（最低 10%）。 */
    void setRingAlphaPercent(int v) {
        int n = Math.max(10, Math.min(100, v));
        if (n == ringAlphaPercent) return;
        ringAlphaPercent = n;
        buildShaders();
        invalidate();
    }

    void setAlphaPercent(int v) {
        int a = Math.max(10, Math.min(100, v));
        if (a == alphaPercent) return;
        alphaPercent = a;
        buildShaders();
        invalidate();
    }

    int getAlphaPercent() { return alphaPercent; }

    void setStyle(int s) {
        if (s == style) return;
        style = s;
        buildShaders();
        invalidate();
        requestLayout();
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
        float aKnob = alphaPercent / 100f;
        // 整体透明度必须同时作用到外环，否则内圈淡了、外环仍很深，看起来突兀。
        // 外环滑块是在整体透明度之上的相对系数。
        float aRing = aKnob * (ringAlphaPercent / 100f);

        // 第二种：一个圆的透明按钮，边缘只有一点阴影，中心不做立体高光/渐变。
        if (style == STYLE_FLAT_BUTTON) {
            if (aKnob <= 0.01f) return;
            float br = Math.max(1f, r - Math.max(3f * density, r * 0.055f));
            // 中心几乎全透明，靠边略深的一圈阴影收口；整体是单色，没有 3D 中心。
            fill(cx, cy, br, br, false,
                    new int[]{g(255, 255, 255, .055f * aKnob),
                            g(255, 255, 255, .045f * aKnob),
                            g(0, 0, 0, .20f * aKnob),
                            g(255, 255, 255, .10f * aKnob)},
                    new float[]{0f, .72f, .965f, 1f});
            return;
        }

        final float kr = r * (style == STYLE_DUAL ? KNOB_RATIO_DUAL : KNOB_RATIO_SINGLE);

        // 第一种：只画中心的小实心摇杆，不画外圈（默认）。保留原 3D 渐变。
        if (style == STYLE_KNOB) {
            if (aKnob > 0.01f) {
                fill(cx, cy, kr, kr, true,
                        new int[]{g(255, 255, 255, aKnob), g(198, 204, 216, aKnob)},
                        new float[]{0f, 1f});
                float edge = Math.max(1.5f * density, kr * 0.06f);
                ring(cx, cy, kr - edge / 2f, edge,
                        g(0, 0, 0, .55f * aKnob), true);
            }
            return;
        }

        // 第三种：立体双环。内圈放大到 62%，让外圈只是一圈窄边，不再比里圈大太多。
        if (aRing > 0.01f) {
            float ringW = Math.max(6f, r - kr);
            ring(cx, cy, kr + ringW / 2f, ringW,
                    g(255, 255, 255, .36f * aRing), false);
            ring(cx, cy, r - Math.max(1.5f, r * 0.018f), Math.max(2f, r * 0.036f),
                    g(255, 255, 255, .62f * aRing), false);
        }
        if (aKnob > 0.01f) {
            fill(cx, cy, kr, kr, true,
                    new int[]{g(255, 255, 255, aKnob), g(206, 211, 222, aKnob)},
                    new float[]{0f, 1f});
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
        if (style == STYLE_FLAT_BUTTON) return;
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

    /** 移动后手指几乎静止达到延迟：在光标处自动单击一次。 */
    private final Runnable clickHoldRunnable = this::fireClickHold;

    private void fireClickHold() {
        if (!clickHoldPending) return;
        if (multiFinger || draggingPad || holdArmed || edgeTouch) {
            clickHoldPending = false;
            return;
        }
        clickHoldPending = false;
        clickHoldFired = true;
        // 延迟单击优先于长按挪板，避免静止等待期间突然进入挪板态。
        padHoldPending = false;
        handler.removeCallbacks(padHoldRunnable);
        if (listener != null) listener.onDwellClick();
    }

    private void cancelClickHold() {
        clickHoldPending = false;
        handler.removeCallbacks(clickHoldRunnable);
    }

    /**
     * 光标已经移动过之后，手指停在锚点附近不动：保持达到设置延迟就触发单击。
     * 抖动在 clickHoldSlop 内不重置计时；明显移动则从新位置重新计时。
     */
    private void armClickHold(float x, float y) {
        if (!PadPrefs.clickHoldEnabled(getContext())) return;
        if (!moved || multiFinger || draggingPad || holdArmed || edgeTouch) {
            cancelClickHold();
            return;
        }
        if (padHoldPending) {
            padHoldPending = false;
            handler.removeCallbacks(padHoldRunnable);
        }
        if (!clickHoldPending) {
            if (clickHoldFired) {
                if ((float) Math.hypot(x - clickHoldAnchorX, y - clickHoldAnchorY)
                        < clickHoldSlop) return;
                clickHoldFired = false;
            }
            clickHoldPending = true;
            clickHoldAnchorX = x;
            clickHoldAnchorY = y;
            handler.removeCallbacks(clickHoldRunnable);
            handler.postDelayed(clickHoldRunnable, PadPrefs.clickHoldDelayMs(getContext()));
            return;
        }
        if (clickHoldFired) return;
        if ((float) Math.hypot(x - clickHoldAnchorX, y - clickHoldAnchorY) >= clickHoldSlop) {
            clickHoldAnchorX = x;
            clickHoldAnchorY = y;
            handler.removeCallbacks(clickHoldRunnable);
            handler.postDelayed(clickHoldRunnable, PadPrefs.clickHoldDelayMs(getContext()));
        }
    }

    /** 上游语义：到点立刻在光标处按下并保持；之后移动即原生拖拽，松手才抬起。 */
    private final Runnable holdRunnable = () -> {
        if (moved || draggingPad) return;
        tapDragPending = false;
        holdArmed = true;
        if (listener != null) listener.onPressStart();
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

    /**
     * 上游同款：外圈按住满解锁时间，才进入挪板；内圈按住走内容按压。
     */
    private final Runnable padHoldRunnable = () -> {
        if (draggingPad) return;
        if (maxDisp > PAD_HOLD_SLOP_DP * getResources().getDisplayMetrics().density) {
            padHoldPending = false;
            return;
        }
        padHoldPending = false;
        // 中间摇杆在 0.2s 后已经开始内容按压；满 2s 仍未明显移动时，
        // 先松开内容按压，再切到挪板，避免两个手势同时生效。
        if (holdArmed) {
            holdArmed = false;
            if (listener != null) listener.onPressEnd();
        }
        draggingPad = true;
        handler.removeCallbacks(holdRunnable);
        if (spring != null) spring.cancel();
        knobDx = 0f; knobDy = 0f;
        // 拖动基准取解锁这一刻的手指位置，避免按住期间手抖造成板瞬间跳一下。
        dragBaseRawX = lastRawX;
        dragBaseRawY = lastRawY;
        android.util.Log.i("PadView", "UNLOCK drag base=" + (int) dragBaseRawX
                + "," + (int) dragBaseRawY + " moved=" + Math.round(maxDisp
                / getResources().getDisplayMetrics().density) + "dp");
        invalidate();
        buzz(45);
        if (listener != null) listener.onPadDragStart();
    };

    /**
     * 收起态只认一次短促点按：落指、抬手期间没有明显位移且不超过点击时长才展开。
     * 拖动、按住、多指、快速扫动等全部在当前 View 内吞掉，不产生光标移动、内容点击或挪板。
     * 点击范围按当前样式的真实可见圆计算（外环样式也能点中露出的弧面）。
     */
    private boolean handleCollapsedTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!insideCollapsedHandle(e.getX(), e.getY())) {
                    collapsedTouch = false;
                    return false;
                }
                collapsedTouch = true;
                collapsedMoved = false;
                downTime = e.getEventTime();
                downX = e.getX(); downY = e.getY();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (collapsedTouch) collapsedMoved = true;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (collapsedTouch && Math.hypot(e.getX() - downX, e.getY() - downY) > tapSlop) {
                    collapsedMoved = true;
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                return true;
            case MotionEvent.ACTION_UP: {
                if (!collapsedTouch) return true;
                boolean tap = !collapsedMoved
                        && e.getEventTime() - downTime <= TAP_MAX_MS;
                collapsedTouch = false;
                if (tap && listener != null) listener.onClick();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                collapsedTouch = false;
                return true;
            default:
                return true;
        }
    }

    private boolean insideCollapsedHandle(float x, float y) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float dx = x - cx, dy = y - cy;
        float r = Math.min(cx, cy) * visibleRadiusRatio(style);
        return dx * dx + dy * dy <= r * r;
    }

    /** 内容手势（移动/点击/按住/拖选）只接受中间摇杆的实际范围。 */
    private boolean insideKnob(float x, float y) {
        float cx = getWidth()/2f, cy = getHeight()/2f;
        float dx = x-cx, dy = y-cy;
        float knob = Math.min(cx, cy) * knobRatio(style);
        return dx*dx + dy*dy <= knob*knob;
    }

    /** 保留的挪板区：外圈，且必须在窗口的真实圆内（不能是方形窗口的透明角）。 */
    private boolean onEdgeRing(float x, float y) {
        float cx = getWidth()/2f, cy = getHeight()/2f;
        float dx = x-cx, dy = y-cy;
        float rr = (float) Math.hypot(dx, dy);
        return rr <= Math.min(cx, cy)
                && rr > Math.min(cx, cy) * PAD_MOVE_EDGE_RATIO;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (collapsedMode) return handleCollapsedTouch(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                boolean inKnob = insideKnob(e.getX(), e.getY());
                boolean inEdge = !inKnob && onEdgeRing(e.getX(), e.getY());
                // 中间摇杆之外、外圈挪板区之外的透明地带不接管任何触摸。
                if (!inKnob && !inEdge) return false;
                multiFinger = false;
                if (listener != null) listener.onTouchDown();
                // 与上游一致：落指不藏光标，正常推光标全程可见。
                if (spring != null) spring.cancel();
                downX = lastX = e.getX(); downY = lastY = e.getY();
                downRawX = e.getRawX(); downRawY = e.getRawY();
                lastRawX = downRawX; lastRawY = downRawY;
                dragBaseRawX = downRawX; dragBaseRawY = downRawY;
                downTime = e.getEventTime(); maxDisp = 0f;
                lastMoveTime = e.getEventTime();
                moved = false; draggingPad = false; holdArmed = false;
                padHoldPending = true;
                edgeTouch = inEdge;
                flickMoveStartTime = 0L;
                cancelClickHold();
                clickHoldFired = false;
                tapDragPending = false;
                leanTo(e.getX(), e.getY());

                // 内圈手柄和外圈都可以长按挪板：按住约 2 秒、没有明显移动后，
                // 由 padHoldRunnable 振动并进入挪板态。内圈在此之前仍按原逻辑操作内容。
                handler.postDelayed(padHoldRunnable,
                        PadPrefs.padDragUnlockMs(getContext()));

                if (inEdge) {
                    // 外圈只服务挪板，不移动光标、不点击、不按住内容。
                    return true;
                }

                // 刚点击完：下一指先不立刻按压震动，等真正拖动或按住达到延时才进入
                // 立即按压；纯快速第二下仍按正常点击处理，保证双击不变成按压。
                tapDragPending = false;
                boolean immediatePress = listener != null && listener.shouldImmediatePress();
                if (immediatePress) {
                    // 只有这一指真的拖动（超过 slop）才进入立即按压；纯轻点等抬手走普通点击。
                    tapDragPending = true;
                    return true;
                }

                handler.postDelayed(holdRunnable,
                        listener == null ? 420L : listener.pressDelayMs());
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                multiFinger = true;
                tapDragPending = false;
                padHoldPending = false;
                cancelClickHold();
                handler.removeCallbacks(holdRunnable);
                handler.removeCallbacks(padHoldRunnable);
                return true;
            case MotionEvent.ACTION_MOVE: {
                lastRawX = e.getRawX(); lastRawY = e.getRawY();
                float x = e.getX(), y = e.getY();
                float dx = x-lastX, dy = y-lastY;
                lastX = x; lastY = y;
                maxDisp = Math.max(maxDisp, (float) Math.hypot(x-downX, y-downY));
                long now = e.getEventTime();
                float dt = Math.max(1f, now - lastMoveTime);
                lastMoveTime = now;
                float moveSpeedDp = (float) Math.hypot(dx, dy) / dt * 1000f / density;
                if (padHoldPending && maxDisp > PAD_HOLD_SLOP_DP * density) {
                    padHoldPending = false;
                    handler.removeCallbacks(padHoldRunnable);
                }

                if (draggingPad) {
                    cancelClickHold();
                    if (knobDx != 0f || knobDy != 0f) {
                        if (spring != null) spring.cancel();
                        knobDx = 0f; knobDy = 0f; invalidate();
                    }
                    if (listener != null)
                        listener.onPadDrag(e.getRawX()-dragBaseRawX, e.getRawY()-dragBaseRawY);
                    return true;
                }

                if (tapDragPending) {
                    if (maxDisp <= slop) return true;
                    tapDragPending = false;
                    holdArmed = true;
                    padHoldPending = false;
                    handler.removeCallbacks(padHoldRunnable);
                    handler.removeCallbacks(holdRunnable);
                    if (listener != null) listener.onPressStart();
                    // 继续走下面的 holdArmed 分支，把这一步移动交给按压拖动。
                }

                if (holdArmed) {
                    cancelClickHold();
                    // 上游语义：按下已成立，光标照常跟手，服务端连续注入 MOVE。
                    if (listener != null) {
                        float speed = PadPrefs.cursorSpeedPct(getContext()) / 100f;
                        listener.onMove(dx * speed, dy * speed, moveSpeedDp);
                    }
                    return true;
                }
                if (edgeTouch) {
                    cancelClickHold();
                    // 外圈只留「按住满解锁时间挪板」；明显移动时上面的 padHoldPending 已取消。
                    return true;
                }
                leanTo(x, y);
                if (maxDisp > slop) {
                    if (!moved) {
                        moved = true;
                        flickMoveStartTime = e.getEventTime();
                        handler.removeCallbacks(holdRunnable);
                        lastX = x; lastY = y;
                        if (listener != null) listener.onCursorShow();
                        armClickHold(x, y);
                        return true;
                    }
                    // 防抖用「速度」而不是「位移累积」：位移累积会让慢速滑动变成
                    // 一卡一卡（要攒够阈值才动一次）。这里逐帧都提交，
                    // 只有瞬时速度低到像是手抖/静止噪声时才丢掉这一帧。
                    float speedDp = moveSpeedDp;
                    float noise = PadPrefs.cursorDeadzoneDp(getContext()) * 2f;   // 低速仍交给服务做精细移动

                    // 噪声帧不提交，但**位移必须攒着**：直接丢掉会让来回滑动积累偏差，
                    // 表现为「手回原位了光标却越走越偏」。攒到位移里下次一起发。
                    // 光标不再因为“某一帧很快”就藏起来。只有抬手时速度+位移都达到
                    // 快速滑动门槛，才由 onQuickSwipe 隐藏光标并注入滑动。
                    // 这样普通推光标全程可见，也不会被误判成翻页。

                    if (noise > 0f && speedDp < noise) {
                        pendDx += dx;
                        pendDy += dy;
                    } else {
                        float mx = dx + pendDx;
                        float my = dy + pendDy;
                        pendDx = 0f;
                        pendDy = 0f;
                        float speed = PadPrefs.cursorSpeedPct(getContext()) / 100f;
                        if (listener != null) listener.onMove(mx * speed, my * speed, speedDp);
                    }
                    armClickHold(x, y);
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (holdArmed) {
                    holdArmed = false;
                    if (listener != null) listener.onPressEnd();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                handler.removeCallbacks(holdRunnable);
                handler.removeCallbacks(padHoldRunnable);
                cancelClickHold();
                boolean dwellClicked = clickHoldFired;
                clickHoldFired = false;
                tapDragPending = false;
                boolean canceled = e.getActionMasked() == MotionEvent.ACTION_CANCEL;
                boolean wasDragging = draggingPad, wasArmed = holdArmed;
                boolean wasEdgeTouch = edgeTouch;
                draggingPad = false;
                holdArmed = false;
                padHoldPending = false;
                edgeTouch = false;
                if (listener != null) {
                    if (canceled && !wasArmed) listener.onTouchCanceled();
                    else listener.onTouchUp();
                }
                if (wasArmed && listener != null) {
                    if (canceled) listener.onPressCancel();
                    else listener.onPressEnd();
                }
                springBack();
                if (canceled) {
                    if (wasDragging && listener != null) listener.onPadDragEnd();
                    return true;
                }
                if (wasDragging) {
                    if (listener != null) listener.onPadDragEnd();
                } else if (wasArmed) {
                    // 松开注入的手指已在 onPressEnd 里完成。
                } else if (wasEdgeTouch) {
                    // 外圈短按/滑出只取消挪板，不产生点击。
                } else if (moved) {
                    float ddx = e.getX() - downX, ddy = e.getY() - downY;
                    boolean flick = !dwellClicked && PadPrefs.quickSwipeEnabled(getContext())
                            && isFlick(ddx, ddy,
                            Math.max(1L, e.getEventTime() - downTime));
                    if (!flick && !dwellClicked && listener != null) {
                        listener.onCursorShow();
                    }
                    if (flick) {
                        float len = (float) Math.hypot(ddx, ddy);
                        if (len < 0.001f) return true;
                        float angle = (float) Math.atan2(ddy, ddx);
                        float snapped = Math.round(angle / (float) (Math.PI / 4f))
                                * (float) (Math.PI / 4f);
                        float ux = (float) Math.cos(snapped);
                        float uy = (float) Math.sin(snapped);
                        // 去掉 -0.0 和余弦在 45° 附近的浮点毛刺，日志/测试更好读。
                        if (Math.abs(ux) < 1e-5f) ux = 0f;
                        if (Math.abs(uy) < 1e-5f) uy = 0f;
                        long activeMs = flickMoveStartTime > 0
                                ? Math.max(1L, e.getEventTime() - flickMoveStartTime)
                                : Math.max(1L, e.getEventTime() - downTime);
                        float avgSpeedDp = (float) Math.hypot(ddx, ddy) / density
                                * 1000f / activeMs;
                        if (listener != null) listener.onQuickSwipe(ux, uy, avgSpeedDp);
                    }
                } else if (!moved && maxDisp <= tapSlop
                        && e.getEventTime()-downTime <= TAP_MAX_MS) {
                    if (listener != null) listener.onClick();
                } else if (!moved && listener != null) {
                    // 按住没成立就松开：不点击，恢复光标显示。
                    listener.onCursorShow();
                }
                return true;
            }
        }
        return super.onTouchEvent(e);
    }

    /**
     * 只按触控时长判定：从落指到抬手不超过「短触滑动时长」，且最终位移超过
     * 基本的拖拽位移门槛，就按快速滑动处理。超过这个时长后，即使滑得很快、
     * 距离很远，也按光标移动处理，避免把快速长距离移光标误判成滑动。
     * 纯点按没有进入 moved 分支，仍在 ACTION_UP 里按 click 处理。
     */
    private boolean isFlick(float ddx, float ddy, long durationMs) {
        if (multiFinger) return false;
        float distPx = (float) Math.hypot(ddx, ddy);
        long limit = PadPrefs.shortTouchSwipeMs(getContext());
        boolean ok = durationMs <= limit && distPx >= slop;
        if (Logs.isEnabled(getContext())) {
            Logs.w(getContext(), "flick", String.format(java.util.Locale.US,
                    "dist=%.1fdp dur=%dms limit=%dms -> %s",
                    distPx / density, durationMs, limit, ok ? "SWIPE" : "cursor"));
        }
        return ok;
    }

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacksAndMessages(null);
        if (spring != null) spring.cancel();
        super.onDetachedFromWindow();
    }
}
