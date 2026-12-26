package io.github.modao7067.luma.gui.diag

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class DiagZipResult(
    val ok: Boolean,
    val fileCount: Int,
    val bytes: Long,
    val incompleteSources: List<String>,
    val error: String = "",
)

internal object DiagZipCore {
    private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    private const val MAX_TOTAL_FILES = 4096
    private val TOP_LEVEL_JSON = setOf("device.json", "version.json", "environment.json")
    private val ALLOWED_DIRS = setOf("app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces", "crash", "freeze", "exit")
    private val FILE_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$")
    private val ALLOWED_EXTENSIONS = setOf("jsonl", "json", "txt")

    fun export(
        roots: List<Pair<String, File>>,
        output: OutputStream,
        buildId: String,
        runId: String,
        incompleteSources: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): DiagZipResult {
        val entries = LinkedHashMap<String, ByteArray>()
        val seen = HashSet<String>()
        val skipped = ArrayList<String>()
        for ((_, root) in roots) {
            if (!root.isDirectory || DiagFiles.isSymbolicLink(root)) continue
            for (file in DiagFiles.walkManagedFiles(root, MAX_TOTAL_FILES)) {
                if (skipped.size >= 64) break
                if (!DiagFiles.isSafeManagedFile(root, file)) {
                    skipped.add("unsafe")
                    continue
                }
                val relative = runCatching { DiagFiles.canonical(file).relativeTo(DiagFiles.canonical(root)).path.replace(File.separatorChar, '/') }.getOrNull() ?: continue
                if (!isAllowedEntry(relative)) continue
                if (!seen.add(relative)) continue
                val bytes = readEntryBytes(file, relative)
                if (bytes == null) {
                    skipped.add("unreadable")
                    continue
                }
                entries[relative] = bytes
                if (entries.size >= MAX_TOTAL_FILES) break
            }
        }
        var fileCount = 0
        var bytesWritten = 0L
        return try {
            ZipOutputStream(output).use { zip ->
                val meta = JSONObject().apply {
                    put("schema", 1)
                    put("capturedAt", DiagFiles.isoUtc(nowMs))
                    put("build", buildId)
                    put("run", runId)
                    put("files", entries.size)
                    put("incompleteSources", JSONArray(incompleteSources))
                    put("skippedKinds", JSONArray(skipped.distinct()))
                }
                val metaBytes = (meta.toString(2) + "\n").toByteArray(Charsets.UTF_8)
                zip.putNextEntry(ZipEntry("export-meta.json"))
                zip.write(metaBytes)
                zip.closeEntry()
                for ((name, content) in entries) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content)
                    zip.closeEntry()
                    fileCount++
                    bytesWritten += content.size
                }
            }
            DiagZipResult(true, fileCount, bytesWritten, incompleteSources)
        } catch (_: Exception) {
            DiagZipResult(false, fileCount, bytesWritten, incompleteSources, "io_error")
        }
    }

    internal fun isAllowedEntry(relative: String): Boolean {
        if (relative.isEmpty() || relative.startsWith("/") || relative.contains("..") || relative.contains('\\')) return false
        val parts = relative.split('/')
        if (parts.size == 1) {
            val name = parts[0]
            if (name == "README.txt") return true
            return name in TOP_LEVEL_JSON
        }
        if (parts.size != 2) return false
        if (parts[0] !in ALLOWED_DIRS) return false
        val name = parts[1]
        if (!FILE_NAME_REGEX.matches(name)) return false
        val extension = name.substringAfterLast('.', "").lowercase()
        return extension in ALLOWED_EXTENSIONS
    }

    private fun readEntryBytes(file: File, relative: String): ByteArray? {
        val length = runCatching { file.length() }.getOrDefault(-1L)
        if (length < 0L || length > MAX_FILE_BYTES) return null
        val raw = try {
            file.inputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (total <= MAX_FILE_BYTES) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    total += read
                }
                if (total > MAX_FILE_BYTES) return null
                out.toByteArray()
            }
        } catch (_: Exception) {
            return null
        }
        if (!relative.endsWith(".jsonl")) return raw
        if (raw.isEmpty()) return raw
        val complete = DiagFiles.completeLineBytes(raw)
        if (complete.isEmpty()) return null
        return complete
    }
}
