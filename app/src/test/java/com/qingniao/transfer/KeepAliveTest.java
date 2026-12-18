package com.qingniao.transfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.Dialog;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.qingniao.transfer.core.Protocol;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowService;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 后台保活：前台服务、通知与“打开文件选择器进入后台不断连”的验证。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = {KeepAliveTest.ShadowTransferService.class})
public class KeepAliveTest {

    /** 记录 TransferManager 对保活服务的启动/停止调用，避免在 JVM 测试里真的跑服务生命周期。 */
    @Implements(TransferService.class)
    public static class ShadowTransferService extends ShadowService {
        static final List<String> started = Collections.synchronizedList(new ArrayList<>());
        static int stops = 0;

        static void reset() {
            started.clear();
            stops = 0;
        }

        @Implementation
        protected static void startOrUpdate(Context ctx, String text) {
            started.add(text == null ? "" : text);
        }

        @Implementation
        protected static void stop(Context ctx) {
            stops++;
        }
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
        ShadowLooper.shadowMainLooper().idle();
    }

    private static void resetManager() throws Exception {
        Field f = TransferManager.class.getDeclaredField("instance");
        f.setAccessible(true);
        TransferManager old = (TransferManager) f.get(null);
        if (old != null) old.shutdown();
    }

    @After
    public void tearDown() throws Exception {
        resetManager();
        ShadowTransferService.reset();
    }

    private static boolean waitFor(BooleanSupplier cond, long timeoutMs) throws Exception {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            idle();
            if (cond.getAsBoolean()) return true;
            Thread.sleep(30);
        }
        idle();
        return cond.getAsBoolean();
    }

    private static class Peer implements Closeable {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Peer() throws java.io.IOException {
            socket = new Socket("127.0.0.1", Protocol.TCP_PORT);
            socket.setSoTimeout(10000);
            in = new BufferedInputStream(socket.getInputStream());
            out = socket.getOutputStream();
        }

        void send(JSONObject header) throws Exception {
            JSONObject copy = new JSONObject(header.toString());
            copy.put("bytes", 0);
            out.write((copy.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        JSONObject readHeader() throws Exception {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                if (b == '\n') break;
                buf.write(b);
            }
            if (b == -1) return null;
            return new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
        }

        JSONObject readHeaderSkippingPing() throws Exception {
            while (true) {
                JSONObject h = readHeader();
                if (h == null) return null;
                int bytes = h.optInt("bytes", 0);
                byte[] skip = new byte[bytes];
                int off = 0;
                while (off < bytes) {
                    int n = in.read(skip, off, bytes - off);
                    if (n < 0) throw new EOFException();
                    off += n;
                }
                if (!"ping".equals(h.optString("type"))) return h;
            }
        }

        @Override
        public void close() {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    public void service_startsForegroundWithNotification_andStopsCleanly() {
        Intent intent = new Intent(RuntimeEnvironment.getApplication(), TransferService.class)
                .setAction(TransferService.ACTION_START)
                .putExtra(TransferService.EXTRA_TEXT, "已连接「保活测试电脑」，可切换到其他应用或锁屏");
        ServiceController<TransferService> sc = Robolectric.buildService(TransferService.class, intent);
        TransferService svc = sc.create().startCommand(0, 1).get();
        ShadowService shadow = Shadows.shadowOf(svc);

        Notification n = shadow.getLastForegroundNotification();
        assertNotNull("启动后应进入前台并显示常驻通知", n);
        assertEquals(1001, shadow.getLastForegroundNotificationId());
        assertTrue(n.extras.getString(Notification.EXTRA_TITLE).contains("青鸟快传"));
        assertEquals("已连接「保活测试电脑」，可切换到其他应用或锁屏", n.extras.getString(Notification.EXTRA_TEXT));
        assertTrue("通知应为常驻（不可被用户划掉）", (n.flags & Notification.FLAG_ONGOING_EVENT) != 0);
        assertNotNull("点击通知应能回到主界面", n.contentIntent);
        assertFalse(shadow.isForegroundStopped());

        NotificationManager nm = (NotificationManager) svc.getSystemService(Context.NOTIFICATION_SERVICE);
        assertNotNull("应创建保活通知渠道", nm.getNotificationChannel("qingniao_keepalive"));

        sc.destroy();
        assertTrue("销毁服务后应退出前台", shadow.isForegroundStopped());
    }

    @Test
    public void connected_startsKeepAlive_andSurvivesPickerBackground() throws Exception {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        idle();
        AlertDialog first = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(first);
        first.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();
        ShadowTransferService.reset();

        try (Peer peer = new Peer()) {
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("app", Protocol.APP_ID);
            hello.put("v", Protocol.PROTOCOL_VERSION);
            hello.put("deviceId", "keepalive-pc");
            hello.put("name", "保活测试电脑");
            hello.put("platform", "windows");
            hello.put("tcpPort", Protocol.TCP_PORT);
            peer.send(hello);

            // 收到连接请求时拉起保活服务（让用户切走时请求不至于超时）
            boolean dialogShown = waitFor(() -> {
                Dialog d = ShadowDialog.getLatestDialog();
                return d != null && d.isShowing() && d.findViewById(R.id.dlgIncomingName) != null;
            }, 6000);
            assertTrue("应弹出连接请求框", dialogShown);
            assertFalse("收到连接请求时应启动保活服务", ShadowTransferService.started.isEmpty());
            assertTrue(ShadowTransferService.started.get(ShadowTransferService.started.size() - 1).contains("请求连接"));

            ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            JSONObject accept = peer.readHeaderSkippingPing();
            assertNotNull(accept);
            assertEquals("accept", accept.optString("type"));
            assertTrue(waitFor(() -> activity.findViewById(R.id.connectedSection).getVisibility() == View.VISIBLE, 6000));

            String latest = ShadowTransferService.started.get(ShadowTransferService.started.size() - 1);
            assertTrue("连接后保活通知应显示已连接对端：" + latest, latest.contains("已连接「保活测试电脑」"));
            assertEquals("连接期间不应停止保活服务", 0, ShadowTransferService.stops);

            // 模拟点击“选择文件”：系统文件选择器盖住本应用，Activity 进入后台
            controller.pause().stop();
            idle();
            // 后台停留期间电脑端心跳照常，连接必须保持
            for (int i = 0; i < 3; i++) {
                Thread.sleep(600);
                JSONObject ping = new JSONObject();
                ping.put("type", "ping");
                peer.send(ping);
                JSONObject pong = peer.readHeaderSkippingPing();
                assertNotNull("后台期间应继续回应心跳", pong);
                assertEquals("pong", pong.optString("type"));
            }
            assertEquals("后台期间不应停止保活服务", 0, ShadowTransferService.stops);

            // 选完文件回到应用：连接仍在，界面仍是已连接
            controller.restart().start().resume();
            idle();
            assertEquals(View.VISIBLE, activity.findViewById(R.id.connectedSection).getVisibility());
            assertEquals("保活测试电脑", ((TextView) activity.findViewById(R.id.peerName)).getText().toString());

            // 断开连接后停止保活服务
            activity.findViewById(R.id.disconnectBtn).performClick();
            JSONObject bye = peer.readHeaderSkippingPing();
            assertNotNull(bye);
            assertEquals("bye", bye.optString("type"));
            assertTrue(waitFor(() -> activity.findViewById(R.id.disconnectedSection).getVisibility() == View.VISIBLE, 6000));
            assertEquals("断开后应停止保活服务", 1, ShadowTransferService.stops);
        }
        controller.pause().stop().destroy();
    }
}
