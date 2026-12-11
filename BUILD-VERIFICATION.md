# 构建与验证记录

日期：2026-12-11。

## 已完成

- 最终源码通过 `:app:assembleDebug`：`BUILD SUCCESSFUL in 39s`，产出已签名的通用调试 APK。
- 两个测试类已通过 Kotlin 编译，使用 JUnitCore 直接执行：`OK (7 tests)`。
- 测试覆盖：服务器 URL 校验、私网 IPv4 约束、配对网页及 CSP、无效表单后使用同一令牌重新提交。
- Android Manifest、资源合并、依赖重复类检查、Kotlin 编译、DEX 和 APK 打包均已完成。
- APK 和打包源码使用相同的应用源码；交付时逐文件比较 SHA-256，单独核验 APK 签名。

## 构建环境处理

JDK 17、Gradle 8.10.2、Android SDK 35、Android Gradle Plugin 8.7.3、Kotlin 2.0.21。

本机工作区存在 Java 文件写入问题，用户默认临时目录和默认调试证书锁文件也出现访问错误。最终使用可写构建副本、单独临时目录、本地调试证书及进程内 Kotlin 编译。构建副本额外设置 `android.overridePathCheck=true`，这些机器专用设置与调试证书未加入源码包。

Gradle 的 `testDebugUnitTest` 子进程在本机中文路径下报 `ClassNotFoundException: worker.org.gradle.process.internal.worker.GradleWorkerMain`，因此该任务未成功；测试改为直接调用同一编译产物的 `org.junit.runner.JUnitCore`，实际运行七项测试并全部通过。这里没有把 Gradle 测试任务失败记为通过。

构建仍有 Android 状态栏/导航栏及 `allNetworks` 的弃用警告；未配置 NDK 符号裁剪，原生库按原样打包。这些警告没有阻止调试 APK 生成。

## 设备端待验证

本轮没有连接 Android TV 或模拟器。系统 VPN 确认、局域网手机扫码、Android Keystore、真实 TUN 收发、台湾远端节点握手、DNS 和 Emby 实际视频播放均未进行设备端验证。

“隧道已启动”仅表示 libbox 的启动调用成功返回。实现按编号选取首个台湾 Trojan 节点，不包含自动测速、跨节点故障切换或开机自启。

通用 APK 包含四种 ABI 的原生库，体积较大；适合先安装验证。发布包还需按目标设备选择 ABI，并使用发布者自己的发行签名。
