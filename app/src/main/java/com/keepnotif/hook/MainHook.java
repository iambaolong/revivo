package com.keepnotif.hook;

import android.app.Notification;
import android.os.Binder;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * KeepNotif —— 划卡不滥用 force-stop（Modern Xposed API 版）
 *
 * 作用域：system_server（module.prop / scope.list 中写作 system）。
 * 入口：META-INF/xposed/java_init.list；配置：META-INF/xposed/module.prop。
 *
 * 划卡（reason 含 cleaner）时的策略，全部自动判断，无需手工名单：
 *   1. 该包有前台服务（通知带 FLAG_FOREGROUND_SERVICE）→ 跳过强停，进程保住；
 *      原生 Android 对这类进程同样豁免，等同于不打断音乐/VPN/通话。
 *   2. 该包有活跃通知 → 只杀后台进程（AMS killBackgroundProcesses），通知保留。
 *   3. 以上都没有 → 放行，走厂商原有 force-stop，零额外开销。
 *      但若通知列表读取失败（判据不可信），保守走第 2 档，宁可多重启一次也不丢通知。
 *      判断依据与扫描统计会写进事件日志（src=live / src=unknown、lists/recs/sbn）。
 *
 * 调试开关：/data/misc/keepnotif/diag 文件存在 = 只记录不拦截（抓调用栈用）。
 */
public final class MainHook extends XposedModule {

    private static final String TAG = "KeepNotif";
    private static final String CFG_DIR = "/data/misc/keepnotif";
    private static final String DIAG_FILE = CFG_DIR + "/diag";
    /** 用户勾选的应用，一行一个包名；文件不存在 = 一个都不管。 */
    private static final String ENABLED_FILE = CFG_DIR + "/enabled.txt";
    /** 事件日志上限：超过后轮转为 events.log.1，避免长期使用无限增长。 */
    private static final long MAX_LOG_BYTES = 256 * 1024;
    private static final Object LOG_LOCK = new Object();

    /** 系统已有底层白名单的应用：hook 不介入，勾选界面里也锁死。 */
    private static final Set<String> LOCKED_PACKAGES = new HashSet<>();

    static {
        LOCKED_PACKAGES.add("com.tencent.mobileqq");
        LOCKED_PACKAGES.add("com.tencent.mm");
    }

    /** 合法强停来源（安装/卸载/清数据/备份等），命中调用栈时不拦截。 */
    private static final String[] ALLOWED_STACK = {
            "com.android.server.pm",
            "com.android.server.backup",
            "com.android.server.storage",
    };

    private final AtomicBoolean installed = new AtomicBoolean();

    /** 用户勾选的应用集合（按 enabled.txt 的修改时间懒加载）。 */
    private volatile Set<String> enabled = Collections.emptySet();
    private long enabledStamp = Long.MIN_VALUE;

    /** 通知服务实例，用于读取其实时通知列表（首选判据）。 */
    private volatile Object nmsRef;
    /** 包名 → 当前活跃通知条数（仅在实时列表不可读时兜底）。 */
    private final Map<String, Integer> notifCount = new ConcurrentHashMap<>();
    /** 包名 → 带前台服务标记的通知条数（兜底）。 */
    private final Map<String, Integer> fgsCount = new ConcurrentHashMap<>();

