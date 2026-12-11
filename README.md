# Re:vivo

[![Release](https://img.shields.io/github/v/release/iambaolong/revivo)](https://github.com/iambaolong/revivo/releases) [![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

## 介绍

Re:vivo 是一款面向 vivo OriginOS 的 LSPosed 模块。划掉最近任务时，系统可能直接强停应用，导致音乐、VPN 中断，或连同已有通知一起清掉。Re:vivo 只处理你勾选的应用，每个应用可单独选择模式：

| 模式 | 划卡时的行为 |
| --- | --- |
| **A（默认）** | 检测到前台服务通知时跳过强停，保留进程和通知；未检测到则交给系统处理。适合播放器、VPN 等。 |
| **B** | 照常强停应用，但尝试保留原通知。通知留在通知栏不代表应用仍在运行。 |

已在 vivo X200 Pro mini（PD2419，OriginOS 7 / Android 17）验证，其他 ROM 不保证兼容。需 Root 和支持 Modern Xposed API 101 的 LSPosed。在 LSPosed 中启用模块，作用域选择「系统」（`system`），重启后打开 App 授予 Root，再勾选应用。QQ、微信由系统处理，模块不介入。

## Hook 原理

模块运行在 `system_server`，从 `enabled.txt` 和 `mode_b.txt` 读取勾选名单与模式。核心逻辑见 [MainHook.java](app/src/main/java/com/keepnotif/hook/MainHook.java)。

- **`ActivityManagerService.forceStopPackage`**：根据调用原因和 vivo RMS 调用栈识别划卡或一键清理。未勾选的应用与非清理路径照常执行。
- **A · `NotificationManagerService.enqueueNotificationInternal`**：只借此取得通知服务实例，不修改通知。划卡时扫描实时通知记录，检查目标包是否有带 `FLAG_FOREGROUND_SERVICE` 的通知。有则跳过强停；读取结果不可靠时，也保守跳过强停。
- **B · `NotificationManagerService.cancelAllNotifications*`**：强停照常执行。在实测 ROM 上，NMS 收到异步的 `PACKAGE_RESTARTED` 广播后，经 `cancelAllNotificationsInt` 清理通知。模块在放行强停前为目标包开启 3 秒窗口，拦截窗口内首个匹配的取消调用。命中时保留原通知及其时间戳；未命中则由系统照常清理，没有重发兜底。

## 构建

需要 **JDK 17** 和 **Android SDK Platform 37**。通过 `ANDROID_HOME` 或根目录的 `local.properties` 指向本地 Android SDK，在仓库根目录执行：

```bash
bash ./gradlew assembleDebug
bash ./gradlew assembleRelease
```

APK 分别输出到 `app/build/outputs/apk/debug/` 和 `app/build/outputs/apk/release/`。Debug 自动签名；Release 使用仓库内自带的 `keystore/revivo.jks` 签名，配置在同目录的 `keystore.properties`，其中 `storeFile` 相对于 `app/` 目录解析：

```properties
storeFile=../keystore/revivo.jks
storePassword=NB64YzrtLPoAVgDZBz5M
keyAlias=revivo
keyPassword=NB64YzrtLPoAVgDZBz5M
```

密钥库为 PKCS12、RSA 4096、有效期 10000 天，随仓库公开，任何人在本机都能构建出同一签名的安装包。覆盖安装需要使用与旧版相同的签名；若设备上装的是更早的官方 Release（由其他密钥签名），需先卸载再安装本仓库构建的包。
