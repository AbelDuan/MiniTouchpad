package com.mitp.pad;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

/** 静态快捷方式 / 其它应用发来的开关请求。 */
public class ToggleReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        toggle(c);
    }

    static void toggle(Context c) {
        // 服务没绑定（crashed / 刚被杀）时板其实没显示：按“打开”处理，
        // 即使 PadPrefs.enabled 还留着旧 true，也不能第一次点击变成关闭。
        boolean live = PadAccessibilityService.isServiceBound() && PadPrefs.enabled(c);
        boolean now = !live;
        PadPrefs.setEnabled(c, now);
        PadAccessibilityService.applyEnabled(c);
        Toast.makeText(c, now ? "迷你触控板已开启" : "迷你触控板已关闭", Toast.LENGTH_SHORT).show();
    }
}
