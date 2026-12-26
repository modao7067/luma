package io.github.modao7067.luma.diag;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;

public final class DiagLock implements AutoCloseable {
    private final RandomAccessFile file;
    private final FileChannel channel;
    private final FileLock lock;

    private DiagLock(RandomAccessFile file, FileChannel channel, FileLock lock) {
        this.file = file;
        this.channel = channel;
        this.lock = lock;
    }

    public static DiagLock tryAcquire(File lockFile) {
        if (lockFile == null) return null;
        try {
            File parent = lockFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) return null;
            RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
            FileChannel channel = raf.getChannel();
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException failure) {
                lock = null;
            }
            if (lock == null) {
                try { channel.close(); } catch (IOException ignored) {}
                try { raf.close(); } catch (IOException ignored) {}
                return null;
            }
            return new DiagLock(raf, channel, lock);
        } catch (Exception ignored) {
            return null;
        }
    }

    @Override
    public void close() {
        try { lock.release(); } catch (Exception ignored) {}
        try { channel.close(); } catch (Exception ignored) {}
        try { file.close(); } catch (Exception ignored) {}
    }
}
