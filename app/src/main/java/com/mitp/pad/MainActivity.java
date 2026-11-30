package com.mitp.pad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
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
import android.widget.TextView;
import android.widget.Toast;

/** MIUIX 风格设置页。所有控件用 Ui 帮助类动态构建。 */
public class MainActivity extends Activity {

    private TextView tvStatus;
    private TextView tvRoot;
    /** Root 是否已探测到（界面据此决定能否直接启用无障碍）。 */
    private boolean rootReady;
    /** Root 总开关的 Switch 引用，探测成功后程序化拨开。 */
    private android.widget.Switch swRoot;
    /** 程序化 setChecked 时抑制回调，避免递归触发。 */
    private boolean suppressRootToggle;
    private static final String[] STYLES = {"玻璃 · 通透", "拟物 · 内凹", "哑光 · 深灰", "极简 · 线性"};

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        ScrollView scroll = new ScrollView(this);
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

        // ---------- Root 增强（置顶：有 Root 就能直接开无障碍，不用跳系统设置） ----------
        root.addView(buildRootCard());

        // ---------- 无障碍权限 ----------
        LinearLayout c0 = Ui.card(this);
        c0.addView(Ui.section(this, "服务状态"));
        c0.addView(Ui.clickRow(this, "无障碍服务（必须开启）",
                "悬浮板绘制 + 注入点击都依赖它", () ->
                        startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        c0.addView(Ui.switchRow(this, "总开关", null, PadPrefs.enabled(this), v -> {
            PadPrefs.setEnabled(this, v);
            PadAccessibilityService.applyEnabled(this);
            if (v && !PadAccessibilityService.serviceEnabled(this)) promptA11y();
            refresh();
        }));
        root.addView(c0);

        // ---------- 唤出方式（磁贴 / 侧边栏） ----------
        LinearLayout c1 = Ui.card(this);
        c1.addView(Ui.section(this, "唤出 · 磁贴与侧边栏"));
        c1.addView(Ui.note(this,
                "只保留快捷开关，不再占用任何屏幕手势。"));
        c1.addView(Ui.clickRow(this, "下拉通知栏磁贴",
                "编辑控制中心 → 找到「迷你触控板」加为磁贴", this::showTileHelp));
        c1.addView(Ui.clickRow(this, "加到 HyperDock 侧边栏",
                "快捷方式里选本应用磁贴，或「快捷功能」选活动方式", this::showSidebarHelp));
        root.addView(c1);

        // ---------- 长按唤出（当前系统不可用，说明原因） ----------
        LinearLayout cEv = Ui.card(this);
        cEv.addView(Ui.section(this, "长按唤出 · 现状"));
        cEv.addView(Ui.note(this,
                "已尝试并排除的三条路：\n"
                        + "1) 透明覆盖层——会吃掉底部与右边缘触摸，系统手势失效；\n"
                        + "2) 无障碍 FLAG_SEND_MOTION_EVENTS——系统会把触摸独占给服务，全屏应用点不动；\n"
                        + "3) 直接读 /dev/input（evdev）——被 Android 的 devices cgroup 拦住，"
                        + "普通应用域不允许访问 c:13:*，chmod 与 SELinux 策略都绕不过。\n\n"
                        + "所以长按唤出暂不可用，唤出仍走磁贴 / 侧边栏。"));
        root.addView(cEv);

        // ---------- 瞬间滑动（重点） ----------
        LinearLayout c3 = Ui.card(this);
        c3.addView(Ui.section(this, "瞬间滑动 · 光标复位"));
        c3.addView(Ui.seekRow(this, "光标灵敏度", "%", 50, 400,
                PadPrefs.cursorSpeedPct(this),
                v -> PadPrefs.setCursorSpeedPct(this, v)));
        c3.addView(Ui.seekRow(this, "抖动抑制", "档", 0, 8, PadPrefs.cursorDeadzoneDp(this),
                v -> PadPrefs.setCursorDeadzoneDp(this, v)));
        c3.addView(Ui.seekRow(this, "甩动最小位移", "dp", 20, 80, PadPrefs.flickDistDp(this),
                v -> PadPrefs.setFlickDistDp(this, v)));
        c3.addView(Ui.seekRow(this, "甩动最小速度", "dp/s", 400, 1600, PadPrefs.flickVelDp(this),
                v -> PadPrefs.setFlickVelDp(this, v)));
        c3.addView(Ui.switchRow(this, "快速滑动时光标不动",
                "翻页手势期间光标停在原位，不跟随不弹回", PadPrefs.flickFreezeCursor(this),
                v -> PadPrefs.setFlickFreezeCursor(this, v)));
        c3.addView(Ui.note(this,
                "在板上快速一甩＝在光标处注入同向翻页/滚动。判定成甩动的瞬间光标就冻结在原地，不会跟着甩过去。"));
        root.addView(c3);

        // ---------- 长按 / 闲置 ----------
        LinearLayout c4 = Ui.card(this);
        c4.addView(Ui.section(this, "长按 · 闲置隐藏"));
        c4.addView(Ui.seekRow(this, "长按判定时长", "ms", 250, 650, PadPrefs.longPressMs(this),
                v -> PadPrefs.setLongPressMs(this, v)));
        c4.addView(Ui.note(this, "舒适区间 320–450ms；默认 380ms。按住中心不动到时长的松手＝长按。"));
        c4.addView(Ui.seekRow(this, "长按外圈解锁拖动", "ms", 500, 4000,
                PadPrefs.padDragUnlockMs(this),
                v -> PadPrefs.setPadDragUnlockMs(this, v)));
        c4.addView(Ui.switchRow(this, "闲置自动收起",
                "关掉后触控板一直停在原位", PadPrefs.autoCollapse(this), v -> {
                    PadPrefs.setAutoCollapse(this, v);
                    if (!v) PadAccessibilityService.expandPad(this);
                    PadAccessibilityService.applyEnabled(this);
                }));
        c4.addView(Ui.seekRow(this, "收起等待时长", "s", 3, 60,
                PadPrefs.collapseSeconds(this),
                v -> PadPrefs.setCollapseSeconds(this, v),
                v -> PadAccessibilityService.applyEnabled(this)));
        root.addView(c4);

        // ---------- 外观 ----------
        LinearLayout c5 = Ui.card(this);
        c5.addView(Ui.section(this, "外观 · 质感"));
        c5.addView(Ui.seekRow(this, "悬浮板尺寸", "dp", 100, 240, PadPrefs.sizeDp(this),
                v -> PadPrefs.setSizeDp(this, v),
                v -> PadAccessibilityService.applyEnabled(this)));
        c5.addView(Ui.seekRow(this, "外圈边缘透明度（0=不可见）", "%", 0, 100,
                PadPrefs.ringAlphaPercent(this),
                v -> { PadPrefs.setRingAlphaPercent(this, v);
                       PadAccessibilityService.refreshAppearance(this); }));
        c5.addView(Ui.seekRow(this, "内圈摇杆透明度", "%", 20, 95, PadPrefs.alphaPercent(this),
                v -> { PadPrefs.setAlphaPercent(this, v); PadAccessibilityService.refreshAppearance(this); }));
        final int[] styleHolder = {PadPrefs.style(this)};
        c5.addView(Ui.seekRow(this, "质感风格", "", 0, 3, styleHolder[0],
                v -> { PadPrefs.setStyle(this, v); PadAccessibilityService.refreshAppearance(this); }));
        c5.addView(Ui.note(this, "收起时在原位缩小（不贴屏幕边缘，避免挡住系统侧滑手势）。"));
        c5.addView(Ui.switchRow(this, "仅在展开大屏显示",
                "折叠合起时自动隐藏", PadPrefs.unfoldedOnly(this),
                v -> { PadPrefs.setUnfoldedOnly(this, v); PadAccessibilityService.applyEnabled(this); }));
        root.addView(c5);

        // ---------- 场景自动隐藏 ----------
        LinearLayout c6 = Ui.card(this);
        c6.addView(Ui.section(this, "分场景自动隐藏"));
        c6.addView(Ui.switchRow(this, "锁屏 / 熄屏", null, PadPrefs.hideScene(this, 0),
                v -> setScene(0, v)));
        c6.addView(Ui.switchRow(this, "输入法弹出", null, PadPrefs.hideScene(this, 1),
                v -> setScene(1, v)));
        c6.addView(Ui.switchRow(this, "通知栏 / 控制中心", null, PadPrefs.hideScene(this, 2),
                v -> setScene(2, v)));
        c6.addView(Ui.switchRow(this, "全屏视频", null, PadPrefs.hideScene(this, 3),
                v -> setScene(3, v)));
        c6.addView(Ui.switchRow(this, "游戏全屏", null, PadPrefs.hideScene(this, 4),
                v -> setScene(4, v)));
        c6.addView(Ui.clickRow(this, "指定应用里自动隐藏",
                "按包名区分哪些界面隐藏", this::chooseHiddenApps));
        root.addView(c6);

        // ---------- 其他 ----------
        LinearLayout c7 = Ui.card(this);
        c7.addView(Ui.section(this, "其他"));
        c7.addView(Ui.clickRow(this, "打开应用信息", "锁后台 / 省电策略设为无限制",
                () -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) { toast("请到系统设置里手动找到本应用"); }
                }));
        c7.addView(Ui.clickRow(this, "运行日志", "反馈问题用", this::showLog));
        c7.addView(Ui.clickRow(this, "检查上游版本",
                "查询 eosed/VirtualTouchpad 的最新 Release", this::checkUpstream));
        c7.addView(Ui.clickRow(this, "GitHub 原项目", "eosed/VirtualTouchpad", () -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/eosed/VirtualTouchpad"))); }
            catch (Exception e) { toast("https://github.com/eosed/VirtualTouchpad"); }
        }));
        root.addView(c7);

        refresh();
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

    // -------------------------------------------------------------------- Root

    /** 置顶的 Root 卡片：状态 + 重新检测 + 总开关 + 一键启用无障碍 + 保活。 */
    private LinearLayout buildRootCard() {
        LinearLayout c = Ui.card(this);
        c.addView(Ui.section(this, "Root 增强"));

        tvRoot = new TextView(this);
        tvRoot.setTextSize(13);
        tvRoot.setTextColor(Ui.SUB);
        tvRoot.setPadding((int) dp(2), (int) dp(6), (int) dp(2), (int) dp(10));
        tvRoot.setText("正在检测 Root…");
        c.addView(tvRoot);

        c.addView(Ui.clickRow(this, "重新检测授权状态",
                "KernelSU / adb 已完成一次授权时点这里", this::reprobeRoot));
        c.addView(Ui.clickRow(this, "如何一次性授权",
                "看需要执行哪条命令（root / adb 均可）", this::showGrantHelp));

        swRoot = Ui.switchRowInto(this, c, "Root 增强总开关",
                "自动开启无障碍 + 保活，免手动跳系统设置", PadPrefs.rootEnabled(this), v -> {
                    if (suppressRootToggle) return;
                    PadPrefs.setRootEnabled(this, v);
                    if (v && !rootReady) {
                        toast("尚未检测到 Root，请先在 KernelSU 里给本应用授权");
                        return;
                    }
                    if (v) applyRootEnable();
                });

        c.addView(Ui.clickRow(this, "立即启用无障碍",
                "直接写入无障碍开关，不跳系统设置", this::applyRootEnable));

        c.addView(Ui.switchRow(this, "启用时自动开无障碍", "不用手动去设置里拨开关",
                PadPrefs.rootAutoA11y(this), v -> PadPrefs.setRootAutoA11y(this, v)));
        c.addView(Ui.switchRow(this, "保活", "有 su 调 oom 优先级；无 su 引导加电池白名单",
                PadPrefs.rootKeepAlive(this), v -> {
                    PadPrefs.setRootKeepAlive(this, v);
                    if (v) requestBatteryWhitelist();
                }));
        c.addView(Ui.note(this,
                "没有 Root 也能用：下面的无障碍方案功能完整，只是需要手动开一次无障碍服务。"));
        return c;
    }

    /** 进页面就探测并（必要时）自动启用无障碍。 */
    private void startRootProbe() {
        final boolean canSec = RootBridge.canWriteSecure(this);
        RootBridge.probeAsync((suOk, detail) -> runOnUiThread(() -> {
            boolean ok = canSec || suOk;
            rootReady = ok;
            refreshRootUi(canSec, suOk, detail);
            if (ok) {
                // 首次检测到 Root：自动打开增强总开关，让用户进页面即用，
                // 不用先去拨开关、也不用跳系统设置。只做一次。
                if (!PadPrefs.rootAutoArmed(this)) {
                    PadPrefs.setRootAutoArmed(this, true);
                    PadPrefs.setRootEnabled(this, true);
                }
                setRootSwitchQuietly(PadPrefs.rootEnabled(this));
                if (PadPrefs.rootEnabled(this) && PadPrefs.rootAutoA11y(this)
                        && !PadAccessibilityService.serviceEnabled(this)) {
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
            tvRoot.setText("正在检测 Root…");
        }
        final boolean canSec = RootBridge.canWriteSecure(this);
        RootBridge.probeAsync((suOk, detail) -> runOnUiThread(() -> {
            boolean ok = canSec || suOk;
            rootReady = ok;
            refreshRootUi(canSec, suOk, detail);
            if (ok && PadPrefs.rootEnabled(this) && PadPrefs.rootAutoA11y(this)
                    && !PadAccessibilityService.serviceEnabled(this)) {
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
                        + "不需要再 Root、也不跳系统设置。";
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

    private void refreshRootUi(boolean canSec, boolean suOk, String detail) {
        if (tvRoot == null) return;
        if (canSec) {
            tvRoot.setTextColor(Ui.ACCENT);
            tvRoot.setText("已授权 ✓ 可直接启用无障碍（无需 Root、不跳系统设置）");
        } else if (suOk) {
            tvRoot.setTextColor(Ui.ACCENT);
            tvRoot.setText("Root 可用（" + detail + "），可直接启用无障碍");
        } else {
            tvRoot.setTextColor(Ui.WARN);
            tvRoot.setText("未获得授权。点下面「如何一次性授权」，执行一次命令即可全自动。");
        }
    }

    /** 后台执行 Root 启用无障碍（+保活），完成后回主线程更新状态。 */
    private void applyRootEnable() {
        if (!rootReady) {
            toast("尚未检测到 Root");
            return;
        }
        if (tvRoot != null) {
            tvRoot.setTextColor(Ui.SUB);
            tvRoot.setText("正在通过 Root 启用无障碍…");
        }
        new Thread(() -> {
            boolean a11y = RootBridge.autoEnableAccessibility(MainActivity.this);
            boolean keep = PadPrefs.rootKeepAlive(MainActivity.this)
                    && RootBridge.keepAlive(MainActivity.this);
            runOnUiThread(() -> {
                if (tvRoot != null) {
                    tvRoot.setTextColor(a11y ? Ui.ACCENT : Ui.WARN);
                    tvRoot.setText(a11y
                            ? "已通过 Root 启用无障碍 ✓" + (keep ? "（保活已生效）" : "")
                            : "Root 启用无障碍失败，请到系统设置手动开启");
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
            String cur = "2.5.0";
            String tag = rel == null ? "" : rel.tag;
            String notes = rel == null ? "" : rel.notes;
            boolean newer = tag.compareTo("v" + cur) > 0;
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

    private void chooseHiddenApps() { chooseApps(true); }

    /** 应用多选：自动隐藏名单。 */
    private void chooseApps(boolean hidden) {
        android.content.pm.PackageManager pm = getPackageManager();
        java.util.List<android.content.pm.ApplicationInfo> apps = new java.util.ArrayList<>();
        for (android.content.pm.ApplicationInfo ai : pm.getInstalledApplications(0)) {
            if (ai.packageName.equals(getPackageName())) continue;
            if (pm.getLaunchIntentForPackage(ai.packageName) != null) apps.add(ai);
        }
        java.util.Collections.sort(apps, (x, y) ->
                String.valueOf(x.loadLabel(pm)).compareTo(String.valueOf(y.loadLabel(pm))));
        CharSequence[] labels = new CharSequence[apps.size()];
        boolean[] checked = new boolean[apps.size()];
        java.util.Set<String> cur = PadPrefs.hiddenApps(this);
        for (int i = 0; i < apps.size(); i++) {
            labels[i] = apps.get(i).loadLabel(pm);
            checked[i] = cur.contains(apps.get(i).packageName);
        }
        new AlertDialog.Builder(this)
                .setTitle("在这些应用里自动隐藏")
                .setMultiChoiceItems(labels, checked, (d, which, v) -> checked[which] = v)
                .setPositiveButton("保存", (d, w) -> {
                    java.util.Set<String> sel = new java.util.LinkedHashSet<>();
                    for (int i = 0; i < apps.size(); i++) if (checked[i]) sel.add(apps.get(i).packageName);
                    PadPrefs.setHiddenApps(this, sel);
                    PadAccessibilityService.applyEnabled(this);
                    toast("已保存 " + sel.size() + " 个应用");
                })
                .setNegativeButton("取消", null).show();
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

    @Override protected void onResume() { super.onResume(); refresh(); }

    private void refresh() {
        if (tvStatus == null) return;
        boolean svc = PadAccessibilityService.serviceEnabled(this);
        String s;
        if (!svc) s = "状态：请先开启无障碍服务";
        else if (!PadPrefs.enabled(this)) s = "状态：已就绪，但总开关关闭";
        else if (PadPrefs.enabled(this)) s = "状态：已就绪 · 用磁贴或侧边栏开关";
        else s = "状态：已就绪";
        tvStatus.setText(s);
    }
}
