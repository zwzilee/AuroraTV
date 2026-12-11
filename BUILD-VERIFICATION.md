# Aurora TV 1.0.1 构建与验证记录

日期：2026-12-11。

## 构建与安装包

最终源码通过 `:app:assembleDebug :app:compileDebugUnitTestKotlin`：`BUILD SUCCESSFUL in 1m 21s`。22 个应用源码和测试文件逐一比较 SHA-256，与构建副本一致。

- arm64-v8a 调试 APK：27,054,318 字节，SHA-256 `7b6635157eddbd3f79f9f478cacd4a8a10001aad0aff8691d5c43acecd241685`。
- ARM 32 位调试 APK：27,569,058 字节，SHA-256 `911a7fc53b41dada1eac117b5d1ed7eab4b6df74b1ad0196c044c48a91da68b3`。
- 相比 1.0.0 的 228,716,914 字节通用 APK，下载体积降低约 88%。每台电视安装匹配架构的一个 APK。
- 两个 APK 均通过 apksigner 验证；签名证书 SHA-256 为 `1d8bca2be4b7ac54ba542e605a8b09d145ccb664060aeb1b681584c10fb03717`。

ABI 拆分与压缩原生库减少下载体积；运行时仍需解压对应架构原生库，因此下载大小不等于设备安装占用。

## 测试

三个测试类通过 Kotlin 编译，直接使用 JUnitCore 执行同一编译产物，结果为 `OK (8 tests)`。

覆盖服务器 URL、私网 IPv4、配对网页及 CSP、错误表单后复用令牌、空密码登录、X-Emby-Token、服务器 `/69` 子路径与 PlaybackInfo 相对播放地址。

Gradle 的 `testDebugUnitTest` 子进程在本机环境报 `ClassNotFoundException: worker.org.gradle.process.internal.worker.GradleWorkerMain`，该 Gradle 任务未成功。上述通过结果来自实际执行 JUnitCore，并非将失败的 Gradle 测试任务记为成功。

## Emby 服务实测

使用用户提供的 HTTPS 443 服务和账户、空密码进行请求验证：认证成功，读取 11 个媒体库，获得一个有效 PlaybackInfo 媒体源；Range 请求返回 HTTP 206、`video/x-matroska`，实际读取 1024 字节。未把账户、Token 或带凭据播放 URL 写入源码和测试。

该结果证明服务端认证、目录和首段视频读取可用，尚不代表电视端解码和完整播放验证。

## 启动稳定性改动

主界面进程不再初始化 libbox。Trojan VPN 内核改为在 `:vpn` 进程延迟初始化，界面通过同 UID Binder 状态服务获取结果；同时处理后台执行器关闭后的任务提交。原生 VPN 进程异常与主界面隔离。

本轮没有 Android TV、模拟器或 logcat，因此尚未复现用户报告的设备闪退，也未确认其唯一根因。上述修改消除了已发现的启动耦合和异常路径，需要设备回归确认实际效果。

## 构建环境与设备验证

JDK 17、Gradle 8.10.2、Android SDK 35、AGP 8.7.3、Kotlin 2.0.21。本机 Java 文件写入、临时目录和调试证书锁文件出现访问错误，验证使用可写副本、独立临时目录和已有调试证书；机器路径与证书未加入源码包。

仍有状态栏、导航栏及 allNetworks 弃用警告；不影响 APK 构建。

设备端待验证：首次 VPN 系统确认、真实 TUN/DNS/台湾节点握手、手机局域网扫码、Keystore 和电视端视频解码。节点按编号选取首个台湾 Trojan，未实现测速或故障切换；自动连接发生在打开应用时。
