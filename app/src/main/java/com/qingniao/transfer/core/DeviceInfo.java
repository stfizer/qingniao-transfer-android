package com.qingniao.transfer.core;

public class DeviceInfo {
    public String deviceId;
    public String name;
    public String platform; // windows | android
    public String ip;
    public int tcpPort;
    public long lastSeen;

    public DeviceInfo() {}

    public DeviceInfo(String deviceId, String name, String platform, String ip, int tcpPort, long lastSeen) {
        this.deviceId = deviceId;
        this.name = name;
        this.platform = platform;
        this.ip = ip;
        this.tcpPort = tcpPort;
        this.lastSeen = lastSeen;
    }

    public String platformLabel() {
        if ("android".equals(platform)) return "Android 手机";
        if ("windows".equals(platform)) return "Windows 电脑";
        return "局域网设备";
    }
}
