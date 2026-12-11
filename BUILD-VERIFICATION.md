# Aurora TV 1.0.2 构建与验证记录

日期：2026-12-11。

## 构建与安装包

最终源码通过 `:app:assembleDebug :app:compileDebugUnitTestKotlin`：`BUILD SUCCESSFUL in 52s`；重新同步检查后再次执行为 `BUILD SUCCESSFUL in 15s`（37 项均 up-to-date）。30 个应用源码、资源和测试文件逐一比较 SHA-256，与构建副本一致。APK 内版本为 versionCode=3、versionName=1.0.2、minSdk=26。

- arm64-v8a 调试 APK：27,006,304 字节，SHA-256 `5d17b5b8ae5d1ac361ef2866602136881053e374bf184db0c39af47da5ad1376`。
- ARM 32 位调试 APK：27,521,044 字节，SHA-256 `8a2ad96124d5f0286edea3896a54b988d27be055fe82d0be71e9856d038ccc81`。
- 两个 APK 均通过 apksigner 验证；签名证书 SHA-256 为 `1d8bca2be4b7ac54ba542e605a8b09d145ccb664060aeb1b681584c10fb03717`，与上版相同。

每台电视安装匹配架构的一个 APK。ABI 拆分与压缩原生库减少下载体积；运行时仍需解压对应架构原生库，因此下载大小不等于设备安装占用。

## 测试

五个测试类通过 Kotlin 编译，直接使用 JUnitCore 执行同一编译产物，实际结果为 `OK (16 tests)`。

- PhonePairingServerTest：4 项，私网 IPv4、配对网页/CSP、错误表单后令牌仍可使用。
- ServerProfilesTest：3 项，服务器 URL 验证与规范化。
- EmbyApiTest：2 项，空密码、Token 头、子路径、PlaybackInfo 相对播放地址，以及继续观看/详情/季/集接口元数据。
- PlaybackSeekTest：4 项，跳转到零、时长上限、未知时长和 Long 溢出边界。
- VpnLifecyclePolicyTest：3 项，停止使旧启动失效、非 VPN 物理网络筛选、请求 ID 匹配。

此前 Gradle 的 `testDebugUnitTest` 子进程在本机环境报 `ClassNotFoundException: worker.org.gradle.process.internal.worker.GradleWorkerMain`。本轮没有将该失败任务记为通过；通过结果来自直接执行实际编译产物的 JUnitCore。上述 JVM 测试不等价于 Android 服务生命周期或真实 TUN 联网测试。

## VPN 断开与连接流程修订

代码审查确认旧 `TrojanProxyController.close()` 会停止 VPN 服务，而 `MainActivity.onDestroy()` 调用它；页面销毁或重建由此可以关闭前台隧道。现在 close 只解绑状态客户端和释放执行器，明确的 disconnect 才发送停止请求；连接等待时发生 close 也不会继续失败回退并主动停止服务。

服务仍在独立 `:vpn` 进程延迟初始化。状态使用同 UID Binder，启动/停止请求带 ID，代际检查使旧请求不再覆盖新状态。网络监控只向内核报告非 VPN 的物理出口，避免把自身隧道当成上游；配置改为读取 TunOptions 的地址、路由与 DNS，并在局域网直连规则之前劫持 53 端口 DNS。Android TUN 原始 ParcelFileDescriptor 保留到核心关闭后释放，与内核复制描述符的行为配套。

已有 Aurora 隧道在重新进入页面时复用；检测到其他 VPN 则不自动接管。台湾节点按编号依次尝试，阶段诊断区分初始化、配置、命令服务与 TUN 核心启动。这里的成功仅表示本地核心启动，不代表远端 Trojan 已握手或公网通路可用；回退尚不包含 HTTPS 探测、测速和运行中自动切换。

## 电视界面重构

参照 [embyplayer](https://github.com/zwzilee/embyplayer/tree/29e0e65aa17edcc7903712651bd1a473baafeb86) 的 TV-SPEC、首页与详情组织方式，新写 Kotlin 原生界面：折叠侧栏、真实继续观看/最近添加/多库海报行、背景渐变遮罩、搜索、详情与选季选集。图片加载具备有界任务队列、缓存、下载限制和失效回调检查。播放器增加遥控器播放暂停、十秒跳转、控制层隐藏、错误重试和本地位置恢复。

当前每库首页预览 12 项、单库最多 60 项，未实现分页/自动轮播。继续观看数据来自服务器，尚未向 Emby 上报播放进度。构建通过并不证明设备上所有焦点路径和视觉排版已验证。

## Emby 服务验证记录

上一轮使用用户提供的 HTTPS 443 服务和账户、空密码进行请求验证：认证成功，读取 11 个媒体库，获得一个有效 PlaybackInfo 媒体源；Range 请求返回 HTTP 206、`video/x-matroska`，实际读取 1024 字节。本轮新增接口由本地合成 HTTP 服务测试验证，没有重复请求真实账户。账户、Token 或带凭据播放 URL 未写入源码和测试。

该结果证明当时服务端认证、目录和首段视频读取可用，不代表电视端解码和完整播放验证。

## 构建环境与设备验证

JDK 17、Gradle 8.10.2、Android SDK 35、AGP 8.7.3、Kotlin 2.0.21。本机 Java 文件写入、临时目录和调试证书锁文件曾出现访问错误，验证使用可写副本、独立临时目录和已有调试证书；机器路径与证书未加入源码包。最终构建保留状态栏、导航栏、onBackPressed 和 allNetworks 等弃用警告；SDK platform-tools 未安装的提示没有阻断 assembleDebug。

本轮没有连接 Android TV、模拟器或获取设备 logcat，因此 VPN 进入应用断开问题的设备回归仍未完成。首次系统确认、真实 TUN/DNS/节点握手、手机局域网扫码、Keystore、遥控器焦点和电视视频解码均待真实设备验证。自动连接指打开应用，不包含设备开机自启。
