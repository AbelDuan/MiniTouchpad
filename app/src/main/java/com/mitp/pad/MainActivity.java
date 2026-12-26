package com.mitp.pad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import rikka.shizuku.Shizuku;

/** MIUIX 风格设置页。所有控件用 Ui 帮助类动态构建。 */
public class MainActivity extends Activity {

    private TextView tvStatus;
    private TextView tvRoot;
    private static final int REQ_SHIZUKU = 4611;
    private final Shizuku.OnRequestPermissionResultListener shizukuListener =
            (requestCode, grantResult) -> {
                if (requestCode != REQ_SHIZUKU) return;
                runOnUiThread(() -> {
                    toast(grantResult == PackageManager.PERMISSION_GRANTED
                            ? "Shizuku 已授权" : "Shizuku 授权被拒绝");
                    reprobeRoot();
                });
            };
    /** Root 是否已探测到（界面据此决定能否直接启用无障碍）。 */
    private boolean rootReady;
    /** Root 总开关的 Switch 引用，探测成功后程序化拨开。 */
    private android.widget.Switch swRoot;
    private android.widget.Switch swMaster;
    private boolean suppressMasterToggle;
    /** 程序化 setChecked 时抑制回调，避免递归触发。 */
    private boolean suppressRootToggle;
    private static final String[] STYLE_LABELS = {
            "立体 · 中心小摇杆", "透明按钮", "立体 · 双环"
    };
    private View styleRow;
    private View cursorStyleRow;
    private CursorView cursorPreview;
    private TextView cursorPreviewSummary;
    private TextView tvPosSummary;
    private ScrollView scrollRoot;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        try {
            Shizuku.addRequestPermissionResultListener(shizukuListener);
        } catch (Throwable ignored) {
        }

        ScrollView scroll = new ScrollView(this);
        scrollRoot = scroll;
        scroll.setBackgroundColor(Ui.BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) dp(20);
        root.setPadding(pad, (int) dp(16), pad, (int) dp(40));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        // targetSdk 35+ 强制 edge-to-edge：系统栏不再自动让位，必须自己吃掉 insets，
        // 否则顶部标题压到状态栏上、底部内容被导航条/手势条盖住。
        applyInsets(scroll);
        setContentView(scroll);
        // DecorView 已创建，此时才能安全设置系统栏外观
        applyWindowStyle();

        // ---------- 顶部标题卡 ----------
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable gd = new GradientDrawable();
        gd.setColors(new int[]{Ui.ACCENT, 0xFF5B9BFF});
        gd.setOrientation(GradientDrawable.Orientation.TL_BR);
        gd.setCornerRadius(dp(20));
        hero.setBackground(gd);
        hero.setPadding((int) dp(22), (int) dp(22), (int) dp(22), (int) dp(20));
        TextView title = new TextView(this);
        title.setText("迷你触控板");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        hero.addView(title);
        tvStatus = new TextView(this);
        tvStatus.setTextColor(0xEEFFFFFF);
        tvStatus.setTextSize(13);
        tvStatus.setPadding(0, (int) dp(6), 0, 0);
        hero.addView(tvStatus);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        root.addView(hero, hp);

        addServiceCard(root);
        addGestureCard(root);
        addAppearanceCard(root);
        addPositionCard(root);
        addSceneCard(root);
        root.addView(buildRootCard());
        addOtherCard(root);

