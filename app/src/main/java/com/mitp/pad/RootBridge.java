package com.mitp.pad;

import android.content.Context;
import android.content.ComponentName;
import android.graphics.Rect;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Root 增强层（可选）。
 *
 * 只做两件事，都通过 su 执行，失败一律静默 —— 无 Root 设备的全部功能都在
 * 无障碍基础层里，这里只省去用户手动操作：
 *  1. autoEnableAccessibility：写 Settings.Secure 把本服务的无障碍打开；
 *  2. keepAlive：调低 oom_score_adj + 加 deviceidle 白名单，减少被系统杀掉。
 *
 * 探测纪律（旧版识别不到 KernelSU 的原因都在这三条）：
 *  - 不能只试 PATH 里的 "su"：KernelSU 装在 /system/bin/su，Magisk 在 /debug_ramdisk/su，
 *    老机型还有 /sbin/su。逐个绝对路径试，命中就记住。
 *  - 不能无超时 waitFor：KernelSU 首次会弹授权框，阻塞会把主线程卡死（ANR），
 *    看起来就是"没识别到"。每次探测最多等 6 秒。
 *  - 探测必须在后台线程：UI 用 probeAsync，主线程只收结果。
 */
public final class RootBridge {

    private static final String TAG = "MiniTouchpad.Root";

    /** 探测回调（在后台线程回调，调用方自行切主线程）。 */
    public interface ProbeCallback {
        /** @param detail 命中时是 su 路径，失败时是原因摘要。 */
        void onResult(boolean available, String detail);
    }

    /** 按优先级排列的 su 候选：KernelSU / Magisk / 传统 root 都覆盖。 */
    private static final String[] CANDIDATES = {
            "su",
            "/system/bin/su",
            "/debug_ramdisk/su",
            "/data/adb/ksu/bin/su",
            "/data/adb/magisk/su",
            "/sbin/su",
            "/su/bin/su",
            "/system/xbin/su",
            "/system_ext/bin/su",
            "/product/bin/su",
            "/vendor/bin/su",
    };

    private static final long PROBE_TIMEOUT_SEC = 10;
    private static final long EXEC_TIMEOUT_SEC = 15;
    private static final Pattern STAGE_BOUNDS_RE = Pattern.compile(
            "stageBounds=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]");
    private static final Pattern ROOT_BOUNDS_RE = Pattern.compile(
            "rootBounds=Rect\\((-?\\d+), (-?\\d+) - (-?\\d+), (-?\\d+)\\)");

    private static volatile String suPath;
    private static volatile Boolean cached;
    private static volatile long cachedAt;
    private static volatile String cachedDetail = "";
    private static volatile boolean probing;

    private RootBridge() {}

    /** 已命中的 su 路径；未探测到为 null。 */
    static String suPath() { return suPath; }

    /** 最近一次探测的说明（su 路径或失败原因）。 */
    static String lastDetail() { return cachedDetail; }

    /** 后台线程探测（不阻塞 UI）。结果同时写入缓存。 */
    static void probeAsync(ProbeCallback cb) {
        if (probing) return;
        probing = true;
        new Thread(() -> {
            boolean ok = probeNow();
            probing = false;
            if (cb != null) cb.onResult(ok, cachedDetail);
        }, "root-probe").start();
    }

    /** 同步探测，带缓存（30 秒）。只允许在后台线程调用。 */
    static boolean isAvailable() {
        long now = System.currentTimeMillis();
        Boolean c = cached;
        if (c != null && now - cachedAt < 30000) return c;
        return probeNow();
    }

    /** 强制重新探测（后台线程调用）。 */
    static boolean checkAgain() {
        cached = null;
        return probeNow();
    }

