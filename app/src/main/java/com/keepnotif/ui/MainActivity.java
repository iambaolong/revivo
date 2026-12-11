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

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomnavigation.BottomNavigationView;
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
 * 主界面：底栏两个 Tab——应用列表与事件日志。
 * 应用列表勾选需要「划卡保护」的应用，A/B 模式下划卡时分别走保留与原厂强停。
 */
public class MainActivity extends AppCompatActivity implements AppAdapter.OnToggle {

    private static final String STATE_TAB = "tab";

    /** 与 hook 侧保持一致：系统底层已接管，勾选无效。 */
    private static final Set<String> LOCKED = new HashSet<>(Arrays.asList(
            "com.tencent.mobileqq", "com.tencent.mm"));

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<String> selected = new HashSet<>();
    /** 勾选应用里选择 B 模式的子集：强停后静默重发通知快照。 */
    private final Set<String> modeB = new HashSet<>();
    private final List<AppEntry> allEntries = new ArrayList<>();

    private AppAdapter adapter;
    private TextInputEditText etSearch;
    private RecyclerView rvApps;
    private View tvEmpty;
    private CircularProgressIndicator progress;
    private android.widget.TextView tvSummary;

    private MaterialToolbar toolbar;
    private BottomNavigationView bottomNav;
    private View appPanel;
    private View logPanelView;
    private LogPanel logPanel;
    private int currentTab = R.id.nav_apps;

    /** 有未落盘的改动才写文件，避免切后台时无条件保存并弹提示。 */
    private boolean dirty;

    private final Runnable saveTask = () -> saveNow(true);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        applySystemBarAppearance();

        toolbar = findViewById(R.id.toolbar);
        bottomNav = findViewById(R.id.bottomNav);
        appPanel = findViewById(R.id.appPanel);
        logPanelView = findViewById(R.id.logPanel);
        logPanel = new LogPanel(this, logPanelView);

