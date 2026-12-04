package com.keepnotif.hook;

import android.app.Notification;
import android.os.Binder;
import android.os.SystemClock;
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
 * Re:vivo —— 划卡不滥用 force-stop（Modern Xposed API 版）
 *
 * 作用域：system_server（module.prop / scope.list 中写作 system）。
 * 入口：META-INF/xposed/java_init.list；配置：META-INF/xposed/module.prop。
 *
 * 只处理 /data/misc/keepnotif/enabled.txt 里勾选的应用，其余一律放行原厂逻辑。
 * 划卡（reason 含 cleaner）时按每个应用选择的模式处理：
 *
 *   A 模式（mode_b.txt 里没有这个包，默认）：
 *     1. 有前台服务（通知带 FLAG_FOREGROUND_SERVICE）→ 跳过强停，进程保住。
 *        VPN、音乐播放器、下载器等靠前台服务存活的应用不会被划卡打断。
 *     2. 没有前台服务 → 放行，走厂商原有 force-stop，零额外开销。
 *
 *   B 模式（mode_b.txt 里有这个包）：
 *     1. 放行 force-stop，让应用被正常清掉；
 *     2. 强停期间拦下系统的 cancelAllNotifications*，通知原样保留
 *        （内容、时间戳、通知渠道都是原始的，不做任何重发）。
 *
 *   A 模式在通知列表读取失败（判据不可信）时保守跳过强停，宁可多保留也不误杀。
 *   判断依据与扫描统计会写进事件日志（src=live / src=unknown、lists/recs/sbn）。
 *
 * 调试开关：/data/misc/keepnotif/diag 文件存在 = 只记录不拦截（抓调用栈用），
 * 状态缓存 5 秒，创建或删除后最多 5 秒生效；用完务必删除。
 */
public final class MainHook extends XposedModule {

    private static final String TAG = "KeepNotif";
    private static final String CFG_DIR = "/data/misc/keepnotif";
    private static final String DIAG_FILE = CFG_DIR + "/diag";
    /** 用户勾选的应用，一行一个包名；文件不存在 = 一个都不管。 */
    private static final String ENABLED_FILE = CFG_DIR + "/enabled.txt";
    /** B 模式名单：勾选应用里被标记 B 的子集，一行一个包名。 */
    private static final String MODE_B_FILE = CFG_DIR + "/mode_b.txt";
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

    /** B 模式名单（按 mode_b.txt 的修改时间懒加载）。 */
    private volatile Set<String> modeB = Collections.emptySet();
    private long modeBStamp = Long.MIN_VALUE;

    /** 通知服务实例，用于读取实时列表里的前台服务标记。 */
    private volatile Object nmsRef;
    /** pkg → 保护窗口截止时间：B 模式强停后一段时间内，该包的取消通知一律拦下（覆盖异步取消）。 */
    private final Map<String, Long> keepWindow = new ConcurrentHashMap<>();
    /** B 模式保护窗口长度：强停时系统清通知可能异步执行，留足余量。 */
    private static final long KEEP_WINDOW_MS = 3000;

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

                if (modeBApps().contains(pkg)) {
                    // B 模式：放行强停，靠 cancelAllNotifications* 钩子把通知原样留住
                    record("B pkg=" + pkg + " reason=" + reason);
                    keepWindow.put(pkg, SystemClock.uptimeMillis() + KEEP_WINDOW_MS);
                    return chain.proceed();
                }

                NotifState st = notifState(pkg);

                if (st.fgs > 0) {
                    // A 模式：有前台服务就跳过强停，VPN / 播放器 / 下载器不会被划卡打断
                    record("KEEP pkg=" + pkg + " reason=" + reason
                            + " fgs=" + st.fgs + " src=" + (st.known ? "live" : "unknown")
                            + " " + st.diag + " uid=" + Binder.getCallingUid());
                    return null;
                }

                // 判据不可信时不冒险：宁可多保留一次，也不误杀靠前台服务存活的应用
                if (!st.known) {
                    record("KEEP pkg=" + pkg + " reason=" + reason
                            + " fgs=? src=unknown " + st.diag
                            + " uid=" + Binder.getCallingUid());
                    return null;
                }

                // 没有前台服务：交回厂商原有逻辑，不做任何干预
                record("PASS pkg=" + pkg + " reason=" + reason + " fgs=0 " + st.diag);
                return chain.proceed();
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

