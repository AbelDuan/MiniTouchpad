package com.mitp.pad;

import android.content.Context;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;

/**
 * 收起态的独立触摸代理。只覆盖图标附近的一小块区域，负责：
 *  - 短促点按：唤出；
 *  - 朝屏幕内侧的水平滑出：唤出；
 *  - 长按解锁后上下拖动：移动收起图标的位置；解锁时就震动；
 *  - 其他方向、未达到长按时长的按住、多指：忽略。
 * 视觉悬浮板在收起态设为不可触摸，因此图标以外的侧边区域可以正常滑动。
 */
class CollapsedTouchView extends View {

    interface Listener {
        void onSummon();
        /** 长按达到可移动阈值：此时只反馈，尚未开始拖动。 */
        void onMoveReady();
        void onVerticalDragStart();
        void onVerticalDrag(float totalDy);
        void onVerticalDragEnd();
    }

    private static final int MODE_NONE = 0;
    private static final int MODE_VERTICAL = 1;
    private static final int MODE_OUTWARD = 2;
    private static final int MODE_IGNORE = 3;
    private static final long TAP_MAX_MS = 300L;

    private final boolean onLeft;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final long longPressMs;
    private final float axisSlop;
    private final float tapSlop;
    private static final float TAP_SLOP_DP = 12f;
    private static final float AXIS_SLOP_DP = 10f;

    private boolean active;
    private int mode = MODE_NONE;
    private boolean multi;
    private boolean moveReady;
    private long downTime;
    private float downRawX, downRawY;

    private final Runnable moveReadyRunnable = new Runnable() {
        @Override public void run() {
            if (!active || multi || mode != MODE_NONE) return;
            moveReady = true;
            if (listener != null) listener.onMoveReady();
        }
    };

    CollapsedTouchView(Context c, boolean onLeft, long longPressMs, Listener listener) {
        super(c);
        this.onLeft = onLeft;
        this.listener = listener;
        this.longPressMs = Math.max(1L, longPressMs);
        float density = c.getResources().getDisplayMetrics().density;
        axisSlop = AXIS_SLOP_DP * density;
        // 点击也要求更小的位移，给上下拖动留出明确的独立区间。
        tapSlop = TAP_SLOP_DP * density;
        setBackgroundColor(Color.TRANSPARENT);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                active = true;
                mode = MODE_NONE;
                multi = false;
                moveReady = false;
                downTime = e.getEventTime();
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                handler.removeCallbacks(moveReadyRunnable);
                handler.postDelayed(moveReadyRunnable, longPressMs);
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                handler.removeCallbacks(moveReadyRunnable);
                if (active) {
                    multi = true;
                    if (mode == MODE_VERTICAL) {
                        mode = MODE_IGNORE;
                        if (listener != null) listener.onVerticalDragEnd();
                    }
                    mode = MODE_IGNORE;
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (!active) return true;
                float dx = e.getRawX() - downRawX;
                float dy = e.getRawY() - downRawY;
                if (mode == MODE_NONE) {
                    if (moveReady) {
                        if (Math.abs(dy) > Math.abs(dx) * 1.15f && Math.abs(dy) >= axisSlop) {
                            mode = MODE_VERTICAL;
                            if (listener != null) listener.onVerticalDragStart();
                            if (listener != null) listener.onVerticalDrag(dy);
                        } else if (Math.abs(dx) >= axisSlop
                                || (float) Math.hypot(dx, dy) >= tapSlop) {
                            // 长按解锁后只接受上下拖动；横向动作不再当作唤出轻扫。
                            mode = MODE_IGNORE;
                        }
                    } else if (Math.abs(dx) >= axisSlop
                            && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        boolean inward = onLeft ? dx > 0f : dx < 0f;
                        mode = inward ? MODE_OUTWARD : MODE_IGNORE;
                        handler.removeCallbacks(moveReadyRunnable);
                    } else if ((float) Math.hypot(dx, dy) >= tapSlop) {
                        // 还没长按够就明显移动：不进入可拖动状态，避免误触。
                        mode = MODE_IGNORE;
                        handler.removeCallbacks(moveReadyRunnable);
                    }
                } else if (mode == MODE_VERTICAL) {
                    if (listener != null) listener.onVerticalDrag(dy);
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                return true;
            case MotionEvent.ACTION_UP: {
                if (!active) return true;
                handler.removeCallbacks(moveReadyRunnable);
                boolean tap = mode == MODE_NONE && !multi && !moveReady
                        && (float) Math.hypot(e.getRawX() - downRawX,
                        e.getRawY() - downRawY) <= tapSlop
                        && e.getEventTime() - downTime <= TAP_MAX_MS;
                int endMode = mode;
                boolean wasMulti = multi;
                active = false;
                mode = MODE_NONE;
                multi = false;
                moveReady = false;
                if (endMode == MODE_VERTICAL) {
                    if (listener != null) listener.onVerticalDragEnd();
                } else if (!wasMulti && (tap || endMode == MODE_OUTWARD)) {
                    if (listener != null) listener.onSummon();
                }
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                handler.removeCallbacks(moveReadyRunnable);
                if (mode == MODE_VERTICAL && listener != null) listener.onVerticalDragEnd();
                active = false;
                mode = MODE_NONE;
                multi = false;
                moveReady = false;
                return true;
            default:
                return true;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(moveReadyRunnable);
        active = false;
        mode = MODE_NONE;
        multi = false;
        moveReady = false;
        super.onDetachedFromWindow();
    }
}
