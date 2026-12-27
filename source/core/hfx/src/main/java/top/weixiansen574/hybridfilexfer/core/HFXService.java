package top.weixiansen574.hybridfilexfer.core;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

import top.weixiansen574.hybridfilexfer.core.bean.Directory;
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile;
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback;
import top.weixiansen574.nio.DataByteChannel;

public abstract class HFXService {
    public static final String CLIENT_HEADER = "HFXC";
    public static final int VERSION_CODE = 401;
    protected final LinkedBlockingDeque<ByteBuffer> buffers = new LinkedBlockingDeque<>();
    protected DataByteChannel ctChannel;
    protected List<TransferConnection> connections;

    protected boolean sendFiles(List<RemoteFile> fileList, Directory localDir, Directory remoteDir, TransferFileCallback callback) throws IOException {
        ReadFileCall readFileCall = createReadFileCall(buffers, fileList, localDir, remoteDir, connections.size());
        return sendWithReadCall(readFileCall, callback);
    }

    protected boolean sendWithReadCall(ReadFileCall readFileCall, TransferFileCallback callback) throws IOException {
        try (TransferWorkers workers = new TransferWorkers(callback)) {
            return send(readFileCall, callback, workers);
        } finally {
            // A reader can enqueue one last block concurrently with shutdown.
            readFileCall.recycleAllBuffer();
        }
    }

