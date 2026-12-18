package com.qingniao.transfer.core;

import java.util.ArrayList;
import java.util.List;

/** 传输会话回调（在后台线程触发，UI 层需自行切回主线程）。 */
public interface TransferListener {
    void onSendStart(StartInfo info);
    void onSendProgress(ProgressInfo info);
    void onSendComplete(CompleteInfo info);

    void onReceiveStart(StartInfo info);
    void onReceiveProgress(ProgressInfo info);
    void onReceiveComplete(CompleteInfo info);

    void onClosed(String reason);

    class StartInfo {
        public String batchId;
        public int filesTotal;
        public long totalBytes;
        public long startedAt;
        public String savedDir;
        public String[] names;
        public long[] sizes;
    }

    class ProgressInfo {
        public String batchId;
        public int filesTotal;
        public int filesDone;
        public long bytesTotal;
        public long bytesDone;
        public long startedAt;
        public String currentName;
        public int currentIndex;
        public long currentSize;
        public long currentTransferred;
    }

    class FileResult {
        public String fileId;
        public String name;
        public String status; // ok | error | cancelled
        public String error;
        public String savedName;
        /** 保存成功后可用于打开文件的 Uri 字符串（可能为 null，由界面层按保存位置再解析）。 */
        public String savedUri;
        public long size;
        public long bytes;
    }

    class CompleteInfo {
        public String batchId;
        public String status; // complete | cancelled | error | interrupted
        public int filesTotal;
        public int ok;
        public int failed;
        public int cancelled;
        public long bytesTotal;
        public long bytesDone;
        public long elapsedMs;
        public String error;
        public String savedDir;
        public List<FileResult> files = new ArrayList<>();
    }
}