        refresh();
        if (b != null) {
            final int restoreY = b.getInt("main_scroll_y", 0);
            scroll.post(() -> scroll.scrollTo(0, restoreY));
        }
        // 先探测 Root：已授权就后台直接启用无障碍，不用跳系统设置、也不弹引导；
        // 探测失败才走手动引导。
        startRootProbe();
    }

    // ------------------------------------------------------------------ 系统栏

    /**
     * targetSdk 35+ 强制 edge-to-edge，setStatusBarColor 已失效。
     * 顶部背景是浅灰卡片区，因此把状态栏图标切成深色（LIGHT_STATUS_BARS）保证可读。
     *
     * 必须在 setContentView 之后调用：DecorView 尚未创建时
     * PhoneWindow.getInsetsController() 会抛 NullPointerException。
     */
    private void applyWindowStyle() {
        Window w = getWindow();
        View dv = w.getDecorView();
        if (dv == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController ctl = dv.getWindowInsetsController();
            if (ctl == null) return;
            ctl.setSystemBarsAppearance(
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        } else if (Build.VERSION.SDK_INT >= 23) {
            dv.setSystemUiVisibility(dv.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    /**
     * 把状态栏 / 导航条 / 挖孔的高度吃进滚动容器的 padding。
     * 顶部留状态栏 + 12dp，底部留导航条 + 12dp，内容就不会被系统栏压住。
     */
    private void applyInsets(View v) {
        v.setOnApplyWindowInsetsListener((view, insets) -> {
            int top, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        android.view.WindowInsets.Type.systemBars()
                                | android.view.WindowInsets.Type.displayCutout());
                top = bars.top;
                bottom = bars.bottom;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
            }
            int extra = (int) dp(12);
            view.setPadding(view.getPaddingLeft(), top + extra,
                    view.getPaddingRight(), bottom + extra);
            return insets;
        });
        v.requestApplyInsets();
    }

    // ----------------------------------------------------------------- 分类设置卡

    private TextView subHeader(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFF4B5563);
        t.setTextSize(12);
        t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        t.setPadding((int) dp(4), (int) dp(14), 0, (int) dp(2));
        return t;
    }

    private static void setRowSubtitle(View row, String text) {
        if (!(row instanceof LinearLayout)) return;
        View texts = ((LinearLayout) row).getChildAt(0);
        if (!(texts instanceof LinearLayout)) return;
        View sub = ((LinearLayout) texts).getChildAt(1);
        if (sub instanceof TextView) ((TextView) sub).setText(text);
    }

    /** 1 · 开关与服务。 */
    private void addServiceCard(LinearLayout root) {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "1 · 开关与服务"));
        c.addView(Ui.clickRow(this, "无障碍服务（必须开启）",
                "悬浮板绘制、点击注入、场景隐藏判断都依赖它", () ->
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        swMaster = Ui.switchRowInto(this, c, "当前屏幕总开关",
                "内/外屏各记一份，互不影响；关闭会清掉本屏临时位置",
                PadPrefs.enabled(this), v -> {
                    if (suppressMasterToggle) return;
                    PadPrefs.setEnabled(this, v);
                    PadAccessibilityService.applyEnabled(this);
                    if (v && !PadAccessibilityService.serviceEnabled(this)) promptA11y();
                    refresh();
                });
        c.addView(Ui.clickRow(this, "控制中心磁贴",
                "编辑控制中心 → 添加「迷你触控板」", this::showTileHelp));
        c.addView(Ui.clickRow(this, "HyperEdge 侧边动作",
                "动作列表选「虚拟触控板」；同侧开关、异侧归位", this::showHyperEdgeHelp));
        c.addView(Ui.note(this, "唤出只走磁贴、HyperEdge 动作和快捷方式，不占用系统边缘热区。"
                + "内屏和外屏的开关完全独立，折叠/展开后自动套用对应那一块屏的状态。"));
        root.addView(c);
    }

    /** 2 · 移动、快速滑动、按住与闲置。 */
    private void addGestureCard(LinearLayout root) {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "2 · 移动、快速滑动与按住"));

        c.addView(subHeader("光标移动"));
        c.addView(Ui.seekRow(this, "光标灵敏度", "%", 50, 400,
                PadPrefs.cursorSpeedPct(this),
                v -> PadPrefs.setCursorSpeedPct(this, v)));
        c.addView(Ui.seekRow(this, "抖动抑制", "档", 0, 8, PadPrefs.cursorDeadzoneDp(this),
                v -> PadPrefs.setCursorDeadzoneDp(this, v)));
        c.addView(Ui.note(this, "正常推光标时自动按手指速度调节：很慢时位移倍率连续降到约 32%，"
                + "更容易精确定位，速度上来后平滑恢复原速。按住拖动不套用这套精细减速。"
                + "「抖动抑制」是低速噪声门槛，调得越高，极慢移动越容易被过滤。"));

        c.addView(subHeader("滑动灵敏度"));
        c.addView(Ui.seekRow(this, "滑动灵敏度", "%", 20, 300,
                PadPrefs.swipeSensitivityPct(this),
                v -> PadPrefs.setSwipeSensitivityPct(this, v)));
        c.addView(Ui.note(this, "统一调节快速滑动与按住拖动：滑得越快，移动距离越大；"
                + "快速滑动还会缩短注入时间，等效力度更大。默认 100%，范围 20%–300%。"
                + "普通推光标由上面的「光标灵敏度」控制。"));

        c.addView(subHeader("多分屏边缘移动"));
        c.addView(Ui.seekRow(this, "多分屏移动速度", "%", 30, 150,
                PadPrefs.multiSplitExploreSpeedPct(this),
                v -> PadPrefs.setMultiSplitExploreSpeedPct(this, v)));
        c.addView(Ui.note(this, "普通光标顶到左右边缘后继续推或按住不松手时生效。"
                + "100% 是此前的基准速度，默认 70%（稍慢）；数值越小移动越慢。"
                + "3 个活跃 stage 时作用于三指横向平移，更多 stage 时作用于离屏 stage 的单步间隔。"));

        c.addView(subHeader("快速滑动（8 方向）"));
        c.addView(Ui.switchRow(this, "启用快速滑动",
                "按触控时长判定：短于设定时长且产生指向性移动才触发；纯点按为点击",
                PadPrefs.quickSwipeEnabled(this),
                v -> PadPrefs.setQuickSwipeEnabled(this, v)));
        c.addView(Ui.seekRow(this, "短触滑动时长", "ms", 60, 500,
                PadPrefs.shortTouchSwipeMs(this),
                v -> PadPrefs.setShortTouchSwipeMs(this, v)));
        c.addView(Ui.seekRow(this, "左右滑动距离", "dp", 40, 520,
                PadPrefs.quickSwipeDistanceHorizontalDp(this),
                v -> PadPrefs.setQuickSwipeDistanceHorizontalDp(this, v)));
        c.addView(Ui.seekRow(this, "上下滑动距离", "dp", 40, 520,
                PadPrefs.quickSwipeDistanceVerticalDp(this),
                v -> PadPrefs.setQuickSwipeDistanceVerticalDp(this, v)));
        c.addView(Ui.seekRow(this, "左右滑动速度", "%", 40, 400,
                PadPrefs.quickSwipeSpeedHorizontalPct(this),
                v -> PadPrefs.setQuickSwipeSpeedHorizontalPct(this, v)));
        c.addView(Ui.seekRow(this, "上下滑动速度", "%", 40, 400,
                PadPrefs.quickSwipeSpeedVerticalPct(this),
                v -> PadPrefs.setQuickSwipeSpeedVerticalPct(this, v)));
        c.addView(Ui.switchRow(this, "快速滑动后光标停在动作终点",
                "关=回到触发起始位置；开=停在注入滑动终点",
                PadPrefs.quickSwipeCursorAtEnd(this),
                v -> PadPrefs.setQuickSwipeCursorAtEnd(this, v)));
        c.addView(Ui.note(this, "是否触发只由触控时长决定：从落指到抬手不超过「短触滑动时长」"
                + "且已经产生指向性移动时，按快速滑动处理；纯点按仍是点击。"
                + "超过这个时长后，即使滑得很快、距离很远，也按光标移动处理，"
                + "避免快速长距离移光标被误判成滑动。"
                + "如果先停住等到「按住拖动触发延时」先发生，则进入拖动，不再按短触滑动处理。"
                + "「滑动距离」「滑动速度」决定注入动作：速度 % 越高注入越快，100% 为默认；"
                + "左右、上下独立，斜向按主轴取对应设置。"
                + "实际距离/时长仍会按手指扫动速度与「滑动灵敏度」缩放，"
                + "动作始终从触发起始时的光标位置开始。"));

        c.addView(subHeader("移动后静止单击"));
        c.addView(Ui.switchRow(this, "移动后静止单击",
                "光标移动后手指停住不动，延迟结束在光标处单击；不需抬手再点",
                PadPrefs.clickHoldEnabled(this),
                v -> PadPrefs.setClickHoldEnabled(this, v)));
        c.addView(Ui.seekRow(this, "静止单击延迟", "ms", 500, 3000,
                PadPrefs.clickHoldDelayMs(this),
                v -> PadPrefs.setClickHoldDelayMs(this, v)));
        c.addView(Ui.note(this, "移动过光标后，手指几乎停住并保持达到该延迟，就在当前光标位置单击一次。"
                + "延迟 500–3000ms，默认 1000ms；期间再次明显移动会重新计时。"
                + "用于避免长距离移动后抬手、触控板回位造成的手指位置不一致。"));

        c.addView(subHeader("按住 / 长按 / 文字选择"));
        c.addView(Ui.switchRow(this, "Root 直连按住拖动",
                "上游 v2.0.0 同款；没有 Root 时自动退回无障碍按住",
                PadPrefs.pressDrag(this), v -> {
                    PadPrefs.setPressDrag(this, v);
                    if (v) InjectorClient.ensure(this);
                    else {
                        PadAccessibilityService.releasePressNow(this);
                        InjectorClient.close();
                    }
                }));
        c.addView(Ui.seekRow(this, "按住拖动触发延时", "ms", 100, 800,
                PadPrefs.holdDragDelayMs(this),
                v -> PadPrefs.setHoldDragDelayMs(this, v)));
        c.addView(Ui.note(this, "手指按住后达到这个时间才在光标处按下并进入拖动。"
                + "默认 220ms；没有 Root 时回退到系统长按，实际至少 420ms。"));
        c.addView(Ui.switchRow(this, "点击后立即按住拖动",
                "点击后在很短时间内再次按住，可直接拖选文字，模拟鼠标点击后拖选",
                PadPrefs.tapDrag(this), v -> PadPrefs.setTapDrag(this, v)));
        c.addView(Ui.switchRow(this, "边缘持续拖动",
                "打开后，按住拖动到屏幕边缘并停住，会沿该边缘方向继续拖动；关闭则到达边缘就停下（需要 Root 直连按住拖动）",
                PadPrefs.edgeScrollEnabled(this),
                v -> PadPrefs.setEdgeScrollEnabled(this, v)));
        c.addView(Ui.note(this, "在≥3分屏里，普通滑动光标顶到最左或最右侧后，"
                + "继续朝该侧推，或停在边缘按住不松手，都会开始移动多分屏布局；"
                + "不需要额外按住拖动。反拉或抬手才停止。"
                + "该行为由≥3分屏状态自动启用，不依赖上面的「边缘持续拖动」开关。"));
        c.addView(Ui.seekRow(this, "按住拖动效率", "%", 40, 300,
                PadPrefs.holdDragSpeedPct(this), v -> PadPrefs.setHoldDragSpeedPct(this, v)));
        c.addView(Ui.seekRow(this, "长按挪板/收窗解锁", "ms", 1000, 5000,
                PadPrefs.padDragUnlockMs(this),
                v -> PadPrefs.setPadDragUnlockMs(this, v)));
        c.addView(Ui.note(this, "按住达到上面的触发延时后在光标处按下，移动即系统原生拖拽。"
                + "按住拖动距离会随手指滑动快慢和「滑动灵敏度」变化；"
                + "「按住拖动效率」是基础倍率。"
                + "按住可见摇杆（显示外圈时也可按住可见外圈）约 2 秒挪板：未明显移动才解锁；"
                + "解锁后移动整块板。内圈在解锁前仍可正常操作内容。"
                + "侧边收起的半圆小窗也在长按到这个时长时先震动提示可移动，之后才能上下拖动。"));
        c.addView(Ui.note(this, "触摸只在可见摇杆范围内生效；透明边、方形窗口角和键盘上的触摸"
                + "会原样交给下层应用或系统，不再被悬浮板拦截。"));
        c.addView(Ui.note(this, "键盘弹出时，只在可见手柄与键盘相交时上移到两者边缘对齐，"
                + "不额外留空；键盘变矮会回落到刚好不相交的位置，关闭后回到原来的位置。"));

        c.addView(subHeader("闲置贴边"));
        c.addView(Ui.switchRow(this, "闲置自动贴边",
                "关闭后触控板一直停在原位", PadPrefs.autoCollapse(this), v -> {
                    PadPrefs.setAutoCollapse(this, v);
                    if (!v) PadAccessibilityService.expandPad(this);
                    PadAccessibilityService.applyEnabled(this);
                }));
        c.addView(Ui.seekRow(this, "贴边等待时长", "s", 3, 60,
                PadPrefs.collapseSeconds(this),
                v -> PadPrefs.setCollapseSeconds(this, v),
                v -> PadAccessibilityService.rescheduleIdle(this)));
        c.addView(Ui.seekRow(this, "贴边后露出比例", "%", 10, 100,
                PadPrefs.edgeRevealPercent(this),
                v -> { PadPrefs.setEdgeRevealPercent(this, v);
                       PadAccessibilityService.previewEdgeReveal(this); }));
        c.addView(Ui.note(this, "闲置后贴到最近的左右边缘，只露出设定比例的可见圆；"
                + "点按或朝屏幕内轻扫立即展开，回到贴边前的位置与透明度；长按解锁后上下拖动可移动收起图标，"
                + "但不会改变点击展开后的位置。收起位置会按当前内外屏状态、横竖方向以及左侧/右侧分类记住。"
                + "收起时只有图标上下各留约一成高度的触摸区，其他侧边区域不受影响。"));
        root.addView(c);
    }

    /** 3 · 外观。 */
    private void addAppearanceCard(LinearLayout root) {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "3 · 外观"));
        styleRow = Ui.clickRow(this, "外观样式", STYLE_LABELS[PadPrefs.style(this)],
                this::chooseStyle);
        c.addView(styleRow);
        c.addView(Ui.seekRow(this, "悬浮板尺寸", "dp", 60, 500,
                PadPrefs.sizeDp(this), v -> PadPrefs.setSizeDp(this, v),
                v -> PadAccessibilityService.applyEnabled(this)));
        c.addView(Ui.seekRow(this, "透明度", "%", 10, 100,
                PadPrefs.alphaPercent(this),
                v -> { PadPrefs.setAlphaPercent(this, v);
                       PadAccessibilityService.refreshAppearance(this); }));
        c.addView(Ui.seekRow(this, "外环相对透明度（立体双环）", "%", 10, 100,
                PadPrefs.ringAlphaPercent(this),
                v -> { PadPrefs.setRingAlphaPercent(this, v);
                       PadAccessibilityService.refreshAppearance(this); }));
        c.addView(Ui.note(this, "透明按钮是一整个圆的透明按钮，边缘只有一点阴影；"
                + "立体双环的内圈已放大，外圈只是窄边；中心小摇杆是默认形态。"
                + "整体「透明度」会同时带动外环一起变淡，这个外环滑块只在整体之上再微调。"));
        c.addView(Ui.note(this, "闲置贴边的位置、露出比例在「2 · 移动…」卡片里设置；"
                + "贴边不算完全隐藏，不会清掉临时位置。"));

        c.addView(subHeader("光标"));
        c.addView(buildCursorPreviewRow());
        cursorStyleRow = Ui.clickRow(this, "光标样式",
                cursorStyleSummary(PadPrefs.cursorStyle(this)), this::chooseCursorStyle);
        c.addView(cursorStyleRow);
        c.addView(Ui.seekRow(this, "光标尺寸", "dp", 10, 96,
                PadPrefs.cursorSizeDp(this),
                v -> {
                    PadPrefs.setCursorSizeDp(this, v);
                    PadAccessibilityService.refreshCursorAppearance(this);
                    updateCursorPreview();
                }));
        c.addView(Ui.seekRow(this, "光标透明度", "%", 20, 100,
                PadPrefs.cursorOpacityPercent(this),
                v -> {
                    PadPrefs.setCursorOpacityPercent(this, v);
                    PadAccessibilityService.refreshCursorAppearance(this);
                    updateCursorPreview();
                }));
        c.addView(Ui.note(this, "光标只保留经典实心、冰透玻璃和墨色鼠标箭头三种；"
                + "墨色箭头是自绘矢量，点击热点在尖端。"
                + "光标尺寸独立于悬浮板，范围 10–96dp；"
                + "光标透明度会连同描边、高光和阴影一起变化。"));
        root.addView(c);
    }

    private static String cursorStyleSummary(int style) {
        return CursorView.STYLE_LABELS[style] + " · " + CursorView.STYLE_NOTES[style];
    }

    /** 深色底上的光标预览，玻璃高光在浅色卡片上不明显。 */
    private View buildCursorPreviewRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int) dp(6), 0, (int) dp(4));

        FrameLayout tile = new FrameLayout(this);
        int tileSize = (int) dp(62);
        tile.setBackground(Ui.round(0xFF1D222C, 14, this));
        row.addView(tile, new LinearLayout.LayoutParams(tileSize, tileSize));

        cursorPreview = new CursorView(this);
        cursorPreview.setCursorStyle(PadPrefs.cursorStyle(this));
        cursorPreview.setCursorOpacity(PadPrefs.cursorOpacityPercent(this));
        int cursorSize = (int) dp(42);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(cursorSize, cursorSize);
        cp.gravity = Gravity.CENTER;
        tile.addView(cursorPreview, cp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tl.leftMargin = (int) dp(14);
        row.addView(texts, tl);

        TextView title = new TextView(this);
        title.setText("光标预览");
        title.setTextColor(Ui.TEXT);
        title.setTextSize(15);
        texts.addView(title);

        cursorPreviewSummary = new TextView(this);
        cursorPreviewSummary.setTextColor(Ui.SUB);
        cursorPreviewSummary.setTextSize(12);
        texts.addView(cursorPreviewSummary);
        updateCursorPreview();
        return row;
    }

    private void updateCursorPreview() {
        if (cursorPreview != null) {
            cursorPreview.setCursorStyle(PadPrefs.cursorStyle(this));
            cursorPreview.setCursorOpacity(PadPrefs.cursorOpacityPercent(this));
            int previewDp = Math.max(10, Math.min(54, PadPrefs.cursorSizeDp(this)));
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) cursorPreview.getLayoutParams();
            if (lp != null) {
                lp.width = (int) dp(previewDp);
                lp.height = (int) dp(previewDp);
                cursorPreview.setLayoutParams(lp);
            }
        }
        if (cursorPreviewSummary != null) {
            cursorPreviewSummary.setText(CursorView.STYLE_LABELS[PadPrefs.cursorStyle(this)]
                    + " · " + PadPrefs.cursorOpacityPercent(this) + "%"
                    + " · " + PadPrefs.cursorSizeDp(this) + "dp");
        }
    }

    private void chooseCursorStyle() {
        final int current = PadPrefs.cursorStyle(this);
        final int opacity = PadPrefs.cursorOpacityPercent(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        int listPad = (int) dp(10);
        list.setPadding(listPad, (int) dp(4), listPad, listPad);

        final AlertDialog[] holder = new AlertDialog[1];
        for (int i = 0; i < CursorView.STYLE_COUNT; i++) {
            final int style = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding((int) dp(8), (int) dp(6), (int) dp(8), (int) dp(6));
            row.setBackground(Ui.round(style == current ? 0xFFEAF2FF : Color.TRANSPARENT,
                    12, this));

            FrameLayout tile = new FrameLayout(this);
            int tileSize = (int) dp(52);
            tile.setBackground(Ui.round(0xFF1D222C, 12, this));
            row.addView(tile, new LinearLayout.LayoutParams(tileSize, tileSize));
            CursorView preview = new CursorView(this);
            preview.setCursorStyle(style);
            preview.setCursorOpacity(opacity);
            int cursorSize = (int) dp(34);
            FrameLayout.LayoutParams pl = new FrameLayout.LayoutParams(cursorSize, cursorSize);
            pl.gravity = Gravity.CENTER;
            tile.addView(preview, pl);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tl.leftMargin = (int) dp(12);
            row.addView(texts, tl);
            TextView name = new TextView(this);
            name.setText(CursorView.STYLE_LABELS[style]);
            name.setTextColor(Ui.TEXT);
            name.setTextSize(15);
            texts.addView(name);
            TextView note = new TextView(this);
            note.setText(CursorView.STYLE_NOTES[style]);
            note.setTextColor(Ui.SUB);
            note.setTextSize(12);
            texts.addView(note);

            if (style == current) {
                TextView check = new TextView(this);
                check.setText("✓");
                check.setTextColor(Ui.ACCENT);
                check.setTextSize(20);
                row.addView(check);
            }
            row.setOnClickListener(v -> {
                PadPrefs.setCursorStyle(this, style);
                PadAccessibilityService.refreshCursorAppearance(this);
                setRowSubtitle(cursorStyleRow, cursorStyleSummary(style));
                updateCursorPreview();
                if (holder[0] != null) holder[0].dismiss();
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = (int) dp(2);
            rlp.bottomMargin = (int) dp(2);
            list.addView(row, rlp);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        holder[0] = new AlertDialog.Builder(this)
                .setTitle("光标样式")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .create();
        holder[0].show();
    }

    /** 4 · 位置记忆。 */
    private void addPositionCard(LinearLayout root) {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "4 · 位置记忆（屏幕状态 × 左右侧）"));
        tvPosSummary = new TextView(this);
        tvPosSummary.setTextColor(Ui.TEXT);
        tvPosSummary.setTextSize(13);
        tvPosSummary.setLineSpacing(0, 1.35f);
        tvPosSummary.setPadding((int) dp(4), (int) dp(8), (int) dp(4), (int) dp(8));
        c.addView(tvPosSummary);
        c.addView(Ui.clickRow(this, "打开位置录制（演示界面）",
                "在一个可拖动的屏幕预览里分别保存左侧 / 右侧位置", () -> {
                    startActivity(new Intent(this, PositionRecordActivity.class));
                }));
        c.addView(Ui.note(this, "位置按 4 个屏幕状态 × 左右手分开录制，共 8 份。"
                + "在演示页选择左侧/右侧位置槽，拖动圆点松手即自动保存；"
                + "演示屏固定不滚动，翻转或折叠会自动切到新布局。"
                + "未录制时左侧默认宽 20%、右侧默认宽 80%、高 72%。"));
        c.addView(Ui.note(this, "只显示中心摇杆时，透明外圈窗口可以伸出屏幕边缘，"
                + "摇杆本身保持完整可见；双环或透明按钮仍会把整圆限制在屏内。"));
        c.addView(Ui.note(this, "手动拖动只临时生效，不改录制值；完全隐藏、换屏或换方向后，"
                + "回到对应状态、对应侧的录制位置。HyperEdge 从哪一侧唤醒就用哪一侧的位置。"));
        refreshPositionSummary();
        root.addView(c);
    }

    private void refreshPositionSummary() {
        if (tvPosSummary == null) return;
        StringBuilder sb = new StringBuilder();
        String cur = ScreenProfile.key(this);
        int recorded = 0;
        for (String p : ScreenProfile.ALL) for (String s : ScreenProfile.SIDES) {
            if (PadPrefs.hasProfilePosition(this, ScreenProfile.withSide(p, s))) recorded++;
        }
        sb.append("已录制 ").append(recorded).append("/8 份 · 当前：")
                .append(ScreenProfile.label(cur)).append('\n');
        for (String p : ScreenProfile.ALL) {
            boolean l = PadPrefs.hasProfilePosition(this, ScreenProfile.withSide(p, "left"));
            boolean r = PadPrefs.hasProfilePosition(this, ScreenProfile.withSide(p, "right"));
            sb.append("· ").append(ScreenProfile.label(p)).append("：左 ")
                    .append(l ? "✓" : "–").append("  右 ").append(r ? "✓" : "–");
            sb.append('\n');
        }
        tvPosSummary.setText(sb.toString().trim());
    }

    private void chooseStyle() {
        int sel = PadPrefs.style(this);
        new AlertDialog.Builder(this)
                .setTitle("外观样式")
                .setSingleChoiceItems(STYLE_LABELS, sel, (d, w) -> {
                    PadPrefs.setStyle(this, w);
                    PadAccessibilityService.refreshAppearance(this);
                    setRowSubtitle(styleRow, STYLE_LABELS[w]);
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 5 · 场景与名单。 */
    private void addSceneCard(LinearLayout root) {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "5 · 场景与名单"));
        c.addView(Ui.switchRow(this, "锁屏 / 熄屏", null, PadPrefs.hideScene(this, 0),
                v -> setScene(0, v)));
        c.addView(Ui.switchRow(this, "输入法弹出时隐藏",
                "关闭时只有可见手柄与键盘相交才贴边对齐；不碰键盘不动，关闭后回原位", PadPrefs.hideScene(this, 1),
                v -> setScene(1, v)));
        c.addView(Ui.switchRow(this, "通知栏 / 控制中心", null, PadPrefs.hideScene(this, 2),
                v -> setScene(2, v)));
        c.addView(Ui.switchRow(this, "全屏时隐藏",
                "视频、游戏等任何全屏界面统一判定", PadPrefs.hideInFullscreen(this),
                this::setFullscreenScene));
        c.addView(Ui.seekRow(this, "全屏隐藏延迟", "s", 0, 30,
                PadPrefs.fullscreenHideDelaySec(this),
                v -> PadPrefs.setFullscreenHideDelaySec(this, v)));
        c.addView(Ui.note(this, "进入任何全屏界面后，等待设定秒数再隐藏；默认 5 秒，0 秒为立即隐藏。"));
        c.addView(Ui.clickRow(this, "黑名单（任何情况下隐藏）",
                "名单内应用无视其它判定，直接隐藏", this::chooseHiddenApps));
        c.addView(Ui.clickRow(this, "白名单（隐藏时仍显示）",
                "名单内应用即使在全屏等隐藏场景也继续显示",
                this::chooseForceShowApps));
        c.addView(Ui.note(this, "黑名单优先级高于白名单，同一应用两边都选时按隐藏处理。"
                + "白名单覆盖全屏、输入法、通知栏等自动隐藏；熄屏/锁屏仍然隐藏。"));
        root.addView(c);
    }

    /** 6 · 其他。 */
    private void addOtherCard(LinearLayout root) {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "7 · 其他"));
        c.addView(Ui.clickRow(this, "打开应用信息", "锁后台 / 省电策略设为无限制", () -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) { toast("请到系统设置里手动找到本应用"); }
        }));
        c.addView(Ui.switchRow(this, "启用运行日志",
                "默认关闭；关闭时不写调试日志并跳过高频日志构造，降低后台开销",
                PadPrefs.logsEnabled(this),
                v -> {
                    PadPrefs.setLogsEnabled(this, v);
                    Logs.setEnabled(v);
                }));
        c.addView(Ui.clickRow(this, "运行日志", "反馈问题用（开启后才会记录）", this::showLog));
        c.addView(Ui.clickRow(this, "检查上游版本",
                "查询 eosed/VirtualTouchpad 的最新 Release", this::checkUpstream));
        c.addView(Ui.clickRow(this, "关于与开源声明",
                "版本 v" + AppInfo.versionName(this) + " · 署名 · 许可证全文",
                () -> startActivity(new Intent(this, AboutActivity.class))));
        TextView foot = new TextView(this);
        foot.setText("迷你触控板 v" + AppInfo.versionName(this)
                + " · 基于 eosed/VirtualTouchpad");
        foot.setTextColor(Ui.SUB);
        foot.setTextSize(12);
        foot.setGravity(Gravity.CENTER);
        foot.setPadding(0, (int) dp(10), 0, (int) dp(4));
        c.addView(foot);
        root.addView(c);
    }

    private void showHyperEdgeHelp() {
        new AlertDialog.Builder(this)
                .setTitle("HyperEdge 侧边调用")
                .setMessage("在 HyperEdge 的动作列表里把任意侧边滑动动作选为「虚拟触控板」。\n\n"
                        + "同一个手势：关着会按当前屏幕状态录制的位置打开；开着且同侧再滑会关闭；"
                        + "从另一侧滑会回到当前状态录制位置并切换触发侧。\n\n"
                        + "位置由「位置记忆」卡片录制；拖动只临时生效，完全隐藏后回到录制位置。")
                .setPositiveButton("知道了", null)
                .show();
    }

    // -------------------------------------------------------------------- Root

    /** 置顶的 Root 卡片：状态 + 重新检测 + 总开关 + 一键启用无障碍 + 保活。 */
    private LinearLayout buildRootCard() {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "6 · Root / Shizuku 与保活"));

        tvRoot = new TextView(this);
        tvRoot.setTextSize(13);
        tvRoot.setTextColor(Ui.SUB);
        tvRoot.setPadding((int) dp(2), (int) dp(6), (int) dp(2), (int) dp(10));
        tvRoot.setText("正在检测 Root / Shizuku…");
        c.addView(tvRoot);

        c.addView(Ui.clickRow(this, "重新检测授权状态",
                "KernelSU / Shizuku 授权后点这里", this::reprobeRoot));
        c.addView(Ui.clickRow(this, "授权 Shizuku",
                "无 Root 时用 Shizuku 执行系统命令（需先启动 Shizuku）",
                this::requestShizukuPermission));
        c.addView(Ui.clickRow(this, "打开 Shizuku",
                "启动 Shizuku 管理器", this::openShizukuManager));
        c.addView(Ui.clickRow(this, "如何一次性授权",
                "看需要执行哪条命令（root / adb 均可）", this::showGrantHelp));

        swRoot = Ui.switchRowInto(this, c, "Root / Shizuku 增强总开关",
                "自动开启无障碍 + 保活，免手动跳系统设置", PadPrefs.rootEnabled(this), v -> {
                    if (suppressRootToggle) return;
                    PadPrefs.setRootEnabled(this, v);
                    if (v && !rootReady) {
                        toast("尚未检测到 Root 或 Shizuku 授权");
                        return;
                    }
                    if (v) applyRootEnable();
                });

        c.addView(Ui.clickRow(this, "立即启用无障碍",
                "直接写入无障碍开关，不跳系统设置", this::applyRootEnable));

        c.addView(Ui.switchRow(this, "启用时自动开无障碍", "不用手动去设置里拨开关",
                PadPrefs.rootAutoA11y(this), v -> PadPrefs.setRootAutoA11y(this, v)));
        c.addView(Ui.switchRow(this, "保活", "Root / Shizuku 调优先级与白名单；无特权时引导加电池白名单",
                PadPrefs.rootKeepAlive(this), v -> {
                    PadPrefs.setRootKeepAlive(this, v);
                    if (v) requestBatteryWhitelist();
                }));
        c.addView(Ui.note(this,
                "没有 Root 也能用：普通模式下无障碍功能完整，只是需要手动开一次无障碍服务。"
                + "有 Shizuku 授权时，自动开无障碍、保活、多分屏与按住拖动直连注入也会启用；"
                + "Shizuku 以 shell 运行时 oom/renice 仍需 Root（Shizuku 以 Root 启动即可）。"));
        return c;
    }

    /** 进页面就探测并（必要时）自动启用无障碍。 */
    private void startRootProbe() {
        final boolean canSec = RootBridge.canWriteSecure(this);
        RootBridge.probeAsync((suOk, detail) -> runOnUiThread(() -> {
            boolean ok = canSec || suOk || ShizukuBridge.isAvailable();
            rootReady = ok;
            refreshRootUi(canSec, suOk, detail);
            if (ok && PadPrefs.pressDrag(this)) InjectorClient.ensure(this);
            if (ok) {
                // 首次检测到 Root：自动打开增强总开关，让用户进页面即用，
                // 不用先去拨开关、也不用跳系统设置。只做一次。
                if (!PadPrefs.rootAutoArmed(this)) {
                    PadPrefs.setRootAutoArmed(this, true);
                    PadPrefs.setRootEnabled(this, true);
                }
                setRootSwitchQuietly(PadPrefs.rootEnabled(this));
                if (PadPrefs.rootEnabled(this)
                        && ((PadPrefs.rootAutoA11y(this)
                        && !PadAccessibilityService.serviceEnabled(this))
                        || PadPrefs.rootKeepAlive(this))) {
                    applyRootEnable();
                }
            } else {
                // 没有 Root 才走手动引导
                guideOnFirstLaunch();
            }
        }));
    }

    private void reprobeRoot() {
        if (tvRoot != null) {
            tvRoot.setTextColor(Ui.SUB);
            tvRoot.setText("正在检测 Root / Shizuku…");
        }
        final boolean canSec = RootBridge.canWriteSecure(this);
        RootBridge.probeAsync((suOk, detail) -> runOnUiThread(() -> {
            boolean ok = canSec || suOk || ShizukuBridge.isAvailable();
            rootReady = ok;
            refreshRootUi(canSec, suOk, detail);
            if (ok && PadPrefs.pressDrag(this)) InjectorClient.ensure(this);
            if (ok && PadPrefs.rootEnabled(this)
                    && ((PadPrefs.rootAutoA11y(this)
                    && !PadAccessibilityService.serviceEnabled(this))
                    || PadPrefs.rootKeepAlive(this))) {
                applyRootEnable();
            }
        }));
    }

    /** 没有 su 时用系统电池优化白名单保活（用户点一下即可）。 */
    private void requestBatteryWhitelist() {
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                toast("已在电池白名单里");
                return;
            }
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                toast("请到系统设置里把本应用加入电池白名单");
            }
        }
    }

    /** 一次性授权指引：本机 KernelSU 不给第三方 App 可执行 su，要授的是 secure settings 权限。 */
    private void showGrantHelp() {
        String pkg = getPackageName();
        String msg =
                "本机（越狱版 KernelSU）不给普通 App 可执行的 su，所以不靠 su，"
                        + "改成一次性授予「读写系统设置」权限，之后 App 就能自己开关无障碍。\n\n"
                        + "任选一种执行一次（root shell 或 adb shell 均可）：\n\n"
                        + "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS\n\n"
                        + "执行完回到本页点「重新检测授权状态」，之后进页面会自动启用无障碍，"
                        + "不需要再 Root、也不跳系统设置。\n\n"
                        + "没有 Root：启动 Shizuku 后在本页点「授权 Shizuku」即可。";
        new AlertDialog.Builder(this)
                .setTitle("一次性授权（只需做一次）")
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .setNeutralButton("复制命令", (d, w) -> {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("cmd",
                                "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS"));
                        toast("已复制");
                    }
                })
                .show();
    }

    /** 程序化改 Root 总开关状态，不回头触发监听器。 */
    private void setRootSwitchQuietly(boolean on) {
        if (swRoot == null || swRoot.isChecked() == on) return;
        suppressRootToggle = true;
        swRoot.setChecked(on);
        suppressRootToggle = false;
    }

    private void setMasterQuietly(boolean on) {
        if (swMaster == null || swMaster.isChecked() == on) return;
        suppressMasterToggle = true;
        swMaster.setChecked(on);
        suppressMasterToggle = false;
    }

    private void refreshRootUi(boolean canSec, boolean suOk, String detail) {
        if (tvRoot == null) return;
        ShizukuBridge.logStatus(this);
        boolean sh = ShizukuBridge.isAvailable();
        boolean shRun = ShizukuBridge.isRunning();
        if (canSec) {
            tvRoot.setTextColor(Ui.ACCENT);
            tvRoot.setText("已授权 ✓ 可直接启用无障碍（无需 Root、不跳系统设置）");
        } else if (suOk) {
            tvRoot.setTextColor(Ui.ACCENT);
            tvRoot.setText("Root 可用（" + detail + "），可直接启用无障碍");
        } else if (sh) {
            tvRoot.setTextColor(Ui.ACCENT);
            tvRoot.setText("Shizuku 已授权（" + (ShizukuBridge.isRoot() ? "Root" : "shell")
                    + "），可直接启用无障碍与保活");
        } else if (shRun) {
            tvRoot.setTextColor(Ui.WARN);
            tvRoot.setText("Shizuku 运行中但未授权，点「授权 Shizuku」允许本应用");
        } else {
            tvRoot.setTextColor(Ui.WARN);
            tvRoot.setText("未获得授权。可 Root，或启动 Shizuku 后点「授权 Shizuku」。");
        }
    }

    private void requestShizukuPermission() {
        if (!ShizukuBridge.isRunning()) {
            toast("Shizuku 未运行，请先启动 Shizuku");
            return;
        }
        if (ShizukuBridge.hasPermission()) {
            toast("Shizuku 已授权");
            reprobeRoot();
            return;
        }
        if (!ShizukuBridge.requestPermission(REQ_SHIZUKU)) {
            toast("请求 Shizuku 授权失败");
        }
    }

    private void openShizukuManager() {
        Intent i = getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (i == null) i = getPackageManager().getLaunchIntentForPackage("com.spark.adb");
        if (i == null) {
            toast("未找到 Shizuku 管理器");
            return;
        }
        try {
            startActivity(i);
        } catch (Exception e) {
            toast("打开 Shizuku 失败");
        }
    }

    /** 后台执行 Root 启用无障碍（+保活），完成后回主线程更新状态。 */
    private void applyRootEnable() {
        if (!rootReady) {
            toast("尚未检测到 Root 或 Shizuku 授权");
            return;
        }
        if (tvRoot != null) {
            tvRoot.setTextColor(Ui.SUB);
            tvRoot.setText("正在通过 Root / Shizuku 启用无障碍…");
        }
        new Thread(() -> {
            boolean a11y = RootBridge.isAccessibilityEnabled(MainActivity.this)
                    || (PadPrefs.rootAutoA11y(MainActivity.this)
                    && RootBridge.autoEnableAccessibility(MainActivity.this));
            boolean keep = PadPrefs.rootKeepAlive(MainActivity.this)
                    && RootBridge.keepAlive(MainActivity.this);
            runOnUiThread(() -> {
                if (tvRoot != null) {
                    tvRoot.setTextColor(a11y ? Ui.ACCENT : Ui.WARN);
                    tvRoot.setText(a11y
                            ? (keep ? "无障碍与保活已生效 ✓"
                            : "无障碍已开启 ✓（保活需要 Root 或 Shizuku）")
                            : "启用无障碍失败，请到系统设置手动开启");
                }
                refresh();
            });
        }, "root-enable").start();
    }

    private void setScene(int bit, boolean on) {
        int mask = PadPrefs.hideScenes(this);
        if (on) mask |= (1 << bit); else mask &= ~(1 << bit);
        PadPrefs.setHideScenes(this, mask);
        PadAccessibilityService.applyEnabled(this);
    }

    /** 全屏开关同时写旧版两个位（全屏视频 + 游戏全屏），保持配置兼容。 */
    private void setFullscreenScene(boolean on) {
        int mask = PadPrefs.hideScenes(this);
        int bits = (1 << 3) | (1 << 4);
        if (on) mask |= bits; else mask &= ~bits;
        PadPrefs.setHideScenes(this, mask);
        PadAccessibilityService.applyEnabled(this);
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private void promptA11y() {
        new AlertDialog.Builder(this)
                .setTitle("需要开启无障碍权限")
                .setMessage("悬浮板要画在其它应用之上、并把点击注入到其它 App，必须借助无障碍服务。\n\n点「去开启」找到「迷你触控板」，打开开关后回来即可。")
                .setPositiveButton("去开启", (d, w) ->
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNegativeButton("稍后", null).show();
    }

    private void guideOnFirstLaunch() {
        if (PadPrefs.guided(this)) {
            if (!PadAccessibilityService.serviceEnabled(this)) refresh();
            return;
        }
        PadPrefs.setGuided(this, true);
        if (!PadAccessibilityService.serviceEnabled(this)) promptA11y();
    }

    /** 查上游最新 Release（已合并上游 v1.8.0 的 UpdateChecker）。 */
    private void checkUpstream() {
        toast("正在检查…");
        UpdateChecker.check((rel, error) -> {
            if (error != null) {
                new AlertDialog.Builder(this)
                        .setTitle("检查失败")
                        .setMessage(error)
                        .setPositiveButton("关闭", null)
                        .show();
                return;
            }
            String cur = AppInfo.versionName(this);
            String tag = rel == null ? "" : rel.tag;
            String notes = rel == null ? "" : rel.notes;
            boolean newer = UpdateChecker.isNewer(tag, cur);
            new AlertDialog.Builder(this)
                    .setTitle("上游最新：" + tag)
                    .setMessage("本项目：" + cur + "\n\n"
                            + (newer ? "上游有新版本，可到项目主页查看。" : "上游版本不高于本项目。")
                            + (notes.isEmpty() ? "" : "\n\n" + notes))
                    .setPositiveButton("知道了", null)
                    .show();
        });
    }

    private void showLog() {
        String all = Logs.read(this);
        if (all.isEmpty()) { toast("暂无日志"); return; }
        String[] lines = all.split("\n");
        StringBuilder tail = new StringBuilder();
        int from = Math.max(0, lines.length - 250);
        for (int i = from; i < lines.length; i++) tail.append(lines[i]).append('\n');
        new AlertDialog.Builder(this)
                .setTitle("运行日志")
                .setMessage(tail.toString())
                .setNeutralButton("清空", (d, w) -> { Logs.clear(this); toast("已清空"); })
                .setNegativeButton("关闭", null).show();
    }

    private void chooseHiddenApps() {
        startActivity(new Intent(this, AppListActivity.class));
    }

    private void chooseForceShowApps() {
        startActivity(new Intent(this, AppListActivity.class).putExtra("mode", "force_show"));
    }

    /** 磁贴添加指引。 */
    private void showTileHelp() {
        new AlertDialog.Builder(this)
                .setTitle("加控制中心磁贴")
                .setMessage("下拉通知栏 → 点右上角编辑（铅笔）→ 找到「迷你触控板」→ 拖到快捷开关里。\n\n"
                        + "加好后在控制中心点一下就是开关，长按磁贴会进本设置页。")
                .setPositiveButton("知道了", null)
                .show();
    }

    /** HyperDock 侧边栏接入指引（两条路都支持）。 */
    private void showSidebarHelp() {
        new AlertDialog.Builder(this)
                .setTitle("加到 HyperDock 侧边栏")
                .setMessage("方式一（推荐，自动识别）\n"
                        + "HyperDock 设置 → 快捷方式 → 在「第三方 QS Tile」分组里选「迷你触控板」。\n\n"
                        + "方式二（快捷功能，按活动添加）\n"
                        + "HyperDock 设置 → 快捷功能 → 新增 → 选「活动」→ 选本应用\n"
                        + "或直接填：com.mitp.pad/.ToggleActivity\n\n"
                        + "方式三（URL）\nmitp://toggle")
                .setPositiveButton("知道了", null)
                .setNeutralButton("复制活动名", (d, w) -> {
                    copyText("com.mitp.pad/.ToggleActivity");
                })
                .show();
    }

    private void copyText(String text) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("cmd", text));
            toast("已复制");
        }
    }

    @Override protected void onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuListener);
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        refreshPositionSummary();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (scrollRoot != null) out.putInt("main_scroll_y", scrollRoot.getScrollY());
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 折叠/展开/旋转只刷新状态文字，不重新加载页面，当前滚动位置保持不变。
        refresh();
        refreshPositionSummary();
    }

    private void refresh() {
        if (tvStatus == null) return;
        setMasterQuietly(PadPrefs.enabled(this));
        boolean svc = PadAccessibilityService.serviceEnabled(this);
        String s;
        String here = ScreenProfile.label(ScreenProfile.key(this));
        if (!svc) s = "状态：" + here + " · 请先开启无障碍服务";
        else if (!PadPrefs.enabled(this)) s = "状态：" + here + " · 当前屏幕开关关闭";
        else if (PadPrefs.enabled(this)) s = "状态：" + here + " · 已就绪";
        else s = "状态：已就绪";
        tvStatus.setText(s);
    }
}
