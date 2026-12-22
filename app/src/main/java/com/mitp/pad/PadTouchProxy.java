package com.mitp.pad;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Region;
import android.view.MotionEvent;
import android.view.View;

/**
 * 键盘弹出后，触控板的透明窗口可能和键盘重叠；为了不挡住键盘，
 * 视觉窗口会切成不可触摸，由这个只覆盖可见手柄的小代理接力。
 * 事件坐标会平移回 PadView 的本地坐标，原始坐标（getRawX/Y）保持不变。
 */
class PadTouchProxy extends View {

    interface Delegate {
        void onProxyTouch(MotionEvent event);
    }

    private final Delegate delegate;
    private Object touchRegionListener;

    PadTouchProxy(Context c, Delegate delegate) {
        super(c);
        this.delegate = delegate;
        setBackgroundColor(Color.TRANSPARENT);
        touchRegionListener = TouchRegionBridge.install(this, () -> {
            int w = getWidth(), h = getHeight();
            Region region = new Region();
            if (w > 0 && h > 0) {
                android.graphics.Path path = new android.graphics.Path();
                path.addCircle(w / 2f, h / 2f, Math.min(w, h) / 2f,
                        android.graphics.Path.Direction.CW);
                region.setPath(path, new Region(0, 0, w, h));
            }
            return region;
        });
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (delegate != null) delegate.onProxyTouch(e);
        return true;
    }
}
