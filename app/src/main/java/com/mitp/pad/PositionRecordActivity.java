package com.mitp.pad;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.view.WindowMetrics;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 位置录制的专用“演示界面”。
 *
 * 当前屏幕状态（外/内屏 × 横/竖）下，左侧、右侧各有一个位置槽。演示屏与真实屏幕
 * 保持 1:1 像素比例，拖动圆点松手立即自动保存；服务端直接使用录下的绝对屏幕中心，
 * 不再做缩放或位移。旋转/折叠时页面不重建，保持当前左右选择和页面布局，并自动
 * 切到新状态的位置录制界面。
 */
public class PositionRecordActivity extends Activity {
    private String profile;
    private PositionPreviewView preview;
    private RadioButton rbLeft, rbRight;
    private Button btnSave;
    private TextView tvState, tvSaved;
    private String side = "right";
    private boolean loaded;
    private String restoreSide;
    private boolean hasLeft, hasRight;
    private float leftXf = 0.20f, leftYf = 0.72f;
    private float rightXf = 0.80f, rightYf = 0.72f;
    private int screenW = 1, screenH = 1;
    private int bottomLimitPx;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (b != null) restoreSide = b.getString("record_side");
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(0x00FFFFFF);
        if (Build.VERSION.SDK_INT >= 29) w.setNavigationBarContrastEnforced(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        int gap = (int) dp(16);

        // 所有操作都收到顶部：三行（标题+完成/恢复、状态+左右、保存+位置摘要），
        // 把纵向空间尽量留给下面的演示屏。
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(gap, (int) dp(8), gap, (int) dp(4));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("位置录制");
        title.setTextColor(Ui.TEXT);
        title.setTextSize(22);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        titleRow.addView(textAction("恢复默认", Ui.SUB, this::confirmReset));
        titleRow.addView(textAction("完成", Ui.ACCENT, this::finishAndSave));
        top.addView(titleRow);

        LinearLayout stateRow = new LinearLayout(this);
        stateRow.setGravity(Gravity.CENTER_VERTICAL);
        stateRow.setPadding(0, (int) dp(2), 0, (int) dp(2));
        tvState = new TextView(this);
        tvState.setTextColor(Ui.ACCENT);
        tvState.setTextSize(14);
        tvState.setSingleLine(true);
        tvState.setEllipsize(android.text.TextUtils.TruncateAt.END);
        stateRow.addView(tvState, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.HORIZONTAL);
        rbLeft = new RadioButton(this);
        rbLeft.setId(View.generateViewId());
        rbLeft.setText("左侧");
        rbLeft.setTextSize(14);
        rbRight = new RadioButton(this);
        rbRight.setId(View.generateViewId());
        rbRight.setText("右侧");
        rbRight.setTextSize(14);
        group.addView(rbLeft);
        group.addView(rbRight);
        group.setOnCheckedChangeListener((g, id) -> {
            if (id == rbLeft.getId()) selectSide("left", true);
            else if (id == rbRight.getId()) selectSide("right", true);
        });
        stateRow.addView(group);
        top.addView(stateRow);

        LinearLayout savedRow = new LinearLayout(this);
        savedRow.setGravity(Gravity.CENTER_VERTICAL);
        tvSaved = new TextView(this);
        tvSaved.setTextColor(Ui.SUB);
        tvSaved.setTextSize(12);
        tvSaved.setSingleLine(true);
        tvSaved.setEllipsize(android.text.TextUtils.TruncateAt.END);
        savedRow.addView(tvSaved, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        btnSave = new Button(this);
        btnSave.setAllCaps(false);
        btnSave.setTextSize(14);
        btnSave.setSingleLine(true);
        btnSave.setTextColor(Color.WHITE);
        btnSave.setBackgroundTintList(ColorStateList.valueOf(Ui.ACCENT));
        btnSave.setOnClickListener(v -> saveCurrent(true));
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (int) dp(44));
        savedRow.addView(btnSave, saveLp);
        top.addView(savedRow);
        root.addView(top);

        // 演示屏完全固定：宽度铺满，高度占满页面剩余空间，绝不滚动。
        // 它只展示真实屏幕的底部切片，并与真实屏幕 1:1 像素对应。
        preview = new PositionPreviewView(this);
        preview.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(preview, plp);
        preview.setListener(new PositionPreviewView.Listener() {
            @Override public void onMoved(float xf, float yf) { updateSaveLabel(); }
            @Override public void onReleased(float xf, float yf) {
                // 松手即保存：退出演示页后实际悬浮板直接使用最后这次拖动的位置。
                saveCurrent(false);
            }
        });

        setContentView(root);
        applyInsets(root);
        applyWindowStyle();
    }

