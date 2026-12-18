package com.qingniao.transfer;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.qingniao.transfer.core.DeviceInfo;
import com.qingniao.transfer.core.DiscoveryService;
import com.qingniao.transfer.core.FrameSocket;
import com.qingniao.transfer.core.InputFile;
import com.qingniao.transfer.core.Protocol;
import com.qingniao.transfer.core.StorageProvider;
import com.qingniao.transfer.core.TransferListener;
import com.qingniao.transfer.core.TransferSession;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 应用级传输管理器：持有配置、设备发现、TCP 监听、连接握手、当前会话与传输状态。
 * 所有回调都切回主线程；Activity 只负责展示与交互。
 */
public class TransferManager {
    private static final String TAG = "Qingniao";
    private static final String PREFS = "qingniao";
    private static final String KEY_DEVICE_ID = "deviceId";
    private static final String KEY_SAVE_MODE = "saveMode";
    private static final String KEY_TREE_URI = "treeUri";
    private static final String KEY_CONFIGURED = "configured";

    private static volatile TransferManager instance;

    public static TransferManager get(Context ctx) {
        if (instance == null) {
            synchronized (TransferManager.class) {
                if (instance == null) instance = new TransferManager(ctx.getApplicationContext());
            }
        }
        return instance;
    }

    // ===================== 对外数据结构 =====================

    public interface Listener {
        void onDevicesChanged();

        void onSessionChanged();

        void onConfigChanged();

        void onNetworkChanged();

        void onIncomingRequest(IncomingRequest request);

        void onIncomingCancelled(String requestId, String reason);

        void onSendStart(TransferListener.StartInfo info);

        void onSendProgress(TransferListener.ProgressInfo info);

        void onSendComplete(TransferListener.CompleteInfo info);

        void onReceiveStart(TransferListener.StartInfo info);

        void onReceiveProgress(TransferListener.ProgressInfo info);

        void onReceiveComplete(TransferListener.CompleteInfo info);

        void onDisconnected(String reason, DeviceInfo peer);

        void onError(String message);
    }

    public interface ResultCallback {
        void onResult(boolean ok, String error);
    }

    public static class IncomingRequest {
        public final String requestId;
        public final DeviceInfo peer;
        final Socket socket;
        volatile boolean active = true;
        volatile boolean accepted = false;
        Thread monitorThread;
        Runnable timeoutTask;

        IncomingRequest(String requestId, DeviceInfo peer, Socket socket) {
            this.requestId = requestId;
            this.peer = peer;
            this.socket = socket;
        }
    }

    public static class SessionState {
        public final boolean connected;
        public final DeviceInfo peer;
        public final boolean connecting;
        public final String connectingName;
        public final String connectingIp;
        public final String connectingDeviceId;

        SessionState(boolean connected, DeviceInfo peer, boolean connecting, String name, String ip, String deviceId) {
            this.connected = connected;
            this.peer = peer;
            this.connecting = connecting;
            this.connectingName = name;
            this.connectingIp = ip;
            this.connectingDeviceId = deviceId;
        }
    }

    private static class ConnectState {
        String ip;
        int port;
        DeviceInfo hint;
        volatile boolean cancelled = false;
        volatile Socket socket;
    }

