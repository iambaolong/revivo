package com.keepnotif.ui;

import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Toast;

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

import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 配置界面：勾选需要「划卡保护」的应用，并可对单个应用标记「激进」。
 * 未勾选的应用在 hook 层完全不介入，走系统原有行为。
 */
public class MainActivity extends AppCompatActivity implements AppAdapter.OnToggle {

    /** 与 hook 侧保持一致：系统底层已接管，勾选无效。 */
    private static final Set<String> LOCKED = new HashSet<>(Arrays.asList(
            "com.tencent.mobileqq", "com.tencent.mm"));

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<String> selected = new HashSet<>();
    /** 勾选应用里被标记「激进」的子集：忽略前台服务通知，划卡只杀后台进程。 */
    private final Set<String> aggressive = new HashSet<>();
    private final List<AppEntry> allEntries = new ArrayList<>();

    private AppAdapter adapter;
    private TextInputEditText etSearch;
    private RecyclerView rvApps;
    private View tvEmpty;
    private CircularProgressIndicator progress;
    private android.widget.TextView tvSummary;

    /** 有未落盘的改动才写文件，避免切后台时无条件保存并弹提示。 */
    private boolean dirty;

    private final Runnable saveTask = () -> saveNow(true);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        applySystemBarAppearance();

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setTitle(R.string.app_name);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.action_log) {
                startActivity(new Intent(this, LogActivity.class));
                return true;
            }
            return false;
        });

        etSearch = findViewById(R.id.etSearch);
        rvApps = findViewById(R.id.rvApps);
        tvEmpty = findViewById(R.id.tvEmpty);
        progress = findViewById(R.id.progress);
        tvSummary = findViewById(R.id.tvSummary);

        // targetSdk 35+ 强制 edge-to-edge：顶部避开状态栏；
        // 底部内边距交给列表，让内容滚到透明导航栏下面（真沉浸）
        View root = findViewById(R.id.root);
        final int listBaseBottom = rvApps.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, 0);
            rvApps.setPadding(rvApps.getPaddingLeft(), rvApps.getPaddingTop(),
                    rvApps.getPaddingRight(), listBaseBottom + bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        adapter = new AppAdapter(this);
        rvApps.setLayoutManager(new LinearLayoutManager(this));
        rvApps.setAdapter(adapter);

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                applyFilter();
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        loadAll();
    }

    // ───────────────────────── 数据加载 ─────────────────────────

    /**
     * 系统栏图标明暗必须跟着主题走：浅色背景配深色图标，深色背景配浅色图标。
     * 部分 ROM 不会自动应用主题里的 windowLight*Bar，这里运行时再明确一次。
     */
    private void applySystemBarAppearance() {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        controller.setAppearanceLightStatusBars(!night);
        controller.setAppearanceLightNavigationBars(!night);
    }

    private void loadAll() {
        progress.setVisibility(View.VISIBLE);
        rvApps.setVisibility(View.INVISIBLE);
        tvEmpty.setVisibility(View.GONE);
        worker.execute(() -> {
            selected.addAll(ConfigStore.read(getApplicationContext()));
            selected.removeAll(LOCKED);
            aggressive.addAll(ConfigStore.readAggressive(getApplicationContext()));
            // 未勾选的应用不存在激进标记，丢掉历史残留
            aggressive.retainAll(selected);
            List<AppEntry> entries = buildEntries();
            main.post(() -> {
                progress.setVisibility(View.GONE);
                rvApps.setVisibility(View.VISIBLE);
                allEntries.clear();
                allEntries.addAll(entries);
                applyFilter();
                updateSummary();
            });
        });
    }

    private List<AppEntry> buildEntries() {
        PackageManager pm = getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> pkgs = new HashSet<>();
        for (ResolveInfo ri : pm.queryIntentActivities(launcher, 0)) {
            String p = ri.activityInfo.packageName;
            if (!getPackageName().equals(p)) pkgs.add(p);
        }

        List<AppEntry> list = new ArrayList<>();
        for (String pkg : pkgs) {
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                String label = String.valueOf(pm.getApplicationLabel(ai));
                Drawable icon = pm.getApplicationIcon(ai);
                boolean locked = LOCKED.contains(pkg);
                boolean sel = !locked && selected.contains(pkg);
                list.add(new AppEntry(pkg, label, icon, locked,
                        sel, sel && aggressive.contains(pkg)));
            } catch (Throwable ignored) {
                // 应用被卸载或不可读，跳过
            }
        }
        sortEntries(list);
        return list;
    }

    /**
     * 排序规则：不可干预的应用（QQ/微信）沉底 → 已勾选优先置顶 → 名称中文排序。
     * 加载时和每次勾选变化后都调用，勾选的项立即浮到顶部。
     */
    private static void sortEntries(List<AppEntry> list) {
        Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(list, (a, b) -> {
            if (a.locked != b.locked) return a.locked ? 1 : -1;
            if (a.selected != b.selected) return a.selected ? -1 : 1;
            return collator.compare(a.label, b.label);
        });
    }

    // ───────────────────────── 交互 ─────────────────────────

    @Override
    public void onToggle(AppEntry entry, boolean checked) {
        if (entry.locked) return;
        if (checked) {
            selected.add(entry.pkg);
        } else {
            selected.remove(entry.pkg);
            aggressive.remove(entry.pkg);
        }
        for (int i = 0; i < allEntries.size(); i++) {
            AppEntry e = allEntries.get(i);
            if (e.pkg.equals(entry.pkg)) {
                allEntries.set(i, e.withSelected(checked));
                break;
            }
        }
        sortEntries(allEntries);
        applyFilter();
        updateSummary();
        dirty = true;
        scheduleSave();
    }

    @Override
    public void onAggressive(AppEntry entry, boolean checked) {
        if (entry.locked || !entry.selected) return;
        if (checked) {
            aggressive.add(entry.pkg);
        } else {
            aggressive.remove(entry.pkg);
        }
        for (int i = 0; i < allEntries.size(); i++) {
            AppEntry e = allEntries.get(i);
            if (e.pkg.equals(entry.pkg)) {
                allEntries.set(i, e.withAggressive(checked));
                break;
            }
        }
        applyFilter();
        updateSummary();
        dirty = true;
        scheduleSave();
    }

    private void applyFilter() {
        String q = etSearch.getText() == null ? "" : etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<AppEntry> out = new ArrayList<>();
        for (AppEntry e : allEntries) {
            if (q.isEmpty()
                    || e.label.toLowerCase(Locale.ROOT).contains(q)
                    || e.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                out.add(e);
            }
        }
        adapter.submitList(out);
        tvEmpty.setVisibility(out.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void updateSummary() {
        int n = 0;
        for (String pkg : selected) {
            if (!LOCKED.contains(pkg)) n++;
        }
        int aggr = 0;
        for (String pkg : aggressive) {
            if (selected.contains(pkg) && !LOCKED.contains(pkg)) aggr++;
        }
        if (n == 0) {
            tvSummary.setText(R.string.summary_none);
        } else if (aggr == 0) {
            tvSummary.setText(getString(R.string.summary_count, n));
        } else {
            tvSummary.setText(getString(R.string.summary_count_aggressive, n, aggr));
        }
    }

    // ───────────────────────── 保存 ─────────────────────────

    private void scheduleSave() {
        main.removeCallbacks(saveTask);
        main.postDelayed(saveTask, 600);
    }

    /**
     * @param notify 是否提示保存结果。手动勾选后的延迟保存提示；
     *               切后台/退出时的兜底落盘保持静默，避免莫名弹「已保存」。
     */
    private void saveNow(boolean notify) {
        main.removeCallbacks(saveTask);
        if (!dirty) return;
        dirty = false;

        final List<String> pkgs = new ArrayList<>(selected);
        pkgs.removeAll(LOCKED);
        Collections.sort(pkgs);
        final List<String> aggr = new ArrayList<>(aggressive);
        // 只落盘已勾选且不在锁定名单里的激进项
        aggr.retainAll(pkgs);
        Collections.sort(aggr);
        worker.execute(() -> {
            final boolean ok = ConfigStore.write(getApplicationContext(), pkgs, aggr);
            main.post(() -> {
                if (!ok) {
                    // 写入失败：保持脏标记，下次切后台或勾选时重试
                    dirty = true;
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(getApplicationContext(),
                            R.string.save_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
                if (!notify || isFinishing() || isDestroyed()) return;
                Toast.makeText(getApplicationContext(),
                        R.string.saved, Toast.LENGTH_SHORT).show();
            });
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 离开界面时立刻落盘，避免延迟任务被取消；静默，不弹提示
        saveNow(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        main.removeCallbacks(saveTask);
        worker.shutdown();
    }
}
