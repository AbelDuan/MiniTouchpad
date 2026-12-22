package com.mitp.pad;

import android.graphics.Region;
import android.util.Log;
import android.view.View;
import android.view.ViewTreeObserver;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 给悬浮窗口设置真正的可触摸区域（不只是 View 自己的 onTouch 判断）。
 * ViewTreeObserver.OnComputeInternalInsetsListener 是系统内部接口，用反射接入；
 * 失败时窗口保持默认矩形区域，功能不会崩，也不会阻止落回普通触摸判断。
 */
final class TouchRegionBridge {

    interface Provider {
        Region region();
    }

    private static final String TAG = "PadRegion";
    private static final int TOUCHABLE_INSETS_REGION = 3;

    private TouchRegionBridge() { }

    /** 返回的监听器对象需要由调用方长期持有，避免被 GC 后区域失效。 */
    static Object install(View view, Provider provider) {
        try {
            Class<?> listenerClass = Class.forName(
                    "android.view.ViewTreeObserver$OnComputeInternalInsetsListener");
            Method add = ViewTreeObserver.class.getDeclaredMethod(
                    "addOnComputeInternalInsetsListener", listenerClass);
            add.setAccessible(true);
            Class<?> infoClass = Class.forName(
                    "android.view.ViewTreeObserver$InternalInsetsInfo");
            Field regionField = infoClass.getField("touchableRegion");
            Method setTouchableInsets = infoClass.getMethod("setTouchableInsets", int.class);

            InvocationHandler handler = (proxy, method, args) -> {
                if (!"onComputeInternalInsets".equals(method.getName())
                        || args == null || args.length != 1) {
                    return null;
                }
                try {
                    Object info = args[0];
                    Region target = (Region) regionField.get(info);
                    target.set(provider.region());
                    setTouchableInsets.invoke(info, TOUCHABLE_INSETS_REGION);
                } catch (Throwable ignored) {
                    // 保持窗口默认触摸区域；绘制与手势逻辑不受影响。
                }
                return null;
            };
            Object listener = Proxy.newProxyInstance(
                    listenerClass.getClassLoader(), new Class<?>[]{listenerClass}, handler);
            add.invoke(view.getViewTreeObserver(), listener);
            Log.i(TAG, "touchable region bridge installed");
            return listener;
        } catch (Throwable t) {
            Log.i(TAG, "touchable region bridge unavailable: " + t);
            return null;
        }
    }
}
