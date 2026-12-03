package com.keepnotif.ui;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.keepnotif.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 底栏第二个 Tab 的日志视图：读取 /data/misc/keepnotif/events.log（含轮转文件），
 * 支持关键字过滤、刷新、清空和导出。由 MainActivity 持有，切到日志栏时加载。
 */
final class LogPanel {

    /** 导出上限：走 ACTION_SEND 文本分享，过大可能超出 Binder 限制。 */
    private static final int SHARE_MAX_LINES = 800;

    private final Activity host;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<LogStore.Line> all = new ArrayList<>();
    private final List<LogStore.Line> shown = new ArrayList<>();

    private final LogAdapter adapter = new LogAdapter();
    private final RecyclerView rvLog;
    private final TextView tvEmpty;
    private final CircularProgressIndicator progress;
    private final TextInputEditText etFilter;

    private boolean rootMissing;
    private String loadError;
    private String filter = "";

    LogPanel(Activity host, View rootView) {
        this.host = host;
        rvLog = rootView.findViewById(R.id.rvLog);
        tvEmpty = rootView.findViewById(R.id.tvLogEmpty);
        progress = rootView.findViewById(R.id.logProgress);
        etFilter = rootView.findViewById(R.id.etLogFilter);

        rvLog.setLayoutManager(new LinearLayoutManager(host));
        rvLog.setAdapter(adapter);

        etFilter.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                filter = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                applyFilter(false);
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
    }

    // ───────────────────────── 读取与过滤 ─────────────────────────

    void load() {
        progress.setVisibility(View.VISIBLE);
        rvLog.setVisibility(View.INVISIBLE);
        tvEmpty.setVisibility(View.GONE);
        worker.execute(() -> {
            LogStore.Snapshot snap = LogStore.read(host.getApplicationContext());
            main.post(() -> {
                if (host.isFinishing() || host.isDestroyed()) return;
                all.clear();
                all.addAll(snap.lines);
                rootMissing = !snap.root;
                loadError = snap.error;
                progress.setVisibility(View.GONE);
                rvLog.setVisibility(View.VISIBLE);
                applyFilter(true);
            });
        });
    }

    /** @param scrollBottom 整批刷新后滚到最新一条；过滤时保持当前位置。 */
    private void applyFilter(boolean scrollBottom) {
        shown.clear();
        for (LogStore.Line line : all) {
            if (filter.isEmpty() || line.msg.toLowerCase(Locale.ROOT).contains(filter)) {
                shown.add(line);
            }
        }
        adapter.submit(shown);
        updateEmptyHint();
        if (scrollBottom && !shown.isEmpty()) {
            rvLog.scrollToPosition(shown.size() - 1);
        }
    }

    private void updateEmptyHint() {
        if (!shown.isEmpty()) {
            tvEmpty.setVisibility(View.GONE);
            return;
        }
        String hint;
        if (rootMissing) {
            hint = host.getString(R.string.log_no_root);
        } else if (loadError != null) {
            hint = host.getString(R.string.log_load_failed, loadError);
        } else if (all.isEmpty()) {
            hint = host.getString(R.string.log_empty);
        } else {
            hint = host.getString(R.string.log_no_match);
        }
        tvEmpty.setText(hint);
        tvEmpty.setVisibility(View.VISIBLE);
    }

    // ───────────────────────── 工具栏动作 ─────────────────────────

    void confirmClear() {
        new AlertDialog.Builder(host)
                .setTitle(R.string.log_clear)
                .setMessage(R.string.log_clear_confirm)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.log_clear, (d, w) -> clear())
                .show();
    }

    private void clear() {
        worker.execute(() -> {
            boolean ok = LogStore.clear(host.getApplicationContext());
            main.post(() -> {
                if (host.isFinishing() || host.isDestroyed()) return;
                Toast.makeText(host, ok ? R.string.log_cleared : R.string.log_clear_failed,
                        Toast.LENGTH_SHORT).show();
                if (ok) load();
            });
        });
    }

    void share() {
        if (shown.isEmpty()) {
            Toast.makeText(host, R.string.log_share_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        int from = Math.max(0, shown.size() - SHARE_MAX_LINES);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < shown.size(); i++) {
            LogStore.Line line = shown.get(i);
            sb.append(line.ts > 0 ? String.valueOf(line.ts) : "--")
                    .append(' ').append(line.msg).append('\n');
        }
        Intent send = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, host.getString(R.string.log_share_subject))
                .putExtra(Intent.EXTRA_TEXT, sb.toString());
        host.startActivity(Intent.createChooser(send, host.getString(R.string.log_share)));
    }

    void destroy() {
        main.removeCallbacksAndMessages(null);
        worker.shutdownNow();
    }
}