            // ── enqueue：拿到通知服务实例，用来扫描实时列表里的前台服务标记 ──
            Class<?> nms = tryLoad(cl, "com.android.server.notification.NotificationManagerService");
            int ne = 0;
            int nc = 0;
            if (nms != null) {
                ne += hookAll(nms, "enqueueNotificationInternal", chain -> {
                    if (nmsRef == null) {
                        Object self = chain.getThisObject();
                        if (self != null) nmsRef = self;
                    }
                    return chain.proceed();
                });

                // ── cancelAllNotifications*：B 模式强停期间拦下系统清通知的动作，让通知原样保留 ──
                // 反编译确认（vivo X200 Pro mini / services.jar）：强停并不由 AMS 直接清通知，
                // 而是 PackageManager 发 PACKAGE_RESTARTED 广播，NMS 收到后调
                // cancelAllNotificationsInt(MY_UID, MY_PID, pkg, null, 0, 0, userId, reason, 2)。
                // 该方法内部再 post 到 mHandler 执行 cancelAllNotificationsByListLocked，
                // 所以按前缀拦下 Int / ByListLocked 任一重载都能阻止删除；公有
                // cancelAllNotifications 很少被系统内部调用，不能只挂它。
                nc += hookAllPrefix(nms, "cancelAllNotifications", chain -> {
                    List<Object> args = chain.getArgs();
                    if (diagOn()) {
                        record("DIAG " + chain.getExecutable() + " args=" + describe(args)
                                + " uid=" + Binder.getCallingUid() + "\n"
                                + Log.getStackTraceString(new Throwable()));
                        return chain.proceed();
                    }
                    String pkg = keptPkg(args);
                    if (pkg == null) return chain.proceed();
                    // 拦完这一次就把窗口关掉：强停的取消只来一次，之后用户手动划掉通知应正常工作
                    keepWindow.remove(pkg);
                    record("KEEP-CANCEL pkg=" + pkg + " sig=" + chain.getExecutable().getName()
                            + " (notifications kept)");
                    return null; // 阻止取消，通知原样留在通知栏
                });
            }
            record("notif service probe: enqueue=" + ne + " cancel=" + nc);
            if (ne == 0) {
                // 拿不到实例就无法判断前台服务，所有勾选应用都会保守跳过强停
                record("WARN nms instance unavailable, all selected apps will be kept");
            }

            record("hooks installed: forceStopPackage=" + n + " via " + source);
        } catch (Throwable t) {
            installed.set(false);
            log(Log.ERROR, TAG, "install failed via " + source, t);
            trace("install failed via " + source + ": " + t);
        }
    }

    // ───────────────────────── 通知列表判定 ─────────────────────────

    /** 一次通知列表扫描的判读结果。 */
    private static final class NotifState {
        /** true = 成功读到实时列表；false = 读取失败，判据不可信。 */
        final boolean known;
        /** 带 FLAG_FOREGROUND_SERVICE 的通知条数。 */
        final int fgs;
        final String diag;

        NotifState(boolean known, int fgs, String diag) {
            this.known = known;
            this.fgs = fgs;
            this.diag = diag;
        }
    }

    /**
     * 读一次通知服务的实时列表，统计该包的前台服务通知条数。
     * 列表可能正被系统线程修改，遇到并发修改会重试；仍失败则标记 known=false。
     */
    private NotifState notifState(String pkg) {
        Object nms = nmsRef;
        Throwable last = null;
        if (nms != null) {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    int fgs = 0;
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
                            if (!pkg.equals(sbn.getPackageName())) continue;
                            if ((sbn.getNotification().flags & Notification.FLAG_FOREGROUND_SERVICE) != 0) {
                                fgs++;
                            }
                        }
                    }
                    return new NotifState(true, fgs,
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
        return new NotifState(false, 0,
                "scan-failed=" + (last == null ? "no-instance" : last.getClass().getSimpleName()));
    }

    // ───────────────────────── 通知记录读取 ─────────────────────────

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

    /** diag 状态缓存有效期：避免每次拦截都 stat 一次文件。 */
    private static final long DIAG_TTL_MS = 5000;
    private volatile long diagStamp = Long.MIN_VALUE;
    private volatile boolean diagCached;

    /**
     * 调试开关：/data/misc/keepnotif/diag 存在 = 只记录不拦截。
     * 结果缓存 5 秒，所以创建/删除该文件后最多 5 秒生效。
     */
    private boolean diagOn() {
        long now = SystemClock.uptimeMillis();
        if (now - diagStamp < DIAG_TTL_MS) return diagCached;
        boolean on;
        try {
            on = new File(DIAG_FILE).exists();
        } catch (Throwable t) {
            on = false;
        }
        diagCached = on;
        diagStamp = now;
        return on;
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

    /** B 模式名单（缓存），指纹规则与 enabled.txt 相同。 */
    private Set<String> modeBApps() {
        File f = new File(MODE_B_FILE);
        long stamp;
        try {
            stamp = f.lastModified() * 1000 + f.length();
        } catch (Throwable t) {
            return modeB;
        }
        if (stamp == modeBStamp) return modeB;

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
        modeBStamp = stamp;
        modeB = Collections.unmodifiableSet(set);
        record("mode B loaded: " + set.size() + " app(s)");
        return modeB;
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
            if (hookOne(m, hooker)) count++;
        }
        return count;
    }

    /** 挂上类里所有名字以 prefix 开头的方法（重载签名随 ROM 变化时用）。 */
    private int hookAllPrefix(Class<?> clazz, String prefix, XposedInterface.Hooker hooker) {
        int count = 0;
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.getName().startsWith(prefix)) continue;
            if (hookOne(m, hooker)) count++;
        }
        return count;
    }

    private boolean hookOne(Method m, XposedInterface.Hooker hooker) {
        try {
            m.setAccessible(true);
            hook(m).intercept(hooker);
            return true;
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hook failed: " + m, t);
            return false;
        }
    }

    /**
     * 从参数里找处于保护窗口内的包名，顺便清掉过期项。
     * 只认窗口内的包，避免影响应用自己取消通知、A 模式、卸载等正常路径。
     */
    private String keptPkg(List<Object> args) {
        long now = SystemClock.uptimeMillis();
        for (Object o : args) {
            if (!(o instanceof String)) continue;
            String s = (String) o;
            Long exp = keepWindow.get(s);
            if (exp == null) continue;
            if (now > exp) {
                keepWindow.remove(s);
                continue;
            }
            return s;
        }
        return null;
    }

    private Class<?> tryLoad(ClassLoader cl, String name) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            record("class not found: " + name);
            return null;
        }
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
