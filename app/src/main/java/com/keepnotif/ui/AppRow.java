package com.keepnotif.ui;

/** 列表中的一行：分组标题（A / B / 未勾选 / 白名单）或应用条目。 */
final class AppRow {

    /** 分组标题字符串资源；0 表示这是应用行。 */
    final int headerTitle;
    final int headerHint;
    final int headerCount;
    /** 应用条目；标题行为 null。 */
    final AppEntry entry;

    private AppRow(int headerTitle, int headerHint, int headerCount, AppEntry entry) {
        this.headerTitle = headerTitle;
        this.headerHint = headerHint;
        this.headerCount = headerCount;
        this.entry = entry;
    }

    static AppRow header(int title, int hint, int count) {
        return new AppRow(title, hint, count, null);
    }

    static AppRow app(AppEntry entry) {
        return new AppRow(0, 0, 0, entry);
    }

    boolean isHeader() {
        return entry == null;
    }
}
