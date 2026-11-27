# Re:vivo

本README.md由ai编辑

针对 vivo 系统「划卡即强停」行为的 LSPosed 模块。

只做一件事：**在划掉已勾选应用的任务卡时，不滥用 `force-stop`，把正在运行的前台服务/通知都保住。**
未勾选的应用完全不介入，走原厂逻辑。

## 背景

国产 ROM 的最近任务清理通常是 `forceStopPackage()`，它会把进程连同通知一起清掉。原生 Android 的「划卡」并不强停应用，通知也会留着。本模块把「有通知 / 有前台服务」的应用从这条强制停止路径里摘出来，交给更温和的处理。

## 生效范围

- 只对在 App 里勾选的应用生效。
- 只在 vivo **电池管理 → 该应用未开启「允许后台运行」** 时才有意义；已允许后台运行的应用本来就不走 `forceStopPackage`，模块不会介入。
- QQ、微信由系统底层白名单接管，

## 处理策略（仅对勾选的应用）

划卡触发 `forceStopPackage` 时依次判断：

| 场景 | 处理 |
| --- | --- |
| 有前台服务（通知带 `FLAG_FOREGROUND_SERVICE`） | **KEEP**：跳过强停，进程和通知都保住（音乐、VPN、通话类） |
| 有活跃通知 | **KILL_BG**：只调 `killBackgroundProcesses`，进程回收但通知保留 |
| 没有通知 | **PASS**：放行原厂 `force-stop`，零额外开销 |
| 通知状态读不到 | 保守走 **KILL_BG**（宁可多重启一次，也不丢通知） |

安装/卸载/清数据/备份等系统合法强停会被识别并直接放行。

## 运行要求

- vivo PD2419（OriginOS / Android 17）实测通过，理论上适用于任何走 `forceStopPackage` 的 ROM
- LSPosed 2.x（支持 libxposed modern API，本模块 `targetApiVersion=101`）
- Root（KernelSU / Magisk / APatch 均可，用于写配置文件与读取日志）
- `minSdk 26`，`compileSdk / targetSdk 37`

## 安装

1. 安装 APK。
2. 在 LSPosed 中启用 **Re:vivo**，作用域只勾 **系统**（`system`，不是 `android`）。
3. 重启设备，让 hook 注入 `system_server`。
4. 打开 App，在 KernelSU / Magisk 中允许其使用 root。
5. 勾选需要保护的应用（勾选后 600ms 自动保存，底部会提示「已保存」）。

## 配置文件

| 路径 | 说明 |
| --- | --- |
| `/data/misc/keepnotif/enabled.txt` | 勾选的应用，一行一个包名；文件不存在 = 不干预任何应用 |
| `/data/misc/keepnotif/events.log` | 决策日志（KEEP / KILL_BG / PASS / SKIP 等） |
| `/data/misc/keepnotif/diag` | 调试开关：文件存在时**只记录不拦截**，用于抓调用栈；调试完务必删除 |

配置文件由 App 通过 `su` 写入（`system:system 644`）。system_server 侧按 `lastModified` + 文件大小懒加载，改完立即生效，不需要重启。

## 日志排查

```sh
su -c 'tail -n 50 /data/misc/keepnotif/events.log'
su -c 'cat /data/misc/keepnotif/enabled.txt'
```

常见记录：

- `KEEP fgs pkg=... fgs=1` —— 有前台服务，已跳过强停
- `KILL_BG pkg=... notif=2 src=live` —— 有通知，只杀后台进程
- `PASS pkg=... notif=0` —— 无通知，走原厂
- `SKIP locked pkg=...` —— QQ / 微信，模块不介入

## 构建

需要 JDK 17。

```bash
./gradlew assembleDebug
```

- AGP 9.5.3 / Gradle 9.9.2（wrapper 已指向腾讯云镜像）
- 产物：`app/build/outputs/apk/debug/app-debug.apk`

安装到设备（root）：

```bash
adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/keepnotif.apk
adb shell "su -c 'pm install -r -t /data/local/tmp/keepnotif.apk'"
```

## 目录结构

```
app/src/main/java/com/keepnotif/
├── hook/MainHook.java      # system_server 侧：拦截 forceStopPackage、统计通知
└── ui/                     # 配置界面（Material 3）
    ├── MainActivity.java   # 列表、搜索、勾选、保存
    ├── AppAdapter.java     # 应用列表适配器
    ├── AppEntry.java
    └── ConfigStore.java    # 通过 su 读写 enabled.txt
app/src/main/resources/META-INF/xposed/   # 模块入口、作用域声明
```

## 卸载 / 回滚

1. 在 LSPosed 中停用模块并重启，系统即恢复原厂行为。
2. 如需彻底清理：`su -c 'rm -rf /data/misc/keepnotif'`。
