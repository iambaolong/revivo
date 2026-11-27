# Re:vivo

针对 vivo 系统「划卡即强停、顺手清通知」行为的 LSPosed 模块。

只做一件事：**在划掉已勾选应用的任务卡时，不滥用 `force-stop`，把通知保住。**
未勾选的应用完全不介入，走原厂逻辑。

- 许可：[MIT](LICENSE)
- 环境：Android 8.0+（minSdk 26），targetSdk 37
- 依赖：LSPosed 2.x（libxposed modern API）+ Root（KernelSU / Magisk / APatch）

## 背景

国产 ROM 的最近任务清理通常最终落到 `ActivityManagerService.forceStopPackage()`，它会把进程连同通知一起清掉，并把应用标记为 stopped，导致下次推送唤不醒、通知永久消失。

原生 Android 的「划卡」并不强停应用：只是移除任务、回收后台进程，通知和未读状态都保留。本模块就是把这一步还原回来——把「有通知 / 有前台服务」的应用从强制停止路径里摘出来，交给更温和的处理。

## 生效范围

- 只对在 App 里勾选的应用生效，**未勾选的完全不干涉**。
- 只在 vivo **电池管理 → 该应用未开启「允许后台运行」** 时才有意义。已允许后台运行的应用本来就不走 `forceStopPackage`，模块不会介入（日志里也不会有记录）。
- vivo 自己的「后台运行」白名单应用（如部分预装应用）同理，划卡不经过该调用，模块不参与。
- QQ、微信由系统底层白名单接管，模块侧也做了锁定：界面不可勾选、列表中沉底、hook 直接放行。

## 处理策略（仅对勾选的应用）

划卡触发 `forceStopPackage` 时依次判断：

| 场景 | 处理 | 结果 |
| --- | --- | --- |
| 有前台服务（通知带 `FLAG_FOREGROUND_SERVICE`） | **KEEP**：整次强停跳过 | 进程与通知都保住（音乐、VPN、通话、导航） |
| 有活跃通知 | **KILL_BG**：只调 `killBackgroundProcesses` | 后台进程回收，通知保留，点击可重新拉起 |
| 没有通知 | **PASS**：放行原厂 `force-stop` | 与原生行为一致，零额外开销 |
| 通知状态读不到 | 保守走 **KILL_BG** | 宁可多重启一次，也不丢通知 |

注意 KILL_BG 与 `am kill` 语义相同：不写 stopped 标记、不清通知、不取消闹钟，进程只是被回收。

以下情况一律放行（不拦截）：

- 未勾选的应用
- QQ / 微信（`LOCKED_PACKAGES`）
- 调用来源是 root / shell（`uid == 0 || uid == 2000`，例如 `adb shell am force-stop`）
- 调用栈来自 `com.android.server.pm`（安装/卸载/清数据）、`backup`、`storage`
- 不是划卡/一键清理路径（`reason` 不含 `clean`，且栈里没有 vivo RMS 的调用点）

## 实现原理

### 1. 注入方式

模块采用 libxposed modern API，入口为 `com.keepnotif.hook.MainHook`（`META-INF/xposed/java_init.list`）。

`scope.list` 声明的作用域是 **`system`**（不是 `android`）。LSPosed 会在 `system_server` 进程启动时回调 `onSystemServerStarting`，模块在这里拿到 `ClassLoader` 并安装 hook。另保留 `onPackageLoaded(android)` 作为兜底，防止个别框架实现不回调前者。

### 2. 拦截点

hook 目标是 `com.android.server.am.ActivityManagerService` 的所有 `forceStopPackage` 重载（`hookAll` 遍历 `getDeclaredMethods()`，逐一 `hook(m).intercept(...)`）。

- `chain.proceed()` → 放行，执行原方法
- `return null` → 拦截，原方法不执行

### 3. 判定链

每次 `forceStopPackage` 调用按下面顺序短路：

```
diag 开关打开？        → 只记录调用栈，放行
包名为空？              → 放行
未勾选？                → 放行
QQ / 微信？             → 记录 SKIP，放行
不是划卡清理路径？      → 放行
root / shell / 系统路径？ → 放行
读通知状态：
  fgs > 0               → KEEP，拦截
  total == 0 且可信     → PASS，放行
  其余（有通知 / 不可信）→ KILL_BG，拦截
```

`isCleanPath` 的判据：`reason` 里含 `cleaner` / `clean`（vivo RMS 划卡时传入 `single-cleaner` / `all-cleaner`），或调用栈中出现 `forceStopPackageByRms` / `RMAms`。这样设置里的手动强停、安装卸载等合法调用不会被误拦。

