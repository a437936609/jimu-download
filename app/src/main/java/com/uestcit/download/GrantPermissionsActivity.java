package com.uestcit.download;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.uestcit.download.perm.AppPermissionController;
import com.uestcit.download.perm.RequesterPackage;
import com.uestcit.download.perm.RuntimePermissionGroup;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 接替系统运行时权限申请弹窗（{@code android.content.pm.action.REQUEST_PERMISSIONS}）。
 * <p>
 * 对齐 PackageInstaller {@code GrantPermissionsActivity}：读请求权限数组，
 * 用户决定后通过 {@code EXTRA_REQUEST_PERMISSIONS_RESULTS} 回传。
 * 三选项：同意 / 本次拒绝 / 拒绝并不再提醒。
 */
public final class GrantPermissionsActivity extends AppCompatActivity {

    /** PackageManager 隐藏常量，与 AOSP 一致。 */
    public static final String ACTION_REQUEST_PERMISSIONS =
            "android.content.pm.action.REQUEST_PERMISSIONS";
    /** 请求的权限名数组。 */
    public static final String EXTRA_REQUEST_PERMISSIONS_NAMES =
            "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES";
    /** 对应授予结果：{@link PackageManager#PERMISSION_GRANTED/DENIED}。 */
    public static final String EXTRA_REQUEST_PERMISSIONS_RESULTS =
            "android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS";

