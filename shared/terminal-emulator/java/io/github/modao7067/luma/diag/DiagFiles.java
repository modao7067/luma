package io.github.modao7067.luma.diag;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class DiagFiles {
    private DiagFiles() {}

    public static boolean isDirectory(File file) {
        return file != null && file.isDirectory() && !Files.isSymbolicLink(file.toPath());
    }

    public static boolean probeWritable(File directory) {
        if (directory == null) return false;
        try {
            Path path = directory.toPath();
            if (Files.isSymbolicLink(path)) return false;
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false;
                if (!directory.canWrite()) return false;
            } else if (!directory.mkdirs() && !directory.isDirectory()) {
                return false;
            }
            File probe = File.createTempFile(".probe-", ".tmp", directory);
            try {
                try (FileOutputStream out = new FileOutputStream(probe)) {
                    out.write(0x0a);
                    out.flush();
                }
                return true;
            } finally {
                probe.delete();
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void atomicWrite(File target, byte[] data) throws IOException {
        if (target == null) throw new IOException("Missing target");
        if (Files.isSymbolicLink(target.toPath())) throw new IOException("Refusing symbolic link target");
        File parent = target.getParentFile();
        if (parent == null) throw new IOException("Missing target parent");
        if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("Cannot create target directory");
        }
        File temp = new File(parent, "." + target.getName() + ".tmp-" + UUID.randomUUID().toString().replace("-", ""));
        boolean moved = false;
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(data);
                out.flush();
                out.getFD().sync();
            }
            moveReplace(temp.toPath(), target.toPath());
            moved = true;
            fsyncDirectory(parent);
        } finally {
            if (!moved) temp.delete();
        }
    }

    public static void moveReplace(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException failure) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static boolean copyAtomic(File source, File target) {
        try {
            if (source == null || target == null) return false;
            if (Files.isSymbolicLink(source.toPath()) || Files.isSymbolicLink(target.toPath())) return false;
            File parent = target.getParentFile();
            if (parent == null) return false;
            if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) return false;
            File temp = new File(parent, "." + target.getName() + ".tmp-" + UUID.randomUUID().toString().replace("-", ""));
            boolean moved = false;
            try {
                try (FileInputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(temp)) {
                    byte[] buffer = new byte[16384];
                    int read;
                    while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                    out.flush();
                    out.getFD().sync();
                }
                if (temp.length() != source.length()) return false;
                moveReplace(temp.toPath(), target.toPath());
                moved = true;
                fsyncDirectory(parent);
                return true;
            } finally {
                if (!moved) temp.delete();
            }
        } catch (Exception ignored) {
            return false;
        }
    }

    public static void fsyncDirectory(File directory) {
        if (directory == null) return;
        try (FileChannel channel = FileChannel.open(directory.toPath(), StandardOpenOption.READ)) {
            channel.force(true);
        } catch (Exception ignored) {
        }
    }

    public static int deleteContents(File root) {
        if (root == null || !root.exists()) return 0;
        try {
            if (Files.isSymbolicLink(root.toPath())) return 0;
        } catch (Exception ignored) {
            return 0;
        }
        if (!root.isDirectory()) return 0;
        return deleteChildren(root);
    }

    private static int deleteChildren(File directory) {
        int deleted = 0;
        File[] children = directory.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            try {
                if (Files.isSymbolicLink(child.toPath())) {
                    if (Files.deleteIfExists(child.toPath())) deleted++;
                    continue;
                }
            } catch (Exception ignored) {
                continue;
            }
            if (child.isDirectory()) {
                deleted += deleteChildren(child);
                child.delete();
            } else if (child.delete()) {
                deleted++;
            }
        }
        return deleted;
    }

    public static List<String> completeLines(File file, int maxBytes) {
        ArrayList<String> lines = new ArrayList<>();
        if (file == null || !file.isFile()) return lines;
        int limit = Math.max(1, maxBytes);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] chunk = new byte[8192];
            while (buffer.size() < limit) {
                int want = Math.min(chunk.length, limit - buffer.size());
                int read = in.read(chunk, 0, want);
                if (read < 0) break;
                buffer.write(chunk, 0, read);
            }
        } catch (Exception ignored) {
            return lines;
        }
        byte[] data = buffer.toByteArray();
        int end = -1;
        for (int i = data.length - 1; i >= 0; i--) {
            if (data[i] == '\n') {
                end = i;
                break;
            }
        }
        if (end < 0) return lines;
        int start = 0;
        for (int i = 0; i <= end; i++) {
            if (data[i] != '\n') continue;
            int length = i - start;
            if (length > 0 && data[i - 1] == '\r') length--;
            if (length > 0) lines.add(new String(data, start, length, StandardCharsets.UTF_8));
            start = i + 1;
        }
        return lines;
    }

    public static byte[] readBounded(File file, int maxBytes) {
        if (file == null || !file.isFile()) return new byte[0];
        int limit = Math.max(0, maxBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            while (out.size() < limit) {
                int read = in.read(buffer, 0, Math.min(buffer.length, limit - out.size()));
                if (read < 0) break;
                out.write(buffer, 0, read);
            }
        } catch (Exception ignored) {
            return new byte[0];
        }
        return out.toByteArray();
    }

    public static boolean isSafeChild(File root, File candidate) {
        if (root == null || candidate == null) return false;
        try {
            File canonicalRoot = root.getCanonicalFile();
            File canonicalCandidate = candidate.getCanonicalFile();
            String rootPath = canonicalRoot.getPath();
            String candidatePath = canonicalCandidate.getPath();
            return candidatePath.equals(rootPath) || candidatePath.startsWith(rootPath + File.separator);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) out.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            return out.toString();
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