### 4. 通知状态怎么读

不数「通知入队次数」，而是直接读 NotificationManagerService 里的实时队列：

1. 通过 `enqueueNotificationInternal` 的 hook 顺手保存 NMS 实例引用（`nmsRef`）。
2. 反射遍历该实例上的所有 `Collection` 字段（active 列表、enqueued 记录等）。
3. 从每条记录里取出 `StatusBarNotification`，按 `getPackageName()` 统计条数，并用 `Notification.flags & FLAG_FOREGROUND_SERVICE` 统计前台服务通知。
4. 列表可能正被系统线程修改，遇到并发异常最多重试 3 次。
5. 仍失败则记为 `known=false`，退化为 KILL_BG，并在日志里写 `src=unknown` 和 `scan-failed=异常类型`。

这样做的原因：vivoPush 一类推送可能由系统服务代发，入队次数与真实状态对不上（旧版曾因此把学习通的推送通知误判为 0 条，直接放行导致通知被清）。按「当前挂着几条」统计与谁发的无关。

同时 `enqueueNotificationInternal` / `cancelNotificationInternal` / `cancelNotification` / `cancelAllNotifications` 还有一层旁路计数（`notifCount` / `fgsCount`），只在实时列表读不到时作为兜底。

### 5. 温和结束进程

`killBackground(pkg, userId)` 通过反射调用 `ActivityManager.getService().killBackgroundProcesses(pkg, userId)`，即 `am kill` 的同一条路径。调用失败时不做任何事（进程存活，属于安全失败），并写日志。

### 6. 配置下发

```
App（普通 uid）
  └─ su 执行：mkdir -p /data/misc/keepnotif
             printf '%s\n' <包名>... > enabled.txt
             chmod 644; chown system:system
system_server（模块）
  └─ 每次划卡前检查 enabled.txt 的 lastModified*1000 + length
     变化了才重读，结果缓存在 volatile Set<String> 中
```

因此勾选后在界面上等 600ms 自动保存，下一次划卡即生效，无需重启。文件格式为一行一个包名，`#` 开头为注释，空行忽略，`LOCKED_PACKAGES` 中的包会被过滤。

### 7. 探针（排障用）

模块还会 hook `ActivityManagerService` / `ActivityTaskManagerService` 上名字含 `remove` / `kill` / `cleanUp` / `forceStop` 的方法，只记录不拦截，用于确认具体 ROM 的调用点；diag 模式下会打印完整调用栈。

## 安装

