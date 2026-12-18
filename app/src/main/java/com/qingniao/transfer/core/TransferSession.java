package com.qingniao.transfer.core;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.json.JSONObject;

/**
 * 已建立的连接：支持双向同时发送/接收。
 * 读线程只负责解析帧与落盘/回 ACK；写线程由 FrameSocket 独占；发送在独立线程执行。
 */
public class TransferSession {
    public static class OutgoingFile {
        public final String id;
        public final InputFile source;

        public OutgoingFile(String id, InputFile source) {
            this.id = id;
            this.source = source;
        }
    }

    private static class OutFile {
        String id;
        InputFile source;
        String name;
        long size;
        String status = "pending";
        String error = null;
        String savedName = null;
    }

    private static class CurrentFile {
        String name;
        int index;
        long size;
        volatile long transferred;

        CurrentFile(String name, int index, long size, long transferred) {
            this.name = name;
            this.index = index;
            this.size = size;
            this.transferred = transferred;
        }
    }

    private static class OutgoingBatch {
        String batchId;
        List<OutFile> files;
        long totalBytes;
        long startedAt;
        volatile boolean cancelRequested = false;
        volatile boolean finished = false;
        volatile long bytesDone = 0;
        volatile int filesDone = 0;
        volatile CurrentFile current = null;
        volatile long lastEmit = 0;
    }

    private static class IncomingFile {
        String fileId;
        String rawName;
        String name;
        int index;
        long size;
        long received = 0;
        StorageProvider.ReceiveFileWriter writer;
        boolean failed = false;
        String error = null;
    }

    private static class IncomingBatch {
        String batchId;
        int filesTotal;
        long declaredTotal;
        long startedAt;
        long bytesReceived = 0;
        int filesDone = 0;
        List<TransferListener.FileResult> results = new ArrayList<>();
        IncomingFile current = null;
        volatile boolean finished = false;
        long lastEmit = 0;
    }

    private static class PendingAck {
        String fileId;
        CompletableFuture<JSONObject> future;
    }

    private final FrameSocket fsock;
    private final StorageProvider storage;
    private final TransferListener listener;
    private final int chunkSize;
    private final long ackTimeoutMs;
    private final long heartbeatMs;
    private final long deadTimeoutMs;

    private volatile boolean closed = false;
    private volatile String closeReason = null;
    private volatile OutgoingBatch outgoing = null;
    private volatile IncomingBatch incoming = null;
    private final Object ackLock = new Object();
    private PendingAck pendingAck = null;

    private Thread readerThread;
    private Thread heartbeatThread;
    private Thread watchdogThread;
    private Thread sendThread;

    public TransferSession(FrameSocket fsock, StorageProvider storage, TransferListener listener) {
        this(fsock, storage, listener, Protocol.CHUNK_SIZE, Protocol.ACK_TIMEOUT_MS,
                Protocol.HEARTBEAT_MS, Protocol.DEAD_TIMEOUT_MS);
    }

    public TransferSession(FrameSocket fsock, StorageProvider storage, TransferListener listener,
                           int chunkSize, long ackTimeoutMs, long heartbeatMs, long deadTimeoutMs) {
        this.fsock = fsock;
        this.storage = storage;
        this.listener = listener;
        this.chunkSize = chunkSize;
        this.ackTimeoutMs = ackTimeoutMs;
        this.heartbeatMs = heartbeatMs;
        this.deadTimeoutMs = deadTimeoutMs;
    }

    public boolean isClosed() {
        return closed;
    }

    public String getCloseReason() {
        return closeReason;
    }

    public void start() {
        readerThread = new Thread(this::readLoop, "qn-reader");
        readerThread.setDaemon(true);
        readerThread.start();
        heartbeatThread = new Thread(this::heartbeatLoop, "qn-heartbeat");
        heartbeatThread.setDaemon(true);
        heartbeatThread.start();
        watchdogThread = new Thread(this::watchdogLoop, "qn-watchdog");
        watchdogThread.setDaemon(true);
        watchdogThread.start();
    }

