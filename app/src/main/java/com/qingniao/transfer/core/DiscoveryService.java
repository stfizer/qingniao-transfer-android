package com.qingniao.transfer.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.json.JSONObject;

/** UDP 广播设备发现，纯 Java 实现，PC/JVM 测试与 Android 共用。 */
public class DiscoveryService {
    public interface Listener {
        void onDevice(DeviceInfo device);
        void onRemove(String deviceId);
        void onError(String message);
    }

    private final String deviceId;
    private final String deviceName;
    private final String platform;
    private final int tcpPort;
    private final int udpPort;
    private final Listener listener;

    private DatagramSocket socket;
    private Thread receiverThread;
    private Thread announcerThread;
    private volatile boolean running = false;

    public DiscoveryService(String deviceId, String deviceName, String platform, int tcpPort, int udpPort, Listener listener) {
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.platform = platform;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
        this.listener = listener;
    }

    public void start() {
        if (running) return;
        running = true;
        try {
            DatagramSocket s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(udpPort));
            s.setBroadcast(true);
            socket = s;
        } catch (Exception e) {
            running = false;
            if (listener != null) listener.onError("设备发现服务启动失败：" + e.getMessage());
            return;
        }
        receiverThread = new Thread(this::receiveLoop, "qn-discovery-rx");
        receiverThread.setDaemon(true);
        receiverThread.start();
        announcerThread = new Thread(this::announceLoop, "qn-discovery-tx");
        announcerThread.setDaemon(true);
        announcerThread.start();
    }

    private void announceLoop() {
        announce();
        discover();
        while (running) {
            try {
                Thread.sleep(Protocol.DISCOVERY_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (running) announce();
        }
    }

    private JSONObject baseMessage(String kind) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("app", Protocol.APP_ID);
            obj.put("v", Protocol.PROTOCOL_VERSION);
            obj.put("kind", kind);
            obj.put("deviceId", deviceId);
            obj.put("name", deviceName);
            obj.put("platform", platform);
            obj.put("tcpPort", tcpPort);
            obj.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {}
        return obj;
    }

    private Set<String> broadcastTargets() {
        Set<String> targets = new LinkedHashSet<>();
        targets.add("255.255.255.255");
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress addr = ia.getAddress();
                    if (!(addr instanceof Inet4Address)) continue;
                    InetAddress bc = ia.getBroadcast();
                    if (bc != null) targets.add(bc.getHostAddress());
                }
            }
        } catch (Exception ignored) {}
        return targets;
    }

    private void sendTo(JSONObject msg, String host, int port) {
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        try {
            byte[] data = msg.toString().getBytes(StandardCharsets.UTF_8);
            DatagramPacket packet = new DatagramPacket(data, data.length, InetAddress.getByName(host), port);
            s.send(packet);
        } catch (Exception ignored) {}
    }

    public void announce() {
        JSONObject msg = baseMessage("announce");
        for (String target : broadcastTargets()) sendTo(msg, target, udpPort);
    }

    public void discover() {
        JSONObject msg = baseMessage("discover");
        for (String target : broadcastTargets()) sendTo(msg, target, udpPort);
    }

    private void receiveLoop() {
        byte[] buf = new byte[8192];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);
                String text = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                handleMessage(text, packet.getAddress(), packet.getPort());
            } catch (Exception e) {
                if (running && socket != null && !socket.isClosed() && listener != null) {
                    // 单次接收异常不终止服务
                }
                if (!running) return;
            }
        }
    }

    private void handleMessage(String text, InetAddress address, int port) {
        JSONObject msg;
        try {
            msg = new JSONObject(text);
        } catch (Exception e) {
            return;
        }
        if (!Protocol.APP_ID.equals(msg.optString("app"))) return;
        if (msg.optInt("v", -1) != Protocol.PROTOCOL_VERSION) return;
        String id = msg.optString("deviceId", "");
        if (id.isEmpty() || id.equals(deviceId)) return;
        String kind = msg.optString("kind", "");
        if ("bye".equals(kind)) {
            if (listener != null) listener.onRemove(id);
            return;
        }
        if (!"announce".equals(kind) && !"discover".equals(kind)) return;
        String ip = Protocol.normalizeIp(address.getHostAddress());
        int portValue = msg.optInt("tcpPort", tcpPort);
        if (portValue <= 0 || portValue > 65535) portValue = tcpPort;
        DeviceInfo device = new DeviceInfo(
                id,
                trimName(msg.optString("name", "未命名设备")),
                "android".equals(msg.optString("platform")) ? "android" : "windows",
                ip, portValue, System.currentTimeMillis());
        if (listener != null) listener.onDevice(device);

        boolean unicast = msg.optBoolean("unicast", false);
        if ("discover".equals(kind)) {
            JSONObject reply = baseMessage("announce");
            try { reply.put("unicast", true); } catch (Exception ignored) {}
            sendTo(reply, address.getHostAddress(), port);
        } else if (!unicast) {
            JSONObject reply = baseMessage("announce");
            try { reply.put("unicast", true); } catch (Exception ignored) {}
            sendTo(reply, address.getHostAddress(), port);
        }
    }

    private static String trimName(String name) {
        if (name == null || name.isEmpty()) return "未命名设备";
        return name.length() > 64 ? name.substring(0, 64) : name;
    }

    public void stop() {
        if (!running && socket == null) return;
        running = false;
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                JSONObject bye = baseMessage("bye");
                byte[] data = bye.toString().getBytes(StandardCharsets.UTF_8);
                for (String target : broadcastTargets()) {
                    try {
                        s.send(new DatagramPacket(data, data.length, InetAddress.getByName(target), udpPort));
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
            try { s.close(); } catch (Exception ignored) {}
        }
        if (receiverThread != null) receiverThread.interrupt();
        if (announcerThread != null) announcerThread.interrupt();
        receiverThread = null;
        announcerThread = null;
    }
}
