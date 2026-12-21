package com.uestcit.download;

import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.uestcit.download.perm.PermissionNeverAsk;
import com.uestcit.download.perm.RequesterPackage;
import com.uestcit.download.perm.SpecialAppOps;

import java.util.ArrayList;
import java.util.List;

/**
 * 特殊权限授权页备选实现（无 Settings.apk 时申请会没反应）。
 * <p>
 * 申请模式三选项：同意 / 本次拒绝 / 拒绝并不再提醒（后者写入 {@link PermissionNeverAsk}）。
 * 管理列表模式（如设置→开机自启）仍为全量开关列表。
 */
public final class ManageAppOpActivity extends AppCompatActivity {

    /**
     * 显式指定 {@link SpecialAppOps.Kind#permission}（设置「开机自启」入口用）。
     * 优先于 action 解析。
     */
    public static final String EXTRA_KIND_PERMISSION = "kind_permission";

    private SpecialAppOps ops;
    private PermissionNeverAsk neverAsk;
    private SpecialAppOps.Kind kind;
    private TextView textTitle;
    private TextView textHint;
    private TextView textLog;
    private TextView textTargetLabel;
    private TextView textTargetPkg;
    private TextView textTargetStatus;
    private ImageView imgTargetIcon;
    private View panelSingle;
    private View panelList;
    private View panelRequestActions;
    private View btnAllowStay;
    private ListView listView;
    private EntryAdapter adapter;

    /** true=外部应用申请；false=管理列表。 */
    private boolean requestMode;

