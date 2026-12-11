# Aurora TV

面向 Android TV / Google TV 的原生 Emby 播放器，最低 Android 8.0（API 26）。界面使用深色媒体卡片、大字号和遥控器焦点导航，视频由 Media3 播放。

## 当前功能

- 输入 Emby 服务器地址、用户名和密码登录，浏览媒体项目并调用 PlaybackInfo 获取播放地址。
- 登录页和设置页都可打开“手机扫码配置服务器”。手机与电视连接同一局域网，扫码后在手机浏览器填写服务器 URL 和用户名，在电视上确认保存，再在电视上输入密码登录。
- 每次打开应用时读取指定订阅 `https://sublink.qwwp.cc.cd/share/df5nao8`，解析 Clash YAML/JSON，筛选名称含“台湾”的 Trojan 节点，按编号依次尝试，并启动 sing-box/libbox TUN。
- 第一次使用会出现 Android 系统 VPN 确认页；确认后，后续启动在系统许可仍有效时自动连接。设置页可关闭自动连接、手动刷新/重连或明确断开。这里的“启动”指打开应用，不包含开机自启。
- TUN 通过 `addAllowedApplication` 只接管 Aurora TV；局域网地址走直连，公网流量走节点。当前配置支持订阅中的 Trojan over TLS/TCP。VPN 运行在独立 `:vpn` 进程，页面退出只解绑状态连接，不主动停止前台隧道。
- 保留手动粘贴 WireGuard 配置的连接入口。Android 同时只保留一个活动 VPN；检测到其他 VPN 时，不在打开 Aurora 时自动替换它，手动切换 WireGuard 仍属于显式切换。
- 新电视首页借鉴 embyplayer 的侧栏和电影感背景布局：折叠导航、继续观看、最近添加、按媒体库横向海报列、服务器搜索，全部读取真实服务器数据。
- 详情页展示背景、简介、年份和评分，剧集支持选择季与单集；播放器支持遥控器播放/暂停、左右跳转十秒、控制层自动隐藏、播放失败重试及位置恢复。

## 扫码与凭据

二维码包含电视局域网地址和短期配对令牌，五分钟有效，一次成功提交后失效。配对页关闭时停止监听；重新打开或刷新会生成新令牌。手机页面只提交服务器地址和用户名，密码仍在电视上输入。

服务器 profile 保存在应用私有存储。Emby 登录 token 使用 Android Keystore 的 AES-GCM 加密；Emby 密码不落盘。订阅节点密码仅在运行时生成配置，不写入源码、偏好设置或日志。请勿把完整订阅响应或 VPN 配置作为排错日志公开。

## 构建

使用 JDK 17、Android SDK 35、Gradle 8.10.2。工程已包含 Gradle Wrapper，Android Studio Ladybug 或更新版本可直接打开根目录。

Windows：

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

Linux / macOS：

```sh
sh ./gradlew :app:testDebugUnitTest :app:assembleDebug
```

Wrapper 从华为云镜像下载 Gradle 8.10.2，并固定发行包 SHA-256。依赖仓库仍为 Google Maven、Maven Central 与 Gradle Plugin Portal。核心使用本地 `app/libs/libbox-android-2.1.6.aar`，构建时拆成两个独立 ABI APK：`arm64-v8a` 和 `armeabi-v7a`；每台设备安装对应架构的一个 APK。调试包位于 `app/build/outputs/apk/debug/`，文件名带 ABI 标签。项目刻意省略 x86/x86_64 以压低电视安装包体积；不要再加入第二份 libbox AAR。

调试 APK 用于安装验证，发行签名需由发布者设置。

## 使用

1. 安装 APK 并打开 Aurora TV，在系统 VPN 确认页选择允许。
2. 等待订阅读取。状态“隧道已启动”表示本地内核完成启动，不代表远端节点连通性已确认。
3. 添加服务器页左侧直接显示手机二维码，右侧显示地址、端口、用户名、密码和登录按钮。手机和电视使用同一局域网；手机提交后在电视确认，地址和用户名回填右栏。也可用遥控器直接填写右栏。
4. 输入 Emby 密码并登录；服务允许空密码时可直接留空。选择媒体卡片播放。
5. 设置页可重新显示二维码，或刷新订阅重试台湾节点。WireGuard 备用入口位于设置页下部。

订阅不可达、订阅无台湾节点、VPN 许可取消或原生内核报错时会显示状态。节点按编号依次尝试，失败诊断区分内核初始化、配置检查、命令服务和 TUN 启动；当前回退仅验证本地核心启动，不包含远端 HTTPS 通路探测、测速或运行中断线自动切换。退出/重建 Activity 不主动关闭前台 VPN；Android 撤销许可、明确断开、强行停止应用或系统终止服务仍会断开。

## 验证与边界

纯 JVM 测试覆盖服务器 URL 校验、私网 IPv4 选择约束、配对页面/CSP、空密码登录、Emby Token 头、服务器子路径和 PlaybackInfo 相对 URL、继续观看/详情/季/集元数据、播放器跳转边界，以及 VPN 请求代际与物理出口过滤。Android Keystore、VPN 系统确认、真实设备 TUN、远端 Trojan 握手、扫码交互、遥控器焦点和电视端视频解码仍需设备验证。

本版首页预览每库最多 12 项，单库页最多 60 项，未加入分页或自动背景轮播；继续观看位置来自服务器，播放器尚未向 Emby 上报播放进度。

本机 Windows 构建环境的用户目录和临时目录存在 Java 写入限制；验证时使用单独的可写构建副本、可写临时目录和本地调试证书。源码不携带这些机器专用路径或证书。最终编译与测试结果见 `BUILD-VERIFICATION.md`。

## 参考

- Android TV 设计指南：https://developer.android.google.cn/design/ui/tv?hl=zh-cn
- embyplayer（本版参考固定提交 `29e0e65aa17edcc7903712651bd1a473baafeb86`，重新实现为 Kotlin 原生界面）：
  - [TV-SPEC.md](https://github.com/zwzilee/embyplayer/blob/29e0e65aa17edcc7903712651bd1a473baafeb86/TV-SPEC.md)
  - [HomePage.java](https://github.com/zwzilee/embyplayer/blob/29e0e65aa17edcc7903712651bd1a473baafeb86/src/com/yamada/embypocket/HomePage.java)
  - [DetailActivity.java](https://github.com/zwzilee/embyplayer/blob/29e0e65aa17edcc7903712651bd1a473baafeb86/src/com/yamada/embypocket/DetailActivity.java)
- sing-box Android：https://sing-box.sagernet.org/clients/android/
- sing-box Android 平台适配参考：https://github.com/SagerNet/sing-box-for-android
- libbox Android 依赖：https://central.sonatype.com/artifact/net.clever-vpn/libbox-android/2.1.6
