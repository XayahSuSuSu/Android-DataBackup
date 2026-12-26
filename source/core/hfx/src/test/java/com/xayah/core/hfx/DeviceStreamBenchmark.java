package com.xayah.core.hfx;

import java.io.InputStream;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import kotlin.Pair;
import kotlin.Unit;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;

/** Opt-in Android app_process peer for the Rust device_peer test. No user files or root access. */
public final class DeviceStreamBenchmark {
    private static final int MIB = 1024 * 1024;

    private static void addLink(List<ServerNetInterface> links, String name, String ip, int count) throws Exception {
        InetAddress addr = InetAddress.getByName(ip);
        if (!addr.isSiteLocalAddress() || count < 1 || count > 16) throw new IllegalArgumentException();
        for (int i = 1; i <= count; i++) {
            links.add(new ServerNetInterface(i == 1 ? name : name + "_" + i, addr, null));
        }
    }

    private static InputStream zeros(long size) {
        return new InputStream() {
            private long left = size;
            @Override public int read() {
                if (left == 0) return -1;
                left--;
                return 0;
            }
            @Override public int read(byte[] b, int off, int len) {
                if (len == 0) return 0;
                if (left == 0) return -1;
                int n = (int) Math.min(left, len);
                Arrays.fill(b, off, off + n, (byte) 0);
                left -= n;
                return n;
            }
        };
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 && args.length != 7) {
            throw new IllegalArgumentException("port MiB rounds ncmIPv4 ncmCount [wifiIPv4 wifiCount]");
        }
        int port = Integer.parseInt(args[0]);
        int mib = Integer.parseInt(args[1]);
        int rounds = Integer.parseInt(args[2]);
        if (mib < 1 || mib > 4096 || rounds < 1 || rounds > 20) throw new IllegalArgumentException();
        List<ServerNetInterface> links = new ArrayList<>();
        addLink(links, "ncm0", args[3], Integer.parseInt(args[4]));
        if (args.length == 7) addLink(links, "wlan0", args[5], Integer.parseInt(args[6]));
        HFXServerEngine engine = new HFXServerEngine(JvmDirectBufferAllocator.INSTANCE, HfxLinkProfile.NEW_LINK_NCM);
        try {
            int bufferMiB = Integer.getInteger("hfx.bench.socketMiB", 4);
            engine.startAndWaitClient(port, links, 128, 256, 12000L, bufferMiB);
            System.out.println("channels=" + engine.negotiatedChannels());
            if (engine.negotiatedChannels().size() != links.size()) throw new AssertionError("Missing link");
            for (int round = 0; round < rounds; round++) {
                long length = (long) mib * MIB;
                long start = System.nanoTime();
                long sent = engine.streamContinuousFromInputStream(
                        zeros(length), "/payload.bin", 0L, true, () -> new Pair<>(true, ""),
                        (done, rate) -> Unit.INSTANCE, msg -> { System.out.println(msg); return Unit.INSTANCE; });
                long elapsed = System.nanoTime() - start;
                if (sent != length) throw new AssertionError("Short stream");
                System.out.printf(Locale.ROOT, "round=%d bytes=%d elapsed_ns=%d MiB/s=%.2f%n",
                        round, sent, elapsed, mib * 1e9 / elapsed);
            }
            engine.detach();
        } finally {
            engine.forceClose();
        }
    }
}