    private void applyWindowStyle() {
        View dv = getWindow().getDecorView();
        if (dv == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsControllerLike style = new WindowInsetsControllerLike(dv);
            style.lightStatusBars();
            style.darkNavigationBars();
        } else if (Build.VERSION.SDK_INT >= 23) {
            dv.setSystemUiVisibility(dv.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    /** 只做一件事的小包装，避免和系统注册窗口抢状态栏外观。 */
    private static final class WindowInsetsControllerLike {
        private final View decor;
        WindowInsetsControllerLike(View v) { decor = v; }
        void lightStatusBars() {
            android.view.WindowInsetsController ctl = decor.getWindowInsetsController();
            if (ctl != null) ctl.setSystemBarsAppearance(
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
        }
        void darkNavigationBars() {
            android.view.WindowInsetsController ctl = decor.getWindowInsetsController();
            if (ctl != null) ctl.setSystemBarsAppearance(0,
                    android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
    }

    private void applyInsets(View root) {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                top = bars.top;
            } else {
                top = insets.getSystemWindowInsetTop();
            }
            // 下边不留页面 padding：演示屏必须一直铺到屏幕物理底部，
            // 这样演示圆和真实悬浮板的 y 才是同一个绝对屏幕坐标。
            v.setPadding(v.getPaddingLeft(), top + (int) dp(12),
                    v.getPaddingRight(), 0);
            return insets;
        });
        root.requestApplyInsets();
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    private TextView textAction(String label, int color, Runnable action) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(color);
        t.setTextSize(13);
        t.setGravity(Gravity.CENTER);
        int hx = (int) dp(10), vy = (int) dp(7);
        t.setPadding(hx, vy, hx, vy);
        android.util.TypedValue tv = new android.util.TypedValue();
        if (getTheme().resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
            t.setBackgroundResource(tv.resourceId);
        }
        t.setClickable(true);
        t.setOnClickListener(v -> action.run());
        return t;
    }

    @SuppressWarnings("deprecation")
    private void readScreenSize() {
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics metrics = wm.getCurrentWindowMetrics();
            Rect b = metrics.getBounds();
            screenW = Math.max(1, b.width());
            screenH = Math.max(1, b.height());
            int nav = metrics.getWindowInsets()
                    .getInsets(WindowInsets.Type.navigationBars()).bottom;
            bottomLimitPx = nav + (int) dp(8);
        } else {
            DisplayMetrics dm = new DisplayMetrics();
            wm.getDefaultDisplay().getRealMetrics(dm);
            screenW = Math.max(1, dm.widthPixels);
            screenH = Math.max(1, dm.heightPixels);
            int id = getResources().getIdentifier("navigation_bar_height", "dimen", "android");
            int nav = id > 0 ? getResources().getDimensionPixelSize(id) : 0;
            bottomLimitPx = nav + (int) dp(8);
        }
    }

    private void loadCurrentState(boolean keepSide) {
        profile = ScreenProfile.key(this);
        readScreenSize();
        tvState.setText("当前：" + ScreenProfile.label(profile) + " · 固定底部");
        String lkey = ScreenProfile.withSide(profile, "left");
        String rkey = ScreenProfile.withSide(profile, "right");
        hasLeft = PadPrefs.hasProfilePosition(this, lkey);
        hasRight = PadPrefs.hasProfilePosition(this, rkey);
        if (hasLeft) {
            if (PadPrefs.hasProfilePixel(this, lkey)) {
                leftXf = PadPrefs.profilePixelX(this, lkey) / (float) screenW;
                leftYf = PadPrefs.profilePixelY(this, lkey) / (float) screenH;
            } else {
                leftXf = PadPrefs.profileXf(this, lkey);
                leftYf = PadPrefs.profileYf(this, lkey);
                // 旧的归一化位置在这里一次性转成绝对像素，服务端以后不再换算。
                PadPrefs.setProfilePixel(this, lkey,
                        Math.round(leftXf * screenW), Math.round(leftYf * screenH));
            }
        } else { leftXf = 0.20f; leftYf = 0.72f; }
        if (hasRight) {
            if (PadPrefs.hasProfilePixel(this, rkey)) {
                rightXf = PadPrefs.profilePixelX(this, rkey) / (float) screenW;
                rightYf = PadPrefs.profilePixelY(this, rkey) / (float) screenH;
            } else {
                rightXf = PadPrefs.profileXf(this, rkey);
                rightYf = PadPrefs.profileYf(this, rkey);
                PadPrefs.setProfilePixel(this, rkey,
                        Math.round(rightXf * screenW), Math.round(rightYf * screenH));
            }
        } else { rightXf = 0.80f; rightYf = 0.72f; }

        if (restoreSide != null) {
            side = "left".equals(restoreSide) ? "left" : "right";
            restoreSide = null;
        } else if (!keepSide) {
            String last = PadPrefs.lastControlSide(this);
            if ("left".equals(last)) side = "left";
            else if ("right".equals(last)) side = "right";
            else if (!hasLeft) side = "left";
            else side = "right";
            // 更想先录缺失的那一侧：两边都缺或有左无右/有右无左时，自动选缺失侧。
            if (hasLeft && !hasRight) side = "right";
            else if (!hasLeft && hasRight) side = "left";
        }

        preview.setSourceScreen(screenW, screenH);
        preview.setBottomLimit(bottomLimitPx);
        preview.setSaved(hasLeft, leftXf, leftYf, hasRight, rightXf, rightYf);
        int collapsedLeft = PadPrefs.collapsedY(this, lkey);
        int collapsedRight = PadPrefs.collapsedY(this, rkey);
        // 兼容旧版只有“屏幕状态”而没有左右侧别的单槽记录；新数据始终按
        // 屏幕状态 + 左右侧独立保存，与此页面的展开位置分类方式一致。
        if (collapsedLeft < 0) collapsedLeft = PadPrefs.collapsedY(this, profile);
        if (collapsedRight < 0) collapsedRight = PadPrefs.collapsedY(this, profile);
        preview.setCollapsed(collapsedLeft, collapsedRight);
        preview.setAppearance(PadPrefs.style(this), PadPrefs.alphaPercent(this));
        selectSide(side, false);

        refreshSavedText();
        loaded = true;
        Logs.w(this, "rec", "load " + profile + " screen=" + screenW + "x" + screenH
                + " bottomLimit=" + bottomLimitPx + " side=" + side
                + " saved=" + hasLeft + "/" + hasRight);
    }

    private void selectSide(String s, boolean goToSlot) {
        side = "left".equals(s) ? "left" : "right";
        if (goToSlot) {
            if ("left".equals(side)) preview.setCurrent(leftXf, leftYf);
            else preview.setCurrent(rightXf, rightYf);
        } else {
            if ("left".equals(side)) preview.setCurrent(leftXf, leftYf);
            else preview.setCurrent(rightXf, rightYf);
        }
        if (rbLeft != null) {
            rbLeft.setChecked("left".equals(side));
            rbRight.setChecked("right".equals(side));
        }
        updateSaveLabel();
    }

    private void updateSaveLabel() {
        if (btnSave == null) return;
        btnSave.setText("保存" + ScreenProfile.sideLabel(side) + " "
                + Math.round(preview.xf() * 100) + "/"
                + Math.round(preview.yf() * 100));
    }

    private void refreshSavedText() {
        if (tvSaved == null) return;
        String l = hasLeft ? String.format(java.util.Locale.US, "%.0f/%.0f",
                leftXf * 100, leftYf * 100) : "未录";
        String r = hasRight ? String.format(java.util.Locale.US, "%.0f/%.0f",
                rightXf * 100, rightYf * 100) : "未录";
        tvSaved.setText("左 " + l + "   右 " + r);
    }

    private void saveCurrent(boolean announce) {
        float xf = clamp(preview.xf());
        float yf = clamp(preview.yf());
        String key = ScreenProfile.withSide(profile, side);
        PadPrefs.setProfilePosition(this, key, xf, yf);
        // 与预览圆点同一像素中心，服务端直接按绝对坐标摆放。
        PadPrefs.setProfilePixel(this, key, preview.centerPixelX(), preview.centerPixelY());
        // 录制完成就让新位置成为这只手下一次唤出的默认，不再沿用旧临时拖动。
        PadPrefs.clearTempPosition(this);
        PadPrefs.setLastControlSide(this, side);
        if ("left".equals(side)) { hasLeft = true; leftXf = xf; leftYf = yf; }
        else { hasRight = true; rightXf = xf; rightYf = yf; }
        preview.setSaved(hasLeft, leftXf, leftYf, hasRight, rightXf, rightYf);
        refreshSavedText();
        updateSaveLabel();
        if (announce) {
            Toast.makeText(this, "已保存 " + ScreenProfile.label(profile) + " · "
                    + ScreenProfile.sideLabel(side) + "位置", Toast.LENGTH_SHORT).show();
        }
    }

    private void finishAndSave() {
        saveCurrent(false);
        finish();
    }

    private static float clamp(float v) { return Math.max(0.02f, Math.min(0.98f, v)); }

    private void confirmReset() {
        new AlertDialog.Builder(this)
                .setTitle("恢复当前状态默认")
                .setMessage("会清除 " + ScreenProfile.label(profile)
                        + " 的左侧、右侧录制位置和收起位置记忆，恢复默认位置。")
                .setNegativeButton("取消", null)
                .setPositiveButton("恢复", (d, w) -> {
                    String lkey = ScreenProfile.withSide(profile, "left");
                    String rkey = ScreenProfile.withSide(profile, "right");
                    PadPrefs.clearProfilePosition(this, lkey);
                    PadPrefs.clearProfilePosition(this, rkey);
                    PadPrefs.clearCollapsedY(this, lkey);
                    PadPrefs.clearCollapsedY(this, rkey);
                    // 同时清掉旧版按屏幕状态单槽存的收起位置，避免兼容读取又把它读回来。
                    PadPrefs.clearCollapsedY(this, profile);
                    PadAccessibilityService.clearCollapsedMemory();
                    PadPrefs.clearTempPosition(this);
                    hasLeft = PadPrefs.hasProfilePosition(this, lkey);
                    hasRight = PadPrefs.hasProfilePosition(this, rkey);
                    leftXf = hasLeft ? PadPrefs.profileXf(this, lkey) : 0.20f;
                    leftYf = hasLeft ? PadPrefs.profileYf(this, lkey) : 0.72f;
                    rightXf = hasRight ? PadPrefs.profileXf(this, rkey) : 0.80f;
                    rightYf = hasRight ? PadPrefs.profileYf(this, rkey) : 0.72f;
                    preview.setSaved(hasLeft, leftXf, leftYf, hasRight, rightXf, rightYf);
                    preview.setCollapsed(-1, -1);
                    selectSide(side, true);
                    refreshSavedText();
                    Toast.makeText(this, "已恢复当前状态默认位置", Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    @Override protected void onResume() {
        super.onResume();
        // 真实悬浮板暂时退到幕后，避免盖住上面的演示圆。
        PadAccessibilityService.setRecordingPaused(this, true);
        String now = ScreenProfile.key(this);
        if (!loaded) {
            loadCurrentState(false);
        } else if (!now.equals(profile)) {
            // 长时间后台后才发生折叠/旋转：在现有页面里切到新状态。
            loadCurrentState(true);
        }
    }

    @Override protected void onPause() {
        if (!isChangingConfigurations()) {
            PadAccessibilityService.setRecordingPaused(this, false);
        }
        super.onPause();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 旋转/展开/闭合不重建页面：保留左右选择，只把内容切到
        // 新屏幕状态对应的触控板位置设置。
        if (loaded) loadCurrentState(true);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("record_side", side);
    }
}
