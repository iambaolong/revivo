package com.keepnotif.ui;

import android.graphics.drawable.Drawable;

/** 列表中一个可配置的应用。 */
final class AppEntry {
    final String pkg;
    final String label;
    final Drawable icon;
    /** 系统底层白名单应用（QQ/微信），勾选被锁死。 */
    final boolean locked;
    /** 已勾选：划卡时若存在前台服务则跳过强停。 */
    final boolean selected;

    AppEntry(String pkg, String label, Drawable icon, boolean locked, boolean selected) {
        this.pkg = pkg;
        this.label = label;
        this.icon = icon;
        this.locked = locked;
        this.selected = selected;
    }

    AppEntry withSelected(boolean value) {
        return new AppEntry(pkg, label, icon, locked, value);
    }
}
