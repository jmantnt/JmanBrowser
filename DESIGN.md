# Jman浏览器 架构与设计说明 (v1.2.3)

本文档面向后续接手阅读、维护或二次开发的工程师与 AI 助手，系统说明项目结构、GeckoView + 内置 WebExtension 桥接、PICO OS 6 2D 空间面板手部交互限制与实现细节，以及修改代码时必须遵守的红线。

---

## 1. 关键约束与红线（给后续 AI 的注意事项）
1. **严禁修改 `applicationId`**：必须保持 `top.jman.jmbrowser`，否则覆盖安装会导致用户的 GeckoView Profile、uBlock Origin 规则、沉浸式翻译配置、网站登录态与书签全部丢失。
2. **严禁提交签名密钥**：签名密钥文件、`keystore.properties`、`signing/`、`local.properties` 绝不能加入导出包或公开仓库。
3. **不要破坏正常网页交互**：视频手势拦截器只能在坐标落入活跃 `<video>` 区域（且避开底部 `62px` 控制栏及 YouTube/Bilibili 弹出设置菜单）并超过 `20dp` 拖动死区后才接管事件；视频外区域及视频内短按点击必须 100% 透传给 GeckoView。
4. **保持内置扩展资产不压缩**：`app/build.gradle.kts` 中的 `noCompress += listOf("ja", "wasm", "xpi")` 不可删除，否则 uBlock Origin / 沉浸式翻译可能加载失败。

---

## 2. 目录与模块一览

```text
app/src/main/
├── AndroidManifest.xml                  # 2D 空间面板声明 (pvr.app.type=2d, 1920x1080) 及权限
├── java/top/jman/jmbrowser/
│   ├── MainActivity.kt                  # 主界面、多标签、GeckoRuntime、内置扩展管理、权限持久化、视频手势联动
│   ├── PicoGeckoView.kt                 # PICO OS 6 2D 指针/捏合/悬停兼容层 + 视频手势拦截入口
│   ├── VideoGestureStateMachine.kt      # 纯 Kotlin 视频手势状态机（轴向锁定、快进/后退、音量、双击全屏）
│   ├── FistReleaseDetector.kt           # 纯 Kotlin 5 指握拳->松开状态机（面向 26 关节骨骼数据）
│   ├── PicoHandTrackingBridge.kt        # PICO OS 6 2D 面板手部追踪能力运行时探测器
│   ├── VideoGestureHudView.kt           # 半透明毛玻璃悬浮 HUD（进度/音量/全屏反馈）
│   ├── BrowserDownloads.kt              # 直连下载管理与 FileProvider 打开
│   ├── ExtensionUpdateManager.kt        # v1.2.0：扩展管理、在线更新、本地导入、恢复内置
│   ├── ExtensionManagerDialog.kt        # v1.2.0：扩展管理面板
│   └── Extension*Comparator/StateStore、AmoMetadataParser、XpiInspector、SimpleJson # 可单元测试的纯逻辑
├── assets/
│   ├── home.html                        # 浏览器主页
│   └── extensions/
│       ├── ublock0/                     # 内置 uBlock Origin
│       ├── immersive-translate/         # 内置 沉浸式翻译
│       ├── youtube-scroll/              # 修复 YouTube 字幕/设置弹出菜单在 PICO 下的滚动
│       └── video-gestures/              # v1.1.0 新增：HTML5 <video> 状态上报与控制桥接
└── res/
    ├── layout/activity_main.xml         # 顶部栏 + webContainer + VideoGestureHudView + 悬浮全屏按钮
    └── values/{strings,colors,styles}.xml
```

---

## 3. PICO OS 6 2D 空间面板手部交互分析（官方手册 + 真机实测）

在 **PICO Space Pro (PICO OS 6.3.3 / Android 16)** 上，2D 空间窗口应用通过在 `AndroidManifest.xml` 中声明：
- `pvr.app.type = "2d"`
- `pico.spatial.windowcontainer.defaultsize = "1920x1080"`
- `pico.spatial.windowcontainer.resizetype = "1"`

运行在 PICO 的 **Home Space** 多窗口空间环境中。结合 PICO 官方 Spatial SDK 6.x 文档（`com.pico.spatial.tracking.hand`）与真机实测结果：

