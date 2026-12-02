package com.keepnotif.ui;

import android.graphics.drawable.Drawable;

/** 列表中一个可配置的应用。 */
final class AppEntry {
    final String pkg;
    final String label;
    final Drawable icon;
    /** 系统底层白名单应用（QQ/微信），勾选被锁死。 */
    final boolean locked;
    /** 已勾选：划卡时保护通知。 */
    final boolean selected;
    /** 激进：已勾选且忽略前台服务通知，划卡时只杀后台进程。 */
    final boolean aggressive;

    AppEntry(String pkg, String label, Drawable icon, boolean locked,
             boolean selected, boolean aggressive) {
        this.pkg = pkg;
        this.label = label;
        this.icon = icon;
        this.locked = locked;
        this.selected = selected;
        this.aggressive = aggressive;
    }

    AppEntry withSelected(boolean value) {
        // 取消勾选时激进标记一并失效，避免列表里留下无意义的选中态
        return new AppEntry(pkg, label, icon, locked, value, value && aggressive);
    }

    AppEntry withAggressive(boolean value) {
        return new AppEntry(pkg, label, icon, locked, selected, selected && value);
    }
}
