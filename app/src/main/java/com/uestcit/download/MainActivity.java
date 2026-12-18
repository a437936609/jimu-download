package com.uestcit.download;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInstaller;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout;

import com.uestcit.download.perm.SpecialAppOps;
import com.uestcit.download.remote.RemoteMcpActivity;
import com.uestcit.download.remote.RemoteMcpStatus;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 横屏座舱主屏：2×4 Bento 常用功能磁贴（含第 8 格远程 MCP 实时状态卡）、
 * 现代宽卡片应用清单（下拉刷新 + 上拉分页）与默认折叠的单行/可展开日志抽屉。
 * 自更新 / 厂内工具位于 {@link SettingsActivity}；清单 Base 固定官网 apps/。
 */
public class MainActivity extends AppCompatActivity {

    /** 客户端内存分页（一次拉全量 apps.json）。 */
    private static final int PAGE_SIZE = 15;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private DownloadInstaller installer;
    private AppCatalogClient catalogClient;
    private UpdateChecker updateChecker;
    private UiLog uiLog;

    private SwipeRefreshLayout swipeApps;
    private RecyclerView listApps;
    private TextView textEmptyApps;
    private AppsAdapter appsAdapter;

    // 远程 MCP 实时状态视图（顶栏胶囊 + 第 8 格 Bento 磁贴）
    private View pillRemoteMcp;
    private View dotRemoteMcp;
    private TextView textRemoteMcpPill;
    private View quickRemoteMcpTile;
    private View quickRemoteMcpIconWrap;
    private ImageView quickRemoteMcpIcon;
    private TextView quickRemoteMcpHint;
    private View quickRemoteMcpDot;

    // 可折叠底部日志抽屉
    private ScrollView logScroll;
    private TextView textLogLatest;
    private TextView textLogToggle;
    private Button btnToggleLog;
    private boolean logExpanded;

    private final List<AppCatalogClient.AppEntry> allApps = new ArrayList<>();
    private int displayedCount;
    private boolean loadingMore;
    private volatile boolean busy;