1. **眼动 + 捏合输入流**：
   - 视线悬停会以 `ACTION_HOVER_MOVE` 下发给 `PicoGeckoView`；
   - 食指与拇指捏合后，系统直接下发标准 `SOURCE_TOUCHSCREEN (0x1002)` + `TOOL_TYPE_FINGER` 的 `DOWN / MOVE / UP` 事件（控制器或部分指针模式可能下发 `ACTION_BUTTON_PRESS / RELEASE` 或非标准 toolType，由 `PicoGeckoView` 统一归一化）。
2. **26 关节骨骼与「握拳松开」限制**：
   - PICO 官方 Spatial SDK 中 `HandTrackingProvider` 与 `HandTrackingData` 均带有 **`@RequiredFullSpace`** 注解（官方说明：*"Indicates that the annotated class or function must be used within the 'FullSpace' state. Using it outside the 'FullSpace' state may result in errors or invalid data."*）。
   - 因此，在 **2D Home Space 多窗口模式** 下，操作系统出于隐私与系统手势仲裁，不向 2D 面板开放 26 关节手部骨骼（五指弯曲度）。
   - **本项目的诚实与前瞻架构**：
     - `PicoHandTrackingBridge` 在启动时实测探测运行环境并记录到 `JMBrowserHand` 日志，同时在「菜单 → 视频手势控制」中如实向用户展示能力状态；
     - `FistReleaseDetector` 已完整实现 5 指弯曲度（`computeCurlFromJoints`）→ `CLOSING (≥80ms)` → `FIST_CLOSED` → `FIST_RELEASE_TOGGLE (120ms~1400ms)` → `COOLDOWN (900ms)` 状态机并通过单元测试；一旦未来切换到 FullSpace 或 PICO OS 开放 2D 骨骼数据，直接喂入 `HandCurlSample` 即可自动生效；
     - 在当前 2D Home Space 模式下，同步提供零学习成本的 **双击视频捏合** 与 **悬停右下角毛玻璃「⛶ 全屏」按钮** 来完成全屏与退出全屏。

---

## 4. 网页视频手势状态机与 WebExtension 桥接

### 4.1 双向通信协议 (`video-gestures@jmbrowser.example`)
- `content.js` 通过 `browser.runtime.connectNative("jmanVideoGestures")` 与 `MainActivity` 中当前 `GeckoSession` 的 `WebExtension.MessageDelegate` 建立长连接端口。
- **JS → Kotlin (`videoState`)**：每 400ms 及在 `resize / scroll / play / pause / fullscreenchange` 时，选取视口内主 `<video>`（排除悬停预览，优先主播放器容器和可见面积，详见第 7 节），排除底部 `62px` 控制栏及打开的 YouTube/Bilibili 设置弹窗，上报归一化坐标 `[left, top, right, bottom]`、`currentTimeSec`、`durationSec`、`isFullscreen`、`muted`。
- **Kotlin → JS (`cmd`)**：
  - `{ cmd: "seekTo", targetSec }`：松手提交目标时间点；
  - `{ cmd: "unmute" }`：上滑增大音量时自动解除网页视频静音；
  - `{ cmd: "toggleFullscreen" }`：优先触发 YouTube (`.ytp-fullscreen-button`) / Bilibili (`.bpx-player-ctrl-full`) / Emby (`.btnFullscreen`) 原生全屏按钮以保留站点控制条与弹幕，失败时回退至标准 `requestFullscreen()` / `document.exitFullscreen()`，并联动 GeckoView `ContentDelegate.onFullScreen` 与 `WindowInsetsControllerCompat` 隐藏系统栏。

### 4.2 轴向锁定与数值手感 (`VideoGestureStateMachine`)
- **死区**：`20dp`；死区内松手视为普通点击（`PassThroughTap`），原样透传给网页；
- **轴向锁定**：`|dx| > |dy| * 1.25f` 锁定为 `SEEKING`；`|dy| > |dx| * 1.25f` 锁定为 `VOLUME`；锁定的瞬间向 GeckoView 补发 `ACTION_CANCEL` 防止页面滚动或误选文字；
- **快进 / 后退**：向右 (`dx > 0`) 快进、向左 (`dx < 0`) 后退；前 `120dp` 为精细档（`1s / 9dp`），超过 `120dp` 平滑加速（`1s / 4.5dp`），并严格钳位至 `[0, duration]`；
- **音量调节**：向上 (`dy < 0`) 增大、向下 (`dy > 0`) 减小；`260dp` 对应完整 `0%~100%` 音量行程，无系统弹窗遮挡地平滑调节 `AudioManager.STREAM_MUSIC`。

