# HyperEdge 侧边手势接入

触控板暴露一个显式广播接口，不需要 Root，也不依赖 HyperEdge 读取本应用私有数据。
HyperEdge 在 SystemUI 进程里执行侧边手势时，把触点坐标和所在侧发过来；触控板按当前
屏幕状态（外/内屏 × 横/竖）以及左右侧的记忆位置落位。

## 广播契约

| 项 | 值 |
| --- | --- |
| Action | `com.mitp.pad.action.CONTROL` |
| Component | `com.mitp.pad/.PadControlReceiver` |
| `com.mitp.pad.extra.MODE` | `toggle`（默认）/ `show` / `hide` / `enable` / `disable` / `move` |
| `com.mitp.pad.extra.SIDE` | `left` / `right`；省略时用 X 推断 |
| `com.mitp.pad.extra.X` | 触点物理像素 X；仅在没有 SIDE 时用于推断左右 |
| `com.mitp.pad.extra.Y` | 保留兼容；不再用于落点 |
| `com.mitp.pad.extra.Y_FRACTION` | 保留兼容；不再用于落点 |

使用显式组件名发送，避开 Android 8+ 的隐式广播限制。触控板落点由 MiniTouchpad
「位置记忆」演示页里的 4 个屏幕状态 × 左/右录制决定；
未录制时左侧默认宽 20%、右侧默认宽 80%、高度 72%。
`SIDE` 同时决定落点用左还是右位置槽，以及“同侧再触发关闭 / 异侧触发归位”。

## HyperEdge 侧实现

已在 HyperEdge 源码中加入 `TouchpadActions` 与 `EdgeAction.TOUCHPAD`：

```kotlin
object TouchpadActions {
    fun toggle(context: Context, anchorX: Float?, anchorY: Float?) {
        val metrics = context.resources.displayMetrics
        val x = anchorX?.takeIf { it > 0f }
        val y = anchorY?.takeIf { it > 0f }
        val side = when {
            x == null -> null
            x < metrics.widthPixels / 2f -> "left"
            else -> "right"
        }
        val i = Intent("com.mitp.pad.action.CONTROL")
            .setComponent(ComponentName("com.mitp.pad",
                "com.mitp.pad.PadControlReceiver"))
        i.putExtra("com.mitp.pad.extra.MODE", "toggle")
        if (side != null) i.putExtra("com.mitp.pad.extra.SIDE", side)
        if (x != null) i.putExtra("com.mitp.pad.extra.X", x)
        if (y != null) i.putExtra("com.mitp.pad.extra.Y", y)
        if (y != null && metrics.heightPixels > 0) {
            i.putExtra("com.mitp.pad.extra.Y_FRACTION",
                (y / metrics.heightPixels).coerceIn(0f, 1f))
        }
        context.sendBroadcast(i)
    }
}
```

`HyperActionExecutor.execute` 在 `anchorX/anchorY` 可用时直接调用该方法。这样：

- 关闭时从左侧滑：打开到当前状态左侧录制位置；从右侧滑则用右侧；
- 打开后从悬浮板当前所在侧再滑：完全关闭；
- 打开后从另一侧滑：移到当前状态该侧的录制位置；
- 完全关闭会清掉临时拖动位置，下次唤醒回到对应状态/该侧录制位置；闲置收起不清。

## 真实触点

HyperEdge 的 `SystemUiGestureStubHost` 已经在提交动作时传入 `lastTouchRawX` /
`lastTouchRawY`，因此不需要额外编写坐标采集代码。坐标是当前显示空间中的原始像素，
与触控板窗口的 `WindowMetrics` 坐标一致。
