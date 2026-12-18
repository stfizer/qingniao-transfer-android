package com.qingniao.transfer;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/** 握手阶段的单帧读写（握手帧无二进制负载）。 */
final class Handshake {
    private Handshake() {}

    static JSONObject readHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            buf.write(b);
            if (buf.size() > 64 * 1024) throw new IOException("协议错误：控制帧过长");
        }
        if (b == -1) {
            if (!any) throw new IOException("连接已断开");
            throw new IOException("连接已断开");
        }
        try {
            return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("协议错误：无法解析控制帧");
        }
    }

    static void writeHeader(OutputStream out, JSONObject header) throws IOException {
        byte[] data = (header.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        out.write(data);
        out.flush();
    }

    static Socket connect(String ip, int port, int timeoutMs) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, port), timeoutMs);
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
        } catch (IOException e) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
            throw e;
        }
        return socket;
    }

    static String friendlyConnectError(Exception e) {
        if (e instanceof SocketTimeoutException) return "连接超时，请确认对方已打开青鸟快传并连接到同一 Wi-Fi";
        String msg = e == null ? null : e.getMessage();
        if (msg != null) {
            String lower = msg.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("refused")) return "对方未在监听，请确认对方已打开青鸟快传";
            if (lower.contains("unreachable") || lower.contains("no route")) return "无法访问该地址，请确认两台设备连接同一个 Wi-Fi";
            if (lower.contains("timed out")) return "连接超时，请确认对方已打开青鸟快传并连接到同一 Wi-Fi";
        }
        return "无法连接：" + (msg == null || msg.isEmpty() ? "网络异常" : msg);
    }
}