    private AppPermissionController controller;
    private String packageName;
    private String[] requestedNames = new String[0];
    /** 与请求数组对齐的拆分结果。 */
    @Nullable
    private AppPermissionController.RequestReview review;
    private final List<RuntimePermissionGroup> rows = new ArrayList<>();
    private TextView textHint;
    private TextView textPkg;
    private ImageView imgIcon;
    private NameAdapter adapter;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        controller = new AppPermissionController(this);
        // 先分类：无可授予项则不 setContentView，减少空白闪屏
        if (!prepareFromIntent(getIntent())) {
            return;
        }
        setContentView(R.layout.activity_grant_permissions);
        bindViews();
        bindUi();
    }

    /** 绑定控件与三选项按钮。 */
    private void bindViews() {
        textHint = findViewById(R.id.text_grant_hint);
        textPkg = findViewById(R.id.text_grant_pkg);
        imgIcon = findViewById(R.id.img_grant_icon);
        RecyclerView list = findViewById(R.id.list_grant_permissions);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new NameAdapter();
        list.setAdapter(adapter);
        findViewById(R.id.btn_grant_allow).setOnClickListener(v ->
                finishWithDecision(AppPermissionController.DECISION_ALLOW));
        findViewById(R.id.btn_grant_deny_once).setOnClickListener(v ->
                finishWithDecision(AppPermissionController.DECISION_DENY_ONCE));
        findViewById(R.id.btn_grant_deny_forever).setOnClickListener(v ->
                finishWithDecision(AppPermissionController.DECISION_DENY_FOREVER));
    }

    @Override
    public void onBackPressed() {
        // 返回键视为本次拒绝（仍可再次申请）
        finishWithDecision(AppPermissionController.DECISION_DENY_ONCE);
    }

    /**
     * 解析并 {@link AppPermissionController#reviewRequest}；若无需弹窗则直接回结果。
     *
     * @return true=需要继续展示 UI
     */
    private boolean prepareFromIntent(@Nullable Intent intent) {
        packageName = getCallingPackage();
        requestedNames = resolveRequested(intent);
        if (intent == null || !ACTION_REQUEST_PERMISSIONS.equals(intent.getAction())
                || TextUtils.isEmpty(packageName) || requestedNames.length == 0) {
            finishWithDecision(AppPermissionController.DECISION_DENY_ONCE);
            return false;
        }
        review = controller.reviewRequest(packageName, requestedNames);
        if (!review.needsUi()) {
            finishWithResults(review.autoResults);
            return false;
        }
        return true;
    }

    private void bindUi() {
        if (review == null) {
            return;
        }
        CharSequence label = packageName;
        if (!TextUtils.isEmpty(packageName)) {
            label = RequesterPackage.label(this, packageName);
            Drawable icon = RequesterPackage.icon(this, packageName);
            if (icon != null) {
                imgIcon.setVisibility(View.VISIBLE);
                imgIcon.setImageDrawable(icon);
            } else {
                imgIcon.setVisibility(View.GONE);
            }
            textHint.setText(getString(R.string.grant_permissions_hint, label));
            textPkg.setText(label + "\n" + packageName);
        } else {
            imgIcon.setVisibility(View.GONE);
            textHint.setText(R.string.grant_permissions_hint_fallback);
            textPkg.setText("");
        }
        rows.clear();
        rows.addAll(review.promptRows);
        adapter.notifyDataSetChanged();
    }

    @NonNull
    private static String[] resolveRequested(@Nullable Intent intent) {
        if (intent == null) {
            return new String[0];
        }
        String[] names = intent.getStringArrayExtra(EXTRA_REQUEST_PERMISSIONS_NAMES);
        if (names != null && names.length > 0) {
            return names;
        }
        ArrayList<String> list = intent.getStringArrayListExtra(EXTRA_REQUEST_PERMISSIONS_NAMES);
        if (list != null && !list.isEmpty()) {
            return list.toArray(new String[0]);
        }
        return new String[0];
    }

    /**
     * 对弹窗内可授予项按三选项落盘；未声明与已允许项保持 autoResults。
     */
    private void finishWithDecision(int decision) {
        if (review == null) {
            int[] results = new int[requestedNames.length];
            Arrays.fill(results, PackageManager.PERMISSION_DENIED);
            finishWithResults(results);
            return;
        }
        int[] results = review.autoResults.clone();
        for (int p = 0; p < review.promptIndex.size(); p++) {
            int i = review.promptIndex.get(p);
            if (i < 0 || i >= requestedNames.length) {
                continue;
            }
            String perm = requestedNames[i];
            if (TextUtils.isEmpty(packageName) || TextUtils.isEmpty(perm)) {
                results[i] = PackageManager.PERMISSION_DENIED;
                continue;
            }
            if (decision == AppPermissionController.DECISION_ALLOW) {
                boolean granted = controller.applyDecision(packageName, perm, decision);
                results[i] = granted
                        ? PackageManager.PERMISSION_GRANTED
                        : PackageManager.PERMISSION_DENIED;
            } else {
                controller.applyDecision(packageName, perm, decision);
                results[i] = PackageManager.PERMISSION_DENIED;
            }
        }
        finishWithResults(results);
    }

    private void finishWithResults(@NonNull int[] results) {
        Intent data = new Intent();
        data.putExtra(EXTRA_REQUEST_PERMISSIONS_NAMES, requestedNames);
        data.putExtra(EXTRA_REQUEST_PERMISSIONS_RESULTS, results);
        setResult(RESULT_OK, data);
        finish();
    }

    private final class NameAdapter extends RecyclerView.Adapter<NameAdapter.VH> {
        @NonNull
        @Override
        public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_app_permission, parent, false);
            View sw = v.findViewById(R.id.item_perm_switch);
            if (sw != null) {
                sw.setVisibility(View.GONE);
            }
            return new VH(v);
        }

        @Override
        public void onBindViewHolder(@NonNull VH holder, int position) {
            RuntimePermissionGroup g = rows.get(position);
            holder.label.setText(g.label);
            holder.detail.setText(g.detail);
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        final class VH extends RecyclerView.ViewHolder {
            final TextView label;
            final TextView detail;

            VH(View itemView) {
                super(itemView);
                label = itemView.findViewById(R.id.item_perm_label);
                detail = itemView.findViewById(R.id.item_perm_detail);
            }
        }
    }
}