---

## 5. 单元测试覆盖
运行 `./gradlew :app:testDebugUnitTest` 验证：
- `VideoGestureStateMachineTest`：视频外透传、短按透传、双击全屏、右滑快进钳位、左滑后退归零钳位、上滑增音/下滑减音、开关禁用、时间格式化。
- `FistReleaseDetectorTest`：看视频握拳松开单次触发、冷却防抖、未看视频不触发、握拳超时不误触、冷却结束后二次触发、3D 关节弯曲度计算。

---

## 6. v1.1.1：视频手势桥接失效根因与修复

### 6.1 现象与根因
PICO 实机 logcat 显示 `JMBrowserInput` 收到了每一次捏合滑动的 `DOWN / MOVE / UP`（`src=0x1002 tool=FINGER`），但视频手势毫无反应。原因在扩展权限：

- GeckoView 官方文档（*Interacting with Web content*）规定：content script 只有在 manifest 同时声明 `geckoViewAddons` 与 **`nativeMessagingFromContent`** 时才能使用 `runtime.connectNative` / `runtime.sendNativeMessage`。
- v1.1.0 的 `video-gestures/manifest.json` 缺少 `nativeMessagingFromContent`，content script 发起连接时 Gecko 报 `Unexpected messaging sender ... "envType":"content_child"`，`content.js` 的 `catch (_) {}` 吞掉错误并每 1.5 秒重连一次。
- 结果：`MainActivity.attachVideoGesturesToTab` 的 `onConnect` 从未触发，`tab.videoPort` 为 `null`，`hasActiveVideo` 恒为 `false`，`VideoGestureStateMachine.onDown` 永远返回 `OUTSIDE_VIDEO`。

### 6.2 修复内容
1. `manifest.json`：`permissions = ["nativeMessaging", "nativeMessagingFromContent", "geckoViewAddons"]`，扩展版本 `1.1.1`。
2. `MainActivity.installVideoGestures()`：`ensureBuiltIn` 返回的扩展若 `metaData.version != "1.1.1"`，调用 `installBuiltIn(VG_URI)` 强制用 APK 内的新 manifest 覆盖已安装副本（覆盖升级场景）。
3. `content.js`：
   - 连接异常改为 `console.error("[JmanVideoGestures] connectNative failed", err)`；
   - 增加 `loadedmetadata`、`DOMContentLoaded`、`yt-navigate-finish`、`popstate`、节流 500ms 的 `timeupdate` 触发上报；
   - `hasBlockingPopupMenu()` 移除 `.ytp-popup-container`，仅检查 `.ytp-settings-menu`、`.ytp-panel-menu`、`.bpx-player-ctrl-setting`、`.bpx-player-ctrl-subtitle-menu`，并沿祖先链检查 `display/visibility/opacity` 与 `aria-hidden`。
4. 诊断日志标签 `JMBrowserVideo`：扩展版本、`onConnect` / `onDisconnect`、`hasActiveVideo` 翻转及归一化 bounds、每次 DOWN 的 `x/y`、视图尺寸、归一化坐标与判定结果。

### 6.3 坐标系说明
`PicoGeckoView` 传入状态机的是 `ev.x / ev.y`（相对该 View 的像素）与 `width / height`（同一 View 的像素尺寸），状态机计算 `nx = x / width`、`ny = y / height`；`content.js` 上报 `r.left / window.innerWidth`、`r.top / window.innerHeight`。两者都是相对网页视口的比例，与设备像素比无关，因此可以比较。DOWN 日志会同时打印视图尺寸与归一化坐标，便于实机核对。

### 6.4 后续修改红线
- 任何在 content script 中使用 native messaging 的内置扩展，manifest 必须保留 `nativeMessagingFromContent`。
- 修改内置扩展内容时必须同时提升扩展 `version`，否则 `ensureBuiltIn` 可能继续使用旧副本；或在 `installVideoGestures` 中同步更新 `VG_VERSION`。
- 不要把 `.ytp-popup-container` 加回弹出菜单检测。

