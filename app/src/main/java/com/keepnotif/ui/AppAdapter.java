package com.keepnotif.ui;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.chip.Chip;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.keepnotif.R;

/** 应用勾选列表。整行可点，右侧开关只作状态展示；「激进」是行内独立开关。 */
final class AppAdapter extends ListAdapter<AppEntry, AppAdapter.VH> {

    interface OnToggle {
        void onToggle(AppEntry entry, boolean checked);

        void onAggressive(AppEntry entry, boolean checked);
    }

    private static final DiffUtil.ItemCallback<AppEntry> DIFF = new DiffUtil.ItemCallback<AppEntry>() {
        @Override
        public boolean areItemsTheSame(@NonNull AppEntry a, @NonNull AppEntry b) {
            return a.pkg.equals(b.pkg);
        }

        @Override
        public boolean areContentsTheSame(@NonNull AppEntry a, @NonNull AppEntry b) {
            return a.selected == b.selected && a.label.equals(b.label)
                    && a.locked == b.locked && a.aggressive == b.aggressive;
        }
    };

    private final OnToggle callback;

    AppAdapter(OnToggle callback) {
        super(DIFF);
        this.callback = callback;
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext())
                .inflate(R.layout.item_app, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int position) {
        AppEntry item = getItem(position);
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

        // 激进只对已勾选的应用有意义：未勾选时置灰不可点
        boolean canAggressive = enabled && item.selected;
        h.aggressive.setOnCheckedChangeListener(null);
        h.aggressive.setChecked(canAggressive && item.aggressive);
        h.aggressive.setEnabled(canAggressive);
        h.aggressive.setAlpha(canAggressive ? 1f : 0.35f);
        h.aggressive.setOnCheckedChangeListener(
                (btn, checked) -> callback.onAggressive(item, checked));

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

    static final class VH extends RecyclerView.ViewHolder {
        final ImageView icon;
        final TextView name;
        final TextView pkg;
        final Chip aggressive;
        final MaterialSwitch toggle;

        VH(@NonNull View itemView) {
            super(itemView);
            icon = itemView.findViewById(R.id.ivIcon);
            name = itemView.findViewById(R.id.tvName);
            pkg = itemView.findViewById(R.id.tvPkg);
            aggressive = itemView.findViewById(R.id.chipAggressive);
            toggle = itemView.findViewById(R.id.swEnabled);
            // 点击整行处理，避免开关自己再触发一次
            toggle.setClickable(false);
            toggle.setFocusable(false);
        }
    }
}
