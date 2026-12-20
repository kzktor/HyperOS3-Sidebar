# HyperOS3侧栏侧滑呼出

为 HyperOS 3 出厂桌面（`com.miui.home` 6.01.05.2258）补上 HyperOS 4 的“边缘内滑 → 停顿 → 松手呼出侧边栏”手势，以及官方式的“水滴把手 → 三点柄 → 侧边栏”过渡。

## 形态

- LSPosed 模块 APK，包名 `com.yg.os4sidebar`
- 作用域：仅 `com.miui.home`
- 版本：0.1
- 无应用界面、无桌面图标，仅在 LSPosed 中启用
- 运行环境：需要 OS4 手机管家（安全中心）提供侧边栏服务
- 签名：本地调试签名

LSPosed 模块简介：为HyperOS 3桌面添加侧边栏侧滑停顿打开的功能，需要搭配HyperOS 4的手机管家

最终 APK：本地构建输出为 `build/os4-sidebar-gesture.apk`；发布版本见 GitHub Releases。

## 使用

1. 安装 APK。
2. LSPosed 中启用“HyperOS3侧栏侧滑呼出”，作用域勾选“系统桌面（com.miui.home）”。
3. 重启桌面或重启手机。
4. 从屏幕左/右边缘（横屏、竖屏均可，接近顶部到底部均可）向内滑动（相对按下位置至少移动约 24dp），从手指按下起保持满 0.4 秒后松手。

拖动阶段显示系统返回手势的水滴把手；按侧边动画总时长触发后（400ms）水滴收缩为深色三点柄（抽象侧边栏图标）；松手后手机管家侧边栏从屏幕纵向中央展开。明显往边缘回拉可以取消。三点柄过渡使用系统悬浮窗，在桌面和第三方应用上都可见。

## 构建

Windows PowerShell：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

需要 JDK 21、Android SDK（`platforms/android-37.0` 与 `build-tools/37.0.0`）和 Python；`build.ps1` 顶部的 SDK/JDK 路径按本机环境调整。首次构建会生成 `keystore.jks`，签名私钥不纳入仓库。

## 过渡时序

1. **拖动**：不接管、不隐藏系统原生 `GestureBackArrowView`，水滴把手完全走桌面原有返回手势逻辑。
2. **触发就绪**：在 LSPosed 里捕获当前 `GestureBackArrowView` 的原生位图状态（`gesture_back_background`、`gesture_back_arrow`、缩放、宽高、位置、透明度），由桌面进程添加一个全屏系统悬浮窗（`TYPE_APPLICATION_OVERLAY`，失败时回退 DecorView 的 `ViewOverlay`）按同一几何绘制，因此在第三方应用上方也能看到三点柄过渡。同时把原生把手视图临时隐藏，避免残留两个把手。
3. **水滴 → 三点柄**：180ms 内让水滴从原生把手中心沿直线向内收缩，同时三点柄在同一个中心淡入；整个过程中水滴和三点柄的中心始终重合，最终都落在固定位置（横向距屏幕左/右边缘约 42dp，纵向固定在原生把手中心线上、不随手指移动）。触发就绪后三点柄不再跟随手指，松手后原地淡出，不再向屏幕中央或上方滑动。此时系统原生返回箭头被临时跳过，避免双动画。
4. **松手**：先调用手机管家 `ISidebarOverlay.D()`（canShowNewDock）让它准备好 sidebar wrapper，紧接着调用 `showSidebar(x,y,w,h,radius)`；手机管家开始展开真实侧边栏。两者都在手机管家主线程队列中按顺序执行，避免 `showNewDockFromLauncher sidebarWrapper null`。
5. **同步收尾**：通过 AIDL `ISidebarAnimCallback` 注册回调；手机管家发出 `Q1(0)`（onAnimStarted）后，三点柄在 220ms 内原地放大淡出，露出原生侧边栏；原生侧边栏保持屏幕中央展开。若回调缺失，180ms 后自动开始淡出，900ms 兜底清理。

