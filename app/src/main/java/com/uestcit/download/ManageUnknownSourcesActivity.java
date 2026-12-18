package com.uestcit.download;

import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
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
 * 承接系统 {@link android.provider.Settings#ACTION_MANAGE_UNKNOWN_APP_SOURCES}，
 * 替代缺失的 Settings.apk：其它应用申请「安装未知应用」时跳到本页。
 * <p>
 * 申请模式三选项：同意 / 本次拒绝 / 拒绝并不再提醒。
 */
public final class ManageUnknownSourcesActivity extends AppCompatActivity {

    /** 与 {@link SpecialAppOps#REQUEST_INSTALL} 对齐的 neverAsk key。 */
    private static final String NEVER_ASK_PERM = SpecialAppOps.REQUEST_INSTALL.permission;

    private UnknownSourcesController controller;
    private PermissionNeverAsk neverAsk;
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

    @Nullable
    private String targetPackage;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_manage_unknown);
        controller = new UnknownSourcesController(this);
        neverAsk = new PermissionNeverAsk(this);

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
        listView = findViewById(R.id.list_unknown);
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
        targetPackage = RequesterPackage.resolve(this, intent);

        if (!TextUtils.isEmpty(targetPackage)) {
            if (neverAsk.isSet(targetPackage, NEVER_ASK_PERM)) {
                setResult(RESULT_CANCELED);
                finish();
                return;
            }
            CharSequence appLabel = RequesterPackage.label(this, targetPackage);
            textHint.setText(getString(R.string.hint_manage_unknown_request, appLabel));
            panelSingle.setVisibility(View.VISIBLE);
            panelList.setVisibility(View.GONE);
            panelRequestActions.setVisibility(View.VISIBLE);
            btnAllowStay.setVisibility(View.GONE);
            textLog.setVisibility(View.GONE);
            bindSingle(targetPackage);
        } else {
            textHint.setText(R.string.hint_manage_unknown);
            panelSingle.setVisibility(View.GONE);
            panelList.setVisibility(View.VISIBLE);
            textLog.setVisibility(View.GONE);
            refreshList();
        }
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
        textTargetStatus.setText(controller.describePackage(pkg));
    }

    /**
     * 申请模式三选项。
     *
     * @param allow      true=同意
     * @param neverAgain true=拒绝并不再提醒
     */
    private void applyRequest(boolean allow, boolean neverAgain) {
        if (TextUtils.isEmpty(targetPackage)) {
            return;
        }
        boolean changed = false;
        if (allow) {
            String result = controller.grant(targetPackage);
            changed = controller.isAllowed(targetPackage);
            if (changed) {
                neverAsk.clear(targetPackage, NEVER_ASK_PERM);
            }
            Toast.makeText(this, changed ? getString(R.string.toast_unknown_allowed)
                    : getString(R.string.toast_unknown_failed, result),
                    Toast.LENGTH_LONG).show();
        } else {
            String result = controller.revoke(targetPackage);
            changed = !controller.isAllowed(targetPackage);
            if (changed && neverAgain) {
                neverAsk.set(targetPackage, NEVER_ASK_PERM);
            } else if (changed) {
                neverAsk.clear(targetPackage, NEVER_ASK_PERM);
            }
            Toast.makeText(this, changed ? getString(R.string.toast_unknown_denied)
                    : getString(R.string.toast_unknown_failed, result),
                    Toast.LENGTH_LONG).show();
        }
        setResult(allow && changed ? RESULT_OK : RESULT_CANCELED);
        finish();
    }

    private void applySingleStay(boolean allow) {
        if (TextUtils.isEmpty(targetPackage)) {
            return;
        }
        String result = allow ? controller.grant(targetPackage)
                : controller.revoke(targetPackage);
        boolean applied = controller.isAllowed(targetPackage) == allow;
        if (applied) {
            neverAsk.clear(targetPackage, NEVER_ASK_PERM);
        }
        Toast.makeText(this, applied
                        ? getString(allow ? R.string.toast_unknown_allowed
                                : R.string.toast_unknown_denied)
                        : getString(R.string.toast_unknown_failed, result),
                Toast.LENGTH_LONG).show();
        bindSingle(targetPackage);
    }

    private void refreshList() {
        List<UnknownSourcesController.Entry> entries =
                controller.listRequestInstallPackages();
        adapter.setItems(entries);
    }

    private final class EntryAdapter extends BaseAdapter {
        private final List<UnknownSourcesController.Entry> items = new ArrayList<>();

        void setItems(List<UnknownSourcesController.Entry> list) {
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
        public UnknownSourcesController.Entry getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = LayoutInflater.from(parent.getContext())
                        .inflate(R.layout.item_unknown_source, parent, false);
            }
            UnknownSourcesController.Entry e = getItem(position);
            TextView label = row.findViewById(R.id.item_unknown_label);
            TextView pkg = row.findViewById(R.id.item_unknown_pkg);
            Switch sw = row.findViewById(R.id.item_unknown_switch);
            label.setText(e.label);
            pkg.setText(e.packageName + "  "
                    + UnknownSourcesController.modeToLabel(e.appOpsMode));
            sw.setOnCheckedChangeListener(null);
            sw.setChecked(e.canRequestInstalls);
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
                String result = isChecked ? controller.grant(e.packageName)
                        : controller.revoke(e.packageName);
                boolean applied = controller.isAllowed(e.packageName) == isChecked;
                if (applied) {
                    neverAsk.clear(e.packageName, NEVER_ASK_PERM);
                } else {
                    Toast.makeText(ManageUnknownSourcesActivity.this,
                            getString(R.string.toast_unknown_failed, result),
                            Toast.LENGTH_LONG).show();
                }
                refreshList();
            });
            return row;
        }
    }
}
