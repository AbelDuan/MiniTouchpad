# 迷你触控板（MiniTouchpad）

基于 [eosed/VirtualTouchpad](https://github.com/eosed/VirtualTouchpad) 方案的二次开发。保留原项目署名，在它的基础上重做了 UI 与手势体系。

**仓库**：<https://github.com/AbelDuan/MiniTouchpad> ｜ **下载**：[Releases](https://github.com/AbelDuan/MiniTouchpad/releases)

**版本：2.9.5（versionCode 33）· 已合并上游 v1.8.0**

## 相对原版的主要改动

### 1. 唤出方式

| 方式 | 怎么用 |
| --- | --- |
| 控制中心磁贴 | 编辑通知栏 → 加「迷你触控板」磁贴 |
| HyperDock 侧边栏 | 快捷方式自动收录本应用磁贴；或活动 `com.mitp.pad/.ToggleActivity`；或 URL `mitp://toggle` |

**长按唤出：三条路都已试过并排除**（详见「已知限制」）。

**不做任何覆盖式唤醒层。** 曾经的「按住唤出·跟随手指」需要一个透明窗口接住触摸来取坐标，
实测它会把底部整条和屏幕右边缘的触摸一起吃掉——底部中间点不动、右侧系统返回手势失效。
已彻底删除：唤醒只走磁贴 / 侧边栏。

> 教训：只要窗口盖在屏幕上，它就会参与触摸分发。想让系统手势和下层应用完全不受影响，
> 就不能有覆盖层；而拿不到覆盖层就拿不到手指坐标。两者不可兼得。

### 2. 隐藏方式（已对齐上游 v1.8.0 语义）
- **闲置自动收起**开关：关掉后触控板一直停在原位（等效上游 `autoCollapse`）。
- **收起等待时长**滑杆：3–60 秒（等效上游 `collapseSeconds`，默认 12 秒）。
- 到时间后板与光标一起隐藏，再用磁贴/侧边栏唤出。

### 3. 瞬间滑动 + 光标复位（重点改造）
- 甩动位移 / 速度阈值可调。
- **拖动时光标一直可见并逐帧实时跟随**（不做节流，跟手感优先）。
- **一识别为快速拖动就立刻藏光标**：不等抬手判定，避免「先跟着甩一段才消失」；
  翻页结束后光标**保持隐藏**，等下一次正常拖动再渐入显示（140ms 淡入）。
- 快速甩动＝在光标处注入同向翻页/滚动。

### 4. 长按拖动
长按成立后不松手继续移动，会续接同一个手势笔（`continueStroke`），
等于「按住 + 拖动」——可以移动图片、选择文字、拖拽列表项。

### 5. 长按判定
- 长按时长由写死的 420ms 改为可调（250–650ms，默认 380ms），舒适区 320–450ms。

### 5·1. 分场景自动隐藏
- 锁屏/熄屏、输入法、通知栏/控制中心、全屏视频、游戏、指定应用名单——六个维度独立开关。
- 「指定应用」名单与「长按黑名单」相互独立。

### 10. 手势性能

滑动掉帧的根因是**手势期间仍在跑跨进程判定**：`getWindows()`、`keyguard` 都是 IPC，
每秒跑一到两次就足以让 overlay 动画掉帧。现在的处理：

- 手指按下到抬起之间（`gestureActive`）完全跳过窗口判定、轮询与无障碍事件处理；
- `TYPE_WINDOWS_CHANGED` 事件节流到 250ms 一次（列表滚动时事件极密）；
- 摇杆位移不足 0.5px 不重绘；
- 光标**逐帧实时提交**（不做 40ms 节流——实测节流后跟手感明显变差）；
- 悬浮板**不使用** `LAYER_TYPE_HARDWARE`：overlay 窗口上它反而导致整层重录，实测更卡。

### 11. 材质：只有两层
早期玻璃质感叠了 5 层渐变 + 高光 + 内外阴影，透明度怎么调都不干净。现在只保留：

1. **外圈边缘**——就是「摇杆帽以外」的整个环（摇杆帽只占半径 38%，外圈占外侧 62%），
   视觉范围与实际可长按拖板的区域完全一致（不再是「中间空一环」）。
   透明度独立可调，调到 0 就完全看不见；
2. **摇杆帽**——中心的实心圆，透明度独立可调。

### 12. 应用图标
自适应图标（前景矢量：轨道 + 摇杆帽 + 滑动轨迹），随系统主题裁切。

### 13. MIUIX 风格 UI
- 全部动态构建：圆角卡片、分组标题、强调色滑块、开关行、数值实时显示。
- 悬浮板新增四档质感：玻璃 / 拟物内凹 / 哑光深灰 / 极简线性。
- 尺寸、透明度、收起露出比例均可调。

## 两套方案（本版已移除 LSPosed 层）

| 方案 | 依赖 | 功能 | 开关 |
| --- | --- | --- | --- |
| 基础方案 | 无障碍服务，免 Root | 悬浮板、手势、隐藏、场景、光标复位全部核心功能 | 始终可用 |
| 自动启用方案 | 一次性授权 `WRITE_SECURE_SETTINGS`（root 或 adb 一条命令） | 自动写入无障碍开关、保活（有 su 调 oom，无 su 引导电池白名单） | 设置页独立开关 |

- **无授权** 用户：基础方案功能完整，手动开一次无障碍即可用全部功能。
- **已授权**：进设置页自动启用无障碍，不跳系统设置；之后无需再授权。
- 本版不含任何 Xposed / LSPosed 代码，也不会被识别为 LSPosed 模块。

### 为什么不用 su

本机（越狱版 KernelSU）里 `/system/bin/su` 的 SELinux 标签是 `?`，普通 App 域执行直接
`EACCES`；能拿 root 的 App（如 dsh-go）都是自带 native 提权库走内核通道，不是 exec su。
所以本版把「自动开无障碍」改成**一次性授予 `WRITE_SECURE_SETTINGS`**：

```
pm grant com.mitp.pad android.permission.WRITE_SECURE_SETTINGS
```

root shell 或 adb shell 执行一次即可，之后 App 自己读写无障碍开关，稳定且不需要 root。
设置页「如何一次性授权」里内置了这条命令和复制按钮。

## 安装与首次使用

1. 安装 APK。
2. 打开应用 → 点「无障碍服务」→ 找到「迷你触控板」→ 开启（必须）。
   - 有 Root 且开了「Root 自动开启无障碍」时可免此步。
3. 唤出：下拉通知栏点「迷你触控板」磁贴，或用 HyperDock 侧边栏里的快捷方式。
4. 在板内滑动移光标、轻点点按、按住不动长按、快速一甩翻页。
5. 想挪动整块板：按住**外圈**（摇杆帽以外，占半径外侧 62%）到设定时长，振动后即可拖动；
   直接按外圈靠外一段则会立刻进入拖动。

## 构建

本机（arm64 proot）用 `build.sh` 离线构建：aapt2 编译资源 → JDK17 javac → d8 → zip → zipalign → apksigner。
SDK 用 **platform 37 / targetSdk 37**（Android 17），工具链统一走 `~/.dsh/toolchain/env.sh`。

> 调试注意：**不要对本应用用 `am force-stop`** —— Android 会因此把它登记的无障碍服务
> 从启用列表里移除，服务不会自动回来，表现就是"悬浮板消失、开关还是开的"。
> 恢复：`settings put secure enabled_accessibility_services "<原值>:com.mitp.pad/com.mitp.pad.PadAccessibilityService"`。
产物在 `dist/`。标准 Android 工程也可用 Gradle（`./gradlew assembleDebug`，需 compileSdk 36）。

## 已知限制

想让「长按唤出 + 跟随手指」与「完全不影响其它应用」同时成立，需要拿到触摸坐标而又不接住触摸。
Android 上这做不到，三条路都验证失败：

| 方案 | 失败原因 |
| --- | --- |
| 透明覆盖层读触摸 | 会吃掉底部整条与屏幕右边缘，系统侧滑/返回手势失效 |
| 无障碍 `FLAG_SEND_MOTION_EVENTS` | 加上 `setMotionEventSources` 后系统把触摸**独占**给服务，全屏应用点不动 |
| 直读 `/dev/input/event*`（evdev） | 被 Android devices cgroup 拦截：普通应用域不允许 `c:13:*`；`chmod 666`、SELinux 策略注入都无效，且无 avc 审计 |

结论：唤出只走磁贴 / 侧边栏。若将来能改 devices cgroup（需要内核级操作），`EvdevTouch.java`
的解析代码已写好，打开 `evdev_on` 即可启用。

## 上游同步记录

| 本项目版本 | 基线 |
| --- | --- |
| 2.0.0 – 2.5.0 | eosed/VirtualTouchpad v1.7.2 |
| **2.6.0 – 2.9.5** | **v1.8.0** |

v1.8.0 的改动已全部并入：`autoCollapse` / `collapseSeconds` 设置、`expandPad()`、
`UpdateChecker`（检查上游 Release）、`INTERNET` 权限、闲置文案统一为「收起」。
上游用 XML 布局与 `bindSeek`，本项目是纯代码构建，因此只移植语义、不照搬实现。

## 许可与署名

原项目 [eosed/VirtualTouchpad](https://github.com/eosed/VirtualTouchpad) 采用 PolyForm Noncommercial 1.0.0 + 商业授权双许可。本二次开发保留原作者署名，非商业用途自由修改分发。
