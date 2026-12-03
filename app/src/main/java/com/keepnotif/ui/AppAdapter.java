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

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.keepnotif.R;

/** 应用勾选列表。整行可点；右侧开关切换勾选，模式按钮在 A/B 间循环。 */
final class AppAdapter extends ListAdapter<AppEntry, AppAdapter.VH> {

    interface OnToggle {
        void onToggle(AppEntry entry, boolean checked);

        void onModeB(AppEntry entry, boolean checked);
    }

    private static final DiffUtil.ItemCallback<AppEntry> DIFF = new DiffUtil.ItemCallback<AppEntry>() {
        @Override
        public boolean areItemsTheSame(@NonNull AppEntry a, @NonNull AppEntry b) {
            return a.pkg.equals(b.pkg);
        }

        @Override
        public boolean areContentsTheSame(@NonNull AppEntry a, @NonNull AppEntry b) {
            return a.selected == b.selected && a.label.equals(b.label)
                    && a.locked == b.locked && a.modeB == b.modeB;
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

        // 模式按钮只对已勾选的应用有意义：未勾选时置灰不可点，点一下在 A / B 间切换
        boolean canMode = enabled && item.selected;
        h.mode.setText(item.modeB ? R.string.mode_b : R.string.mode_a);
        h.mode.setSelected(item.modeB);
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

    static final class VH extends RecyclerView.ViewHolder {
        final ImageView icon;
        final TextView name;
        final TextView pkg;
        final MaterialButton mode;
        final MaterialSwitch toggle;

        VH(@NonNull View itemView) {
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
