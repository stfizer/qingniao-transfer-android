package com.qingniao.transfer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.DialogInterface;
import android.net.Uri;
import android.view.View;
import android.widget.CheckBox;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;

import com.qingniao.transfer.core.Protocol;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;

/** 在 JVM 上运行真实 Activity 与真实 TCP 握手/传输，验证界面、弹窗与连接流程。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AppFlowTest {

    private static void idle() {
        ShadowLooper.idleMainLooper();
        ShadowLooper.shadowMainLooper().idle();
    }

    /** 每个测试前释放上一个测试遗留的全局管理器（端口、发现服务）。 */
    private static void resetManager() throws Exception {
        Field f = TransferManager.class.getDeclaredField("instance");
        f.setAccessible(true);
        TransferManager old = (TransferManager) f.get(null);
        if (old != null) old.shutdown();
    }

    @After
    public void tearDown() throws Exception {
        resetManager();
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

    /** 模拟电脑端：真实的 TCP 帧读写。 */
    private static class Peer implements Closeable {
        final Socket socket;
        final InputStream in;
        final OutputStream out;

        Peer() throws IOException {
            socket = new Socket("127.0.0.1", Protocol.TCP_PORT);
            socket.setSoTimeout(10000);
            in = new BufferedInputStream(socket.getInputStream());
            out = socket.getOutputStream();
        }

        void send(JSONObject header) throws Exception {
            send(header, null, 0);
        }

        void send(JSONObject header, byte[] payload, int len) throws Exception {
            JSONObject copy = new JSONObject(header.toString());
            copy.put("bytes", len);
            out.write((copy.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            if (payload != null && len > 0) out.write(payload, 0, len);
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

        byte[] readPayload(int len) throws Exception {
            byte[] data = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(data, off, len - off);
                if (n < 0) throw new EOFException();
                off += n;
            }
            return data;
        }

        JSONObject readHeaderSkippingPing() throws Exception {
            while (true) {
                JSONObject h = readHeader();
                if (h == null) return null;
                int bytes = h.optInt("bytes", 0);
                if (bytes > 0) readPayload(bytes);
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

    @SuppressWarnings("unchecked")
    private static List<PendingFile> pendingOf(MainActivity a) throws Exception {
        Field f = MainActivity.class.getDeclaredField("pending");
        f.setAccessible(true);
        return (List<PendingFile>) f.get(a);
    }

    private static void renderPendingOf(MainActivity a) throws Exception {
        Method m = MainActivity.class.getDeclaredMethod("renderPending");
        m.setAccessible(true);
        m.invoke(a);
    }

    /** 启动 Activity、处理首次运行保存位置弹窗。 */
    private static MainActivity launchAndConfirmDefault() {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        idle();
        Dialog first = ShadowDialog.getLatestDialog();
        assertNotNull("首次运行应弹出保存位置选择框", first);
        assertTrue(first.isShowing());
        assertFalse(Shadows.shadowOf(first).isCancelable());
        ((AlertDialog) first).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();
        assertFalse("选择默认位置后弹窗应关闭", first.isShowing());
        return activity;
    }

    @Test
    public void firstRun_storageDialog_incomingHandshake_connected_disconnect() throws Exception {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity activity = controller.get();
        idle();

        // 1. 首次运行弹出保存位置选择框，且不可取消
        Dialog first = ShadowDialog.getLatestDialog();
        assertNotNull("首次运行应弹出保存位置选择框", first);
        assertTrue(first.isShowing());
        assertFalse(Shadows.shadowOf(first).isCancelable());
        AlertDialog storageDlg = (AlertDialog) first;
        storageDlg.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();
        assertFalse("选择默认位置后弹窗应关闭", first.isShowing());
        TextView saveDir = activity.findViewById(R.id.saveDirText);
        assertEquals("Download/青鸟快传", saveDir.getText().toString());

        // 2. 模拟电脑端发起连接请求
        Peer peer = new Peer();
        JSONObject hello = new JSONObject();
        hello.put("type", "hello");
        hello.put("app", Protocol.APP_ID);
        hello.put("v", Protocol.PROTOCOL_VERSION);
        hello.put("deviceId", "pc-test-device");
        hello.put("name", "测试电脑");
        hello.put("platform", "windows");
        hello.put("tcpPort", Protocol.TCP_PORT);
        peer.send(hello);

        // 3. 手机端弹出连接请求框
        boolean dialogShown = waitFor(() -> {
            Dialog d = ShadowDialog.getLatestDialog();
            return d != null && d != first && d.isShowing();
        }, 6000);
        assertTrue("收到连接请求后应弹出接受/拒绝对话框", dialogShown);
        AlertDialog incomingDlg = (AlertDialog) ShadowDialog.getLatestDialog();
        TextView incomingName = incomingDlg.findViewById(R.id.dlgIncomingName);
        assertEquals("「测试电脑」", incomingName.getText().toString());
        incomingDlg.getButton(DialogInterface.BUTTON_POSITIVE).performClick();

        // 4. 电脑端收到 accept
        JSONObject resp = peer.readHeaderSkippingPing();
        assertNotNull("应收到握手响应", resp);
        assertEquals("accept", resp.getString("type"));
        assertEquals("android", resp.getJSONObject("device").getString("platform"));
        assertFalse(resp.getJSONObject("device").getString("deviceId").isEmpty());

        // 5. 手机端进入已连接界面
        boolean connectedUi = waitFor(() -> activity.findViewById(R.id.connectedSection).getVisibility() == View.VISIBLE, 6000);
        assertTrue("接受后应显示已连接界面", connectedUi);
        assertEquals(View.GONE, activity.findViewById(R.id.disconnectedSection).getVisibility());
        assertEquals("测试电脑", ((TextView) activity.findViewById(R.id.peerName)).getText().toString());
        assertEquals("Windows 电脑 · 127.0.0.1", ((TextView) activity.findViewById(R.id.peerMeta)).getText().toString());
        assertEquals(View.VISIBLE, activity.findViewById(R.id.pendingEmpty).getVisibility());
        assertEquals("0", ((TextView) activity.findViewById(R.id.pendingCount)).getText().toString());

        // 6. 手机端主动断开，电脑端收到 bye，界面回到未连接
        activity.findViewById(R.id.disconnectBtn).performClick();
        JSONObject bye = peer.readHeaderSkippingPing();
        assertNotNull(bye);
        assertEquals("bye", bye.optString("type"));
        boolean back = waitFor(() -> activity.findViewById(R.id.disconnectedSection).getVisibility() == View.VISIBLE, 6000);
        assertTrue("断开后应回到未连接界面", back);
        assertEquals(View.GONE, activity.findViewById(R.id.connectedSection).getVisibility());
        peer.close();

        controller.pause().stop().destroy();
    }

    @Test
    public void rejectIncoming_showsRejectFrame_andStaysDisconnected() throws Exception {
        MainActivity activity = launchAndConfirmDefault();
        try (Peer peer = new Peer()) {
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("app", Protocol.APP_ID);
            hello.put("v", Protocol.PROTOCOL_VERSION);
            hello.put("deviceId", "pc-reject-test");
            hello.put("name", "拒绝测试电脑");
            hello.put("platform", "windows");
            hello.put("tcpPort", Protocol.TCP_PORT);
            peer.send(hello);

            boolean dialogShown = waitFor(() -> {
                Dialog d = ShadowDialog.getLatestDialog();
                return d != null && d.isShowing() && d.findViewById(R.id.dlgIncomingName) != null;
            }, 6000);
            assertTrue("应弹出连接请求框", dialogShown);
            AlertDialog incomingDlg = (AlertDialog) ShadowDialog.getLatestDialog();
            incomingDlg.getButton(DialogInterface.BUTTON_NEGATIVE).performClick();

            JSONObject reject = peer.readHeaderSkippingPing();
            assertNotNull(reject);
            assertEquals("reject", reject.optString("type"));
            idle();
            assertEquals(View.VISIBLE, activity.findViewById(R.id.disconnectedSection).getVisibility());
            assertEquals(View.GONE, activity.findViewById(R.id.connectedSection).getVisibility());
        }
    }

    @Test
    public void pendingList_editAndSendFile_withConfirmDialog_andProgressPanel() throws Exception {
        MainActivity activity = launchAndConfirmDefault();
        Peer peer = new Peer();
        try {
            // 建立连接
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("app", Protocol.APP_ID);
            hello.put("v", Protocol.PROTOCOL_VERSION);
            hello.put("deviceId", "pc-send-test");
            hello.put("name", "接收电脑");
            hello.put("platform", "windows");
            hello.put("tcpPort", Protocol.TCP_PORT);
            peer.send(hello);

            boolean dialogShown = waitFor(() -> {
                Dialog d = ShadowDialog.getLatestDialog();
                return d != null && d.isShowing() && d.findViewById(R.id.dlgIncomingName) != null;
            }, 6000);
            assertTrue(dialogShown);
            ((AlertDialog) ShadowDialog.getLatestDialog()).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            JSONObject accept = peer.readHeaderSkippingPing();
            assertNotNull(accept);
            assertEquals("accept", accept.optString("type"));
            assertTrue(waitFor(() -> activity.findViewById(R.id.connectedSection).getVisibility() == View.VISIBLE, 6000));

            // 准备两个待发送文件（用 Robolectric 注册输入流模拟 content Uri）
            byte[] dataA = new byte[600 * 1024 + 123];
            new Random(42).nextBytes(dataA);
            byte[] dataB = new byte[1024];
            Arrays.fill(dataB, (byte) 7);
            Uri uriA = Uri.parse("content://com.qingniao.test/file/a.bin");
            Uri uriB = Uri.parse("content://com.qingniao.test/file/b.txt");
            Shadows.shadowOf(activity.getContentResolver()).registerInputStream(uriA, new ByteArrayInputStream(dataA));
            Shadows.shadowOf(activity.getContentResolver()).registerInputStream(uriB, new ByteArrayInputStream(dataB));

            List<PendingFile> pending = pendingOf(activity);
            pending.add(new PendingFile("fa", uriA.toString(), "报告 2026.pdf", dataA.length));
            pending.add(new PendingFile("fb", uriB.toString(), "说明.txt", dataB.length));
            renderPendingOf(activity);
            idle();

            // 待传输列表：显示 2 项，可单独删除
            assertEquals("2", ((TextView) activity.findViewById(R.id.pendingCount)).getText().toString());
            assertEquals(View.VISIBLE, activity.findViewById(R.id.pendingList).getVisibility());
            assertEquals(View.GONE, activity.findViewById(R.id.pendingEmpty).getVisibility());
            android.widget.LinearLayout list = activity.findViewById(R.id.pendingList);
            assertEquals(2, list.getChildCount());
            assertEquals("报告 2026.pdf", ((TextView) list.getChildAt(0).findViewById(R.id.pendingName)).getText().toString());
            assertEquals("PDF", ((TextView) list.getChildAt(0).findViewById(R.id.pendingBadge)).getText().toString());
            assertTrue(activity.findViewById(R.id.sendBtn).isEnabled());

            // 单独删除第二项
            list.getChildAt(1).findViewById(R.id.pendingDelete).performClick();
            idle();
            assertEquals(1, pendingOf(activity).size());
            assertEquals("1", ((TextView) activity.findViewById(R.id.pendingCount)).getText().toString());
            assertEquals(1, list.getChildCount());

            // 全选后删除选中
            CheckBox selectAll = activity.findViewById(R.id.selectAll);
            selectAll.performClick();
            idle();
            assertTrue(pendingOf(activity).get(0).selected);
            assertTrue(activity.findViewById(R.id.deleteSelectedBtn).isEnabled());
            activity.findViewById(R.id.deleteSelectedBtn).performClick();
            idle();
            assertEquals(0, pendingOf(activity).size());
            assertEquals(View.VISIBLE, activity.findViewById(R.id.pendingEmpty).getVisibility());
            assertFalse(activity.findViewById(R.id.sendBtn).isEnabled());

            // 重新加入一个文件并开始发送：必须弹出确认框
            Uri uriC = Uri.parse("content://com.qingniao.test/file/c.pdf");
            Shadows.shadowOf(activity.getContentResolver()).registerInputStream(uriC, new ByteArrayInputStream(dataA));
            pendingOf(activity).add(new PendingFile("fc", uriC.toString(), "报告 2026.pdf", dataA.length));
            renderPendingOf(activity);
            idle();
            activity.findViewById(R.id.sendBtn).performClick();
            idle();
            Dialog confirm = ShadowDialog.getLatestDialog();
            assertNotNull("点击开始传输应弹出确认框", confirm);
            assertTrue(confirm.isShowing());
            TextView desc = confirm.findViewById(R.id.dlgConfirmDesc);
            assertNotNull(desc);
            assertTrue(desc.getText().toString().contains("「接收电脑」"));
            assertTrue(desc.getText().toString().contains("1 个文件"));
            assertEquals("报告 2026.pdf", ((TextView) confirm.findViewById(R.id.confirmName)).getText().toString());
            ((AlertDialog) confirm).getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            idle();

            // 模拟电脑端接收：batch_start -> file_start -> chunks -> file_end -> file_ack -> batch_end
            JSONObject batchStart = peer.readHeaderSkippingPing();
            assertNotNull(batchStart);
            assertEquals("batch_start", batchStart.optString("type"));
            assertEquals(1, batchStart.optInt("count"));
            assertEquals((long) dataA.length, batchStart.optLong("totalBytes"));

            JSONObject fileStart = peer.readHeaderSkippingPing();
            assertNotNull(fileStart);
            assertEquals("file_start", fileStart.optString("type"));
            assertEquals("报告 2026.pdf", fileStart.optString("name"));
            assertEquals((long) dataA.length, fileStart.optLong("size"));
            String batchId = fileStart.optString("batchId");
            String fileId = fileStart.optString("fileId");

            ByteArrayOutputStream received = new ByteArrayOutputStream();
            JSONObject fileEnd = null;
            while (true) {
                JSONObject h = peer.readHeader();
                assertNotNull(h);
                String type = h.optString("type");
                int bytes = h.optInt("bytes", 0);
                byte[] payload = bytes > 0 ? peer.readPayload(bytes) : new byte[0];
                if ("ping".equals(type)) continue;
                if ("file_chunk".equals(type)) {
                    received.write(payload);
                } else if ("file_end".equals(type)) {
                    fileEnd = h;
                    break;
                } else {
                    throw new AssertionError("意外的帧：" + type);
                }
            }
            assertNotNull(fileEnd);
            assertEquals("file_end", fileEnd.optString("type"));
            assertTrue(Arrays.equals(dataA, received.toByteArray()));

            JSONObject ack = new JSONObject();
            ack.put("type", "file_ack");
            ack.put("batchId", batchId);
            ack.put("fileId", fileId);
            ack.put("status", "ok");
            ack.put("savedName", "报告 2026.pdf");
            ack.put("error", "");
            peer.send(ack);

            JSONObject batchEnd = peer.readHeaderSkippingPing();
            assertNotNull(batchEnd);
            assertEquals("batch_end", batchEnd.optString("type"));

            // 界面：进度面板显示发送完成，列表清空成功文件
            boolean done = waitFor(() -> {
                TextView t = activity.findViewById(R.id.tpTitle);
                return t != null && "发送完成".equals(t.getText().toString());
            }, 8000);
            assertTrue("传输完成后应显示“发送完成”面板", done);
            assertEquals("100%", ((TextView) activity.findViewById(R.id.tpPercent)).getText().toString());
            assertTrue(((TextView) activity.findViewById(R.id.tpFile)).getText().toString().contains("成功 1 个"));
            assertEquals("0", ((TextView) activity.findViewById(R.id.pendingCount)).getText().toString());
            assertEquals(0, pendingOf(activity).size());
            assertEquals(View.VISIBLE, activity.findViewById(R.id.pendingEmpty).getVisibility());
            assertEquals(View.VISIBLE, activity.findViewById(R.id.tpClose).getVisibility());

            // 关闭面板
            activity.findViewById(R.id.tpClose).performClick();
            idle();
            assertEquals(View.GONE, activity.findViewById(R.id.transferPanels).getVisibility());

            // 断开
            activity.findViewById(R.id.disconnectBtn).performClick();
            JSONObject bye = peer.readHeaderSkippingPing();
            assertNotNull(bye);
            assertEquals("bye", bye.optString("type"));
            assertTrue(waitFor(() -> activity.findViewById(R.id.disconnectedSection).getVisibility() == View.VISIBLE, 6000));
        } finally {
            peer.close();
        }
    }
}