        toolbar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_refresh) {
                logPanel.load();
                return true;
            }
            if (id == R.id.action_clear) {
                logPanel.confirmClear();
                return true;
            }
            if (id == R.id.action_share) {
                logPanel.share();
                return true;
            }
            return false;
        });

        bottomNav.setOnItemSelectedListener(item -> {
            if (item.getItemId() == currentTab) return false;
            switchTab(item.getItemId());
            return true;
        });

        etSearch = findViewById(R.id.etSearch);
        rvApps = findViewById(R.id.rvApps);
        tvEmpty = findViewById(R.id.tvEmpty);
        progress = findViewById(R.id.progress);
        tvSummary = findViewById(R.id.tvSummary);

        // targetSdk 35+ 强制 edge-to-edge：顶部避开状态栏，底部内边距交给底栏
        View root = findViewById(R.id.root);
        final int navBaseBottom = bottomNav.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, 0);
            bottomNav.setPadding(bottomNav.getPaddingLeft(), bottomNav.getPaddingTop(),
                    bottomNav.getPaddingRight(), navBaseBottom + bars.bottom);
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

        int tab = savedInstanceState == null
                ? R.id.nav_apps
                : savedInstanceState.getInt(STATE_TAB, R.id.nav_apps);
        switchTab(tab);
        bottomNav.setSelectedItemId(tab);
    }

    // ───────────────────────── 底栏切换 ─────────────────────────

    private void switchTab(int itemId) {
        currentTab = itemId;
        boolean logs = itemId == R.id.nav_logs;
        appPanel.setVisibility(logs ? View.GONE : View.VISIBLE);
        logPanelView.setVisibility(logs ? View.VISIBLE : View.GONE);

        toolbar.getMenu().clear();
        if (logs) {
            toolbar.setTitle(R.string.log_title);
            toolbar.setSubtitle(R.string.log_file);
            getMenuInflater().inflate(R.menu.menu_log, toolbar.getMenu());
            logPanel.load();
        } else {
            toolbar.setTitle(R.string.app_name);
            toolbar.setSubtitle(null);
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_TAB, currentTab);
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
            modeB.addAll(ConfigStore.readModeB(getApplicationContext()));
            // 未勾选的应用不存在 B 模式，丢掉历史残留
            modeB.retainAll(selected);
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
                list.add(new AppEntry(pkg, label, icon, locked, sel,
                        sel && modeB.contains(pkg)));
            } catch (Throwable ignored) {
                // 应用被卸载或不可读，跳过
            }
        }
        sortEntries(list);
        return list;
    }

    /**
     * 分组顺序：A 模式应用置顶 → B 模式应用 → 未勾选 → 系统白名单（QQ/微信）沉底。
     * 加载时和每次勾选/切模式后都调用，组内按名称中文排序。
     */
    private static void sortEntries(List<AppEntry> list) {
        Collator collator = Collator.getInstance(Locale.CHINA);
        Collections.sort(list, (a, b) -> {
            int ra = groupRank(a);
            int rb = groupRank(b);
            if (ra != rb) return Integer.compare(ra, rb);
            return collator.compare(a.label, b.label);
        });
    }

    /** 0 = A 模式，1 = B 模式，2 = 未勾选，3 = 系统白名单。 */
    private static int groupRank(AppEntry e) {
        if (e.locked) return 3;
        if (!e.selected) return 2;
        return e.modeB ? 1 : 0;
    }

    // ───────────────────────── 交互 ─────────────────────────

    @Override
    public void onToggle(AppEntry entry, boolean checked) {
        if (entry.locked) return;
        if (checked) {
            selected.add(entry.pkg);
        } else {
            selected.remove(entry.pkg);
            modeB.remove(entry.pkg);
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
    public void onModeB(AppEntry entry, boolean checked) {
        if (entry.locked || !entry.selected) return;
        if (checked) {
            modeB.add(entry.pkg);
        } else {
            modeB.remove(entry.pkg);
        }
        for (int i = 0; i < allEntries.size(); i++) {
            AppEntry e = allEntries.get(i);
            if (e.pkg.equals(entry.pkg)) {
                allEntries.set(i, e.withModeB(checked));
                break;
            }
        }
        // A/B 切换会换组：重排后条目立即移到对应分组
        sortEntries(allEntries);
        applyFilter();
        updateSummary();
        dirty = true;
        scheduleSave();
    }

    private void applyFilter() {
        String q = etSearch.getText() == null ? "" : etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<AppEntry> hits = new ArrayList<>();
        for (AppEntry e : allEntries) {
            if (q.isEmpty()
                    || e.label.toLowerCase(Locale.ROOT).contains(q)
                    || e.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                hits.add(e);
            }
        }

        // 按模式拆成四组，只有非空组才插入标题，保证 A 模式组永远在最顶端
        List<AppRow> rows = new ArrayList<>();
        int apps = addGroup(rows, hits, 0, R.string.group_a, R.string.group_a_hint);
        apps += addGroup(rows, hits, 1, R.string.group_b, R.string.group_b_hint);
        apps += addGroup(rows, hits, 2, R.string.group_other, R.string.group_other_hint);
        apps += addGroup(rows, hits, 3, R.string.group_locked, R.string.group_locked_hint);

        adapter.submitList(rows);
        tvEmpty.setVisibility(apps == 0 ? View.VISIBLE : View.GONE);
    }

    private int addGroup(List<AppRow> rows, List<AppEntry> hits,
                         int rank, int title, int hint) {
        List<AppEntry> group = new ArrayList<>();
        for (AppEntry e : hits) {
            if (groupRank(e) == rank) group.add(e);
        }
        if (group.isEmpty()) return 0;
        rows.add(AppRow.header(title, hint, group.size()));
        for (AppEntry e : group) {
            rows.add(AppRow.app(e));
        }
        return group.size();
    }

    private void updateSummary() {
        int a = 0;
        int b = 0;
        for (String pkg : selected) {
            if (LOCKED.contains(pkg)) continue;
            if (modeB.contains(pkg)) {
                b++;
            } else {
                a++;
            }
        }
        if (a + b == 0) {
            tvSummary.setText(R.string.summary_none);
        } else {
            tvSummary.setText(getString(R.string.summary_count, a + b, a, b));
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
        final List<String> bPkgs = new ArrayList<>(modeB);
        // 只落盘已勾选且不在锁定名单里的 B 模式项
        bPkgs.retainAll(pkgs);
        Collections.sort(bPkgs);
        worker.execute(() -> {
            final boolean ok = ConfigStore.write(getApplicationContext(), pkgs, bPkgs);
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
        logPanel.destroy();
        worker.shutdown();
    }
}
