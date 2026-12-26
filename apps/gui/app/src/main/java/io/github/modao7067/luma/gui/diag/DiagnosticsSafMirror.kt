package io.github.modao7067.luma.gui.diag

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class MirrorState(
    val enabled: Boolean = false,
    val treeUri: String? = null,
    val dirName: String = "",
    val syncing: Boolean = false,
    val lastSyncMs: Long = 0L,
    val error: String? = null,
    val revoked: Boolean = false,
)

internal object DiagnosticsSafMirror {
    private const val PREFS = "luma-diag-mirror"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_DIR_NAME = "dir_name"
    private const val PERIODIC_SYNC_MS = 30_000L
    private const val MAX_FILE_BYTES = 32 * 1024 * 1024
    private const val MIME_DIR = DocumentsContract.Document.MIME_TYPE_DIR

    private val lock = Object()
    private val state = MutableStateFlow(MirrorState())
    val uiState: StateFlow<MirrorState> = state.asStateFlow()
    private val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "LumaDiagMirror").apply { isDaemon = true }
    }
    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false
    @Volatile private var generation = 0
    @Volatile private var treeUri: Uri? = null
    @Volatile private var dirName: String = ""
    private var syncScheduled = false

    private data class Child(val docId: String, val name: String, val mime: String, val size: Long)

    fun initialize(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            appContext = app
            if (initialized) return
            initialized = true
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val stored = prefs.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() }
            val storedName = prefs.getString(KEY_DIR_NAME, "").orEmpty()
            if (stored == null) {
                state.value = MirrorState()
                return
            }
            val uri = runCatching { Uri.parse(stored) }.getOrNull()
            if (uri == null || !hasPersistedPermission(app.contentResolver, uri)) {
                prefs.edit().remove(KEY_TREE_URI).remove(KEY_DIR_NAME).apply()
                treeUri = null
                dirName = ""
                state.value = MirrorState(enabled = false, error = "permission_revoked", revoked = true)
                return
            }
            treeUri = uri
            dirName = storedName
            state.value = MirrorState(enabled = true, treeUri = uri.toString(), dirName = storedName)
        }
        requestSync(app)
    }

    fun enable(context: Context, uri: Uri): Boolean {
        val app = context.applicationContext ?: context
        initialize(app)
        if (uri.scheme?.lowercase() != "content") return false
        val resolver = app.contentResolver
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
            failEnable()
            return false
        } catch (_: Exception) {
            failEnable()
            return false
        }
        if (!hasPersistedPermission(resolver, uri)) {
            failEnable()
            return false
        }
        val name = resolveDirectoryName(resolver, uri)
        synchronized(lock) {
            generation++
            treeUri = uri
            dirName = name
            appContext = app
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_TREE_URI, uri.toString())
                .putString(KEY_DIR_NAME, name)
                .apply()
            state.value = MirrorState(enabled = true, treeUri = uri.toString(), dirName = name)
            syncScheduled = false
        }
        requestSync(app)
        return true
    }

    private fun failEnable() {
        synchronized(lock) {
            state.value = MirrorState(enabled = false, error = "permission_revoked", revoked = true)
        }
    }

    fun disable(context: Context) {
        val app = context.applicationContext ?: context
        var current: Uri? = null
        synchronized(lock) {
            generation++
            current = treeUri
            treeUri = null
            dirName = ""
            syncScheduled = false
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_TREE_URI).remove(KEY_DIR_NAME).apply()
            state.value = MirrorState(enabled = false)
        }
        val released = current ?: return
        runCatching {
            app.contentResolver.releasePersistableUriPermission(
                released,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    fun onLogsCleared(context: Context) {
        val app = context.applicationContext ?: context
        val target = synchronized(lock) {
            if (!state.value.enabled) return
            treeUri
        } ?: return
        worker.schedule({
            val resolver = app.contentResolver
            if (!hasPersistedPermission(resolver, target)) {
                onPermissionLost(app, target)
                return@schedule
            }
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(target) }.getOrNull() ?: return@schedule
            val allowedTop = setOf("README.txt", "device.json", "version.json", "environment.json", "app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces", "crash", "freeze", "exit")
            runCatching {
                val children = listChildren(resolver, target, rootDocId)
                for ((name, child) in children) {
                    if (name !in allowedTop) continue
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(target, child.docId)
                    runCatching { DocumentsContract.deleteDocument(resolver, docUri) }
                }
            }
        }, 0L, TimeUnit.MILLISECONDS)
    }

    fun refresh(context: Context) {
        val app = context.applicationContext ?: context
        initialize(app)
        var current: Uri? = null
        synchronized(lock) {
            current = treeUri
        }
        val target = current ?: return
        if (!hasPersistedPermission(app.contentResolver, target)) {
            onPermissionLost(app, target)
            return
        }
        if (state.value.error == null) requestSync(app)
    }

    fun requestSync(context: Context) {
        val app = context.applicationContext ?: context
        synchronized(lock) {
            if (appContext == null) appContext = app
            if (!initialized) return
            val current = state.value
            if (!current.enabled || current.error != null || current.revoked) return
            if (syncScheduled) return
            syncScheduled = true
        }
        val task = Runnable {
            var reschedule = false
            try {
                val run = synchronized(lock) {
                    syncScheduled = false
                    val s = state.value
                    if (!s.enabled || s.error != null || s.revoked) return@Runnable
                    state.value = s.copy(syncing = true)
                    generation
                }
                performSync(app, run)
                val after = state.value
                reschedule = after.enabled && after.error == null && !after.revoked
            } finally {
                if (reschedule) schedulePeriodic()
            }
        }
        worker.schedule(task, 0L, TimeUnit.MILLISECONDS)
    }

    private fun schedulePeriodic() {
        synchronized(lock) {
            if (syncScheduled) return
            if (!state.value.enabled || state.value.error != null || state.value.revoked) return
            syncScheduled = true
        }
        val app = appContext
        val task = Runnable {
            var reschedule = false
            try {
                val run = synchronized(lock) {
                    syncScheduled = false
                    val s = state.value
                    if (!s.enabled || s.error != null || s.revoked) return@Runnable
                    state.value = s.copy(syncing = true)
                    generation
                }
                performSync(app, run)
                val after = state.value
                reschedule = after.enabled && after.error == null && !after.revoked
            } finally {
                if (reschedule) schedulePeriodic()
            }
        }
        worker.schedule(task, PERIODIC_SYNC_MS, TimeUnit.MILLISECONDS)
    }

    private fun performSync(context: Context?, runGeneration: Int) {
        val app = context ?: return
        var stored: Uri? = null
        synchronized(lock) {
            if (runGeneration != generation) return
            stored = treeUri
        }
        val targetUri = stored ?: return
        val resolver = app.contentResolver
        if (!hasPersistedPermission(resolver, targetUri)) {
            onPermissionLost(app, targetUri)
            return
        }
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(targetUri) }.getOrNull()
        if (rootDocId.isNullOrBlank()) {
            failSync(targetUri, "directory_unavailable")
            return
        }
        try {
            val listing = HashMap<String, HashMap<String, Child>>()
            val createdDirs = HashMap<String, String>()
            val seen = HashSet<String>()
            val roots = LumaDiag.managedRootsForExport()
            var processed = 0
            for ((_, root) in roots) {
                if (!root.isDirectory || DiagFiles.isSymbolicLink(root)) continue
                val files = DiagFiles.walkManagedFiles(root, 4096)
                for (file in files) {
                    if (isCancelled(runGeneration)) return
                    if (processed > 0 && processed % 8 == 0 && !hasPersistedPermission(resolver, targetUri)) {
                        onPermissionLost(app, targetUri)
                        return
                    }
                    if (!DiagFiles.isSafeManagedFile(root, file)) continue
                    val relative = runCatching {
                        DiagFiles.canonical(file).relativeTo(DiagFiles.canonical(root)).path.replace(File.separatorChar, '/')
                    }.getOrNull() ?: continue
                    if (!DiagZipCore.isAllowedEntry(relative)) continue
                    if (!seen.add(relative)) continue
                    val bytes = readMirrorBytes(file, relative) ?: continue
                    val parts = relative.split('/')
                    var parentDocId: String = rootDocId
                    for (index in 0 until parts.size - 1) {
                        val segment = parts[index]
                        val currentParentId = parentDocId
                        val key = "$currentParentId/$segment"
                        parentDocId = createdDirs[key] ?: run {
                            val children = listing.getOrPut(currentParentId) { listChildren(resolver, targetUri, currentParentId) }
                            val existing = children[segment]?.takeIf { it.mime == MIME_DIR }
                            if (existing != null) {
                                createdDirs[key] = existing.docId
                                existing.docId
                            } else {
                                val parentUri = DocumentsContract.buildDocumentUriUsingTree(targetUri, currentParentId)
                                val created = DocumentsContract.createDocument(resolver, parentUri, MIME_DIR, segment)
                                    ?: throw java.io.FileNotFoundException(segment)
                                val docId = DocumentsContract.getDocumentId(created)
                                createdDirs[key] = docId
                                docId
                            }
                        }
                    }
                    val name = parts.last()
                    val finalParentId = parentDocId
                    val children = listing.getOrPut(finalParentId) { listChildren(resolver, targetUri, finalParentId) }
                    val existing = children[name]
                    val topLevelSnapshot = parts.size == 1
                    if (!topLevelSnapshot && existing != null && existing.size == bytes.size.toLong()) {
                        processed++
                        continue
                    }
                    val docUri: Uri = if (existing != null) {
                        DocumentsContract.buildDocumentUriUsingTree(targetUri, existing.docId)
                    } else {
                        val parentUri = DocumentsContract.buildDocumentUriUsingTree(targetUri, finalParentId)
                        val mime = if (name.endsWith(".json")) "application/json" else "text/plain"
                        DocumentsContract.createDocument(resolver, parentUri, mime, name)
                            ?: throw java.io.FileNotFoundException(name)
                    }
                    if (isCancelled(runGeneration)) return
                    val output = resolver.openOutputStream(docUri, "wt") ?: throw java.io.FileNotFoundException(name)
                    output.use { stream ->
                        stream.write(bytes)
                        stream.flush()
                    }
                    val docId = runCatching { DocumentsContract.getDocumentId(docUri) }.getOrNull() ?: existing?.docId
                    if (docId != null) {
                        val mime = if (name.endsWith(".json")) "application/json" else "text/plain"
                        children[name] = Child(docId, name, mime, bytes.size.toLong())
                    }
                    processed++
                }
            }
            if (!isCancelled(runGeneration)) {
                val name = resolveDirectoryName(resolver, targetUri)
                synchronized(lock) {
                    if (runGeneration != generation) return
                    if (name.isNotEmpty() && name != dirName) {
                        dirName = name
                        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_DIR_NAME, name).apply()
                    }
                    state.value = state.value.copy(
                        enabled = true,
                        treeUri = targetUri.toString(),
                        dirName = name.ifEmpty { dirName },
                        syncing = false,
                        lastSyncMs = System.currentTimeMillis(),
                        error = null,
                        revoked = false,
                    )
                }
            }
        } catch (_: SecurityException) {
            onPermissionLost(app, targetUri)
        } catch (_: java.io.FileNotFoundException) {
            failSync(targetUri, "directory_unavailable")
        } catch (_: IllegalArgumentException) {
            failSync(targetUri, "directory_unavailable")
        } catch (_: UnsupportedOperationException) {
            failSync(targetUri, "directory_unavailable")
        } catch (_: Exception) {
            failSync(targetUri, "write_failed")
        }
    }

    private fun readMirrorBytes(file: File, relative: String): ByteArray? {
        val length = runCatching { file.length() }.getOrDefault(-1L)
        if (length < 0L || length > MAX_FILE_BYTES) return null
        val raw = runCatching {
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
                if (total > MAX_FILE_BYTES) null else out.toByteArray()
            }
        }.getOrNull() ?: return null
        if (!relative.endsWith(".jsonl") || raw.isEmpty()) return raw
        val complete = DiagFiles.completeLineBytes(raw)
        return complete.takeIf { it.isNotEmpty() }
    }

    private fun listChildren(resolver: ContentResolver, tree: Uri, parentDocId: String): HashMap<String, Child> {
        val result = HashMap<String, Child>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val docId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2) ?: ""
                val size = if (cursor.isNull(3)) -1L else cursor.getLong(3)
                result[name] = Child(docId, name, mime, size)
            }
        }
        return result
    }

    private fun resolveDirectoryName(resolver: ContentResolver, uri: Uri): String {
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        val queried = runCatching {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, treeDocId)
            resolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
        if (queried != null) return queried.take(120)
        val tail = Uri.decode(treeDocId.substringAfterLast(':').substringAfterLast('/')).trim()
        return tail.take(120)
    }

    private fun hasPersistedPermission(resolver: ContentResolver, uri: Uri): Boolean = runCatching {
        resolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission && it.isWritePermission
        }
    }.getOrDefault(false)

    private fun isCancelled(runGeneration: Int): Boolean = runGeneration != generation || state.value.error != null

    private fun onPermissionLost(context: Context, uri: Uri) {
        synchronized(lock) {
            generation++
            treeUri = null
            dirName = ""
            syncScheduled = false
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_TREE_URI).remove(KEY_DIR_NAME).apply()
            val previousSync = state.value.lastSyncMs
            state.value = MirrorState(enabled = false, error = "permission_revoked", revoked = true, lastSyncMs = previousSync)
        }
        runCatching {
            context.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    private fun failSync(uri: Uri, error: String) {
        synchronized(lock) {
            syncScheduled = false
            val current = state.value
            if (!current.enabled || current.treeUri != uri.toString()) return
            state.value = current.copy(syncing = false, error = error)
        }
    }
}
