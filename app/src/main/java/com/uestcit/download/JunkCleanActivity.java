package com.uestcit.download;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.uestcit.download.junk.JunkCleaner;
import com.uestcit.download.junk.JunkCleaner.CleanResult;
import com.uestcit.download.junk.JunkScanner;
import com.uestcit.download.junk.JunkScanner.CategoryStat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 首页 → 垃圾清理：扫描白名单文件残留，勾选后一键删除。
 * <p>
 * 仅客户向交付包已知路径；不碰任务库/开天/壁纸正片，不调 PM clearCache。
 */
public final class JunkCleanActivity extends AppCompatActivity {

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean(false);

    private JunkScanner scanner;
    private JunkCleaner cleaner;

    private TextView textSummary;
    private TextView textStatus;
    private Button btnToggleAll;
    private Button btnClean;
    private CategoryAdapter adapter;

    private final List<CategoryStat> stats = new ArrayList<>();
    private boolean[] selected = new boolean[0];

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_junk_clean);

        scanner = new JunkScanner(this);
        cleaner = new JunkCleaner(scanner);

        textSummary = findViewById(R.id.text_junk_summary);
        textStatus = findViewById(R.id.text_junk_status);
        btnToggleAll = findViewById(R.id.btn_toggle_all);
        btnClean = findViewById(R.id.btn_clean);
        ListView list = findViewById(R.id.list_junk);
        adapter = new CategoryAdapter();
        list.setAdapter(adapter);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_refresh).setOnClickListener(v -> scanAsync());
        btnToggleAll.setOnClickListener(v -> toggleAll());
        btnClean.setOnClickListener(v -> cleanAsync());

        textSummary.setText(R.string.junk_clean_scanning);
    }

    @Override
    protected void onResume() {
        super.onResume();
        scanAsync();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    /** 后台扫描四类残留；默认全选。 */
    private void scanAsync() {
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        setControlsEnabled(false);
        textStatus.setText(R.string.junk_clean_scanning);
        io.execute(new Runnable() {
            @Override
            public void run() {
                List<CategoryStat> result;
                try {
                    result = scanner.scanAll();
                } catch (Throwable t) {
                    final String err = t.getMessage() != null
                            ? t.getMessage() : t.getClass().getSimpleName();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            busy.set(false);
                            setControlsEnabled(true);
                            textStatus.setText(getString(R.string.junk_clean_scan_fail, err));
                        }
                    });
                    return;
                }
                final List<CategoryStat> ready = result;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        busy.set(false);
                        bindScan(ready);
                        setControlsEnabled(true);
                    }
                });
            }
        });
    }

    private void bindScan(List<CategoryStat> ready) {
        stats.clear();
        stats.addAll(ready);
        selected = new boolean[stats.size()];
        for (int i = 0; i < selected.length; i++) {
            selected[i] = true;
        }
        adapter.notifyDataSetChanged();
        updateSummaryAndToggle();
        textStatus.setText("");
    }

    private void updateSummaryAndToggle() {
        long total = 0L;
        int nonEmpty = 0;
        int checked = 0;
        for (int i = 0; i < stats.size(); i++) {
            CategoryStat s = stats.get(i);
            if (s.bytes > 0L || s.fileCount > 0) {
                nonEmpty++;
            }
            if (i < selected.length && selected[i]) {
                total += s.bytes;
                checked++;
            }
        }
        textSummary.setText(getString(R.string.junk_clean_summary_fmt,
                JunkScanner.formatBytes(this, total), nonEmpty));
        boolean allOn = selected.length > 0 && checked == selected.length;
        btnToggleAll.setText(allOn
                ? R.string.junk_clean_deselect_all
                : R.string.junk_clean_select_all);
        btnClean.setEnabled(checked > 0 && !busy.get());
    }

    private void toggleAll() {
        if (selected.length == 0) {
            return;
        }
        boolean allOn = true;
        for (boolean b : selected) {
            if (!b) {
                allOn = false;
                break;
            }
        }
        boolean next = !allOn;
        for (int i = 0; i < selected.length; i++) {
            selected[i] = next;
        }
        adapter.notifyDataSetChanged();
        updateSummaryAndToggle();
    }

    /** 后台删除勾选类别，结束后重新扫描。 */
    private void cleanAsync() {
        if (stats.isEmpty() || selected.length == 0) {
            return;
        }
        boolean any = false;
        for (boolean b : selected) {
            if (b) {
                any = true;
                break;
            }
        }
        if (!any) {
            Toast.makeText(this, R.string.junk_clean_none_selected, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            return;
        }
        setControlsEnabled(false);
        textStatus.setText(R.string.junk_clean_working);
        final List<CategoryStat> snapshot = new ArrayList<>(stats);
        final boolean[] sel = selected.clone();
        io.execute(new Runnable() {
            @Override
            public void run() {
                List<CleanResult> results;
                try {
                    results = cleaner.clean(snapshot, sel);
                } catch (Throwable t) {
                    final String err = t.getMessage() != null
                            ? t.getMessage() : t.getClass().getSimpleName();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            busy.set(false);
                            setControlsEnabled(true);
                            textStatus.setText(getString(R.string.junk_clean_fail, err));
                        }
                    });
                    return;
                }
                long freed = 0L;
                int files = 0;
                int failed = 0;
                for (CleanResult r : results) {
                    freed += r.freedBytes;
                    files += r.removedFiles;
                    failed += r.failedOps;
                }
                final long freedF = freed;
                final int filesF = files;
                final int failedF = failed;
                // 清理后再扫一遍，刷新体积
                List<CategoryStat> again;
                try {
                    again = scanner.scanAll();
                } catch (Throwable t) {
                    again = new ArrayList<>();
                }
                final List<CategoryStat> ready = again;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        busy.set(false);
                        bindScan(ready);
                        setControlsEnabled(true);
                        String msg = getString(R.string.junk_clean_done_fmt,
                                JunkScanner.formatBytes(JunkCleanActivity.this, freedF),
                                filesF);
                        if (failedF > 0) {
                            msg = msg + " · " + getString(
                                    R.string.junk_clean_partial_fail, failedF);
                        }
                        textStatus.setText(msg);
                        Toast.makeText(JunkCleanActivity.this, msg, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    private void setControlsEnabled(boolean enabled) {
        btnToggleAll.setEnabled(enabled);
        findViewById(R.id.btn_refresh).setEnabled(enabled);
        if (!enabled) {
            btnClean.setEnabled(false);
        } else {
            updateSummaryAndToggle();
        }
    }

    private final class CategoryAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return stats.size();
        }

        @Override
        public CategoryStat getItem(int position) {
            return stats.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(final int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.item_junk_category, parent, false);
            }
            CategoryStat stat = getItem(position);
            CheckBox check = row.findViewById(R.id.check_junk);
            TextView title = row.findViewById(R.id.text_junk_title);
            TextView hint = row.findViewById(R.id.text_junk_hint);
            TextView size = row.findViewById(R.id.text_junk_size);

            title.setText(stat.category.titleRes);
            String hintText = getString(stat.category.hintRes);
            if (stat.fileCount > 0) {
                hintText = hintText + " · "
                        + String.format(Locale.US, "%d 个文件", stat.fileCount);
            }
            hint.setText(hintText);
            size.setText(JunkScanner.formatBytes(JunkCleanActivity.this, stat.bytes));

            check.setOnCheckedChangeListener(null);
            check.setChecked(position < selected.length && selected[position]);
            check.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (position < selected.length) {
                    selected[position] = isChecked;
                    updateSummaryAndToggle();
                }
            });
            row.setOnClickListener(v -> check.toggle());
            return row;
        }
    }
}