    // ───────────────────────── 生命周期 ─────────────────────────

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        trace("onModuleLoaded");
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        trace("onSystemServerStarting");
        installHooks(param.getClassLoader(), "onSystemServerStarting");
    }

    /** 兜底：万一 Vector 实现把 system_server 的首个包也走 onPackageLoaded。 */
    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!"android".equals(param.getPackageName())) return;
        trace("onPackageLoaded(android)");
        installHooks(param.getDefaultClassLoader(), "onPackageLoaded(android)");
    }

    private void installHooks(ClassLoader cl, String source) {
        if (!installed.compareAndSet(false, true)) return;
        try {
            Class<?> ams = Class.forName("com.android.server.am.ActivityManagerService", false, cl);

            int n = hookAll(ams, "forceStopPackage", chain -> {
                String pkg = firstString(chain.getArgs());
                List<Object> args = chain.getArgs();
                String reason = argString(args, 3);
                int userId = argInt(args, 1);

                if (diagOn()) {
                    record("DIAG forceStopPackage pkg=" + pkg
                            + " sig=" + chain.getExecutable()
                            + " args=" + describe(args)
                            + " uid=" + Binder.getCallingUid() + "\n"
                            + Log.getStackTraceString(new Throwable()));
                    return chain.proceed();
                }

                if (pkg == null) return chain.proceed();

                // 只有用户勾选的应用才进入本模块的逻辑，其余一律不干涉
                if (!enabledApps().contains(pkg)) return chain.proceed();
                if (LOCKED_PACKAGES.contains(pkg)) {
                    record("SKIP locked pkg=" + pkg + " reason=" + reason);
                    return chain.proceed();
                }

                String stack = Log.getStackTraceString(new Throwable());
                if (!isCleanPath(reason, stack)) return chain.proceed();
                if (allowedCaller(stack)) {
                    record("pass forceStopPackage pkg=" + pkg + " (system path, reason=" + reason + ")");
                    return chain.proceed();
                }

                NotifState st = notifState(pkg);

                if (st.fgs > 0) {
                    // 有前台服务：与原生的「移除任务不打断服务」一致，整个强停跳过
                    record("KEEP fgs pkg=" + pkg + " reason=" + reason
                            + " fgs=" + st.fgs + " " + st.diag + " uid=" + Binder.getCallingUid());
                    return null;
                }

                if (st.known && st.total == 0) {
                    record("PASS pkg=" + pkg + " reason=" + reason + " " + st.diag);
                    return chain.proceed();
                }

                // 有通知，或状态读不到（保守选择「杀进程留通知」，宁可多重启也不丢通知）
                record("KILL_BG pkg=" + pkg + " reason=" + reason + " notif=" + st.total
                        + " src=" + (st.known ? "live" : "unknown") + " " + st.diag
                        + " uid=" + Binder.getCallingUid());
                killBackground(pkg, userId);
                return null;
            });

            if (n == 0) {
                StringBuilder sb = new StringBuilder("forceStopPackage not found in AMS; candidates:");
                for (Method m : ams.getDeclaredMethods()) {
                    if (m.getName().toLowerCase().contains("forcestop")) {
                        sb.append(' ').append(m.getName());
                    }
                }
                log(Log.WARN, TAG, sb.toString());
            }

            // ── 通知跟踪：同时得到「有通知」与「有前台服务」两个判据 ──
            Class<?> nms = tryLoad(cl, "com.android.server.notification.NotificationManagerService");
            int ne = 0, nc = 0;
            if (nms != null) {
                ne += hookAll(nms, "enqueueNotificationInternal",
                        chain -> {
                            if (nmsRef == null) {
                                Object self = chain.getThisObject();
                                if (self != null) nmsRef = self;
                            }
                            onEnqueue(chain.getArgs());
                            return chain.proceed();
                        });
                nc += hookAll(nms, "cancelNotificationInternal",
                        chain -> { onCancel(chain.getArgs()); return chain.proceed(); });
                nc += hookAll(nms, "cancelNotification",
                        chain -> { onCancel(chain.getArgs()); return chain.proceed(); });
                nc += hookAll(nms, "cancelAllNotifications",
                        chain -> { onCancelAll(chain.getArgs()); return chain.proceed(); });
            }
            record("notif tracker: enqueue=" + ne + " cancel=" + nc);
            if (ne == 0) {
                // 跟踪不可用：退化为「全部跳过强停」，宁多保不误杀
                record("WARN notif tracker unavailable, fallback = keep process");
            }

            // 旁路观察：只记录，永不拦截
            hookAll(ams, "killApplication", chain -> {
                if (diagOn()) {
                    record("DIAG killApplication pkg=" + firstString(chain.getArgs())
                            + " uid=" + Binder.getCallingUid() + "\n"
                            + Log.getStackTraceString(new Throwable()));
                }
                return chain.proceed();
            });
            hookAll(ams, "killBackgroundProcesses", chain -> {
                if (diagOn()) {
                    record("DIAG killBackgroundProcesses pkg="
                            + firstString(chain.getArgs()) + " uid=" + Binder.getCallingUid());
                }
                return chain.proceed();
            });

            // 旁路观察：locked 路径（vivo 若沿用内部 locked 实现会走这里），只记录
            int nl = hookAll(ams, "forceStopPackageLocked", chain -> {
                if (diagOn()) {
                    record("DIAG forceStopPackageLocked pkg=" + firstString(chain.getArgs())
                            + " args=" + describe(chain.getArgs())
                            + " uid=" + Binder.getCallingUid() + "\n"
                            + Log.getStackTraceString(new Throwable()));
                }
                return chain.proceed();
            });
            record("diag ready: forceStopPackage=" + n + " forceStopPackageLocked=" + nl);

            // ── 探针：枚举厂商实际调用点 ──
            Class<?> atms = tryLoad(cl, "com.android.server.wm.ActivityTaskManagerService");
            probe(ams, "AMS");
            probe(atms, "ATMS");

            String[] amsNames = {"cleanUpRemovedTaskLocked", "killProcessesForRemovedTask",
                    "cleanUpApplicationRecordLocked", "finishForceStopPackageLocked", "removeTask"};
            String[] atmsNames = {"removeTask", "removeTaskInternal", "removeRecentTasksForUser"};
            StringBuilder probes = new StringBuilder("probe hooks:");
            for (String s : amsNames) probes.append(' ').append(s).append('=').append(hookDiag(ams, s));
            for (String s : atmsNames) probes.append(' ').append(s).append('=').append(hookDiag(atms, s));
            record(probes.toString());

            log(Log.INFO, TAG, "hooks installed via " + source + ", forceStopPackage overloads=" + n);
            trace("installed via " + source + " overloads=" + n);
        } catch (Throwable t) {
            installed.set(false);
            log(Log.ERROR, TAG, "install failed via " + source, t);
            trace("install failed via " + source + ": " + t);
        }
    }

    // ───────────────────────── 通知跟踪 ─────────────────────────

    /** 入队：累计通知条数；带前台服务标记的额外计数。 */
    private void onEnqueue(List<Object> args) {
        try {
            String pkg = packageOf(args);
            if (pkg == null) return;
            Notification notif = null;
            for (Object o : args) {
                if (o instanceof Notification) {
                    notif = (Notification) o;
                    break;
                }
            }
            notifCount.merge(pkg, 1, Integer::sum);
            if (notif != null && (notif.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) {
                fgsCount.merge(pkg, 1, Integer::sum);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 单条取消：减一；通知全部消失时同时清掉前台服务标记。 */
    private void onCancel(List<Object> args) {
        try {
            String pkg = packageOf(args);
            if (pkg == null) return;
            Integer left = notifCount.compute(pkg, (k, v) -> v == null || v <= 1 ? null : v - 1);
            if (left == null) fgsCount.remove(pkg);
        } catch (Throwable ignored) {
        }
    }

    /** 全清：直接归零。 */
    private void onCancelAll(List<Object> args) {
        try {
            String pkg = packageOf(args);
            if (pkg == null) return;
            notifCount.remove(pkg);
            fgsCount.remove(pkg);
        } catch (Throwable ignored) {
        }
    }

    /** 取通知相关方法的包名参数：优先第一个参数，其次第一个形如包名的字符串。 */
    private static String packageOf(List<Object> args) {
        if (args.isEmpty()) return null;
        Object first = args.get(0);
        if (first instanceof String && !((String) first).isEmpty()) return (String) first;
        for (Object o : args) {
            if (o instanceof String) {
                String s = (String) o;
                if (s.indexOf('.') > 0 && s.length() < 200) return s;
            }
        }
        return null;
    }

    private static int count(Map<String, Integer> map, String pkg) {
        Integer v = map.get(pkg);
        return v == null ? 0 : v;
    }

    /** 一次通知列表快照的判读结果。 */
    private static final class NotifState {
        /** true = 成功读到实时列表；false = 读取失败，只能用计数兜底。 */
        final boolean known;
        final int total;
        final int fgs;
        final String diag;

        NotifState(boolean known, int total, int fgs, String diag) {
            this.known = known;
            this.total = total;
            this.fgs = fgs;
            this.diag = diag;
        }
    }

    /**
     * 读一次通知服务的实时列表，统计该包的通知条数与前台服务通知条数。
     * 列表可能正被系统线程修改，遇到并发修改会重试；仍失败则标记 known=false，
     * 由调用方走保守分支（杀进程留通知）。
     */
    private NotifState notifState(String pkg) {
        Object nms = nmsRef;
        Throwable last = null;
        if (nms != null) {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    Map<String, int[]> counts = new HashMap<>();
                    int lists = 0;
                    int recs = 0;
                    int sbns = 0;
                    for (Field f : nms.getClass().getDeclaredFields()) {
                        if (!Collection.class.isAssignableFrom(f.getType())) continue;
                        f.setAccessible(true);
                        Object v = f.get(nms);
                        if (!(v instanceof Collection)) continue;
                        lists++;
                        for (Object rec : ((Collection<?>) v).toArray()) {
                            if (rec == null) continue;
                            recs++;
                            StatusBarNotification sbn = sbnOf(rec);
                            if (sbn == null) continue;
                            sbns++;
                            int[] c = counts.get(sbn.getPackageName());
                            if (c == null) {
                                c = new int[2];
                                counts.put(sbn.getPackageName(), c);
                            }
                            c[0]++;
                            if ((sbn.getNotification().flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) {
                                c[1]++;
                            }
                        }
                    }
                    int[] c = counts.get(pkg);
                    return new NotifState(true, c == null ? 0 : c[0], c == null ? 0 : c[1],
                            "lists=" + lists + " recs=" + recs + " sbn=" + sbns);
                } catch (Throwable t) {
                    last = t;
                    try {
                        Thread.sleep(2);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }
        return new NotifState(false, count(notifCount, pkg), count(fgsCount, pkg),
                "scan-failed=" + (last == null ? "no-instance" : last.getClass().getSimpleName()));
    }

    /** 通知记录对象里取 StatusBarNotification。 */
    private static StatusBarNotification sbnOf(Object rec) {
        try {
            for (Field f : rec.getClass().getDeclaredFields()) {
                if (f.getType() != StatusBarNotification.class) continue;
                f.setAccessible(true);
                Object v = f.get(rec);
                if (v instanceof StatusBarNotification) return (StatusBarNotification) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ───────────────────────── 进程处理 ─────────────────────────

    /**
     * 只杀后台进程：复用 AMS 的 killBackgroundProcesses。
     * 语义与 `am kill` 相同——不写 stopped、不清通知，服务会被标记为可重启。
     * 失败时不做任何事（进程存活，属于安全失败）。
     */
    private void killBackground(String pkg, int userId) {
        try {
            Object am = Class.forName("android.app.ActivityManager")
                    .getMethod("getService").invoke(null);
            if (am == null) return;
            for (Method m : am.getClass().getMethods()) {
                if (!"killBackgroundProcesses".equals(m.getName())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == String.class && p[1] == int.class) {
                    m.invoke(am, pkg, userId);
                    return;
                }
            }
            record("killBackground: no suitable method for " + pkg);
        } catch (Throwable t) {
            record("killBackground failed pkg=" + pkg + ": " + t);
        }
    }

    /** 生命周期探针：同时写 logcat 和事件文件，用于确认框架是否真的调起了本模块。 */
    private static void trace(String event) {
        try {
            Log.i(TAG, "trace: " + event);
        } catch (Throwable ignored) {
        }
        appendEvent(event);
    }

    /** 运行期记录（拦截/放行/诊断），统一落到事件文件，便于 adb 直接读取。 */
    private void record(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
        log(Log.INFO, TAG, msg);
        appendEvent(msg);
    }

    private static void appendEvent(String msg) {
        synchronized (LOG_LOCK) {
            try {
                File dir = new File(CFG_DIR);
                if (!dir.exists()) dir.mkdirs();
                File log = new File(dir, "events.log");
                // 超过上限就轮转：events.log → events.log.1（旧文件被覆盖），
                // 磁盘占用稳定在 2 个文件以内
                if (log.length() > MAX_LOG_BYTES) {
                    File old = new File(dir, "events.log.1");
                    if (old.exists() && !old.delete()) {
                        // 删不掉就放弃轮转，继续追加，宁可大也不丢日志
                    } else if (!log.renameTo(old)) {
                        // 同上
                    }
                }
                try (FileOutputStream fos = new FileOutputStream(log, true)) {
                    fos.write((System.currentTimeMillis() + " " + msg + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ───────────────────────── 配置 ─────────────────────────

    private boolean diagOn() {
        try {
            return new File(DIAG_FILE).exists();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 勾选列表（缓存）。配置文件由界面通过 root 写入，这里按修改时间+长度判断是否重读，
     * 所以改完立即生效，无需重启。
     */
    private Set<String> enabledApps() {
        File f = new File(ENABLED_FILE);
        long stamp;
        try {
            stamp = f.lastModified() * 1000 + f.length();
        } catch (Throwable t) {
            return enabled;
        }
        if (stamp == enabledStamp) return enabled;

        HashSet<String> set = new HashSet<>();
        if (f.exists()) {
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    if (LOCKED_PACKAGES.contains(line)) continue;
                    set.add(line);
                }
            } catch (Throwable ignored) {
            }
        }
        enabledStamp = stamp;
        enabled = Collections.unmodifiableSet(set);
        record("config loaded: " + set.size() + " app(s) selected");
        return enabled;
    }

    private boolean allowedCaller(String stack) {
        int uid = Binder.getCallingUid();
        if (uid == 0 || uid == 2000) return true; // root / shell（adb am force-stop）
        for (String s : ALLOWED_STACK) {
            if (stack.contains(s)) return true;
        }
        return false;
    }

    // ───────────────────────── 工具 ─────────────────────────

    private int hookAll(Class<?> clazz, String name, XposedInterface.Hooker hooker) {
        int count = 0;
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.getName().equals(name)) continue;
            try {
                m.setAccessible(true);
                hook(m).intercept(hooker);
                count++;
            } catch (Throwable t) {
                log(Log.ERROR, TAG, "hook failed: " + m, t);
            }
        }
        return count;
    }

    private Class<?> tryLoad(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            record("class not found: " + name);
            return null;
        }
    }

    /** 枚举类里与「移除/清理/杀死/强停」相关的方法，用于确认厂商实际调用点。 */
    private void probe(Class<?> c, String tag) {
        if (c == null) return;
        StringBuilder sb = new StringBuilder("PROBE " + tag + ":");
        try {
            for (Method m : c.getDeclaredMethods()) {
                String n = m.getName().toLowerCase();
                if (n.contains("remove") || n.contains("cleanup") || n.contains("kill")
                        || n.contains("forcestop") || n.contains("stopped") || n.contains("finish")) {
                    sb.append(' ').append(m.getName()).append('/').append(m.getParameterCount());
                }
            }
        } catch (Throwable t) {
            sb.append(" <err ").append(t).append('>');
        }
        record(sb.toString());
    }

    /** 只记录不拦截的探针 hook。 */
    private int hookDiag(Class<?> c, String name) {
        if (c == null) return 0;
        return hookAll(c, name, chain -> {
            if (diagOn()) {
                record("DIAG " + chain.getExecutable()
                        + " args=" + describe(chain.getArgs())
                        + " uid=" + Binder.getCallingUid() + "\n"
                        + Log.getStackTraceString(new Throwable()));
            }
            return chain.proceed();
        });
    }

    /**
     * 是否属于「划卡清理 / 一键清理」路径。
     * vivo RMS 强停时会把 reason 传成 "single-cleaner" / "all-cleaner"，
     * 或在调用栈里出现 VivoAmsImpl.forceStopPackageByRms。
     * 其余来源（设置里手动强停、安装/卸载、系统维护）一律放行。
     */
    private static boolean isCleanPath(String reason, String stack) {
        if (reason != null) {
            String r = reason.toLowerCase();
            if (r.contains("cleaner") || r.contains("clean")) return true;
        }
        return stack.contains("forceStopPackageByRms") || stack.contains("RMAms");
    }

    private static String argString(List<Object> args, int idx) {
        if (idx < 0 || idx >= args.size()) return null;
        Object o = args.get(idx);
        return o instanceof String ? (String) o : null;
    }

    private static int argInt(List<Object> args, int idx) {
        if (idx < 0 || idx >= args.size()) return 0;
        Object o = args.get(idx);
        return o instanceof Integer ? (Integer) o : 0;
    }

    private static String firstString(List<Object> args) {
        for (Object o : args) {
            if (o instanceof String) return (String) o;
        }
        return null;
    }

    /** 把参数列表压成一行（只保留字符串/数字/布尔，避免刷出巨大对象）。 */
    private static String describe(List<Object> args) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) sb.append(',');
            Object o = args.get(i);
            if (o == null) sb.append("null");
            else if (o instanceof String || o instanceof Number || o instanceof Boolean) sb.append(o);
            else sb.append(o.getClass().getSimpleName());
        }
        return sb.append(']').toString();
    }
}
