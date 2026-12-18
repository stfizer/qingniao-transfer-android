package com.qingniao.transfer.core;

import java.io.InputStream;

/** 发送端可读取的文件来源（PC 测试用本地文件，Android 用 content Uri）。 */
public interface InputFile {
    String getName();
    /** 文件大小；未知时返回 -1。 */
    long getSize();
    InputStream open() throws Exception;
}
