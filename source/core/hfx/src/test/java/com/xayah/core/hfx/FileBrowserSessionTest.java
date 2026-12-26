package com.xayah.core.hfx;

import com.xayah.core.hfx.FileBrowserSession.Entry;
import com.xayah.core.hfx.FileBrowserSession.Opened;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class FileBrowserSessionTest {
    private static final String NAME = "相册 🐾.jpg";
    private final byte[] data = new byte[512 * 1024 + 9];
    private final AtomicInteger calls = new AtomicInteger();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final CompletableFuture<Integer> port = new CompletableFuture<>();
    private final CompletableFuture<String> ready = new CompletableFuture<>();
    private Future<?> server;
    private final FileBrowserSession phone = new FileBrowserSession("127.0.0.1", 0, new FileBrowserSession.Share() {
        @Override public List<Entry> list(String path) {
            calls.incrementAndGet();
            return Collections.singletonList(new Entry(NAME, false, data.length, 42));
        }

        @Override public Opened open(String path) throws IOException {
            calls.incrementAndGet();
            if (!path.equals(NAME)) throw new IOException("Missing");
            return new Opened(new ByteArrayInputStream(data), data.length, 42);
        }
    });

    @Before public void start() {
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 7);
        server = workers.submit(() -> {
            phone.run(new FileBrowserSession.Listener() {
                @Override public void onReady(int value) { port.complete(value); }
                @Override public void onConnected(String address) { ready.complete(address); }
            });
            return null;
        });
    }

    @After public void stop() throws InterruptedException {
        phone.close();
        workers.shutdownNow();
        assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS));
    }

    private final class Peer implements Closeable {
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;

        Peer(int role, boolean accepted) throws Exception {
            socket = new Socket("127.0.0.1", port.get(5, TimeUnit.SECONDS));
            socket.setSoTimeout(5000);
            in = new DataInputStream(socket.getInputStream());
            out = new DataOutputStream(socket.getOutputStream());
            assertEquals(0x44424632, in.readInt());
            out.writeByte(role);
            assertEquals(accepted ? 0 : 1, in.readUnsignedByte());
        }

        void string(String path) throws IOException {
            byte[] encoded = path.getBytes(StandardCharsets.UTF_8);
            out.writeInt(encoded.length);
            out.write(encoded);
        }

        String string() throws IOException {
            byte[] encoded = new byte[in.readInt()];
            in.readFully(encoded);
            return new String(encoded, StandardCharsets.UTF_8);
        }

        @Override public void close() throws IOException { socket.close(); }
    }

    @Test public void rejectsWrongRoleAndPathsBeforeAccessingShare() throws Exception {
        try (Peer wrong = new Peer(2, false)) { assertEquals(-1, wrong.in.read()); }
        try (Peer pc = new Peer(1, true); Peer reverse = new Peer(2, true)) {
            ready.get(5, TimeUnit.SECONDS);
            for (String path : new String[]{"../secret", "/root", "folder//file", "folder\\file", ".", ""}) {
                pc.out.writeByte(2);
                pc.string(path);
                assertEquals(1, pc.in.readUnsignedByte());
                assertFalse(pc.string().isEmpty());
            }
            assertEquals(0, calls.get());
            pc.out.writeByte(1);
            pc.string("");
            assertEquals(0, pc.in.readUnsignedByte());
            assertEquals(1, pc.in.readInt());
            assertEquals(NAME, pc.string());
            assertEquals(0, pc.in.readUnsignedByte());
            assertEquals(data.length, pc.in.readLong());
            assertEquals(42, pc.in.readLong());
        }
        server.get(5, TimeUnit.SECONDS);
    }

    @Test public void oldClientCannotDowngradeOrReadFiles() throws Exception {
        int bound = port.get(5, TimeUnit.SECONDS);
        // A DBF1 client checks the server banner and disconnects on a mismatch.
        try (Socket old = new Socket("127.0.0.1", bound)) {
            old.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(old.getInputStream());
            int banner = input.readInt();
            assertNotEquals(0x44424631, banner);
            assertEquals(0x44424632, banner);
        }
        try (Peer wrong = new Peer('D', false)) { assertEquals(-1, wrong.in.read()); }
        assertFalse(ready.isDone());
        assertEquals(0, calls.get());
        try (Peer pc = new Peer(1, true)) {
            try (Peer duplicate = new Peer(1, false)) { assertEquals(-1, duplicate.in.read()); }
            assertFalse(ready.isDone());
            try (Peer reverse = new Peer(2, true)) {
                assertEquals("127.0.0.1", ready.get(5, TimeUnit.SECONDS));
                try (Socket extra = new Socket()) {
                    assertThrows(IOException.class, () ->
                            extra.connect(new InetSocketAddress("127.0.0.1", bound), 1500));
                }
            }
        }
        server.get(5, TimeUnit.SECONDS);
    }

    @Test public void independentDirectionsAndExactFileLengths() throws Exception {
        try (Peer pc = new Peer(1, true); Peer reverse = new Peer(2, true)) {
            ready.get(5, TimeUnit.SECONDS);
            Future<List<Entry>> listing = workers.submit(() -> phone.list("目录"));
            assertEquals(1, reverse.in.readUnsignedByte());
            assertEquals("目录", reverse.string());
            // The unanswered LIST must not block a simultaneous request from the PC.
            pc.out.writeByte(2);
            pc.string(NAME);
            assertEquals(0, pc.in.readUnsignedByte());
            assertEquals(data.length, pc.in.readLong());
            assertEquals(42, pc.in.readLong());
            byte[] copy = new byte[data.length];
            pc.in.readFully(copy);
            assertArrayEquals(data, copy);
            reverse.out.writeByte(0);
            reverse.out.writeInt(1);
            reverse.string(NAME);
            reverse.out.writeByte(0);
            reverse.out.writeLong(data.length);
            reverse.out.writeLong(333);
            assertEquals(NAME, listing.get(5, TimeUnit.SECONDS).get(0).name);
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            Future<Long> transfer = workers.submit(() -> phone.download(NAME, sink, null));
            assertEquals(2, reverse.in.readUnsignedByte());
            assertEquals(NAME, reverse.string());
            reverse.out.writeByte(0);
            reverse.out.writeLong(data.length);
            reverse.out.writeLong(333);
            reverse.out.write(data);
            assertEquals(data.length, transfer.get(5, TimeUnit.SECONDS).longValue());
            assertArrayEquals(data, sink.toByteArray());
        }
    }

    @Test public void truncatedBodyClosesSession() throws Exception {
        try (Peer pc = new Peer(1, true); Peer reverse = new Peer(2, true)) {
            ready.get(5, TimeUnit.SECONDS);
            Future<?> get = workers.submit(() ->
                    assertThrows(IOException.class, () -> phone.download(NAME, new ByteArrayOutputStream(), null)));
            assertEquals(2, reverse.in.readUnsignedByte());
            assertEquals(NAME, reverse.string());
            reverse.out.writeByte(0);
            reverse.out.writeLong(400);
            reverse.out.writeLong(0);
            reverse.out.write(new byte[30]);
            reverse.socket.shutdownOutput();
            get.get(5, TimeUnit.SECONDS);
            assertEquals(-1, pc.in.read());
        }
    }

    @Test public void remoteErrorIsRecoverableButOversizedListingIsNot() throws Exception {
        try (Peer pc = new Peer(1, true); Peer reverse = new Peer(2, true)) {
            ready.get(5, TimeUnit.SECONDS);
            Future<IOException> missing = workers.submit(() -> assertThrows(IOException.class, () -> phone.list("gone")));
            assertEquals(1, reverse.in.readUnsignedByte());
            assertEquals("gone", reverse.string());
            reverse.out.writeByte(1);
            reverse.string("Folder removed");
            assertEquals("Folder removed", missing.get(5, TimeUnit.SECONDS).getMessage());

            Future<List<Entry>> empty = workers.submit(() -> phone.list(""));
            assertEquals(1, reverse.in.readUnsignedByte());
            assertEquals("", reverse.string());
            reverse.out.writeByte(0);
            reverse.out.writeInt(0);
            assertTrue(empty.get(5, TimeUnit.SECONDS).isEmpty());

            Future<?> bad = workers.submit(() -> assertThrows(IOException.class, () -> phone.list("")));
            assertEquals(1, reverse.in.readUnsignedByte());
            assertEquals("", reverse.string());
            reverse.out.writeByte(0);
            reverse.out.writeInt(Integer.MAX_VALUE);
            bad.get(5, TimeUnit.SECONDS);
            assertEquals(-1, pc.in.read());
        }
    }

    @Test public void closingDuringHandshakeReleasesSocket() throws Exception {
        try (Socket pending = new Socket("127.0.0.1", port.get(5, TimeUnit.SECONDS))) {
            pending.setSoTimeout(5000);
            DataInputStream input = new DataInputStream(pending.getInputStream());
            assertEquals(0x44424632, input.readInt());
            phone.close();
            assertEquals(-1, input.read());
        }
    }
}
