package com.xayah.core.hfx;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * One explicitly started, read-only DBF1 browsing session. Blocking operations belong
 * on worker threads. The two directions have independent streams and can run together.
 * Authentication does not encrypt contents. Only use USB or a trusted network.
 */
public final class FileBrowserSession implements Closeable {
    private static final int LIST = 1, GET = 2;
    private static final int MAX_STRING = 65536;
    private static final int MAX_NAME_BYTES = 32 * 1024 * 1024;
    public static final int MAX_ENTRIES = 100000;
    private static final int IO_TIMEOUT = 60000;
    private static final SecureRandom RANDOM = new SecureRandom();

    public interface Share {
        List<Entry> list(String path) throws IOException;
        Opened open(String path) throws IOException;
    }

    public interface Listener {
        void onReady(int port);
        void onPaired();
    }

    public interface Progress {
        void update(long copied, long size);
    }

    public static final class Entry {
        public final String name;
        public final boolean directory;
        public final long size, modified;

        public Entry(String name, boolean directory, long size, long modified) {
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
        }
    }

    public static final class Opened implements Closeable {
        private final InputStream input;
        private final long size, modified;

        public Opened(InputStream input, long size, long modified) {
            this.input = input;
            this.size = size;
            this.modified = modified;
        }

        @Override public void close() throws IOException { input.close(); }
    }

    private final String address;
    private final int port;
    private final byte[] key;
    private final Share share;
    private final Object rpcLock = new Object();
    private boolean closed;
    private ServerSocket server;
    private Socket pending, incoming;
    private volatile Channel outgoing;

    public FileBrowserSession(String bindAddress, int port, String code, Share share) {
        if (!code.matches("[0-9]{8}")) throw new IllegalArgumentException("Invalid code");
        this.address = bindAddress;
        this.port = port;
        this.key = code.getBytes(StandardCharsets.US_ASCII);
        this.share = share;
    }

    public static String newCode() {
        return String.format(Locale.ROOT, "%08d", RANDOM.nextInt(100000000));
    }

