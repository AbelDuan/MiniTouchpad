package com.mitp.pad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * 关于与开源声明。应用内必须能拿到：
 *  - 上游作者/仓库署名；
 *  - PolyForm Noncommercial 1.0.0 的完整正文（随 APK 打包在 res/raw）；
 *  - 商业授权说明与 Required Notice；
 *  - 本二次开发副本的源码地址。
 */
public class AboutActivity extends Activity {

    private static final String UPSTREAM =
            "https://github.com/eosed/VirtualTouchpad";
    private static final String FORK =
            "https://github.com/AbelDuan/MiniTouchpad";

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) dp(20);
        root.setPadding(pad, (int) dp(18), pad, (int) dp(40));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.displayCutout());
                top = bars.top; bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(v.getPaddingLeft(), top + (int) dp(10),
                    v.getPaddingRight(), bottom + (int) dp(10));
            return insets;
        });
        setContentView(scroll);
        styleWindow();

        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        android.graphics.drawable.GradientDrawable gd =
                new android.graphics.drawable.GradientDrawable();
        gd.setColors(new int[]{Ui.ACCENT, 0xFF5B9BFF});
        gd.setOrientation(android.graphics.drawable.GradientDrawable.Orientation.TL_BR);
        gd.setCornerRadius(dp(20));
        hero.setBackground(gd);
        hero.setPadding((int) dp(22), (int) dp(22), (int) dp(22), (int) dp(20));
        TextView title = new TextView(this);
        title.setText("关于 · 开源声明");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setTypeface(title.getTypeface(), Typeface.BOLD);
        hero.addView(title);
        TextView ver = new TextView(this);
        ver.setText("迷你触控板  v" + AppInfo.versionName(this)
                + "  (" + AppInfo.versionCode(this) + ")");
        ver.setTextColor(0xEEFFFFFF);
        ver.setTextSize(14);
        ver.setPadding(0, (int) dp(8), 0, 0);
        hero.addView(ver);
        root.addView(hero);

        LinearLayout c1 = Ui.card(this);
        c1.addView(Ui.section(this, "上游项目与署名"));
        c1.addView(body("迷你触控板基于 eosed 的 VirtualTouchpad 二次开发。"
                + "上游作者、版权与 Required Notice 全部保留。"));
        c1.addView(Ui.clickRow(this, "eosed / VirtualTouchpad",
                "原项目仓库与全部上游版本", () -> openUrl(UPSTREAM)));
        c1.addView(Ui.clickRow(this, "本副本源码",
                "MiniTouchpad（二次开发的改动）", () -> openUrl(FORK)));
        root.addView(c1);

        LinearLayout c2 = Ui.card(this);
        c2.addView(Ui.section(this, "许可声明"));
        c2.addView(body("Required Notice: Copyright (c) 2026 eosed "
                + "(https://github.com/eosed/VirtualTouchpad)\n\n"
                + "本项目采用双许可：\n"
                + "• 非商业用途：PolyForm Noncommercial License 1.0.0\n"
                + "• 商业用途：须另行取得原作者 eosed 的书面授权\n\n"
                + "上游代码是「源码公开（source-available）」而非 OSI 定义的开源软件："
                + "许可限制商业使用。这里完整附带许可证正文，任何分发副本都应同时保留"
                + "署名、Required Notice 与许可证。"));
        c2.addView(Ui.clickRow(this, "查看 PolyForm Noncommercial 1.0.0 全文",
                "随 APK 打包的 res/raw/license.txt", () ->
                        showTextDialog("PolyForm Noncommercial License 1.0.0", R.raw.license)));
        c2.addView(Ui.clickRow(this, "查看商业授权说明",
                "LICENSE-COMMERCIAL.md", () ->
                        showTextDialog("商业使用授权", R.raw.license_commercial)));
        c2.addView(Ui.clickRow(this, "查看 NOTICE",
                "版权、署名与二次开发说明", () ->
                        showTextDialog("NOTICE", R.raw.notice)));
        c2.addView(Ui.clickRow(this, "查看 Shizuku API 许可证",
                "MIT · RikkaW", () ->
                        showTextDialog("Shizuku API (MIT)", R.raw.shizuku_license)));
        root.addView(c2);

        LinearLayout c3 = Ui.card(this);
        c3.addView(Ui.section(this, "本副本的改动"));
        c3.addView(body("• 新的触控板界面、手势与设置页\n"
                + "• HyperEdge 侧边手势开关接口与按侧/按位置显示\n"
                + "• Root 自动开启无障碍、开机恢复与保活\n"
                + "• 应用名单支持黑名单/白名单、搜索、系统应用筛选\n"
                + "• 避开系统底部导航栏、长按不再误触小爱\n"
                + "• 8 方向快速滑动，上下/左右距离、速度与短触时长可调，结束光标可选起点或终点"));
        c3.addView(body("第三方库：无。仅使用 Android SDK 与 Java 标准库。"));
        root.addView(c3);

        TextView foot = new TextView(this);
        foot.setText("源码公开 · 保留署名 · 非商业免费使用；商业使用请联系原作者");
        foot.setTextColor(Ui.SUB);
        foot.setTextSize(12);
        foot.setGravity(android.view.Gravity.CENTER);
        foot.setPadding(0, (int) dp(16), 0, 0);
        root.addView(foot);
    }

    private TextView body(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(0xFF3D424C);
        t.setTextSize(14);
        t.setLineSpacing(0, 1.35f);
        t.setPadding((int) dp(4), (int) dp(8), (int) dp(4), (int) dp(8));
        return t;
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show();
        }
    }

    private void showTextDialog(String title, int rawId) {
        String text;
        try {
            Resources res = getResources();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    res.openRawResource(rawId), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            text = sb.toString();
        } catch (Exception e) {
            text = "读取许可证失败：" + e;
        }
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(0xFF222222);
        tv.setPadding((int) dp(18), (int) dp(8), (int) dp(18), (int) dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(sv)
                .setPositiveButton("关闭", null)
                .show();
    }

    private void styleWindow() {
        Window w = getWindow();
        if (w == null) return;
        View dv = w.getDecorView();
        if (dv != null && Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController ctl = dv.getWindowInsetsController();
            if (ctl != null) ctl.setSystemBarsAppearance(
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        }
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }
}
