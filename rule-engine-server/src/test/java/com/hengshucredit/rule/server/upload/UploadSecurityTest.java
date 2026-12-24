package com.hengshucredit.rule.server.upload;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class UploadSecurityTest {
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private ServerSocket server;
    private UploadSecurity security;
    private Future<UploadSecurity.Result> first;
    private Socket active;

    @Before
    public void holdFirstScanOpen() throws Exception {
        server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        server.setSoTimeout(3000);
        var properties = new UploadScanProperties();
        properties.setAntivirusHost(server.getInetAddress().getHostAddress());
        properties.setAntivirusPort(server.getLocalPort());
        properties.setAntivirusTimeoutMs(5000);
        security = new UploadSecurity(properties);
        first = pool.submit(() -> security.scan(new byte[]{1}));
        active = server.accept();
        verifyRequest(active, 1);
    }

    @After
    public void close() throws IOException {
        pool.shutdownNow();
        if (security != null) security.close();
        if (active != null) active.close();
        if (server != null) server.close();
    }

    private static void verifyRequest(Socket socket, int expected) throws IOException {
        socket.setSoTimeout(2000);
        var input = new DataInputStream(socket.getInputStream());
        assertArrayEquals("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII), input.readNBytes(10));
        assertEquals(1, input.readInt());
        assertEquals(expected, input.readUnsignedByte());
        assertEquals(0, input.readInt());
    }

    @Test
    public void onlyOneSenderAndOneWaiterAndFailureReleasesSlot() throws Exception {
        var started = new CountDownLatch(1);
        var second = pool.submit(() -> {
            started.countDown();
            return security.scan(new byte[]{2});
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        server.setSoTimeout(400);
        assertThrows("首个扫描未结束时不应发送第二份原件",
                SocketTimeoutException.class, () -> server.accept().close());
        assertFalse(second.isDone());
        assertEquals("PENDING", security.scan(new byte[]{3}).status());
        active.getOutputStream().write("stream: Test FOUND\0".getBytes(StandardCharsets.US_ASCII));
        assertEquals("QUARANTINED", first.get(2, TimeUnit.SECONDS).status());
        server.setSoTimeout(3000);
        try (var next = server.accept()) {
            verifyRequest(next, 2);
            next.getOutputStream().write("stream: OK\0".getBytes(StandardCharsets.US_ASCII));
        }
        assertEquals("CLEAN", second.get(2, TimeUnit.SECONDS).status());
    }

    @Test
    public void activeTransactionNeverQueuesBehindAnUpload() throws Exception {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals("PENDING", security.scan(new byte[]{2}).status());
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertFalse(first.isDone());
        active.getOutputStream().write("stream: OK\0".getBytes(StandardCharsets.US_ASCII));
        assertEquals("CLEAN", first.get(2, TimeUnit.SECONDS).status());
    }

    @Test
    public void interruptedWaiterPreservesSignalAndFreesQueueSlot() {
        for (int index = 0; index < 2; index++) {
            Thread.currentThread().interrupt();
            try {
                var cancelled = security.scan(new byte[]{2});
                assertEquals("PENDING", cancelled.status());
                assertTrue(cancelled.message().contains("中断"));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }
}
