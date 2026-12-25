package com.mitp.pad;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 应用名单页。
 *
 * 只列“有启动 UI”的应用（launcher activity），不把纯服务/插件/系统后台组件混进来。
 * 支持搜索、系统应用显示开关、黑名单/白名单切换。
 */
public class AppListActivity extends Activity {

    static final class AppItem {
        String label;
        String pkg;
        boolean system;
        Drawable icon;
        boolean checked;
    }

    private final List<AppItem> all = new ArrayList<>();
    private final List<AppItem> filtered = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();
    private AppAdapter adapter;
    private EditText search;
    private Switch swWhitelist;
    private Switch swSystem;
    private TextView tvCount;
    private TextView tvMode;
    private TextView tvEmpty;
    private ListView list;
    private boolean loaded;
    private boolean forceShow;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        forceShow = "force_show".equals(getIntent() == null ? null : getIntent().getStringExtra("mode"));
        selected.addAll(forceShow ? PadPrefs.forceShowApps(this) : PadPrefs.hiddenApps(this));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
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
            v.setPadding(v.getPaddingLeft(), top, v.getPaddingRight(), bottom);
            return insets;
        });
        styleWindow();

        // 顶部标题栏
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding((int) dp(20), (int) dp(10), (int) dp(12), (int) dp(6));
        TextView title = new TextView(this);
        title.setText(forceShow ? "额外显示白名单" : "应用名单");
        title.setTextSize(22);
        title.setTypeface(title.getTypeface(), Typeface.BOLD);
        title.setTextColor(Ui.TEXT);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(title);
        Button saveTop = new Button(this);
        saveTop.setText("保存");
        saveTop.setAllCaps(false);
        saveTop.setOnClickListener(v -> save());
        head.addView(saveTop);
        root.addView(head);

        // 模式卡片
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.round(Ui.CARD, 16, this));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.setMargins((int) dp(16), (int) dp(6), (int) dp(16), (int) dp(8));
        card.setLayoutParams(clp);
        card.setPadding((int) dp(16), (int) dp(6), (int) dp(16), (int) dp(8));

        if (!forceShow) {
            swWhitelist = addSwitch(card, "白名单模式",
                    "关=黑名单：名单内隐藏；开=白名单：只有名单内显示");
            swWhitelist.setChecked(PadPrefs.appListWhitelist(this));
        } else {
            TextView note = new TextView(this);
            note.setText("这些应用在全屏视频/游戏、输入法、通知栏等场景隐藏时仍显示悬浮球；"
                    + "现有「应用名单」的单独隐藏仍然优先。");
            note.setTextSize(12);
            note.setTextColor(Ui.SUB);
            note.setPadding(0, (int) dp(6), 0, (int) dp(6));
            card.addView(note);
        }
        swSystem = addSwitch(card, "显示系统应用",
                "默认只列用户应用；打开后可按名称/包名筛选系统应用");
        tvMode = new TextView(this);
        tvMode.setTextSize(12);
        tvMode.setTextColor(Ui.ACCENT);
        tvMode.setPadding(0, (int) dp(2), 0, (int) dp(6));
        card.addView(tvMode);

        search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("搜索应用名称或包名");
        search.setTextColor(Ui.TEXT);
        search.setHintTextColor(0xFFA6ABB5);
        search.setTextSize(15);
        search.setPadding((int) dp(12), (int) dp(10), (int) dp(12), (int) dp(10));
        search.setBackground(Ui.round(0xFFF1F3F7, 12, this));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.bottomMargin = (int) dp(8);
        card.addView(search, slp);
        tvCount = new TextView(this);
        tvCount.setTextSize(12);
        tvCount.setTextColor(Ui.SUB);
        card.addView(tvCount);
        root.addView(card);

        // 列表
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setClipToPadding(false);
        list.setPadding((int) dp(16), 0, (int) dp(16), (int) dp(8));
        list.setVerticalScrollBarEnabled(false);
        list.setBackgroundColor(Color.TRANSPARENT);
        adapter = new AppAdapter();
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        tvEmpty = new TextView(this);
        tvEmpty.setText("正在读取应用列表…");
        tvEmpty.setTextColor(Ui.SUB);
        tvEmpty.setTextSize(14);
        tvEmpty.setGravity(Gravity.CENTER);
        tvEmpty.setPadding(0, (int) dp(18), 0, (int) dp(18));
        root.addView(tvEmpty);
        list.setEmptyView(tvEmpty);

        if (swWhitelist != null) {
            swWhitelist.setOnCheckedChangeListener((v, checked) -> refreshModeLabel());
        }
        swSystem.setOnCheckedChangeListener((v, checked) -> refresh());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b2, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b2, int c) { refresh(); }
            @Override public void afterTextChanged(Editable s) { }
        });
        refreshModeLabel();
        loadApps();
    }

    private Switch addSwitch(LinearLayout parent, String label, String sub) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, (int) dp(8), 0, (int) dp(8));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(15);
        t.setTextColor(Ui.TEXT);
        texts.addView(t);
        TextView s = new TextView(this);
        s.setText(sub);
        s.setTextSize(12);
        s.setTextColor(Ui.SUB);
        texts.addView(s);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(texts);
        Switch sw = new Switch(this);
        row.addView(sw);
        parent.addView(row);
        return sw;
    }

    private void refreshModeLabel() {
        if (forceShow) {
            tvMode.setText("当前：额外显示白名单（场景隐藏时仍显示）");
            return;
        }
        tvMode.setText(swWhitelist.isChecked()
                ? "当前：白名单（只显示名单内应用）"
                : "当前：黑名单（隐藏名单内应用）");
    }

    /**
     * 应用枚举放后台线程，避免 MIUI 上首次查询 200+ 应用把设置页主线程卡住。
     */
    private void loadApps() {
        final ContextRef ref = new ContextRef(getApplicationContext());
        new Thread(() -> {
            List<AppItem> out = new ArrayList<>();
            try {
                PackageManager pm = ref.c.getPackageManager();
                Intent launcher = new Intent(Intent.ACTION_MAIN);
                launcher.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> launchables = pm.queryIntentActivities(launcher, 0);
                Set<String> uiPackages = new HashSet<>();
                for (ResolveInfo ri : launchables) {
                    if (ri.activityInfo != null
                            && ri.activityInfo.applicationInfo != null) {
                        uiPackages.add(ri.activityInfo.applicationInfo.packageName);
                    }
                }
                for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
                    if (!uiPackages.contains(ai.packageName)) continue;
                    if (ai.packageName.equals(getPackageName())) continue;
                    AppItem item = new AppItem();
                    item.pkg = ai.packageName;
                    item.label = String.valueOf(ai.loadLabel(pm));
                    item.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                            || (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                    item.icon = ai.loadIcon(pm);
                    out.add(item);
                }
                Collections.sort(out, (a, b3) -> a.label.compareToIgnoreCase(b3.label));
            } catch (Throwable t) {
                Logs.w(ref.c, "apps", "load failed: " + t);
            }
            final List<AppItem> result = out;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                all.clear();
                all.addAll(result);
                loaded = true;
                refresh();
            });
        }, "load-apps").start();
    }

    /** 避免后台线程持有 Activity 强引用导致内存泄漏。 */
    private static final class ContextRef {
        final android.content.Context c;
        ContextRef(android.content.Context c) { this.c = c; }
    }

    private void refresh() {
        if (tvCount == null) return;
        String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        boolean showSystem = swSystem.isChecked();
        filtered.clear();
        for (AppItem it : all) {
            if (!showSystem && it.system) continue;
            if (!q.isEmpty()) {
                if (!it.label.toLowerCase(Locale.ROOT).contains(q)
                        && !it.pkg.toLowerCase(Locale.ROOT).contains(q)) continue;
            }
            it.checked = selected.contains(it.pkg);
            filtered.add(it);
        }
        adapter.notifyDataSetChanged();
        tvCount.setText("显示 " + filtered.size() + " 个 · 已选 " + selected.size()
                + " 个（仅列有界面的应用）");
        if (!loaded) {
            tvEmpty.setText("正在读取应用列表…");
        } else if (filtered.isEmpty()) {
            tvEmpty.setText("没有匹配的应用。试试清空搜索，或打开「显示系统应用」。");
        } else {
            tvEmpty.setText("");
        }
    }

    private void save() {
        if (forceShow) {
            PadPrefs.setForceShowApps(this, selected);
            PadAccessibilityService.applyEnabled(this);
            Toast.makeText(this, "额外显示白名单已保存 · " + selected.size() + " 个应用",
                    Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        PadPrefs.setAppListWhitelist(this, swWhitelist.isChecked());
        PadPrefs.setHiddenApps(this, selected);
        PadAccessibilityService.applyEnabled(this);
        Toast.makeText(this, (swWhitelist.isChecked() ? "白名单" : "黑名单")
                + "已保存 · " + selected.size() + " 个应用", Toast.LENGTH_SHORT).show();
        finish();
    }

    private final class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return filtered.size(); }
        @Override public Object getItem(int position) { return filtered.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Row r;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof Row) {
                r = (Row) convertView.getTag();
            } else {
                LinearLayout row = new LinearLayout(AppListActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding((int) dp(8), (int) dp(10), (int) dp(8), (int) dp(10));
                row.setBackground(Ui.round(Ui.CARD, 14, AppListActivity.this));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = (int) dp(6);
                row.setLayoutParams(lp);

                ImageView icon = new ImageView(AppListActivity.this);
                row.addView(icon, new LinearLayout.LayoutParams((int) dp(38), (int) dp(38)));

                LinearLayout texts = new LinearLayout(AppListActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding((int) dp(12), 0, (int) dp(8), 0);
                TextView label = new TextView(AppListActivity.this);
                label.setTextSize(15);
                label.setTextColor(Ui.TEXT);
                texts.addView(label);
                TextView pkg = new TextView(AppListActivity.this);
                pkg.setTextSize(11);
                pkg.setTextColor(Ui.SUB);
                pkg.setSingleLine(true);
                texts.addView(pkg);
                texts.setLayoutParams(new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                row.addView(texts);

                CheckBox cb = new CheckBox(AppListActivity.this);
                cb.setClickable(false);
                cb.setFocusable(false);
                row.addView(cb);

                r = new Row(row, icon, label, pkg, cb);
                row.setTag(r);
                convertView = row;
            }
            AppItem it = filtered.get(position);
            r.icon.setImageDrawable(it.icon);
            r.label.setText(it.label);
            r.pkg.setText(it.pkg);
            r.cb.setChecked(selected.contains(it.pkg));
            r.row.setOnClickListener(v -> {
                if (selected.contains(it.pkg)) selected.remove(it.pkg);
                else selected.add(it.pkg);
                it.checked = selected.contains(it.pkg);
                r.cb.setChecked(it.checked);
                tvCount.setText("显示 " + filtered.size() + " 个 · 已选 " + selected.size()
                        + " 个（仅列有界面的应用）");
            });
            return convertView;
        }
    }

    private static final class Row {
        final LinearLayout row;
        final ImageView icon;
        final TextView label;
        final TextView pkg;
        final CheckBox cb;
        Row(LinearLayout row, ImageView icon, TextView label, TextView pkg, CheckBox cb) {
            this.row = row; this.icon = icon; this.label = label; this.pkg = pkg; this.cb = cb;
        }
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
