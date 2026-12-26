package io.github.modao7067.luma.diag;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;

public final class DiagEpoch {
    private static final Object EPOCH_MONITOR = new Object();
    private static final String EPOCH_FILE = "epoch";
    private static final String EPOCH_LOCK_FILE = "epoch.lock";
    private static final String PENDING_CLEAR_FILE = "pending-clear";

    private DiagEpoch() {}

    public static long read(File stateDir) {
        if (stateDir == null) return 0L;
        byte[] data = DiagFiles.readBounded(new File(stateDir, EPOCH_FILE), 64);
        return parseNonNegative(data);
    }

    public static long increment(File stateDir) {
        if (stateDir == null) return -1L;
        synchronized (EPOCH_MONITOR) {
            File lockFile = new File(stateDir, EPOCH_LOCK_FILE);
            try {
                if (!stateDir.isDirectory() && !stateDir.mkdirs() && !stateDir.isDirectory()) return -1L;
                try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                     FileChannel channel = raf.getChannel();
                     FileLock ignored = channel.lock()) {
                    long current = read(stateDir);
                    long next = current + 1L;
                    DiagFiles.atomicWrite(new File(stateDir, EPOCH_FILE),
                        (next + "\n").getBytes(StandardCharsets.UTF_8));
                    return next;
                }
            } catch (Exception ignored) {
                try {
                    long current = read(stateDir);
                    long next = current + 1L;
                    DiagFiles.atomicWrite(new File(stateDir, EPOCH_FILE),
                        (next + "\n").getBytes(StandardCharsets.UTF_8));
                    return next;
                } catch (Exception failure) {
                    return -1L;
                }
            }
        }
    }

    public static long readPendingClear(File stateDir) {
        if (stateDir == null) return 0L;
        return parseNonNegative(DiagFiles.readBounded(new File(stateDir, PENDING_CLEAR_FILE), 64));
    }

    public static void writePendingClear(File stateDir, long epoch) {
        if (stateDir == null || epoch <= 0L) return;
        try {
            if (!stateDir.isDirectory() && !stateDir.mkdirs() && !stateDir.isDirectory()) return;
            DiagFiles.atomicWrite(new File(stateDir, PENDING_CLEAR_FILE),
                (epoch + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    public static void clearPendingClear(File stateDir) {
        if (stateDir == null) return;
        try {
            new File(stateDir, PENDING_CLEAR_FILE).delete();
        } catch (Exception ignored) {
        }
    }

    private static long parseNonNegative(byte[] data) {
        if (data == null || data.length == 0) return 0L;
        String text = new String(data, StandardCharsets.UTF_8).trim();
        if (!text.matches("[0-9]{1,18}")) return 0L;
        try {
            long value = Long.parseLong(text);
            return value < 0L ? 0L : value;
        } catch (NumberFormatException failure) {
            return 0L;
        }
    }
}
