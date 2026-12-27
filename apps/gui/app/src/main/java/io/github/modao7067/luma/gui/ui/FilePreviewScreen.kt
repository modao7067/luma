package io.github.modao7067.luma.gui.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.packInts
import androidx.compose.ui.util.unpackInt1
import androidx.compose.ui.util.unpackInt2
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.session.CockpitActions
import io.github.modao7067.luma.gui.session.FilePreview
import io.github.modao7067.luma.gui.session.FilePreviewKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val VIEWER_PREFS_NAME = "luma_viewer_prefs"
internal const val VIEWER_FONT_DELTA_KEY = "viewer_font_delta_sp"
internal const val VIEWER_WRAP_LINES_KEY = "viewer_wrap_lines"
internal const val VIEWER_FONT_DELTA_MIN = -6
internal const val VIEWER_FONT_DELTA_MAX = 3
internal const val VIEWER_FONT_DELTA_DEFAULT = 0
internal const val VIEWER_CODE_BASE_SP = 14
internal const val VIEWER_MARKDOWN_BASE_SP = 16
private const val VIEWER_FONT_STEP_COUNT = VIEWER_FONT_DELTA_MAX - VIEWER_FONT_DELTA_MIN
private const val MAX_VIEWER_DIFF_LINES = 20_000
private const val VIEWER_LAZY_CHUNK_LINES = 24
private const val VIEWER_CHUNK_IMMEDIATE_HIGHLIGHT_LIMIT = 6_000
private const val FULL_FILE_DIFF_LOCAL_WINDOW = 120
private const val FULL_FILE_DIFF_PARTIAL_WINDOW = 80
private const val FULL_FILE_MERGE_SYNC_CHAR_LIMIT = 32_768
private val fullFileHunkHeaderRegex = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@""")
private val viewerAccentBlue = Color(0xFF2A78D6)
private val viewerAccentBlueDark = Color(0xFF6DA7EC)
private val viewerErrorRed = Color(0xFFEF4444)
private val viewerMutedPivot = Color(0xFF898781)

internal object ViewerFontSizePrefs {
    fun readDeltaSp(context: Context): Int = runCatching {
        context.getSharedPreferences(VIEWER_PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(VIEWER_FONT_DELTA_KEY, VIEWER_FONT_DELTA_DEFAULT)
            .coerceIn(VIEWER_FONT_DELTA_MIN, VIEWER_FONT_DELTA_MAX)
    }.getOrDefault(VIEWER_FONT_DELTA_DEFAULT)

    fun writeDeltaSp(context: Context, deltaSp: Int) {
        val clamped = deltaSp.coerceIn(VIEWER_FONT_DELTA_MIN, VIEWER_FONT_DELTA_MAX)
        runCatching {
            context.getSharedPreferences(VIEWER_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(VIEWER_FONT_DELTA_KEY, clamped)
                .apply()
        }
    }

    fun readWrapLines(context: Context): Boolean = runCatching {
        context.getSharedPreferences(VIEWER_PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(VIEWER_WRAP_LINES_KEY, false)
    }.getOrDefault(false)

    fun writeWrapLines(context: Context, wrapLines: Boolean) {
        runCatching {
            context.getSharedPreferences(VIEWER_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(VIEWER_WRAP_LINES_KEY, wrapLines)
                .apply()
        }
    }
}

internal fun viewerFontSizeSp(deltaSp: Int, isMarkdownRendered: Boolean): Int {
    val clamped = deltaSp.coerceIn(VIEWER_FONT_DELTA_MIN, VIEWER_FONT_DELTA_MAX)
    return (if (isMarkdownRendered) VIEWER_MARKDOWN_BASE_SP else VIEWER_CODE_BASE_SP) + clamped
}

private fun triggerViewerFontHaptic(haptic: HapticFeedback, deltaSp: Int) {
    if (deltaSp == VIEWER_FONT_DELTA_DEFAULT || deltaSp == VIEWER_FONT_DELTA_MIN || deltaSp == VIEWER_FONT_DELTA_MAX) {
        haptic.sliderDetent()
    } else {
        haptic.sliderStep()
    }
}

internal fun filePreviewCanRunDots(preview: FilePreview): Boolean {
    if (preview.loading || preview.error != null || preview.truncated) return false
    if (preview.kind != FilePreviewKind.TEXT) return false
    if (filePreviewIsDiff(preview) || !preview.diffOverlay.isNullOrBlank()) return false
    val source = preview.sourceResource?.source?.trim().orEmpty()
    if (source.isEmpty()) return false
    val lower = source.lowercase(Locale.ROOT)
    if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:") ||
        lower.startsWith("content:") || lower.startsWith("codex-file:") || lower.startsWith("codex-mcp:") ||
        lower.startsWith("luma-error:")
    ) {
        return false
    }
    val cleanPath = lower.substringBefore('?').substringBefore('#')
    if (!cleanPath.endsWith(".dots.py")) return false
    val effectiveCwd = (preview.cwd ?: preview.sourceResource?.cwd).orEmpty().trim()
    return effectiveCwd.startsWith("/")
}

internal fun filePreviewIsMarkdown(preview: FilePreview): Boolean {
    if (filePreviewIsDiff(preview)) return false
    return preview.kind == FilePreviewKind.MARKDOWN ||
        preview.sourceResource?.mimeType in setOf("text/markdown", "text/x-markdown") ||
        listOfNotNull(preview.sourceResource?.source, preview.path).any {
            it.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase() in setOf("md", "markdown")
        }
}

internal fun filePreviewIsDiff(preview: FilePreview): Boolean {
    if (preview.kind == FilePreviewKind.DIFF) return true
    if (preview.sourceResource?.mimeType in setOf("text/x-diff", "text/x-patch")) return true
    val cleanTitle = preview.path.trim()
    if (cleanTitle.equals("工作区 Diff", ignoreCase = true) || cleanTitle.equals("Workspace Diff", ignoreCase = true)) {
        return true
    }
    return listOfNotNull(preview.sourceResource?.source, preview.path).any {
        val lower = it.substringBefore('?').substringBefore('#').lowercase()
        lower.endsWith(".diff") || lower.endsWith(".patch")
    }
}

internal data class DiffFileSection(
    val filePath: String,
    val fileName: String,
    val parentDir: String,
    val language: String,
    val addedCount: Int,
    val removedCount: Int,
    val hunks: List<ProcessEditHunk>,
)

internal data class ParsedDiffDocument(
    val files: List<DiffFileSection>,
    val notes: List<String>,
)

internal enum class FullFileDiffLineKind {
    CONTEXT,
    ADDED,
    REMOVED,
}

internal data class FullFileDiffLine(
    val kind: FullFileDiffLineKind,
    val oldLine: Int?,
    val newLine: Int?,
    val text: String,
)

private data class ParsedOverlayHunk(
    val order: Int,
    val headerOldStart: Int,
    val headerOldCount: Int,
    val headerNewStart: Int,
    val headerNewCount: Int,
    val lines: List<DiffLine>,
)

private data class AnchoredOverlayHunk(
    val hunk: ParsedOverlayHunk,
    val anchorIdx: Int,
    val matchQuality: Int,
    val changeStartIdx: Int,
    val changeEndIdx: Int,
    val hasPostChanges: Boolean,
    val trimmedLines: List<DiffLine>,
    val trimmedAnchorIdx: Int,
)

private fun splitFullFileLines(fullText: String): List<String> {
    if (fullText.isEmpty()) return emptyList()
    val normalized = fullText.replace("\r\n", "\n").replace('\r', '\n')
    val trimmed = if (normalized.endsWith('\n')) normalized.dropLast(1) else normalized
    return trimmed.split('\n')
}

private fun parseOverlayHunks(rawDiff: String): List<ParsedOverlayHunk> {
    if (rawDiff.isBlank()) return emptyList()
    val parsed = parseUnifiedDiffDocument(rawDiff)
    val result = mutableListOf<ParsedOverlayHunk>()
    var order = 0
    for (file in parsed.files) {
        for (hunk in file.hunks) {
            if (hunk.diffLines.none { it.kind != DiffLineKind.CONTEXT }) continue
            val match = fullFileHunkHeaderRegex.find(hunk.headerLabel)
            val oldStart = match?.groupValues?.get(1)?.toIntOrNull()
                ?: hunk.diffLines.firstNotNullOfOrNull { it.oldLine }
                ?: 1
            val oldCount = match?.groupValues?.get(2)?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                ?: hunk.diffLines.count { it.kind != DiffLineKind.ADDITION }
            val newStart = match?.groupValues?.get(3)?.toIntOrNull()
                ?: hunk.diffLines.firstNotNullOfOrNull { it.newLine }
                ?: 1
            val newCount = match?.groupValues?.get(4)?.takeIf { it.isNotEmpty() }?.toIntOrNull()
                ?: hunk.diffLines.count { it.kind != DiffLineKind.DELETION }
            result += ParsedOverlayHunk(
                order = order++,
                headerOldStart = oldStart,
                headerOldCount = oldCount,
                headerNewStart = newStart,
                headerNewCount = newCount,
                lines = hunk.diffLines,
            )
        }
    }
    return result
}

private fun searchOutwardMatch(
    center: Int,
    minIndex: Int,
    maxIndex: Int,
    maxRadius: Int,
    predicate: (Int) -> Boolean,
): Int {
    if (minIndex > maxIndex) return -1
    if (center in minIndex..maxIndex && predicate(center)) return center
    for (distance in 1..maxRadius) {
        val after = center + distance
        if (after in minIndex..maxIndex && predicate(after)) return after
        val before = center - distance
        if (before in minIndex..maxIndex && predicate(before)) return before
        if (after > maxIndex && before < minIndex) break
    }
    return -1
}

private fun anchorOverlayHunk(
    hunk: ParsedOverlayHunk,
    fullLines: List<String>,
    safeStartLine: Int,
): AnchoredOverlayHunk? {
    val postLines = hunk.lines.filter { it.kind != DiffLineKind.DELETION }.map { it.text }
    if (postLines.isEmpty()) {
        val insertBeforeNewLine = when {
            hunk.headerNewStart <= 0 -> 1
            hunk.headerNewStart == 1 && hunk.headerOldStart > 2 -> hunk.headerOldStart
            hunk.headerNewStart < hunk.headerOldStart -> hunk.headerNewStart + 1
            else -> hunk.headerNewStart
        }
        val rawAnchor = insertBeforeNewLine - safeStartLine
        if (safeStartLine > 1 && (rawAnchor < 0 || rawAnchor > fullLines.size)) return null
        val anchorIdx = rawAnchor.coerceIn(0, fullLines.size)
        return AnchoredOverlayHunk(
            hunk = hunk,
            anchorIdx = anchorIdx,
            matchQuality = 3,
            changeStartIdx = anchorIdx,
            changeEndIdx = anchorIdx,
            hasPostChanges = false,
            trimmedLines = hunk.lines,
            trimmedAnchorIdx = anchorIdx,
        )
    }

    if (postLines.size > fullLines.size) return null
    val maxStart = fullLines.size - postLines.size
    val targetNewLine = hunk.headerNewStart.takeIf { it > 0 }
        ?: hunk.lines.firstNotNullOfOrNull { it.newLine }
        ?: safeStartLine
    val expectedIdx = targetNewLine - safeStartLine

    fun matchesAll(startIdx: Int, trimmed: Boolean): Boolean {
        if (startIdx < 0 || startIdx > maxStart) return false
        for (i in postLines.indices) {
            val fileLine = fullLines[startIdx + i]
            val hunkLine = postLines[i]
            val same = if (trimmed) fileLine.trimEnd() == hunkLine.trimEnd() else fileLine == hunkLine
            if (!same) return false
        }
        return true
    }

    var matchedAnchor = searchOutwardMatch(expectedIdx, 0, maxStart, FULL_FILE_DIFF_LOCAL_WINDOW) {
        matchesAll(it, trimmed = false)
    }
    var matchQuality = if (matchedAnchor >= 0) 3 else 0

    if (matchedAnchor < 0) {
        matchedAnchor = searchOutwardMatch(expectedIdx, 0, maxStart, FULL_FILE_DIFF_LOCAL_WINDOW) {
            matchesAll(it, trimmed = true)
        }
        if (matchedAnchor >= 0) matchQuality = 2
    }

    if (matchedAnchor < 0) {
        val hasDistinctiveContent = postLines.any { it.isNotBlank() } &&
            (postLines.size >= 2 || postLines[0].trim().length >= 6)
        if (hasDistinctiveContent) {
            val fullRadius = maxOf(abs(expectedIdx), abs(maxStart - expectedIdx))
            matchedAnchor = searchOutwardMatch(expectedIdx, 0, maxStart, fullRadius) {
                matchesAll(it, trimmed = false)
            }
            if (matchedAnchor >= 0) matchQuality = 3
        }
    }

    if (matchedAnchor < 0) {
        val minCand = maxOf(0, expectedIdx - FULL_FILE_DIFF_PARTIAL_WINDOW)
        val maxCand = minOf(maxStart, expectedIdx + FULL_FILE_DIFF_PARTIAL_WINDOW)
        val hasNonBlankTarget = postLines.any { it.isNotBlank() }
        var bestCand = -1
        var bestScore = 0
        var bestDist = Int.MAX_VALUE
        for (cand in minCand..maxCand) {
            var matched = 0
            var matchedNonBlank = 0
            for (i in postLines.indices) {
                val fileLine = fullLines[cand + i]
                val hunkLine = postLines[i]
                if (fileLine == hunkLine || fileLine.trimEnd() == hunkLine.trimEnd()) {
                    matched++
                    if (hunkLine.isNotBlank()) matchedNonBlank++
                }
            }
            if (matched < 1 || matched * 2 < postLines.size) continue
            if (hasNonBlankTarget && matchedNonBlank < 1) continue
            val dist = abs(cand - expectedIdx)
            if (matched > bestScore || (matched == bestScore && dist < bestDist)) {
                bestScore = matched
                bestDist = dist
                bestCand = cand
            }
        }
        if (bestCand >= 0) {
            matchedAnchor = bestCand
            matchQuality = 1
        }
    }

    if (matchedAnchor < 0) return null

    var leadingContext = 0
    while (leadingContext < hunk.lines.size && hunk.lines[leadingContext].kind == DiffLineKind.CONTEXT) {
        leadingContext++
    }
    var trailingContextStart = hunk.lines.size
    while (trailingContextStart > leadingContext && hunk.lines[trailingContextStart - 1].kind == DiffLineKind.CONTEXT) {
        trailingContextStart--
    }
    val trimmedLines = hunk.lines.subList(leadingContext, trailingContextStart)
    val trimmedAnchorIdx = matchedAnchor + leadingContext
    val postCountInTrimmed = trimmedLines.count { it.kind != DiffLineKind.DELETION }
    val changeStartIdx = trimmedAnchorIdx
    val changeEndIdx = if (postCountInTrimmed > 0) trimmedAnchorIdx + postCountInTrimmed - 1 else trimmedAnchorIdx

    return AnchoredOverlayHunk(
        hunk = hunk,
        anchorIdx = matchedAnchor,
        matchQuality = matchQuality,
        changeStartIdx = changeStartIdx,
        changeEndIdx = changeEndIdx,
        hasPostChanges = postCountInTrimmed > 0,
        trimmedLines = trimmedLines,
        trimmedAnchorIdx = trimmedAnchorIdx,
    )
}

internal fun mergeFullFileWithUnifiedDiff(
    fullText: String,
    rawDiff: String,
    startLineNumber: Int = 1,
): List<FullFileDiffLine> {
    val safeStartLine = startLineNumber.coerceAtLeast(1)
    val fullLines = splitFullFileLines(fullText)
    val parsedHunks = parseOverlayHunks(rawDiff)
    if (parsedHunks.isEmpty()) {
        return List(fullLines.size) { idx ->
            val num = safeStartLine + idx
            FullFileDiffLine(FullFileDiffLineKind.CONTEXT, num, num, fullLines[idx])
        }
    }

    val anchoredCandidates = parsedHunks.mapNotNull { anchorOverlayHunk(it, fullLines, safeStartLine) }
    if (anchoredCandidates.isEmpty()) {
        return List(fullLines.size) { idx ->
            val num = safeStartLine + idx
            FullFileDiffLine(FullFileDiffLineKind.CONTEXT, num, num, fullLines[idx])
        }
    }

    val prioritized = anchoredCandidates.sortedWith(
        compareByDescending<AnchoredOverlayHunk> { it.matchQuality }
            .thenByDescending { it.hunk.order },
    )
    val accepted = mutableListOf<AnchoredOverlayHunk>()
    for (candidate in prioritized) {
        val collides = candidate.hasPostChanges && accepted.any { existing ->
            existing.hasPostChanges &&
                candidate.changeStartIdx <= existing.changeEndIdx &&
                candidate.changeEndIdx >= existing.changeStartIdx
        }
        if (!collides) {
            accepted += candidate
        }
    }
    accepted.sortWith(
        compareBy<AnchoredOverlayHunk> { it.trimmedAnchorIdx }
            .thenBy { it.hunk.order },
    )

    val output = ArrayList<FullFileDiffLine>(fullLines.size + accepted.sumOf { it.trimmedLines.size })
    var fileCursor = 0
    var runningOldLine = if (safeStartLine > 1 && accepted.isNotEmpty()) {
        val first = accepted.first()
        if (first.hunk.headerOldStart > 0) (first.hunk.headerOldStart - first.anchorIdx).coerceAtLeast(1) else safeStartLine
    } else {
        safeStartLine
    }

    for (anchored in accepted) {
        val targetIdx = anchored.trimmedAnchorIdx.coerceIn(fileCursor, fullLines.size)
        while (fileCursor < targetIdx) {
            output += FullFileDiffLine(
                kind = FullFileDiffLineKind.CONTEXT,
                oldLine = runningOldLine++,
                newLine = safeStartLine + fileCursor,
                text = fullLines[fileCursor],
            )
            fileCursor++
        }
        var hunkFileIdx = anchored.trimmedAnchorIdx
        for (dLine in anchored.trimmedLines) {
            when (dLine.kind) {
                DiffLineKind.DELETION -> {
                    if (hunkFileIdx >= fileCursor) {
                        output += FullFileDiffLine(
                            kind = FullFileDiffLineKind.REMOVED,
                            oldLine = runningOldLine++,
                            newLine = null,
                            text = dLine.text,
                        )
                    }
                }
                DiffLineKind.CONTEXT -> {
                    if (hunkFileIdx >= fileCursor && fileCursor < fullLines.size) {
                        output += FullFileDiffLine(
                            kind = FullFileDiffLineKind.CONTEXT,
                            oldLine = runningOldLine++,
                            newLine = safeStartLine + fileCursor,
                            text = fullLines[fileCursor],
                        )
                        fileCursor++
                    }
                    hunkFileIdx++
                }
                DiffLineKind.ADDITION -> {
                    if (hunkFileIdx >= fileCursor && fileCursor < fullLines.size) {
                        output += FullFileDiffLine(
                            kind = FullFileDiffLineKind.ADDED,
                            oldLine = null,
                            newLine = safeStartLine + fileCursor,
                            text = fullLines[fileCursor],
                        )
                        fileCursor++
                    }
                    hunkFileIdx++
                }
            }
        }
    }

    while (fileCursor < fullLines.size) {
        output += FullFileDiffLine(
            kind = FullFileDiffLineKind.CONTEXT,
            oldLine = runningOldLine++,
            newLine = safeStartLine + fileCursor,
            text = fullLines[fileCursor],
        )
        fileCursor++
    }
    return output
}

private fun splitDiffDisplayPath(rawPath: String, fallbackName: String): Triple<String, String, String> {
    val clean = rawPath.trim()
        .removePrefix("a/")
        .removePrefix("b/")
        .removePrefix("file://")
        .trimEnd('/')
    if (clean.isBlank() || clean == "/dev/null") {
        val fallbackClean = fallbackName.trim().substringAfterLast('/').ifBlank { tr("补丁变更", "Patch changes") }
        return Triple(fallbackClean, fallbackClean, "")
    }
    val fileName = clean.substringAfterLast('/').ifBlank { clean }
    val parent = clean.substringBeforeLast('/', "")
    return Triple(clean, fileName, parent)
}

internal fun parseUnifiedDiffDocument(raw: String, fallbackPath: String = ""): ParsedDiffDocument {
    val files = mutableListOf<DiffFileSection>()
    val notes = mutableListOf<String>()

    var currentPath = ""
    var pendingOldPath = ""
    var currentHunks = mutableListOf<ProcessEditHunk>()
    var currentHunkLabel = ""
    var currentHunkLines = mutableListOf<DiffLine>()
    var addedCount = 0
    var removedCount = 0
    var oldLine = 1
    var newLine = 1
    var inHunk = false
    var totalKeptLines = 0

    fun flushHunk() {
        if (currentHunkLines.isNotEmpty()) {
            val label = currentHunkLabel.ifBlank {
                val firstNew = currentHunkLines.firstNotNullOfOrNull { it.newLine } ?: 1
                val firstOld = currentHunkLines.firstNotNullOfOrNull { it.oldLine } ?: firstNew
                "@@ -$firstOld +$firstNew @@"
            }
            currentHunks += ProcessEditHunk(label, currentHunkLines)
            currentHunkLines = mutableListOf()
            currentHunkLabel = ""
        }
        inHunk = false
    }

    fun flushFile() {
        flushHunk()
        if (currentHunks.isNotEmpty()) {
            val resolvedRaw = currentPath.ifBlank { pendingOldPath }.ifBlank { fallbackPath }
            val (cleanPath, fileName, parentDir) = splitDiffDisplayPath(resolvedRaw, fallbackPath)
            val lang = resolveFileCodeLanguage(cleanPath).let { if (it == "diff") "" else it }
            files += DiffFileSection(
                filePath = cleanPath,
                fileName = fileName,
                parentDir = parentDir,
                language = lang,
                addedCount = addedCount,
                removedCount = removedCount,
                hunks = currentHunks,
            )
        }
        currentPath = ""
        pendingOldPath = ""
        currentHunks = mutableListOf()
        addedCount = 0
        removedCount = 0
        oldLine = 1
        newLine = 1
    }

    for (line in raw.lineSequence()) {
        when {
            line.startsWith("diff --git ") -> {
                flushFile()
                val rest = line.removePrefix("diff --git ").trim()
                val bIdx = rest.lastIndexOf(" b/")
                if (bIdx >= 0) {
                    currentPath = rest.substring(bIdx + 3).trim().removeSurrounding("\"")
                    pendingOldPath = rest.substring(0, bIdx).trim().removePrefix("a/").removeSurrounding("\"")
                } else {
                    val parts = rest.split(' ')
                    if (parts.size >= 2) {
                        pendingOldPath = parts[0].removePrefix("a/").removeSurrounding("\"")
                        currentPath = parts.last().removePrefix("b/").removeSurrounding("\"")
                    }
                }
            }
            line.startsWith("*** Update File:") || line.startsWith("*** Add File:") || line.startsWith("*** Delete File:") -> {
                flushFile()
                currentPath = line.substringAfter(':').trim()
            }
            line.startsWith("*** End Patch") || line.startsWith("*** Begin Patch") -> {
                flushFile()
            }
            line.startsWith("--- ") && !inHunk -> {
                val candidate = line.removePrefix("--- ").substringBefore('\t').trim().removePrefix("a/")
                if (candidate != "/dev/null") pendingOldPath = candidate
            }
            line.startsWith("+++ ") -> {
                if (inHunk && currentHunks.isNotEmpty()) {
                    flushFile()
                }
                val candidate = line.removePrefix("+++ ").substringBefore('\t').trim().removePrefix("b/")
                if (candidate != "/dev/null") {
                    currentPath = candidate
                } else if (currentPath.isBlank()) {
                    currentPath = pendingOldPath
                }
                inHunk = false
            }
            line.startsWith("index ") ||
                line.startsWith("Index: ") ||
                line.startsWith("===") ||
                line.startsWith("new file mode") ||
                line.startsWith("deleted file mode") ||
                line.startsWith("old mode") ||
                line.startsWith("new mode") ||
                line.startsWith("similarity index") ||
                line.startsWith("dissimilarity index") ||
                line.startsWith("rename from ") ||
                line.startsWith("rename to ") ||
                line.startsWith("copy from ") ||
                line.startsWith("copy to ") -> {
                if (line.startsWith("rename to ")) {
                    currentPath = line.removePrefix("rename to ").trim()
                }
            }
            line.startsWith("@@") -> {
                flushHunk()
                val m = fullFileHunkHeaderRegex.find(line)
                if (m != null) {
                    oldLine = m.groupValues[1].toIntOrNull() ?: oldLine
                    newLine = m.groupValues[3].toIntOrNull() ?: newLine
                }
                currentHunkLabel = line.trim()
                inHunk = true
            }
            line.startsWith("+") && !line.startsWith("+++ ") -> {
                inHunk = true
                addedCount++
                if (totalKeptLines < MAX_VIEWER_DIFF_LINES) {
                    currentHunkLines += DiffLine(DiffLineKind.ADDITION, null, newLine++, line.substring(1))
                    totalKeptLines++
                }
            }
            line.startsWith("-") && !line.startsWith("--- ") -> {
                inHunk = true
                removedCount++
                if (totalKeptLines < MAX_VIEWER_DIFF_LINES) {
                    currentHunkLines += DiffLine(DiffLineKind.DELETION, oldLine++, null, line.substring(1))
                    totalKeptLines++
                }
            }
            line.startsWith(" ") && inHunk -> {
                if (totalKeptLines < MAX_VIEWER_DIFF_LINES) {
                    currentHunkLines += DiffLine(DiffLineKind.CONTEXT, oldLine++, newLine++, line.substring(1))
                    totalKeptLines++
                }
            }
            line.startsWith("\\ No newline") -> Unit
            line.isBlank() -> {
                if (inHunk) {
                    flushHunk()
                }
            }
            else -> {
                if (inHunk) {
                    flushHunk()
                }
                notes += line.trim()
            }
        }
    }
    flushFile()
    return ParsedDiffDocument(files = files, notes = notes.filter { it.isNotBlank() })
}

private fun formatViewerBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "$safe B"
        safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        else -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
    }
}

private data class PreviewScreenKey(
    val source: String,
    val cwd: String?,
    val kind: FilePreviewKind,
    val hasDiffOverlay: Boolean,
)

@Composable
internal fun FilePreviewDialog(preview: FilePreview, actions: CockpitActions) {
    GuiPageDialog(onDismissRequest = actions::closePreview) { FilePreviewScreen(preview, actions) }
}

@Composable
internal fun FilePreviewScreen(
    preview: FilePreview,
    actions: CockpitActions,
    previewScrollOffset: Int = 0,
    initialShowSource: Boolean = false,
    initialFontBarOpen: Boolean = false,
    initialWrapLines: Boolean? = null,
    initialFontDeltaSp: Int? = null,
) {
    val context = LocalContext.current
    val inherited = LocalMediaContext.current
    val parentContext = MediaContext(preview.sessionId ?: inherited.sessionId, preview.cwd ?: inherited.cwd)
    val scope = rememberCoroutineScope()
    val saveFeedback = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current

    val hasDiffOverlay = !preview.diffOverlay.isNullOrBlank()
    val previewIdentity = PreviewScreenKey(
        source = preview.sourceResource?.source ?: preview.path,
        cwd = preview.cwd,
        kind = preview.kind,
        hasDiffOverlay = hasDiffOverlay,
    )
    val isDiff = remember(preview.kind, preview.sourceResource?.mimeType, preview.sourceResource?.source, preview.path) {
        filePreviewIsDiff(preview)
    }
    val isMarkdown = remember(isDiff, preview.kind, preview.sourceResource?.mimeType, preview.sourceResource?.source, preview.path) {
        !isDiff && filePreviewIsMarkdown(preview)
    }

    var moreOpen by remember(previewIdentity) { mutableStateOf(false) }
    var fontBarOpen by remember(previewIdentity) { mutableStateOf(initialFontBarOpen) }
    var showSource by remember(previewIdentity) { mutableStateOf(initialShowSource || hasDiffOverlay) }
    var fontDeltaSp by remember(context, initialFontDeltaSp) {
        mutableIntStateOf(
            initialFontDeltaSp?.coerceIn(VIEWER_FONT_DELTA_MIN, VIEWER_FONT_DELTA_MAX)
                ?: ViewerFontSizePrefs.readDeltaSp(context),
        )
    }
    var wrapLines by remember(context, initialWrapLines) {
        mutableStateOf(initialWrapLines ?: ViewerFontSizePrefs.readWrapLines(context))
    }
    var opening by remember(preview.sourceResource ?: preview.path) { mutableStateOf(false) }
    var saving by remember(preview.sourceResource) { mutableStateOf(false) }
    var saved by remember(preview.sourceResource) { mutableStateOf(false) }
    var runningDots by remember(previewIdentity) { mutableStateOf(false) }
    val canRunDots = remember(
        preview.loading,
        preview.error,
        preview.truncated,
        preview.kind,
        preview.diffOverlay,
        preview.sourceResource,
        preview.cwd,
        preview.path,
    ) { filePreviewCanRunDots(preview) }

    val isMarkdownRendered = isMarkdown && !showSource
    val isFullFileInlineDiff = !isDiff && hasDiffOverlay && !isMarkdownRendered
    val currentFontSizeSp = viewerFontSizeSp(fontDeltaSp, isMarkdownRendered)
    val title = remember(preview.path) { preview.path.substringAfterLast('/').ifBlank { preview.path } }
    val subtitle = remember(preview.displayPath, title) {
        preview.displayPath.trim().takeIf { it.isNotBlank() && it != title }.orEmpty()
    }
    val focusLineRange = remember(preview.focusLine, preview.focusEndLine) {
        preview.focusLine?.let { start ->
            val end = preview.focusEndLine?.coerceAtLeast(start) ?: start
            start..end
        }
    }

    fun updateFontDelta(next: Int) {
        val clamped = next.coerceIn(VIEWER_FONT_DELTA_MIN, VIEWER_FONT_DELTA_MAX)
        fontDeltaSp = clamped
        ViewerFontSizePrefs.writeDeltaSp(context, clamped)
    }

    fun toggleWrapLines() {
        val next = !wrapLines
        wrapLines = next
        ViewerFontSizePrefs.writeWrapLines(context, next)
    }

    fun openExternal() {
        val source = preview.sourceResource ?: return
        if (opening) return
        opening = true
        scope.launch {
            try {
                actions.openMediaExternally(source.inContext(parentContext))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                saveFeedback.showSnackbar(failure.message?.take(120)?.ifBlank { null } ?: tr("无法打开", "Unable to open"))
            } finally {
                opening = false
            }
        }
    }

    fun saveOriginal() {
        val source = preview.sourceResource ?: return
        if (saving || saved) return
        saving = true
        scope.launch {
            try {
                actions.saveMedia(source.inContext(parentContext))
                saved = true
                saveFeedback.showSnackbar(tr("已保存", "Saved"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                saveFeedback.showSnackbar(failure.message?.take(120)?.ifBlank { null } ?: tr("无法保存", "Failed to save"))
            } finally {
                saving = false
            }
        }
    }

    fun runDotsProgram() {
        if (!canRunDots || runningDots) return
        runningDots = true
        scope.launch {
            try {
                actions.runDotsPreview(preview)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = failure.message?.take(140)?.ifBlank { null } ?: tr("无法运行", "Unable to run")
                val needsRefresh = message.contains("刷新") || message.contains("refresh", ignoreCase = true)
                val result = saveFeedback.showSnackbar(
                    message = message,
                    actionLabel = if (needsRefresh) tr("刷新", "Refresh") else null,
                )
                if (needsRefresh && result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                    actions.retryPreview()
                }
            } finally {
                runningDots = false
            }
        }
    }

    fun copyDocument() {
        val copyingFallbackOverlay = preview.error != null && hasDiffOverlay
        val copySource = if (copyingFallbackOverlay) preview.diffOverlay.orEmpty() else preview.text
        val limit = 262_144
        val truncatedCopy = copySource.length > limit
        val copyEnd = markdownVisibleEnd(copySource, limit)
        val payload = if (copyEnd == copySource.length) copySource else copySource.substring(0, copyEnd)
        val copied = runCatching { clipboard.setText(AnnotatedString(payload)) }.isSuccess
        val feedback = when {
            !copied -> tr("复制失败", "Copy failed")
            truncatedCopy -> tr("内容过长，已复制前 256 KB", "Content truncated; copied first 256 KB")
            copyingFallbackOverlay -> tr("已复制补丁", "Copied patch")
            isDiff && preview.truncated -> tr("已复制已加载补丁", "Copied loaded patch")
            isDiff -> tr("已复制补丁", "Copied patch")
            preview.truncated -> tr("已复制已加载内容", "Copied loaded text")
            else -> tr("已复制全文", "Copied full text")
        }
        scope.launch { saveFeedback.showSnackbar(feedback) }
    }

    BackHandler(enabled = fontBarOpen) {
        fontBarOpen = false
    }

    MediaViewerHost(
        "file:${preview.sessionId}:${preview.sourceResource?.source ?: preview.path}:${preview.cwd}",
        actions,
        parentContext,
    ) {
        val media = preview.media ?: preview.sourceResource?.takeIf { !preview.loading && preview.kind == FilePreviewKind.MEDIA }
        if (media != null) {
            MediaViewerScreen(media.inContext(parentContext), onBack = actions::closePreview)
        } else {
            val colors = MaterialTheme.colorScheme
            val moreAnchor = rememberMorphAnchor()
            val moreElastic = rememberElasticPress()
            Surface(Modifier.fillMaxSize(), color = colors.background) {
                LiquidScaffold(
                    wrapTop = false,
                    wrapBottom = false,
                    edgeToEdgeContent = true,
                    topBar = {
                        DetailPageHeader(
                            title = title,
                            onBack = actions::closePreview,
                            subtitle = subtitle,
                            backLabel = tr("返回来源", "Back"),
                        ) {
                            if (canRunDots) {
                                val runElastic = rememberElasticPress()
                                LiquidGlass(
                                    Modifier
                                        .size(FloatingChromeSize)
                                        .liquidClickable(
                                            enabled = !runningDots,
                                            press = runElastic,
                                            onClick = ::runDotsProgram,
                                        )
                                        .testTag("file-preview-run-dots")
                                        .semantics { contentDescription = tr("运行程序", "Run program") },
                                    cornerRadius = FloatingChromeRadius,
                                    press = runElastic,
                                ) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        MenuIcon(MenuSymbol.PLAY, size = 21.dp)
                                    }
                                }
                            }
                            Box {
                                Box(
                                    Modifier
                                        .morphAnchor(
                                            moreAnchor,
                                            enabled = true,
                                            elastic = moreElastic,
                                            onOpen = {
                                                fontBarOpen = false
                                                moreOpen = true
                                            },
                                        )
                                        .testTag("file-preview-more")
                                        .semantics { contentDescription = tr("更多", "More") },
                                ) {
                                    LiquidGlass(
                                        Modifier.size(FloatingChromeSize),
                                        cornerRadius = FloatingChromeRadius,
                                        press = moreElastic,
                                    ) {
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            MenuIcon(MenuSymbol.MORE, size = 20.dp)
                                        }
                                    }
                                }
                                MorphMenu(
                                    expanded = moreOpen,
                                    onDismiss = { moreOpen = false },
                                    anchor = moreAnchor,
                                    width = 228.dp,
                                    placement = MorphPlacement.End,
                                ) {
                                    val hasCopyableText = !preview.loading && (
                                        (preview.error == null && preview.text.isNotEmpty()) ||
                                            (preview.error != null && hasDiffOverlay)
                                        )
                                    val hasSource = preview.sourceResource != null
                                    if (isMarkdown) {
                                        val toggleLabel = when {
                                            showSource -> tr("渲染预览", "Rendered preview")
                                            hasDiffOverlay -> tr("查看改动", "View changes")
                                            else -> tr("查看源码", "View source")
                                        }
                                        ActionMenuItem(
                                            label = toggleLabel,
                                            icon = if (showSource) MenuSymbol.ARTICLE else MenuSymbol.CODE,
                                            selectionAtStart = true,
                                            onClick = {
                                                moreOpen = false
                                                showSource = !showSource
                                            },
                                        )
                                    }
                                    if (!isMarkdownRendered) {
                                        ActionMenuItem(
                                            label = tr("自动换行", "Wrap lines"),
                                            icon = if (wrapLines) MenuSymbol.WRAP_TEXT else MenuSymbol.NO_WRAP,
                                            badge = if (wrapLines) tr("开", "On") else tr("关", "Off"),
                                            selectionAtStart = true,
                                            onClick = {
                                                moreOpen = false
                                                toggleWrapLines()
                                            },
                                        )
                                    }
                                    ActionMenuItem(
                                        label = tr("字号", "Font size"),
                                        icon = MenuSymbol.FONT_SIZE,
                                        badge = "${currentFontSizeSp}sp",
                                        selectionAtStart = true,
                                        onClick = {
                                            moreOpen = false
                                            fontBarOpen = true
                                        },
                                    )
                                    val copyingFallbackOverlay = preview.error != null && hasDiffOverlay
                                    ActionMenuItem(
                                        label = when {
                                            copyingFallbackOverlay -> tr("复制补丁", "Copy patch")
                                            isDiff && preview.truncated -> tr("复制已加载补丁", "Copy loaded patch")
                                            isDiff -> tr("复制补丁", "Copy patch")
                                            preview.truncated -> tr("复制已加载内容", "Copy loaded text")
                                            else -> tr("复制全文", "Copy all")
                                        },
                                        icon = MenuSymbol.PASTE,
                                        enabled = hasCopyableText,
                                        selectionAtStart = true,
                                        onClick = {
                                            moreOpen = false
                                            copyDocument()
                                        },
                                    )
                                    if (hasSource) {
                                        HorizontalDivider(
                                            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                                            color = colors.outlineVariant.copy(alpha = 0.4f),
                                        )
                                        ActionMenuItem(
                                            label = tr("保存原文件", "Save original file"),
                                            icon = if (saved) MenuSymbol.CHECK else MenuSymbol.DOWNLOAD,
                                            badge = when {
                                                saving -> tr("保存中", "Saving")
                                                saved -> tr("已保存", "Saved")
                                                else -> ""
                                            },
                                            enabled = !saving && !saved,
                                            selectionAtStart = true,
                                            onClick = {
                                                moreOpen = false
                                                saveOriginal()
                                            },
                                        )
                                        ActionMenuItem(
                                            label = tr("用其他应用打开", "Open in another app"),
                                            icon = MenuSymbol.OPEN_EXTERNAL,
                                            enabled = !opening,
                                            selectionAtStart = true,
                                            onClick = {
                                                moreOpen = false
                                                openExternal()
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    },
                    bottomBar = {},
                    overlay = { overlayPadding ->
                        if (fontBarOpen) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .testTag("viewer-font-bar-scrim")
                                    .pointerInput(Unit) {
                                        detectTapGestures { fontBarOpen = false }
                                    },
                            ) {
                                ViewerFontSizeBar(
                                    deltaSp = fontDeltaSp,
                                    onDeltaChange = ::updateFontDelta,
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(
                                            top = overlayPadding.calculateTopPadding() + 4.dp,
                                            start = FloatingChromeHorizontalPadding,
                                            end = FloatingChromeHorizontalPadding,
                                        ),
                                )
                            }
                        }
                    },
                ) { padding ->
                    val layoutDirection = LocalLayoutDirection.current
                    val lazyContentPadding = remember(padding, layoutDirection) {
                        PaddingValues(
                            start = padding.calculateStartPadding(layoutDirection),
                            top = padding.calculateTopPadding() + 6.dp,
                            end = padding.calculateEndPadding(layoutDirection),
                            bottom = padding.calculateBottomPadding() + 24.dp,
                        )
                    }
                    val diffContentPadding = remember(padding, layoutDirection) {
                        PaddingValues(
                            start = padding.calculateStartPadding(layoutDirection),
                            top = padding.calculateTopPadding(),
                            end = padding.calculateEndPadding(layoutDirection),
                            bottom = padding.calculateBottomPadding() + 24.dp,
                        )
                    }
                    val markdownContentPadding = remember(padding, layoutDirection) {
                        PaddingValues(
                            start = padding.calculateStartPadding(layoutDirection) + 16.dp,
                            top = padding.calculateTopPadding(),
                            end = padding.calculateEndPadding(layoutDirection) + 16.dp,
                            bottom = padding.calculateBottomPadding() + 16.dp,
                        )
                    }
                    val topBanner: (@Composable () -> Unit)? = if (preview.truncated && !preview.loading && preview.error == null) {
                        {
                            ViewerTruncatedBanner(
                                text = preview.text,
                                totalBytes = preview.totalBytes,
                                startLineNumber = preview.startLineNumber,
                                focusLineUnloaded = preview.focusLineUnloaded,
                                canOpenExternal = preview.sourceResource != null && !opening,
                                onOpenExternal = ::openExternal,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    } else {
                        null
                    }
                    val resolvedLanguage = remember(preview.languageHint, preview.displayPath, preview.path, preview.text) {
                        preview.languageHint.takeIf { it.isNotBlank() }
                            ?: resolveFileCodeLanguage(preview.displayPath.ifBlank { preview.path }, preview.text)
                    }
                    key(previewIdentity) {
                        Box(Modifier.fillMaxSize()) {
                            when {
                                preview.loading -> {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .testTag("file-preview-scroll")
                                            .padding(padding),
                                    ) {
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 24.dp),
                                        ) {
                                            LinearProgressIndicator(Modifier.fillMaxWidth())
                                        }
                                    }
                                }
                                preview.error != null && hasDiffOverlay -> {
                                    LazyDiffDocumentView(
                                        rawDiff = preview.diffOverlay!!,
                                        fallbackPath = preview.displayPath.ifBlank { preview.path },
                                        contentPadding = diffContentPadding,
                                        fontSizeSp = currentFontSizeSp,
                                        wrapLines = wrapLines,
                                        focusLineRange = focusLineRange,
                                        scrollKey = previewIdentity,
                                        topBanner = {
                                            ViewerErrorState(
                                                error = preview.error,
                                                canOpenExternal = preview.sourceResource != null && !opening,
                                                onRetry = actions::retryPreview,
                                                onOpenExternal = ::openExternal,
                                                modifier = Modifier.padding(horizontal = 16.dp),
                                            )
                                        },
                                    )
                                }
                                preview.error != null -> {
                                    Column(
                                        Modifier
                                            .fillMaxSize()
                                            .verticalScroll(rememberScrollState(previewScrollOffset))
                                            .testTag("file-preview-scroll")
                                            .padding(padding),
                                    ) {
                                        ViewerErrorState(
                                            error = preview.error,
                                            canOpenExternal = preview.sourceResource != null && !opening,
                                            onRetry = actions::retryPreview,
                                            onOpenExternal = ::openExternal,
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                        )
                                    }
                                }
                                preview.kind == FilePreviewKind.MEDIA -> {
                                    Column(
                                        Modifier
                                            .fillMaxSize()
                                            .verticalScroll(rememberScrollState(previewScrollOffset))
                                            .testTag("file-preview-scroll")
                                            .padding(padding),
                                    ) {
                                        ViewerErrorState(
                                            error = tr("此文件不支持直接文本预览。", "Text preview is not supported for this file."),
                                            canOpenExternal = preview.sourceResource != null && !opening,
                                            onRetry = actions::retryPreview,
                                            onOpenExternal = ::openExternal,
                                            showRetry = false,
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                        )
                                    }
                                }
                                isFullFileInlineDiff -> {
                                    FullFileInlineDiffView(
                                        fullText = preview.text,
                                        rawDiff = preview.diffOverlay!!,
                                        language = resolvedLanguage,
                                        contentPadding = lazyContentPadding,
                                        topBanner = topBanner,
                                        scrollKey = previewIdentity,
                                        fontSizeSp = currentFontSizeSp,
                                        wrapLines = wrapLines,
                                        startLineNumber = preview.startLineNumber.coerceAtLeast(1),
                                        focusLineRange = focusLineRange,
                                    )
                                }
                                preview.text.isEmpty() -> {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .testTag("file-preview-scroll")
                                            .padding(padding),
                                        contentAlignment = Alignment.TopCenter,
                                    ) {
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 32.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                if (isDiff) tr("没有可显示的差异。", "No diff to display.") else tr("文件为空。", "File is empty."),
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = viewerMutedPivot,
                                            )
                                        }
                                    }
                                }
                                isDiff -> {
                                    LazyDiffDocumentView(
                                        rawDiff = preview.text,
                                        fallbackPath = preview.displayPath.ifBlank { preview.path },
                                        contentPadding = diffContentPadding,
                                        fontSizeSp = currentFontSizeSp,
                                        wrapLines = wrapLines,
                                        focusLineRange = focusLineRange,
                                        scrollKey = previewIdentity,
                                        topBanner = topBanner,
                                    )
                                }
                                isMarkdownRendered -> {
                                    val density = LocalDensity.current
                                    val outerTypography = MaterialTheme.typography
                                    val mdScale = (VIEWER_MARKDOWN_BASE_SP + fontDeltaSp) / VIEWER_MARKDOWN_BASE_SP.toFloat()
                                    val markdownListState = rememberLazyListState(
                                        initialFirstVisibleItemIndex = 0,
                                        initialFirstVisibleItemScrollOffset = previewScrollOffset.coerceAtLeast(0),
                                    )
                                    val markdownTopBanner: (@Composable () -> Unit)? = if (preview.truncated && !preview.loading && preview.error == null) {
                                        {
                                            CompositionLocalProvider(LocalDensity provides density) {
                                                MaterialTheme(typography = outerTypography) {
                                                    ViewerTruncatedBanner(
                                                        text = preview.text,
                                                        totalBytes = preview.totalBytes,
                                                        startLineNumber = preview.startLineNumber,
                                                        focusLineUnloaded = preview.focusLineUnloaded,
                                                        canOpenExternal = preview.sourceResource != null && !opening,
                                                        onOpenExternal = ::openExternal,
                                                        modifier = Modifier.padding(vertical = 6.dp),
                                                    )
                                                }
                                            }
                                        }
                                    } else {
                                        null
                                    }
                                    CompositionLocalProvider(
                                        LocalDensity provides Density(density.density, density.fontScale * mdScale),
                                    ) {
                                        ConversationTypography {
                                            LazyNativeMarkdown(
                                                source = preview.text,
                                                onFileLink = actions::previewFile,
                                                modifier = Modifier.testTag("file-preview-scroll"),
                                                listState = markdownListState,
                                                contentPadding = markdownContentPadding,
                                                identity = previewIdentity,
                                                header = markdownTopBanner,
                                            )
                                        }
                                    }
                                }
                                else -> {
                                    LazyCodeFileViewer(
                                        code = preview.text,
                                        language = resolvedLanguage,
                                        contentPadding = lazyContentPadding,
                                        topBanner = topBanner,
                                        scrollKey = previewIdentity,
                                        fontSizeSp = currentFontSizeSp,
                                        wrapLines = wrapLines,
                                        startLineNumber = preview.startLineNumber.coerceAtLeast(1),
                                        focusLineRange = focusLineRange,
                                    )
                                }
                            }
                            SnackbarHost(
                                saveFeedback,
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(padding)
                                    .padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ViewerFontSizeBar(
    deltaSp: Int,
    onDeltaChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    var activeDelta by remember { mutableIntStateOf(deltaSp) }
    SideEffect { activeDelta = deltaSp }
    val latestOnDeltaChange by rememberUpdatedState(onDeltaChange)

    fun applyDelta(target: Int) {
        val clamped = target.coerceIn(VIEWER_FONT_DELTA_MIN, VIEWER_FONT_DELTA_MAX)
        if (clamped != activeDelta) {
            activeDelta = clamped
            triggerViewerFontHaptic(haptic, clamped)
            latestOnDeltaChange(clamped)
        }
    }

    LiquidGlass(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 460.dp)
            .testTag("viewer-font-size-bar")
            .blockHorizontalPageSwipe()
            .pointerInput(Unit) { detectTapGestures {} },
        cornerRadius = 28.dp,
        style = PrismGlassStyle.dock(colors),
        shadow = GlassShadow.Dock,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Slider(
                value = deltaSp.toFloat(),
                onValueChange = { raw -> applyDelta(raw.roundToInt()) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("viewer-font-slider")
                    .semantics {
                        contentDescription = tr("字号滑块", "Font size slider")
                    },
                valueRange = VIEWER_FONT_DELTA_MIN.toFloat()..VIEWER_FONT_DELTA_MAX.toFloat(),
                steps = VIEWER_FONT_STEP_COUNT - 1,
            )
        }
    }
}

@Composable
private fun ViewerTruncatedBanner(
    text: String,
    totalBytes: Long?,
    startLineNumber: Int,
    focusLineUnloaded: Boolean,
    canOpenExternal: Boolean,
    onOpenExternal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val loadedBytes = remember(text) { text.toByteArray(Charsets.UTF_8).size.toLong() }
    val borderColor = nativeDetailTopBarBorderColor(colors)
    val bgColor = if (dark) Color(0xFF1A1A19) else Color(0xFFF9F9F7)
    val accent = if (dark) viewerAccentBlueDark else viewerAccentBlue
    val baseSummary = when {
        totalBytes != null && totalBytes > 0L && startLineNumber > 1 -> tr(
            "已加载第 ${startLineNumber} 行附近（${formatViewerBytes(loadedBytes)} / ${formatViewerBytes(totalBytes)}）",
            "Loaded around line $startLineNumber (${formatViewerBytes(loadedBytes)} / ${formatViewerBytes(totalBytes)})",
        )
        totalBytes != null && totalBytes > 0L -> tr(
            "仅预览前 ${formatViewerBytes(loadedBytes)} / 共 ${formatViewerBytes(totalBytes)}",
            "Showing ${formatViewerBytes(loadedBytes)} of ${formatViewerBytes(totalBytes)}",
        )
        else -> tr("文件较大，仅加载部分内容", "Large file; showing partial content")
    }
    val summary = if (focusLineUnloaded) {
        "$baseSummary · ${tr("目标行未加载", "Target line not loaded")}"
    } else {
        baseSummary
    }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("viewer-truncated-banner"),
        shape = RoundedCornerShape(10.dp),
        color = bgColor,
        border = androidx.compose.foundation.BorderStroke(0.5.dp, borderColor),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = summary,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                color = nativeDetailTopBarSubtitleColor(colors),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (canOpenExternal) {
                TextButton(
                    onClick = onOpenExternal,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) {
                    Text(
                        tr("用其他应用打开", "Open in another app"),
                        style = MaterialTheme.typography.labelMedium,
                        color = accent,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewerErrorState(
    error: String,
    canOpenExternal: Boolean,
    onRetry: () -> Unit,
    onOpenExternal: () -> Unit,
    showRetry: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val cardBg = if (dark) Color(0xFF1A1A19) else Color(0xFFFFFFFF)
    val borderColor = nativeDetailTopBarBorderColor(colors)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
            .testTag("viewer-error-state"),
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        border = androidx.compose.foundation.BorderStroke(0.5.dp, borderColor),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides viewerErrorRed) {
                    MenuIcon(MenuSymbol.WARNING, size = 20.dp)
                }
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurface,
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showRetry) {
                    Button(
                        onClick = onRetry,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFC6613F),
                            contentColor = Color.White,
                        ),
                    ) {
                        Text(tr("重试", "Retry"))
                    }
                }
                if (canOpenExternal) {
                    OutlinedButton(onClick = onOpenExternal) {
                        Text(tr("用其他应用打开", "Open in another app"))
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberViewerCodeTextStyle(fontSizeSp: Int): TextStyle {
    val colors = MaterialTheme.colorScheme
    val termFont = terminalFont()
    return remember(colors.onSurface, termFont, fontSizeSp) {
        terminalTextStyle(
            base = TextStyle(
                color = colors.onSurface,
                fontSize = fontSizeSp.sp,
                lineHeight = codeLineHeightSp(fontSizeSp),
                letterSpacing = 0.sp,
                platformStyle = PlatformTextStyle(includeFontPadding = false),
                lineHeightStyle = LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.None,
                ),
            ),
            fontFamily = termFont,
        )
    }
}

@Composable
private fun rememberChunkHighlightedCode(
    chunkText: String,
    language: String,
    dark: Boolean,
): AnnotatedString {
    val normalized = remember(language) { normalizeCodeLanguage(language) }
    val palette = codePalette(dark)
    val plain = remember(chunkText, normalized) { isPlainCodeLanguage(chunkText, normalized) }
    if (plain || chunkText.isEmpty()) {
        return remember(chunkText) { AnnotatedString(chunkText) }
    }
    val immediate = remember(chunkText, normalized, dark) {
        val cached = cachedCodeTokenIndex(chunkText, normalized)
        when {
            cached != null -> cached.slice(chunkText, 0, chunkText.length, palette)
            chunkText.length <= VIEWER_CHUNK_IMMEDIATE_HIGHLIGHT_LIMIT ->
                codeTokenIndex(chunkText, normalized).slice(chunkText, 0, chunkText.length, palette)
            else -> null
        }
    }
    if (immediate != null) return immediate
    var asyncHighlighted by remember(chunkText, normalized, dark) { mutableStateOf<AnnotatedString?>(null) }
    LaunchedEffect(chunkText, normalized, dark) {
        asyncHighlighted = withContext(Dispatchers.Default) {
            val ctx = coroutineContext
            codeTokenIndex(chunkText, normalized) { ctx.ensureActive() }
                .slice(chunkText, 0, chunkText.length, palette)
        }
    }
    return asyncHighlighted ?: remember(chunkText) { AnnotatedString(chunkText) }
}

private fun plainDiffChunkAnnotated(lines: List<DiffLine>): AnnotatedString {
    val sb = StringBuilder()
    lines.forEachIndexed { idx, line ->
        if (idx > 0) sb.append('\n')
        val prefix = when (line.kind) {
            DiffLineKind.ADDITION -> "+ "
            DiffLineKind.DELETION -> "- "
            DiffLineKind.CONTEXT -> "  "
        }
        sb.append(prefix).append(line.text)
    }
    return AnnotatedString(sb.toString())
}

@Composable
private fun rememberChunkHighlightedDiff(
    chunkLines: List<DiffLine>,
    language: String,
    dark: Boolean,
): AnnotatedString {
    val normalized = remember(language) { normalizeCodeLanguage(language) }
    val palette = codePalette(dark)
    val totalChars = remember(chunkLines) { chunkLines.sumOf { it.text.length + 3 } }
    val immediate = remember(chunkLines, normalized, dark) {
        val cached = cachedDiffTokenIndex(chunkLines, normalized)
        when {
            cached != null -> cached.sliceLines(0, chunkLines.size, palette)
            totalChars <= VIEWER_CHUNK_IMMEDIATE_HIGHLIGHT_LIMIT ->
                diffTokenIndex(chunkLines, normalized).sliceLines(0, chunkLines.size, palette)
            else -> null
        }
    }
    if (immediate != null) return immediate
    var asyncHighlighted by remember(chunkLines, normalized, dark) { mutableStateOf<AnnotatedString?>(null) }
    LaunchedEffect(chunkLines, normalized, dark) {
        asyncHighlighted = withContext(Dispatchers.Default) {
            val ctx = coroutineContext
            diffTokenIndex(chunkLines, normalized) { ctx.ensureActive() }
                .sliceLines(0, chunkLines.size, palette)
        }
    }
    return asyncHighlighted ?: remember(chunkLines) { plainDiffChunkAnnotated(chunkLines) }
}

private fun buildLazyCodeChunks(
    lineTable: CodeLineTable,
    chunkLines: Int = VIEWER_LAZY_CHUNK_LINES,
    splitLongLines: Boolean = false,
): List<CodeChunk> {
    val lineCount = lineTable.lineCount
    if (lineCount <= 0) return emptyList()
    val chunks = ArrayList<CodeChunk>((lineCount + chunkLines - 1) / chunkLines)
    val code = lineTable.code
    var lineIdx = 0
    var chunkIndex = 0
    while (lineIdx < lineCount) {
        val firstStart = lineTable.lineStarts[lineIdx]
        val firstEnd = lineTable.lineEnds[lineIdx]
        val firstLen = firstEnd - firstStart
        if (splitLongLines && firstLen > CODE_CHUNK_MAX_CHARS) {
            var pos = firstStart
            while (pos < firstEnd) {
                var split = (pos + CODE_CHUNK_MAX_CHARS).coerceAtMost(firstEnd)
                if (split in (pos + 1) until firstEnd &&
                    Character.isHighSurrogate(code[split - 1]) &&
                    Character.isLowSurrogate(code[split])
                ) {
                    split--
                }
                if (split <= pos) split = (pos + 1).coerceAtMost(firstEnd)
                chunks += CodeChunk(
                    index = chunkIndex++,
                    startLine = lineIdx,
                    endLineExclusive = lineIdx + 1,
                    startChar = pos,
                    endChar = split,
                )
                pos = split
            }
            lineIdx++
            continue
        }
        var endLine = lineIdx + 1
        var chars = firstLen + 1
        while (endLine < lineCount && endLine - lineIdx < chunkLines) {
            val nextLen = lineTable.lineEnds[endLine] - lineTable.lineStarts[endLine] + 1
            if (chars + nextLen > CODE_CHUNK_MAX_CHARS) break
            chars += nextLen
            endLine++
        }
        chunks += CodeChunk(
            index = chunkIndex++,
            startLine = lineIdx,
            endLineExclusive = endLine,
            startChar = firstStart,
            endChar = lineTable.lineEnds[endLine - 1],
        )
        lineIdx = endLine
    }
    return chunks
}

private fun findChunkIndexForLine(chunks: List<CodeChunk>, targetLineIndex: Int): Int {
    if (chunks.isEmpty()) return 0
    var lo = 0
    var hi = chunks.lastIndex
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val chunk = chunks[mid]
        when {
            targetLineIndex < chunk.startLine -> hi = mid - 1
            targetLineIndex >= chunk.endLineExclusive -> lo = mid + 1
            else -> {
                var first = mid
                while (first > 0 && chunks[first - 1].startLine == chunk.startLine) first--
                return first
            }
        }
    }
    return lo.coerceIn(0, chunks.lastIndex)
}

@Composable
private fun LazyCodeFileViewer(
    code: String,
    language: String,
    contentPadding: PaddingValues,
    topBanner: (@Composable () -> Unit)?,
    scrollKey: Any,
    fontSizeSp: Int,
    wrapLines: Boolean,
    startLineNumber: Int,
    focusLineRange: IntRange?,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = codePaletteDark(colors)
    val density = LocalDensity.current
    val safeStartLine = startLineNumber.coerceAtLeast(1)
    val lineTable = remember(code) { buildCodeLineTable(code) }
    val chunks = remember(lineTable, wrapLines) {
        buildLazyCodeChunks(lineTable, chunkLines = VIEWER_LAZY_CHUNK_LINES, splitLongLines = wrapLines)
    }
    val maxLineNumber = safeStartLine + (lineTable.lineCount - 1).coerceAtLeast(0)
    val gutterWidth = remember(maxLineNumber, fontSizeSp) { codeGutterWidthDp(maxLineNumber, fontSizeSp) }
    val dividerDp = 0.5.dp
    val borderColor = nativeDetailTopBarBorderColor(colors)
    val focusHighlightColor = codeFocusHighlightColor(colors)
    val focusBarColor = codeFocusBarColor(colors)
    val codeStyle = rememberViewerCodeTextStyle(fontSizeSp)
    val gutterTextStyle = remember(codeStyle, dark, fontSizeSp) {
        codeStyle.copy(
            fontSize = codeGutterFontSizeSp(fontSizeSp),
            fontFeatureSettings = "tnum",
            color = viewerMutedPivot.copy(alpha = if (dark) 0.85f else 0.78f),
        )
    }
    val focusGutterStyle = remember(gutterTextStyle, focusBarColor) {
        gutterTextStyle.copy(color = focusBarColor)
    }
    val metrics = rememberCodeTextMetrics(codeStyle)
    val gutterMeasurer = rememberTextMeasurer(cacheSize = 256)
    val lazyListState = key(scrollKey) { rememberLazyListState() }
    val sharedHScroll = key(scrollKey) { rememberScrollState() }
    val widestEstimatedPx = if (!wrapLines) rememberWidestLineWidthPx(lineTable, codeStyle) else 0
    var widestMeasuredPx by remember(code, fontSizeSp) { mutableIntStateOf(widestEstimatedPx) }
    SideEffect {
        if (widestEstimatedPx > widestMeasuredPx) {
            widestMeasuredPx = widestEstimatedPx
        }
    }
    val headerCount = if (topBanner != null) 1 else 0
    var didAutoScroll by remember(scrollKey, focusLineRange, safeStartLine) { mutableStateOf(false) }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .testTag("code-file-viewer"),
    ) {
        val viewportWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 393.dp.roundToPx() }
        val viewportHeightPx = if (constraints.hasBoundedHeight) constraints.maxHeight.toFloat() else with(density) { 640.dp.toPx() }
        val topInsetPx = with(density) { contentPadding.calculateTopPadding().toPx() }
        val gutterWidthPx = with(density) { gutterWidth.roundToPx() }
        val dividerPx = with(density) { dividerDp.roundToPx().coerceAtLeast(1) }
        val codeStartPadPx = with(density) { 8.dp.roundToPx() }
        val codeEndPadPx = with(density) { 10.dp.roundToPx() }
        val codeAreaWidthPx = (viewportWidthPx - gutterWidthPx - dividerPx).coerceAtLeast(1)
        val sharedContentWidthPx = clampSafeLayoutWidthPx(
            maxOf(codeAreaWidthPx, widestMeasuredPx + codeStartPadPx + codeEndPadPx),
        )
        val sharedContentWidthDp = with(density) { sharedContentWidthPx.toDp() }

        LaunchedEffect(scrollKey, focusLineRange, safeStartLine, wrapLines, viewportHeightPx, chunks.size) {
            if (didAutoScroll || focusLineRange == null || chunks.isEmpty() || viewportHeightPx <= 1f) return@LaunchedEffect
            val targetLineIdx = (focusLineRange.first - safeStartLine).coerceIn(0, (lineTable.lineCount - 1).coerceAtLeast(0))
            val visibleReadingHeightPx = (viewportHeightPx - topInsetPx).coerceAtLeast(1f)
            val linesAbove = ((visibleReadingHeightPx / 3f) / metrics.lineStepPx.coerceAtLeast(1)).toInt().coerceAtLeast(0)
            val topLineIdx = (targetLineIdx - linesAbove).coerceAtLeast(0)
            val topChunkIdx = findChunkIndexForLine(chunks, topLineIdx)
            val topChunk = chunks[topChunkIdx]
            val scrollOffsetPx = ((topLineIdx - topChunk.startLine).coerceAtLeast(0) * metrics.lineStepPx).coerceAtLeast(0)
            lazyListState.scrollToItem(
                index = headerCount + topChunkIdx,
                scrollOffset = scrollOffsetPx,
            )
            didAutoScroll = true
        }

        ConditionalLumaSelectionContainer(Modifier.fillMaxSize(), allowSelectAll = false) {
            LazyColumn(
                state = lazyListState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("file-preview-scroll"),
                contentPadding = contentPadding,
            ) {
                if (topBanner != null) {
                    item(key = "viewer-top-banner") {
                        DisableSelection {
                            topBanner()
                        }
                    }
                }
                items(
                    count = chunks.size,
                    key = { idx -> "code-chunk-${chunks[idx].index}" },
                ) { chunkPos ->
                    val chunk = chunks[chunkPos]
                    val chunkText = remember(code, chunk.startChar, chunk.endChar) {
                        if (chunk.startChar >= chunk.endChar) "" else code.substring(chunk.startChar, chunk.endChar)
                    }
                    val annotated = rememberChunkHighlightedCode(chunkText, language, dark)
                    val chunkLayoutState = remember(chunk.index, chunkText, fontSizeSp, wrapLines) {
                        mutableStateOf<TextLayoutResult?>(null)
                    }
                    val expectedHeightPx = expectedNoWrapChunkHeightPx(chunk.lineCount, metrics)
                    var chunkHeightPx by remember(chunk.index, chunkText, fontSizeSp, wrapLines) {
                        mutableIntStateOf(expectedHeightPx)
                    }
                    val chunkHeightDp = with(density) { clampSafeLayoutHeightPx(chunkHeightPx).toDp() }

                    Row(Modifier.fillMaxWidth()) {
                        Spacer(
                            Modifier
                                .width(gutterWidth + dividerDp)
                                .height(chunkHeightDp)
                                .drawBehind {
                                    val gutterW = gutterWidth.toPx()
                                    val divW = dividerDp.toPx().coerceAtLeast(1f)
                                    val startPad = 4.dp.toPx()
                                    val endPad = 5.dp.toPx()
                                    val barW = 2.dp.toPx()
                                    val fallbackH = metrics.lineStepPx.toFloat()
                                    val layout = chunkLayoutState.value
                                    val hasLayout = layout != null && layout.lineCount > 0
                                    val chunkLen = (chunk.endChar - chunk.startChar).coerceAtLeast(0)
                                    for (g in chunk.startLine until chunk.endLineExclusive) {
                                        val localIdx = g - chunk.startLine
                                        val focused = focusLineRange != null && (safeStartLine + g) in focusLineRange
                                        val isLineStartSlice = chunk.startChar <= lineTable.lineStarts[g]
                                        val top: Float
                                        val bottom: Float
                                        val baselineY: Float?
                                        if (wrapLines && hasLayout) {
                                            val localStart = (lineTable.lineStarts[g] - chunk.startChar).coerceIn(0, chunkLen)
                                            val localEndRaw = (lineTable.lineEnds[g] - chunk.startChar).coerceIn(localStart, chunkLen)
                                            val localEnd = if (localEndRaw > localStart) localEndRaw - 1 else localStart
                                            val firstVL = layout!!.getLineForOffset(localStart).coerceIn(0, layout.lineCount - 1)
                                            val lastVL = layout.getLineForOffset(localEnd).coerceIn(firstVL, layout.lineCount - 1)
                                            top = layout.getLineTop(firstVL)
                                            bottom = layout.getLineBottom(lastVL)
                                            baselineY = layout.getLineBaseline(firstVL)
                                        } else if (hasLayout && localIdx < layout!!.lineCount) {
                                            top = layout.getLineTop(localIdx)
                                            bottom = layout.getLineBottom(localIdx)
                                            baselineY = layout.getLineBaseline(localIdx)
                                        } else {
                                            top = localIdx * fallbackH
                                            bottom = top + fallbackH
                                            baselineY = null
                                        }
                                        if (focused) {
                                            val rowH = (bottom - top).coerceAtLeast(1f)
                                            drawRect(focusHighlightColor, Offset(0f, top), Size(gutterW, rowH))
                                            drawRect(focusBarColor, Offset(0f, top), Size(barW, rowH))
                                        }
                                        if (!isLineStartSlice) continue
                                        val label = (safeStartLine + g).toString()
                                        val m = gutterMeasurer.measure(
                                            label,
                                            style = if (focused) focusGutterStyle else gutterTextStyle,
                                            softWrap = false,
                                            maxLines = 1,
                                        )
                                        val x = (gutterW - endPad - m.size.width).coerceAtLeast(startPad)
                                        val y = if (baselineY != null) {
                                            baselineY - m.firstBaseline
                                        } else {
                                            top + (fallbackH - m.size.height) / 2f
                                        }
                                        drawText(m, topLeft = Offset(x, y))
                                    }
                                    drawRect(borderColor, Offset(gutterW, 0f), Size(divW, size.height))
                                },
                        )
                        val focusBgModifier = if (focusLineRange != null) {
                            Modifier.drawBehind {
                                val fallbackH = metrics.lineStepPx.toFloat()
                                val layout = chunkLayoutState.value
                                val hasLayout = layout != null && layout.lineCount > 0
                                val chunkLen = (chunk.endChar - chunk.startChar).coerceAtLeast(0)
                                for (g in chunk.startLine until chunk.endLineExclusive) {
                                    if ((safeStartLine + g) !in focusLineRange) continue
                                    val localIdx = g - chunk.startLine
                                    val top: Float
                                    val bottom: Float
                                    if (wrapLines && hasLayout) {
                                        val localStart = (lineTable.lineStarts[g] - chunk.startChar).coerceIn(0, chunkLen)
                                        val localEndRaw = (lineTable.lineEnds[g] - chunk.startChar).coerceIn(localStart, chunkLen)
                                        val localEnd = if (localEndRaw > localStart) localEndRaw - 1 else localStart
                                        val firstVL = layout!!.getLineForOffset(localStart).coerceIn(0, layout.lineCount - 1)
                                        val lastVL = layout.getLineForOffset(localEnd).coerceIn(firstVL, layout.lineCount - 1)
                                        top = layout.getLineTop(firstVL)
                                        bottom = layout.getLineBottom(lastVL)
                                    } else if (hasLayout && localIdx < layout!!.lineCount) {
                                        top = layout.getLineTop(localIdx)
                                        bottom = layout.getLineBottom(localIdx)
                                    } else {
                                        top = localIdx * fallbackH
                                        bottom = top + fallbackH
                                    }
                                    drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, (bottom - top).coerceAtLeast(1f)))
                                }
                            }
                        } else {
                            Modifier
                        }
                        if (wrapLines) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .then(focusBgModifier)
                                    .padding(start = 8.dp, end = 10.dp),
                            ) {
                                Text(
                                    text = annotated,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontFamily = codeStyle.fontFamily,
                                    style = codeStyle,
                                    softWrap = true,
                                    onTextLayout = { layout ->
                                        chunkLayoutState.value = layout
                                        if (layout.size.height != chunkHeightPx) {
                                            chunkHeightPx = layout.size.height
                                        }
                                    },
                                )
                            }
                        } else {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .horizontalScroll(sharedHScroll, overscrollEffect = null),
                            ) {
                                Box(
                                    Modifier
                                        .width(sharedContentWidthDp)
                                        .then(focusBgModifier)
                                        .padding(start = 8.dp, end = 10.dp),
                                ) {
                                    Text(
                                        text = annotated,
                                        fontFamily = codeStyle.fontFamily,
                                        style = codeStyle,
                                        softWrap = false,
                                        onTextLayout = { layout ->
                                            chunkLayoutState.value = layout
                                            if (layout.size.height != chunkHeightPx) {
                                                chunkHeightPx = layout.size.height
                                            }
                                            if (layout.size.width > widestMeasuredPx) {
                                                widestMeasuredPx = layout.size.width
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private data class FullFileDiffChunk(
    val index: Int,
    val startLine: Int,
    val endLineExclusive: Int,
    val text: String,
    val lineStarts: IntArray,
    val lineEnds: IntArray,
)

private fun buildFullFileDiffChunks(
    lines: List<FullFileDiffLine>,
    chunkLines: Int = VIEWER_LAZY_CHUNK_LINES,
): List<FullFileDiffChunk> {
    if (lines.isEmpty()) return emptyList()
    val chunks = ArrayList<FullFileDiffChunk>((lines.size + chunkLines - 1) / chunkLines)
    var idx = 0
    var chunkIndex = 0
    while (idx < lines.size) {
        var end = idx + 1
        var chars = lines[idx].text.length + 1
        while (end < lines.size && end - idx < chunkLines) {
            val nextChars = lines[end].text.length + 1
            if (chars + nextChars > CODE_CHUNK_MAX_CHARS) break
            chars += nextChars
            end++
        }
        val count = end - idx
        val starts = IntArray(count)
        val ends = IntArray(count)
        val sb = StringBuilder(chars)
        for (local in 0 until count) {
            if (local > 0) sb.append('\n')
            starts[local] = sb.length
            sb.append(lines[idx + local].text)
            ends[local] = sb.length
        }
        chunks += FullFileDiffChunk(
            index = chunkIndex++,
            startLine = idx,
            endLineExclusive = end,
            text = sb.toString(),
            lineStarts = starts,
            lineEnds = ends,
        )
        idx = end
    }
    return chunks
}

@Composable
private fun rememberFullFileDiffWidestWidthPx(
    lines: List<FullFileDiffLine>,
    style: TextStyle,
): Int {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val widestIndices = remember(lines) {
        var widest1 = -1
        var cols1 = -1
        var widest2 = -1
        var cols2 = -1
        for (i in lines.indices) {
            val t = lines[i].text
            val cols = estimateVisualColumns(t, 0, t.length)
            if (cols > cols1) {
                cols2 = cols1
                widest2 = widest1
                cols1 = cols
                widest1 = i
            } else if (cols > cols2) {
                cols2 = cols
                widest2 = i
            }
        }
        packInts(widest1, widest2)
    }
    return remember(lines, widestIndices, style, density, layoutDirection, fontFamilyResolver) {
        val widest1 = unpackInt1(widestIndices)
        val widest2 = unpackInt2(widestIndices)
        val measurer = TextMeasurer(fontFamilyResolver, density, layoutDirection, cacheSize = 4)
        var maxWidth = 0
        if (widest1 in lines.indices) {
            maxWidth = maxOf(maxWidth, measurer.measure(lines[widest1].text, style = style, softWrap = false, maxLines = 1).size.width)
        }
        if (widest2 in lines.indices && widest2 != widest1) {
            maxWidth = maxOf(maxWidth, measurer.measure(lines[widest2].text, style = style, softWrap = false, maxLines = 1).size.width)
        }
        maxWidth
    }
}

@Composable
internal fun FullFileInlineDiffView(
    fullText: String,
    rawDiff: String,
    language: String,
    contentPadding: PaddingValues,
    topBanner: (@Composable () -> Unit)?,
    scrollKey: Any,
    fontSizeSp: Int = VIEWER_CODE_BASE_SP,
    wrapLines: Boolean = false,
    startLineNumber: Int = 1,
    focusLineRange: IntRange? = null,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val dark = codePaletteDark(colors)
    val diffPalette = codePalette(dark)
    val density = LocalDensity.current
    val inspection = LocalInspectionMode.current
    val safeStartLine = startLineNumber.coerceAtLeast(1)
    val immediateMerged = remember(fullText, rawDiff, safeStartLine, inspection) {
        if (inspection || fullText.length + rawDiff.length <= FULL_FILE_MERGE_SYNC_CHAR_LIMIT) {
            mergeFullFileWithUnifiedDiff(fullText, rawDiff, safeStartLine)
        } else {
            null
        }
    }
    val mergedLinesOrNull by produceState<List<FullFileDiffLine>?>(
        initialValue = immediateMerged,
        fullText,
        rawDiff,
        safeStartLine,
        immediateMerged,
    ) {
        if (immediateMerged != null) {
            value = immediateMerged
            return@produceState
        }
        value = null
        value = withContext(Dispatchers.Default) {
            mergeFullFileWithUnifiedDiff(fullText, rawDiff, safeStartLine)
        }
    }
    val mergedLines = mergedLinesOrNull ?: emptyList()
    val mergedIntraline = rememberFullFileIntralineDiff(mergedLines)
    val chunks = remember(mergedLines) { buildFullFileDiffChunks(mergedLines) }
    val maxLineNumber = remember(mergedLines) {
        mergedLines.maxOfOrNull { maxOf(it.oldLine ?: 0, it.newLine ?: 0) } ?: 1
    }
    val gutterWidth = remember(maxLineNumber, fontSizeSp) {
        fullFileDiffGutterWidthDp(maxLineNumber, fontSizeSp)
    }
    val dividerDp = 0.5.dp
    val borderColor = nativeDetailTopBarBorderColor(colors)
    val addBarColor = diffPalette.added
    val delBarColor = diffPalette.removed
    val addRowBg = diffRowBgColor(addBarColor, dark)
    val delRowBg = diffRowBgColor(delBarColor, dark)
    val addGutterBg = diffGutterBgColor(addBarColor, dark)
    val delGutterBg = diffGutterBgColor(delBarColor, dark)
    val addEmphasisBg = diffEmphasisBgColor(addBarColor, dark)
    val delEmphasisBg = diffEmphasisBgColor(delBarColor, dark)
    val focusHighlightColor = codeFocusHighlightColor(colors)
    val focusBarColor = codeFocusBarColor(colors)

    val codeStyle = rememberViewerCodeTextStyle(fontSizeSp)
    val gutterNumStyle = remember(codeStyle, dark, fontSizeSp) {
        codeStyle.copy(
            fontSize = codeGutterFontSizeSp(fontSizeSp),
            fontFeatureSettings = "tnum",
            color = viewerMutedPivot.copy(alpha = if (dark) 0.85f else 0.78f),
        )
    }
    val addSignStyle = remember(gutterNumStyle, addBarColor) {
        gutterNumStyle.copy(color = addBarColor, fontWeight = FontWeight.SemiBold)
    }
    val delSignStyle = remember(gutterNumStyle, delBarColor) {
        gutterNumStyle.copy(color = delBarColor, fontWeight = FontWeight.SemiBold)
    }
    val addNumStyle = remember(gutterNumStyle, addBarColor) {
        gutterNumStyle.copy(color = addBarColor.copy(alpha = 0.78f))
    }
    val delNumStyle = remember(gutterNumStyle, delBarColor) {
        gutterNumStyle.copy(color = delBarColor.copy(alpha = 0.78f))
    }
    val focusGutterStyle = remember(gutterNumStyle, focusBarColor) {
        gutterNumStyle.copy(color = focusBarColor)
    }
    val metrics = rememberCodeTextMetrics(codeStyle)
    val gutterMeasurer = rememberTextMeasurer(cacheSize = 256)
    val addSignLayout = remember(gutterMeasurer, addSignStyle) {
        gutterMeasurer.measure("+", style = addSignStyle, softWrap = false, maxLines = 1)
    }
    val delSignLayout = remember(gutterMeasurer, delSignStyle) {
        gutterMeasurer.measure("-", style = delSignStyle, softWrap = false, maxLines = 1)
    }
    val lazyListState = key(scrollKey) { rememberLazyListState() }
    val sharedHScroll = key(scrollKey) { rememberScrollState() }
    val widestEstimatedPx = if (!wrapLines) rememberFullFileDiffWidestWidthPx(mergedLines, codeStyle) else 0
    var widestMeasuredPx by remember(mergedLines, fontSizeSp) { mutableIntStateOf(widestEstimatedPx) }
    SideEffect {
        if (widestEstimatedPx > widestMeasuredPx) {
            widestMeasuredPx = widestEstimatedPx
        }
    }
    val headerCount = if (topBanner != null) 1 else 0
    var didAutoScroll by remember(scrollKey, focusLineRange, safeStartLine) { mutableStateOf(false) }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .testTag("full-file-inline-diff-view"),
    ) {
        val viewportWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 393.dp.roundToPx() }
        val viewportHeightPx = if (constraints.hasBoundedHeight) constraints.maxHeight.toFloat() else with(density) { 640.dp.toPx() }
        val topInsetPx = with(density) { contentPadding.calculateTopPadding().toPx() }
        val gutterWidthPx = with(density) { gutterWidth.roundToPx() }
        val dividerPx = with(density) { dividerDp.roundToPx().coerceAtLeast(1) }
        val codeStartPadPx = with(density) { 8.dp.roundToPx() }
        val codeEndPadPx = with(density) { 10.dp.roundToPx() }
        val codeAreaWidthPx = (viewportWidthPx - gutterWidthPx - dividerPx).coerceAtLeast(1)
        val sharedContentWidthPx = clampSafeLayoutWidthPx(
            maxOf(codeAreaWidthPx, widestMeasuredPx + codeStartPadPx + codeEndPadPx),
        )
        val sharedContentWidthDp = with(density) { sharedContentWidthPx.toDp() }

        LaunchedEffect(scrollKey, focusLineRange, safeStartLine, wrapLines, viewportHeightPx, mergedLinesOrNull, chunks.size) {
            if (didAutoScroll || mergedLinesOrNull == null || chunks.isEmpty() || viewportHeightPx <= 1f) return@LaunchedEffect
            val firstChangeIdx = mergedLines.indexOfFirst { it.kind != FullFileDiffLineKind.CONTEXT }
            val focusIdx = if (focusLineRange != null) {
                mergedLines.indexOfFirst { line ->
                    (line.newLine != null && line.newLine in focusLineRange) ||
                        (line.kind == FullFileDiffLineKind.REMOVED && line.oldLine != null && line.oldLine in focusLineRange)
                }
            } else {
                -1
            }
            val targetIdx = when {
                focusIdx >= 0 -> focusIdx
                firstChangeIdx >= 0 -> firstChangeIdx
                else -> -1
            }
            if (targetIdx < 0) {
                didAutoScroll = true
                return@LaunchedEffect
            }
            val visibleReadingHeightPx = (viewportHeightPx - topInsetPx).coerceAtLeast(1f)
            val linesAbove = ((visibleReadingHeightPx / 3f) / metrics.lineStepPx.coerceAtLeast(1)).toInt().coerceAtLeast(0)
            val topLineIdx = (targetIdx - linesAbove).coerceAtLeast(0)
            val topChunkPos = chunks.indexOfFirst { topLineIdx in it.startLine until it.endLineExclusive }
                .coerceAtLeast(0)
            val topChunk = chunks[topChunkPos]
            val scrollOffsetPx = ((topLineIdx - topChunk.startLine).coerceAtLeast(0) * metrics.lineStepPx).coerceAtLeast(0)
            lazyListState.scrollToItem(
                index = headerCount + topChunkPos,
                scrollOffset = scrollOffsetPx,
            )
            didAutoScroll = true
        }

        ConditionalLumaSelectionContainer(Modifier.fillMaxSize(), allowSelectAll = false) {
            LazyColumn(
                state = lazyListState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("file-preview-scroll"),
                contentPadding = contentPadding,
            ) {
                if (topBanner != null) {
                    item(key = "full-diff-top-banner") {
                        DisableSelection {
                            topBanner()
                        }
                    }
                }
                if (mergedLinesOrNull != null && chunks.isEmpty()) {
                    item(key = "full-diff-empty") {
                        DisableSelection {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 32.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    tr("文件为空。", "File is empty."),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = viewerMutedPivot,
                                )
                            }
                        }
                    }
                }
                items(
                    count = chunks.size,
                    key = { idx -> "full-diff-chunk-${chunks[idx].index}" },
                ) { chunkPos ->
                    val chunk = chunks[chunkPos]
                    val annotated = rememberChunkHighlightedCode(chunk.text, language, dark)
                    val chunkLayoutState = remember(chunk.index, chunk.text, fontSizeSp, wrapLines) {
                        mutableStateOf<TextLayoutResult?>(null)
                    }
                    val rectCache = remember { IntralineRectCache() }
                    val lineCountInChunk = chunk.endLineExclusive - chunk.startLine
                    val expectedHeightPx = expectedNoWrapChunkHeightPx(lineCountInChunk, metrics)
                    var chunkHeightPx by remember(chunk.index, chunk.text, fontSizeSp, wrapLines) {
                        mutableIntStateOf(expectedHeightPx)
                    }
                    val chunkHeightDp = with(density) { clampSafeLayoutHeightPx(chunkHeightPx).toDp() }

                    Row(Modifier.fillMaxWidth()) {
                        Spacer(
                            Modifier
                                .width(gutterWidth + dividerDp)
                                .height(chunkHeightDp)
                                .drawBehind {
                                    val gutterW = gutterWidth.toPx()
                                    val divW = dividerDp.toPx().coerceAtLeast(1f)
                                    val barW = 2.dp.toPx()
                                    val startPad = 4.dp.toPx()
                                    val signSlotW = (11f * (fontSizeSp.coerceIn(8, 24) / 14f)).coerceAtLeast(9f).dp.toPx()
                                    val numRightEdge = (gutterW - signSlotW - 3.dp.toPx()).coerceAtLeast(startPad + 4f)
                                    val fallbackH = metrics.lineStepPx.toFloat()
                                    val layout = chunkLayoutState.value
                                    val hasLayout = layout != null && layout.lineCount > 0
                                    val textLen = chunk.text.length
                                    for (localIdx in 0 until lineCountInChunk) {
                                        val dLine = mergedLines[chunk.startLine + localIdx]
                                        val top: Float
                                        val bottom: Float
                                        val baselineY: Float?
                                        if (wrapLines && hasLayout) {
                                            val startOff = chunk.lineStarts[localIdx].coerceIn(0, textLen)
                                            val endOff = (chunk.lineEnds[localIdx] - 1).coerceIn(startOff, textLen)
                                            val firstVL = layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1)
                                            val lastVL = layout.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1)
                                            top = layout.getLineTop(firstVL)
                                            bottom = layout.getLineBottom(lastVL)
                                            baselineY = layout.getLineBaseline(firstVL)
                                        } else if (hasLayout && localIdx < layout!!.lineCount) {
                                            top = layout.getLineTop(localIdx)
                                            bottom = layout.getLineBottom(localIdx)
                                            baselineY = layout.getLineBaseline(localIdx)
                                        } else {
                                            top = localIdx * fallbackH
                                            bottom = top + fallbackH
                                            baselineY = null
                                        }
                                        val rowH = (bottom - top).coerceAtLeast(1f)
                                        val focused = focusLineRange != null &&
                                            dLine.kind == FullFileDiffLineKind.CONTEXT &&
                                            dLine.newLine != null &&
                                            dLine.newLine in focusLineRange
                                        when (dLine.kind) {
                                            FullFileDiffLineKind.ADDED -> {
                                                drawRect(addGutterBg, Offset(0f, top), Size(gutterW, rowH))
                                                drawRect(addBarColor, Offset(0f, top), Size(barW, rowH))
                                            }
                                            FullFileDiffLineKind.REMOVED -> {
                                                drawRect(delGutterBg, Offset(0f, top), Size(gutterW, rowH))
                                                drawRect(delBarColor, Offset(0f, top), Size(barW, rowH))
                                            }
                                            FullFileDiffLineKind.CONTEXT -> {
                                                if (focused) {
                                                    drawRect(focusHighlightColor, Offset(0f, top), Size(gutterW, rowH))
                                                    drawRect(focusBarColor, Offset(0f, top), Size(barW, rowH))
                                                }
                                            }
                                        }
                                        val displayNum = when (dLine.kind) {
                                            FullFileDiffLineKind.REMOVED -> dLine.oldLine
                                            FullFileDiffLineKind.ADDED, FullFileDiffLineKind.CONTEXT -> dLine.newLine ?: dLine.oldLine
                                        }
                                        if (displayNum != null) {
                                            val numStyle = when {
                                                dLine.kind == FullFileDiffLineKind.REMOVED -> delNumStyle
                                                dLine.kind == FullFileDiffLineKind.ADDED -> addNumStyle
                                                focused -> focusGutterStyle
                                                else -> gutterNumStyle
                                            }
                                            val m = gutterMeasurer.measure(
                                                displayNum.toString(),
                                                style = numStyle,
                                                softWrap = false,
                                                maxLines = 1,
                                            )
                                            val x = (numRightEdge - m.size.width).coerceAtLeast(startPad)
                                            val y = if (baselineY != null) baselineY - m.firstBaseline else top + (rowH - m.size.height) / 2f
                                            drawText(m, topLeft = Offset(x, y))
                                        }
                                        val sm = when (dLine.kind) {
                                            FullFileDiffLineKind.ADDED -> addSignLayout
                                            FullFileDiffLineKind.REMOVED -> delSignLayout
                                            FullFileDiffLineKind.CONTEXT -> null
                                        }
                                        if (sm != null) {
                                            val sx = (gutterW - 3.dp.toPx() - sm.size.width).coerceAtLeast(numRightEdge + 2f)
                                            val sy = if (baselineY != null) baselineY - sm.firstBaseline else top + (rowH - sm.size.height) / 2f
                                            drawText(sm, topLeft = Offset(sx, sy))
                                        }
                                    }
                                    drawRect(borderColor, Offset(gutterW, 0f), Size(divW, size.height))
                                },
                        )
                        val rowBgModifier = Modifier.drawBehind {
                            val padStartPx = 8.dp.toPx()
                            val cornerPx = 3.dp.toPx()
                            val fallbackH = metrics.lineStepPx.toFloat()
                            val layout = chunkLayoutState.value
                            val hasLayout = layout != null && layout.lineCount > 0
                            val textLen = chunk.text.length
                            for (localIdx in 0 until lineCountInChunk) {
                                val globalIdx = chunk.startLine + localIdx
                                val dLine = mergedLines[globalIdx]
                                val focused = focusLineRange != null &&
                                    dLine.kind == FullFileDiffLineKind.CONTEXT &&
                                    dLine.newLine != null &&
                                    dLine.newLine in focusLineRange
                                val rowBg = when (dLine.kind) {
                                    FullFileDiffLineKind.ADDED -> addRowBg
                                    FullFileDiffLineKind.REMOVED -> delRowBg
                                    FullFileDiffLineKind.CONTEXT -> if (focused) focusHighlightColor else continue
                                }
                                val top: Float
                                val bottom: Float
                                if (wrapLines && hasLayout) {
                                    val startOff = chunk.lineStarts[localIdx].coerceIn(0, textLen)
                                    val endOff = (chunk.lineEnds[localIdx] - 1).coerceIn(startOff, textLen)
                                    val firstVL = layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1)
                                    val lastVL = layout.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1)
                                    top = layout.getLineTop(firstVL)
                                    bottom = layout.getLineBottom(lastVL)
                                } else if (hasLayout && localIdx < layout!!.lineCount) {
                                    top = layout.getLineTop(localIdx)
                                    bottom = layout.getLineBottom(localIdx)
                                } else {
                                    top = localIdx * fallbackH
                                    bottom = top + fallbackH
                                }
                                drawRect(rowBg, Offset(0f, top), Size(size.width, (bottom - top).coerceAtLeast(1f)))
                                if (hasLayout && dLine.kind != FullFileDiffLineKind.CONTEXT && mergedIntraline.hasRanges(globalIdx)) {
                                    val emphasis = if (dLine.kind == FullFileDiffLineKind.ADDED) addEmphasisBg else delEmphasisBg
                                    drawIntralineEmphasis(
                                        layout = layout!!,
                                        intraline = mergedIntraline,
                                        globalLineIdx = globalIdx,
                                        lineStartInText = chunk.lineStarts[localIdx],
                                        lineEndInText = chunk.lineEnds[localIdx],
                                        prefixChars = 0,
                                        emphasisColor = emphasis,
                                        padStartPx = padStartPx,
                                        padTopPx = 0f,
                                        cornerRadiusPx = cornerPx,
                                        rectCache = rectCache,
                                    )
                                }
                            }
                        }
                        if (wrapLines) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .then(rowBgModifier)
                                    .padding(start = 8.dp, end = 10.dp),
                            ) {
                                Text(
                                    text = annotated,
                                    modifier = Modifier.fillMaxWidth(),
                                    fontFamily = codeStyle.fontFamily,
                                    style = codeStyle,
                                    softWrap = true,
                                    onTextLayout = { layout ->
                                        chunkLayoutState.value = layout
                                        if (layout.size.height != chunkHeightPx) {
                                            chunkHeightPx = layout.size.height
                                        }
                                    },
                                )
                            }
                        } else {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .horizontalScroll(sharedHScroll, overscrollEffect = null),
                            ) {
                                Box(
                                    Modifier
                                        .width(sharedContentWidthDp)
                                        .then(rowBgModifier)
                                        .padding(start = 8.dp, end = 10.dp),
                                ) {
                                    Text(
                                        text = annotated,
                                        fontFamily = codeStyle.fontFamily,
                                        style = codeStyle,
                                        softWrap = false,
                                        onTextLayout = { layout ->
                                            chunkLayoutState.value = layout
                                            if (layout.size.height != chunkHeightPx) {
                                                chunkHeightPx = layout.size.height
                                            }
                                            if (layout.size.width > widestMeasuredPx) {
                                                widestMeasuredPx = layout.size.width
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private sealed class LazyDiffRow(val key: String) {
    class FileHeader(val fileIdx: Int, val file: DiffFileSection) : LazyDiffRow("diff-file-$fileIdx")
    class HunkHeader(val fileIdx: Int, val hunkIdx: Int, val label: String) : LazyDiffRow("diff-hunk-$fileIdx-$hunkIdx")
    class DiffChunk(
        val fileIdx: Int,
        val hunkIdx: Int,
        val chunkIdx: Int,
        val language: String,
        val lines: List<DiffLine>,
        val hunkLines: List<DiffLine>,
        val lineOffsetInHunk: Int,
        val isFirstInHunk: Boolean,
        val isLastInHunk: Boolean,
    ) : LazyDiffRow("diff-chunk-$fileIdx-$hunkIdx-$chunkIdx")
    class Notes(val text: String) : LazyDiffRow("diff-notes")
    class EmptyMessage(val text: String) : LazyDiffRow("diff-empty")
}

@Composable
private fun LazyDiffDocumentView(
    rawDiff: String,
    fallbackPath: String,
    contentPadding: PaddingValues,
    fontSizeSp: Int = VIEWER_CODE_BASE_SP,
    wrapLines: Boolean = false,
    focusLineRange: IntRange? = null,
    scrollKey: Any = Unit,
    topBanner: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val parsed = remember(rawDiff, fallbackPath) { parseUnifiedDiffDocument(rawDiff, fallbackPath) }
    val isSingleFile = parsed.files.size == 1
    val colors = MaterialTheme.colorScheme
    val dark = codePaletteDark(colors)
    val diffPalette = codePalette(dark)
    val density = LocalDensity.current
    val borderColor = nativeDetailTopBarBorderColor(colors)
    val headerBg = if (dark) Color(0xFF151515) else Color(0xFFF4F3F1)
    val hunkBandBg = if (dark) Color(0xFF1A1A19) else Color(0xFFF4F3F1)
    val addBarColor = diffPalette.added
    val delBarColor = diffPalette.removed
    val addRowBg = diffRowBgColor(addBarColor, dark)
    val delRowBg = diffRowBgColor(delBarColor, dark)
    val addGutterBg = diffGutterBgColor(addBarColor, dark)
    val delGutterBg = diffGutterBgColor(delBarColor, dark)
    val addEmphasisBg = diffEmphasisBgColor(addBarColor, dark)
    val delEmphasisBg = diffEmphasisBgColor(delBarColor, dark)
    val focusHighlightColor = codeFocusHighlightColor(colors)
    val focusBarColor = codeFocusBarColor(colors)

    val termFont = terminalFont()
    val codeStyle = rememberViewerCodeTextStyle(fontSizeSp)
    val gutterNumStyle = remember(codeStyle, dark, fontSizeSp) {
        codeStyle.copy(
            fontSize = codeGutterFontSizeSp(fontSizeSp),
            fontFeatureSettings = "tnum",
            color = viewerMutedPivot.copy(alpha = if (dark) 0.85f else 0.78f),
        )
    }
    val addGutterNumStyle = remember(gutterNumStyle, addBarColor) {
        gutterNumStyle.copy(color = addBarColor.copy(alpha = 0.88f))
    }
    val delGutterNumStyle = remember(gutterNumStyle, delBarColor) {
        gutterNumStyle.copy(color = delBarColor.copy(alpha = 0.80f))
    }
    val metrics = rememberCodeTextMetrics(codeStyle)
    val gutterMeasurer = rememberTextMeasurer(cacheSize = 256)
    val lazyListState = key(scrollKey) { rememberLazyListState() }

    val fileMaxLineNumbers = remember(parsed) {
        IntArray(parsed.files.size) { fileIdx ->
            parsed.files[fileIdx].hunks.maxOfOrNull { h ->
                h.diffLines.maxOfOrNull { l -> maxOf(l.oldLine ?: 0, l.newLine ?: 0) } ?: 1
            } ?: 1
        }
    }
    val fileGutterWidthsDp = remember(fileMaxLineNumbers, fontSizeSp) {
        Array(fileMaxLineNumbers.size) { fileIdx ->
            diffGutterWidthDp(fileMaxLineNumbers[fileIdx], fontSizeSp)
        }
    }
    val rows = remember(parsed, rawDiff, isSingleFile) {
        buildList {
            if (parsed.files.isEmpty()) {
                val message = parsed.notes.joinToString("\n").ifBlank { rawDiff.trim() }
                if (message.isNotEmpty()) {
                    add(LazyDiffRow.EmptyMessage(message))
                }
                return@buildList
            }
            parsed.files.forEachIndexed { fileIdx, file ->
                if (!isSingleFile) {
                    add(LazyDiffRow.FileHeader(fileIdx, file))
                }
                file.hunks.forEachIndexed { hunkIdx, hunk ->
                    if (hunkIdx > 0) {
                        add(LazyDiffRow.HunkHeader(fileIdx, hunkIdx, hunk.headerLabel))
                    }
                    val total = hunk.diffLines.size
                    var start = 0
                    var chunkIdx = 0
                    while (start < total) {
                        val end = minOf(start + VIEWER_LAZY_CHUNK_LINES, total)
                        add(
                            LazyDiffRow.DiffChunk(
                                fileIdx = fileIdx,
                                hunkIdx = hunkIdx,
                                chunkIdx = chunkIdx,
                                language = file.language,
                                lines = hunk.diffLines.subList(start, end),
                                hunkLines = hunk.diffLines,
                                lineOffsetInHunk = start,
                                isFirstInHunk = start == 0,
                                isLastInHunk = end >= total,
                            ),
                        )
                        start = end
                        chunkIdx++
                    }
                }
            }
            if (parsed.notes.isNotEmpty()) {
                add(LazyDiffRow.Notes(parsed.notes.joinToString("\n")))
            }
        }
    }
    val inspection = LocalInspectionMode.current
    val intralineScope = rememberCoroutineScope()
    val hunkIntralineStates = remember(parsed) { HashMap<Long, MutableState<IntralineDiffIndex>>() }
    val hunkIntralineStarted = remember(parsed) { HashSet<Long>() }

    val fileScrollStates = remember(parsed, scrollKey) {
        HashMap<Int, ScrollState>(parsed.files.size.coerceAtLeast(1))
    }
    val layoutDirection = LocalLayoutDirection.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val fileWidestTexts = remember(parsed) {
        Array(parsed.files.size) { fileIdx ->
            var widestText = ""
            var widestCols = -1
            for (hunk in parsed.files[fileIdx].hunks) {
                for (line in hunk.diffLines) {
                    val cols = estimateVisualColumns(line.text, 0, line.text.length)
                    if (cols > widestCols) {
                        widestCols = cols
                        widestText = "+ ${line.text}"
                    }
                }
            }
            widestText
        }
    }
    val fileWidestPxMap = remember(fileWidestTexts, codeStyle, wrapLines, density, layoutDirection, fontFamilyResolver) {
        if (wrapLines) {
            IntArray(0)
        } else {
            val measurer = TextMeasurer(fontFamilyResolver, density, layoutDirection, cacheSize = 8)
            IntArray(fileWidestTexts.size) { fileIdx ->
                val widestText = fileWidestTexts[fileIdx]
                if (widestText.isNotEmpty()) {
                    measurer.measure(widestText, style = codeStyle, softWrap = false, maxLines = 1).size.width
                } else {
                    0
                }
            }
        }
    }
    val dividerDp = 0.5.dp
    val headerCount = if (topBanner != null) 1 else 0
    var didAutoScroll by remember(scrollKey, focusLineRange) { mutableStateOf(false) }

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .testTag("diff-document-view"),
    ) {
        val viewportWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 393.dp.roundToPx() }
        val viewportHeightPx = if (constraints.hasBoundedHeight) constraints.maxHeight.toFloat() else with(density) { 640.dp.toPx() }
        val topInsetPx = with(density) { contentPadding.calculateTopPadding().toPx() }
        val dividerPx = with(density) { dividerDp.roundToPx().coerceAtLeast(1) }
        val codeStartPadPx = with(density) { 8.dp.roundToPx() }
        val codeEndPadPx = with(density) { 10.dp.roundToPx() }

        LaunchedEffect(scrollKey, focusLineRange, rows.size, viewportHeightPx) {
            if (didAutoScroll || !isSingleFile || focusLineRange == null || viewportHeightPx <= 1f) return@LaunchedEffect
            val rowIdx = rows.indexOfFirst { row ->
                row is LazyDiffRow.DiffChunk && row.lines.any { line ->
                    (line.newLine != null && line.newLine in focusLineRange) ||
                        (line.oldLine != null && line.oldLine in focusLineRange)
                }
            }
            if (rowIdx >= 0) {
                lazyListState.scrollToItem(
                    index = (headerCount + rowIdx).coerceAtLeast(0),
                    scrollOffset = 0,
                )
            }
            didAutoScroll = true
        }

        ConditionalLumaSelectionContainer(Modifier.fillMaxSize(), allowSelectAll = false) {
            LazyColumn(
                state = lazyListState,
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("file-preview-scroll"),
                contentPadding = contentPadding,
            ) {
                if (topBanner != null) {
                    item(key = "diff-top-banner") {
                        DisableSelection {
                            topBanner()
                        }
                    }
                }
                items(
                    count = rows.size,
                    key = { idx -> rows[idx].key },
                ) { rowPos ->
                    when (val row = rows[rowPos]) {
                        is LazyDiffRow.EmptyMessage -> {
                            DisableSelection {
                                Text(
                                    text = row.text,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = nativeDetailTopBarSubtitleColor(colors),
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                        is LazyDiffRow.Notes -> {
                            DisableSelection {
                                Text(
                                    text = row.text,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                    color = viewerMutedPivot,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                        is LazyDiffRow.FileHeader -> {
                            DisableSelection {
                                val file = row.file
                                Column(Modifier.fillMaxWidth()) {
                                    if (row.fileIdx > 0) {
                                        HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                                        Spacer(Modifier.height(10.dp))
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .background(headerBg)
                                            .testTag("diff-file-header-${row.fileIdx}")
                                            .padding(horizontal = 16.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        CompositionLocalProvider(LocalContentColor provides nativeDetailTopBarSubtitleColor(colors)) {
                                            MenuIcon(fileNameSymbol(file.fileName) ?: MenuSymbol.DIFF, size = 16.dp)
                                        }
                                        Column(
                                            Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp),
                                        ) {
                                            Text(
                                                text = file.fileName,
                                                style = MaterialTheme.typography.labelLarge.copy(
                                                    fontWeight = FontWeight.SemiBold,
                                                    fontSize = 13.sp,
                                                    lineHeight = 17.sp,
                                                ),
                                                color = colors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (file.parentDir.isNotBlank()) {
                                                Text(
                                                    text = file.parentDir,
                                                    style = MaterialTheme.typography.labelSmall.copy(
                                                        fontSize = 12.sp,
                                                        lineHeight = 15.sp,
                                                    ),
                                                    color = viewerMutedPivot,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (file.addedCount > 0) {
                                                Text(
                                                    text = "+${file.addedCount}",
                                                    style = MaterialTheme.typography.labelMedium.copy(
                                                        fontWeight = FontWeight.SemiBold,
                                                        fontFeatureSettings = "tnum",
                                                    ),
                                                    color = addBarColor,
                                                    maxLines = 1,
                                                )
                                            }
                                            if (file.removedCount > 0) {
                                                Text(
                                                    text = "-${file.removedCount}",
                                                    style = MaterialTheme.typography.labelMedium.copy(
                                                        fontWeight = FontWeight.SemiBold,
                                                        fontFeatureSettings = "tnum",
                                                    ),
                                                    color = delBarColor,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                                }
                            }
                        }
                        is LazyDiffRow.HunkHeader -> {
                            DisableSelection {
                                Column(Modifier.fillMaxWidth()) {
                                    HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .background(hunkBandBg)
                                            .padding(horizontal = 16.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "⋯  ${row.label}",
                                            style = terminalTextStyle(
                                                base = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                                fontFamily = termFont,
                                                additionalFontFeatures = TABULAR_NUMS_FEATURE,
                                            ),
                                            color = viewerMutedPivot,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    HorizontalDivider(thickness = 0.5.dp, color = borderColor)
                                }
                            }
                        }
                        is LazyDiffRow.DiffChunk -> {
                            val chunkLines = row.lines
                            val annotated = rememberChunkHighlightedDiff(chunkLines, row.language, dark)
                            val (starts, ends) = remember(chunkLines) { computeDiffChunkLineOffsets(chunkLines) }
                            val hunkKey = packInts(row.fileIdx, row.hunkIdx)
                            val hunkIntralineState = remember(parsed, hunkKey, inspection) {
                                hunkIntralineStates.getOrPut(hunkKey) {
                                    val immediate = cachedIntralineDiff(row.hunkLines)
                                        ?: if (inspection || row.hunkLines.size <= INTRALINE_SYNC_LINE_LIMIT) {
                                            computeIntralineDiff(row.hunkLines)
                                        } else {
                                            null
                                        }
                                    mutableStateOf(immediate ?: IntralineDiffIndex.EMPTY)
                                }
                            }
                            LaunchedEffect(parsed, hunkKey, inspection) {
                                if (hunkIntralineStarted.add(hunkKey) &&
                                    cachedIntralineDiff(row.hunkLines) == null &&
                                    !inspection &&
                                    row.hunkLines.size > INTRALINE_SYNC_LINE_LIMIT
                                ) {
                                    intralineScope.launch(Dispatchers.Default) {
                                        val computed = computeIntralineDiff(row.hunkLines)
                                        withContext(Dispatchers.Main.immediate) {
                                            if (hunkIntralineStates[hunkKey] === hunkIntralineState) {
                                                hunkIntralineState.value = computed
                                            }
                                        }
                                    }
                                }
                            }
                            val chunkLayoutState = remember(row.key, fontSizeSp, wrapLines) {
                                mutableStateOf<TextLayoutResult?>(null)
                            }
                            val rectCache = remember { IntralineRectCache() }
                            val topPadDp = if (row.isFirstInHunk) 6.dp else 0.dp
                            val bottomPadDp = if (row.isLastInHunk) 6.dp else 0.dp
                            val topPadPx = with(density) { topPadDp.roundToPx() }
                            val bottomPadPx = with(density) { bottomPadDp.roundToPx() }
                            val expectedTextHeightPx = expectedNoWrapChunkHeightPx(chunkLines.size, metrics)
                            var textHeightPx by remember(row.key, fontSizeSp, wrapLines) {
                                mutableIntStateOf(expectedTextHeightPx)
                            }
                            val chunkHeightDp = with(density) {
                                clampSafeLayoutHeightPx(textHeightPx + topPadPx + bottomPadPx).toDp()
                            }
                            val gutterW = fileGutterWidthsDp.getOrElse(row.fileIdx) { diffGutterWidthDp(1, fontSizeSp) }
                            val gutterWidthPx = with(density) { gutterW.roundToPx() }
                            val codeAreaWidthPx = (viewportWidthPx - gutterWidthPx - dividerPx).coerceAtLeast(1)
                            val fileWidestPx = fileWidestPxMap.getOrElse(row.fileIdx) { 0 }
                            val sharedContentWidthPx = clampSafeLayoutWidthPx(
                                maxOf(codeAreaWidthPx, fileWidestPx + codeStartPadPx + codeEndPadPx),
                            )
                            val sharedContentWidthDp = with(density) { sharedContentWidthPx.toDp() }
                            val fileHScroll = fileScrollStates.getOrPut(row.fileIdx) { ScrollState(0) }
                            val activeFocusRange = if (isSingleFile) focusLineRange else null

                            Row(Modifier.fillMaxWidth()) {
                                Spacer(
                                    Modifier
                                        .width(gutterW + dividerDp)
                                        .height(chunkHeightDp)
                                        .drawBehind {
                                            val gw = gutterW.toPx()
                                            val divW = dividerDp.toPx().coerceAtLeast(1f)
                                            val barW = 2.dp.toPx()
                                            val colPad = 4.dp.toPx()
                                            val padTopF = topPadDp.toPx()
                                            val fallbackH = metrics.lineStepPx.toFloat()
                                            val layout = chunkLayoutState.value
                                            val hasLayout = layout != null && layout.lineCount > 0
                                            val textLen = annotated.length
                                            for (localIdx in chunkLines.indices) {
                                                val dLine = chunkLines[localIdx]
                                                val top: Float
                                                val bottom: Float
                                                val baselineY: Float?
                                                if (wrapLines && hasLayout) {
                                                    val startOff = starts[localIdx].coerceIn(0, textLen)
                                                    val endOff = (ends[localIdx] - 1).coerceIn(startOff, textLen)
                                                    val firstVL = layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1)
                                                    val lastVL = layout.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1)
                                                    top = padTopF + layout.getLineTop(firstVL)
                                                    bottom = padTopF + layout.getLineBottom(lastVL)
                                                    baselineY = padTopF + layout.getLineBaseline(firstVL)
                                                } else if (hasLayout && localIdx < layout!!.lineCount) {
                                                    top = padTopF + layout.getLineTop(localIdx)
                                                    bottom = padTopF + layout.getLineBottom(localIdx)
                                                    baselineY = padTopF + layout.getLineBaseline(localIdx)
                                                } else {
                                                    top = padTopF + localIdx * fallbackH
                                                    bottom = top + fallbackH
                                                    baselineY = null
                                                }
                                                val rowH = (bottom - top).coerceAtLeast(1f)
                                                when (dLine.kind) {
                                                    DiffLineKind.ADDITION -> {
                                                        drawRect(addGutterBg, Offset(0f, top), Size(gw, rowH))
                                                        drawRect(addBarColor, Offset(0f, top), Size(barW, rowH))
                                                    }
                                                    DiffLineKind.DELETION -> {
                                                        drawRect(delGutterBg, Offset(0f, top), Size(gw, rowH))
                                                        drawRect(delBarColor, Offset(0f, top), Size(barW, rowH))
                                                    }
                                                    DiffLineKind.CONTEXT -> Unit
                                                }
                                                val focused = activeFocusRange != null && (
                                                    (dLine.newLine != null && dLine.newLine in activeFocusRange) ||
                                                        (dLine.newLine == null && dLine.oldLine != null && dLine.oldLine in activeFocusRange)
                                                    )
                                                if (focused) {
                                                    drawRect(focusHighlightColor, Offset(0f, top), Size(gw, rowH))
                                                    drawRect(focusBarColor, Offset(0f, top), Size(barW, rowH))
                                                }
                                                diffDisplayLineNumber(dLine)?.let { lineNum ->
                                                    val numStyle = when (dLine.kind) {
                                                        DiffLineKind.DELETION -> delGutterNumStyle
                                                        DiffLineKind.ADDITION -> addGutterNumStyle
                                                        DiffLineKind.CONTEXT -> gutterNumStyle
                                                    }
                                                    val m = gutterMeasurer.measure(lineNum.toString(), style = numStyle, softWrap = false, maxLines = 1)
                                                    val x = (gw - colPad - m.size.width).coerceAtLeast(barW + 2f)
                                                    val y = if (baselineY != null) baselineY - m.firstBaseline else top + (rowH - m.size.height) / 2f
                                                    drawText(m, topLeft = Offset(x, y))
                                                }
                                            }
                                            drawRect(borderColor, Offset(gw, 0f), Size(divW, size.height))
                                        },
                                )
                                val rowBgModifier = Modifier.drawBehind {
                                    val padTopF = topPadDp.toPx()
                                    val padStartPx = 8.dp.toPx()
                                    val cornerPx = 3.dp.toPx()
                                    val fallbackH = metrics.lineStepPx.toFloat()
                                    val layout = chunkLayoutState.value
                                    val hunkIntraline = hunkIntralineState.value
                                    val hasLayout = layout != null && layout.lineCount > 0
                                    val textLen = annotated.length
                                    for (localIdx in chunkLines.indices) {
                                        val dLine = chunkLines[localIdx]
                                        val hunkLineIdx = row.lineOffsetInHunk + localIdx
                                        val focused = activeFocusRange != null && (
                                            (dLine.newLine != null && dLine.newLine in activeFocusRange) ||
                                                (dLine.newLine == null && dLine.oldLine != null && dLine.oldLine in activeFocusRange)
                                            )
                                        val rowBg = when (dLine.kind) {
                                            DiffLineKind.ADDITION -> addRowBg
                                            DiffLineKind.DELETION -> delRowBg
                                            DiffLineKind.CONTEXT -> if (focused) focusHighlightColor else continue
                                        }
                                        val top: Float
                                        val bottom: Float
                                        if (wrapLines && hasLayout) {
                                            val startOff = starts[localIdx].coerceIn(0, textLen)
                                            val endOff = (ends[localIdx] - 1).coerceIn(startOff, textLen)
                                            val firstVL = layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1)
                                            val lastVL = layout.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1)
                                            top = padTopF + layout.getLineTop(firstVL)
                                            bottom = padTopF + layout.getLineBottom(lastVL)
                                        } else if (hasLayout && localIdx < layout!!.lineCount) {
                                            top = padTopF + layout.getLineTop(localIdx)
                                            bottom = padTopF + layout.getLineBottom(localIdx)
                                        } else {
                                            top = padTopF + localIdx * fallbackH
                                            bottom = top + fallbackH
                                        }
                                        val rowH = (bottom - top).coerceAtLeast(1f)
                                        drawRect(rowBg, Offset(0f, top), Size(size.width, rowH))
                                        if (focused && dLine.kind != DiffLineKind.CONTEXT) {
                                            drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, rowH))
                                        }
                                        if (hasLayout && dLine.kind != DiffLineKind.CONTEXT && hunkIntraline.hasRanges(hunkLineIdx)) {
                                            val emphasis = if (dLine.kind == DiffLineKind.ADDITION) addEmphasisBg else delEmphasisBg
                                            drawIntralineEmphasis(
                                                layout = layout!!,
                                                intraline = hunkIntraline,
                                                globalLineIdx = hunkLineIdx,
                                                lineStartInText = starts[localIdx],
                                                lineEndInText = ends[localIdx],
                                                prefixChars = 2,
                                                emphasisColor = emphasis,
                                                padStartPx = padStartPx,
                                                padTopPx = padTopF,
                                                cornerRadiusPx = cornerPx,
                                                rectCache = rectCache,
                                            )
                                        }
                                    }
                                }
                                if (wrapLines) {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .then(rowBgModifier)
                                            .padding(start = 8.dp, end = 10.dp, top = topPadDp, bottom = bottomPadDp),
                                    ) {
                                        Text(
                                            text = annotated,
                                            modifier = Modifier.fillMaxWidth(),
                                            fontFamily = codeStyle.fontFamily,
                                            style = codeStyle,
                                            softWrap = true,
                                            onTextLayout = { layout ->
                                                chunkLayoutState.value = layout
                                                if (layout.size.height != textHeightPx) {
                                                    textHeightPx = layout.size.height
                                                }
                                            },
                                        )
                                    }
                                } else {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .horizontalScroll(fileHScroll, overscrollEffect = null),
                                    ) {
                                        Box(
                                            Modifier
                                                .width(sharedContentWidthDp)
                                                .then(rowBgModifier)
                                                .padding(start = 8.dp, end = 10.dp, top = topPadDp, bottom = bottomPadDp),
                                        ) {
                                            Text(
                                                text = annotated,
                                                fontFamily = codeStyle.fontFamily,
                                                style = codeStyle,
                                                softWrap = false,
                                                onTextLayout = { layout ->
                                                    chunkLayoutState.value = layout
                                                    if (layout.size.height != textHeightPx) {
                                                        textHeightPx = layout.size.height
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
