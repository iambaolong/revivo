package com.keepnotif.ui;

import android.content.Context;
import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.keepnotif.R;

/**
 * 应用勾选列表：分组标题 + 应用行。
 * A 模式组排在最前，其次 B 模式组，再是未勾选与系统白名单；不同组用标题颜色和模式按钮底色区分。
 */
final class AppAdapter extends ListAdapter<AppRow, RecyclerView.ViewHolder> {

    interface OnToggle {
        void onToggle(AppEntry entry, boolean checked);

        void onModeB(AppEntry entry, boolean checked);
    }

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_APP = 1;

    private static final DiffUtil.ItemCallback<AppRow> DIFF = new DiffUtil.ItemCallback<AppRow>() {
        @Override
        public boolean areItemsTheSame(@NonNull AppRow a, @NonNull AppRow b) {
            if (a.isHeader() || b.isHeader()) {
                return a.isHeader() && b.isHeader() && a.headerTitle == b.headerTitle;
            }
            return a.entry.pkg.equals(b.entry.pkg);
        }

        @Override
        public boolean areContentsTheSame(@NonNull AppRow a, @NonNull AppRow b) {
            if (a.isHeader() || b.isHeader()) {
                return a.isHeader() && b.isHeader()
                        && a.headerTitle == b.headerTitle && a.headerCount == b.headerCount;
            }
            AppEntry x = a.entry;
            AppEntry y = b.entry;
            return x.selected == y.selected && x.modeB == y.modeB
                    && x.locked == y.locked && x.label.equals(y.label);
        }
    };

    private final OnToggle callback;

    AppAdapter(OnToggle callback) {
        super(DIFF);
        this.callback = callback;
    }

    @Override
    public int getItemViewType(int position) {
        return getItem(position).isHeader() ? TYPE_HEADER : TYPE_APP;
    }

    @NonNull
    @Override
    public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        LayoutInflater inflater = LayoutInflater.from(parent.getContext());
        if (viewType == TYPE_HEADER) {
            return new HeaderVH(inflater.inflate(R.layout.item_header, parent, false));
        }
        return new AppVH(inflater.inflate(R.layout.item_app, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
        AppRow row = getItem(position);
        if (holder instanceof HeaderVH) {
            bindHeader((HeaderVH) holder, row);
        } else {
            bindApp((AppVH) holder, row.entry);
        }
    }

    private void bindHeader(HeaderVH h, AppRow row) {
        Context ctx = h.title.getContext();
        int accent;
        if (row.headerTitle == R.string.group_a) {
            accent = primaryColor(ctx);
        } else if (row.headerTitle == R.string.group_b) {
            accent = tertiaryColor(ctx);
        } else {
            accent = attrColor(ctx, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF6B6B6B);
        }
        h.title.setText(row.headerTitle);
        h.title.setTextColor(accent);
        h.dot.setBackgroundTintList(ColorStateList.valueOf(accent));
        h.hint.setText(ctx.getString(row.headerHint, row.headerCount));
    }

    private void bindApp(AppVH h, AppEntry item) {
        h.icon.setImageDrawable(item.icon);
        h.name.setText(item.label);
        if (item.locked) {
            h.pkg.setText(R.string.locked_hint);
        } else {
            h.pkg.setText(item.pkg);
        }

        boolean enabled = !item.locked;
        h.toggle.setEnabled(enabled);
        h.itemView.setEnabled(enabled);
        h.itemView.setAlpha(item.locked ? 0.6f : 1f);

        // 模式按钮只对已勾选的应用有意义：未勾选时置灰不可点，点一下在 A / B 间切换。
        // A 用主题主色，B 用主题第三色，与分组标题颜色对应。
        boolean canMode = enabled && item.selected;
        int accent = item.modeB ? tertiaryColor(h.mode.getContext()) : primaryColor(h.mode.getContext());
        h.mode.setText(item.modeB ? R.string.mode_b : R.string.mode_a);
        h.mode.setTextColor(accent);
        h.mode.setStrokeColor(ColorStateList.valueOf(accent));
        h.mode.setBackgroundTintList(
                ColorStateList.valueOf(ColorUtils.setAlphaComponent(accent, 0x1F)));
        h.mode.setEnabled(canMode);
        h.mode.setAlpha(canMode ? 1f : 0.35f);
        h.mode.setOnClickListener(v -> callback.onModeB(item, !item.modeB));

        // 复用绑定时先摘掉监听，避免 setChecked 误触发保存
        h.toggle.setOnCheckedChangeListener(null);
        h.toggle.setChecked(item.selected);
        h.toggle.setOnCheckedChangeListener((btn, checked) -> callback.onToggle(item, checked));

        // 整行点击转成 toggle()：走开关自身的动画，而不是重绑列表硬切
        h.itemView.setOnClickListener(v -> {
            if (item.locked) return;
            h.toggle.toggle();
        });
    }

    private static int primaryColor(Context ctx) {
        return attrColor(ctx, androidx.appcompat.R.attr.colorPrimary, 0xFF1B6B5A);
    }

    private static int tertiaryColor(Context ctx) {
        return attrColor(ctx, com.google.android.material.R.attr.colorTertiary, 0xFF9A5B00);
    }

    /** 主题属性取色：资源引用与直接色值两种形式都要能取到。 */
    private static int attrColor(Context ctx, int attr, int fallback) {
        TypedValue tv = new TypedValue();
        if (!ctx.getTheme().resolveAttribute(attr, tv, true)) return fallback;
        if (tv.resourceId != 0) return ContextCompat.getColor(ctx, tv.resourceId);
        return tv.data;
    }

    static final class HeaderVH extends RecyclerView.ViewHolder {
        final View dot;
        final TextView title;
        final TextView hint;

        HeaderVH(@NonNull View itemView) {
            super(itemView);
            dot = itemView.findViewById(R.id.vDot);
            title = itemView.findViewById(R.id.tvHeaderTitle);
            hint = itemView.findViewById(R.id.tvHeaderHint);
        }
    }

    static final class AppVH extends RecyclerView.ViewHolder {
        final ImageView icon;
        final TextView name;
        final TextView pkg;
        final MaterialButton mode;
        final MaterialSwitch toggle;

        AppVH(@NonNull View itemView) {
            super(itemView);
            icon = itemView.findViewById(R.id.ivIcon);
            name = itemView.findViewById(R.id.tvName);
            pkg = itemView.findViewById(R.id.tvPkg);
            mode = itemView.findViewById(R.id.btnMode);
            toggle = itemView.findViewById(R.id.swEnabled);
            // 点击整行处理，避免开关自己再触发一次
            toggle.setClickable(false);
            toggle.setFocusable(false);
        }
    }
}
