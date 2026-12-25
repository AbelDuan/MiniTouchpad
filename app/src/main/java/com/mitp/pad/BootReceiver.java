package com.mitp.pad;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机/覆盖安装后，按用户配置恢复无障碍开关与保活。
 * 只在 Root 增强已开启时动作；普通用户仍由系统无障碍服务自行处理。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) return;
        final Context app = context.getApplicationContext();
        if (!PadPrefs.rootEnabled(app)) return;
        new Thread(() -> {
            try {
                if (PadPrefs.rootAutoA11y(app)) {
                    RootBridge.autoEnableAccessibility(app);
                }
                if (PadPrefs.rootKeepAlive(app)) {
                    RootBridge.keepAlive(app);
                }
                // 覆盖安装/开机后若系统把服务记成 crashed，也顺手让它重新绑定。
                PadAccessibilityService.ensureBound(app);
                Logs.w(app, "boot", "restored root keepalive/a11y");
            } catch (Throwable t) {
                Logs.w(app, "boot", "restore failed: " + t);
            }
        }, "boot-keepalive").start();
    }
}
