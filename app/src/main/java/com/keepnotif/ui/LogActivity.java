package com.keepnotif.ui;

import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.google.android.material.textfield.TextInputEditText;
import com.keepnotif.R;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 事件日志查看器：读取 /data/misc/keepnotif/events.log（含轮转文件），
 * 支持关键字过滤、刷新、清空和导出。只做查看，不改变 hook 的写入方式。
 */
public class LogActivity extends AppCompatActivity {

    /** 导出上限：走 ACTION_SEND 文本分享，过大可能超出 Binder 限制。 */
    private static final int SHARE_MAX_LINES = 800;

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<LogStore.Line> all = new ArrayList<>();
    private final List<LogStore.Line> shown = new ArrayList<>();

    private LogAdapter adapter;
    private RecyclerView rvLog;
    private android.widget.TextView tvEmpty;
    private CircularProgressIndicator progress;
    private TextInputEditText etFilter;

    private boolean rootMissing;
    private String loadError;
    private String filter = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_log);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        applySystemBarAppearance();

        MaterialToolbar toolbar = findViewById(R.id.logToolbar);
        toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material);
        toolbar.setNavigationOnClickListener(v -> finish());
        toolbar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_refresh) {
                load();
                return true;
            }
            if (id == R.id.action_clear) {
                confirmClear();
                return true;
            }
            if (id == R.id.action_share) {
                share();
                return true;
            }
            return false;
        });

        rvLog = findViewById(R.id.rvLog);
        tvEmpty = findViewById(R.id.tvLogEmpty);
        progress = findViewById(R.id.logProgress);
        etFilter = findViewById(R.id.etLogFilter);

        View root = findViewById(R.id.log_root);
        final int listBaseBottom = rvLog.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, 0);
            rvLog.setPadding(rvLog.getPaddingLeft(), rvLog.getPaddingTop(),
                    rvLog.getPaddingRight(), listBaseBottom + bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        adapter = new LogAdapter();
        rvLog.setLayoutManager(new LinearLayoutManager(this));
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

        load();
    }

    private void applySystemBarAppearance() {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(!night);
        controller.setAppearanceLightNavigationBars(!night);
    }

    // ───────────────────────── 读取与过滤 ─────────────────────────

    private void load() {
        progress.setVisibility(View.VISIBLE);
        rvLog.setVisibility(View.INVISIBLE);
        tvEmpty.setVisibility(View.GONE);
        worker.execute(() -> {
            LogStore.Snapshot snap = LogStore.read(getApplicationContext());
            main.post(() -> {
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
            hint = getString(R.string.log_no_root);
        } else if (loadError != null) {
            hint = getString(R.string.log_load_failed, loadError);
        } else if (all.isEmpty()) {
            hint = getString(R.string.log_empty);
        } else {
            hint = getString(R.string.log_no_match);
        }
        tvEmpty.setText(hint);
        tvEmpty.setVisibility(View.VISIBLE);
    }

    // ───────────────────────── 菜单动作 ─────────────────────────

    private void confirmClear() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.log_clear)
                .setMessage(R.string.log_clear_confirm)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.log_clear, (d, w) -> clear())
                .show();
    }

    private void clear() {
        worker.execute(() -> {
            boolean ok = LogStore.clear(getApplicationContext());
            main.post(() -> {
                Toast.makeText(this, ok ? R.string.log_cleared : R.string.log_clear_failed,
                        Toast.LENGTH_SHORT).show();
                if (ok) load();
            });
        });
    }

    private void share() {
        if (shown.isEmpty()) {
            Toast.makeText(this, R.string.log_share_empty, Toast.LENGTH_SHORT).show();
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
                .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject))
                .putExtra(Intent.EXTRA_TEXT, sb.toString());
        startActivity(Intent.createChooser(send, getString(R.string.log_share)));
    }
}
