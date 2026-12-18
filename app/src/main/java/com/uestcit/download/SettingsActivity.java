package com.uestcit.download;

import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.uestcit.download.remote.RemoteMcpActivity;
import com.uestcit.download.remote.RemoteMcpStatus;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 设置：本包自更新、使用声明、远程 MCP 调试、厂内 XCDiagnostic 与重启车机。
 */
public class SettingsActivity extends AppCompatActivity {

    /** 厂内诊断入口，与 vendor XCDiagnostic 主 Activity 一致。 */
    private static final ComponentName DIAGNOSTIC_MAIN = new ComponentName(
            "com.ecarx.diagnostic",
            "com.ecarx.diagnostic.MainActivity");

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();

    private DownloadInstaller installer;
    private UpdateChecker updateChecker;

    private TextView textLocalVersion;
    private TextView textUpdateStatus;
    private TextView textSettingsLog;
    private TextView textSettingsMcpState;
    private Button btnDownloadUpdate;

    private UpdateChecker.UpdateInfo lastUpdateInfo;
    private volatile boolean busy;

    private final BroadcastReceiver remoteMcpStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshRemoteMcpBadge();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        UiChrome.applyCockpitChrome(this, R.id.header_bar);

        installer = new DownloadInstaller(this);
        updateChecker = new UpdateChecker(this);

