package com.qingniao.transfer.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.json.JSONObject;

/**
 * 帧协议：JSON 头一行（以 \n 结尾）+ bytes 指定的二进制负载。
 * 写线程单独负责所有发送，保证帧顺序；读线程由 TransferSession 驱动。
 */
public class FrameSocket {
    public static class Frame {
        public JSONObject header;
        public byte[] payload;
    }

    private static class Outbound {
        byte[] header;
        byte[] payload;
        int length;
        CompletableFuture<Void> done;
    }

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final BlockingQueue<Outbound> queue = new LinkedBlockingQueue<>();
    private final Thread writerThread;
    private volatile boolean closed = false;
    private volatile long lastReceived = System.currentTimeMillis();

    public FrameSocket(Socket socket) throws IOException {
        this.socket = socket;
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
        } catch (Exception ignored) {}
        this.in = new java.io.BufferedInputStream(socket.getInputStream(), Protocol.CHUNK_SIZE);
        this.out = new java.io.BufferedOutputStream(socket.getOutputStream(), Protocol.CHUNK_SIZE);
        this.writerThread = new Thread(this::writerLoop, "qn-writer");
        this.writerThread.setDaemon(true);
        this.writerThread.start();
    }

    public long getLastReceived() {
        return lastReceived;
    }

    public boolean isClosed() {
        return closed;
    }

    public String getRemoteAddress() {
        return socket.getInetAddress() == null ? "" : socket.getInetAddress().getHostAddress();
    }

    /** 异步发送一帧（控制帧用），返回的 Future 在写入并 flush 后完成。 */
    public CompletableFuture<Void> send(JSONObject header) {
        return send(header, null, 0);
    }

    public CompletableFuture<Void> send(JSONObject header, byte[] payload, int length) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        if (closed) {
            future.completeExceptionally(new IOException("连接已断开"));
            return future;
        }
        try {
            JSONObject copy = new JSONObject(header.toString());
            copy.put("bytes", length);
            byte[] line = (copy.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            if (line.length > Protocol.MAX_HEADER_BYTES) throw new IOException("控制帧过长");
            Outbound ob = new Outbound();
            ob.header = line;
            ob.payload = payload;
            ob.length = length;
            ob.done = future;
            queue.offer(ob);
        } catch (Exception e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    /** 阻塞直到该帧写入并 flush；用于发送文件的背压与顺序保证。 */
    public void sendAndWait(JSONObject header, byte[] payload, int length) throws IOException {
        CompletableFuture<Void> f = send(header, payload, length);
        try {
            f.get(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("发送被中断");
        } catch (TimeoutException e) {
            throw new IOException("发送超时");
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IOException(cause.getMessage() == null ? "发送失败" : cause.getMessage());
        }
    }

    private void writerLoop() {
        try {
            while (true) {
                Outbound ob = queue.take();
                if (closed) {
                    ob.done.completeExceptionally(new IOException("连接已断开"));
                    continue;
                }
                try {
                    out.write(ob.header);
                    if (ob.payload != null && ob.length > 0) out.write(ob.payload, 0, ob.length);
                    out.flush();
                    ob.done.complete(null);
                } catch (Exception e) {
                    ob.done.completeExceptionally(new IOException("连接已断开"));
                    failAll(e);
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            failQueued();
        }
    }

    private void failAll(Exception cause) {
        closed = true;
        try { socket.close(); } catch (Exception ignored) {}
        failQueued();
    }

    private void failQueued() {
        Outbound ob;
        while ((ob = queue.poll()) != null) {
            ob.done.completeExceptionally(new IOException("连接已断开"));
        }
    }

    /** 读取一帧；对端正常关闭时返回 null。 */
    public Frame readFrame() throws IOException {
        ByteArrayOutputStream headerBytes = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            headerBytes.write(b);
            if (headerBytes.size() > Protocol.MAX_HEADER_BYTES) throw new IOException("协议错误：控制帧过长");
        }
        if (b == -1) {
            if (!any) return null;
            throw new EOFException("连接已断开");
        }
        JSONObject header;
        try {
            header = new JSONObject(new String(headerBytes.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("协议错误：无法解析控制帧");
        }
        if (!header.has("type")) throw new IOException("协议错误：缺少帧类型");
        int bytes = header.optInt("bytes", 0);
        if (bytes < 0 || bytes > Protocol.MAX_FRAME_PAYLOAD) throw new IOException("协议错误：负载长度非法");
        byte[] payload = new byte[bytes];
        int off = 0;
        while (off < bytes) {
            int n = in.read(payload, off, bytes - off);
            if (n < 0) throw new EOFException("连接已断开");
            off += n;
        }
        lastReceived = System.currentTimeMillis();
        Frame frame = new Frame();
        frame.header = header;
        frame.payload = payload;
        return frame;
    }

    public void close() {
        if (closed && socket.isClosed()) return;
        closed = true;
        try { socket.close(); } catch (Exception ignored) {}
        writerThread.interrupt();
        failQueued();
    }
}