    private void heartbeatLoop() {
        try {
            while (!closed) {
                Thread.sleep(heartbeatMs);
                if (closed) break;
                JSONObject h = new JSONObject();
                h.put("type", "ping");
                fsock.send(h);
            }
        } catch (InterruptedException ignored) {
        } catch (Exception ignored) {}
    }

    private void watchdogLoop() {
        try {
            while (!closed) {
                Thread.sleep(3000);
                if (closed) break;
                long last = fsock.getLastReceived();
                if (System.currentTimeMillis() - last > deadTimeoutMs) {
                    // 进程被系统短暂挂起后恢复时，读线程可能还没来得及处理缓冲区里积压的心跳帧；
                    // 稍等片刻再确认一次，避免把“刚恢复”误判成对方离线。
                    Thread.sleep(600);
                    if (closed) break;
                    if (fsock.getLastReceived() == last
                            && System.currentTimeMillis() - fsock.getLastReceived() > deadTimeoutMs) {
                        close("连接超时，对方可能已离线", false);
                        return;
                    }
                }
            }
        } catch (InterruptedException ignored) {
        }
    }

    // ===================== 发送 =====================

    public String sendBatch(List<OutgoingFile> files) {
        if (closed) throw new IllegalStateException("连接已断开");
        if (outgoing != null) throw new IllegalStateException("已有发送任务正在进行");
        if (files == null || files.isEmpty()) throw new IllegalArgumentException("没有待发送的文件");
        OutgoingBatch batch = new OutgoingBatch();
        batch.batchId = Protocol.makeId("batch");
        batch.files = new ArrayList<>();
        boolean allKnown = true;
        long total = 0;
        for (OutgoingFile of : files) {
            if (of == null || of.source == null) continue;
            OutFile f = new OutFile();
            f.id = of.id == null || of.id.isEmpty() ? Protocol.makeId("f") : of.id;
            f.source = of.source;
            f.name = of.source.getName() == null ? "未命名文件" : of.source.getName();
            f.size = of.source.getSize();
            if (f.size < 0) allKnown = false;
            else total += f.size;
            batch.files.add(f);
        }
        if (batch.files.isEmpty()) throw new IllegalArgumentException("没有待发送的文件");
        batch.totalBytes = allKnown ? total : -1;
        batch.startedAt = System.currentTimeMillis();
        outgoing = batch;

        TransferListener.StartInfo info = new TransferListener.StartInfo();
        info.batchId = batch.batchId;
        info.filesTotal = batch.files.size();
        info.totalBytes = batch.totalBytes;
        info.startedAt = batch.startedAt;
        info.names = new String[batch.files.size()];
        info.sizes = new long[batch.files.size()];
        for (int i = 0; i < batch.files.size(); i++) {
            info.names[i] = batch.files.get(i).name;
            info.sizes[i] = batch.files.get(i).size;
        }
        if (listener != null) listener.onSendStart(info);

        sendThread = new Thread(() -> runOutgoing(batch), "qn-send");
        sendThread.setDaemon(true);
        sendThread.start();
        return batch.batchId;
    }

    public void cancelOutgoing() {
        OutgoingBatch b = outgoing;
        if (b != null && !b.finished) b.cancelRequested = true;
    }

