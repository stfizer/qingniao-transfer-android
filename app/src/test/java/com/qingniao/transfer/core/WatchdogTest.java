package com.qingniao.transfer.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

/** 看门狗宽限期：进程短暂挂起后恢复时，不因积压的心跳帧还没被读到而误判断线。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class WatchdogTest {

    private static class NoopListener implements TransferListener {
        @Override
        public void onSendStart(StartInfo info) {
        }

        @Override
        public void onSendProgress(ProgressInfo info) {
        }

        @Override
        public void onSendComplete(CompleteInfo info) {
        }

        @Override
        public void onReceiveStart(StartInfo info) {
        }

        @Override
        public void onReceiveProgress(ProgressInfo info) {
        }

        @Override
        public void onReceiveComplete(CompleteInfo info) {
        }

        @Override
        public void onClosed(String reason) {
        }
    }

    @Test
    public void watchdog_keepsSession_whenHeartbeatArrivesInGraceWindow_thenClosesWhenSilent() throws Exception {
        ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        Socket client = new Socket("127.0.0.1", server.getLocalPort());
        Socket accepted = server.accept();
        client.setTcpNoDelay(true);
        accepted.setTcpNoDelay(true);
        FrameSocket fsA = new FrameSocket(client);
        FrameSocket fsB = new FrameSocket(accepted);
        // 心跳间隔设得很大，模拟“进程被挂起、心跳暂停”；deadTimeout 设小以加快测试
        TransferSession session = new TransferSession(fsA, null, new NoopListener(), 4096, 2000, 60000, 1000);
        session.start();
        try {
            // 看门狗每 3s 检查一次；此刻已超过 deadTimeout，会进入 600ms 宽限期
            Thread.sleep(3100);
            JSONObject ping = new JSONObject();
            ping.put("type", "ping");
            fsB.send(ping);
            Thread.sleep(900);
            assertFalse("宽限期内收到对端心跳不应误判断线", session.isClosed());

            // 之后对端不再发任何数据：下一次看门狗检查应正常判定超时
            long end = System.currentTimeMillis() + 6000;
            while (!session.isClosed() && System.currentTimeMillis() < end) {
                Thread.sleep(100);
            }
            assertTrue("持续无心跳应判定连接超时", session.isClosed());
            String reason = session.getCloseReason();
            assertTrue("关闭原因应为连接超时：" + reason, reason != null && reason.contains("连接超时"));
        } finally {
            session.close("test", false);
            fsB.close();
            server.close();
        }
    }
}
