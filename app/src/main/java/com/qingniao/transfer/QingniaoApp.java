package com.qingniao.transfer;

import android.app.Application;

/** 应用入口：持有全局唯一的传输管理器，保证 Activity 重建时连接不中断。 */
public class QingniaoApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        TransferManager.get(this);
    }
}