    private final BroadcastReceiver installStatusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) {
                return;
            }
            String text = intent.getStringExtra(InstallResultReceiver.EXTRA_STATUS_TEXT);
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
            uiLog.log("安装结果: " + (text != null ? text : ("status=" + status)));
        }
    };

    private final BroadcastReceiver remoteMcpStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshRemoteMcpUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        UiChrome.applyCockpitChrome(this, R.id.header_bar);

        installer = new DownloadInstaller(this);
        catalogClient = new AppCatalogClient(this);
        updateChecker = new UpdateChecker(this);

        TextView logView = findViewById(R.id.log_view);
        logScroll = findViewById(R.id.log_scroll);
        textLogLatest = findViewById(R.id.text_log_latest);
        textLogToggle = findViewById(R.id.text_log_toggle);
        btnToggleLog = findViewById(R.id.btn_toggle_log);
        uiLog = new UiLog(logView, logScroll);

        // 将 UiLog 顶行（最新日志）同步镜像到折叠状态条，不改动 UiLog 实现
        logView.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (s == null || s.length() == 0) {
                    textLogLatest.setText(R.string.home_log_empty);
                    return;
                }
                String raw = s.toString();
                int nl = raw.indexOf('\n');
                String first = nl >= 0 ? raw.substring(0, nl) : raw;
                textLogLatest.setText(first.trim());
            }
        });

        View.OnClickListener toggleLogClick = v -> setLogExpanded(!logExpanded);
        btnToggleLog.setOnClickListener(toggleLogClick);
        findViewById(R.id.log_bar).setOnClickListener(toggleLogClick);
        setLogExpanded(false);

        // 远程 MCP 顶栏胶囊与第 8 格磁贴
        pillRemoteMcp = findViewById(R.id.pill_remote_mcp);
        dotRemoteMcp = findViewById(R.id.dot_remote_mcp);
        textRemoteMcpPill = findViewById(R.id.text_remote_mcp_pill);
        quickRemoteMcpTile = findViewById(R.id.quick_remote_mcp);
        quickRemoteMcpIconWrap = findViewById(R.id.quick_remote_mcp_icon_wrap);
        quickRemoteMcpIcon = findViewById(R.id.quick_remote_mcp_icon);
        quickRemoteMcpHint = findViewById(R.id.quick_remote_mcp_hint);
        quickRemoteMcpDot = findViewById(R.id.quick_remote_mcp_dot);

        View.OnClickListener openRemoteMcp = v ->
                startActivity(new Intent(this, RemoteMcpActivity.class));
        quickRemoteMcpTile.setOnClickListener(openRemoteMcp);
        pillRemoteMcp.setOnClickListener(openRemoteMcp);

        swipeApps = findViewById(R.id.swipe_apps);
        listApps = findViewById(R.id.list_apps);
        textEmptyApps = findViewById(R.id.text_empty_apps);

        listApps.setLayoutManager(new LinearLayoutManager(this));
        appsAdapter = new AppsAdapter();
        listApps.setAdapter(appsAdapter);

        swipeApps.setColorSchemeColors(ContextCompat.getColor(this, R.color.accent));
        swipeApps.setProgressBackgroundColorSchemeColor(
                ContextCompat.getColor(this, R.color.card_surface));
        swipeApps.setOnRefreshListener(this::refreshApps);

        listApps.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (dy <= 0 || loadingMore || busy) {
                    return;
                }
                LinearLayoutManager lm =
                        (LinearLayoutManager) recyclerView.getLayoutManager();
                if (lm == null) {
                    return;
                }
                int last = lm.findLastVisibleItemPosition();
                if (last >= appsAdapter.getItemCount() - 2) {
                    loadMore();
                }
            }
        });

        findViewById(R.id.btn_settings).setOnClickListener(v ->
                startActivity(new Intent(this, SettingsActivity.class)));
        findViewById(R.id.quick_app_manage).setOnClickListener(v ->
                startActivity(new Intent(this, AppListActivity.class)));
        findViewById(R.id.quick_unknown_sources).setOnClickListener(v ->
                startActivity(new Intent(this, UnknownSourcesActivity.class)));
        findViewById(R.id.quick_qr_apk_transfer).setOnClickListener(v ->
                startActivity(new Intent(this, QrApkTransferActivity.class)));
        findViewById(R.id.quick_usb_apk_install).setOnClickListener(v ->
                startActivity(new Intent(this, UsbApkInstallActivity.class)));
        findViewById(R.id.quick_mem_stats).setOnClickListener(v ->
                startActivity(new Intent(this, ProcessMemStatsActivity.class)));
        findViewById(R.id.quick_junk_clean).setOnClickListener(v ->
                startActivity(new Intent(this, JunkCleanActivity.class)));
        findViewById(R.id.quick_auto_start).setOnClickListener(v -> {
            Intent intent = new Intent(this, ManageAppOpActivity.class);
            intent.putExtra(ManageAppOpActivity.EXTRA_KIND_PERMISSION,
                    SpecialAppOps.AUTO_START.permission);
            startActivity(intent);
        });

        refreshRemoteMcpUi();

        uiLog.log(installer.describeInstallPermission());
        io.execute(() -> {
            String grant = installer.ensureInstallPermission();
            mainHandler.post(() -> uiLog.log(grant));
        });
        // 静默自检：仅有更新时提示，失败不刷日志
        io.execute(this::checkUpdateSilent);
        refreshApps();
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerReceiver(installStatusReceiver,
                new IntentFilter(InstallResultReceiver.ACTION_INSTALL_UI));
        registerReceiver(remoteMcpStateReceiver,
                new IntentFilter(RemoteMcpStatus.ACTION_STATE_CHANGED));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRemoteMcpUi();
    }

    @Override
    protected void onStop() {
        try {
            unregisterReceiver(installStatusReceiver);
        } catch (Exception ignored) {
            // 未注册时忽略
        }
        try {
            unregisterReceiver(remoteMcpStateReceiver);
        } catch (Exception ignored) {
            // 未注册时忽略
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    private void setLogExpanded(boolean expanded) {
        logExpanded = expanded;
        logScroll.setVisibility(expanded ? View.VISIBLE : View.GONE);
        btnToggleLog.setText(expanded
                ? R.string.home_log_toggle_collapse
                : R.string.home_log_toggle_expand);
        textLogToggle.setText(expanded
                ? R.string.home_log_bar_collapse
                : R.string.home_log_bar_expand);
    }

    /** 根据 {@link RemoteMcpStatus} 实时刷新顶栏状态胶囊与第 8 格磁贴。 */
    private void refreshRemoteMcpUi() {
        int state = RemoteMcpStatus.getState();
        String hint = RemoteMcpStatus.getShortHint();
        String pairCode = RemoteMcpStatus.getPairCodeDisplay();
        String peer = RemoteMcpStatus.getPeerName();

        if (state == RemoteMcpStatus.STATE_PAIRED) {
            quickRemoteMcpTile.setBackgroundResource(R.drawable.bg_quick_action_danger);
            quickRemoteMcpIconWrap.setBackgroundResource(R.drawable.bg_quick_icon_danger);
            quickRemoteMcpIcon.setImageTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.danger)));
            quickRemoteMcpHint.setTextColor(ContextCompat.getColor(this, R.color.danger));
            quickRemoteMcpHint.setText(!TextUtils.isEmpty(hint)
                    ? hint
                    : (!TextUtils.isEmpty(peer) ? ("已连接 · " + peer) : getString(R.string.home_mcp_pill_paired)));
            quickRemoteMcpDot.setBackgroundResource(R.drawable.bg_dot_danger);
            quickRemoteMcpDot.setVisibility(View.VISIBLE);

            pillRemoteMcp.setBackgroundResource(R.drawable.bg_pill_danger);
            dotRemoteMcp.setBackgroundResource(R.drawable.bg_dot_danger);
            textRemoteMcpPill.setTextColor(ContextCompat.getColor(this, R.color.danger));
            textRemoteMcpPill.setText(!TextUtils.isEmpty(hint)
                    ? ("MCP · " + hint)
                    : getString(R.string.home_mcp_pill_paired));
            pillRemoteMcp.setVisibility(View.VISIBLE);
        } else if (state == RemoteMcpStatus.STATE_WAITING_PAIR) {
            quickRemoteMcpTile.setBackgroundResource(R.drawable.bg_quick_action_warn);
            quickRemoteMcpIconWrap.setBackgroundResource(R.drawable.bg_quick_icon_warn);
            quickRemoteMcpIcon.setImageTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.status_warn)));
            quickRemoteMcpHint.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            String waitingHint = !TextUtils.isEmpty(hint)
                    ? hint
                    : (!TextUtils.isEmpty(pairCode) ? ("待配对 · " + pairCode) : getString(R.string.home_mcp_pill_waiting));
            quickRemoteMcpHint.setText(waitingHint);
            quickRemoteMcpDot.setBackgroundResource(R.drawable.bg_dot_warn);
            quickRemoteMcpDot.setVisibility(View.VISIBLE);

            pillRemoteMcp.setBackgroundResource(R.drawable.bg_pill_warn);
            dotRemoteMcp.setBackgroundResource(R.drawable.bg_dot_warn);
            textRemoteMcpPill.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            textRemoteMcpPill.setText(!TextUtils.isEmpty(pairCode)
                    ? (getString(R.string.home_mcp_pill_waiting) + " · " + pairCode)
                    : waitingHint);
            pillRemoteMcp.setVisibility(View.VISIBLE);
        } else {
            quickRemoteMcpTile.setBackgroundResource(R.drawable.bg_quick_action);
            quickRemoteMcpIconWrap.setBackgroundResource(R.drawable.bg_quick_icon);
            quickRemoteMcpIcon.setImageTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.accent)));
            quickRemoteMcpHint.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            quickRemoteMcpHint.setText(!TextUtils.isEmpty(hint)
                    ? hint
                    : getString(R.string.home_quick_remote_mcp_hint));
            quickRemoteMcpDot.setVisibility(View.GONE);
            pillRemoteMcp.setVisibility(View.GONE);
        }
    }

    /** 下拉 / 首次：重新拉清单并重置分页。 */
    private void refreshApps() {
        if (busy) {
            swipeApps.setRefreshing(false);
            return;
        }
        busy = true;
        swipeApps.setRefreshing(true);
        uiLog.log("拉取应用清单…");
        io.execute(() -> {
            try {
                List<AppCatalogClient.AppEntry> list =
                        catalogClient.fetch(AppCatalogClient.DEFAULT_BASE);
                mainHandler.post(() -> {
                    allApps.clear();
                    allApps.addAll(list);
                    displayedCount = 0;
                    appsAdapter.resetVisible();
                    loadMore();
                    textEmptyApps.setVisibility(
                            allApps.isEmpty() ? View.VISIBLE : View.GONE);
                    uiLog.log("清单条目: " + allApps.size());
                    busy = false;
                    swipeApps.setRefreshing(false);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    uiLog.log("清单失败: " + e.getMessage());
                    busy = false;
                    swipeApps.setRefreshing(false);
                    textEmptyApps.setVisibility(
                            allApps.isEmpty() ? View.VISIBLE : View.GONE);
                });
            }
        });
    }

    /** 从缓存再吐一页到列表。 */
    private void loadMore() {
        if (displayedCount >= allApps.size()) {
            appsAdapter.setFooter(
                    allApps.isEmpty() ? null : getString(R.string.no_more));
            return;
        }
        loadingMore = true;
        appsAdapter.setFooter(getString(R.string.loading_more));
        int next = Math.min(displayedCount + PAGE_SIZE, allApps.size());
        List<AppCatalogClient.AppEntry> chunk =
                new ArrayList<>(allApps.subList(displayedCount, next));
        appsAdapter.appendItems(chunk);
        displayedCount = next;
        loadingMore = false;
        if (displayedCount >= allApps.size()) {
            appsAdapter.setFooter(getString(R.string.no_more));
        } else {
            appsAdapter.setFooter(null);
        }
    }

    /** 有新版本只提示去设置；404 等失败静默。 */
    private void checkUpdateSilent() {
        try {
            UpdateChecker.UpdateInfo info =
                    updateChecker.check(UpdateChecker.DEFAULT_BASE);
            if (info.updateAvailable) {
                mainHandler.post(() -> uiLog.log("发现本包新版本: "
                        + info.remoteVersionName + " (" + info.remoteVersionCode
                        + ")，请到设置中更新"));
            }
        } catch (Exception ignored) {
            // 官网未部署 download/ 时不刷错误
        }
    }

    private void downloadAndInstall(String apkUrl, String defaultName) {
        if (busy) {
            uiLog.log("忙，请稍候…");
            return;
        }
        busy = true;
        // 不把服务器 URL 刷到界面；完整地址只走下载器内部 Log
        uiLog.log("开始下载…");
        io.execute(() -> {
            try {
                File apk = installer.download(apkUrl, defaultName,
                        line -> mainHandler.post(() -> uiLog.log(line)));
                String result = installer.installApk(apk,
                        line -> mainHandler.post(() -> uiLog.log(line)));
                final boolean ok = InstallResultUi.looksSuccessful(result);
                mainHandler.post(() -> {
                    uiLog.log(result);
                    busy = false;
                    InstallResultUi.showFromInstallResult(MainActivity.this, result);
                    if (ok) {
                        refreshApps();
                    }
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    uiLog.log("失败: " + e.getMessage());
                    busy = false;
                    InstallResultUi.show(MainActivity.this, false,
                            "安装失败：" + e.getMessage());
                });
            }
        });
    }

    // ------------------------------------------------------------------ adapter

    private final class AppsAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        private static final int TYPE_APP = 0;
        private static final int TYPE_FOOTER = 1;

        private final List<AppCatalogClient.AppEntry> items = new ArrayList<>();
        private String footerText;

        void resetVisible() {
            items.clear();
            footerText = null;
            notifyDataSetChanged();
        }

        void appendItems(List<AppCatalogClient.AppEntry> chunk) {
            int start = items.size();
            items.addAll(chunk);
            notifyItemRangeInserted(start, chunk.size());
        }

        void setFooter(String text) {
            boolean had = footerText != null;
            footerText = text;
            if (text == null) {
                if (had) {
                    notifyItemRemoved(items.size());
                }
            } else if (had) {
                notifyItemChanged(items.size());
            } else {
                notifyItemInserted(items.size());
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (footerText != null && position == items.size()) {
                return TYPE_FOOTER;
            }
            return TYPE_APP;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(
                @NonNull ViewGroup parent, int viewType) {
            LayoutInflater inflater = LayoutInflater.from(parent.getContext());
            if (viewType == TYPE_FOOTER) {
                return new FooterVH(inflater.inflate(
                        R.layout.item_app_footer, parent, false));
            }
            return new AppVH(inflater.inflate(R.layout.item_app, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (holder instanceof FooterVH) {
                ((FooterVH) holder).text.setText(footerText);
                return;
            }
            AppCatalogClient.AppEntry e = items.get(position);
            AppVH h = (AppVH) holder;
            h.name.setText(e.name);
            StringBuilder meta = new StringBuilder(e.packageName);
            if (e.versionName != null && !e.versionName.isEmpty()) {
                meta.append("  v").append(e.versionName);
                if (e.versionCode >= 0) {
                    meta.append(" (").append(e.versionCode).append(')');
                }
            }
            if (e.desc != null && !e.desc.isEmpty()) {
                meta.append(" · ").append(e.desc);
            }
            h.meta.setText(meta.toString());
            bindState(h.state, e.installState);
            h.action.setText(AppCatalogClient.actionLabel(e.installState));
            h.action.setOnClickListener(v ->
                    downloadAndInstall(e.apkUrl, e.packageName + ".apk"));
        }

        @Override
        public int getItemCount() {
            return items.size() + (footerText != null ? 1 : 0);
        }

        private void bindState(TextView tv, AppCatalogClient.InstallState state) {
            switch (state) {
                case NOT_INSTALLED:
                    tv.setText("未安装");
                    tv.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.status_info));
                    tv.setBackgroundResource(R.drawable.bg_pill_info);
                    break;
                case UPDATE_AVAILABLE:
                    tv.setText("可更新");
                    tv.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.status_warn));
                    tv.setBackgroundResource(R.drawable.bg_pill_warn);
                    break;
                case UP_TO_DATE:
                default:
                    tv.setText("已最新");
                    tv.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.status_ok));
                    tv.setBackgroundResource(R.drawable.bg_pill_ok);
                    break;
            }
        }
    }

    private static final class AppVH extends RecyclerView.ViewHolder {
        final TextView name;
        final TextView meta;
        final TextView state;
        final Button action;

        AppVH(View itemView) {
            super(itemView);
            name = itemView.findViewById(R.id.item_app_name);
            meta = itemView.findViewById(R.id.item_app_meta);
            state = itemView.findViewById(R.id.item_app_state);
            action = itemView.findViewById(R.id.item_app_action);
        }
    }

    private static final class FooterVH extends RecyclerView.ViewHolder {
        final TextView text;

        FooterVH(View itemView) {
            super(itemView);
            text = itemView.findViewById(R.id.item_footer_text);
        }
    }
}