        textLocalVersion = findViewById(R.id.text_local_version);
        textUpdateStatus = findViewById(R.id.text_update_status);
        textSettingsLog = findViewById(R.id.text_settings_log);
        textSettingsMcpState = findViewById(R.id.text_settings_mcp_state);
        btnDownloadUpdate = findViewById(R.id.btn_download_update);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_check_update).setOnClickListener(v -> checkUpdate());
        btnDownloadUpdate.setOnClickListener(v -> downloadAndInstallUpdate());
        findViewById(R.id.row_remote_mcp).setOnClickListener(v ->
                startActivity(new Intent(this, RemoteMcpActivity.class)));
        findViewById(R.id.row_open_diagnostic).setOnClickListener(v -> openDiagnostic());
        findViewById(R.id.row_reboot_ihu).setOnClickListener(v -> confirmRebootIhu());

        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            textLocalVersion.setText(getString(R.string.local_version_fmt,
                    pi.versionName, pi.versionCode));
        } catch (Exception e) {
            textLocalVersion.setText("本机版本读取失败");
        }

        refreshRemoteMcpBadge();
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerReceiver(remoteMcpStateReceiver,
                new IntentFilter(RemoteMcpStatus.ACTION_STATE_CHANGED));
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRemoteMcpBadge();
    }

    @Override
    protected void onStop() {
        try {
            unregisterReceiver(remoteMcpStateReceiver);
        } catch (Exception ignored) {
            // 未注册时忽略
        }
        super.onStop();
    }

    private void refreshRemoteMcpBadge() {
        if (textSettingsMcpState == null) {
            return;
        }
        int state = RemoteMcpStatus.getState();
        String hint = RemoteMcpStatus.getShortHint();
        if (state == RemoteMcpStatus.STATE_PAIRED) {
            textSettingsMcpState.setBackgroundResource(R.drawable.bg_pill_danger);
            textSettingsMcpState.setTextColor(ContextCompat.getColor(this, R.color.danger));
            textSettingsMcpState.setText(!TextUtils.isEmpty(hint) ? hint : "已连接");
        } else if (state == RemoteMcpStatus.STATE_WAITING_PAIR) {
            textSettingsMcpState.setBackgroundResource(R.drawable.bg_pill_warn);
            textSettingsMcpState.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            textSettingsMcpState.setText(!TextUtils.isEmpty(hint) ? hint : "待配对");
        } else {
            textSettingsMcpState.setBackgroundResource(R.drawable.bg_pill_muted);
            textSettingsMcpState.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            textSettingsMcpState.setText(!TextUtils.isEmpty(hint) ? hint : "已关闭");
        }
    }

    /**
     * 显式拉起 XCDiagnostic；未安装或组件不可用时写入底栏 log。
     */
    private void openDiagnostic() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        intent.setComponent(DIAGNOSTIC_MAIN);
        try {
            startActivity(intent);
            setLog("已打开 Diagnostic");
        } catch (ActivityNotFoundException e) {
            setLog("Diagnostic 未安装或无法启动");
        } catch (Exception e) {
            String msg = e.getMessage();
            setLog("打开 Diagnostic 失败: " + (msg != null ? msg : e.getClass().getSimpleName()));
        }
    }

    /**
     * 二次确认后调用 {@link PowerManager#reboot(String)} 重启本机。
     * 需 Manifest REBOOT + system UID；失败时写底栏，不吞异常细节。
     */
    private void confirmRebootIhu() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.settings_reboot_title)
                .setMessage(R.string.settings_reboot_msg)
                .setPositiveButton(R.string.app_dlg_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        rebootIhu();
                    }
                })
                .setNegativeButton(R.string.app_dlg_cancel, null)
                .show();
    }

    /** 立即请求系统重启；正常路径进程会被干掉，走到 catch 才是失败。 */
    private void rebootIhu() {
        setLog("正在重启车机…");
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) {
                setLog("重启失败: PowerManager 不可用");
                return;
            }
            pm.reboot(null);
        } catch (Exception e) {
            String msg = e.getMessage();
            setLog("重启失败: " + (msg != null ? msg : e.getClass().getSimpleName()));
        }
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    private void checkUpdate() {
        if (!tryBeginBusy()) {
            return;
        }
        setLog("检测自更新…");
        io.execute(() -> {
            try {
                UpdateChecker.UpdateInfo info =
                        updateChecker.check(UpdateChecker.DEFAULT_BASE);
                mainHandler.post(() -> {
                    lastUpdateInfo = info;
                    textUpdateStatus.setText(info.message);
                    btnDownloadUpdate.setEnabled(info.updateAvailable
                            || (info.apkUrl != null && !info.apkUrl.isEmpty()));
                    setLog(info.message);
                    endBusy();
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    textUpdateStatus.setText("失败: " + e.getMessage());
                    setLog("检测失败: " + e.getMessage());
                    endBusy();
                });
            }
        });
    }

    private void downloadAndInstallUpdate() {
        if (lastUpdateInfo == null || lastUpdateInfo.apkUrl == null) {
            setLog("请先检测更新");
            return;
        }
        if (!tryBeginBusy()) {
            return;
        }
        final String apkUrl = lastUpdateInfo.apkUrl;
        setLog("开始下载…");
        io.execute(() -> {
            try {
                File apk = installer.download(apkUrl, "self-update.apk", line ->
                        mainHandler.post(() -> setLog(line)));
                String result = installer.installApk(apk, line ->
                        mainHandler.post(() -> setLog(line)));
                mainHandler.post(() -> {
                    setLog(result);
                    endBusy();
                    InstallResultUi.showFromInstallResult(SettingsActivity.this, result);
                });
            } catch (Exception e) {
                mainHandler.post(() -> {
                    setLog("失败: " + e.getMessage());
                    endBusy();
                    InstallResultUi.show(SettingsActivity.this, false,
                            "安装失败：" + e.getMessage());
                });
            }
        });
    }

    private boolean tryBeginBusy() {
        if (busy) {
            setLog("忙，请稍候…");
            return false;
        }
        busy = true;
        return true;
    }

    private void endBusy() {
        busy = false;
    }

    private void setLog(String text) {
        if (text == null) {
            return;
        }
        // 底栏单行摘要；过长截断尾部
        String one = text.replace('\n', ' ').trim();
        if (one.length() > 160) {
            one = one.substring(0, 157) + "…";
        }
        textSettingsLog.setText(one);
    }
}