    private void emitSendProgress(OutgoingBatch b, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - b.lastEmit < 100) return;
        b.lastEmit = now;
        TransferListener.ProgressInfo p = new TransferListener.ProgressInfo();
        p.batchId = b.batchId;
        p.filesTotal = b.files.size();
        p.filesDone = b.filesDone;
        p.bytesTotal = b.totalBytes;
        p.bytesDone = b.bytesDone;
        p.startedAt = b.startedAt;
        CurrentFile cf = b.current;
        if (cf != null) {
            p.currentName = cf.name;
            p.currentIndex = cf.index;
            p.currentSize = cf.size;
            p.currentTransferred = cf.transferred;
        }
        if (listener != null) listener.onSendProgress(p);
    }

    private synchronized void finishOutgoing(OutgoingBatch batch, String status, String error) {
        if (batch.finished) return;
        batch.finished = true;
        if (outgoing == batch) outgoing = null;
        TransferListener.CompleteInfo ci = new TransferListener.CompleteInfo();
        ci.batchId = batch.batchId;
        ci.status = status;
        ci.filesTotal = batch.files.size();
        ci.bytesTotal = batch.totalBytes;
        ci.bytesDone = batch.bytesDone;
        ci.elapsedMs = Math.max(0, System.currentTimeMillis() - batch.startedAt);
        ci.error = error;
        for (OutFile f : batch.files) {
            TransferListener.FileResult r = new TransferListener.FileResult();
            r.fileId = f.id;
            r.name = f.name;
            r.size = f.size;
            r.status = f.status;
            r.error = f.error;
            r.savedName = f.savedName;
            if ("ok".equals(f.status)) ci.ok++;
            else if ("error".equals(f.status)) ci.failed++;
            else if ("cancelled".equals(f.status)) ci.cancelled++;
            ci.files.add(r);
        }
        if (listener != null) listener.onSendComplete(ci);
    }

    private CompletableFuture<JSONObject> expectAck(String fileId) {
        synchronized (ackLock) {
            if (pendingAck != null) {
                pendingAck.future.completeExceptionally(new IOException("内部错误：ACK 队列错乱"));
            }
            PendingAck p = new PendingAck();
            p.fileId = fileId;
            p.future = new CompletableFuture<>();
            pendingAck = p;
            return p.future;
        }
    }

    private void resolveAck(JSONObject h) {
        PendingAck p;
        synchronized (ackLock) {
            p = pendingAck;
            if (p == null || !p.fileId.equals(h.optString("fileId", ""))) return;
            pendingAck = null;
        }
        p.future.complete(h);
    }

    private void failPendingAck(Exception e) {
        PendingAck p;
        synchronized (ackLock) {
            p = pendingAck;
            pendingAck = null;
        }
        if (p != null) p.future.completeExceptionally(e);
    }

    private JSONObject awaitAck(CompletableFuture<JSONObject> future, String fileId) throws IOException {
        try {
            return future.get(ackTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            synchronized (ackLock) {
                if (pendingAck != null && pendingAck.fileId.equals(fileId)) pendingAck = null;
            }
            throw new IOException("等待接收方确认超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("发送被中断");
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String msg = cause.getMessage();
            throw new IOException(msg == null || msg.isEmpty() ? "连接已断开" : msg);
        }
    }

    private JSONObject header(String type) throws Exception {
        JSONObject h = new JSONObject();
        h.put("type", type);
        return h;
    }

    private void runOutgoing(OutgoingBatch batch) {
        try {
            JSONObject start = header("batch_start");
            start.put("batchId", batch.batchId);
            start.put("count", batch.files.size());
            start.put("totalBytes", batch.totalBytes);
            fsock.sendAndWait(start, null, 0);
            emitSendProgress(batch, true);

            boolean cancelledAny = false;
            boolean skippedAny = false;
            for (int i = 0; i < batch.files.size(); i++) {
                if (batch.finished) return;
                OutFile f = batch.files.get(i);
                if (batch.cancelRequested) {
                    skippedAny = true;
                    for (int j = i; j < batch.files.size(); j++) {
                        if ("pending".equals(batch.files.get(j).status)) batch.files.get(j).status = "cancelled";
                    }
                    break;
                }
                InputStream in;
                try {
                    in = f.source.open();
                } catch (Exception e) {
                    f.status = "error";
                    f.error = "无法读取文件（可能已被移动或删除）";
                    batch.filesDone++;
                    emitSendProgress(batch, true);
                    continue;
                }
                CurrentFile cf = new CurrentFile(f.name, i, f.size, 0);
                batch.current = cf;
                boolean fileCancelled = false;
                boolean readFailed = false;
                CompletableFuture<JSONObject> ackFuture = null;
                try {
                    JSONObject fs = header("file_start");
                    fs.put("batchId", batch.batchId);
                    fs.put("fileId", f.id);
                    fs.put("index", i);
                    fs.put("name", f.name);
                    fs.put("size", f.size);
                    fsock.sendAndWait(fs, null, 0);
                    ackFuture = expectAck(f.id);
                    byte[] buf = new byte[chunkSize];
                    int seq = 0;
                    long fileSent = 0;
                    while (true) {
                        if (batch.cancelRequested) { fileCancelled = true; break; }
                        int n;
                        try {
                            n = in.read(buf);
                        } catch (IOException e) {
                            readFailed = true;
                            break;
                        }
                        if (n < 0) break;
                        JSONObject ch = header("file_chunk");
                        ch.put("batchId", batch.batchId);
                        ch.put("fileId", f.id);
                        ch.put("seq", seq++);
                        ch.put("offset", fileSent);
                        fsock.sendAndWait(ch, buf, n);
                        fileSent += n;
                        batch.bytesDone += n;
                        cf.transferred = fileSent;
                        emitSendProgress(batch, false);
                        if (batch.cancelRequested) { fileCancelled = true; break; }
                    }

                    if (readFailed) {
                        JSONObject cancel = header("file_cancel");
                        cancel.put("batchId", batch.batchId);
                        cancel.put("fileId", f.id);
                        cancel.put("reason", "error");
                        fsock.sendAndWait(cancel, null, 0);
                        try { awaitAck(ackFuture, f.id); } catch (IOException e) { if (closed) throw e; }
                        if (closed) throw new IOException("连接已断开");
                        f.status = "error";
                        f.error = "读取文件失败";
                    } else if (fileCancelled) {
                        JSONObject cancel = header("file_cancel");
                        cancel.put("batchId", batch.batchId);
                        cancel.put("fileId", f.id);
                        cancel.put("reason", "cancelled");
                        fsock.sendAndWait(cancel, null, 0);
                        awaitAck(ackFuture, f.id);
                        f.status = "cancelled";
                        cancelledAny = true;
                    } else {
                        JSONObject end = header("file_end");
                        end.put("batchId", batch.batchId);
                        end.put("fileId", f.id);
                        fsock.sendAndWait(end, null, 0);
                        JSONObject ack = awaitAck(ackFuture, f.id);
                        if ("ok".equals(ack.optString("status", ""))) {
                            f.status = "ok";
                            f.savedName = ack.optString("savedName", f.name);
                        } else {
                            f.status = "error";
                            f.error = ack.optString("error", "接收方保存失败");
                        }
                    }
                } finally {
                    try { in.close(); } catch (Exception ignored) {}
                }
                batch.filesDone++;
                batch.current = null;
                emitSendProgress(batch, true);
                if (batch.finished) return;
            }

            if (batch.finished) return;
            if (cancelledAny || skippedAny) {
                JSONObject cancel = header("batch_cancel");
                cancel.put("batchId", batch.batchId);
                fsock.sendAndWait(cancel, null, 0);
                finishOutgoing(batch, "cancelled", null);
            } else {
                JSONObject end = header("batch_end");
                end.put("batchId", batch.batchId);
                fsock.sendAndWait(end, null, 0);
                finishOutgoing(batch, "complete", null);
            }
        } catch (Exception e) {
            if (!batch.finished) {
                String msg = e.getMessage();
                finishOutgoing(batch, "error", msg == null || msg.isEmpty() ? "发送失败" : msg);
            }
        }
    }

    // ===================== 接收 =====================

    private void emitReceiveProgress(IncomingBatch inc, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - inc.lastEmit < 100) return;
        inc.lastEmit = now;
        TransferListener.ProgressInfo p = new TransferListener.ProgressInfo();
        p.batchId = inc.batchId;
        p.filesTotal = inc.filesTotal;
        p.filesDone = inc.filesDone;
        p.bytesTotal = inc.declaredTotal;
        p.bytesDone = inc.bytesReceived;
        p.startedAt = inc.startedAt;
        IncomingFile cf = inc.current;
        if (cf != null) {
            p.currentName = cf.name;
            p.currentIndex = cf.index;
            p.currentSize = cf.size;
            p.currentTransferred = cf.received;
        }
        if (listener != null) listener.onReceiveProgress(p);
    }

    private synchronized void finishIncoming(IncomingBatch inc, String status, String error) {
        if (inc.finished) return;
        inc.finished = true;
        if (incoming == inc) incoming = null;
        if (inc.current != null) {
            IncomingFile cur = inc.current;
            inc.current = null;
            if (cur.writer != null) {
                try { cur.writer.abort(); } catch (Exception ignored) {}
                cur.writer = null;
            }
        }
        TransferListener.CompleteInfo ci = new TransferListener.CompleteInfo();
        ci.batchId = inc.batchId;
        ci.status = status;
        ci.filesTotal = inc.filesTotal;
        ci.bytesTotal = inc.declaredTotal;
        ci.bytesDone = inc.bytesReceived;
        ci.elapsedMs = Math.max(0, System.currentTimeMillis() - inc.startedAt);
        ci.error = error;
        ci.savedDir = storage.label();
        for (TransferListener.FileResult r : inc.results) {
            ci.files.add(r);
            if ("ok".equals(r.status)) ci.ok++;
            else if ("error".equals(r.status)) ci.failed++;
            else if ("cancelled".equals(r.status)) ci.cancelled++;
        }
        if (listener != null) listener.onReceiveComplete(ci);
    }

    private IncomingBatch requireIncoming(JSONObject h) throws IOException {
        IncomingBatch inc = incoming;
        if (inc == null || inc.finished || !inc.batchId.equals(h.optString("batchId", ""))) {
            throw new IOException("协议错误：接收批次不匹配");
        }
        return inc;
    }

    private void onBatchStart(JSONObject h) throws Exception {
        String batchId = h.optString("batchId", "");
        if (batchId.isEmpty()) throw new IOException("协议错误：批次号非法");
        if (incoming != null) throw new IOException("协议错误：上一接收批次尚未结束");
        IncomingBatch inc = new IncomingBatch();
        inc.batchId = batchId;
        inc.filesTotal = Math.max(0, h.optInt("count", 0));
        inc.declaredTotal = h.has("totalBytes") ? h.optLong("totalBytes", -1) : -1;
        inc.startedAt = System.currentTimeMillis();
        incoming = inc;
        TransferListener.StartInfo info = new TransferListener.StartInfo();
        info.batchId = inc.batchId;
        info.filesTotal = inc.filesTotal;
        info.totalBytes = inc.declaredTotal;
        info.startedAt = inc.startedAt;
        info.savedDir = storage.label();
        if (listener != null) listener.onReceiveStart(info);
        emitReceiveProgress(inc, true);
    }

    private void onFileStart(JSONObject h) throws Exception {
        IncomingBatch inc = requireIncoming(h);
        String fileId = h.optString("fileId", "");
        if (fileId.isEmpty()) throw new IOException("协议错误：文件编号非法");
        if (inc.current != null) throw new IOException("协议错误：上一文件尚未结束");
        String rawName = h.optString("name", "");
        if (rawName.length() > 512) rawName = rawName.substring(0, 512);
        long size = h.has("size") && !h.isNull("size") ? h.optLong("size", -1) : -1;
        IncomingFile cur = new IncomingFile();
        cur.fileId = fileId;
        cur.rawName = rawName;
        cur.name = Protocol.sanitizeFilename(rawName);
        cur.index = h.has("index") ? h.optInt("index", inc.filesDone) : inc.filesDone;
        cur.size = size;
        inc.current = cur;
        try {
            cur.writer = storage.prepareFile(rawName);
            cur.name = cur.writer.savedName();
        } catch (Exception e) {
            cur.failed = true;
            cur.writer = null;
            String msg = e.getMessage();
            cur.error = "无法创建保存文件：" + (msg == null ? "未知错误" : msg);
        }
        if (closed || inc.finished) {
            if (cur.writer != null) {
                try { cur.writer.abort(); } catch (Exception ignored) {}
            }
            return;
        }
        emitReceiveProgress(inc, true);
    }

    private void onFileChunk(IncomingBatch inc, JSONObject h, byte[] payload) throws Exception {
        IncomingFile cur = inc.current;
        if (cur == null || !cur.fileId.equals(h.optString("fileId", ""))) {
            throw new IOException("协议错误：数据块与文件不匹配");
        }
        int len = payload == null ? 0 : payload.length;
        cur.received += len;
        inc.bytesReceived += len;
        if (cur.writer != null && !cur.failed) {
            try {
                cur.writer.write(payload, 0, len);
            } catch (Exception e) {
                cur.failed = true;
                String msg = e.getMessage();
                cur.error = "写入文件失败：" + (msg == null ? "可能是存储空间不足" : msg);
                StorageProvider.ReceiveFileWriter w = cur.writer;
                cur.writer = null;
                try { w.abort(); } catch (Exception ignored) {}
            }
        }
        if (closed || inc.finished) return;
        emitReceiveProgress(inc, false);
    }

    private void onFileEnd(IncomingBatch inc, JSONObject h) throws Exception {
        IncomingFile cur = inc.current;
        if (cur == null || !cur.fileId.equals(h.optString("fileId", ""))) {
            throw new IOException("协议错误：文件结束帧不匹配");
        }
        inc.current = null;
        String status = "ok";
        String error = "";
        String savedName = cur.name;
        if (cur.failed) {
            status = "error";
            error = cur.error == null ? "保存文件失败" : cur.error;
            if (cur.writer != null) { try { cur.writer.abort(); } catch (Exception ignored) {} }
        } else if (cur.writer != null) {
            try {
                cur.writer.commit();
                savedName = cur.writer.savedName();
            } catch (Exception e) {
                status = "error";
                String msg = e.getMessage();
                error = "保存文件失败：" + (msg == null ? "未知错误" : msg);
                try { cur.writer.abort(); } catch (Exception ignored) {}
            }
        } else {
            status = "error";
            error = "保存文件失败";
        }
        if (closed || inc.finished) return;
        TransferListener.FileResult r = new TransferListener.FileResult();
        r.fileId = cur.fileId;
        r.name = cur.name;
        r.size = cur.size;
        r.bytes = cur.received;
        r.status = status;
        r.savedName = savedName;
        if ("ok".equals(status) && cur.writer != null) {
            try {
                r.savedUri = cur.writer.viewUri();
            } catch (Exception ignored) {
            }
        }
        r.error = error.isEmpty() ? null : error;
        inc.results.add(r);
        inc.filesDone++;
        emitReceiveProgress(inc, true);

        JSONObject ack = header("file_ack");
        ack.put("batchId", inc.batchId);
        ack.put("fileId", cur.fileId);
        ack.put("status", status);
        ack.put("savedName", savedName);
        ack.put("error", error);
        fsock.send(ack);
    }

    private void onFileCancel(IncomingBatch inc, JSONObject h) throws Exception {
        IncomingFile cur = inc.current;
        if (cur == null || !cur.fileId.equals(h.optString("fileId", ""))) {
            throw new IOException("协议错误：取消帧与文件不匹配");
        }
        inc.current = null;
        if (cur.writer != null) { try { cur.writer.abort(); } catch (Exception ignored) {} }
        boolean failed = "error".equals(h.optString("reason", ""));
        String status = failed ? "error" : "cancelled";
        TransferListener.FileResult r = new TransferListener.FileResult();
        r.fileId = cur.fileId;
        r.name = cur.name;
        r.size = cur.size;
        r.bytes = cur.received;
        r.status = status;
        r.savedName = null;
        r.error = failed ? "发送方读取文件失败" : null;
        inc.results.add(r);
        inc.filesDone++;
        if (closed || inc.finished) return;
        emitReceiveProgress(inc, true);

        JSONObject ack = header("file_ack");
        ack.put("batchId", inc.batchId);
        ack.put("fileId", cur.fileId);
        ack.put("status", status);
        ack.put("savedName", "");
        ack.put("error", failed ? "发送方读取文件失败" : "");
        fsock.send(ack);
    }

    private void onBatchCancel(JSONObject h) throws Exception {
        IncomingBatch inc = incoming;
        if (inc == null || inc.finished || !inc.batchId.equals(h.optString("batchId", ""))) return;
        IncomingFile cur = inc.current;
        if (cur != null) {
            inc.current = null;
            if (cur.writer != null) { try { cur.writer.abort(); } catch (Exception ignored) {} }
            TransferListener.FileResult r = new TransferListener.FileResult();
            r.fileId = cur.fileId;
            r.name = cur.name;
            r.size = cur.size;
            r.bytes = cur.received;
            r.status = "cancelled";
            r.savedName = null;
            inc.results.add(r);
            inc.filesDone++;
        }
        finishIncoming(inc, "cancelled", null);
    }

    private void onBatchEnd(JSONObject h) throws Exception {
        IncomingBatch inc = requireIncoming(h);
        if (inc.current != null) throw new IOException("协议错误：批次结束时仍有文件未关闭");
        finishIncoming(inc, "complete", null);
    }

    // ===================== 读取循环与关闭 =====================

    private void readLoop() {
        String reason = "对方已断开连接";
        try {
            while (!closed) {
                FrameSocket.Frame frame = fsock.readFrame();
                if (frame == null) break;
                if (closed) break;
                handleFrame(frame);
                if (closed) break;
            }
        } catch (Exception e) {
            if (!closed) {
                String msg = e.getMessage();
                reason = msg == null || msg.isEmpty() ? "连接异常" : msg;
            }
        }
        if (!closed) finalizeClose(reason, false);
    }

    private void handleFrame(FrameSocket.Frame frame) throws Exception {
        JSONObject h = frame.header;
        String type = h.optString("type", "");
        switch (type) {
            case "ping": {
                JSONObject pong = header("pong");
                fsock.send(pong);
                break;
            }
            case "pong":
                break;
            case "bye":
                finalizeClose("对方已断开连接", false);
                break;
            case "file_ack":
                resolveAck(h);
                break;
            case "batch_start":
                onBatchStart(h);
                break;
            case "file_start":
                onFileStart(h);
                break;
            case "file_chunk": {
                IncomingBatch inc = requireIncoming(h);
                onFileChunk(inc, h, frame.payload);
                break;
            }
            case "file_end":
                onFileEnd(requireIncoming(h), h);
                break;
            case "file_cancel":
                onFileCancel(requireIncoming(h), h);
                break;
            case "batch_cancel":
                onBatchCancel(h);
                break;
            case "batch_end":
                onBatchEnd(h);
                break;
            default:
                throw new IOException("协议错误：未知帧 " + (type.length() > 24 ? type.substring(0, 24) : type));
        }
    }

    /** 主动断开：尽量先发 bye，再关闭。 */
    public void close(String reason, boolean notifyPeer) {
        if (closed) return;
        String text = reason == null || reason.isEmpty() ? "连接已断开" : reason;
        if (notifyPeer) {
            try {
                JSONObject bye = new JSONObject();
                bye.put("type", "bye");
                bye.put("reason", text);
                CompletableFuture<Void> f = fsock.send(bye);
                try { f.get(200, TimeUnit.MILLISECONDS); } catch (Exception ignored) {}
            } catch (Exception ignored) {}
        }
        finalizeClose(text, notifyPeer);
    }

    private synchronized void finalizeClose(String reason, boolean notifyPeer) {
        if (closed) return;
        closed = true;
        closeReason = reason;
        fsock.close();
        failPendingAck(new IOException("连接已断开"));
        if (heartbeatThread != null) heartbeatThread.interrupt();
        if (watchdogThread != null) watchdogThread.interrupt();

        OutgoingBatch ob = outgoing;
        if (ob != null && !ob.finished) {
            for (OutFile f : ob.files) {
                if ("pending".equals(f.status)) f.status = "error";
            }
            finishOutgoing(ob, "error", reason);
        }
        IncomingBatch ib = incoming;
        if (ib != null && !ib.finished) {
            finishIncoming(ib, "interrupted", reason);
        }
        if (listener != null) listener.onClosed(reason);
    }
}
