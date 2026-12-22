package com.mitp.pad;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;

/**
 * 屏幕光标：经典实心、冰透玻璃，以及一个墨色三角鼠标箭头。
 * 箭头参考 Android 鼠标指针的干净轮廓，自绘为矢量；点击热点在箭头尖端。
 */
class CursorView extends View {

    static final int STYLE_CLASSIC = 0;
    static final int STYLE_CLEAR_GLASS = 1;
    static final int STYLE_ARROW_DARK = 2;
    static final int STYLE_COUNT = 3;

    static final String[] STYLE_LABELS = {
            "经典实心", "冰透玻璃", "墨色箭头"
    };
    static final String[] STYLE_NOTES = {
            "纯白圆点与细描边",
            "冰透冷白玻璃，细边与单点高光",
            "深色填充、白色细边，轻巧的鼠标箭头"
    };

    /** 箭头尖端离光标窗口左上角的距离；服务端用同一偏移对齐点击热点。 */
    static final float ARROW_TIP_DP = 2.5f;

    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private int style = STYLE_CLASSIC;
    private int opacityPercent = 100;

    CursorView(Context c) {
        super(c);
        setWillNotDraw(false);
    }

    static boolean isPointerStyle(int style) {
        return style == STYLE_ARROW_DARK;
    }

    void setCursorStyle(int style) {
        this.style = Math.max(0, Math.min(STYLE_COUNT - 1, style));
        invalidate();
    }

    void setCursorOpacity(int percent) {
        opacityPercent = Math.max(20, Math.min(100, percent));
        super.setAlpha(opacityPercent / 100f);
        invalidate();
    }

    int getCursorStyle() { return style; }
    int getCursorOpacity() { return opacityPercent; }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f, cy = h / 2f;
        float edge = Math.min(w, h) / 2f - 3f * density();
        if (edge <= 1f) return;
        switch (style) {
            case STYLE_CLEAR_GLASS:
                drawClearGlass(canvas, cx, cy, edge);
                break;
            case STYLE_ARROW_DARK:
                drawArrow(canvas);
                break;
            default:
                drawClassic(canvas, cx, cy, edge);
                break;
        }
    }

    private void drawClassic(Canvas c, float cx, float cy, float edge) {
        float r = edge + density();
        resetPaint();
        p.setStyle(Paint.Style.FILL);
        p.setColor(Color.argb(235, 255, 255, 255));
        c.drawCircle(cx, cy, r, p);

        resetPaint();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.25f * density());
        p.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                new int[]{0xB3212833, 0x611A2029},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, Math.max(2f, r - 0.65f * density()), p);
    }

    private void drawClearGlass(Canvas c, float cx, float cy, float edge) {
        float r = edge * 0.89f;
        c.save();
        circularClip(c, cx, cy, r);

        resetPaint();
        p.setStyle(Paint.Style.FILL);
        p.setShader(new RadialGradient(cx - r * 0.28f, cy - r * 0.35f, r * 1.55f,
                new int[]{
                        0x40FFFFFF, 0x24FFFFFF, 0x2E83BDD5,
                        0x662B5068, 0xB8E9F7FF
                },
                new float[]{0f, 0.32f, 0.64f, 0.89f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r, p);

        resetPaint();
        p.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                new int[]{0x00000000, 0x33172D3D},
                new float[]{0.46f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r, p);

        resetPaint();
        p.setShader(new RadialGradient(cx - r * 0.42f, cy - r * 0.48f, r * 0.72f,
                new int[]{0xB8FFFFFF, 0x26FFFFFF, 0x00FFFFFF},
                new float[]{0f, 0.42f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r, p);
        c.restore();

        resetPaint();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(Math.max(1.05f * density(), r * 0.085f));
        p.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                new int[]{0xF2FFFFFF, 0x9988C8E4},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawCircle(cx, cy, r - p.getStrokeWidth() * 0.35f, p);

        c.save();
        c.rotate(-32f, cx, cy);
        resetPaint();
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(cx - r * 0.70f, cy - r * 0.46f,
                cx - r * 0.16f, cy - r * 0.32f,
                new int[]{0xBAFFFFFF, 0x00FFFFFF},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawOval(cx - r * 0.70f, cy - r * 0.53f,
                cx - r * 0.16f, cy - r * 0.34f, p);
        c.restore();
    }

    /** 鼠标箭头轮廓，尖端在 (ARROW_TIP_DP, ARROW_TIP_DP)。 */
    private Path arrowPath() {
        float tip = ARROW_TIP_DP * density();
        float u = Math.min(getWidth(), getHeight()) - tip * 2f - 2f * density();
        Path path = new Path();
        path.moveTo(tip, tip);
        path.lineTo(tip, tip + u * 0.86f);
        path.lineTo(tip + u * 0.22f, tip + u * 0.68f);
        path.lineTo(tip + u * 0.38f, tip + u * 0.98f);
        path.lineTo(tip + u * 0.55f, tip + u * 0.89f);
        path.lineTo(tip + u * 0.38f, tip + u * 0.60f);
        path.lineTo(tip + u * 0.80f, tip + u * 0.52f);
        path.close();
        return path;
    }

    private void drawArrow(Canvas c) {
        Path path = arrowPath();
        float tip = ARROW_TIP_DP * density();
        float u = Math.min(getWidth(), getHeight()) - tip * 2f - 2f * density();
        float d = density();

        c.save();
        c.translate(0.35f * d, 0.65f * d);
        resetPaint();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(d * 2.0f);
        p.setColor(0x66000000);
        c.drawPath(path, p);
        c.restore();

        resetPaint();
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeWidth(d * 2.3f);
        p.setColor(0xFFF7FAFF);
        c.drawPath(path, p);

        resetPaint();
        p.setStyle(Paint.Style.FILL);
        p.setShader(new LinearGradient(tip, tip, tip + u * 0.8f, tip + u * 0.75f,
                new int[]{0xFF353C48, 0xFF12161D},
                new float[]{0f, 1f}, Shader.TileMode.CLAMP));
        c.drawPath(path, p);
    }

    private void resetPaint() {
        p.reset();
        p.setAntiAlias(true);
    }

    private void circularClip(Canvas c, float cx, float cy, float radius) {
        clip.reset();
        clip.addCircle(cx, cy, radius, Path.Direction.CW);
        c.clipPath(clip);
    }

    private float density() {
        return getResources().getDisplayMetrics().density;
    }
}
