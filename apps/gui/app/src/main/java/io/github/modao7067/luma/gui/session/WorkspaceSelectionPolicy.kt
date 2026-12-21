package io.github.modao7067.luma.gui.session

import org.json.JSONArray

internal const val DEFAULT_WORKSPACE = "/workspace"
internal const val BASE_WORKSPACE_LIMIT = 5
internal const val MAX_STORED_RECENT_WORKSPACES = 16

internal data class WorkspacePickerModel(
    val selectedCwd: String,
    val baseItems: List<String>,
    val manualSlot: String?,
    val duplicateNames: Set<String>,
) {
    val allItems: List<String>
        get() = if (manualSlot != null) baseItems + manualSlot else baseItems
}

internal fun normalizeWorkspacePath(raw: String): String? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith('/') || trimmed.any(Char::isISOControl)) return null
    val collapsed = buildString(trimmed.length) {
        var prevSlash = false
        for (ch in trimmed) {
            if (ch == '/') {
                if (!prevSlash) append(ch)
                prevSlash = true
            } else {
                append(ch)
                prevSlash = false
            }
        }
    }
    return if (collapsed.length > 1) collapsed.trimEnd('/') else collapsed
}

internal fun needsWorkspaceRebind(record: SessionRecord, connectTargetCwd: String? = null): Boolean {
    val target = normalizeWorkspacePath(record.cwd) ?: return false
    val bound = record.boundCwd?.let(::normalizeWorkspacePath)
    if (bound != null) return bound != target
    if (record.threadId != null) return true
    val connecting = connectTargetCwd?.let(::normalizeWorkspacePath)
    return connecting != null && connecting != target
}

internal fun isWorkspaceConfirmedForSend(record: SessionRecord): Boolean {
    val target = normalizeWorkspacePath(record.cwd) ?: return false
    val bound = record.boundCwd?.let(::normalizeWorkspacePath) ?: return false
    return bound == target
}

internal fun effectiveConnectCwd(record: SessionRecord): String {
    val bound = record.boundCwd?.let(::normalizeWorkspacePath)
    if (bound != null && (record.threadId != null || record.creationUnknown || record.cli in CliCatalog.bridged)) {
        return bound
    }
    return normalizeWorkspacePath(record.cwd) ?: record.cwd
}

internal fun workspaceDisplayName(raw: String): String {
    val normalized = normalizeWorkspacePath(raw) ?: raw.trim().ifBlank { DEFAULT_WORKSPACE }
    return if (normalized == "/") "/" else normalized.substringAfterLast('/')
}

internal fun workspaceParentHint(raw: String): String {
    val normalized = normalizeWorkspacePath(raw) ?: return ""
    if (normalized == "/") return ""
    val parent = normalized.substringBeforeLast('/', "")
    return parent.ifBlank { "/" }
}

internal fun buildWorkspacePickerList(
    selectedCwd: String,
    recentWorkspaces: List<String>,
    defaultCwd: String = DEFAULT_WORKSPACE,
    maxBaseItems: Int = BASE_WORKSPACE_LIMIT,
): WorkspacePickerModel {
    val normalizedDefault = normalizeWorkspacePath(defaultCwd) ?: DEFAULT_WORKSPACE
    val normalizedSelected = normalizeWorkspacePath(selectedCwd) ?: normalizedDefault
    val limit = maxBaseItems.coerceAtLeast(1)
    val base = ArrayList<String>(limit)
    val seen = HashSet<String>(limit * 2)
    base.add(normalizedDefault)
    seen.add(normalizedDefault)
    for (entry in recentWorkspaces) {
        if (base.size >= limit) break
        val normalized = normalizeWorkspacePath(entry) ?: continue
        if (seen.add(normalized)) base.add(normalized)
    }
    val manualSlot = if (normalizedSelected in seen) null else normalizedSelected
    val visible = if (manualSlot != null) base + manualSlot else base
    val nameCounts = HashMap<String, Int>(visible.size * 2)
    for (path in visible) {
        val name = workspaceDisplayName(path)
        nameCounts[name] = (nameCounts[name] ?: 0) + 1
    }
    val duplicates = nameCounts.filterValues { it > 1 }.keys
    return WorkspacePickerModel(
        selectedCwd = normalizedSelected,
        baseItems = base,
        manualSlot = manualSlot,
        duplicateNames = duplicates,
    )
}

internal fun recordRecentWorkspace(
    existing: List<String>,
    cwd: String,
    defaultCwd: String = DEFAULT_WORKSPACE,
    maxStored: Int = MAX_STORED_RECENT_WORKSPACES,
): List<String> {
    val normalizedDefault = normalizeWorkspacePath(defaultCwd) ?: DEFAULT_WORKSPACE
    val normalized = normalizeWorkspacePath(cwd) ?: return existing
    val cleaned = ArrayList<String>(maxStored.coerceAtLeast(1))
    val seen = HashSet<String>(maxStored * 2)
    seen.add(normalizedDefault)
    if (normalized != normalizedDefault) {
        cleaned.add(normalized)
        seen.add(normalized)
    }
    for (entry in existing) {
        if (cleaned.size >= maxStored) break
        val candidate = normalizeWorkspacePath(entry) ?: continue
        if (seen.add(candidate)) cleaned.add(candidate)
    }
    return cleaned
}

internal fun seedRecentWorkspacesFromRecords(
    records: Collection<SessionRecord>,
    environment: String,
    defaultCwd: String = DEFAULT_WORKSPACE,
    maxStored: Int = MAX_STORED_RECENT_WORKSPACES,
): List<String> {
    val normalizedDefault = normalizeWorkspacePath(defaultCwd) ?: DEFAULT_WORKSPACE
    val seeded = ArrayList<String>(maxStored)
    val seen = HashSet<String>(maxStored * 2)
    seen.add(normalizedDefault)
    records.asSequence()
        .filter { it.environment == environment && (it.threadId != null || it.submissions.isNotEmpty() || !it.needsName) }
        .sortedByDescending { it.lastActiveAt }
        .forEach { record ->
            if (seeded.size >= maxStored) return@forEach
            val normalized = normalizeWorkspacePath(record.cwd) ?: return@forEach
            if (seen.add(normalized)) seeded.add(normalized)
        }
    return seeded
}

internal fun encodeRecentWorkspaces(paths: List<String>): String = JSONArray(paths).toString()

internal fun decodeRecentWorkspaces(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        val out = ArrayList<String>(array.length())
        val seen = HashSet<String>(array.length() * 2)
        for (index in 0 until array.length()) {
            val normalized = normalizeWorkspacePath(array.optString(index)) ?: continue
            if (normalized != DEFAULT_WORKSPACE && seen.add(normalized)) out.add(normalized)
        }
        out
    }.getOrDefault(emptyList())
}