    /** 真正的多路径探测。命中后记住 suPath。 */
    private static synchronized boolean probeNow() {
        // 已知路径先直接验证一次，命中就省掉全量扫描
        if (suPath != null && trySu(suPath)) {
            cached = true; cachedAt = System.currentTimeMillis();
            cachedDetail = suPath;
            return true;
        }
        Set<String> tried = new HashSet<>();
        for (String cand : CANDIDATES) {
            if (cand == null || cand.isEmpty() || !tried.add(cand)) continue;
            if (trySu(cand)) {
                suPath = cand;
                cached = true;
                cachedAt = System.currentTimeMillis();
                cachedDetail = cand;
                Log.i(TAG, "root ok via " + cand);
                return true;
            }
        }
        cached = false;
        cachedAt = System.currentTimeMillis();
        cachedDetail = "未找到可用的 su（KernelSU 需在管理器里给本应用授权）";
        Log.w(TAG, "root probe failed: no usable su in candidates");
        return false;
    }

    /** 跑一次 `su -c id -u`，超时即放弃。 */
    private static boolean trySu(String path) {
        Process p = null;
        try {
            p = new ProcessBuilder(path, "-c", "id -u").redirectErrorStream(true).start();
            if (!p.waitFor(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                Log.w(TAG, "try " + path + " -> timeout");
                return false;
            }
            String out = readAll(p).trim();
            int code = p.exitValue();
            // 有的实现会在前面打一行提示，取最后一行判断
            String last = out.isEmpty() ? "" : out.substring(out.lastIndexOf('\n') + 1).trim();
            boolean ok = "0".equals(last) || "0".equals(out);
            if (!ok) Log.w(TAG, "try " + path + " rc=" + code + " out=[" + out + "]");
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "try " + path + " ex=" + t);
            return false;
        } finally {
            if (p != null) p.destroy();
        }
    }

