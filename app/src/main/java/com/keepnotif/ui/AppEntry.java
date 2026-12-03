package com.keepnotif.ui;

import android.graphics.drawable.Drawable;

/** 列表中一个可配置的应用。 */
final class AppEntry {
    final String pkg;
    final String label;
    final Drawable icon;
    /** 系统底层白名单应用（QQ/微信），勾选被锁死。 */
    final boolean locked;
    /** 已勾选：划卡时由模块接管。 */
    final boolean selected;
    /**
     * false = A 模式：有前台服务就跳过强停；
     * true  = B 模式：一律强停，随后静默重发通知快照。
     */
    final boolean modeB;

    AppEntry(String pkg, String label, Drawable icon, boolean locked,
             boolean selected, boolean modeB) {
        this.pkg = pkg;
        this.label = label;
        this.icon = icon;
        this.locked = locked;
        this.selected = selected;
        this.modeB = selected && modeB;
    }

    AppEntry withSelected(boolean value) {
        return new AppEntry(pkg, label, icon, locked, value, value && modeB);
    }

    AppEntry withModeB(boolean value) {
        return new AppEntry(pkg, label, icon, locked, selected, value);
    }
}
