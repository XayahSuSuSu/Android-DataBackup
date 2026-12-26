package com.xayah.core.hfx;

import com.xayah.core.hfx.FileBrowserSession.Entry;
import com.xayah.core.hfx.FileBrowserSession.Opened;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** Optional real-peer test. HFX_TEST_EXE points at the Rust test executable. */
public class RustBrowserInteropTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static byte[] payload(int multiplier, int offset) {
        byte[] bytes = new byte[8 * 1024 * 1024 + 123];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) (i * multiplier + offset);
        return bytes;
    }

    @Test(timeout = 90000) public void browseAndTransferInBothDirections() throws Exception {
        String exe = System.getenv("HFX_TEST_EXE");
        assumeTrue("HFX_TEST_EXE is not set", exe != null && !exe.isBlank());
        File root = temp.newFolder("pc");
        File folder = new File(root, "电脑 📁");
        assertTrue(folder.mkdir());
        byte[] pcData = payload(11, 5), phoneData = payload(7, 3);
        Files.write(new File(folder, "文件.bin").toPath(), pcData);
        assertTrue(new File(folder, "空.txt").createNewFile());
        FileBrowserSession.Share tree = new FileBrowserSession.Share() {
            @Override public List<Entry> list(String path) throws IOException {
                if (path.isEmpty()) return List.of(new Entry("手机 📁", true, 0, 1234));
                if (path.equals("手机 📁")) return List.of(
                        new Entry("文件.bin", false, phoneData.length, 1234), new Entry("空.txt", false, 0, 1234));
                throw new FileNotFoundException(path);
            }

            @Override public Opened open(String path) throws IOException {
                byte[] body;
                if (path.equals("手机 📁/文件.bin")) body = phoneData;
                else if (path.equals("手机 📁/空.txt")) body = new byte[0];
                else throw new FileNotFoundException(path);
                return new Opened(new ByteArrayInputStream(body), body.length, 1234);
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CompletableFuture<Integer> port = new CompletableFuture<>();
        CompletableFuture<Void> connected = new CompletableFuture<>();
        try (FileBrowserSession phone = new FileBrowserSession("127.0.0.1", 0, tree)) {
            worker.submit(() -> {
                try {
                    phone.run(new FileBrowserSession.Listener() {
                        @Override public void onReady(int bound) { port.complete(bound); }
                        @Override public void onConnected(String address) { connected.complete(null); }
                    });
                } catch (IOException e) {
                    port.completeExceptionally(e);
                    connected.completeExceptionally(e);
                }
            });
            ProcessBuilder builder = new ProcessBuilder(exe, "--ignored", "--exact", "browser::tests::interop", "--nocapture");
            builder.environment().put("DBF_PORT", port.get(5, TimeUnit.SECONDS).toString());
            builder.environment().put("DBF_ROOT", root.getAbsolutePath());
            Process peer = builder.inheritIO().start();
            try {
                connected.get(15, TimeUnit.SECONDS);
                assertTrue(phone.list("").stream().anyMatch(it -> it.directory && it.name.equals(folder.getName())));
                List<Entry> children = phone.list(folder.getName());
                assertEquals(2, children.size());
                assertTrue(children.stream().anyMatch(it -> it.name.equals("文件.bin") && it.size == pcData.length));
                assertTrue(children.stream().anyMatch(it -> it.name.equals("空.txt") && it.size == 0));
                ByteArrayOutputStream result = new ByteArrayOutputStream(pcData.length);
                assertEquals(0, phone.download("电脑 📁/空.txt", result, null));
                assertEquals(pcData.length, phone.download("电脑 📁/文件.bin", result, null));
                assertArrayEquals(pcData, result.toByteArray());
                File done = new File(root, "pc.done");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                while (peer.isAlive() && !done.isFile() && System.nanoTime() < deadline) Thread.sleep(25);
                assertTrue("Rust peer did not complete file verification", done.isFile());
                phone.close();
                assertTrue("Rust peer did not stop after disconnect", peer.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, peer.exitValue());
            } finally {
                peer.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