---

## 7. v1.1.2：主视频锁定与双击全屏

### 7.1 主视频选择
- v1.1.1 的 `pickPrimaryVideo()` 给任何正在播放的视频加 `1e9` 分，因此暂停或缓冲中的主视频会被 YouTube 侧边栏里正在播放的静音悬停预览抢走焦点。
- 现在先排除 `.ytp-inline-preview-ui`、`ytd-video-preview`、`#video-preview`、`#inline-preview-player`、YouTube 缩略图及 Bilibili 视频卡片中的预览视频。观看页上如果只剩预览视频，不把预览作为手势目标。
- 其余视频按可见面积占视口的比例计分（最高 1000），位于 `#movie_player`、`ytd-player`、`ytm-player`、`.bpx-player-video-wrap` 等主播放器中的视频获得大幅加分；时长超过 30 秒、未静音、正在播放和上一次选中的视频只获得较小加分。比其他视频明显更小的静音视频会被降分。网页本身处于全屏时，选择全屏元素内的视频。

### 7.2 双击捏合全屏
- `doublePinchMaxIntervalMs = 580L`：两次松手间隔上限，原为 340ms。
- `doublePinchMaxDistanceDp = 72f`：两次位置距离上限，原为 28dp，用于容纳 PICO 眼动造成的位置偏差。
- 第一次短按会透传给网页，保留 GeckoView 所需的短暂用户激活；第二次短按被消费，`MainActivity` 通过原生端口发送 `toggleFullscreen`，并带上 `fullscreen: true/false`。
- `content.js` 进入全屏时：YouTube 直接对当前主播放器容器（`#movie_player` / `.html5-video-player`）调用 `requestFullscreen()`，保留 YouTube 控制条。实测通过原生消息触发时，模拟点击 YouTube `.ytp-fullscreen-button` 不会进入全屏。其他网站优先点击播放器自己的全屏按钮（如 Bilibili `.bpx-player-ctrl-full`），最多等待 1.2 秒，仍未进入则对播放器容器或 `<video>` 调用 `requestFullscreen()`。
- 退出全屏使用 `GeckoSession.exitFullScreen()` 和明确的 `fullscreen: false`，内容脚本只执行退出。全屏结果通过 `fullscreenResult` 写入 `JMBrowserVideo` 日志。
- 内置 `video-gestures` 扩展与 `MainActivity.VG_VERSION` 当前均为 `1.1.2`。

### 7.3 版本显示
首页 `home.html` 和 `MainActivity.showAbout()` 中显示的版本号需要随 App 版本一起更新。

## 8. v1.2.0：扩展管理与更新

- 启动顺序：`MainActivity` 对每个内置扩展先调用 `ExtensionUpdateManager.prepareStartup()`，等 `controller.list()` 与 `ExtensionUpdateStateStore` 判断完成后，才决定是否调用 `ensureBuiltIn`。
  - 当前可见扩展是普通扩展、有本应用的更新/导入记录、且版本高于 APK 内置版本：跳过 `ensureBuiltIn`，直接使用该普通扩展（`KEEP_UPDATED`）。
  - 普通扩展不比内置版本新，或没有记录：先卸载普通扩展，再 `ensureBuiltIn`（`RESTORE_BUILT_IN`）。
  - 其他情况照常 `ensureBuiltIn`（`USE_BUILT_IN`）。
- 普通扩展安装在 profile 位置，优先级高于内置位置，因此同 ID 的普通扩展会覆盖内置版本；卸载普通扩展后内置版本会重新可见。
- GeckoView 安装扩展时会请求安装确认；`ExtensionUpdateManager` 设置了 `PromptDelegate`，只允许由扩展管理发起的安装。
- 在线更新、本地导入、恢复内置版本、启用/停用后，通过 `onExtensionChanged` 回调让 `MainActivity.rebindExtension()` 重新绑定 uBO、沉浸式翻译、YouTube 滚动与视频手势使用的扩展实例。
- 用户在扩展管理中停用 uBO 或沉浸式翻译时会记录选择，启动时不会被自动重新启用。
- 纯逻辑类（版本比较、AMO 解析、HTTPS 重定向策略、XPI 校验、状态存储与启动决策）不依赖 Android API，可直接在 JVM 单元测试中运行。

