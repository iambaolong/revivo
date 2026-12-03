package com.keepnotif.ui;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 配置存储：/data/misc/keepnotif 下两个文本文件，一行一个包名。
 *   enabled.txt    —— 勾选的应用（划卡保护）
 *   aggressive.txt —— 勾选应用里标记「激进」的子集（忽略前台服务通知）
 *
 * 该文件由 system_server 读取（hook 侧），普通 App 无权直接写，因此通过 su 写入。
 * KernelSU 里给 KeepNotif 授权一次后，后续保存不会再弹窗。
 */
final class ConfigStore {

    static final String DIR = "/data/misc/keepnotif";
    static final String FILE = DIR + "/enabled.txt";
    static final String AGGRESSIVE_FILE = DIR + "/aggressive.txt";

    private ConfigStore() {
    }

    /** 是否已获得 root（能执行 su）。 */
    static boolean canWrite(Context ctx) {
        return su("id").code == 0;
    }

    static Set<String> read(Context ctx) {
        return readFile(ctx, FILE);
    }

    static Set<String> readAggressive(Context ctx) {
        return readFile(ctx, AGGRESSIVE_FILE);
    }

    private static Set<String> readFile(Context ctx, String file) {
        Set<String> out = new LinkedHashSet<>();
        Result r = su("cat " + file + " 2>/dev/null");
        if (!r.ok()) return out;
        for (String line : r.out.split("\n")) {
            String p = line.trim();
            if (!p.isEmpty() && !p.startsWith("#")) out.add(p);
        }
        return out;
    }

    static boolean write(Context ctx, Collection<String> packages, Collection<String> aggressive) {
        StringBuilder sb = new StringBuilder();
        sb.append("mkdir -p ").append(DIR).append("; ");
        appendWrite(sb, FILE, packages);
        appendWrite(sb, AGGRESSIVE_FILE, aggressive);
        sb.append("chmod 644 ").append(FILE).append(' ').append(AGGRESSIVE_FILE).append("; ");
        sb.append("chown system:system ").append(FILE).append(' ').append(AGGRESSIVE_FILE)
                .append(" 2>/dev/null");
        return su(sb.toString()).ok();
    }

    private static void appendWrite(StringBuilder sb, String file, Collection<String> packages) {
        if (packages.isEmpty()) {
            sb.append(": > ").append(file);
        } else {
            // 包名只含 [a-zA-Z0-9._]，不会被 shell 解释
            sb.append("printf '%s\\n'");
            for (String p : packages) sb.append(' ').append(p);
            sb.append(" > ").append(file);
        }
        sb.append("; ");
    }

    // ───────────────────────── su ─────────────────────────

    static final class Result {
        final int code;
        final String out;

        Result(int code, String out) {
            this.code = code;
            this.out = out;
        }

        boolean ok() {
            return code == 0;
        }
    }

    /** 执行 su 脚本；日志页也复用这条通道读取 /data/misc/keepnotif。 */
    static Result su(String script) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", script).redirectErrorStream(true).start();
            InputStream in = p.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] tmp = new byte[4096];
            int n;
            while ((n = in.read(tmp)) > 0) buf.write(tmp, 0, n);
            int code = p.waitFor();
            return new Result(code, new String(buf.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new Result(-1, String.valueOf(t));
        } finally {
            if (p != null) p.destroy();
        }
    }
}
