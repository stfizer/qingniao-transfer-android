package com.qingniao.transfer.core;

/** 接收端存储抽象：准备一个不会覆盖同名文件的写入器。 */
public interface StorageProvider {
    String label();
    ReceiveFileWriter prepareFile(String rawName) throws Exception;

    interface ReceiveFileWriter {
        String savedName();
        void write(byte[] data, int offset, int length) throws Exception;
        void commit() throws Exception;
        void abort();

        /**
         * 保存成功后可用于打开/查看该文件的 Uri 字符串（content:// 或 SAF document Uri）。
         * 返回 null 表示由平台层自行解析（例如公共目录文件通过 FileProvider 生成）。
         */
        default String viewUri() {
            return null;
        }
    }
}
