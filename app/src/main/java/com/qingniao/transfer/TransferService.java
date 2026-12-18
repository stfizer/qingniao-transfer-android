package com.qingniao.transfer;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;

/**
 * 前台保活服务：连接/传输期间常驻一条低优先级通知，并持有 CPU 唤醒锁与 Wi-Fi 锁。
 * 作用：应用切到后台（打开系统文件选择器、切到其他应用、锁屏）时进程不会被系统冻结、
 * Wi-Fi 不会休眠，心跳线程继续运行，从而保持 TCP 连接不断开、传输可继续进行。
 */
public class TransferService extends Service {
    private static final String TAG = "Qingniao";
    private static final String CHANNEL_ID = "qingniao_keepalive";
    private static final int NOTIF_ID = 1001;
    static final String ACTION_START = "com.qingniao.transfer.action.KEEPALIVE_START";
    static final String EXTRA_TEXT = "text";

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private boolean foreground = false;

    /** 启动或更新保活服务。后台被系统限制启动时静默失败，回到前台会再次尝试。 */
    static void startOrUpdate(Context ctx, String text) {
        try {
            Intent i = new Intent(ctx, TransferService.class);
            i.setAction(ACTION_START);
            i.putExtra(EXTRA_TEXT, text == null ? "" : text);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception e) {
            Log.w(TAG, "keepalive service start failed", e);
        }
    }

    static void stop(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, TransferService.class));
        } catch (Exception e) {
            Log.w(TAG, "keepalive service stop failed", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String text = intent == null ? null : intent.getStringExtra(EXTRA_TEXT);
        if (text == null || text.isEmpty()) text = "正在保持连接，可切换到其他应用或锁屏";
        Notification n = buildNotification(text);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, n);
            }
            foreground = true;
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed", e);
        }
        acquireLocks();
        // 进程若被系统杀掉，连接也随之中断，不需要系统用空 Intent 重启服务
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        releaseLocks();
        try {
            if (foreground) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                foreground = false;
            }
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "后台保持连接", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("连接与传输期间在后台保持运行，避免切换应用或锁屏时断线");
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(ch);
        } catch (Exception e) {
            Log.w(TAG, "create channel failed", e);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_logo)
                .setContentTitle("青鸟快传 · 后台保持连接")
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
    }

    @SuppressLint("WakelockTimeout")
    private void acquireLocks() {
        if (wakeLock == null) {
            try {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qingniao:transfer");
                    wakeLock.setReferenceCounted(false);
                }
            } catch (Exception e) {
                Log.w(TAG, "wake lock unavailable", e);
            }
        }
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "wake lock acquire failed", e);
        }
        if (wifiLock == null) {
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    int mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                    wifiLock = wm.createWifiLock(mode, "qingniao:transfer");
                    if (wifiLock != null) wifiLock.setReferenceCounted(false);
                }
            } catch (Exception e) {
                Log.w(TAG, "wifi lock unavailable", e);
            }
        }
        try {
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception e) {
            Log.w(TAG, "wifi lock acquire failed", e);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        wakeLock = null;
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
        wifiLock = null;
    }
}
