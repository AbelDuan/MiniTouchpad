package com.mitp.pad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

/**
 * 位置录制演示页里的“屏幕预览 + 可拖动触控板”。宽度与真实屏幕 1:1，高度是页面
 * 分配的固定区域，展示真实屏幕底部一段；点保存时写入真实屏幕的绝对中心坐标。
 */
final class PositionPreviewView extends View {
    interface Listener {
        void onMoved(float xf, float yf);
        void onReleased(float xf, float yf);
    }

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF screen = new RectF();
    private float screenW = 1f, screenH = 1f;
    private float padSizePx = 400f;
    /** 固定演示区是真实屏幕的底部片段，本字段是该片段顶边在真实屏幕上的 y。 */
    private float cropTopPx;
    /** 底部不可放置区的实际像素（导航条 + 8dp），与服务的 clampPad 一致。 */
    private float bottomLimitPx;
    private float radius;
    private float xf = 0.80f, yf = 0.72f;
    private float leftXf = 0.20f, leftYf = 0.72f;
    private float rightXf = 0.80f, rightYf = 0.72f;
    private boolean hasLeft, hasRight;
    /** 收起半圆在真实屏幕上的纵向位置（像素）；-1=该侧未记忆。 */
    private int collapsedLeftY = -1, collapsedRightY = -1;
    private boolean dragging;
    private float dragTouchX, dragTouchY, dragOffX, dragOffY;
    private Listener listener;
    private int style = 0;
    private int alphaPercent = 72;

    PositionPreviewView(Context c) {
        super(c);
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        text.setColor(Color.WHITE);
        style = PadPrefs.style(c);
        alphaPercent = PadPrefs.alphaPercent(c);
        padSizePx = PadPrefs.sizeDp(c) * c.getResources().getDisplayMetrics().density;
    }

    void setListener(Listener l) { listener = l; }
    void setSourceScreen(int w, int h) {
        screenW = Math.max(1, w);
        screenH = Math.max(1, h);
        requestLayout();
        invalidate();
    }
    void setBottomLimit(float px) {
        bottomLimitPx = Math.max(0f, px);
        clampCurrentToBounds();
        invalidate();
    }
    void setCurrent(float x, float y) {
        xf = clamp01(x); yf = clamp01(y);
        clampCurrentToBounds();
        invalidate();
    }
    float xf() { return xf; }
    float yf() { return yf; }
    /** 当前圆心在真实屏幕上的绝对像素坐标（预览本身就是 1:1）。 */
    int centerPixelX() { return Math.round(xf * screenW); }
    int centerPixelY() { return Math.round(yf * screenH); }
    void setSaved(boolean hl, float lx, float ly, boolean hr, float rx, float ry) {
        hasLeft = hl; leftXf = clamp01(lx); leftYf = clamp01(ly);
        hasRight = hr; rightXf = clamp01(rx); rightYf = clamp01(ry);
        invalidate();
    }
    void setCollapsed(int leftY, int rightY) {
        collapsedLeftY = leftY;
        collapsedRightY = rightY;
        invalidate();
    }
    void setAppearance(int newStyle, int alphaPct) {
        style = newStyle; alphaPercent = Math.max(10, alphaPct);
        clampCurrentToBounds();
        invalidate();
    }