    // ===================== 状态 =====================

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService netExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "qn-net");
        t.setDaemon(true);
        return t;
    });
    private final Object lock = new Object();
    private final Map<String, DeviceInfo> devices = new LinkedHashMap<>();
    private final AtomicBoolean discoveryErrorReported = new AtomicBoolean(false);

    private volatile Listener listener;

    private String deviceId;
    private final String deviceName;
    private volatile StorageProvider storage;
    private volatile String saveMode = "default";
    private volatile String treeUriStr = "";
    private volatile boolean configured = false;

    private volatile boolean hasLan = false;
    private volatile String primaryIp = "";

    private DiscoveryService discovery;
    private ServerSocket serverSocket;
    private WifiManager.MulticastLock multicastLock;
    private final Object lifecycleLock = new Object();
    private volatile boolean stopped = false;

    private TransferSession session;
    private DeviceInfo sessionPeer;
    private ConnectState connecting;
    private IncomingRequest incoming;
    private volatile boolean sendActive = false;
    private volatile boolean receiveActive = false;

    private final Object keepAliveLock = new Object();
    private boolean keepAliveRunning = false;
    private String keepAliveText = "";

    private TransferManager(Context ctx) {
        this.ctx = ctx;
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.deviceName = buildDeviceName();

        String id = prefs.getString(KEY_DEVICE_ID, null);
        if (id == null || id.isEmpty()) {
            id = Protocol.makeDeviceId();
            prefs.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        this.deviceId = id;
        this.saveMode = prefs.getString(KEY_SAVE_MODE, "default");
        this.treeUriStr = prefs.getString(KEY_TREE_URI, "");
        this.configured = prefs.getBoolean(KEY_CONFIGURED, false);
        rebuildStorage();

        refreshNetwork();
        acquireMulticastLock();
        startServer();
        startDiscovery();

        main.postDelayed(pruneTask, 2000);
        main.postDelayed(networkTask, 4000);
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    public void clearListener(Listener l) {
        if (this.listener == l) this.listener = null;
    }

    private void postUi(Consumer<Listener> action) {
        main.post(() -> {
            Listener l = listener;
            if (l != null) {
                try {
                    action.accept(l);
                } catch (Exception e) {
                    Log.w(TAG, "ui callback error", e);
                }
            }
        });
    }

    // ===================== 基础信息 =====================

    private static String buildDeviceName() {
        String manufacturer = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim();
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String name;
        if (model.isEmpty()) name = "Android 手机";
        else if (manufacturer.isEmpty() || model.toLowerCase(java.util.Locale.ROOT).startsWith(manufacturer.toLowerCase(java.util.Locale.ROOT))) name = model;
        else name = manufacturer + " " + model;
        if (name.length() > 64) name = name.substring(0, 64);
        return name;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getPrimaryIp() {
        return primaryIp;
    }

    public boolean hasLan() {
        return hasLan;
    }

    public String getDefaultSaveLabel() {
        return AndroidStorage.DEFAULT_LABEL;
    }

    public String getSaveLabel() {
        StorageProvider sp = storage;
        return sp == null ? AndroidStorage.DEFAULT_LABEL : sp.label();
    }

    public boolean isConfigured() {
        return configured;
    }

    public String getSaveMode() {
        return saveMode;
    }

    /** 按已保存文件名解析可交给其他应用打开的 Uri；找不到返回 null。 */
    public Uri findSavedFileUri(String savedName) {
        return AndroidStorage.resolveViewUri(ctx, storage, savedName);
    }

    public List<DeviceInfo> getDevices() {
        synchronized (devices) {
            return new ArrayList<>(devices.values());
        }
    }

    public SessionState getSessionState() {
        synchronized (lock) {
            if (session != null && sessionPeer != null) {
                return new SessionState(true, sessionPeer, false, null, null, null);
            }
            ConnectState c = connecting;
            if (c != null) {
                String name = c.hint != null && c.hint.name != null && !c.hint.name.isEmpty() ? c.hint.name : c.ip;
                String did = c.hint != null && c.hint.deviceId != null ? c.hint.deviceId : "";
                return new SessionState(false, null, true, name, c.ip, did);
            }
            return new SessionState(false, null, false, null, null, null);
        }
    }

    public boolean isTransferActive() {
        return sendActive || receiveActive;
    }

    // ===================== 后台保活 =====================

    /**
     * 根据当前状态启动/更新/停止保活前台服务。
     * 有连接、正在连接、有待处理的连接请求或正在传输时保持前台服务运行，
     * 这样应用切到后台（选文件、锁屏、切换应用）时进程不会被冻结、心跳不会中断。
     */
    private void refreshKeepAlive() {
        String text = null;
        synchronized (lock) {
            if (sendActive) {
                text = "正在发送文件，请保持连接";
            } else if (receiveActive) {
                text = "正在接收文件，请保持连接";
            } else if (session != null && sessionPeer != null) {
                String name = sessionPeer.name == null || sessionPeer.name.isEmpty() ? "对方设备" : sessionPeer.name;
                text = "已连接「" + name + "」，可切换到其他应用或锁屏";
            } else if (incoming != null) {
                String name = incoming.peer == null || incoming.peer.name == null || incoming.peer.name.isEmpty()
                        ? "对方设备" : incoming.peer.name;
                text = "「" + name + "」请求连接，请回到应用处理";
            } else if (connecting != null) {
                String name = connecting.hint != null && connecting.hint.name != null && !connecting.hint.name.isEmpty()
                        ? connecting.hint.name : connecting.ip;
                text = "正在连接「" + name + "」…";
            }
        }
        synchronized (keepAliveLock) {
            if (stopped) {
                if (keepAliveRunning) {
                    keepAliveRunning = false;
                    keepAliveText = "";
                    TransferService.stop(ctx);
                }
                return;
            }
            if (text != null) {
                if (!keepAliveRunning || !text.equals(keepAliveText)) {
                    keepAliveRunning = true;
                    keepAliveText = text;
                    TransferService.startOrUpdate(ctx, text);
                }
            } else if (keepAliveRunning) {
                keepAliveRunning = false;
                keepAliveText = "";
                TransferService.stop(ctx);
            }
        }
    }

    /** Activity 回到前台时调用：补一次保活服务启动（后台受限时可能没拉起来）。 */
    public void ensureKeepAlive() {
        synchronized (keepAliveLock) {
            keepAliveRunning = false;
            keepAliveText = "";
        }
        refreshKeepAlive();
    }

    // ===================== 网络与发现 =====================

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("qingniao");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception e) {
            Log.w(TAG, "multicast lock unavailable", e);
        }
    }

    private void refreshNetwork() {
        List<String> ips = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address)) continue;
                    String ip = Protocol.normalizeIp(a.getHostAddress());
                    if (Protocol.isPrivateIPv4(ip)) ips.add(ip);
                }
            }
        } catch (Exception ignored) {
        }
        String primary = "";
        for (String ip : ips) {
            if (!ip.startsWith("169.254.")) {
                primary = ip;
                break;
            }
        }
        if (primary.isEmpty() && !ips.isEmpty()) primary = ips.get(0);
        boolean has = !primary.isEmpty();
        if (has != hasLan || !primary.equals(primaryIp)) {
            hasLan = has;
            primaryIp = primary;
            postUi(Listener::onNetworkChanged);
        }
    }

    private final Runnable networkTask = new Runnable() {
        @Override
        public void run() {
            refreshNetwork();
            main.postDelayed(this, 4000);
        }
    };

    private final Runnable pruneTask = new Runnable() {
        @Override
        public void run() {
            long now = System.currentTimeMillis();
            boolean changed = false;
            synchronized (devices) {
                java.util.Iterator<Map.Entry<String, DeviceInfo>> it = devices.entrySet().iterator();
                while (it.hasNext()) {
                    DeviceInfo d = it.next().getValue();
                    if (now - d.lastSeen > Protocol.DEVICE_TTL_MS) {
                        it.remove();
                        changed = true;
                    }
                }
            }
            if (changed) postUi(Listener::onDevicesChanged);
            main.postDelayed(this, 2000);
        }
    };

    private void startDiscovery() {
        DiscoveryService ds = new DiscoveryService(deviceId, deviceName, "android",
                Protocol.TCP_PORT, Protocol.UDP_PORT, new DiscoveryService.Listener() {
            @Override
            public void onDevice(DeviceInfo device) {
                boolean changed = false;
                synchronized (devices) {
                    DeviceInfo prev = devices.get(device.deviceId);
                    if (prev == null || !prev.ip.equals(device.ip) || !prev.name.equals(device.name)
                            || !prev.platform.equals(device.platform) || prev.tcpPort != device.tcpPort) {
                        changed = true;
                    }
                    devices.put(device.deviceId, device);
                }
                if (changed) postUi(Listener::onDevicesChanged);
            }

            @Override
            public void onRemove(String id) {
                boolean removed;
                synchronized (devices) {
                    removed = devices.remove(id) != null;
                }
                if (removed) postUi(Listener::onDevicesChanged);
            }

            @Override
            public void onError(String message) {
                if (discoveryErrorReported.compareAndSet(false, true)) {
                    emitError(message + "，可通过手动输入 IP 连接");
                }
            }
        });
        discovery = ds;
        Thread starter = new Thread(() -> {
            if (stopped) return;
            ds.start();
            if (stopped) ds.stop();
        }, "qn-discovery-start");
        starter.setDaemon(true);
        starter.start();
    }

    public void refreshDevices() {
        DiscoveryService ds = discovery;
        if (ds != null) ds.discover();
    }

    // ===================== 保存位置 =====================

    private synchronized void rebuildStorage() {
        StorageProvider sp = null;
        if ("tree".equals(saveMode) && !treeUriStr.isEmpty()) {
            try {
                sp = AndroidStorage.createTree(ctx, Uri.parse(treeUriStr));
            } catch (Exception e) {
                sp = null;
            }
            if (sp == null) {
                saveMode = "default";
                treeUriStr = "";
                configured = false;
                prefs.edit().putString(KEY_SAVE_MODE, "default")
                        .putString(KEY_TREE_URI, "").putBoolean(KEY_CONFIGURED, false).apply();
            }
        }
        if (sp == null) sp = AndroidStorage.createDefault(ctx);
        storage = sp;
    }

    public void useDefaultSaveLocation() {
        saveMode = "default";
        treeUriStr = "";
        configured = true;
        prefs.edit().putString(KEY_SAVE_MODE, "default")
                .putString(KEY_TREE_URI, "").putBoolean(KEY_CONFIGURED, true).apply();
        rebuildStorage();
        postUi(Listener::onConfigChanged);
    }

    public void useTreeSaveLocation(final Uri uri, final ResultCallback cb) {
        netExec.execute(() -> {
            try {
                try {
                    ctx.getContentResolver().takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) {
                }
                AndroidStorage.createTree(ctx, uri); // 校验目录可用且可写
                saveMode = "tree";
                treeUriStr = uri.toString();
                configured = true;
                prefs.edit().putString(KEY_SAVE_MODE, "tree")
                        .putString(KEY_TREE_URI, treeUriStr).putBoolean(KEY_CONFIGURED, true).apply();
                rebuildStorage();
                postUi(Listener::onConfigChanged);
                if (cb != null) main.post(() -> cb.onResult(true, null));
            } catch (Exception e) {
                String msg = e.getMessage();
                final String text = msg == null || msg.isEmpty() ? "所选文件夹不可用" : msg;
                if (cb != null) main.post(() -> cb.onResult(false, text));
            }
        });
    }

    // ===================== TCP 监听与握手 =====================

    private void startServer() {
        Thread t = new Thread(() -> {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress("0.0.0.0", Protocol.TCP_PORT));
                synchronized (lifecycleLock) {
                    if (stopped) {
                        try {
                            ss.close();
                        } catch (Exception ignored) {
                        }
                        return;
                    }
                    serverSocket = ss;
                }
                while (!ss.isClosed()) {
                    Socket s;
                    try {
                        s = ss.accept();
                    } catch (Exception e) {
                        if (ss.isClosed()) break;
                        continue;
                    }
                    Thread h = new Thread(() -> handleIncomingSocket(s), "qn-accept");
                    h.setDaemon(true);
                    h.start();
                }
            } catch (Exception e) {
                if (!stopped) {
                    emitError("TCP 端口 " + Protocol.TCP_PORT + " 被占用，无法接收连接。请关闭占用该端口的程序后重启软件。");
                }
            }
        }, "qn-server");
        t.setDaemon(true);
        t.start();
    }

    private JSONObject localDeviceJson() throws Exception {
        JSONObject d = new JSONObject();
        d.put("deviceId", deviceId);
        d.put("name", deviceName);
        d.put("platform", "android");
        d.put("tcpPort", Protocol.TCP_PORT);
        return d;
    }

    private static JSONObject simpleFrame(String type, String key, String value) {
        JSONObject o = new JSONObject();
        try {
            o.put("type", type);
            if (key != null) o.put(key, value);
        } catch (Exception ignored) {
        }
        return o;
    }

    private void rejectSocket(Socket socket, String type, String key, String value) {
        try {
            Handshake.writeHeader(socket.getOutputStream(), simpleFrame(type, key, value));
        } catch (Exception ignored) {
        }
        closeQuietly(socket);
    }

    private void handleIncomingSocket(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            String remoteIp = Protocol.normalizeIp(socket.getInetAddress().getHostAddress());
            if (!Protocol.isPrivateIPv4(remoteIp)) {
                rejectSocket(socket, "error", "message", "仅允许同一局域网内的设备连接");
                return;
            }
            boolean busy;
            synchronized (lock) {
                busy = session != null || incoming != null;
            }
            if (busy) {
                rejectSocket(socket, "busy", "message", "对方正在连接其他设备，请稍后再试");
                return;
            }
            socket.setSoTimeout(8000);
            JSONObject hello;
            try {
                hello = Handshake.readHeader(socket.getInputStream());
            } catch (Exception e) {
                closeQuietly(socket);
                return;
            }
            if (!"hello".equals(hello.optString("type")) || !Protocol.APP_ID.equals(hello.optString("app"))) {
                rejectSocket(socket, "error", "message", "协议不匹配，请使用同一版本青鸟快传");
                return;
            }
            if (hello.optInt("v", -1) != Protocol.PROTOCOL_VERSION) {
                rejectSocket(socket, "error", "message", "两端软件版本不一致，请升级到同一版本");
                return;
            }
            String peerId = hello.optString("deviceId", "");
            if (peerId.isEmpty() || peerId.equals(deviceId)) {
                rejectSocket(socket, "error", "message", "不能连接到本机");
                return;
            }
            String peerName = hello.optString("name", "未命名设备");
            if (peerName.isEmpty()) peerName = "未命名设备";
            if (peerName.length() > 64) peerName = peerName.substring(0, 64);
            String peerPlatform = "android".equals(hello.optString("platform")) ? "android" : "windows";
            DeviceInfo peer = new DeviceInfo(peerId, peerName, peerPlatform, remoteIp, Protocol.TCP_PORT, System.currentTimeMillis());

            IncomingRequest req = new IncomingRequest(Protocol.makeId("req"), peer, socket);
            boolean rejected;
            synchronized (lock) {
                rejected = session != null || incoming != null;
                if (!rejected) incoming = req;
            }
            if (rejected) {
                rejectSocket(socket, "busy", "message", "对方正在连接其他设备，请稍后再试");
                return;
            }
            socket.setSoTimeout(250);
            req.timeoutTask = () -> onIncomingTimeout(req);
            main.postDelayed(req.timeoutTask, Protocol.REQUEST_TIMEOUT_MS);
            Thread monitor = new Thread(() -> monitorIncoming(req), "qn-in-monitor");
            monitor.setDaemon(true);
            req.monitorThread = monitor;
            monitor.start();
            final IncomingRequest event = req;
            postUi(l -> l.onIncomingRequest(event));
            refreshKeepAlive();
        } catch (Exception e) {
            closeQuietly(socket);
        }
    }

    /** 等待用户处理期间监视对方是否主动断开连接请求。 */
    private void monitorIncoming(IncomingRequest req) {
        try {
            InputStream in = req.socket.getInputStream();
            while (req.active) {
                try {
                    int b = in.read();
                    // 对方在握手阶段发送了多余数据或已关闭连接，均视为取消请求
                    if (b == -1 || b >= 0) break;
                } catch (SocketTimeoutException e) {
                    // 继续等待
                } catch (IOException e) {
                    break;
                }
            }
        } catch (Exception ignored) {
        }
        if (!req.active) return;
        boolean removed = false;
        synchronized (lock) {
            if (incoming == req && req.active) {
                incoming = null;
                req.active = false;
                removed = true;
            }
        }
        if (!removed) return;
        if (req.timeoutTask != null) main.removeCallbacks(req.timeoutTask);
        closeQuietly(req.socket);
        postUi(l -> l.onIncomingCancelled(req.requestId, "对方已取消连接请求"));
        refreshKeepAlive();
    }

    private void onIncomingTimeout(IncomingRequest req) {
        boolean removed = false;
        synchronized (lock) {
            if (incoming == req) {
                incoming = null;
                req.active = false;
                removed = true;
            }
        }
        if (!removed) return;
        netExec.execute(() -> {
            try {
                Handshake.writeHeader(req.socket.getOutputStream(),
                        simpleFrame("reject", "reason", "连接请求超时，对方未处理"));
            } catch (Exception ignored) {
            }
            closeQuietly(req.socket);
        });
        postUi(l -> l.onIncomingCancelled(req.requestId, "连接请求超时未处理"));
        refreshKeepAlive();
    }

    public void respondIncoming(final String requestId, final boolean accept) {
        netExec.execute(() -> {
            IncomingRequest req;
            synchronized (lock) {
                req = incoming;
                if (req == null || !req.requestId.equals(requestId)) {
                    emitError("连接请求已失效");
                    return;
                }
                incoming = null;
                req.active = false;
            }
            if (req.timeoutTask != null) main.removeCallbacks(req.timeoutTask);
            if (!accept) {
                try {
                    Handshake.writeHeader(req.socket.getOutputStream(),
                            simpleFrame("reject", "reason", "对方拒绝了连接请求"));
                } catch (Exception ignored) {
                }
                closeQuietly(req.socket);
                refreshKeepAlive();
                return;
            }
            req.accepted = true;
            try {
                if (req.monitorThread != null) req.monitorThread.join(900);
            } catch (InterruptedException ignored) {
            }
            try {
                req.socket.setSoTimeout(0);
                JSONObject resp = new JSONObject();
                resp.put("type", "accept");
                resp.put("sessionId", Protocol.makeId("sess"));
                resp.put("device", localDeviceJson());
                Handshake.writeHeader(req.socket.getOutputStream(), resp);
                FrameSocket fs = new FrameSocket(req.socket);
                boolean ok = false;
                synchronized (lock) {
                    if (session == null) {
                        createSessionLocked(fs, req.peer);
                        ok = true;
                    }
                }
                if (!ok) {
                    fs.close();
                }
                refreshKeepAlive();
                postUi(Listener::onSessionChanged);
            } catch (Exception e) {
                closeQuietly(req.socket);
                emitError("建立连接失败：" + msgOr(e, "网络异常"));
                refreshKeepAlive();
            }
        });
    }

    // ===================== 主动连接 =====================

    public void connect(String ipInput, DeviceInfo hint) {
        String ip = Protocol.normalizeIp(ipInput);
        if (!Protocol.isPrivateIPv4(ip)) {
            emitError("仅支持同一局域网内的私有 IP 地址");
            return;
        }
        if (ip.equals(primaryIp)) {
            emitError("不能连接本机");
            return;
        }
        ConnectState state = new ConnectState();
        state.ip = ip;
        state.port = Protocol.TCP_PORT;
        state.hint = hint;
        synchronized (lock) {
            if (session != null) {
                emitError("已连接设备，请先断开连接");
                return;
            }
            if (connecting != null) {
                emitError("正在连接其他设备，请稍候");
                return;
            }
            connecting = state;
        }
        postUi(Listener::onSessionChanged);
        refreshKeepAlive();
        Thread t = new Thread(() -> doConnect(state), "qn-connect");
        t.setDaemon(true);
        t.start();
    }

    private void doConnect(ConnectState state) {
        Socket socket = null;
        try {
            try {
                socket = Handshake.connect(state.ip, state.port, 5000);
            } catch (IOException e) {
                if (!state.cancelled) emitError(Handshake.friendlyConnectError(e));
                return;
            }
            state.socket = socket;
            if (state.cancelled) return;
            socket.setSoTimeout(Protocol.REQUEST_TIMEOUT_MS);
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("app", Protocol.APP_ID);
            hello.put("v", Protocol.PROTOCOL_VERSION);
            hello.put("deviceId", deviceId);
            hello.put("name", deviceName);
            hello.put("platform", "android");
            hello.put("tcpPort", Protocol.TCP_PORT);
            Handshake.writeHeader(socket.getOutputStream(), hello);

            JSONObject h;
            try {
                h = Handshake.readHeader(socket.getInputStream());
            } catch (SocketTimeoutException e) {
                if (!state.cancelled) emitError("等待对方接受超时，请确认对方已打开软件并处理连接请求");
                return;
            } catch (IOException e) {
                if (!state.cancelled) emitError("连接已断开，对方可能已取消或拒绝");
                return;
            }
            if (state.cancelled) return;
            String type = h.optString("type", "");
            if ("reject".equals(type)) {
                emitError(h.optString("reason", "对方拒绝了连接请求"));
                return;
            }
            if ("busy".equals(type)) {
                emitError(h.optString("message", "对方正在连接其他设备，请稍后再试"));
                return;
            }
            if ("error".equals(type)) {
                emitError(h.optString("message", "连接失败"));
                return;
            }
            if (!"accept".equals(type)) {
                emitError("协议错误：未知的握手响应");
                return;
            }
            JSONObject info = h.optJSONObject("device");
            String peerName = info != null ? info.optString("name", "") : "";
            if (peerName.isEmpty() && state.hint != null && state.hint.name != null) peerName = state.hint.name;
            if (peerName.isEmpty()) peerName = "对方设备";
            if (peerName.length() > 64) peerName = peerName.substring(0, 64);
            String peerId = info != null ? info.optString("deviceId", "") : "";
            String peerPlatform = info != null && "android".equals(info.optString("platform")) ? "android" : "windows";
            DeviceInfo peer = new DeviceInfo(peerId, peerName, peerPlatform, state.ip, Protocol.TCP_PORT, System.currentTimeMillis());

            socket.setSoTimeout(0);
            FrameSocket fs = new FrameSocket(socket);
            socket = null; // 所有权移交给会话
            boolean ok = false;
            synchronized (lock) {
                if (!state.cancelled && connecting == state && session == null) {
                    connecting = null;
                    createSessionLocked(fs, peer);
                    ok = true;
                }
            }
            if (!ok) fs.close();
            postUi(Listener::onSessionChanged);
        } catch (Exception e) {
            if (!state.cancelled) emitError("连接失败：" + msgOr(e, "网络异常"));
        } finally {
            if (socket != null) closeQuietly(socket);
            boolean changed = false;
            synchronized (lock) {
                if (connecting == state) {
                    connecting = null;
                    changed = true;
                }
            }
            if (changed) postUi(Listener::onSessionChanged);
            refreshKeepAlive();
        }
    }

    public void disconnect() {
        ConnectState cs;
        TransferSession s;
        synchronized (lock) {
            cs = connecting;
            if (cs != null) {
                connecting = null;
                cs.cancelled = true;
            }
            s = session;
        }
        if (cs != null) {
            Socket so = cs.socket;
            if (so != null) closeQuietly(so);
            postUi(Listener::onSessionChanged);
            refreshKeepAlive();
            return;
        }
        if (s != null) s.close("已断开连接", true);
        refreshKeepAlive();
    }

    // ===================== 会话与传输 =====================

    private class SessionEvents implements TransferListener {
        TransferSession owner;

        @Override
        public void onSendStart(StartInfo info) {
            sendActive = true;
            refreshKeepAlive();
            postUi(l -> l.onSendStart(info));
        }

        @Override
        public void onSendProgress(ProgressInfo info) {
            postUi(l -> l.onSendProgress(info));
        }

        @Override
        public void onSendComplete(CompleteInfo info) {
            sendActive = false;
            refreshKeepAlive();
            postUi(l -> l.onSendComplete(info));
        }

        @Override
        public void onReceiveStart(StartInfo info) {
            receiveActive = true;
            refreshKeepAlive();
            postUi(l -> l.onReceiveStart(info));
        }

        @Override
        public void onReceiveProgress(ProgressInfo info) {
            postUi(l -> l.onReceiveProgress(info));
        }

        @Override
        public void onReceiveComplete(CompleteInfo info) {
            receiveActive = false;
            refreshKeepAlive();
            postUi(l -> l.onReceiveComplete(info));
        }

        @Override
        public void onClosed(String reason) {
            handleSessionClosed(this, reason);
        }
    }

    /** 调用方必须持有 lock。 */
    private void createSessionLocked(FrameSocket fs, DeviceInfo peer) {
        SessionEvents events = new SessionEvents();
        TransferSession s = new TransferSession(fs, storage, events);
        events.owner = s;
        session = s;
        sessionPeer = peer;
        sendActive = false;
        receiveActive = false;
        s.start();
    }

    private void handleSessionClosed(SessionEvents events, String reason) {
        DeviceInfo oldPeer;
        synchronized (lock) {
            if (session == null || events.owner != session) return;
            oldPeer = sessionPeer;
            session = null;
            sessionPeer = null;
        }
        sendActive = false;
        receiveActive = false;
        refreshKeepAlive();
        String text = reason == null || reason.isEmpty() ? "连接已断开" : reason;
        postUi(Listener::onSessionChanged);
        postUi(l -> l.onDisconnected(text, oldPeer));
    }

    public boolean startTransfer(List<PendingFile> files) {
        TransferSession s;
        synchronized (lock) {
            s = session;
        }
        if (s == null) {
            emitError("尚未连接设备");
            return false;
        }
        if (files == null || files.isEmpty()) {
            emitError("没有待传输的文件");
            return false;
        }
        if (files.size() > 2000) {
            emitError("一次最多发送 2000 个文件");
            return false;
        }
        List<TransferSession.OutgoingFile> out = new ArrayList<>();
        for (PendingFile f : files) {
            InputFile src = new UriInputFile(ctx, Uri.parse(f.uri), f.name, f.size);
            out.add(new TransferSession.OutgoingFile(f.id, src));
        }
        try {
            s.sendBatch(out);
            return true;
        } catch (Exception e) {
            emitError(msgOr(e, "无法开始传输"));
            return false;
        }
    }

    /** 退出应用时释放网络资源，下次启动会重新初始化。 */
    public void shutdown() {
        synchronized (lifecycleLock) {
            if (stopped) return;
            stopped = true;
        }
        main.removeCallbacksAndMessages(null);
        TransferSession s;
        ConnectState cs;
        IncomingRequest req;
        synchronized (lock) {
            cs = connecting;
            connecting = null;
            if (cs != null) cs.cancelled = true;
            req = incoming;
            incoming = null;
            if (req != null) req.active = false;
            s = session;
            session = null;
            sessionPeer = null;
        }
        if (cs != null) {
            Socket so = cs.socket;
            if (so != null) closeQuietly(so);
        }
        if (req != null) {
            if (req.timeoutTask != null) main.removeCallbacks(req.timeoutTask);
            closeQuietly(req.socket);
        }
        if (s != null) {
            try {
                s.close("软件已关闭", true);
            } catch (Exception ignored) {
            }
        }
        DiscoveryService ds = discovery;
        discovery = null;
        if (ds != null) {
            try {
                ds.stop();
            } catch (Exception ignored) {
            }
        }
        ServerSocket ss;
        synchronized (lifecycleLock) {
            ss = serverSocket;
            serverSocket = null;
        }
        if (ss != null) {
            try {
                ss.close();
            } catch (Exception ignored) {
            }
        }
        WifiManager.MulticastLock ml = multicastLock;
        multicastLock = null;
        if (ml != null) {
            try {
                if (ml.isHeld()) ml.release();
            } catch (Exception ignored) {
            }
        }
        synchronized (keepAliveLock) {
            if (keepAliveRunning) {
                keepAliveRunning = false;
                keepAliveText = "";
                TransferService.stop(ctx);
            }
        }
        synchronized (TransferManager.class) {
            if (instance == this) instance = null;
        }
    }

    public void cancelTransfer() {
        TransferSession s;
        synchronized (lock) {
            s = session;
        }
        if (s != null) s.cancelOutgoing();
    }

    // ===================== 工具 =====================

    private void emitError(String message) {
        final String text = message == null || message.isEmpty() ? "操作失败" : message;
        postUi(l -> l.onError(text));
    }

    private static String msgOr(Exception e, String fallback) {
        String m = e == null ? null : e.getMessage();
        return m == null || m.isEmpty() ? fallback : m;
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }
}
