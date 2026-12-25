package com.mitp.pad;

import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;
import rikka.sui.Sui;

/**
 * Shizuku 接入层：没有 Root 时，用 Shizuku 的 shell 身份执行原本依赖 su 的命令。
 *
 * Shizuku 以 shell（uid 2000）运行时，settings / appops / deviceidle / wm shell /
 * app_process 注入助手都能用；只有 oom_score_adj、renice 这类必须 uid 0 的操作
 * 需要 Shizuku 以 Root 启动（Shizuku.getUid() == 0）才执行。
 */
final class ShizukuBridge {
    private static final String TAG = "MiniTouchpad.Shizuku";
    private static final String[] MANAGER_PACKAGES = {
            "moe.shizuku.privileged.api", "com.spark.adb"
    };

    private ShizukuBridge() {}

    static boolean isInstalled(Context c) {
        if (c == null) return false;
        PackageManager pm = c.getPackageManager();
        for (String pkg : MANAGER_PACKAGES) {
            try {
                pm.getApplicationInfo(pkg, 0);
                return true;
            } catch (Throwable ignored) {
            }
        }
        try {
            return Sui.isSui();
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isRunning() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean hasPermission() {
        try {
            return isRunning() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isAvailable() {
        return hasPermission();
    }

    /** 诊断用：把 Shizuku 的安装/运行/授权/uid 状态打到 logcat。 */
    static void logStatus(Context c) {
        Log.i(TAG, "status installed=" + isInstalled(c) + " running=" + isRunning()
                + " granted=" + hasPermission() + " uid=" + uid());
    }

    /** Shizuku 服务进程的 uid：0 表示以 Root 启动，2000 表示 shell。 */
    static int uid() {
        try {
            return Shizuku.getUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    static boolean isRoot() {
        return isAvailable() && uid() == 0;
    }

    static boolean requestPermission(int requestCode) {
        if (!isRunning()) return false;
        try {
            Shizuku.requestPermission(requestCode);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "requestPermission failed", t);
            return false;
        }
    }

    /**
     * 用 Shizuku 的 shell 身份启动一个进程（等价于 su -c cmd）。
     * Shizuku API 13.1.5 把 newProcess 收成了 private，这里反射调用同一个实现，
     * 返回的 ShizukuRemoteProcess 是标准 Process，stdin/stdout 可直接走管道。
     */
    static Process startProcess(String cmd) throws Exception {
        Method m = Shizuku.class.getDeclaredMethod("newProcess",
                String[].class, String[].class, String.class);
        m.setAccessible(true);
        try {
            return (Process) m.invoke(null,
                    new String[]{"/system/bin/sh", "-c", cmd}, null, null);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw e;
        }
    }

    static final class Result {
        final int code;
        final String out;

        Result(int code, String out) {
            this.code = code;
            this.out = out;
        }
    }

    /** 执行一条 shell 命令并收集输出；超时或失败返回 null。 */
    static Result exec(String cmd, long timeoutMs) {
        if (!isAvailable()) return null;
        Process p = null;
        try {
            p = startProcess(cmd);
            final Process proc = p;
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] b = new byte[4096];
                    int n;
                    while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                } catch (Throwable ignored) {
                }
            }, "shizuku-reader");
            reader.setDaemon(true);
            reader.start();

            boolean done;
            if (p instanceof ShizukuRemoteProcess) {
                done = ((ShizukuRemoteProcess) p).waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS);
            } else {
                done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            }
            if (!done) {
                p.destroy();
                return null;
            }
            int code;
            try {
                code = p.exitValue();
            } catch (Throwable t) {
                code = -1;
            }
            reader.join(500);
            String out = new String(buf.toByteArray(), StandardCharsets.UTF_8);
            return new Result(code, out);
        } catch (Throwable t) {
            Log.w(TAG, "exec failed: " + cmd, t);
            return null;
        } finally {
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
