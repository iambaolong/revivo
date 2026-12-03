# Re:vivo

[![Release](https://img.shields.io/github/v/release/iambaolong/revivo)](https://github.com/iambaolong/revivo/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

一款 LSPosed 模块：**在 vivo（OriginOS）上划掉任务卡时，不再对勾选的应用滥用 `force-stop`，把通知保住。**

对用常驻前台服务通知恶意保活的国产应用，可以在列表里把它标记为「激进」：忽略前台服务通知，划卡时只杀后台进程，通知仍然保留。

未勾选的应用完全不干涉，走系统原有逻辑。QQ、微信由系统底层白名单接管，模块侧锁定、不可勾选。

- 适用：vivo PD2419 / Android 17（OriginOS 7）实测通过，其他走 `forceStopPackage` 的 ROM 理论上通用
- 依赖：LSPosed 2.x（libxposed modern API）+ Root（KernelSU / Magisk / Apatch）
- 只读勾选名单，不联网、不上报、不改系统文件

---

## 目录

- [它解决什么问题](#它解决什么问题)
- [生效范围](#生效范围)
- [处理策略](#处理策略)
- [实现方法](#实现方法)
- [代码结构](#代码结构)
- [构建](#构建)
- [安装与使用](#安装与使用)
- [调试方法](#调试方法)
- [已知边界与限制](#已知边界与限制)
- [给 AI / 贡献者的阅读指南](#给-ai--贡献者的阅读指南)
- [许可证](#许可证)

---

## 它解决什么问题

原生 Android 划掉任务卡，只是把任务从「最近任务」里移除，进程继续按系统内存策略活着，通知也不会消失。

国产 ROM 的「清理」通常是直接调用 `ActivityManagerService.forceStopPackage(pkg, userId, reason)`：

- 进程被强停；
- 该应用的所有通知被连带取消；
- 应用被标记为 stopped，直到用户再次手动打开（广播、闹钟、JobScheduler 全部失效）。

结果就是：划一张卡，音乐断了、VPN 断了、刚收到的消息通知也没了。本模块把「划卡」和「强停」拆开，对勾选的应用改用更温和的处理。

## 生效范围

- **只对在 App 里勾选的应用生效**，未勾选 = 完全不介入。
- 勾选应用可以再标记「激进」：命中划卡清理时不认前台服务通知，改走 `KILL_BG`（杀后台进程、保留通知），用来对付用常驻前台服务通知恶意保活的应用。
- 只在 vivo **电池管理里该应用未开启「允许后台运行」**时才有意义：已允许后台运行的应用本来就不经过 `forceStopPackage`，模块也看不到调用。
- QQ（`com.tencent.mobileqq`）、微信（`com.tencent.mm`）由系统底层白名单接管，模块侧三重锁定：hook 直接放行、界面不可勾选、列表沉底。
- 只拦截**划卡/一键清理**路径（判定见下文 `isCleanPath`）。安装、卸载、清数据、备份等合法强停一律放行。

## 处理策略

对勾选的应用，命中划卡清理路径时依次判断：

| 条件 | 处理 | 结果 |
| --- | --- | --- |
| 有前台服务通知（`FLAG_FOREGROUND_SERVICE`），未标记激进 | **KEEP**：直接跳过强停 | 进程与通知都保留（音乐 / VPN / 通话 / 下载） |
| 有前台服务通知，但标记了激进 | **KILL_BG**：改调 `killBackgroundProcesses` | 后台进程回收，通知保留；带前台服务优先级的进程可能存活 |
| 有活跃通知 | **KILL_BG**：改调 `killBackgroundProcesses` | 进程回收，通知保留，点击通知可重新拉起 |
| 无通知 | **PASS**：放行原厂 `force-stop` | 与原厂行为完全一致，零额外开销 |
| 通知列表读取失败（判据不可信） | **KILL_BG**（保守） | 宁可多重启一次，也不丢通知 |

> `killBackgroundProcesses` 等价于 `adb shell am kill`：不写 stopped 标记、不清通知，后台服务会被系统标记为「可重启」，下次收到推送/闹钟还能自己回来。

## 实现方法

### 1. 总体架构

两个进程、一条文件通道：

```
┌─────────────────────────────┐        su 写入         ┌──────────────────────────────────┐
│  Re:vivo App（普通 uid）      │ ───────────────────▶ │ /data/misc/keepnotif/            │
│  勾选界面 / 搜索 / 保存        │                       │   enabled.txt / aggressive.txt   │
│                             │                       │   system:system 644              │
└─────────────────────────────┘                       └───────────────┬──────────────────┘
                                                                       │ 按 mtime+size 懒加载
┌─────────────────────────────┐        LSPosed 注入                    ▼
│  system_server               │ ◀── scope = system ── ┌──────────────────────────────┐
│  ActivityManagerService      │                       │ MainHook（模块代码）           │
│  NotificationManagerService  │ ◀── hook / 反射读取 ── │ 判定 → KEEP / KILL_BG / PASS  │
└─────────────────────────────┘                       └──────────────────────────────┘
```

选文件而不是 SharedPreferences / ContentProvider 的原因：`system_server` 读不到普通 App 的私有目录，普通 App 也写不进 system 进程可读的位置；`/data/misc/keepnotif` 两边都能访问，且 hook 侧可以通过 `lastModified()` 判断变更，改完立即生效，不需要重启。

### 2. 模块声明（libxposed modern API）

模块信息放在 APK 内的 `META-INF/xposed/`：

| 文件 | 内容 | 说明 |
| --- | --- | --- |
| `java_init.list` | `com.keepnotif.hook.MainHook` | 入口类，继承 `XposedModule` |
| `module.prop` | `minApiVersion=101`、`targetApiVersion=101`、`staticScope=true` | modern API 版本号 |
| `scope.list` | `system` | **必须是 `system`**，写 `android` 注入不进 system_server |

入口类实现的回调：

- `onSystemServerStarting`：system_server 启动时注入，主入口；
- `onPackageLoaded`：兜底，只处理包名 `android` 的情况；
- 两者都调用 `installHooks()`，内部用 `AtomicBoolean` 保证只装一次。

### 3. 核心 Hook：`AMS.forceStopPackage`

用反射按方法名遍历 `com.android.server.am.ActivityManagerService` 的所有同名重载并全部 hook（不同 Android 版本重载数量不同）。

参数解析（宽松处理，兼容不同签名）：

- 包名：参数列表里第一个 `String`；
- `userId`：`args[1]` 的 int；
- `reason`：`args[3]` 的 String（vivo RMS 会传 `single-cleaner` / `all-cleaner`）。

返回值语义：`chain.proceed()` = 继续执行原方法；`return null` = 吞掉这次强停。

判定顺序（对应 `MainHook.java` 里 `forceStopPackage` 的 hook 体）：

```
1. diag 开关存在？            → 记录参数 + 调用栈，放行（只观察不拦截）
2. 包名为空？                 → 放行
3. 不在勾选名单？             → 放行（这就是「未勾选完全不干涉」）
4. 在 LOCKED（QQ/微信）？     → 记录 SKIP，放行
5. 不是划卡清理路径？         → 放行（安装/卸载/设置里手动强停等）
6. 调用方是 root/shell 或
   pm/backup/storage？        → 放行（adb am force-stop、系统维护）
7. 读通知实时状态：
   ├─ fgs > 0 且未标记激进      → KEEP，return null
   ├─ known 且 total == 0      → PASS，chain.proceed()
   └─ 有通知 / 激进 / 读取失败  → KILL_BG，killBackgroundProcesses 后 return null
```

关键判定细节：

- **`isCleanPath`**：`reason` 包含 `clean` 或 `cleaner`，或调用栈里出现 `forceStopPackageByRms` / `RMAms`。vivo 的划卡清理走 RMS，这是区分「用户划卡」与「系统合法强停」的依据。
- **`allowedCaller`**：调用 uid 为 0（root）或 2000（shell），或栈里出现 `com.android.server.pm` / `backup` / `storage`，说明不是划卡，放行。
- **勾选名单懒加载**：`enabledApps()` 用 `lastModified() * 1000 + length()` 做指纹，文件一变就重读；文件不存在 = 空集，等于不干预任何应用。
- **激进名单懒加载**：`aggressiveApps()` 读取 `aggressive.txt`，同样按指纹缓存。只对同时出现在 `enabled.txt` 里的包生效（界面保存时会自动取交集）。

### 4. 通知状态读取（为什么不用计数）

早期版本统计 `enqueueNotificationInternal` 的调用次数，遇到 vivoPush 代发会算错（入队次数 ≠ 当前通知数），导致误判 PASS 而丢通知。

现在的主判据是**直接读 NMS 的实时队列**：

- hook `enqueueNotificationInternal` 时顺手缓存 `NotificationManagerService` 实例（`nmsRef`）；
- 反射遍历该实例所有 `Collection` 类型字段（不同版本字段名不同，因此按类型找而不是按名字）；
- 对集合里的每个通知记录，再按字段类型找 `StatusBarNotification`，读出 `getPackageName()` 与通知 flags；
- 按包名统计 `total` 与 `fgs`；
- 集合可能正被系统线程修改，抛异常时最多重试 3 次（间隔 2ms）；
- 仍失败 → `known=false`，走保守 KILL_BG。

`enqueue / cancel / cancelAll` 的计数仅作为兜底：只有实时扫描失败时才用它们的结果。

### 5. 杀后台而不是强停

`killBackground(String pkg, int userId)` 用反射拿 `ActivityManager.getService()`，调用 `killBackgroundProcesses(String, int)`。

它和 `force-stop` 的区别：

| | `force-stop` | `killBackgroundProcesses` |
| --- | --- | --- |
| 杀进程 | ✅ | ✅（仅后台进程） |
| 取消通知 | ✅ | ❌ |
| 写 stopped 标记 | ✅ | ❌ |
| 广播/闹钟/Job 失效 | ✅ | ❌ |

所以选它：进程能回收、内存能释放，但通知和调度能力不受影响。

### 6. 配置写入（App 侧）

`ConfigStore` 通过 `su -c` 写文件：

```sh
mkdir -p /data/misc/keepnotif
printf '%s\n' pkg1 pkg2 > /data/misc/keepnotif/enabled.txt
printf '%s\n' pkg1 > /data/misc/keepnotif/aggressive.txt
chmod 644 /data/misc/keepnotif/enabled.txt /data/misc/keepnotif/aggressive.txt
chown system:system /data/misc/keepnotif/enabled.txt /data/misc/keepnotif/aggressive.txt
```

两个文件在同一次 `su` 调用里写完，避免界面状态与 hook 读到的名单不一致。包名只含 `[a-zA-Z0-9._]`，不会被 shell 解释；用 `printf` 而不是 `echo` 是为了保证每行都有换行。写入完成后 hook 侧下一次判定即生效。

### 7. 界面侧要点

- 应用列表：`queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER)`，排除自己；
- 每个应用行右侧有一个「激进」筛选 Chip：只有已勾选的应用才能点，取消勾选会同时清掉激进标记；
- 排序：不可干预的（QQ/微信）沉底 → 已勾选优先 → 中文 `Collator` 按名称排序；
- 保存：勾选后 600ms 防抖；`dirty` 标记保证「没改动就不写文件、不弹提示」；`onPause` 静默落盘；
- 提示：用系统 Toast（`已保存` / `保存失败：请授予 root`）；
- 沉浸式：targetSdk 37 强制 edge-to-edge，`WindowInsets` 顶部给根布局、底部给列表内边距，让内容能滚到透明导航栏下面；
- 系统栏图标明暗跟随深浅色：主题里声明 + 运行时 `WindowInsetsControllerCompat` 再明确一次（部分 ROM 不认主题声明）；
- 日志页：`LogActivity` 走 `ConfigStore.su()` 读取 `/data/misc/keepnotif` 下的两个日志文件，等宽字体展示，支持过滤 / 刷新 / 清空 / 导出文本。

## 代码结构

```
KeepNotif/
├── app/src/main/java/com/keepnotif/
│   ├── hook/MainHook.java        # system_server 侧全部逻辑（hook、判定、通知扫描、日志）
│   └── ui/
│       ├── MainActivity.java     # 列表、搜索、勾选、防抖保存、沉浸式、系统栏
│       ├── AppAdapter.java       # ListAdapter + DiffUtil，开关、激进 Chip 与行点击
│       ├── AppEntry.java         # 列表项数据模型（勾选 + 激进）
│       ├── ConfigStore.java      # su 读写 enabled.txt / aggressive.txt
│       ├── LogActivity.java      # 应用内日志页（过滤 / 刷新 / 清空 / 导出）
│       ├── LogAdapter.java       # 日志列表，等宽字体 + 判定词着色
│       └── LogStore.java         # su 读取 / 清空 events.log（含轮转文件）
├── app/src/main/resources/META-INF/xposed/
│   ├── java_init.list            # 模块入口类
│   ├── module.prop               # API 版本 / staticScope
│   └── scope.list                # system
├── app/src/main/res/             # Material 3 主题、布局、图标
├── app/build.gradle              # AGP 9.5.3、compileSdk/targetSdk 37、minSdk 26
├── gradle/wrapper/               # Gradle 9.9.2（腾讯云镜像）
└── README.md
```

## 构建

需要 **JDK 17**（AGP 9.x 要求）。

Debug 构建（可调试，debug 签名）：

```bash
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

Release 构建（不可调试，Release 里分发的是这个版本）：

```bash
./gradlew assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk
```

release 签名密钥不入库。构建签名包需要在仓库根目录准备 `keystore.properties`：

```properties
storeFile=../keystore/revivo.jks
storePassword=你的口令
keyAlias=revivo
keyPassword=你的口令
```

密钥可自行生成：

```bash
keytool -genkeypair -v -keystore keystore/revivo.jks -alias revivo \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Re:vivo, OU=Module, O=你的名字, C=CN"
```

没有 `keystore.properties` 时 release 构建仍可成功，产出未签名包。`keystore.properties`、`keystore/`、`*.jks` 都已在 [.gitignore](.gitignore) 中。

> 请务必自行备份 `revivo.jks`：Android 只允许同签名的包覆盖安装，密钥丢失后升级需要先卸载重装（勾选名单会丢，重新勾一次即可）。

安装到已 root 的设备：

```bash
adb push app/build/outputs/apk/release/app-release.apk /data/local/tmp/revivo.apk
adb shell "su -c 'pm install -r -t /data/local/tmp/revivo.apk'"
```

> `local.properties` 不提交，首次导入 Android Studio 会自动生成（指向本机 SDK）。
> release 构建刻意关闭了 `minifyEnabled`：hook 大量反射读取 system_server 内部字段，混淆会直接破坏功能。

## 安装与使用

1. 安装 APK。
2. 打开 LSPosed，启用 **Re:vivo**，作用域只勾 **系统**（`system`，不要勾 `android`）。
3. 重启设备，让模块注入 `system_server`。
4. 打开 App，按提示在 KernelSU / Magisk 里允许 root（用于写配置）。
5. 勾选需要保护的应用，看到「已保存」即生效。

**验证是否生效**：划掉一张卡，然后看日志（见下节），出现 `KEEP` / `KILL_BG` 即说明模块接管了。

## 调试方法

### 1. 事件日志（最常用）

所有判定结果都写在 `/data/misc/keepnotif/events.log`，一行一条，带毫秒时间戳。

App 内也能直接看：主界面右上角「日志」进入日志页，经 su 读取 `events.log` + `events.log.1`（各取末尾若干行），支持关键字过滤、刷新、清空和导出文本；`KEEP` / `KILL_BG` / `PASS` / `SKIP` 会按结果着色。没有 root 时页面会提示去 KernelSU / Magisk 授权。

命令行方式：

```bash
su -c 'tail -n 50 /data/misc/keepnotif/events.log'
su -c 'cat /data/misc/keepnotif/events.log'      # 看当前日志
su -c ': > /data/misc/keepnotif/events.log'      # 手动清空
```

日志超过 256 KB 会自动轮转：`events.log` → `events.log.1`（旧文件被覆盖），长期使用磁盘占用稳定在 512 KB 以内。查历史时两个文件都看：

```bash
su -c 'tail -n 20 /data/misc/keepnotif/events.log.1'
```

常见记录与含义：

| 日志 | 含义 |
| --- | --- |
| `hooks installed: forceStopPackage=2 via onSystemServerStarting` | 模块注入成功，并 hook 到 2 个重载 |
| `notif tracker: enqueue=1 cancel=3` | 通知跟踪 hook 装好了（enqueue 为 0 说明兜底计数不可用） |
| `config loaded: 3 app(s) selected` | 勾选名单已重新加载 |
| `aggressive config loaded: 1 app(s)` | 激进名单已重新加载 |
| `KEEP fgs pkg=... fgs=1 ...` | 有前台服务且未标记激进，跳过强停 |
| `KILL_BG pkg=... notif=2 fgs=1 ... agg=1 ...` | 激进应用忽略前台服务，只杀后台进程，通知保留 |
| `KILL_BG pkg=... notif=2 src=live ...` | 有通知，只杀后台进程，通知保留 |
| `PASS pkg=... notif=0 ...` | 无通知，走原厂强停 |
| `src=unknown` | 实时列表扫描失败，保守走了 KILL_BG |
| `SKIP locked pkg=...` | QQ / 微信，模块不介入 |
| `pass forceStopPackage pkg=... (system path ...)` | 系统合法强停（安装/卸载/备份等），放行 |

### 2. diag 调试开关（抓调用栈）

```bash
su -c 'touch /data/misc/keepnotif/diag'   # 开启：只记录不拦截
# 复现问题……
su -c 'rm /data/misc/keepnotif/diag'      # 用完必须删！
```

开启后模块会记录每次 `forceStopPackage` 的完整签名、参数列表、调用 uid 和 Java 调用栈，用来确认：

- 划卡到底走了哪个方法；
- 是不是 `forceStopPackage`（如果压根没有记录，说明该应用在 vivo 自己的白名单里，没经过这里）；
- `reason` 和栈长什么样，是否被 `isCleanPath` 命中。

> 注意：diag 存在期间**拦截是关闭的**，行为等同原厂。开关状态有 5 秒缓存，创建或删除文件后最多 5 秒生效。调试完务必删除，否则会以为模块失效。diag 下每条记录都带完整调用栈，日志增长明显更快，虽然有 256 KB 轮转兜底，仍建议短时间观察、用完即删。

### 3. logcat

```bash
adb logcat -s KeepNotif
```

模块的 `record()` 会同时写 logcat 和 events.log；启动阶段的 `trace:` 用来确认框架确实调起了模块（`onModuleLoaded` → `onSystemServerStarting`）。

### 4. 核对通知归属

验证 vivoPush 通知到底挂在哪个包名下：

```bash
adb shell dumpsys notification --noredact | grep -iE "VPush|pkg="
```

`StatusBarNotification` 的 `pkg=` 就是模块统计用的包名。实测 vivoPush 的通知（channel 形如 `VPushChannel_1`）归属仍是应用本身，所以按包名统计是准确的。

### 5. 核对配置

```bash
su -c 'cat /data/misc/keepnotif/enabled.txt'
su -c 'ls -l /data/misc/keepnotif/'
```

文件属主应为 `system system`，权限 `644`。

### 6. 典型问题排查

| 现象 | 可能原因 |
| --- | --- |
| events.log 里没有任何 `forceStopPackage` 记录 | 该应用在 vivo「允许后台运行」白名单内 / 走的不是 force-stop 路径；或模块没注入（看有没有 `hooks installed`） |
| 日志出现 `PASS notif=0` 但明明有通知 | 通知实际归属别的包（如系统代发）、或通知已被划掉；用 `dumpsys notification` 核对 |
| 改了勾选但行为没变 | `enabled.txt` 没写成（su 未授权）；看 App 是否弹「保存失败」 |
| 一直是 `src=unknown` | NMS 字段结构变化，实时扫描失败；退化为保守 KILL_BG（不会丢通知，但会多杀进程） |
| 装完模块没反应 | 作用域勾错（应为「系统」）、未重启、或 LSPosed 版本不支持 API 101 |

## 已知边界与限制

- **激进模式的能力上限**：激进标记只是忽略前台服务通知、改走 `killBackgroundProcesses`；带前台服务优先级的进程可能不在该方法的击杀范围内，因此对真正的前台服务保活可能无效（日志会出现 `KILL_BG ... agg=1`，但进程仍在）。这是刻意选择：不做 `force-stop`，保证通知不丢。
- **vivo 底层白名单**：QQ、微信等应用划卡不经过 `forceStopPackage`，模块无法也不应干预。
- **推送代发**：若某 ROM 把通知归属记到推送服务自己名下，按包名统计会漏判；当前逻辑有「扫描失败即保守拦截」兜底，但这种情况本身无法从应用侧识别。
- **一键清理**：若厂商清理全部任务时走的是另一条路径（非 `forceStopPackage`），需要按 `diag` 抓到的栈另行适配。
- **其他 ROM**：判定里的 `reason` / 栈关键字是针对 vivo RMS 写的；换 ROM 需要先用 diag 抓一份真实调用再改 `isCleanPath`。
- **Root 依赖**：配置写入依赖 `su`；没有 root 时只能读、不能改。
- **不支持多用户/工作资料**：`enabled.txt` / `aggressive.txt` 是全局名单，`userId` 只用于调用 `killBackgroundProcesses`。

## 给 AI / 贡献者的阅读指南

如果你要把这个仓库交给 AI 继续改，建议按下面顺序喂：

1. `app/src/main/java/com/keepnotif/hook/MainHook.java` —— 全部核心逻辑都在这里，先读类注释，再读 `installHooks()` 里的 hook 体；
2. `app/src/main/java/com/keepnotif/ui/ConfigStore.java` —— 配置通道；
3. `app/src/main/java/com/keepnotif/ui/MainActivity.java` —— 列表、保存、沉浸式；
4. `app/src/main/resources/META-INF/xposed/*` —— 模块声明，改错这里模块直接不工作。

修改时请注意：

- **不要改 scope**：必须是 `system`；写 `android` 注入不到 `ActivityManagerService`。
- **不要换回旧 API**：这是 libxposed modern API（`io.github.libxposed:api`，`XposedModule` / `chain.proceed()`），不是 `de.robv.android.xposed`。
- **返回值语义**：`return null` = 跳过原方法（强停被吞），`chain.proceed()` = 继续原逻辑；写错方向会导致全局禁止强停或完全不生效。
- **判定顺序不要随意调换**：`diag` → 勾选名单 → LOCKED → clean 路径 → 调用方白名单 → 通知状态；顺序变了会误伤系统安装/卸载流程。
- **UI 类在 `com.keepnotif.ui` 子包**，用 `R` 资源必须 `import com.keepnotif.R;`。
- **`MainActivity.onCreate` 里 insets 监听要放在所有 `findViewById` 之后**，否则 lambda 立即执行会 NPE（历史闪退原因）。
- **新增 hook 点时优先用「方法名 + 参数类型宽松解析」**：不同 Android 版本/厂商签名不一致，硬编码参数下标容易崩。
- **改完先看 events.log**：`hooks installed ... overloads=N` 是模块是否工作的第一判据。

编译验证：

```bash
./gradlew assembleDebug
```

## 许可证

[MIT](LICENSE) © 2026 iambaolong

本项目仅供学习与个人使用。使用前请自行评估风险；因修改系统行为导致的任何问题由使用者承担。
