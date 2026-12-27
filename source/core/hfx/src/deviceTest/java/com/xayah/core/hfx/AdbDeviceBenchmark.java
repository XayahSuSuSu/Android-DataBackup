package com.xayah.core.hfx;

import android.os.ParcelFileDescriptor;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import kotlin.Pair;
import kotlin.Unit;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;

/** Opt-in app_process peer for hfx::tests::jvm_peer over adb forward. Reads no user files. */
public final class AdbDeviceBenchmark {
    private static final int MIB = 1024 * 1024;

    private static long send(HFXServerEngine engine, int size, String path, byte[] block) throws Exception {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        Thread writer = new Thread(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                for (int i = 0; i < size; i++) out.write(block);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pipe[0])) {
            writer.start();
            long bytes = engine.streamContinuousFromInputStream(in, path, 0L, true,
                    () -> new Pair<>(true, ""), (total, speed) -> Unit.INSTANCE,
                    line -> { System.out.println(path + " " + line); return Unit.INSTANCE; });
            if (bytes != size * (long) MIB) throw new AssertionError("short stream");
            return bytes;
        } finally {
            writer.join(3000);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5) throw new IllegalArgumentException("port MiB lanes archives auto");
        int port = Integer.parseInt(args[0]), size = Integer.parseInt(args[1]);
        int lanes = Integer.parseInt(args[2]), archives = Integer.parseInt(args[3]);
        boolean auto = Boolean.parseBoolean(args[4]);
        if (lanes < 1 || lanes > 24 || archives < 1 || archives > 2 || archives > lanes ||
                size < 1 || size > 32768 || size % archives != 0) throw new IllegalArgumentException();
        List<ServerNetInterface> links = new ArrayList<>();
        for (int i = 1; i <= lanes; i++) {
            links.add(new ServerNetInterface("USB_ADB_" + i, InetAddress.getByName("127.0.0.1"), null));
        }
        byte[] block = new byte[MIB];
        new Random(5331).nextBytes(block);
        HFXServerEngine main = new HFXServerEngine(JvmDirectBufferAllocator.INSTANCE, HfxLinkProfile.CLASSIC_ADB, auto);
        ExecutorService pool = Executors.newFixedThreadPool(archives);
        List<HFXServerEngine> workers = new ArrayList<>();
        try {
            System.out.println("READY");
            main.startAndWaitClient(port, links, 64, 128, 15000L, 4);
            if (main.negotiatedChannels().size() != lanes) throw new AssertionError("missing ADB lane");
            boolean repair = main.canRepairUsbWorker();
            if (main.prepareArchiveWorkers(archives, repair) != archives) throw new AssertionError("wrong worker count");
            for (int i = 0; i < archives; i++) {
                workers.add(repair || archives > 1
                        ? main.openArchiveWorker(i, archives, (64 - HFXServerEngine.METADATA_BLOCKS) / archives, () -> Unit.INSTANCE)
                        : main);
            }
            System.out.println("hfx3=" + main.usesConfirmedAdb() + " repair=" + repair + " lanes=" + lanes);
            long start = System.nanoTime();
            List<Future<Long>> results = new ArrayList<>();
            for (int i = 0; i < archives; i++) {
                HFXServerEngine worker = workers.get(i);
                String name = archives == 1 ? "/payload.bin" : "/payload" + i + ".bin";
                results.add(pool.submit(() -> send(worker, size / archives, name, block)));
            }
            long total = 0;
            for (Future<Long> result : results) total += result.get();
            double seconds = (System.nanoTime() - start) / 1e9;
            System.out.printf(Locale.ROOT, "bytes=%d seconds=%.3f MiB/s=%.2f%n", total, seconds, size / seconds);
        } finally {
            pool.shutdownNow();
            for (HFXServerEngine worker : workers) if (worker != main) worker.detach();
            main.detach();
        }
    }
}
