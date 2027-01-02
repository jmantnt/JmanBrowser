# Jman浏览器

**Jman浏览器** 是一款专为 **PICO OS 空间窗口** 打造的浏览器，基于 **Mozilla GeckoView 153（arm64-v8a）** 内核，针对 PICO 空间大屏、手势捏合与手柄指针操作进行了原生优化。

当前版本：**v1.2.4**

## 核心特性

### 桌面级 GeckoView 内核
- 采用 Mozilla GeckoView 渲染引擎，网页兼容性与桌面 Firefox 一致。
- 支持多标签页浏览、桌面 / 移动模式切换、页面缩放、书签管理与 Firefox 书签导入。
- 内置下载管理，支持直接下载文件并调用系统文件管理器打开。

### PICO 空间窗口优化
- 以 2D 空间面板方式运行，默认 1920 × 1080 窗口，支持自由调整窗口大小。
- 统一适配眼动悬停、食指拇指捏合、手柄指针与滚轮输入，失焦时自动复位，避免指针状态粘滞。
- 简洁的深色起始页，哔哩哔哩、腾讯视频、爱奇艺、优酷、芒果TV、抖音、百度、知乎等国内常用网站一键直达。

### 手势视频控制与实时进度浮层
- **捏合左右滑动**：在网页视频画面上捏合后左右拖动即可快进 / 后退。
- **捏合上下滑动**：向上增大音量、向下减小音量，并自动解除网页视频静音。
- **进度条拖拽实时提示**：捏住视频进度条或在画面上拖动快进时，视频画面内会实时显示快进 / 后退秒数、目标时间 / 总时长与进度条，松手后自动淡出；全屏、非全屏以及 iframe 内嵌视频均可显示。
- **防误触右键菜单**：视频捏合拖拽期间及松手后的短时间内，自动屏蔽由长按捏合误触发的右键菜单。
- **全屏切换**：在视频上快速双击捏合，或点击悬停时浮现的全屏按钮，即可进入 / 退出全屏。

### 内置扩展管理与一键更新
- 内置 **uBlock Origin**（广告拦截）、**沉浸式翻译**、播放器菜单滚动修复与视频手势桥接扩展，安装后即可使用。
- 「扩展管理」面板集中展示所有扩展的名称、版本、来源与启用开关。
- 支持一键检查并安装内置扩展的在线更新；更新仅通过 HTTPS 下载，并校验 SHA-256、文件完整性、扩展 ID 与版本号。
- 支持从本地导入 `.xpi` 扩展文件，并可随时恢复内置版本。

### 隐私与安全
- 无需注册或登录任何账号，不含广告与内购。
- 浏览数据、书签与扩展配置仅保存在设备本地。
- 外部应用跳转需二次确认，网页权限请求会明确提示来源站点。

## 环境要求

- JDK 17 或更高版本
- Android SDK（compileSdk 36）
- Gradle 由项目自带的 Gradle Wrapper 自动下载

## 编译与测试

克隆仓库后进入项目根目录：

```bash
# 配置 Android SDK 路径（二选一）
export ANDROID_HOME=/path/to/Android/Sdk
# 或在项目根目录创建 local.properties，写入：sdk.dir=/path/to/Android/Sdk

# 运行单元测试
./gradlew test

# 编译 Debug APK
./gradlew assembleDebug
```

Debug APK 输出路径：`app/build/outputs/apk/debug/app-debug.apk`

### Release 签名（可选）

仓库不包含任何签名密钥。未配置签名时，Release 构建会自动使用本机的 debug 签名，可直接编译：

```bash
./gradlew assembleRelease
```

如需使用自己的正式签名，可在项目根目录创建 `keystore.properties`：

```properties
storeFile=/absolute/path/to/your-release.keystore
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

也可以改用环境变量 `JMBROWSER_KEYSTORE_FILE`、`JMBROWSER_KEYSTORE_PASSWORD`、`JMBROWSER_KEY_ALIAS`、`JMBROWSER_KEY_PASSWORD`（环境变量优先）。

## 安装到 PICO

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

不同签名的安装包无法互相覆盖安装。

## 项目结构

```text
app/src/main/
├── AndroidManifest.xml            # PICO 2D 空间窗口声明与权限
├── java/top/jman/jmbrowser/       # 主界面、多标签、手势状态机、进度浮层、扩展管理与更新
├── assets/home.html               # 浏览器起始页
├── assets/extensions/             # 内置扩展
└── res/                           # 布局、图标与样式
app/src/test/                      # JVM 单元测试
DESIGN.md                          # 架构与设计说明
```

## 第三方组件

- [Mozilla GeckoView](https://mozilla.github.io/geckoview/)：Mozilla Public License 2.0
- [uBlock Origin](https://github.com/gorhill/uBlock)：GNU General Public License v3.0，许可见 `app/src/main/assets/extensions/ublock0/LICENSE.txt`
- 沉浸式翻译：版权归其原作者所有，遵循其自身许可条款

## 许可证

本项目源代码基于 [MIT License](LICENSE) 开源。内置的第三方扩展与组件遵循其各自的许可证。