1. 安装 APK（[Releases](https://github.com/iambaolong/revivo/releases) 下载）。
2. 在 LSPosed 中启用 **Re:vivo**，作用域只勾 **系统**（`system`，不是 `android`）。
3. 重启设备，让 hook 注入 `system_server`。
4. 打开 App，在 KernelSU / Magisk 中允许其使用 root。
5. 勾选需要保护的应用（勾选后 600ms 自动保存，提示「已保存」）。

升级模块后 LSPosed 一般会提示需要重启，重启后新逻辑才生效。

## 配置文件

| 路径 | 说明 |
| --- | --- |
| `/data/misc/keepnotif/enabled.txt` | 勾选的应用，一行一个包名；文件不存在 = 不干预任何应用 |
| `/data/misc/keepnotif/events.log` | 决策日志（KEEP / KILL_BG / PASS / SKIP 等），追加写入 |
| `/data/misc/keepnotif/diag` | 调试开关：文件存在时**只记录不拦截**；调试完务必删除 |

文件权限为 `system:system 644`，由 App 通过 `su` 写入。

## 调试方法

### 1. 确认模块是否注入成功

```sh
adb logcat -s KeepNotif
```

或直接看事件日志的开头，应能看到生命周期记录：

```sh
su -c 'head -n 20 /data/misc/keepnotif/events.log'
```

```
onModuleLoaded
onSystemServerStarting
notif tracker: enqueue=4 cancel=6
diag ready: forceStopPackage=3 forceStopPackageLocked=1
config loaded: 1 app(s) selected
```

如果完全没有 `onSystemServerStarting`：检查 LSPosed 里作用域是否勾了「系统」、模块是否启用、是否重启过。

### 2. 查看实时决策日志

```sh
su -c 'tail -n 100 /data/misc/keepnotif/events.log'
```

常见记录：

| 日志 | 含义 |
| --- | --- |
| `KEEP fgs pkg=... fgs=1` | 有前台服务，已跳过强停 |
| `KILL_BG pkg=... notif=2 src=live lists=3 recs=12 sbn=12` | 有 2 条通知，只杀后台进程 |
| `KILL_BG ... src=unknown scan-failed=ConcurrentModificationException` | 通知列表读失败，保守处理 |
| `PASS pkg=... notif=0` | 无通知，走原厂 |
| `SKIP locked pkg=...` | QQ / 微信，模块不介入 |
| `config loaded: N app(s) selected` | 勾选列表已刷新 |
| 完全没有记录 | 应用不在 vivo 的 force-stop 路径上，或未勾选 |

按包名过滤：

```sh
su -c 'grep "pkg=com.example.app" /data/misc/keepnotif/events.log | tail -n 30'
```

### 3. diag 模式：只观察不拦截

需要确认某个应用划卡时到底走了哪条路径时：

```sh
# 开启
su -c 'touch /data/misc/keepnotif/diag'

# 复现：划掉目标应用的任务卡

# 查看详细调用栈
su -c 'grep DIAG /data/misc/keepnotif/events.log | tail -n 80'

# 关闭（必须执行，否则模块一直不拦截）
su -c 'rm /data/misc/keepnotif/diag'
```

diag 文件存在期间，模块对所有应用只记录不拦截，切勿长期保留。

### 4. 确认通知归属包名

怀疑某条通知不是应用自己发的（例如 vivoPush 代发），可以查它的归属：

```sh
adb shell dumpsys notification --noredact | grep -E "VPush|pkg=" | head -n 40
```

只要记录里的 `pkg=` 是应用自己的包名，模块就能统计到。若某条通知的 `pkg=` 是推送服务本身，模块无法从应用侧干预。

### 5. 检查勾选列表

```sh
su -c 'cat /data/misc/keepnotif/enabled.txt'
su -c 'ls -l /data/misc/keepnotif/'
```

### 6. 崩溃与异常

```sh
adb logcat -b crash -d
adb logcat -s KeepNotif AndroidRuntime
```

## 常见问题

**Q：划卡后日志没有任何记录？**
A：三种可能——应用没勾选；应用在 vivo「允许后台运行」或系统白名单里，根本不走 `forceStopPackage`；作用域没勾「系统」/ 没重启导致 hook 没装上。先确认日志里有 `onSystemServerStarting`。

**Q：日志里是 `PASS`，但通知还是被清了？**
A：说明模块认为当时没有通知（`notif=0`）。检查是否存在 diag 遗留、通知是否属于别的包（如推送服务），必要时用 `dumpsys notification` 核对。

**Q：勾选后没立刻生效？**
A：配置由界面通过 root 写入，600ms 防抖保存；保存失败会提示 root 未授权。确认 KernelSU / Magisk 里已允许本应用使用 root。

**Q：划卡后应用还是被杀？**
A：KILL_BG 本来就会回收后台进程，只是保留通知和数据；这是预期行为，不是强停。

**Q：QQ / 微信为什么勾不上？**
A：系统底层白名单接管了它们，划卡不经过 `forceStopPackage`，模块即便介入也没有意义，因此锁定。

## 构建

需要 JDK 17。

```bash
./gradlew assembleDebug
```

- AGP 9.5.3 / Gradle 9.9.2（wrapper 已指向腾讯云镜像）
- compileSdk / targetSdk 37，minSdk 26
- 产物：`app/build/outputs/apk/debug/app-debug.apk`

安装到设备（root）：

```bash
adb push app/build/outputs/apk/debug/app-debug.apk /data/local/tmp/keepnotif.apk
adb shell "su -c 'pm install -r -t /data/local/tmp/keepnotif.apk'"
```

## 目录结构

```
app/src/main/java/com/keepnotif/
├── hook/MainHook.java      # system_server 侧：拦截 forceStopPackage、读通知状态、决策
└── ui/                     # 配置界面（Material 3）
    ├── MainActivity.java   # 列表、搜索、勾选、防抖保存
    ├── AppAdapter.java     # 应用列表适配器（DiffUtil）
    ├── AppEntry.java
    └── ConfigStore.java    # 通过 su 读写 enabled.txt
app/src/main/resources/META-INF/xposed/
├── java_init.list          # 模块入口类
├── module.prop             # 模块元信息与 API 版本
└── scope.list              # 作用域：system
```

## 卸载 / 回滚

1. 在 LSPosed 中停用模块并重启，系统即恢复原厂行为。
2. 彻底清理配置与日志：`su -c 'rm -rf /data/misc/keepnotif'`。

## 版本历史

- **v0.4.0** —— 首个公开版本：勾选制、Material 3 界面、KEEP / KILL_BG / PASS 三档策略、QQ 微信锁定、实时通知队列判读。

## 许可

[MIT](LICENSE) © 2026 iambaolong
