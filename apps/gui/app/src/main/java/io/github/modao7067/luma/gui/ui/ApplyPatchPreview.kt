package io.github.modao7067.luma.gui.ui

import org.json.JSONObject

private const val MAX_PATCH_FILES = 128
private val patchFileHeader = Regex("""\*\*\* (Add|Update|Delete) File: (.+)""")

internal enum class EmptyEditReason { DELETED, CREATED, MOVED, TRUNCATED }

internal fun parseApplyPatchPreviews(input: String): List<ProcessEditPreview> {
    if (input.length > MAX_PROCESS_PREVIEW_CHARS * 4) return emptyList()
    val raw = input.trim()
    val patch = if (raw.startsWith('{')) {
        (runCatching { JSONObject(raw).opt("input") }.getOrNull() as? String)?.trim() ?: return emptyList()
    } else raw
    val lines = patch.lineSequence().iterator()
    fun next() = if (lines.hasNext()) lines.next() else null
    val first = next()
    val wrapped = first == "<<EOF" || first == "<<'EOF'" || first == "<<\"EOF\""
    if ((if (wrapped) next() else first) != "*** Begin Patch") return emptyList()
    val files = mutableListOf<ProcessEditPreview>()
    var remaining = MAX_PROCESS_DIFF_LINES
    var line = next()
    while (line != "*** End Patch") {
        if (files.size >= MAX_PATCH_FILES) return emptyList()
        val header = patchFileHeader.matchEntire(line ?: return emptyList()) ?: return emptyList()
        val (operation, source) = header.destructured
        line = next()
        val destination = line?.takeIf { operation == "Update" && it.startsWith("*** Move to: ") }
        if (destination != null) line = next()
        val target = (destination?.removePrefix("*** Move to: ") ?: source).trim()
        if (!isEditPreviewPath(target)) return emptyList()
        val hunks = mutableListOf<List<DiffLine>>()
        var hunk = mutableListOf<DiffLine>()
        var added = 0
        var removed = 0
        var afterEof = false
        var expectingBody = false
        while (line != null) {
            val body = line
            val marker = body.trimEnd()
            if (marker == "@@" || marker.startsWith("@@ ") || marker == "*** End of File") {
                if (operation != "Update" || expectingBody) return emptyList()
                if (hunk.isNotEmpty()) hunks.add(hunk)
                hunk = mutableListOf()
                afterEof = marker == "*** End of File"
                expectingBody = !afterEof
            } else if (body.startsWith("*** ")) {
                break
            } else if (!afterEof || body.isNotBlank()) {
                if (afterEof || operation == "Delete" || (operation == "Add" && !body.startsWith('+'))) return emptyList()
                val kind = when (body.firstOrNull()) {
                    '+' -> { added++; DiffLineKind.ADDITION }
                    '-' -> { removed++; DiffLineKind.DELETION }
                    ' ', null -> DiffLineKind.CONTEXT
                    else -> return emptyList()
                }
                expectingBody = false
                if (remaining > 0) {
                    val newLine = if (operation == "Add") added else null
                    hunk += DiffLine(kind, null, newLine, body.drop(1))
                    remaining--
                }
            }
            line = next()
        }
        if (expectingBody) return emptyList()
        if (hunk.isNotEmpty()) hunks.add(hunk)
        val emptyReason = when {
            added + removed > 0 -> if (hunks.isEmpty()) EmptyEditReason.TRUNCATED else null
            operation == "Delete" -> EmptyEditReason.DELETED
            operation == "Add" -> EmptyEditReason.CREATED
            destination != null -> EmptyEditReason.MOVED
            else -> return emptyList()
        }
        val (clean, name, parent) = splitFileDisplay(target, "")
        files += ProcessEditPreview(
            filePath = clean,
            fileName = name,
            parentDir = parent,
            language = resolveFileCodeLanguage(clean),
            addedCount = added,
            removedCount = removed,
            diffLines = hunks.flatten(),
            hunks = hunks,
            hasRealLineNumbers = operation == "Add",
            emptyReason = emptyReason,
        )
    }
    if ((wrapped && next() != "EOF") || lines.hasNext()) return emptyList()
    return files
}
