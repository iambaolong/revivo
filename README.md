# Re:vivo

[![Release](https://img.shields.io/github/v/release/iambaolong/revivo)](https://github.com/iambaolong/revivo/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

一款 LSPosed 模块：**在 vivo（OriginOS）上划掉任务卡时，不再对勾选的应用滥用 `force-stop`，把通知保住。**

模块按 **A 模式**工作：划卡时只要该应用还有前台服务，就跳过强停，进程与通知都保留；没有前台服务才交回系统强停。适合 VPN、音乐播放器、下载器等靠前台服务存活的应用。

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
- 每个勾选的应用可单独选模式，行内模式按钮点一下在 `模式 A` / `模式 B` 之间切换（未勾选时置灰）：
  - **A 模式**：检测到前台服务（`FLAG_FOREGROUND_SERVICE`）就跳过强停，适合 VPN、音乐播放器、下载器；
  - **B 模式**：一律强停，但拦下系统清通知的动作，让通知原样保留（假通知），适合「杀掉也没关系、但通知想留着」的应用。
- 只在 vivo **电池管理里该应用未开启「允许后台运行」**时才有意义：已允许后台运行的应用本来就不经过 `forceStopPackage`，模块也看不到调用。
- QQ（`com.tencent.mobileqq`）、微信（`com.tencent.mm`）由系统底层白名单接管，模块侧三重锁定：hook 直接放行、界面不可勾选、列表沉底。
- 只拦截**划卡/一键清理**路径（判定见下文 `isCleanPath`）。安装、卸载、清数据、备份等合法强停一律放行。

## 处理策略

A 模式只判断一件事——有没有前台服务：

| 条件 | 处理 | 结果 |
| --- | --- | --- |
| 有前台服务通知（`FLAG_FOREGROUND_SERVICE`） | **KEEP**：直接跳过强停 | 进程与通知都保留（音乐 / VPN / 通话 / 下载） |
| 没有前台服务通知 | **PASS**：放行原厂 `force-stop` | 与原厂行为完全一致，零额外开销 |
| 通知列表读取失败（判据不可信） | **KEEP**（保守） | 宁可多保留一次，也不误杀靠前台服务存活的应用 |

B 模式不看前台服务，强停前先把通知存成快照，强停时优先直接拦下系统的取消动作：

| 步骤 | 处理 | 结果 |
| --- | --- | --- |
| 强停前 | 扫描实时列表，深拷贝该包所有通知 | 记下包名、tag、id、uid、userId 作兜底 |
| 强停 | **PASS**：照常放行 `force-stop` | 应用被真正清掉 |
| 强停中 | 拦下 `cancelAllNotificationsInt` | 通知原样保留在通知栏，内容 / 时间戳都不变 |
| 若取消动作改走内部方法 | 600ms 后以原包名、原 uid 补发快照 | 兜底：通知栏里通知「还在」 |
| 读取失败 | **KEEP**（保守） | 存不下快照就不强停，避免通知直接丢失 |

> A 模式不调用 `killBackgroundProcesses`，也不统计通知条数。判据只有「有没有前台服务」：前台服务通知是服务存活的直接证据，而通知总数受推送代发等场景影响，不适合做决策依据。

## 实现方法

### 1. 总体架构

两个进程、一条文件通道：

```
┌─────────────────────────────┐        su 写入         ┌──────────────────────────────────┐
│  Re:vivo App（普通 uid）      │ ───────────────────▶ │ /data/misc/keepnotif/            │
│  勾选界面 / 搜索 / 保存        │                       │   enabled.txt / mode_b.txt       │
│                             │                       │   system:system 644              │
└─────────────────────────────┘                       └───────────────┬──────────────────┘
                                                                       │ 按 mtime+size 懒加载
┌─────────────────────────────┐        LSPosed 注入                    ▼
│  system_server               │ ◀── scope = system ── ┌──────────────────────────────┐
│  ActivityManagerService      │                       │ MainHook（模块代码）           │
│  NotificationManagerService  │ ◀── hook / 反射读取 ── │ 判定 → KEEP / PASS / B        │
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
7. 该包在 mode_b.txt 里？
   ├─ 是（B 模式）：
   │   ├─ 扫描失败（known=false） → KEEP（保守），return null
   │   └─ 深拷贝通知快照 → 记 notif=N → proceed 强停 → 拦 cancelAllNotifications*（失败则 600ms 后补发）
   └─ 否（A 模式）：
       ├─ fgs > 0                 → KEEP，return null
       ├─ 扫描失败（known=false）  → KEEP（保守），return null
       └─ fgs == 0                → PASS，chain.proceed()
```

关键判定细节：

- **`isCleanPath`**：`reason` 包含 `clean` 或 `cleaner`，或调用栈里出现 `forceStopPackageByRms` / `RMAms`。vivo 的划卡清理走 RMS，这是区分「用户划卡」与「系统合法强停」的依据。
- **`allowedCaller`**：调用 uid 为 0（root）或 2000（shell），或栈里出现 `com.android.server.pm` / `backup` / `storage`，说明不是划卡，放行。
- **名单懒加载**：`enabledApps()` / `modeBApps()` 都用 `lastModified() * 1000 + length()` 做指纹，文件一变就重读；文件不存在 = 空集。

### 4. 前台服务判定（为什么不用计数）

早期版本统计 `enqueueNotificationInternal` 的调用次数，遇到 vivoPush 代发会算错（入队次数 ≠ 当前通知数）。现在只看**实时队列里带前台服务标记的通知**：

- hook `enqueueNotificationInternal` 时顺手缓存 `NotificationManagerService` 实例（`nmsRef`），仅用于拿实例，不做计数；
- 反射遍历该实例所有 `Collection` 类型字段（不同版本字段名不同，因此按类型找而不是按名字）；
- 对集合里的每个通知记录，再按字段类型找 `StatusBarNotification`，读出 `getPackageName()` 与通知 flags；
- 只统计 `FLAG_FOREGROUND_SERVICE` 的通知条数；
- 集合可能正被系统线程修改，抛异常时最多重试 3 次（间隔 2ms）；
- 仍失败 → `known=false`，A 模式保守跳过强停。

### 5. A 模式为什么只保留两档

A 模式只回答一个问题：这次划卡会不会打断正在跑的前台服务。

- **有前台服务 → KEEP**：直接吞掉 `forceStopPackage`，进程、服务、通知全部原样保留；
- **没有前台服务 → PASS**：不插入任何中间态，完全交回厂商逻辑，行为与未安装模块时一致。

早期版本还有「只杀后台进程」（`killBackgroundProcesses`）这一档，用来在保通知的同时回收内存；但进程被杀后前台服务也会被销毁，对应的前台服务通知随后仍会被系统取消，收益不稳定。A 模式把它去掉，判定更简单，也不会出现「通知保住了、服务却没了」的半吊子状态。

### 6. B 模式：拦截取消 + 补发兜底

B 模式的目标是「应用真的被清掉，但通知看起来还在」，所以流程是 **快照 → 放行强停 → 拦截取消（兜底补发）**：

1. **快照**：强停前扫描 NMS 实时列表，把该包每条通知连同 `tag` / `id` / `uid` / `userId` 一起记下；通知本体用 `Parcel` 写读一遍做深拷贝，避免和原对象共享 `extras`。
2. **放行强停**：照常 `chain.proceed()`，应用被正常清掉。
3. **拦截取消**：强停本身并不由 AMS 直接清通知——AMS 在 `finishForceStopPackageLocked` 里让 PackageManager 发 `PACKAGE_RESTARTED` 广播，NMS 收到后才调用 `cancelAllNotificationsInt(callingUid, callingPid, pkg, channelId, …, userId, reason, handleSuperXValue)` 清掉该包通知，内部再 post 到 Handler 执行 `cancelAllNotificationsByListLocked`。因此模块按前缀挂上 NMS 里所有 `cancelAllNotifications*` 重载，并在放行强停前给目标包开 3 秒保护窗口（取参数里出现的包名匹配，兼容不同重载），命中就返回 `null` 阻止取消，通知原样保留——内容、时间戳、通知渠道全不变，也不再有「补发会再响一次」的问题。拦到一次即关闭窗口，之后用户手动划掉通知照常生效。
4. **补发兜底**：如果某个 ROM 清通知完全不走 `cancelAllNotifications*`（直接删记录或改走私有方法），上面的拦截不触发；此时按延迟 600ms 用快照补发，效果同样是通知不消失。

补发的静默化处理：拷贝上做四件事——去掉 `FLAG_FOREGROUND_SERVICE`、加 `FLAG_ONLY_ALERT_ONCE`、清空 `sound` / `vibrate` / `defaults` / `fullScreenIntent`，防止补发时再响一次。`when` 保持原值，通知栏显示原通知的时间；但 NMS 的 `postTime` 仍是补发时刻，所以排序/置顶依旧按新通知处理。

补发通过反射调用 NMS 的 `enqueueNotificationInternal`，不同 Android 版本这个方法参数个数/类型不一样，所以不写死签名，而是按参数类型填参：`String` 依次是 `pkg` / `opPkg` / `tag`，`int` 依次是 `uid` / `pid` / `id` / `userId`，`Notification` 传快照，`boolean` 传 `false`。`callingUid` 必须是**应用自己的 uid**，否则这条通知应用以后取消不掉，通知设置页的归属也会错；`callingPid` 用 system_server 自己的 pid。

同一次划卡里 `forceStopPackage` 的重载会互相调用，模块按包名做 2 秒去重，避免补发两遍；如果 `cancelAllNotifications*` 已成功拦下，则直接跳过补发。补发失败会写日志（异常类名 + 包名 + id）；如果所有候选签名都不匹配，会打印一次 `candidates:` 列表，按真机版本继续适配即可。

### 7. 配置写入（App 侧）

`ConfigStore` 通过 `su -c` 写两个文件：`enabled.txt` 是勾选名单，`mode_b.txt` 是其中选择 B 模式的子集。

```sh
mkdir -p /data/misc/keepnotif
printf '%s\n' pkg1 pkg2 > /data/misc/keepnotif/enabled.txt
printf '%s\n' pkg2 > /data/misc/keepnotif/mode_b.txt
chmod 644 /data/misc/keepnotif/enabled.txt /data/misc/keepnotif/mode_b.txt
chown system:system /data/misc/keepnotif/enabled.txt /data/misc/keepnotif/mode_b.txt
```

两个文件在同一次 `su` 调用里写完，避免界面状态与 hook 读到的名单不一致。包名只含 `[a-zA-Z0-9._]`，不会被 shell 解释；用 `printf` 而不是 `echo` 是为了保证每行都有换行。写入完成后 hook 侧下一次判定即生效。

### 8. 界面侧要点

- 应用列表：`queryIntentActivities(ACTION_MAIN + CATEGORY_LAUNCHER)`，排除自己；
- 每个应用行右侧有一个模式按钮，显示「模式 A」或「模式 B」，点一下在两者间切换；只有已勾选的应用才能点，取消勾选会退回 A 模式；
- 底部导航两个 Tab：`应用` 与 `日志`；切到日志 Tab 时工具栏标题变为「日志」，菜单换成刷新 / 分享 / 清空；
- 排序：不可干预的（QQ/微信）沉底 → 已勾选优先 → 中文 `Collator` 按名称排序；
- 保存：勾选后 600ms 防抖；`dirty` 标记保证「没改动就不写文件、不弹提示」；`onPause` 静默落盘；
- 提示：用系统 Toast（`已保存` / `保存失败：请授予 root`）；
- 沉浸式：targetSdk 37 强制 edge-to-edge，`WindowInsets` 顶部给根布局、底部给列表内边距，让内容能滚到透明导航栏下面；
- 系统栏图标明暗跟随深浅色：主题里声明 + 运行时 `WindowInsetsControllerCompat` 再明确一次（部分 ROM 不认主题声明）；
- 日志 Tab：`LogPanel` 走 `ConfigStore.su()` 读取 `/data/misc/keepnotif` 下的两个日志文件，等宽字体展示，支持过滤 / 刷新 / 清空 / 导出文本。

## 代码结构

```
KeepNotif/
├── app/src/main/java/com/keepnotif/
│   ├── hook/MainHook.java        # system_server 侧全部逻辑（hook、判定、通知扫描、日志）
│   └── ui/
│       ├── MainActivity.java     # 列表、搜索、勾选、防抖保存、沉浸式、系统栏
│       ├── AppAdapter.java       # ListAdapter + DiffUtil，开关与行点击
│       ├── AppEntry.java         # 列表项数据模型
│       ├── ConfigStore.java      # su 读写 enabled.txt / mode_b.txt
│       ├── LogPanel.java         # 日志 Tab 的视图与逻辑（过滤 / 刷新 / 清空 / 导出）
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

**验证是否生效**：划掉一张卡，然后看日志（见下节）：出现 `KEEP`（A 模式，有前台服务被保留）、`PASS`（A 模式，无前台服务交回系统），或 `B` + `KEEP-CANCEL ...`（B 模式，拦下取消、通知保留；若走兜底则是 `B repost ... ok=N/N`）即说明模块接管了。

## 调试方法

### 1. 事件日志（最常用）

所有判定结果都写在 `/data/misc/keepnotif/events.log`，一行一条，带毫秒时间戳。

App 内也能直接看：底栏第二个 Tab「日志」，经 su 读取 `events.log` + `events.log.1`（各取末尾若干行），支持关键字过滤、刷新、清空和导出文本；`KEEP` / `PASS` / `SKIP` 会按结果着色。没有 root 时页面会提示去 KernelSU / Magisk 授权。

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
| `notif service probe: enqueue=1` | 已拿到通知服务实例（为 0 说明拿不到，所有勾选应用都会保守保留） |
| `config loaded: 3 app(s) selected` | 勾选名单已重新加载 |
| `mode B loaded: 1 app(s)` | B 模式名单已重新加载 |
| `KEEP pkg=... fgs=1 src=live ...` | A 模式：有前台服务，跳过强停 |
| `KEEP pkg=... fgs=? src=unknown ...` | 实时列表扫描失败，保守跳过强停 |
| `PASS pkg=... fgs=0 ...` | A 模式：没有前台服务，走原厂强停 |
| `B pkg=... notif=2 fgs=0 ...` | B 模式：记下 2 条通知快照后放行强停 |
| `KEEP-CANCEL pkg=... sig=cancelAllNotificationsInt (notifications kept)` | B 模式：拦下系统的取消调用，通知原样保留 |
| `B keep pkg=... (notifications kept by cancel hook, no repost)` | 取消已被拦下，跳过补发 |
| `B keep pkg=... (cancel intercepted, repost skipped)` | 补发排队后才拦到取消，真正补发前再次确认并跳过 |
| `B repost pkg=... ok=2/2` | 兜底补发结果；ok 小于总数说明有通知被 NMS 拒绝 |
| `B repost skip pkg=... (nested/duplicate call)` | 同一次划卡的重复/嵌套强停，已去重 |
| `repost: no usable enqueueNotificationInternal, candidates:` | 没有匹配的补发方法，下面会列出候选签名 |
| `B skip pkg=... (scan failed)` | B 模式扫描失败，跳过强停以免丢通知 |
| `repost failed pkg=... id=...: ...` | 补发失败及异常类型 |
| `src=unknown` | 实时列表扫描失败 |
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
| 日志出现 `PASS fgs=0` 但应用明明在放音乐 | 前台服务判定依赖通知上的 `FLAG_FOREGROUND_SERVICE`；用 `dumpsys notification` 确认该通知是否带前台服务标记 |
| 改了勾选但行为没变 | `enabled.txt` 没写成（su 未授权）；看 App 是否弹「保存失败」 |
| 一直是 `src=unknown` | NMS 字段结构变化，实时扫描失败；A 模式会保守跳过强停（应用不会被清理，但会一直被保留） |
| 装完模块没反应 | 作用域勾错（应为「系统」）、未重启、或 LSPosed 版本不支持 API 101 |
| B 模式划卡后通知没回来 | 看 `B pkg=...`、`KEEP-CANCEL ...` 与 `B repost ... ok=N/M`；若没有 `KEEP-CANCEL` 且 `ok=0`，通常是 ROM 清通知不走 `cancelAllNotifications*`、且 `enqueueNotificationInternal` 签名或权限校验不匹配，日志里有异常类型 |
| B 模式补发后通知响了 | 只有兜底补发路径才会涉及声音；静默化只能尽力而为，通知渠道本身是高重要性时，部分 ROM 仍会提示一次 |

## 已知边界与限制

- **A 模式只保护有前台服务的应用**：没有前台服务的应用仍然会被原厂 `force-stop` 清理，通知也会一并取消。这类应用如果需要保活，得让它自己挂前台服务；只想留通知就用 B 模式。
- **B 模式是「假通知」**：通知栏里那条还在，但应用进程已经没了，所以内容不会再更新；媒体通知的播放控制会失效（MediaSession 已随进程结束），点开只能冷启动应用。应用下次自己发布同 `tag/id` 的通知会更新它，若应用不再发布，它会一直留到用户划掉或重启。
- **B 模式跨重启不保留**：通知系统本身不做持久化，重启后所有保留/补发的通知都会消失。
- **B 模式依赖 NMS 内部方法**：优先依赖 `cancelAllNotifications*`（不同 ROM 的清通知路径可能不同：本机实测是 `PACKAGE_RESTARTED` 广播 → `cancelAllNotificationsInt`），兜底依赖 `enqueueNotificationInternal` 的签名和校验。换 ROM / 大版本升级后需要看日志确认是走了拦截还是补发。
- **vivo 底层白名单**：QQ、微信等应用划卡不经过 `forceStopPackage`，模块无法也不应干预。
- **推送代发**：若某 ROM 把通知归属记到推送服务自己名下，按包名扫描会漏判前台服务。
- **一键清理**：若厂商清理全部任务时走的是另一条路径（非 `forceStopPackage`），需要按 `diag` 抓到的栈另行适配。
- **其他 ROM**：判定里的 `reason` / 栈关键字是针对 vivo RMS 写的；换 ROM 需要先用 diag 抓一份真实调用再改 `isCleanPath`。
- **Root 依赖**：配置写入依赖 `su`；没有 root 时只能读、不能改。
- **不支持多用户/工作资料**：`enabled.txt` / `mode_b.txt` 是全局名单。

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
- **判定顺序不要随意调换**：`diag` → 勾选名单 → LOCKED → clean 路径 → 调用方白名单 → 模式选择/前台服务判定；顺序变了会误伤系统安装/卸载流程。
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