## 实现

- Hook `com.miui.home.recents.GestureStubView.onTouchEvent(MotionEvent)` 观察桌面返回手势触摸流。
- 边缘区：左右各 28dp；纵向触发区：屏幕高度 2%–98%。
- 触发不再使用 88dp 停顿判定：手指从边缘按下后，相对按下位置内滑至少 `24dp` 即可启动计时；从手指按下算起满 `400ms`（三点柄收缩 180ms + 收尾 220ms）仍保持按下且未退回 24dp 以内，就进入三点柄状态。继续移动不重置计时。就绪后回拉到距边缘 12dp 以内按取消处理。
- 触发就绪后等待手指抬起，与官方“拉出后松手才弹出、误触可收回”的行为一致。
- 松手时：
  1. 调用桌面原生的 `GesturesBackTouchProcessor.onPointerEvent` 注入一次合成 UP；
  2. 通过 `GestureStubView$3.onSwipeStop` 把 `shouldBack` 改为 `false`，取消原生返回；
  3. 绑定手机管家服务（桌面进程启动时即提前绑定并预热），先调用 `ISidebarOverlay.D()` 准备 wrapper，再调用 `ISidebarOverlay.showSidebar`；
  4. 消费真实 UP，避免返回误触。
- 绑定参数：
  - action: `com.miui.gamebooster.service.DockWindowService`
  - component: `com.miui.securitycenter/com.miui.gamebooster.service.DockWindowManagerService`
  - AIDL: `com.miui.sidebar.ISidebarOverlay`
  - transaction 1: `showSidebar(x, y, width, height, radius)`
  - transaction 2: `registerAnimCallback(ISidebarAnimCallback)`
  - transaction 5: `D()`（canShowNewDock，准备 sidebar wrapper）
- 传给手机管家的几何参数是屏幕纵向正中的手柄矩形：
  - 左：`x=0`；右：`x=screenWidth - 160`（420dpi）
  - `y=(screenHeight - 307)/2`
  - `width=160, height=307, radius=79`
  - 全屏矩形会导致收起动画放大错位；使用手指 Y 会导致侧边栏偏低，均已弃用。
- 三点柄按手机管家参考图比例绘制：约 22dp × 46dp、圆角 11dp，深色渐变胶囊加三枚白点，无外描边。
- 水滴起始帧不是自绘近似：直接读取当前 `GestureBackArrowView` 的 `mBackground` / `mArrow` 位图和几何字段，与系统把手同一帧。

## 已验证环境

- Redmi K60 Pro / `socrates`
- HyperOS `OS3.0.303.0.WMKCNXM`
- 桌面 `RELEASE-6.01.05.2258-03201802`
- 手机管家 `13.2.0-260806.0.1`（OS4 版）
- LSPosed `2.2.3`，libxposed API 101
- 分辨率覆盖 1080×2400，密度 420

真实手势日志关键链路：

```text
gesture DOWN ... side=R
gesture armed inward=...px (visible pull)
DWELL ready; lift finger to open sidebar
native handle captured scale=1.13 expectH=751 ... alpha=255 pos=1
preview enterReady native=true start=... target=...1199.5
RELEASE trigger side=R handle x=920 y=1046 w=160 h=307 r=79
registerAnimCallback tx=true
showSidebar tx=true ...
ISidebarAnimCallback onAnimStarted value=0
```

## 限制

- 支持竖屏和横屏；横屏下同样从屏幕左/右边缘向内滑动触发。
- 三点柄的位置与淡出时序按原厂动画结构重写；手机管家不同版本若改变回调时序，兜底定时器仍可完成过渡。
- 依赖手机管家 13.2.0-260806 的 `ISidebarOverlay` 方法顺序；手机管家大版本更新后需重新核对。
- 最终版默认关闭调试广播。

## 构建

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

需要 Android SDK Platform 37、Build-Tools 37.0.0、JDK 21；使用本地 libxposed API 101 AAR 的 classes.jar。