    private boolean send(ReadFileCall readFileCall, TransferFileCallback callback, TransferWorkers workers) throws IOException {
        FutureTask<Void> readFileTask = workers.start(readFileCall, "FileRead");
        long startTime = System.currentTimeMillis();
        List<FutureTask<Void>> transferTasks = new ArrayList<>(connections.size());
        for (TransferConnection connection : connections) {
            transferTasks.add(workers.startChannel(new SendFileCall(readFileCall, connection, callback),
                    "UL_" + connection.iName));
        }

        boolean complete;
        try {
            complete = ctChannel.readBoolean();
        } catch (IOException e) {
            callback.onIncomplete();
            return false;
        }

        if (!complete) {
            String errMsg = ctChannel.readUTF();
            readFileCall.shutdownByWriteError();
            boolean drained = workers.drain();
            callback.onWriteFileError(errMsg);
            return drained;
        }

        for (FutureTask<Void> transferTask : transferTasks) {
            try {
                transferTask.get();
            } catch (ExecutionException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                callback.onIncomplete();
                return false;
            }
        }

        long totalUploadTraffic = 0;
        for (TransferConnection connection : connections) {
            totalUploadTraffic += connection.resetTotalTrafficInfo().uploadTraffic;
        }

        try {
            readFileTask.get();
            ctChannel.writeBoolean(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            callback.onIncomplete();
            return false;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String ex = cause != null ? cause.toString() : e.toString();
            ctChannel.writeBoolean(false);
            ctChannel.writeUTF(ex);
            callback.onReadFileError(ex);
            return true;
        }

        callback.onComplete(true, totalUploadTraffic, System.currentTimeMillis() - startTime);
        return true;
    }

    protected boolean receiveFiles(TransferFileCallback callback) throws IOException {
        WriteFileCall writeFileCall = createWriteFileCall(buffers, connections.size());
        return receiveWithWriteCall(writeFileCall, callback, null, null);
    }

    protected boolean receiveWithWriteCall(
            WriteFileCall writeFileCall,
            TransferFileCallback callback,
            ThrowingRunnable onBeforeAckSuccess,
            Runnable onErrorCleanup
    ) throws IOException {
        try (TransferWorkers workers = new TransferWorkers(callback)) {
            return receive(writeFileCall, callback, onBeforeAckSuccess, onErrorCleanup, workers);
        }
    }

    private boolean receive(WriteFileCall writeFileCall, TransferFileCallback callback,
                            ThrowingRunnable onBeforeAckSuccess, Runnable onErrorCleanup,
                            TransferWorkers workers) throws IOException {
        long startTime = System.currentTimeMillis();
        List<FutureTask<Void>> transferTasks = new ArrayList<>(connections.size());
        for (int i = 0; i < connections.size(); i++) {
            TransferConnection connection = connections.get(i);
            transferTasks.add(workers.startChannel(new ReceiveFileCall(i, connection, writeFileCall, callback),
                    "DL_" + connection.iName));
        }
        FutureTask<Void> writeFileTask = workers.start(writeFileCall, "FileWrite");

        try {
            writeFileTask.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writeFileCall.cancel();
            if (onErrorCleanup != null) onErrorCleanup.run();
            callback.onIncomplete();
            return false;
        } catch (ExecutionException e) {
            writeFileCall.cancel();
            if (onErrorCleanup != null) onErrorCleanup.run();
            Throwable cause = e.getCause();
            String ex = cause != null ? cause.toString() : e.toString();
            ctChannel.writeBoolean(false);
            ctChannel.writeUTF(ex);
            boolean drained = workers.drain();
            callback.onWriteFileError(ex);
            return drained;
        }

        for (FutureTask<Void> task : transferTasks) {
            try {
                task.get();
            } catch (InterruptedException | ExecutionException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                writeFileCall.cancel();
                if (onErrorCleanup != null) onErrorCleanup.run();
                callback.onIncomplete();
                return false;
            }
        }

        if (onBeforeAckSuccess != null) {
            try {
                onBeforeAckSuccess.run();
            } catch (Exception e) {
                if (onErrorCleanup != null) onErrorCleanup.run();
                ctChannel.writeBoolean(false);
                ctChannel.writeUTF(e.toString());
                callback.onWriteFileError(e.toString());
                return true;
            }
        }

        ctChannel.writeBoolean(true);
        if (ctChannel.readBoolean()) {
            long totalDownloadTraffic = 0;
            for (TransferConnection connection : connections) {
                totalDownloadTraffic += connection.resetTotalTrafficInfo().downloadTraffic;
            }
            callback.onComplete(false, totalDownloadTraffic, System.currentTimeMillis() - startTime);
        } else {
            if (onErrorCleanup != null) onErrorCleanup.run();
            callback.onReadFileError(ctChannel.readUTF());
        }
        return true;
    }

    // The caller owns a JNI buffer pool. Future.cancel(true) marks a task done
    // before its thread has necessarily stopped touching that pool.
    private final class TransferWorkers implements AutoCloseable {
        private final List<Thread> threads = new ArrayList<>(connections.size() + 1);
        private final List<FutureTask<Void>> tasks = new ArrayList<>(connections.size() + 1);
        private final SpeedMonitorThread monitor;

        TransferWorkers(TransferFileCallback callback) {
            monitor = new SpeedMonitorThread(connections, callback);
            monitor.setName("SpeedMonitor");
            monitor.start();
        }

        FutureTask<Void> start(Callable<Void> call, String name) {
            FutureTask<Void> task = new FutureTask<>(call);
            Thread thread = new Thread(task, name);
            tasks.add(task);
            threads.add(thread);
            thread.start();
            return task;
        }

        FutureTask<Void> startChannel(Callable<Void> call, String name) {
            return start(() -> {
                try {
                    return call.call();
                } catch (Exception | Error failure) {
                    // The controller can be waiting for an ACK that will never arrive.
                    disconnect();
                    throw failure;
                }
            }, name);
        }

        private void disconnect() {
            try { ctChannel.close(); } catch (IOException ignored) {}
            for (TransferConnection connection : connections) {
                try { connection.close(); } catch (IOException ignored) {}
            }
        }

        // A peer-reported write error can keep the session if all channels
        // exchange their end markers within one shared grace period.
        boolean drain() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            try {
                for (Thread thread : threads) {
                    long left = deadline - System.nanoTime();
                    if (left > 0) TimeUnit.NANOSECONDS.timedJoin(thread, left);
                    if (thread.isAlive()) return false;
                }
                return ctChannel.isOpen();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        @Override public void close() {
            monitor.cancel();
            for (FutureTask<Void> task : tasks) {
                if (task.isDone()) continue;
                disconnect();
                for (Thread thread : threads) thread.interrupt();
                boolean interrupted = false;
                for (Thread thread : threads) {
                    while (thread.isAlive()) {
                        try { thread.join(); } catch (InterruptedException e) { interrupted = true; }
                    }
                }
                if (interrupted) Thread.currentThread().interrupt();
                break;
            }
        }
    }

    @FunctionalInterface
    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    protected abstract WriteFileCall createWriteFileCall(LinkedBlockingDeque<ByteBuffer> buffers, int dequeCount);

    protected abstract ReadFileCall createReadFileCall(LinkedBlockingDeque<ByteBuffer> buffers, List<RemoteFile> files, Directory localDir, Directory remoteDir, int operateThreadCount);
}
