package com.uestcit.download.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.uestcit.download.R;
import com.uestcit.download.UiChrome;
import com.uestcit.download.remote.adb.AdbKeyManager;
import com.uestcit.download.remote.adb.DualCommandExecutor;
import com.uestcit.download.remote.adb.WirelessAdbHelper;
import com.uestcit.download.remote.ui.UiHierarchyEngine;

import org.json.JSONObject;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 远程 MCP 调试控制页（1920×1080 横屏现代双栏座舱布局）：
 * - 左栏：总开关（含首次安全确认弹窗）、一次性 8 位配对码、刷新、续期、二维码、自定义转发 URL 与接入密钥、LAN 地址
 * - 右栏：一键开无线 ADB 5555、一键授权环回密钥、一键开无障碍 UI 树、三项权限门闸、15/30/60 分钟时长、实时审计日志
 */
public final class RemoteMcpActivity extends AppCompatActivity {

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();

    private RemoteMcpConfig config;
    private WirelessAdbHelper wirelessAdb;
    private AdbKeyManager adbKeyManager;
    private UiHierarchyEngine uiHierarchyEngine;
    private RemoteAuditLog auditLog;

    private LinearLayout cardSession;
    private TextView tvStatePill;
    private TextView tvRelayBadge;
    private Button btnToggleService;
    private TextView tvPairedBanner;
    private TextView tvPairCode;
    private TextView tvCountdown;
    private Button btnRefreshCode;
    private Button btnExtendTtl;
    private View layoutQrBox;
    private ImageView ivPairQr;

    private EditText etRelayUrl;
    private EditText etRelaySecret;
    private Button btnSaveRelay;
    private TextView tvRelayStatus;
    private TextView tvLanInfo;

    private Button btnEnableAdb;
    private TextView tvAdbStatus;
    private Button btnAuthKey;
    private TextView tvKeyStatus;
    private Button btnEnableA11y;
    private TextView tvA11yStatus;

    private SwitchCompat swAllowShell;
    private SwitchCompat swAllowInput;
    private SwitchCompat swAllowWrite;
    private Button btnTtl15;
    private Button btnTtl30;
    private Button btnTtl60;

    private TextView tvAuditLog;
    private Button btnClearLog;

