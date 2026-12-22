package com.mitp.pad;

import android.content.Context;
import android.content.pm.PackageInfo;

/** 版本号统一从 APK 里读，避免设置页/关于页/更新检查各写一份常量后漂移。 */
final class AppInfo {
    private AppInfo() {}

    static String versionName(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    static long versionCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            if (android.os.Build.VERSION.SDK_INT >= 28) return pi.getLongVersionCode();
            return pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }
}
