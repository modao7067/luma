package io.github.modao7067.luma.gui.diag

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

internal object DiagFiles {
    private const val RUN_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

    fun runId(): String {
        val random = ThreadLocalRandom.current()
        return buildString(6) {
            repeat(6) { append(RUN_ALPHABET[random.nextInt(RUN_ALPHABET.length)]) }
        }
    }

    fun isoUtc(ms: Long): String = Instant.ofEpochMilli(ms).toString()

    fun utcDate(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate().toString()

    fun shardName(date: String, proc: String, run: String, seq: Int, extension: String = "jsonl"): String =
        "$date.$proc-$run.${seq.toString().padStart(3, '0')}.$extension"

    fun isSymbolicLink(file: File): Boolean = Files.isSymbolicLink(file.toPath())

    fun canonical(file: File): File = try {
        file.canonicalFile
    } catch (_: IOException) {
        file.absoluteFile
    }

    fun isWithin(root: File, child: File): Boolean {
        val rootPath = canonical(root).path
        val childPath = canonical(child).path
        if (childPath == rootPath) return true
        val prefix = if (rootPath.endsWith(File.separator)) rootPath else rootPath + File.separator
        return childPath.startsWith(prefix)
    }

    fun hasSymlinkComponent(root: File, child: File): Boolean {
        val rootPath = root.toPath().toAbsolutePath().normalize()
        val target = child.toPath().toAbsolutePath().normalize()
        if (!target.startsWith(rootPath)) return true
        var current: Path? = target
        while (current != null && current != rootPath) {
            if (Files.isSymbolicLink(current)) return true
            current = current.parent
        }
        return rootPath != target && Files.isSymbolicLink(target)
    }

    fun isSafeManagedFile(root: File, candidate: File, maxDepth: Int = 4): Boolean {
        if (isSymbolicLink(candidate)) return false
        if (!isWithin(root, candidate)) return false
        if (hasSymlinkComponent(root, candidate)) return false
        val relative = canonical(candidate).relativeTo(canonical(root)).path
        val parts = relative.split(File.separatorChar)
        if (parts.isEmpty() || parts.size > maxDepth) return false
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == "..") return false
            if (part.any { it == '\u0000' || it == '/' || it == '\\' }) return false
        }
        return candidate.isFile
    }

    fun completeLineBytes(bytes: ByteArray): ByteArray {
        var end = bytes.size - 1
        while (end >= 0 && bytes[end] != '\n'.code.toByte()) end--
        if (end < 0) return ByteArray(0)
        return bytes.copyOfRange(0, end + 1)
    }

    fun atomicWrite(file: File, bytes: ByteArray): Boolean {
        val parent = file.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val temp = File(parent, "${file.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val tempPath = temp.toPath()
            val targetPath = file.toPath()
            try {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: IOException) {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
            return true
        } catch (_: Exception) {
            runCatching { temp.delete() }
            return false
        }
    }

    fun atomicWriteText(file: File, text: String): Boolean = atomicWrite(file, text.toByteArray(Charsets.UTF_8))

    fun writeDirect(file: File, bytes: ByteArray): Boolean {
        val parent = file.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val temp = File(parent, "${file.name}.${UUID.randomUUID()}.tmp")
        return try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (file.exists()) file.delete()
            val moved = temp.renameTo(file)
            if (!moved) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: Exception) {
            runCatching { temp.delete() }
            false
        }
    }

    fun copyVerified(source: File, target: File): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory && !parent.mkdirs()) return false
        val temp = File(parent, "${target.name}.${UUID.randomUUID()}.tmp")
        return try {
            source.inputStream().use { input ->
                FileOutputStream(temp).use { out ->
                    input.copyTo(out)
                    out.flush()
                    out.fd.sync()
                }
            }
            val expected = source.length()
            if (temp.length() != expected) {
                temp.delete()
                return false
            }
            if (target.exists()) target.delete()
            val moved = temp.renameTo(target)
            if (!moved) Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            target.length() == expected
        } catch (_: Exception) {
            runCatching { temp.delete() }
            false
        }
    }

    fun deleteTree(root: File): Boolean {
        val path = root.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(path)) return runCatching { Files.deleteIfExists(path) }.getOrDefault(false)
        var ok = true
        try {
            Files.walkFileTree(path, object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (!runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) ok = false
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): java.nio.file.FileVisitResult {
                    if (!runCatching { Files.deleteIfExists(dir) }.getOrDefault(false)) ok = false
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            })
        } catch (_: Exception) {
            ok = false
        }
        return ok
    }

    fun walkManagedFiles(root: File, maxFiles: Int = 4096): List<File> {
        val result = ArrayList<File>()
        if (!root.isDirectory || isSymbolicLink(root)) return result
        try {
            Files.walkFileTree(root.toPath(), java.util.EnumSet.noneOf(java.nio.file.FileVisitOption::class.java), 5, object : java.nio.file.SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (dir != root.toPath() && (attrs.isSymbolicLink || Files.isSymbolicLink(dir))) return java.nio.file.FileVisitResult.SKIP_SUBTREE
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): java.nio.file.FileVisitResult {
                    if (result.size >= maxFiles) return java.nio.file.FileVisitResult.TERMINATE
                    if (!attrs.isSymbolicLink && !Files.isSymbolicLink(file) && attrs.isRegularFile) {
                        val candidate = file.toFile()
                        if (isWithin(root, candidate)) result.add(candidate)
                    }
                    return java.nio.file.FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
            })
        } catch (_: Exception) {
        }
        return result
    }

    fun dirSize(root: File): Long {
        var total = 0L
        for (file in walkManagedFiles(root, 8192)) {
            total += runCatching { file.length() }.getOrDefault(0L)
            if (total >= Long.MAX_VALUE / 2) break
        }
        return total
    }
}