    private String lastQrPayload = "";
    private Bitmap lastQrBitmap;
    private boolean receiverRegistered = false;
    private boolean bindingSwitches = false;
    private int capabilityTickCount = 0;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUiState();
            refreshCapabilitiesAsync();
        }
    };

    private final RemoteAuditLog.Listener auditListener = new RemoteAuditLog.Listener() {
        @Override
        public void onAuditLogUpdated() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!isFinishing()) {
                        refreshAuditLogView();
                    }
                }
            });
        }
    };

    private final Runnable uiTicker = new Runnable() {
        @Override
        public void run() {
            if (isFinishing()) {
                return;
            }
            refreshUiState();
            capabilityTickCount++;
            if (capabilityTickCount % 3 == 0) {
                refreshCapabilitiesAsync();
            }
            mainHandler.postDelayed(this, 1000L);
        }
    };

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_remote_mcp);
        UiChrome.applyCockpitChrome(this, R.id.header_bar);

        config = new RemoteMcpConfig(this);
        wirelessAdb = new WirelessAdbHelper(this);
        adbKeyManager = new AdbKeyManager(this);
        DualCommandExecutor dualExecutor = new DualCommandExecutor(this, wirelessAdb, adbKeyManager);
        uiHierarchyEngine = new UiHierarchyEngine(this, dualExecutor);
        auditLog = RemoteMcpService.getSharedAuditLog();

        bindViews();
        bindInputsAndListeners();
        refreshUiState();
        refreshCapabilitiesAsync();
        refreshAuditLogView();
    }

    @Override
    protected void onStart() {
        super.onStart();
        registerStateReceiver();
        auditLog.addListener(auditListener);
        mainHandler.removeCallbacks(uiTicker);
        mainHandler.post(uiTicker);
        refreshCapabilitiesAsync();
        refreshAuditLogView();
    }

    @Override
    protected void onStop() {
        super.onStop();
        mainHandler.removeCallbacks(uiTicker);
        auditLog.removeListener(auditListener);
        unregisterStateReceiver();
    }

    @Override
    protected void onDestroy() {
        bgExecutor.shutdownNow();
        if (lastQrBitmap != null && !lastQrBitmap.isRecycled()) {
            lastQrBitmap.recycle();
            lastQrBitmap = null;
        }
        super.onDestroy();
    }

    private void bindViews() {
        Button btnBack = findViewById(R.id.btn_back);
        btnBack.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });

        cardSession = findViewById(R.id.card_session);
        tvStatePill = findViewById(R.id.tv_state_pill);
        tvRelayBadge = findViewById(R.id.tv_relay_badge);
        btnToggleService = findViewById(R.id.btn_toggle_service);
        tvPairedBanner = findViewById(R.id.tv_paired_banner);
        tvPairCode = findViewById(R.id.tv_pair_code);
        tvCountdown = findViewById(R.id.tv_countdown);
        btnRefreshCode = findViewById(R.id.btn_refresh_code);
        btnExtendTtl = findViewById(R.id.btn_extend_ttl);
        layoutQrBox = findViewById(R.id.layout_qr_box);
        ivPairQr = findViewById(R.id.iv_pair_qr);

        etRelayUrl = findViewById(R.id.et_relay_url);
        etRelaySecret = findViewById(R.id.et_relay_secret);
        btnSaveRelay = findViewById(R.id.btn_save_relay);
        tvRelayStatus = findViewById(R.id.tv_relay_status);
        tvLanInfo = findViewById(R.id.tv_lan_info);

        btnEnableAdb = findViewById(R.id.btn_enable_adb);
        tvAdbStatus = findViewById(R.id.tv_adb_status);
        btnAuthKey = findViewById(R.id.btn_auth_key);
        tvKeyStatus = findViewById(R.id.tv_key_status);
        btnEnableA11y = findViewById(R.id.btn_enable_a11y);
        tvA11yStatus = findViewById(R.id.tv_a11y_status);

        swAllowShell = findViewById(R.id.sw_allow_shell);
        swAllowInput = findViewById(R.id.sw_allow_input);
        swAllowWrite = findViewById(R.id.sw_allow_write);
        btnTtl15 = findViewById(R.id.btn_ttl_15);
        btnTtl30 = findViewById(R.id.btn_ttl_30);
        btnTtl60 = findViewById(R.id.btn_ttl_60);

        tvAuditLog = findViewById(R.id.tv_audit_log);
        btnClearLog = findViewById(R.id.btn_clear_log);
    }

    private void bindInputsAndListeners() {
        etRelayUrl.setText(config.getRelayUrl());
        etRelaySecret.setText(config.getRelaySecret());

        bindingSwitches = true;
        swAllowShell.setChecked(config.isAllowShell());
        swAllowInput.setChecked(config.isAllowInput());
        swAllowWrite.setChecked(config.isAllowWrite());
        bindingSwitches = false;

        updateTtlButtons(config.getTtlMinutes());

        btnToggleService.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (RemoteMcpStatus.isRunning()) {
                    RemoteMcpService.requestStop(RemoteMcpActivity.this);
                    Toast.makeText(RemoteMcpActivity.this, "已立即断开并关闭远程 MCP", Toast.LENGTH_SHORT).show();
                } else {
                    saveRelayFieldsQuietly();
                    if (!config.isFirstConfirmAccepted()) {
                        showFirstStartConfirmDialog();
                    } else {
                        RemoteMcpService.requestStart(RemoteMcpActivity.this);
                    }
                }
            }
        });

        btnRefreshCode.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (RemoteMcpStatus.getState() == RemoteMcpStatus.STATE_WAITING_PAIR) {
                    RemoteMcpService.requestRefreshCode(RemoteMcpActivity.this);
                }
            }
        });

        btnExtendTtl.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (RemoteMcpStatus.isRunning()) {
                    RemoteMcpService.requestExtendTtl(RemoteMcpActivity.this, 30);
                    Toast.makeText(RemoteMcpActivity.this, "会话有效期已延长 +30 分钟", Toast.LENGTH_SHORT).show();
                }
            }
        });

        btnSaveRelay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveRelayFieldsQuietly();
                String normalized = RemoteMcpConfig.normalizeRelayWsUrl(config.getRelayUrl());
                if (RemoteMcpStatus.isRunning()) {
                    RemoteMcpService.requestReconnectRelay(RemoteMcpActivity.this);
                    Toast.makeText(RemoteMcpActivity.this,
                            normalized.isEmpty() ? "已切为仅局域网直连" : "已保存并重连转发服务器",
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(RemoteMcpActivity.this, "转发配置已保存", Toast.LENGTH_SHORT).show();
                }
                refreshUiState();
            }
        });

        btnEnableAdb.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnEnableAdb.setEnabled(false);
                tvAdbStatus.setText("开启中…");
                runBg(new Runnable() {
                    @Override
                    public void run() {
                        final JSONObject res = wirelessAdb.enableWireless();
                        auditLog.info("ui", "手动开启无线 ADB 5555：" + res.optString("message", ""));
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing()) {
                                    btnEnableAdb.setEnabled(true);
                                    Toast.makeText(RemoteMcpActivity.this,
                                            res.optString("message", "操作完成"), Toast.LENGTH_LONG).show();
                                    refreshCapabilitiesAsync();
                                }
                            }
                        });
                    }
                });
            }
        });

        btnAuthKey.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnAuthKey.setEnabled(false);
                tvKeyStatus.setText("授权中…");
                runBg(new Runnable() {
                    @Override
                    public void run() {
                        final JSONObject res = adbKeyManager.authorizeLocalKey();
                        auditLog.info("ui", "手动预授权环回 ADB 密钥：" + res.optString("message", ""));
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing()) {
                                    btnAuthKey.setEnabled(true);
                                    Toast.makeText(RemoteMcpActivity.this,
                                            res.optString("message", "操作完成"), Toast.LENGTH_LONG).show();
                                    refreshCapabilitiesAsync();
                                }
                            }
                        });
                    }
                });
            }
        });

        btnEnableA11y.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                btnEnableA11y.setEnabled(false);
                tvA11yStatus.setText("开启中…");
                runBg(new Runnable() {
                    @Override
                    public void run() {
                        String msg;
                        try {
                            JSONObject res = uiHierarchyEngine.enableAccessibility();
                            msg = res.optString("message", res.optBoolean("ok", false)
                                    ? "无障碍服务已写入启用名单" : "开启失败");
                        } catch (Throwable t) {
                            msg = "开启无障碍失败：" + WirelessAdbHelper.describeThrowable(t);
                        }
                        final String finalMsg = msg;
                        auditLog.info("ui", "手动开启无障碍 UI 树：" + finalMsg);
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing()) {
                                    btnEnableA11y.setEnabled(true);
                                    Toast.makeText(RemoteMcpActivity.this, finalMsg, Toast.LENGTH_LONG).show();
                                    refreshCapabilitiesAsync();
                                }
                            }
                        });
                    }
                });
            }
        });

        CompoundButton.OnCheckedChangeListener gateListener = new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                if (bindingSwitches) {
                    return;
                }
                int id = buttonView.getId();
                if (id == R.id.sw_allow_shell) {
                    config.setAllowShell(isChecked);
                    auditLog.info("gate", "Shell/ADB 权限门闸 → " + (isChecked ? "允许" : "禁止"));
                } else if (id == R.id.sw_allow_input) {
                    config.setAllowInput(isChecked);
                    auditLog.info("gate", "远程触控/按键门闸 → " + (isChecked ? "允许" : "禁止"));
                } else if (id == R.id.sw_allow_write) {
                    config.setAllowWrite(isChecked);
                    auditLog.info("gate", "写入/系统修改门闸 → " + (isChecked ? "允许" : "禁止"));
                }
            }
        };
        swAllowShell.setOnCheckedChangeListener(gateListener);
        swAllowInput.setOnCheckedChangeListener(gateListener);
        swAllowWrite.setOnCheckedChangeListener(gateListener);

        View.OnClickListener ttlClick = new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int mins = 30;
                int id = v.getId();
                if (id == R.id.btn_ttl_15) {
                    mins = 15;
                } else if (id == R.id.btn_ttl_60) {
                    mins = 60;
                }
                config.setTtlMinutes(mins);
                updateTtlButtons(mins);
                auditLog.info("config", "默认会话时长设为 " + mins + " 分钟");
            }
        };
        btnTtl15.setOnClickListener(ttlClick);
        btnTtl30.setOnClickListener(ttlClick);
        btnTtl60.setOnClickListener(ttlClick);

        btnClearLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                auditLog.clear();
            }
        });
    }

    private void showFirstStartConfirmDialog() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.remote_confirm_title)
                .setMessage(R.string.remote_confirm_message)
                .setPositiveButton(R.string.remote_confirm_ok, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        config.setFirstConfirmAccepted(true);
                        RemoteMcpService.requestStart(RemoteMcpActivity.this);
                    }
                })
                .setNegativeButton(R.string.remote_confirm_cancel, null)
                .show();
    }

    private void saveRelayFieldsQuietly() {
        String url = etRelayUrl.getText() == null ? "" : etRelayUrl.getText().toString().trim();
        String secret = etRelaySecret.getText() == null ? "" : etRelaySecret.getText().toString().trim();
        config.setRelayUrl(url);
        config.setRelaySecret(secret);
    }

    private void refreshUiState() {
        RemoteMcpService svc = RemoteMcpService.getActiveInstance();
        PairingSessionManager.Snapshot snap = svc != null ? svc.getSessionSnapshot() : null;
        int state = RemoteMcpStatus.getState();

        if (state == RemoteMcpStatus.STATE_PAIRED) {
            cardSession.setBackgroundResource(R.drawable.bg_card_danger);
            tvStatePill.setBackgroundResource(R.drawable.bg_pill_danger);
            tvStatePill.setText(R.string.remote_state_paired);
            tvStatePill.setTextColor(ContextCompat.getColor(this, R.color.text_primary));

            btnToggleService.setBackgroundResource(R.drawable.bg_btn_danger);
            btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            btnToggleService.setText(R.string.remote_btn_stop_service);

            String peer = snap != null && !snap.peerName.isEmpty()
                    ? snap.peerName : RemoteMcpStatus.getPeerName();
            String mode = (snap != null && "relay".equals(snap.transportMode)) ? "公网转发" : "局域网直连";
            tvPairedBanner.setVisibility(View.VISIBLE);
            tvPairedBanner.setText("● 全屏红框警戒中 · 客户端："
                    + (peer == null || peer.isEmpty() ? "Remote-MCP" : peer) + "（" + mode + "）");

            tvPairCode.setText("已消费作废");
            tvPairCode.setTextColor(ContextCompat.getColor(this, R.color.danger));
            String remText = snap != null ? snap.formatRemainingMmSs() : formatRemaining(RemoteMcpStatus.getExpiresAtMs());
            tvCountdown.setText("会话剩余时间：" + remText);

            btnRefreshCode.setEnabled(false);
            btnRefreshCode.setAlpha(0.45f);
            btnExtendTtl.setEnabled(true);
            btnExtendTtl.setAlpha(1f);
            layoutQrBox.setVisibility(View.INVISIBLE);
        } else if (state == RemoteMcpStatus.STATE_WAITING_PAIR) {
            cardSession.setBackgroundResource(R.drawable.bg_card);
            tvStatePill.setBackgroundResource(R.drawable.bg_pill_warn);
            tvStatePill.setText(R.string.remote_state_waiting);
            tvStatePill.setTextColor(ContextCompat.getColor(this, R.color.text_primary));

            btnToggleService.setBackgroundResource(R.drawable.bg_btn_danger);
            btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            btnToggleService.setText(R.string.remote_btn_stop_service);

            tvPairedBanner.setVisibility(View.GONE);
            String codeDisp = snap != null && !snap.pairCodeDisplay.isEmpty()
                    ? snap.pairCodeDisplay : RemoteMcpStatus.getPairCodeDisplay();
            tvPairCode.setText(codeDisp.isEmpty() ? "---- ----" : codeDisp);
            tvPairCode.setTextColor(ContextCompat.getColor(this, R.color.accent));

            String remText = snap != null ? snap.formatRemainingMmSs() : formatRemaining(RemoteMcpStatus.getExpiresAtMs());
            tvCountdown.setText("等待配对 · 剩余 " + remText);

            btnRefreshCode.setEnabled(true);
            btnRefreshCode.setAlpha(1f);
            btnExtendTtl.setEnabled(true);
            btnExtendTtl.setAlpha(1f);
            layoutQrBox.setVisibility(View.VISIBLE);
            updatePairQrAsync(codeDisp);
        } else {
            cardSession.setBackgroundResource(R.drawable.bg_card);
            tvStatePill.setBackgroundResource(R.drawable.bg_pill_muted);
            tvStatePill.setText(R.string.remote_state_stopped);
            tvStatePill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));

            btnToggleService.setBackgroundResource(R.drawable.bg_btn_accent);
            btnToggleService.setTextColor(ContextCompat.getColor(this, R.color.bg));
            btnToggleService.setText(R.string.remote_btn_start_service);

            tvPairedBanner.setVisibility(View.GONE);
            tvPairCode.setText(R.string.remote_pair_code_placeholder);
            tvPairCode.setTextColor(ContextCompat.getColor(this, R.color.text_muted));
            tvCountdown.setText(R.string.remote_countdown_stopped);

            btnRefreshCode.setEnabled(false);
            btnRefreshCode.setAlpha(0.45f);
            btnExtendTtl.setEnabled(false);
            btnExtendTtl.setAlpha(0.45f);
            layoutQrBox.setVisibility(View.INVISIBLE);
        }

        // 转发状态与顶栏徽章
        String cfgUrl = config.getRelayUrl();
        if (svc != null && !cfgUrl.isEmpty()) {
            RelayWsClient.Status rStatus = svc.getRelayStatus();
            String rDetail = svc.getRelayStatusDetail();
            tvRelayStatus.setText("转发状态：" + rDetail);
            tvRelayBadge.setVisibility(View.VISIBLE);
            if (rStatus == RelayWsClient.Status.CONNECTED_WAITING
                    || rStatus == RelayWsClient.Status.CONNECTED_PAIRED) {
                tvRelayBadge.setBackgroundResource(R.drawable.bg_pill_ok);
                tvRelayBadge.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
                tvRelayBadge.setText("转发在线");
            } else if (rStatus == RelayWsClient.Status.CONNECTING
                    || rStatus == RelayWsClient.Status.RECONNECTING) {
                tvRelayBadge.setBackgroundResource(R.drawable.bg_pill_warn);
                tvRelayBadge.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
                tvRelayBadge.setText("转发连接中");
            } else {
                tvRelayBadge.setBackgroundResource(R.drawable.bg_pill_muted);
                tvRelayBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
                tvRelayBadge.setText("转发离线");
            }
        } else if (!cfgUrl.isEmpty()) {
            tvRelayBadge.setVisibility(View.GONE);
            tvRelayStatus.setText("已配置转发：" + RemoteMcpConfig.normalizeRelayWsUrl(cfgUrl) + "（开启服务后自动连接）");
        } else {
            tvRelayBadge.setVisibility(View.GONE);
            tvRelayStatus.setText("未配置公网转发地址，当前仅启用局域网/USB 直连模式");
        }

        // 局域网与 USB 转发地址
        int port = (svc != null && svc.getLanBoundPort() > 0) ? svc.getLanBoundPort() : config.getLanPort();
        List<String> ips = WirelessAdbHelper.getLocalIpv4Addresses();
        String ipLine = ips.isEmpty() ? "<未连接局域网>" : ("http://" + ips.get(0) + ":" + port);
        tvLanInfo.setText("LAN: " + ipLine + "\nUSB: adb forward tcp:" + port + " tcp:" + port);
    }

    private void refreshCapabilitiesAsync() {
        runBg(new Runnable() {
            @Override
            public void run() {
                final boolean port5555 = WirelessAdbHelper.isPort5555Open();
                final boolean keyInFile = adbKeyManager.isKeyInAdbKeysFile();
                final boolean hasKey = adbKeyManager.hasPersistedKey();
                final boolean a11yRunning = uiHierarchyEngine.isAccessibilityRunning();

                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing()) {
                            return;
                        }
                        if (port5555) {
                            tvAdbStatus.setText("5555 已监听");
                            tvAdbStatus.setBackgroundResource(R.drawable.bg_pill_ok);
                            tvAdbStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_primary));
                        } else {
                            tvAdbStatus.setText("未开启");
                            tvAdbStatus.setBackgroundResource(R.drawable.bg_pill_muted);
                            tvAdbStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_secondary));
                        }

                        if (keyInFile) {
                            tvKeyStatus.setText("已预授权");
                            tvKeyStatus.setBackgroundResource(R.drawable.bg_pill_ok);
                            tvKeyStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_primary));
                        } else if (hasKey) {
                            tvKeyStatus.setText("已生成待授权");
                            tvKeyStatus.setBackgroundResource(R.drawable.bg_pill_warn);
                            tvKeyStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_primary));
                        } else {
                            tvKeyStatus.setText("未生成");
                            tvKeyStatus.setBackgroundResource(R.drawable.bg_pill_muted);
                            tvKeyStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_secondary));
                        }

                        if (a11yRunning) {
                            tvA11yStatus.setText("运行中");
                            tvA11yStatus.setBackgroundResource(R.drawable.bg_pill_ok);
                            tvA11yStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_primary));
                        } else {
                            tvA11yStatus.setText("未开启");
                            tvA11yStatus.setBackgroundResource(R.drawable.bg_pill_muted);
                            tvA11yStatus.setTextColor(ContextCompat.getColor(RemoteMcpActivity.this, R.color.text_secondary));
                        }
                    }
                });
            }
        });
    }

    private void updatePairQrAsync(final String displayCode) {
        if (displayCode == null || displayCode.isEmpty()) {
            return;
        }
        String relayHttp = RemoteMcpConfig.normalizeRelayHttpBase(config.getRelayUrl());
        List<String> ips = WirelessAdbHelper.getLocalIpv4Addresses();
        String lanUrl = ips.isEmpty() ? "" : ("http://" + ips.get(0) + ":" + config.getLanPort());
        JSONObject payload = new JSONObject();
        try {
            payload.put("pairCode", displayCode);
            if (!relayHttp.isEmpty()) {
                payload.put("relayUrl", relayHttp);
            }
            if (!lanUrl.isEmpty()) {
                payload.put("lanUrl", lanUrl);
            }
        } catch (Exception ignored) {
            // ignore
        }
        final String content = payload.toString();
        if (content.equals(lastQrPayload)) {
            return;
        }
        lastQrPayload = content;
        runBg(new Runnable() {
            @Override
            public void run() {
                try {
                    final Bitmap bmp = encodeQrBitmap(content, 320);
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing()) {
                                bmp.recycle();
                                return;
                            }
                            Bitmap prev = lastQrBitmap;
                            lastQrBitmap = bmp;
                            ivPairQr.setImageBitmap(bmp);
                            if (prev != null && !prev.isRecycled()) {
                                prev.recycle();
                            }
                        }
                    });
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        });
    }

    private void updateTtlButtons(int activeMinutes) {
        styleTtlButton(btnTtl15, activeMinutes == 15);
        styleTtlButton(btnTtl30, activeMinutes == 30);
        styleTtlButton(btnTtl60, activeMinutes == 60);
    }

    private void styleTtlButton(Button btn, boolean active) {
        if (active) {
            btn.setBackgroundResource(R.drawable.bg_btn_accent);
            btn.setTextColor(ContextCompat.getColor(this, R.color.bg));
        } else {
            btn.setBackgroundResource(R.drawable.bg_btn_ghost);
            btn.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        }
    }

    private void refreshAuditLogView() {
        String text = auditLog.formatRecentText(80);
        if (text.isEmpty()) {
            tvAuditLog.setText(R.string.remote_log_empty);
        } else {
            tvAuditLog.setText(text);
        }
    }

    private void registerStateReceiver() {
        if (receiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(RemoteMcpStatus.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void unregisterStateReceiver() {
        if (!receiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(stateReceiver);
        } catch (Throwable ignored) {
            // ignore
        }
        receiverRegistered = false;
    }

    private void runBg(Runnable task) {
        if (!bgExecutor.isShutdown()) {
            try {
                bgExecutor.execute(task);
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private static String formatRemaining(long expiresAtMs) {
        long remMs = Math.max(0L, expiresAtMs - System.currentTimeMillis());
        long totalSec = (remMs + 999L) / 1000L;
        return String.format(Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L);
    }

    private static Bitmap encodeQrBitmap(String content, int sizePx) throws Exception {
        int size = Math.max(200, sizePx);
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 1);
        BitMatrix matrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints);
        int w = matrix.getWidth();
        int h = matrix.getHeight();
        int[] pixels = new int[w * h];
        for (int y = 0; y < h; y++) {
            int offset = y * w;
            for (int x = 0; x < w; x++) {
                pixels[offset + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
            }
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
        return bmp;
    }
}