    @Nullable
    private String targetPackage;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_manage_app_op);
        ops = new SpecialAppOps(this);
        neverAsk = new PermissionNeverAsk(this);

        textTitle = findViewById(R.id.text_title);
        textHint = findViewById(R.id.text_hint);
        textLog = findViewById(R.id.text_log);
        textTargetLabel = findViewById(R.id.text_target_label);
        textTargetPkg = findViewById(R.id.text_target_pkg);
        textTargetStatus = findViewById(R.id.text_target_status);
        imgTargetIcon = findViewById(R.id.img_target_icon);
        panelSingle = findViewById(R.id.panel_single);
        panelList = findViewById(R.id.panel_list);
        panelRequestActions = findViewById(R.id.panel_request_actions);
        btnAllowStay = findViewById(R.id.btn_allow);
        listView = findViewById(R.id.list_entries);
        adapter = new EntryAdapter();
        listView.setAdapter(adapter);

        findViewById(R.id.btn_close).setOnClickListener(v -> {
            setResult(RESULT_CANCELED);
            finish();
        });
        findViewById(R.id.btn_allow_finish).setOnClickListener(v ->
                applyRequest(true, false));
        findViewById(R.id.btn_deny_once).setOnClickListener(v ->
                applyRequest(false, false));
        findViewById(R.id.btn_deny_forever).setOnClickListener(v ->
                applyRequest(false, true));
        btnAllowStay.setOnClickListener(v -> applySingleStay(true));
        findViewById(R.id.btn_refresh_list).setOnClickListener(v -> refreshList());

        bindFromIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        bindFromIntent(intent);
    }

    private void bindFromIntent(Intent intent) {
        kind = resolveKind(intent);
        textTitle.setText(kind.label);

        targetPackage = RequesterPackage.resolve(this, intent);
        requestMode = !TextUtils.isEmpty(targetPackage);

        if (requestMode) {
            // 已选「不再提醒」：静默拒绝并返回，对齐运行时 USER_FIXED
            if (neverAsk.isSet(targetPackage, kind.permission)) {
                setResult(RESULT_CANCELED);
                finish();
                return;
            }
            CharSequence appLabel = RequesterPackage.label(this, targetPackage);
            textHint.setText(getString(R.string.hint_manage_app_op_request, appLabel, kind.label));
            panelSingle.setVisibility(View.VISIBLE);
            panelList.setVisibility(View.GONE);
            panelRequestActions.setVisibility(View.VISIBLE);
            btnAllowStay.setVisibility(View.GONE);
            textLog.setVisibility(View.GONE);
            bindSingle(targetPackage);
        } else {
            textHint.setText(getString(R.string.hint_manage_app_op, kind.label));
            panelSingle.setVisibility(View.GONE);
            panelList.setVisibility(View.VISIBLE);
            textLog.setVisibility(View.GONE);
            refreshList();
        }
    }

    private static SpecialAppOps.Kind resolveKind(@Nullable Intent intent) {
        if (intent != null) {
            String kindPerm = intent.getStringExtra(EXTRA_KIND_PERMISSION);
            SpecialAppOps.Kind byExtra = SpecialAppOps.findByPermission(kindPerm);
            if (byExtra != null) {
                return byExtra;
            }
        }
        String action = intent != null ? intent.getAction() : null;
        if (Settings.ACTION_MANAGE_WRITE_SETTINGS.equals(action)) {
            return SpecialAppOps.WRITE_SETTINGS;
        }
        if (Settings.ACTION_USAGE_ACCESS_SETTINGS.equals(action)) {
            return SpecialAppOps.USAGE_STATS;
        }
        if ("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS".equals(action)
                || Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS.equals(action)) {
            return SpecialAppOps.NOTIFICATION_LISTENER;
        }
        if (Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS.equals(action)
                || "android.settings.NOTIFICATION_POLICY_ACCESS_GRANTED_SETTINGS"
                .equals(action)) {
            return SpecialAppOps.NOTIFICATION_POLICY;
        }
        return SpecialAppOps.OVERLAY;
    }

    private void bindSingle(String pkg) {
        textTargetPkg.setText(pkg);
        textTargetLabel.setText(RequesterPackage.label(this, pkg));
        Drawable icon = RequesterPackage.icon(this, pkg);
        if (icon != null) {
            imgTargetIcon.setVisibility(View.VISIBLE);
            imgTargetIcon.setImageDrawable(icon);
        } else {
            imgTargetIcon.setVisibility(View.GONE);
        }
        textTargetStatus.setText(ops.describe(pkg, kind));
    }

    /**
     * 申请模式三选项落盘后返回。
     *
     * @param allow      true=同意
     * @param neverAgain true=拒绝并不再提醒
     */
    private void applyRequest(boolean allow, boolean neverAgain) {
        if (TextUtils.isEmpty(targetPackage) || kind == null) {
            return;
        }
        boolean changed = false;
        if (allow) {
            String result = ops.setAllowed(targetPackage, kind, true);
            changed = ops.isAllowed(targetPackage, kind);
            if (changed) {
                neverAsk.clear(targetPackage, kind.permission);
            }
            showOpResultToast(result);
        } else {
            String result = ops.setAllowed(targetPackage, kind, false);
            changed = !ops.isAllowed(targetPackage, kind);
            if (changed && neverAgain) {
                neverAsk.set(targetPackage, kind.permission);
            } else if (changed) {
                neverAsk.clear(targetPackage, kind.permission);
            }
            showOpResultToast(result);
        }
        setResult(allow && changed ? RESULT_OK : RESULT_CANCELED);
        finish();
    }

    /** 管理场景：允许后留在本页（当前申请模式不用）。 */
    private void applySingleStay(boolean allow) {
        if (TextUtils.isEmpty(targetPackage) || kind == null) {
            return;
        }
        String result = ops.setAllowed(targetPackage, kind, allow);
        if (ops.isAllowed(targetPackage, kind) == allow) {
            neverAsk.clear(targetPackage, kind.permission);
        }
        showOpResultToast(result);
        bindSingle(targetPackage);
    }

    /**
     * 展示授权结果；通知使用权确无组件时用长 Toast，避免截断成
     * 「失败: 无 NotificationListenerSe…」。
     */
    private void showOpResultToast(String result) {
        if (TextUtils.isEmpty(result)) {
            return;
        }
        boolean nlsMissing = kind == SpecialAppOps.NOTIFICATION_LISTENER
                && result.startsWith("失败: 该包未声明通知监听服务");
        int duration = nlsMissing ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT;
        Toast.makeText(this, result, duration).show();
    }

    private void refreshList() {
        List<SpecialAppOps.Entry> entries = ops.listDeclaring(kind);
        adapter.setItems(entries);
    }

    private final class EntryAdapter extends BaseAdapter {
        private final List<SpecialAppOps.Entry> items = new ArrayList<>();

        void setItems(List<SpecialAppOps.Entry> list) {
            items.clear();
            if (list != null) {
                items.addAll(list);
            }
            notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public SpecialAppOps.Entry getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.item_unknown_source, parent, false);
            }
            final SpecialAppOps.Entry e = getItem(position);
            TextView label = v.findViewById(R.id.item_unknown_label);
            TextView pkg = v.findViewById(R.id.item_unknown_pkg);
            Switch sw = v.findViewById(R.id.item_unknown_switch);
            label.setText(e.label);
            pkg.setText(e.packageName);
            sw.setOnCheckedChangeListener(null);
            sw.setChecked(e.allowed);
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (!buttonView.isPressed()) {
                    return;
                }
                String msg = ops.setAllowed(e.packageName, kind, isChecked);
                if (ops.isAllowed(e.packageName, kind) == isChecked) {
                    neverAsk.clear(e.packageName, kind.permission);
                }
                showOpResultToast(msg);
                refreshList();
            });
            return v;
        }
    }
}