    /**
     * App 是否已持有 WRITE_SECURE_SETTINGS。
     *
     * 这是本机（越狱版 KernelSU）唯一可靠的“自动开无障碍”通道：
     * 该环境里 /system/bin/su 的 SELinux 标签是 `?`，普通 App 域执行直接 EACCES，
     * dsh-go 那类能用的都是自带 native 提权库走内核通道。所以这里改成：
     * 由 root/adb 一次性 `pm grant` 授予该权限，之后 App 自己读写 settings，不再需要 su。
     */
    static boolean canWriteSecure(Context c) {
        return c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS")
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /**
     * 自动开启无障碍服务。
     * 优先用 WRITE_SECURE_SETTINGS 直接写（无需 root）；没这个权限才退回 su。
     */
    static boolean autoEnableAccessibility(Context c) {
        String me = c.getPackageName() + "/" + PadAccessibilityService.class.getName();
        String cur = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String next;
        if (cur == null || cur.isEmpty()) {
            next = me;
        } else if (cur.contains(me)) {
            next = cur; // 已在列表里，保留其它服务
        } else {
            next = cur + ":" + me;
        }

        if (canWriteSecure(c)) {
            try {
                Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
                Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ACCESSIBILITY_ENABLED, "1");
                Log.i(TAG, "a11y enabled via WRITE_SECURE_SETTINGS");
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "direct settings write failed: " + t);
            }
        }
        boolean ok = exec("settings put secure enabled_accessibility_services '" + next + "'"
                + " && settings put secure accessibility_enabled 1");
        Log.i(TAG, "a11y enabled via su: " + ok);
        return ok;
    }

    /** 无障碍服务是否已在系统启用列表里（和 App 的 PadPrefs.enabled 独立）。 */
    static boolean isAccessibilityEnabled(Context c) {
        String flat = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (flat == null || flat.isEmpty()) return false;
        ComponentName me = new ComponentName(c, PadAccessibilityService.class);
        for (String item : flat.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(item.trim());
            if (me.equals(cn)) return true;
        }
        return flat.contains(c.getPackageName() + "/" + PadAccessibilityService.class.getName());
    }

    /** 把启用列表里属于本应用的无障碍条目全部摘掉（含 `pkg/.Class` 简写），其它服务原样保留。 */
    static String withoutOwnAccessibility(Context c, String flat) {
        if (flat == null || flat.isEmpty()) return "";
        ComponentName me = new ComponentName(c, PadAccessibilityService.class);
        StringBuilder sb = new StringBuilder();
        for (String item : flat.split(":")) {
            String s = item.trim();
            if (s.isEmpty()) continue;
            ComponentName cn = ComponentName.unflattenFromString(s);
            if (me.equals(cn)) continue;
            if (sb.length() > 0) sb.append(':');
            sb.append(s);
        }
        return sb.toString();
    }

    /** 写启用列表。有 WRITE_SECURE_SETTINGS 直接写，否则退回 root 的 settings。 */
    static boolean writeEnabledAccessibilityServices(Context c, String value) {
        if (canWriteSecure(c)) {
            try {
                return Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value == null ? "" : value);
            } catch (Throwable t) {
                Log.w(TAG, "write a11y list failed: " + t);
            }
        }
        String v = value == null ? "" : value.replace("'", "");
        return exec("settings put secure enabled_accessibility_services '" + v + "'");
    }

    /** 把系统无障碍总开关写回 1（摘掉最后一个服务时系统可能把它清成 0）。 */
    static boolean enableAccessibilitySwitch(Context c) {
        if (canWriteSecure(c)) {
            try {
                return Settings.Secure.putString(c.getContentResolver(),
                        Settings.Secure.ACCESSIBILITY_ENABLED, "1");
            } catch (Throwable t) {
                Log.w(TAG, "write a11y switch failed: " + t);
            }
        }
        return exec("settings put secure accessibility_enabled 1");
    }

    /**
     * 无障碍保活：发现系统启用列表丢了就补回，再把自己的进程优先级和电池策略抬高。
     * 由服务每 120 秒、任务卡片被划掉、开机广播三条路径调用。
     */
    static boolean ensureAccessibilityAndKeepAlive(Context c) {
        boolean a11y = isAccessibilityEnabled(c);
        if (!a11y && PadPrefs.rootAutoA11y(c)) a11y = autoEnableAccessibility(c);
        if (!a11y) return false;
        if (!PadPrefs.rootKeepAlive(c)) return true;
        return keepAlive(c);
    }

    /** 有 su 时给自己补授 WRITE_SECURE_SETTINGS，之后就无需 root。 */
    static boolean grantSelf(Context c) {
        return exec("pm grant " + c.getPackageName()
                + " android.permission.WRITE_SECURE_SETTINGS");
    }

    /** Root 或 Shizuku 至少有一个可用。 */
    static boolean isPrivilegedAvailable() {
        return isAvailable() || ShizukuBridge.isAvailable();
    }

    /** 能执行 uid 0 才允许的操作（su 或 Root 启动的 Shizuku）。 */
    static boolean isRootCapable() {
        return isAvailable() || ShizukuBridge.isRoot();
    }

    /** 保活：oom_score_adj=-1000 / renice（需 uid 0）+ deviceidle 白名单、appops、standby。 */
    static boolean keepAlive(Context c) {
        int pid = android.os.Process.myPid();
        String pkg = c.getPackageName();
        // 不把失败藏起来：最后用一次真实状态查询作为返回码，便于设置页和日志判断是否生效。
        // Shizuku 以 shell 运行时没有权限写别的进程的 oom_score_adj / renice，
        // 这两条只在 su 或 Root 启动的 Shizuku 下执行；其余保活项 shell 都能做。
        String cmd = (isRootCapable()
                ? "echo -1000 > /proc/" + pid + "/oom_score_adj 2>/dev/null; "
                + "renice -n -20 -p " + pid + " >/dev/null 2>&1; "
                : "")
                + "dumpsys deviceidle whitelist +" + pkg + " >/dev/null 2>&1; "
                + "cmd appops set " + pkg + " RUN_IN_BACKGROUND allow >/dev/null 2>&1; "
                + "cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1; "
                + "cmd appops set " + pkg + " START_FOREGROUND allow >/dev/null 2>&1; "
                + "cmd activity set-standby-bucket " + pkg + " active >/dev/null 2>&1; "
                + "cmd activity set-inactive " + pkg + " false >/dev/null 2>&1; "
                + "cmd deviceidle whitelist | grep -q '" + pkg + "'";
        return exec(cmd);
    }

    /** 启动一个特权进程：优先 su，没有 Root 时走 Shizuku 的 shell 进程。 */
    static Process startProcess(String cmd) throws Exception {
        if (isAvailable()) {
            String su = suPath;
            if (su == null) throw new IOException("su unavailable");
            return new ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start();
        }
        if (ShizukuBridge.isAvailable()) {
            return ShizukuBridge.startProcess(cmd);
        }
        throw new IOException("no privileged backend");
    }

    /** 执行命令并取 stdout（exit 0 才返回内容）；Root 或 Shizuku 均可。 */
    static String execCapture(String cmd, long timeoutMs) {
        if (isAvailable()) {
            String su = suPath;
            if (su == null) return null;
            Process p = null;
            try {
                p = new ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start();
                if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    p.destroyForcibly();
                    return null;
                }
                if (p.exitValue() != 0) return null;
                return readAll(p);
            } catch (Throwable t) {
                Log.w(TAG, "execCapture failed: " + t);
                return null;
            } finally {
                if (p != null) p.destroy();
            }
        }
        if (ShizukuBridge.isAvailable()) {
            ShizukuBridge.Result r = ShizukuBridge.exec(cmd, timeoutMs);
            if (r == null || r.code != 0) return null;
            return r.out;
        }
        return null;
    }

    /** 在特权 shell 里执行；返回是否成功。 */
    private static boolean exec(String cmd) {
        if (isAvailable()) {
            String su = suPath;
            if (su == null) return false;
            Process p = null;
            try {
                p = new ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start();
                if (!p.waitFor(EXEC_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    return false;
                }
                int code = p.exitValue();
                if (code != 0) Log.w(TAG, "exec rc=" + code + " cmd=" + cmd);
                return code == 0;
            } catch (Throwable t) {
                Log.w(TAG, "exec failed: " + t);
                return false;
            } finally {
                if (p != null) p.destroy();
            }
        }
        if (ShizukuBridge.isAvailable()) {
            ShizukuBridge.Result r = ShizukuBridge.exec(cmd, EXEC_TIMEOUT_SEC * 1000L);
            if (r == null) return false;
            if (r.code != 0) Log.w(TAG, "shizuku exec rc=" + r.code + " cmd=" + cmd);
            return r.code == 0;
        }
        return false;
    }

    private static String readAll(Process p) {
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) out.append(line).append('\n');
        } catch (Throwable ignored) { }
        return out.toString();
    }

    /**
     * 查询当前默认屏上真正装载了任务的小米多分屏 stage 数。
     *
     * 不能数 dumpsys activity 的 topResumedActivity 缩进：多分屏下该行是 8 个
     * 空格，普通全屏是 4 个空格；旧查询写成 4 个空格时在三分屏里恒为 0，
     * 导致普通光标顶边永远不能进入布局移动。这里直接使用 WMSHELL dump 的
     * stageOrder 状态，mActive 且 mHasRootTask 的 stage 才是有效 stage。
     */
    static int multipleSplitStageCount() {
        String cmd = "wm shell dump | grep -E "
                + "'MultipleSplitRootTaskOrganizer DisplayId=|MultipleSplitActive=|"
                + "^[[:space:]]+mId: STAGE_'";
        String out = execCapture(cmd, 3000);
        if (out == null) return 0;
        try {
            boolean inDisplay0 = false;
            boolean active = false;
            Set<String> activeStages = new HashSet<>();
            for (String line : out.split("\n")) {
                if (line.contains("MultipleSplitRootTaskOrganizer DisplayId=")) {
                    inDisplay0 = line.contains("DisplayId=0");
                    continue;
                }
                if (!inDisplay0) continue;
                if (line.contains("MultipleSplitActive=")) {
                    active = line.trim().endsWith("=true");
                } else if (line.trim().startsWith("mId: STAGE_")
                        && line.contains("mActive: true")
                        && line.contains("mHasRootTask: true")) {
                    // 同一个 stage 会在 organizer 的嵌套 dump 里重复出现，
                    // 按 STAGE_x 去重，否则 3 个活跃 stage 会被数成 6 个。
                    String id = line.trim().substring("mId: ".length());
                    int end = id.indexOf(' ');
                    if (end > 0) id = id.substring(0, end);
                    activeStages.add(id);
                }
            }
            return active ? activeStages.size() : 0;
        } catch (Throwable t) {
            Log.w(TAG, "multipleSplitStageCount failed: " + t);
            return 0;
        }
    }

    /**
     * 从 WMSHELL dump 中找当前多分屏“下一屏”离屏 stage 的索引：
     * leftSide=true 表示让布局向右移动、从左侧进入的 stage；false 表示右侧。
     * 返回 -1 表示当前方向没有离屏 stage 或查询失败。
     *
     * 三指手势会和 Pad 上真实按住的手指同时进入 InputMonitor，指针数变成 4；
     * 这里直接使用系统自带的 moveOffscreenStageToScreen，避免物理手指干扰。
     */
    static int multipleSplitOffscreenIndex(boolean leftSide) {
        String cmd = "wm shell dump | grep -E "
                + "'MultipleSplitRootTaskOrganizer DisplayId=|MultipleSplitActive=|"
                + "offScreenSplitIndex=|stageBounds=|rootBounds='";
        String out = execCapture(cmd, 3000);
        if (out == null) return -1;
        try {
            boolean inDisplay0 = false;
            boolean active = false;
            List<Rect> bounds = new ArrayList<>();
            Set<Integer> offscreen = new HashSet<>();
            Rect root = null;
            for (String line : out.split("\n")) {
                if (line.contains("MultipleSplitRootTaskOrganizer DisplayId=")) {
                    if (inDisplay0) break;
                    inDisplay0 = line.contains("DisplayId=0");
                    continue;
                }
                if (!inDisplay0) continue;
                if (line.contains("MultipleSplitActive=")) {
                    active = line.trim().endsWith("=true");
                } else if (line.contains("offScreenSplitIndex=SPLIT_")) {
                    int at = line.indexOf("SPLIT_") + 6;
                    String num = line.substring(at).replaceAll("[^0-9].*$", "");
                    if (!num.isEmpty()) offscreen.add(Integer.parseInt(num));
                } else if (line.contains("stageBounds=")) {
                    Matcher m = STAGE_BOUNDS_RE.matcher(line);
                    if (m.find()) {
                        bounds.add(new Rect(Integer.parseInt(m.group(1)),
                                Integer.parseInt(m.group(2)),
                                Integer.parseInt(m.group(3)),
                                Integer.parseInt(m.group(4))));
                    }
                } else if (line.contains("rootBounds=")) {
                    Matcher m = ROOT_BOUNDS_RE.matcher(line);
                    if (m.find()) {
                        root = new Rect(Integer.parseInt(m.group(1)),
                                Integer.parseInt(m.group(2)),
                                Integer.parseInt(m.group(3)),
                                Integer.parseInt(m.group(4)));
                    }
                }
            }
            if (!active || root == null) return -1;
            int best = -1;
            int bestDistance = Integer.MAX_VALUE;
            for (int index : offscreen) {
                if (index < 0 || index >= bounds.size()) continue;
                Rect r = bounds.get(index);
                int distance;
                if (leftSide) {
                    // 左侧离屏既可能是“跨过左边缘”，也可能是等宽四屏时完全在
                    // 左边、和屏幕之间隔着 divider 间隙；两种都要能作为下一步。
                    if (r.left >= root.left) continue;
                    distance = Math.max(0, root.left - r.right);
                } else {
                    // 右侧同理：等宽布局下下一 stage 可能从 root.right 之外
                    //（left >= root.right）才开始，严格判断 < 会永远找不到它。
                    if (r.right <= root.right) continue;
                    distance = Math.max(0, r.left - root.right);
                }
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = index;
                }
            }
            return best;
        } catch (Throwable t) {
            Log.w(TAG, "multipleSplitOffscreenIndex failed: " + t);
            return -1;
        }
    }

    /** 让指定离屏 stage 进入屏幕（系统自带的单步移动/吸附动画）。 */
    static boolean moveMultipleSplitStage(int index) {
        if (index < 0) return false;
        return exec("wm shell MultipleSplit moveOffscreenStageToScreen " + index);
    }
}
