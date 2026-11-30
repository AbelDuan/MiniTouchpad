package com.mitp.pad;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

/** MIUIX 风格 UI 构件：圆角卡片、分组标题、带数值的滑块行、开关行。纯原生，无第三方依赖。 */
final class Ui {

    static final int ACCENT = 0xFF2E7CF6;      // MIUI 蓝
    static final int BG = 0xFFF4F5F7;
    static final int CARD = 0xFFFFFFFF;
    static final int TEXT = 0xFF1A1A1C;
    static final int SUB = 0xFF8A8F99;
    static final int WARN = 0xFFE08A2E;
    static final int TRACK = 0xFFE3E6EC;

    private Ui() {}

    private static float dp(Context c, float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    static GradientDrawable round(int color, float radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    static LinearLayout card(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackground(round(CARD, 16, c));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) dp(c, 12);
        l.setLayoutParams(lp);
        l.setPadding((int) dp(c, 18), (int) dp(c, 8), (int) dp(c, 18), (int) dp(c, 8));
        return l;
    }

    static TextView section(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(ACCENT);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) dp(c, 20);
        lp.leftMargin = (int) dp(c, 4);
        lp.bottomMargin = (int) dp(c, 2);
        t.setLayoutParams(lp);
        return t;
    }

    interface SeekChange { void on(int value); }
    interface Toggle { void on(boolean v); }
    interface Click { void on(); }

    /** 带标题 + 当前数值的滑块行。settle 在松手时调用（重建窗口这类重活放这里）。 */
    static View seekRow(Context c, String label, String unit, int min, int max,
                        int init, SeekChange cb, SeekChange settle) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, (int) dp(c, 10), 0, (int) dp(c, 6));

        LinearLayout head = new LinearLayout(c);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(c);
        name.setText(label);
        name.setTextColor(TEXT);
        name.setTextSize(15);
        name.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView value = new TextView(c);
        value.setTextColor(ACCENT);
        value.setTextSize(14);
        value.setTypeface(value.getTypeface(), android.graphics.Typeface.BOLD);
        value.setText(init + unit);
        head.addView(name);
        head.addView(value);
        row.addView(head);

        SeekBar sb = new SeekBar(c);
        sb.setMax(max - min);
        sb.setProgress(init - min);
        sb.setThumb(tintThumb(c));
        sb.setProgressDrawable(progressDrawable(c));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int v = min + p;
                value.setText(v + unit);
                if (fromUser) cb.on(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) {
                if (settle != null) settle.on(min + s.getProgress());
            }
        });
        row.addView(sb, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /** 两参数重载：不需要松手回调时用。 */
    static View seekRow(Context c, String label, String unit, int min, int max,
                        int init, SeekChange cb) {
        return seekRow(c, label, unit, min, max, init, cb, null);
    }

    /** 开关行，右侧 Switch。 */
    static View switchRow(Context c, String label, String sub, boolean init, Toggle cb) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int) dp(c, 12), 0, (int) dp(c, 12));
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(c);
        name.setText(label);
        name.setTextColor(TEXT);
        name.setTextSize(15);
        texts.addView(name);
        if (sub != null && !sub.isEmpty()) {
            TextView s = new TextView(c);
            s.setText(sub);
            s.setTextColor(SUB);
            s.setTextSize(12);
            texts.addView(s);
        }
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(texts);
        Switch sw = new Switch(c);
        sw.setChecked(init);
        sw.setOnCheckedChangeListener((b, v) -> cb.on(v));
        row.addView(sw);
        return row;
    }

    /**
     * 同上，但直接把行挂进 parent 并返回 Switch 本身，
     * 便于探测到 Root 后程序化地把开关拨到「开」。
     */
    static Switch switchRowInto(Context c, LinearLayout parent, String label, String sub,
                                boolean init, Toggle cb) {
        View row = switchRow(c, label, sub, init, cb);
        parent.addView(row);
        return (Switch) ((LinearLayout) row).getChildAt(1);
    }

    /** 可点击的列表项（右侧带箭头）。 */
    static View clickRow(Context c, String label, String sub, Click cb) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int) dp(c, 13), 0, (int) dp(c, 13));
        LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(c);
        name.setText(label);
        name.setTextColor(TEXT);
        name.setTextSize(15);
        texts.addView(name);
        if (sub != null && !sub.isEmpty()) {
            TextView s = new TextView(c);
            s.setText(sub);
            s.setTextColor(SUB);
            s.setTextSize(12);
            texts.addView(s);
        }
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(texts);
        TextView arrow = new TextView(c);
        arrow.setText("›");
        arrow.setTextColor(SUB);
        arrow.setTextSize(24);
        row.addView(arrow);
        row.setOnClickListener(v -> cb.on());
        return row;
    }

    /** 说明文字。 */
    static TextView note(Context c, String text) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextColor(SUB);
        t.setTextSize(12);
        t.setLineSpacing(0, 1.35f);
        t.setPadding((int) dp(c, 4), (int) dp(c, 8), (int) dp(c, 4), (int) dp(c, 4));
        return t;
    }

    private static android.graphics.drawable.Drawable tintThumb(Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(ACCENT);
        d.setSize((int) dp(c, 18), (int) dp(c, 18));
        d.setStroke((int) dp(c, 2), CARD);
        return d;
    }

    private static android.graphics.drawable.Drawable progressDrawable(Context c) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(c, 3));
        bg.setColor(TRACK);
        android.graphics.drawable.ClipDrawable clip = new android.graphics.drawable.ClipDrawable(
                new GradientDrawable() {{ setCornerRadius(dp(c, 3)); setColor(ACCENT); }},
                Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
        return new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{bg, clip});
    }
}
