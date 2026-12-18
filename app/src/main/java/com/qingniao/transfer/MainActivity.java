package com.qingniao.transfer;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.qingniao.transfer.core.DeviceInfo;
import com.qingniao.transfer.core.Protocol;
import com.qingniao.transfer.core.TransferListener;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** 青鸟快传 Android 主界面：发现设备、发起/接受连接、管理待传输列表并展示传输进度。 */
public class MainActivity extends AppCompatActivity implements TransferManager.Listener {

    private TransferManager manager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // 主界面视图
    private TextView statusPill;
    private LinearLayout netBanner;
    private TextView myName;
    private TextView myIp;
    private TextView saveDirText;
    private View disconnectedSection;
    private View connectedSection;
    private LinearLayout devicesContainer;
    private View deviceEmpty;
    private ImageButton refreshBtn;
    private EditText manualIp;
    private MaterialButton manualConnectBtn;
    private ImageView peerAvatar;
    private TextView peerName;
    private TextView peerMeta;
    private MaterialButton disconnectBtn;
    private LinearLayout transferPanels;
    private CheckBox selectAll;
    private TextView pendingCount;
    private MaterialButton deleteSelectedBtn;
    private MaterialButton clearAllBtn;
    private View pendingEmpty;
    private LinearLayout pendingList;
    private MaterialButton addFilesBtn;
    private TextView pendingSize;
    private TextView pendingSummary;
    private MaterialButton addMoreBtn;
    private MaterialButton sendBtn;

    // 状态
    private final List<PendingFile> pending = new ArrayList<>();
    private boolean connected = false;
    private boolean pendingBusy = false;
    private String lastConnectingKey = null;
    private Panel sendPanel;
    private Panel receivePanel;
    private boolean tickerRunning = false;

    // 弹窗
    private AlertDialog storageDialog;
    private AlertDialog incomingDialog;
    private String incomingRequestId = null;
    private TransferManager.IncomingRequest pendingIncoming = null;

    // 权限请求标记
    private boolean pendingUseDefaultAfterPerm = false;
    private boolean resumed = false;
    private boolean notifPermissionAsked = false;

