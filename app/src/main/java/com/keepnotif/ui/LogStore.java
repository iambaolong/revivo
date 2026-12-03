package com.keepnotif.ui;

import android.content.Context;

import java.util.ArrayList;
import java.util.List;

/**
 * 读取 hook 侧的事件日志：/data/misc/keepnotif/events.log 及其轮转文件 events.log.1。
 * 两个文件属主都是 system，普通 App 只能通过 su 读取。
 */
final class LogStore {

    static final String DIR = "/data/misc/keepnotif";
    static final String FILE = DIR + "/events.log";
    static final String OLD_FILE = DIR + "/events.log.1";

    /** 一次最多读这么多行，避免长期运行后日志过大占满内存。 */
    private static final int TAIL_OLD = 1000;
    private static final int TAIL_CUR = 3000;

    private LogStore() {
    }

    /** 一行日志：毫秒时间戳 + 正文（时间戳为 0 表示该行没有前缀）。 */
    static final class Line {
        final long ts;
        final String msg;

        Line(long ts, String msg) {
            this.ts = ts;
            this.msg = msg;
        }
    }

    static final class Snapshot {
        final List<Line> lines;
        /** su 是否可用；false 时 lines 为空，界面提示去授权 root。 */
        final boolean root;
        /** su 执行失败时的输出，正常为 null。 */
        final String error;

        Snapshot(List<Line> lines, boolean root, String error) {
            this.lines = lines;
            this.root = root;
            this.error = error;
        }
    }

    static Snapshot read(Context ctx) {
        List<Line> out = new ArrayList<>();
        if (!ConfigStore.canWrite(ctx)) {
            return new Snapshot(out, false, null);
        }
        // 先读轮转的旧文件再读当前文件，两段拼起来就是时间顺序
        ConfigStore.Result r = ConfigStore.su(
                "tail -n " + TAIL_OLD + " " + OLD_FILE + " 2>/dev/null; "
                        + "tail -n " + TAIL_CUR + " " + FILE + " 2>/dev/null");
        if (!r.ok()) {
            String err = r.out == null ? "" : r.out.trim();
            return new Snapshot(out, true, err.isEmpty() ? null : err);
        }
        for (String raw : r.out.split("\n")) {
            String s = raw.trim();
            if (s.isEmpty()) continue;
            int sp = s.indexOf(' ');
            long ts = 0;
            String msg = s;
            if (sp > 0) {
                try {
                    ts = Long.parseLong(s.substring(0, sp));
                    msg = s.substring(sp + 1);
                } catch (NumberFormatException ignored) {
                    // 没有时间戳的行（例如 su 的报错）原样展示
                }
            }
            out.add(new Line(ts, msg));
        }
        return new Snapshot(out, true, null);
    }

    /** 清空两个日志文件；截断不改变属主，hook 侧可继续追加。 */
    static boolean clear(Context ctx) {
        return ConfigStore.su(": > " + FILE + "; : > " + OLD_FILE).ok();
    }
}