    private static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = Math.max(1, MeasureSpec.getSize(wSpec));
        int h = Math.max(1, MeasureSpec.getSize(hSpec));
        // 页面给多少高度就用多少高度。演示屏是固定的底部切片，
        // 不再按完整屏幕比例换算，也不放进滚动容器。
        setMeasuredDimension(w, h);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutScreenRect();
        clampCurrentToBounds();
        if (w != Math.round(screenW))
            Logs.w(getContext(), "rec", "preview width=" + w
                    + " screen=" + Math.round(screenW) + " (1:1 坐标预览)");
    }

    private void layoutScreenRect() {
        float availW = Math.max(1, getWidth() - getPaddingLeft() - getPaddingRight());
        float availH = Math.max(1, getHeight() - getPaddingTop() - getPaddingBottom());
        // 宽度与真实屏幕 1:1；演示区只展示屏幕底部这一段，绝不再缩放。
        screen.set(getPaddingLeft(), getPaddingTop(),
                getPaddingLeft() + availW, getPaddingTop() + availH);
        radius = Math.max(8f, padSizePx * 0.5f);
        cropTopPx = Math.max(0f, screenH - availH);
    }

    private void clampCurrentToBounds() {
        if (screen.width() <= 1f || screen.height() <= 1f) return;
        float vr = radius * PadView.visibleRadiusRatio(style);
        float minX = Math.min(0.49f, vr / screenW);
        // y 仍用真实屏幕的归一化位置保存，但可调整范围限定在这块固定演示区内。
        float minY = Math.min(0.49f, (cropTopPx + vr) / screenH);
        float maxY = Math.max(minY, 1f - vr / screenH - bottomLimitPx / screenH);
        xf = Math.max(minX, Math.min(1f - minX, xf));
        yf = Math.max(minY, Math.min(maxY, yf));
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        if (screen.width() <= 1f) layoutScreenRect();
        float corner = Math.min(screen.width(), screen.height()) * 0.045f;
        p.setAlpha(255); // setColor(半透明) 会改 Paint 的 alpha；shader 也要恢复满不透明
        p.setShader(new LinearGradient(screen.left, screen.top, screen.right, screen.bottom,
                new int[]{0xFF1B2436, 0xFF111827, 0xFF0B1020}, null, Shader.TileMode.CLAMP));
        p.setStyle(Paint.Style.FILL);
        c.drawRoundRect(screen, corner, corner, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(1.2f));
        p.setColor(0x30FFFFFF);
        c.drawRoundRect(screen, corner, corner, p);

        // 底部手势条按真实屏幕高度定位；顶部区域已被裁掉，所以不画假顶部条。
        p.setStyle(Paint.Style.FILL);
        p.setColor(0x30FFFFFF);
        float barY = screen.bottom - screenH * 0.045f;
        c.drawRoundRect(new RectF(screen.centerX() - screen.width() * 0.16f,
                barY, screen.centerX() + screen.width() * 0.16f,
                barY + dp(2.2f)), dp(2), dp(2), p);

        if (hasLeft) drawGhost(c, leftXf, leftYf, "左", 0xFF60A5FA);
        if (hasRight) drawGhost(c, rightXf, rightYf, "右", 0xFFF59E0B);
        // 位置录制页同时展示收起到左右侧边后的记忆位置；它们与展开位置一样，
        // 由当前屏幕状态和左右侧别独立分类。
        if (collapsedLeftY >= 0) drawCollapsed(c, true, collapsedLeftY);
        if (collapsedRightY >= 0) drawCollapsed(c, false, collapsedRightY);
        drawPad(c, xf, yf);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private void drawGhost(Canvas c, float xf, float yf, String label, int color) {
        float cx = screen.left + xf * screenW;
        float cy = screen.top + yf * screenH - cropTopPx;
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(withAlpha(color, 0.10f));
        c.drawCircle(cx, cy, radius * 0.72f, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(1.5f));
        p.setColor(withAlpha(color, 0.75f));
        c.drawCircle(cx, cy, radius * 0.72f, p);
        text.setTextSize(Math.max(dp(10), radius * 0.32f));
        text.setColor(withAlpha(color, 0.95f));
        c.drawText(label, cx, cy + text.getTextSize() * 0.35f, text);
    }

    private void drawPad(Canvas c, float xf, float yf) {
        float cx = screen.left + xf * screenW;
        float cy = screen.top + yf * screenH - cropTopPx;
        float r = radius;
        float a = Math.max(0.35f, alphaPercent / 100f);
        p.setShader(null);
        if (style != PadView.STYLE_KNOB) {
            // 只显示摇杆时外圈画不出来，允许窗口超出屏幕；双环/透明按钮才需要整圆在内。
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(22, 255, 255, 255));
            c.drawCircle(cx, cy, r, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1f));
            p.setColor(Color.argb(48, 255, 255, 255));
            c.drawCircle(cx, cy, r - dp(0.5f), p);
        }

        if (style == PadView.STYLE_FLAT_BUTTON) {
            float br = Math.max(dp(6), r * 0.94f);
            p.setShader(new RadialGradient(cx, cy, br,
                    new int[]{Color.argb((int) (14 * a), 255, 255, 255),
                            Color.argb((int) (11 * a), 255, 255, 255),
                            Color.argb((int) (52 * a), 0, 0, 0),
                            Color.argb((int) (26 * a), 255, 255, 255)},
                    new float[]{0f, .72f, .965f, 1f}, Shader.TileMode.CLAMP));
            p.setAlpha(255);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy, br, p);
            p.setShader(null);
            return;
        }
        float knobRatio = style == PadView.STYLE_DUAL ? 0.62f : 0.38f;
        float kr = r * knobRatio;
        if (style == PadView.STYLE_DUAL) {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(dp(2), r - kr));
            p.setColor(Color.argb((int) (48 * a), 255, 255, 255));
            c.drawCircle(cx, cy, (r + kr) / 2f, p);
        }
        p.setShader(new RadialGradient(cx - kr * 0.3f, cy - kr * 0.35f, kr * 1.25f,
                new int[]{Color.argb((int) (245 * a), 255, 255, 255),
                        Color.argb((int) (205 * a), 198, 204, 216)},
                null, Shader.TileMode.CLAMP));
        p.setAlpha(255);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, kr, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(dp(1.2f), kr * 0.06f));
        p.setColor(Color.argb((int) (120 * a), 0, 0, 0));
        c.drawCircle(cx, cy, kr - dp(0.6f), p);
    }

    private void drawCollapsed(Canvas c, boolean left, int yPx) {
        // 演示板是真实屏幕的底部切片。若收起位置高于当前切片，就在顶部用 ↑
        // 标明该侧确实还有一条更高的记忆位置，避免把它误画成实际位置。
        float actualCy = screen.top + yPx - cropTopPx;
        boolean above = actualCy < screen.top + dp(4);
        float cy = Math.max(screen.top + dp(10),
                Math.min(screen.bottom - dp(18), actualCy));
        float r = Math.max(dp(12), radius * 0.62f);
        RectF arc = new RectF(screen.left - r, cy - r, screen.left + r, cy + r);
        if (!left) arc.offsetTo(screen.right - r, cy - r);
        p.setShader(null);
        p.setStyle(Paint.Style.FILL);
        p.setColor(withAlpha(0xFF34D399, 0.22f));
        c.save();
        c.clipRect(screen);
        c.drawArc(arc,
                left ? -90f : 90f, 180f, true, p);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(dp(1.4f));
        p.setColor(withAlpha(0xFF34D399, 0.9f));
        c.drawArc(arc,
                left ? -90f : 90f, 180f, false, p);
        c.restore();
        text.setTextSize(Math.max(dp(9), r * 0.24f));
        text.setColor(0xFF34D399);
        float tx = left ? screen.left + r * 0.44f : screen.right - r * 0.44f;
        c.drawText(above ? "收↑" : "收", tx,
                cy + text.getTextSize() * 0.35f, text);
    }

    private static int withAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(255 * alpha)));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private void moveTo(float touchX, float touchY) {
        float vr = radius * PadView.visibleRadiusRatio(style);
        float minX = Math.min(0.49f, vr / screenW);
        float minY = Math.min(0.49f, (cropTopPx + vr) / screenH);
        float maxY = Math.max(minY, 1f - vr / screenH - bottomLimitPx / screenH);
        xf = Math.max(minX, Math.min(1f - minX,
                (touchX - screen.left) / screenW));
        yf = Math.max(minY, Math.min(maxY,
                (cropTopPx + touchY - screen.top) / screenH));
        invalidate();
        if (listener != null) listener.onMoved(xf, yf);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                float r = Math.max(8f, radius);
                float cx = screen.left + xf * screenW;
                float cy = screen.top + yf * screenH - cropTopPx;
                if (!screen.contains(x, y)
                        || Math.hypot(x - cx, y - cy) > r * 1.35f) return false;
                dragging = true;
                dragTouchX = x; dragTouchY = y;
                dragOffX = cx - x; dragOffY = cy - y;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return false;
                moveTo(x + dragOffX, y + dragOffY);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!dragging) return false;
                dragging = false;
                getParent().requestDisallowInterceptTouchEvent(false);
                if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    moveTo(x + dragOffX, y + dragOffY);
                    if (listener != null) listener.onReleased(xf, yf);
                }
                return true;
        }
        return super.onTouchEvent(e);
    }
}