    private final ActivityResultLauncher<String[]> openFilesLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenMultipleDocuments(), this::onFilesPicked);

    private final ActivityResultLauncher<Uri> openTreeLauncher =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), this::onTreePicked);

    private final ActivityResultLauncher<String> storagePermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), this::onStoragePermissionResult);

    private final ActivityResultLauncher<String> notifPermLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
            });

    // ===================== 生命周期 =====================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        manager = TransferManager.get(this);
        setContentView(R.layout.activity_main);
        bindViews();
        setupListeners();
        manager.setListener(this);
        renderLocalInfo();
        renderDevices();
        onSessionChanged();
        if (!manager.isConfigured()) {
            showStorageDialog(true, null);
        }
        manager.refreshDevices();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (manager != null) manager.ensureKeepAlive();
        if (pendingIncoming != null) {
            TransferManager.IncomingRequest req = pendingIncoming;
            pendingIncoming = null;
            showIncomingDialog(req);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mainHandler.removeCallbacksAndMessages(null);
        if (manager != null) {
            manager.clearListener(this);
            if (isFinishing()) manager.shutdown();
        }
    }

    @Override
    public void onBackPressed() {
        if (connected || manager.isTransferActive()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("退出青鸟快传？")
                    .setMessage("退出会断开当前连接；如果正在传输文件，未完成的文件会被清理。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("退出", (d, w) -> {
                        manager.disconnect();
                        finish();
                    })
                    .show();
            return;
        }
        super.onBackPressed();
    }

    // ===================== 视图绑定 =====================

    private void bindViews() {
        statusPill = findViewById(R.id.statusPill);
        netBanner = findViewById(R.id.netBanner);
        myName = findViewById(R.id.myName);
        myIp = findViewById(R.id.myIp);
        saveDirText = findViewById(R.id.saveDirText);
        disconnectedSection = findViewById(R.id.disconnectedSection);
        connectedSection = findViewById(R.id.connectedSection);
        devicesContainer = findViewById(R.id.devicesContainer);
        deviceEmpty = findViewById(R.id.deviceEmpty);
        refreshBtn = findViewById(R.id.refreshBtn);
        manualIp = findViewById(R.id.manualIp);
        manualConnectBtn = findViewById(R.id.manualConnectBtn);
        peerAvatar = findViewById(R.id.peerAvatar);
        peerName = findViewById(R.id.peerName);
        peerMeta = findViewById(R.id.peerMeta);
        disconnectBtn = findViewById(R.id.disconnectBtn);
        transferPanels = findViewById(R.id.transferPanels);
        selectAll = findViewById(R.id.selectAll);
        pendingCount = findViewById(R.id.pendingCount);
        deleteSelectedBtn = findViewById(R.id.deleteSelectedBtn);
        clearAllBtn = findViewById(R.id.clearAllBtn);
        pendingEmpty = findViewById(R.id.pendingEmpty);
        pendingList = findViewById(R.id.pendingList);
        addFilesBtn = findViewById(R.id.addFilesBtn);
        pendingSize = findViewById(R.id.pendingSize);
        pendingSummary = findViewById(R.id.pendingSummary);
        addMoreBtn = findViewById(R.id.addMoreBtn);
        sendBtn = findViewById(R.id.sendBtn);
    }

    private void setupListeners() {
        findViewById(R.id.saveLocationBtn).setOnClickListener(v -> showStorageDialog(false, null));
        refreshBtn.setOnClickListener(v -> {
            manager.refreshDevices();
            refreshBtn.animate().rotationBy(360f).setDuration(600).start();
        });
        manualConnectBtn.setOnClickListener(v -> onManualConnect());
        manualIp.setOnEditorActionListener((v, actionId, event) -> {
            onManualConnect();
            return true;
        });
        disconnectBtn.setOnClickListener(v -> requestDisconnect());
        addFilesBtn.setOnClickListener(v -> pickFiles());
        addMoreBtn.setOnClickListener(v -> pickFiles());
        sendBtn.setOnClickListener(v -> showConfirmSendDialog());
        deleteSelectedBtn.setOnClickListener(v -> deleteSelected());
        clearAllBtn.setOnClickListener(v -> clearAll());
    }

    // ===================== 本机信息与配置 =====================

    private void renderLocalInfo() {
        myName.setText(manager.getDeviceName());
        myIp.setText(manager.hasLan() ? manager.getPrimaryIp() : getString(R.string.no_lan));
        netBanner.setVisibility(manager.hasLan() ? View.GONE : View.VISIBLE);
        saveDirText.setText(shortenPath(manager.getSaveLabel(), 30));
    }

    @Override
    public void onNetworkChanged() {
        if (isFinishing() || isDestroyed()) return;
        renderLocalInfo();
    }

    @Override
    public void onConfigChanged() {
        if (isFinishing() || isDestroyed()) return;
        renderLocalInfo();
        if (manager.isConfigured() && storageDialog != null && storageDialog.isShowing()) {
            storageDialog.dismiss();
        }
    }

    // ===================== 保存位置弹窗 =====================

    private void showStorageDialog(final boolean firstRun, String errorMsg) {
        if (isFinishing() || isDestroyed()) return;
        if (storageDialog != null && storageDialog.isShowing()) storageDialog.dismiss();
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_storage, null);
        TextView title = v.findViewById(R.id.dlgStorageTitle);
        TextView desc = v.findViewById(R.id.dlgStorageDesc);
        TextView pathLabel = v.findViewById(R.id.dlgStoragePathLabel);
        TextView pathValue = v.findViewById(R.id.dlgStoragePath);
        TextView err = v.findViewById(R.id.dlgStorageError);
        if (firstRun) {
            title.setText("选择接收文件的保存位置");
            desc.setText("首次使用需要先确定接收到的文件保存到哪里。之后可以随时点击上方的保存位置进行修改。");
            pathLabel.setText("默认位置（推荐）");
            pathValue.setText(manager.getDefaultSaveLabel());
        } else {
            title.setText("接收文件保存位置");
            desc.setText("对方发送过来的文件会保存到这个文件夹。修改后，新接收的文件会保存到新位置。");
            pathLabel.setText("当前保存位置");
            pathValue.setText(manager.getSaveLabel());
        }
        if (errorMsg != null && !errorMsg.isEmpty()) {
            err.setText(errorMsg);
            err.setVisibility(View.VISIBLE);
        }
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(this)
                .setView(v)
                .setCancelable(!firstRun)
                .setPositiveButton("使用默认位置", (d, w) -> applyDefaultStorage());
        if (firstRun) {
            b.setNegativeButton("选择其他文件夹", (d, w) -> chooseStorageFolder());
        } else {
            b.setNegativeButton("取消", null);
            b.setNeutralButton("选择其他文件夹", (d, w) -> chooseStorageFolder());
        }
        AlertDialog dlg = b.create();
        dlg.setCanceledOnTouchOutside(!firstRun);
        storageDialog = dlg;
        dlg.show();
    }

    private void applyDefaultStorage() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingUseDefaultAfterPerm = true;
            storagePermLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            return;
        }
        manager.useDefaultSaveLocation();
        toast("已使用默认保存位置");
    }

    private void onStoragePermissionResult(boolean granted) {
        boolean wasPending = pendingUseDefaultAfterPerm;
        pendingUseDefaultAfterPerm = false;
        if (!wasPending) return;
        if (granted) {
            manager.useDefaultSaveLocation();
            toast("已使用默认保存位置");
        } else {
            showStorageDialog(!manager.isConfigured(), "未授予存储权限，无法保存到下载目录。可以重新授权，或选择其他文件夹。");
        }
    }

    private void chooseStorageFolder() {
        try {
            openTreeLauncher.launch(null);
        } catch (Exception e) {
            showStorageDialog(!manager.isConfigured(), "无法打开文件夹选择器");
        }
    }

    private void onTreePicked(Uri uri) {
        if (isFinishing() || isDestroyed()) return;
        if (uri == null) {
            if (!manager.isConfigured()) {
                showStorageDialog(true, "未选择文件夹，可以先用默认位置");
            }
            return;
        }
        manager.useTreeSaveLocation(uri, (ok, error) -> {
            if (isFinishing() || isDestroyed()) return;
            if (ok) {
                toast("保存位置已更新");
                if (storageDialog != null && storageDialog.isShowing()) storageDialog.dismiss();
            } else {
                showStorageDialog(!manager.isConfigured(), error == null ? "所选文件夹不可用" : error);
            }
        });
    }

    // ===================== 连接请求弹窗 =====================

    private void showIncomingDialog(final TransferManager.IncomingRequest req) {
        if (isFinishing() || isDestroyed()) return;
        if (incomingDialog != null && incomingDialog.isShowing()) {
            if (req.requestId.equals(incomingRequestId)) return;
            incomingDialog.dismiss();
        }
        View v = LayoutInflater.from(this).inflate(R.layout.dialog_incoming, null);
        ImageView icon = v.findViewById(R.id.dlgIncomingIcon);
        TextView name = v.findViewById(R.id.dlgIncomingName);
        TextView meta = v.findViewById(R.id.dlgIncomingMeta);
        icon.setImageResource(platformIcon(req.peer.platform));
        name.setText("「" + req.peer.name + "」");
        meta.setText(platformLabel(req.peer.platform) + " · " + (req.peer.ip == null ? "局域网" : req.peer.ip));

        incomingRequestId = req.requestId;
        final AlertDialog dlg = new MaterialAlertDialogBuilder(this)
                .setView(v)
                .setCancelable(false)
                .setPositiveButton("接受连接", null)
                .setNegativeButton("拒绝", null)
                .create();
        dlg.setCanceledOnTouchOutside(false);
        dlg.setOnShowListener(d -> {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(x -> {
                dlg.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setEnabled(false);
                if (req.requestId.equals(incomingRequestId)) {
                    incomingRequestId = null;
                    incomingDialog = null;
                }
                manager.respondIncoming(req.requestId, true);
                dlg.dismiss();
            });
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(x -> {
                if (req.requestId.equals(incomingRequestId)) {
                    incomingRequestId = null;
                    incomingDialog = null;
                }
                manager.respondIncoming(req.requestId, false);
                dlg.dismiss();
            });
        });
        incomingDialog = dlg;
        dlg.show();
    }

    @Override
    public void onIncomingRequest(TransferManager.IncomingRequest request) {
        if (isFinishing() || isDestroyed()) return;
        if (!resumed) {
            pendingIncoming = request;
            return;
        }
        showIncomingDialog(request);
    }

    @Override
    public void onIncomingCancelled(String requestId, String reason) {
        if (isFinishing() || isDestroyed()) return;
        if (pendingIncoming != null && pendingIncoming.requestId.equals(requestId)) {
            pendingIncoming = null;
        }
        if (incomingDialog != null && requestId.equals(incomingRequestId)) {
            incomingRequestId = null;
            incomingDialog.dismiss();
            incomingDialog = null;
            toast(reason == null || reason.isEmpty() ? "连接请求已取消" : reason);
        }
    }

    // ===================== 设备列表与手动连接 =====================

    private void renderDevices() {
        if (devicesContainer == null) return;
        List<DeviceInfo> list = manager.getDevices();
        TransferManager.SessionState s = manager.getSessionState();
        devicesContainer.removeAllViews();
        deviceEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        LayoutInflater inflater = LayoutInflater.from(this);
        for (DeviceInfo d : list) {
            View row = inflater.inflate(R.layout.item_device, devicesContainer, false);
            ImageView icon = row.findViewById(R.id.deviceIcon);
            TextView name = row.findViewById(R.id.deviceName);
            TextView meta = row.findViewById(R.id.deviceMeta);
            MaterialButton btn = row.findViewById(R.id.deviceConnectBtn);
            icon.setImageResource(platformIcon(d.platform));
            name.setText(d.name == null || d.name.isEmpty() ? "未命名设备" : d.name);
            meta.setText(platformLabel(d.platform) + " · " + d.ip);
            if (s.connected) {
                boolean isPeer = s.peer != null && ((s.peer.deviceId != null && !s.peer.deviceId.isEmpty() && s.peer.deviceId.equals(d.deviceId))
                        || (s.peer.ip != null && s.peer.ip.equals(d.ip) && s.peer.name != null && s.peer.name.equals(d.name)));
                btn.setText(isPeer ? "已连接" : "连接");
                btn.setEnabled(false);
            } else if (s.connecting) {
                boolean isTarget = (s.connectingDeviceId != null && !s.connectingDeviceId.isEmpty() && s.connectingDeviceId.equals(d.deviceId))
                        || (s.connectingIp != null && s.connectingIp.equals(d.ip));
                btn.setText(isTarget ? "等待接受…" : "连接");
                btn.setEnabled(false);
            } else {
                btn.setText("连接");
                btn.setEnabled(true);
                btn.setOnClickListener(v -> manager.connect(d.ip, d));
            }
            devicesContainer.addView(row);
        }
    }

    private void updateManualUi(TransferManager.SessionState s) {
        boolean busy = s.connected || s.connecting;
        manualIp.setEnabled(!busy);
        manualConnectBtn.setEnabled(!busy);
        manualConnectBtn.setText(s.connecting ? "等待接受…" : "连接");
    }

    private void onManualConnect() {
        String ip = manualIp.getText().toString().trim();
        if (ip.isEmpty()) {
            toast("请输入对方设备的 IP 地址");
            manualIp.requestFocus();
            return;
        }
        if (!isValidIpv4(ip)) {
            toast("IP 地址格式不正确，例如 192.168.1.23");
            manualIp.requestFocus();
            return;
        }
        TransferManager.SessionState s = manager.getSessionState();
        if (s.connected || s.connecting) return;
        manager.connect(ip, new DeviceInfo("", ip, "windows", ip, Protocol.TCP_PORT, System.currentTimeMillis()));
        if (manager.getSessionState().connecting) {
            manualIp.setText("");
            manualIp.clearFocus();
        }
    }

    private static boolean isValidIpv4(String ip) {
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            for (int i = 0; i < p.length(); i++) if (!Character.isDigit(p.charAt(i))) return false;
            if (Integer.parseInt(p) > 255) return false;
        }
        return true;
    }

    // ===================== 会话状态 =====================

    @Override
    public void onSessionChanged() {
        if (isFinishing() || isDestroyed()) return;
        TransferManager.SessionState s = manager.getSessionState();
        boolean wasConnected = connected;
        connected = s.connected;

        if (s.connected && s.peer != null) {
            statusPill.setText(getString(R.string.status_connected, s.peer.name));
        } else if (s.connecting) {
            statusPill.setText(getString(R.string.status_connecting, s.connectingName));
        } else {
            statusPill.setText(R.string.status_disconnected);
        }
        updateManualUi(s);
        renderDevices();

        if (s.connected && s.peer != null) {
            disconnectedSection.setVisibility(View.GONE);
            connectedSection.setVisibility(View.VISIBLE);
            peerName.setText(s.peer.name);
            peerMeta.setText(platformLabel(s.peer.platform) + " · " + (s.peer.ip == null ? "局域网" : s.peer.ip));
            peerAvatar.setImageResource(platformIcon(s.peer.platform));
            if (incomingDialog != null && incomingDialog.isShowing()) {
                incomingRequestId = null;
                incomingDialog.dismiss();
                incomingDialog = null;
            }
            if (!wasConnected && lastConnectingKey != null) {
                toast("已连接到「" + s.peer.name + "」");
            }
            lastConnectingKey = null;
            requestNotificationPermissionOnce();
        } else {
            if (wasConnected) clearPanels();
            connectedSection.setVisibility(View.GONE);
            disconnectedSection.setVisibility(View.VISIBLE);
            if (s.connecting) {
                String key = (s.connectingDeviceId == null ? "" : s.connectingDeviceId) + "|" + s.connectingIp;
                if (!key.equals(lastConnectingKey)) {
                    lastConnectingKey = key;
                    toast("已向「" + s.connectingName + "」发送连接请求，等待对方接受…");
                }
            } else {
                lastConnectingKey = null;
            }
        }
        renderPending();
    }

    @Override
    public void onDisconnected(String reason, DeviceInfo peer) {
        if (isFinishing() || isDestroyed()) return;
        String r = reason == null || reason.isEmpty() ? "连接已断开" : reason;
        if ("已断开连接".equals(r)) {
            toast("已断开连接");
        } else if (peer != null && peer.name != null && !peer.name.isEmpty()) {
            toast("与「" + peer.name + "」的连接已断开：" + r, true);
        } else {
            toast(r, true);
        }
    }

    @Override
    public void onDevicesChanged() {
        if (isFinishing() || isDestroyed()) return;
        renderDevices();
    }

    @Override
    public void onError(String message) {
        if (isFinishing() || isDestroyed()) return;
        if (pendingBusy && (sendPanel == null || !"running".equals(sendPanel.phase))) {
            pendingBusy = false;
            renderPending();
        }
        toast(message == null || message.isEmpty() ? "操作失败" : message, true);
    }

    /** Android 13+ 需要通知权限才能显示后台保活通知；拒绝也不影响前台服务本身运行。 */
    private void requestNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33 || notifPermissionAsked) return;
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        notifPermissionAsked = true;
        mainHandler.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS);
            } catch (Exception ignored) {
            }
        });
    }

    private void requestDisconnect() {
        TransferManager.SessionState s = manager.getSessionState();
        if (s.connecting) {
            manager.disconnect();
            return;
        }
        if (!s.connected) return;
        if (!manager.isTransferActive()) {
            manager.disconnect();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("正在传输文件，确定断开连接？")
                .setMessage("断开连接会立即中断正在进行的传输，未完成的文件会被清理；待传输列表中的文件会保留。")
                .setNegativeButton("继续传输", null)
                .setPositiveButton("断开连接", (d, w) -> manager.disconnect())
                .show();
    }

    // ===================== 待传输列表 =====================

    private boolean isSending() {
        if (pendingBusy) return true;
        return sendPanel != null && "running".equals(sendPanel.phase);
    }

    private void renderPending() {
        if (pendingCount == null) return;
        boolean sending = isSending();
        int count = pending.size();
        int selectedCount = 0;
        long totalSize = 0;
        for (PendingFile p : pending) {
            if (p.selected) selectedCount++;
            if (p.size > 0) totalSize += p.size;
        }
        pendingCount.setText(String.valueOf(count));
        pendingSize.setText(formatBytes(totalSize));
        pendingSummary.setText(selectedCount > 0 ? count + " 个文件 · 已选 " + selectedCount : count + " 个文件");

        selectAll.setOnCheckedChangeListener(null);
        selectAll.setChecked(count > 0 && selectedCount == count);
        selectAll.setEnabled(count > 0 && !sending);
        selectAll.setOnCheckedChangeListener((b, checked) -> {
            if (isSending()) return;
            for (PendingFile p : pending) p.selected = checked;
            renderPending();
        });

        deleteSelectedBtn.setEnabled(!sending && selectedCount > 0);
        clearAllBtn.setEnabled(!sending && count > 0);
        addFilesBtn.setEnabled(!sending && connected);
        addMoreBtn.setEnabled(!sending && connected);
        sendBtn.setEnabled(!sending && connected && count > 0);

        pendingEmpty.setVisibility(count > 0 ? View.GONE : View.VISIBLE);
        pendingList.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
        pendingList.removeAllViews();

        LayoutInflater inflater = LayoutInflater.from(this);
        for (final PendingFile item : pending) {
            View row = inflater.inflate(R.layout.item_pending, pendingList, false);
            if (item.selected) row.setBackgroundResource(R.drawable.bg_row_selected);
            CheckBox cb = row.findViewById(R.id.pendingCheck);
            TextView badge = row.findViewById(R.id.pendingBadge);
            TextView name = row.findViewById(R.id.pendingName);
            TextView size = row.findViewById(R.id.pendingItemSize);
            ImageButton del = row.findViewById(R.id.pendingDelete);
            badge.setText(badgeText(item.name));
            name.setText(item.name);
            size.setText(formatBytes(item.size));
            cb.setOnCheckedChangeListener(null);
            cb.setChecked(item.selected);
            cb.setEnabled(!sending);
            cb.setOnCheckedChangeListener((b, checked) -> {
                item.selected = checked;
                renderPending();
            });
            del.setEnabled(!sending);
            del.setOnClickListener(v -> {
                if (isSending()) return;
                pending.remove(item);
                renderPending();
            });
            pendingList.addView(row);
        }
    }

    private void pickFiles() {
        if (!connected) {
            toast("请先连接设备再添加文件");
            return;
        }
        if (isSending()) {
            toast("正在传输文件，请等待完成或取消后再添加");
            return;
        }
        try {
            openFilesLauncher.launch(new String[]{"*/*"});
        } catch (Exception e) {
            toast("无法打开文件选择器", true);
        }
    }

    private void onFilesPicked(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        final List<Uri> list = new ArrayList<>(uris);
        new Thread(() -> {
            final List<PendingFile> added = new ArrayList<>();
            for (Uri uri : list) {
                try {
                    getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                String[] meta = UriInputFile.queryMeta(this, uri);
                long size = 0;
                try {
                    size = Long.parseLong(meta[1]);
                } catch (Exception ignored) {
                }
                added.add(new PendingFile(Protocol.makeId("f"), uri.toString(), meta[0], size));
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                addFilesToPending(added);
            });
        }, "qn-pick").start();
    }

    private void addFilesToPending(List<PendingFile> files) {
        if (files == null || files.isEmpty()) return;
        if (isSending()) {
            toast("正在传输文件，请等待完成或取消后再添加");
            return;
        }
        Set<String> existing = new HashSet<>();
        for (PendingFile p : pending) existing.add(p.uri);
        int added = 0;
        int dup = 0;
        for (PendingFile f : files) {
            if (existing.contains(f.uri)) {
                dup++;
                continue;
            }
            existing.add(f.uri);
            pending.add(f);
            added++;
        }
        renderPending();
        if (added > 0 && dup > 0) toast("已添加 " + added + " 个文件，跳过 " + dup + " 个重复文件");
        else if (added == 0 && dup > 0) toast("这些文件已经在待传输列表中");
    }

    private void deleteSelected() {
        if (isSending()) return;
        int n = 0;
        for (int i = pending.size() - 1; i >= 0; i--) {
            if (pending.get(i).selected) {
                pending.remove(i);
                n++;
            }
        }
        if (n == 0) return;
        renderPending();
        toast("已从列表删除 " + n + " 个文件");
    }

    private void clearAll() {
        if (isSending()) return;
        int n = pending.size();
        if (n == 0) return;
        pending.clear();
        renderPending();
        toast("已清空 " + n + " 个待传输文件");
    }

    // ===================== 确认发送与开始传输 =====================

    private void showConfirmSendDialog() {
        TransferManager.SessionState s = manager.getSessionState();
        if (!s.connected || s.peer == null || pending.isEmpty()) return;
        if (isSending()) {
            toast("已有发送任务正在进行");
            return;
        }
        final List<PendingFile> files = new ArrayList<>(pending);
        long total = 0;
        for (PendingFile f : files) if (f.size > 0) total += f.size;

        View v = LayoutInflater.from(this).inflate(R.layout.dialog_confirm_send, null);
        TextView desc = v.findViewById(R.id.dlgConfirmDesc);
        desc.setText("将向「" + s.peer.name + "」发送 " + files.size() + " 个文件，共 " + formatBytes(total) + "。");
        LinearLayout box = v.findViewById(R.id.dlgConfirmFiles);
        LayoutInflater inf = LayoutInflater.from(this);
        int show = Math.min(5, files.size());
        for (int i = 0; i < show; i++) {
            PendingFile f = files.get(i);
            View row = inf.inflate(R.layout.item_confirm_file, box, false);
            ((TextView) row.findViewById(R.id.confirmBadge)).setText(badgeText(f.name));
            ((TextView) row.findViewById(R.id.confirmName)).setText(f.name);
            ((TextView) row.findViewById(R.id.confirmSize)).setText(formatBytes(f.size));
            box.addView(row);
        }
        if (files.size() > 5) {
            TextView more = new TextView(this);
            more.setText("还有另外 " + (files.size() - 5) + " 个文件");
            more.setTextSize(11.5f);
            more.setTextColor(getColor(R.color.muted));
            more.setGravity(Gravity.CENTER);
            more.setPadding(0, dp(7), 0, dp(7));
            more.setBackgroundResource(R.drawable.bg_confirm_more);
            box.addView(more);
        }
        new MaterialAlertDialogBuilder(this)
                .setView(v)
                .setNegativeButton("取消", null)
                .setPositiveButton("确认发送", (d, w) -> doStartSend())
                .show();
    }

    private void doStartSend() {
        if (pending.isEmpty() || !connected) return;
        if (isSending()) {
            toast("已有发送任务正在进行");
            return;
        }
        pendingBusy = true;
        renderPending();
        boolean ok = manager.startTransfer(new ArrayList<>(pending));
        if (!ok) {
            pendingBusy = false;
            renderPending();
        }
    }

    // ===================== 传输面板 =====================

    private class Panel {
        String direction;
        String batchId;
        String phase = "running";
        String status = "";
        int filesTotal;
        int filesDone;
        int ok;
        int failed;
        int cancelled;
        long bytesTotal = -1;
        long bytesDone;
        long startedAt;
        long elapsedMs;
        long lastBytes;
        long lastAt;
        long speedBps;
        boolean cancelling = false;
        String currentName = "";
        int currentIndex;
        long currentTransferred;
        String error;
        String savedDir;

        final View root;
        final FrameLayout iconBox;
        final ImageView icon;
        final TextView title;
        final TextView sub;
        final ProgressBar bar;
        final TextView percent;
        final TextView speed;
        final TextView bytes;
        final TextView elapsed;
        final TextView file;
        final ImageButton close;
        final MaterialButton cancel;
        final View receivedBox;
        final LinearLayout receivedList;

        Panel(View root) {
            this.root = root;
            iconBox = root.findViewById(R.id.tpIconBox);
            icon = root.findViewById(R.id.tpIcon);
            title = root.findViewById(R.id.tpTitle);
            sub = root.findViewById(R.id.tpSub);
            bar = root.findViewById(R.id.tpProgress);
            percent = root.findViewById(R.id.tpPercent);
            speed = root.findViewById(R.id.tpSpeed);
            bytes = root.findViewById(R.id.tpBytes);
            elapsed = root.findViewById(R.id.tpElapsed);
            file = root.findViewById(R.id.tpFile);
            close = root.findViewById(R.id.tpClose);
            cancel = root.findViewById(R.id.tpCancel);
            receivedBox = root.findViewById(R.id.tpReceivedBox);
            receivedList = root.findViewById(R.id.tpReceivedList);
        }
    }

    private Panel createPanel(String direction, String batchId, int filesTotal, long totalBytes, long startedAt, String savedDir) {
        View root = LayoutInflater.from(this).inflate(R.layout.item_transfer_panel, transferPanels, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        transferPanels.addView(root, lp);
        transferPanels.setVisibility(View.VISIBLE);
        final Panel p = new Panel(root);
        p.direction = direction;
        p.batchId = batchId;
        p.filesTotal = filesTotal;
        p.bytesTotal = totalBytes;
        p.startedAt = startedAt > 0 ? startedAt : System.currentTimeMillis();
        p.lastAt = System.currentTimeMillis();
        p.savedDir = savedDir;
        if ("receive".equals(direction)) {
            p.iconBox.setBackgroundResource(R.drawable.bg_icon_soft_blue);
            p.icon.setImageResource(R.drawable.ic_arrow_down);
            p.icon.setImageTintList(ColorStateList.valueOf(getColor(R.color.blue)));
        } else {
            p.iconBox.setBackgroundResource(R.drawable.bg_icon_soft);
            p.icon.setImageResource(R.drawable.ic_arrow_up);
            p.icon.setImageTintList(ColorStateList.valueOf(getColor(R.color.teal_700)));
        }
        p.close.setOnClickListener(v -> {
            if ("running".equals(p.phase)) return;
            removePanel(p);
        });
        p.cancel.setOnClickListener(v -> {
            if (!"running".equals(p.phase) || !"send".equals(p.direction) || p.cancelling) return;
            p.cancelling = true;
            p.cancel.setEnabled(false);
            p.cancel.setText(R.string.cancelling);
            manager.cancelTransfer();
        });
        return p;
    }

    private void removePanel(Panel p) {
        if (p == null) return;
        transferPanels.removeView(p.root);
        if (sendPanel == p) sendPanel = null;
        if (receivePanel == p) receivePanel = null;
        if (transferPanels.getChildCount() == 0) transferPanels.setVisibility(View.GONE);
        ensureTicker();
        if (p == sendPanel || sendPanel == null) renderPending();
    }

    private void clearPanels() {
        transferPanels.removeAllViews();
        transferPanels.setVisibility(View.GONE);
        sendPanel = null;
        receivePanel = null;
        pendingBusy = false;
        ensureTicker();
    }

    private void updatePanel(Panel p) {
        boolean running = "running".equals(p.phase);
        String titleText;
        if ("send".equals(p.direction)) {
            if (running) titleText = "正在发送";
            else if ("complete".equals(p.status)) titleText = p.failed > 0 ? "发送完成（部分失败）" : "发送完成";
            else if ("cancelled".equals(p.status)) titleText = "已取消发送";
            else titleText = "发送中断";
        } else {
            if (running) titleText = "正在接收";
            else if ("complete".equals(p.status)) titleText = p.failed > 0 ? "接收完成（部分失败）" : "接收完成";
            else if ("cancelled".equals(p.status)) titleText = "接收已取消";
            else titleText = "接收中断";
        }
        p.title.setText(titleText);

        boolean allOk = !running && "complete".equals(p.status) && p.failed == 0 && p.cancelled == 0;
        boolean totalKnown = p.bytesTotal >= 0;
        double ratio = -1;
        if (allOk) ratio = 1;
        else if (totalKnown && p.bytesTotal > 0) ratio = Math.max(0, Math.min(1, (double) p.bytesDone / p.bytesTotal));
        else if (totalKnown && p.bytesTotal == 0 && !running && "complete".equals(p.status)) ratio = 1;

        if (running && ratio < 0) {
            p.bar.setIndeterminate(true);
            p.percent.setText("—");
        } else {
            p.bar.setIndeterminate(false);
            p.bar.setProgress(ratio < 0 ? 0 : (int) Math.round(ratio * 1000));
            p.percent.setText(ratio < 0 ? "—" : ((int) Math.floor(ratio * 100)) + "%");
        }

        if (running) {
            p.speed.setText(formatSpeed(p.speedBps));
            p.elapsed.setText(formatTime(System.currentTimeMillis() - p.startedAt));
        } else {
            double avg = p.elapsedMs > 0 && p.bytesDone > 0 ? p.bytesDone * 1000.0 / p.elapsedMs : 0;
            p.speed.setText(formatSpeed(avg));
            p.elapsed.setText(formatTime(p.elapsedMs));
        }
        p.bytes.setText(totalKnown ? formatBytes(p.bytesDone) + " / " + formatBytes(p.bytesTotal) : formatBytes(p.bytesDone));

        TransferManager.SessionState s = manager.getSessionState();
        String peer = s.peer != null && s.peer.name != null ? s.peer.name : "对方";
        String totalText = totalKnown ? " · 共 " + formatBytes(p.bytesTotal) : "";
        if ("send".equals(p.direction)) p.sub.setText("向「" + peer + "」发送 " + p.filesTotal + " 个文件" + totalText);
        else p.sub.setText("来自「" + peer + "」的 " + p.filesTotal + " 个文件" + totalText);

        if (running) {
            if (p.currentName != null && !p.currentName.isEmpty()) {
                int idx = Math.min(p.filesTotal, p.currentIndex + 1);
                String verb = "send".equals(p.direction) ? "发送" : "接收";
                p.file.setText("正在" + verb + "：" + p.currentName + "（" + idx + "/" + p.filesTotal + "）· " + formatBytes(p.currentTransferred));
            } else {
                p.file.setText("正在准备…");
            }
        } else {
            StringBuilder parts = new StringBuilder();
            if (p.ok > 0) parts.append("成功 ").append(p.ok).append(" 个");
            if (p.failed > 0) {
                if (parts.length() > 0) parts.append(" · ");
                parts.append("失败 ").append(p.failed).append(" 个");
            }
            if (p.cancelled > 0) {
                if (parts.length() > 0) parts.append(" · ");
                parts.append("取消 ").append(p.cancelled).append(" 个");
            }
            String summary;
            if ("send".equals(p.direction)) {
                if ("complete".equals(p.status)) {
                    summary = (parts.length() > 0 ? parts.toString() : "没有发送文件") + " · 用时 " + formatDuration(p.elapsedMs);
                } else if ("cancelled".equals(p.status)) {
                    summary = (parts.length() > 0 ? parts.toString() : "已取消") + " · 未完成的文件已保留在待传输列表";
                } else {
                    summary = (p.error == null || p.error.isEmpty() ? "连接异常" : p.error) + (parts.length() > 0 ? " · " + parts : "");
                }
            } else {
                String saved = p.savedDir != null && !p.savedDir.isEmpty() ? "已保存到 " + p.savedDir : "";
                if ("complete".equals(p.status)) {
                    summary = (parts.length() > 0 ? parts.toString() : "没有接收文件") + (saved.isEmpty() ? "" : " · " + saved);
                } else if ("cancelled".equals(p.status)) {
                    summary = (parts.length() > 0 ? parts + " · " : "") + "对方取消了发送，未完成的文件已清理";
                } else {
                    summary = (p.error == null || p.error.isEmpty() ? "连接异常" : p.error) + (parts.length() > 0 ? " · " + parts : "");
                }
            }
            p.file.setText(summary);
        }

        // 状态配色
        boolean warn = "cancelled".equals(p.status) || (!running && "complete".equals(p.status) && p.failed > 0);
        boolean bad = !running && !"complete".equals(p.status) && !"cancelled".equals(p.status);
        int barColor;
        if (warn) barColor = 0xFFD99B30;
        else if (bad) barColor = 0xFFD45C55;
        else barColor = getColor(R.color.teal_500);
        p.bar.setProgressTintList(ColorStateList.valueOf(barColor));

        if (warn) {
            p.iconBox.setBackgroundTintList(ColorStateList.valueOf(0xFFFFF4E1));
            p.icon.setImageTintList(ColorStateList.valueOf(getColor(R.color.amber)));
        } else if (bad) {
            p.iconBox.setBackgroundTintList(ColorStateList.valueOf(0xFFFDEDEC));
            p.icon.setImageTintList(ColorStateList.valueOf(getColor(R.color.danger)));
        } else {
            p.iconBox.setBackgroundTintList(null);
            p.icon.setImageTintList(ColorStateList.valueOf(getColor("receive".equals(p.direction) ? R.color.blue : R.color.teal_700)));
        }

        // 操作按钮
        boolean showCancel = running && "send".equals(p.direction);
        p.cancel.setVisibility(showCancel ? View.VISIBLE : View.GONE);
        if (showCancel) {
            p.cancel.setEnabled(!p.cancelling);
            p.cancel.setText(p.cancelling ? R.string.cancelling : R.string.cancel_transfer);
        }
        p.close.setVisibility(running ? View.GONE : View.VISIBLE);
    }

    private void applyProgress(Panel p, int filesTotal, int filesDone, long bytesTotal, long bytesDone,
                               String currentName, int currentIndex, long currentTransferred) {
        if (p == null || !"running".equals(p.phase)) return;
        p.filesTotal = filesTotal;
        p.filesDone = filesDone;
        if (bytesTotal >= 0) p.bytesTotal = bytesTotal;
        p.bytesDone = Math.max(0, bytesDone);
        p.currentName = currentName == null ? "" : currentName;
        p.currentIndex = currentIndex;
        p.currentTransferred = currentTransferred;
        long now = System.currentTimeMillis();
        long dt = now - p.lastAt;
        if (dt >= 30) {
            double inst = Math.max(0, (p.bytesDone - p.lastBytes) * 1000.0 / dt);
            p.speedBps = p.speedBps > 0 ? (long) (p.speedBps * 0.6 + inst * 0.4) : (long) inst;
            p.lastBytes = p.bytesDone;
            p.lastAt = now;
        }
        updatePanel(p);
    }

    private void applyComplete(Panel p, TransferListener.CompleteInfo info) {
        if (p == null || info == null || !p.batchId.equals(info.batchId)) return;
        p.phase = "done";
        p.status = info.status;
        p.filesTotal = info.filesTotal > 0 ? info.filesTotal : p.filesTotal;
        p.filesDone = p.filesTotal;
        if (info.bytesTotal >= 0) p.bytesTotal = info.bytesTotal;
        p.bytesDone = Math.max(0, info.bytesDone);
        p.elapsedMs = info.elapsedMs;
        p.error = info.error;
        p.ok = info.ok;
        p.failed = info.failed;
        p.cancelled = info.cancelled;
        if (info.savedDir != null && !info.savedDir.isEmpty()) p.savedDir = info.savedDir;
        p.currentName = "";
        updatePanel(p);
    }

    @Override
    public void onSendStart(TransferListener.StartInfo info) {
        if (isFinishing() || isDestroyed()) return;
        if (sendPanel != null) removePanel(sendPanel);
        sendPanel = createPanel("send", info.batchId, info.filesTotal, info.totalBytes, info.startedAt, info.savedDir);
        pendingBusy = true;
        updatePanel(sendPanel);
        renderPending();
        ensureTicker();
    }

    @Override
    public void onSendProgress(TransferListener.ProgressInfo info) {
        if (isFinishing() || isDestroyed()) return;
        Panel p = sendPanel;
        if (p == null || !p.batchId.equals(info.batchId)) return;
        applyProgress(p, info.filesTotal, info.filesDone, info.bytesTotal, info.bytesDone,
                info.currentName, info.currentIndex, info.currentTransferred);
    }

    @Override
    public void onSendComplete(TransferListener.CompleteInfo info) {
        if (isFinishing() || isDestroyed()) return;
        Panel p = sendPanel;
        if (p == null || !p.batchId.equals(info.batchId)) return;
        applyComplete(p, info);
        pendingBusy = false;
        Set<String> okIds = new HashSet<>();
        if (info.files != null) {
            for (TransferListener.FileResult r : info.files) {
                if ("ok".equals(r.status)) okIds.add(r.fileId);
            }
        }
        if (!okIds.isEmpty()) {
            for (int i = pending.size() - 1; i >= 0; i--) {
                if (okIds.contains(pending.get(i).id)) pending.remove(i);
            }
        }
        renderPending();
        ensureTicker();
        if ("complete".equals(info.status)) {
            if (info.failed > 0) toast("发送完成：成功 " + info.ok + " 个，失败 " + info.failed + " 个", true);
            else toast("已发送 " + info.ok + " 个文件，用时 " + formatDuration(info.elapsedMs));
        } else if ("cancelled".equals(info.status)) {
            toast("已取消发送，" + info.ok + " 个已完成，其余文件保留在待传输列表", true);
        } else {
            toast("发送中断：" + (info.error == null || info.error.isEmpty() ? "连接异常" : info.error), true);
        }
    }

    @Override
    public void onReceiveStart(TransferListener.StartInfo info) {
        if (isFinishing() || isDestroyed()) return;
        if (receivePanel != null) removePanel(receivePanel);
        receivePanel = createPanel("receive", info.batchId, info.filesTotal, info.totalBytes, info.startedAt, info.savedDir);
        updatePanel(receivePanel);
        ensureTicker();
    }

    @Override
    public void onReceiveProgress(TransferListener.ProgressInfo info) {
        if (isFinishing() || isDestroyed()) return;
        Panel p = receivePanel;
        if (p == null || !p.batchId.equals(info.batchId)) return;
        applyProgress(p, info.filesTotal, info.filesDone, info.bytesTotal, info.bytesDone,
                info.currentName, info.currentIndex, info.currentTransferred);
    }

    @Override
    public void onReceiveComplete(TransferListener.CompleteInfo info) {
        if (isFinishing() || isDestroyed()) return;
        Panel p = receivePanel;
        if (p == null || !p.batchId.equals(info.batchId)) return;
        applyComplete(p, info);
        populateReceivedFiles(p, info);
        ensureTicker();
        if ("complete".equals(info.status)) {
            String dir = info.savedDir == null ? "" : info.savedDir;
            if (info.failed > 0) toast("接收完成：成功 " + info.ok + " 个，失败 " + info.failed + " 个，保存到 " + dir, true);
            else if (info.ok > 0) toast("已接收 " + info.ok + " 个文件，保存到 " + dir + "，点击文件可选择打开方式", true);
            else toast("接收完成，保存到 " + dir, true);
        } else if ("cancelled".equals(info.status)) {
            toast("对方取消了发送，未完成的文件已清理", true);
        } else {
            toast("接收中断：" + (info.error == null || info.error.isEmpty() ? "连接异常" : info.error), true);
        }
    }

    /** 把本次成功接收的文件列在接收面板里，点击任意一项弹出系统“选择打开方式”。 */
    private void populateReceivedFiles(Panel p, TransferListener.CompleteInfo info) {
        if (p == null || p.receivedList == null) return;
        p.receivedList.removeAllViews();
        int shown = 0;
        if (info != null && info.files != null) {
            LayoutInflater inf = LayoutInflater.from(this);
            for (TransferListener.FileResult r : info.files) {
                if (r == null || !"ok".equals(r.status)) continue;
                String name = r.savedName != null && !r.savedName.isEmpty() ? r.savedName : r.name;
                if (name == null || name.isEmpty()) name = "未命名文件";
                Uri uri = null;
                if (r.savedUri != null && !r.savedUri.isEmpty()) {
                    try {
                        uri = Uri.parse(r.savedUri);
                    } catch (Exception ignored) {
                    }
                }
                if (uri == null) {
                    String key = r.savedName != null && !r.savedName.isEmpty() ? r.savedName : r.name;
                    uri = manager.findSavedFileUri(key);
                }
                final Uri target = uri;
                final String display = name;
                View row = inf.inflate(R.layout.item_received_file, p.receivedList, false);
                ((TextView) row.findViewById(R.id.receivedBadge)).setText(badgeText(name));
                ((TextView) row.findViewById(R.id.receivedName)).setText(name);
                long size = r.bytes > 0 ? r.bytes : r.size;
                ((TextView) row.findViewById(R.id.receivedMeta)).setText(formatBytes(size) + " · 已保存");
                row.setOnClickListener(v -> openReceivedFile(target, display));
                p.receivedList.addView(row);
                shown++;
            }
        }
        p.receivedBox.setVisibility(shown > 0 ? View.VISIBLE : View.GONE);
    }

    /** 用系统“选择打开方式”打开已接收文件；找不到文件或没有可用应用时给出提示。 */
    private void openReceivedFile(Uri uri, String displayName) {
        if (isFinishing() || isDestroyed()) return;
        if (uri == null) {
            toast(getString(R.string.file_missing), true);
            return;
        }
        String mime = null;
        try {
            mime = getContentResolver().getType(uri);
        } catch (Exception ignored) {
        }
        boolean known = mime != null && !mime.isEmpty() && !"application/octet-stream".equals(mime);
        if (!known) {
            String byExt = AndroidStorage.mimeTypeForName(displayName);
            if (byExt != null && !byExt.isEmpty() && !"application/octet-stream".equals(byExt)) {
                mime = byExt;
            } else {
                // 无法识别类型时用 */*，让系统列出所有可打开的应用
                mime = "*/*";
            }
        }
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mime);
        view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            view.setClipData(android.content.ClipData.newRawUri("", uri));
        } catch (Exception ignored) {
        }
        try {
            startActivity(Intent.createChooser(view, getString(R.string.open_with)));
        } catch (Exception e) {
            toast(getString(R.string.no_app_for_file), true);
        }
    }

    private void ensureTicker() {
        boolean running = (sendPanel != null && "running".equals(sendPanel.phase))
                || (receivePanel != null && "running".equals(receivePanel.phase));
        if (running) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (!tickerRunning) {
                tickerRunning = true;
                mainHandler.removeCallbacks(ticker);
                mainHandler.postDelayed(ticker, 500);
            }
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            tickerRunning = false;
            mainHandler.removeCallbacks(ticker);
        }
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            boolean any = false;
            long now = System.currentTimeMillis();
            for (Panel p : new Panel[]{sendPanel, receivePanel}) {
                if (p != null && "running".equals(p.phase)) {
                    any = true;
                    p.elapsed.setText(formatTime(now - p.startedAt));
                }
            }
            if (any) mainHandler.postDelayed(this, 500);
            else tickerRunning = false;
        }
    };

    // ===================== 格式化工具 =====================

    private void toast(String message) {
        toast(message, false);
    }

    private void toast(String message, boolean longDuration) {
        if (message == null || message.isEmpty() || isFinishing() || isDestroyed()) return;
        Toast.makeText(this, message, longDuration ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static String platformLabel(String platform) {
        if ("android".equals(platform)) return "Android 手机";
        if ("windows".equals(platform)) return "Windows 电脑";
        return "局域网设备";
    }

    private static int platformIcon(String platform) {
        return "android".equals(platform) ? R.drawable.ic_phone : R.drawable.ic_monitor;
    }

    private static String formatBytes(long n) {
        if (n < 0) return "未知";
        if (n < 1024) return n + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = n / 1024.0;
        int idx = 0;
        while (value >= 1024 && idx < units.length - 1) {
            value /= 1024.0;
            idx++;
        }
        int decimals = value >= 100 ? 0 : 1;
        return String.format(Locale.US, "%." + decimals + "f %s", value, units[idx]);
    }

    private static String formatSpeed(double bps) {
        if (bps <= 0) return "—";
        return formatBytes((long) bps) + "/s";
    }

    private static String formatTime(long ms) {
        long total = Math.max(0, ms / 1000);
        long m = total / 60;
        long s = total % 60;
        long hh = m / 60;
        if (hh > 0) return String.format(Locale.US, "%d:%02d:%02d", hh, m % 60, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private static String formatDuration(long ms) {
        if (ms <= 0) return "0.0 秒";
        if (ms < 60000) return String.format(Locale.US, "%.1f 秒", ms / 1000.0);
        long total = Math.round(ms / 1000.0);
        return (total / 60) + " 分 " + (total % 60) + " 秒";
    }

    private static String badgeText(String name) {
        String base = name == null ? "" : name;
        int idx = base.lastIndexOf('.');
        if (idx <= 0 || idx == base.length() - 1) return "FILE";
        String ext = base.substring(idx + 1).toUpperCase(Locale.US);
        if (ext.length() > 4) ext = ext.substring(0, 4);
        return ext;
    }

    private static String shortenPath(String p, int max) {
        String value = p == null ? "" : p;
        if (value.length() <= max) return value;
        String[] parts = value.split("/");
        List<String> list = new ArrayList<>();
        for (String part : parts) if (!part.isEmpty()) list.add(part);
        if (list.size() <= 2) return value;
        String tail = list.get(list.size() - 2) + "/" + list.get(list.size() - 1);
        String head = list.get(0);
        String result = head + "/…/" + tail;
        if (result.length() <= max + 4) return result;
        return head + "/…/" + list.get(list.size() - 1);
    }
}