    public void run(Listener listener) throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            synchronized (this) {
                if (closed || server != null) throw new IOException("Session closed");
                server = socket;
            }
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(address, port), 2);
            listener.onReady(socket.getLocalPort());
            Channel first = accept(socket, 1);
            socket.setSoTimeout(15000);
            accept(socket, 2);
            socket.close(); // No new peers or reconnections with this code.
            listener.onPaired();
            serve(first);
        } finally {
            close();
        }
    }

    private Channel accept(ServerSocket socket, int role) throws IOException {
        for (int attempt = 0; attempt < 5; attempt++) {
            Socket peer = socket.accept();
            boolean accepted = false;
            try {
                synchronized (this) {
                    if (closed) throw new IOException("Session closed");
                    pending = peer;
                }
                if (role == 2 && !incoming.getInetAddress().equals(peer.getInetAddress())) continue;
                peer.setTcpNoDelay(true);
                peer.setSoTimeout(5000);
                Channel channel = new Channel(peer);
                if (!authenticate(channel, role)) continue;
                peer.setSoTimeout(IO_TIMEOUT);
                synchronized (this) {
                    if (closed) throw new IOException("Session closed");
                    if (role == 1) incoming = peer;
                    else outgoing = channel;
                    pending = null;
                }
                accepted = true;
                return channel;
            } catch (IOException e) {
                if (socket.isClosed()) throw e;
            } finally {
                if (!accepted) closeQuietly(peer);
            }
        }
        throw new IOException("Too many failed pairing attempts");
    }

    private boolean authenticate(Channel channel, int expectedRole) throws IOException {
        byte[] nonce = new byte[32], clientNonce = new byte[32], proof = new byte[32];
        RANDOM.nextBytes(nonce);
        channel.out.writeBytes("DBF1");
        channel.out.write(nonce);
        channel.out.flush();
        int role = channel.in.readUnsignedByte();
        channel.in.readFully(clientNonce);
        channel.in.readFully(proof);
        if (role != expectedRole || !MessageDigest.isEqual(proof, sign("PC", nonce, clientNonce, role))) {
            channel.out.writeByte(1);
            channel.out.flush();
            return false;
        }
        channel.out.writeByte(0);
        channel.out.write(sign("PHONE", nonce, clientNonce, role));
        channel.out.flush();
        return true;
    }

    private byte[] sign(String label, byte[] nonce, byte[] clientNonce, int role) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(label.getBytes(StandardCharsets.US_ASCII));
            mac.update(nonce);
            mac.update(clientNonce);
            mac.update((byte) role);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    private static final class Channel {
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;

        Channel(Socket socket) throws IOException {
            this.socket = socket;
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 65536));
            out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 65536));
        }

        void request(int command, String path) throws IOException {
            out.writeByte(command);
            writeString(out, path);
            out.flush();
            int status = in.readUnsignedByte();
            if (status == 1) throw new RemoteError(readString(in));
            if (status != 0) throw new IOException("Invalid response");
        }
    }

    private void serve(Channel channel) throws IOException {
        while (true) {
            channel.socket.setSoTimeout(0); // Idle users don't need a heartbeat.
            int command = channel.in.read();
            if (command == -1) return;
            channel.socket.setSoTimeout(IO_TIMEOUT);
            String path = readString(channel.in);
            List<Entry> entries = null;
            Opened file = null;
            // Only report a recoverable error before writing a success header.
            try {
                validatePath(path, command == LIST);
                if (command == LIST) {
                    entries = share.list(path);
                    checkCount(entries.size());
                    int remaining = MAX_NAME_BYTES;
                    for (Entry entry : entries) {
                        remaining = validateName(entry.name, remaining);
                        if (entry.size < 0) throw new IOException("Invalid file size");
                    }
                } else if (command == GET) {
                    file = share.open(path);
                    if (file.size < 0) throw new IOException("Unknown file size");
                } else {
                    throw new IOException("Unknown command");
                }
            } catch (IOException | RuntimeException error) {
                closeQuietly(file);
                channel.out.writeByte(1);
                String reason = error.getMessage();
                writeString(channel.out, reason == null ? "Read failed" : reason.substring(0, Math.min(reason.length(), 512)));
                channel.out.flush();
                continue;
            }
            if (entries != null) {
                channel.out.writeByte(0);
                channel.out.writeInt(entries.size());
                for (Entry entry : entries) {
                    writeString(channel.out, entry.name);
                    channel.out.writeByte(entry.directory ? 1 : 0);
                    channel.out.writeLong(entry.size);
                    channel.out.writeLong(entry.modified);
                }
            } else {
                try (Opened opened = file) {
                    channel.out.writeByte(0);
                    channel.out.writeLong(opened.size);
                    channel.out.writeLong(opened.modified);
                    copyExact(opened.input, channel.out, opened.size, null);
                }
            }
            channel.out.flush();
        }
    }

    public List<Entry> list(String path) throws IOException {
        validatePath(path, true);
        synchronized (rpcLock) {
            Channel channel = getOutgoing();
            try {
                channel.request(LIST, path);
                int count = channel.in.readInt();
                checkCount(count);
                List<Entry> result = new ArrayList<>(count);
                int remaining = MAX_NAME_BYTES;
                for (int i = 0; i < count; i++) {
                    String name = readString(channel.in);
                    remaining = validateName(name, remaining);
                    int kind = channel.in.readUnsignedByte();
                    long size = channel.in.readLong(), modified = channel.in.readLong();
                    if (kind > 1 || size < 0) throw new IOException("Invalid entry");
                    result.add(new Entry(name, kind == 1, size, modified));
                }
                return result;
            } catch (RemoteError e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                close();
                throw e;
            }
        }
    }

    /** The caller owns the stream and must discard a partial destination on failure. */
    public long download(String path, OutputStream destination, Progress progress) throws IOException {
        validatePath(path, false);
        synchronized (rpcLock) {
            Channel channel = getOutgoing();
            try {
                channel.request(GET, path);
                long size = channel.in.readLong();
                channel.in.readLong(); // mtime (ms), unavailable for SAF writes
                if (size < 0) throw new IOException("Invalid file size");
                copyExact(channel.in, destination, size, progress);
                return size;
            } catch (RemoteError e) {
                throw e;
            } catch (IOException | RuntimeException e) {
                close(); // An unread body would corrupt the next response.
                throw e;
            }
        }
    }

    private static void copyExact(InputStream in, OutputStream out, long size, Progress progress) throws IOException {
        byte[] buffer = new byte[(int) Math.min(256 * 1024, size)];
        long copied = 0, lastUpdate = 0;
        while (copied < size) {
            int n = in.read(buffer, 0, (int) Math.min(buffer.length, size - copied));
            if (n <= 0) throw new EOFException("File transfer interrupted");
            out.write(buffer, 0, n);
            copied += n;
            if (progress != null && (copied == size || System.nanoTime() - lastUpdate >= 150000000L)) {
                progress.update(copied, size);
                lastUpdate = System.nanoTime();
            }
        }
    }

    private static final class RemoteError extends IOException {
        RemoteError(String message) { super(message); }
    }

    private Channel getOutgoing() throws IOException {
        Channel channel = outgoing;
        if (channel == null) throw new IOException("Not connected");
        return channel;
    }

    private static void checkCount(int count) throws IOException {
        if (count < 0 || count > MAX_ENTRIES) throw new IOException("Directory entry limit exceeded");
    }

    private static void validatePath(String path, boolean allowRoot) throws IOException {
        if (allowRoot && path.isEmpty()) return;
        if (path.getBytes(StandardCharsets.UTF_8).length > MAX_STRING) throw new IOException("Path too long");
        for (String name : path.split("/", -1)) validateName(name, MAX_STRING);
    }

    private static int validateName(String name, int remaining) throws IOException {
        int bytes = name.getBytes(StandardCharsets.UTF_8).length;
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0
                || bytes > MAX_STRING || bytes > remaining) {
            throw new IOException("Invalid file name");
        }
        return remaining - bytes;
    }

    private static String readString(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > MAX_STRING) throw new IOException("Invalid string length");
        byte[] bytes = new byte[length];
        in.readFully(bytes);
        String value = new String(bytes, StandardCharsets.UTF_8);
        if (!Arrays.equals(bytes, value.getBytes(StandardCharsets.UTF_8))) throw new IOException("Invalid UTF-8");
        return value;
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_STRING) throw new IOException("String too long");
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static void closeQuietly(Closeable handle) {
        if (handle != null) {
            try { handle.close(); } catch (IOException ignored) { }
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        closeQuietly(server);
        closeQuietly(pending);
        closeQuietly(incoming);
        if (outgoing != null) closeQuietly(outgoing.socket);
    }
}
