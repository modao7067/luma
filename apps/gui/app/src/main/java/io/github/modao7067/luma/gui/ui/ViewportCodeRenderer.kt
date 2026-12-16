package io.github.modao7067.luma.gui.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.packInts
import androidx.compose.ui.util.unpackInt1
import androidx.compose.ui.util.unpackInt2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt

internal const val CODE_CHUNK_LINES = 16
internal const val CODE_CHUNK_MAX_CHARS = 4_096
internal const val CODE_WINDOW_THRESHOLD_LINES = 32
internal const val CODE_WINDOW_THRESHOLD_CHARS = 3_000
internal const val MAX_SAFE_CONSTRAINTS_HEIGHT_PX = 200_000
private const val MAX_SAFE_CONSTRAINTS_WIDE_HEIGHT_PX = 60_000
private const val MAX_SAFE_CONSTRAINTS_WIDTH_PX = 200_000
private const val CONSTRAINTS_SMALL_AXIS_THRESHOLD_PX = 8_000
private val EMPTY_CHUNK_RANGE = packInts(-1, -1)

internal fun clampSafeLayoutWidthPx(widthPx: Int): Int =
    widthPx.coerceIn(0, MAX_SAFE_CONSTRAINTS_WIDTH_PX)

internal fun clampSafeLayoutHeightPx(heightPx: Long, widthPx: Int = 0): Int {
    val safeWidth = clampSafeLayoutWidthPx(widthPx)
    val maxHeight = when {
        safeWidth <= CONSTRAINTS_SMALL_AXIS_THRESHOLD_PX -> MAX_SAFE_CONSTRAINTS_HEIGHT_PX
        safeWidth <= 30_000 -> MAX_SAFE_CONSTRAINTS_WIDE_HEIGHT_PX
        safeWidth <= 60_000 -> 30_000
        else -> 8_000
    }
    return heightPx.coerceIn(0L, maxHeight.toLong()).toInt()
}

internal fun clampSafeLayoutHeightPx(heightPx: Int, widthPx: Int = 0): Int =
    clampSafeLayoutHeightPx(heightPx.toLong(), widthPx)

internal val LocalCodeSelectionEnabled = compositionLocalOf { true }
internal val LocalCodeViewportFrozen = compositionLocalOf { false }

@Composable
internal fun ConditionalLumaSelectionContainer(
    modifier: Modifier = Modifier,
    enabled: Boolean = LocalCodeSelectionEnabled.current,
    allowSelectAll: Boolean = true,
    content: @Composable () -> Unit,
) {
    val latestContent by rememberUpdatedState(content)
    val movable = remember {
        movableContentOf { latestContent() }
    }
    if (enabled) {
        LumaSelectionContainer(modifier = modifier, allowSelectAll = allowSelectAll) {
            movable()
        }
    } else {
        Box(modifier = modifier, propagateMinConstraints = true) {
            movable()
        }
    }
}

internal fun codeLineHeightSp(fontSizeSp: Int): TextUnit =
    maxOf(fontSizeSp * 1.48f, fontSizeSp + 4.5f).sp

internal fun codeGutterFontSizeSp(fontSizeSp: Int): TextUnit =
    (fontSizeSp * 0.84f).coerceAtLeast(8f).sp

private fun lineNumberGutterWidthDp(maxLineNumber: Int, fontSizeSp: Int, padBase: Float, padMin: Float): Dp {
    val digits = maxLineNumber.coerceAtLeast(1).toString().length.coerceAtLeast(2)
    val scale = fontSizeSp.coerceIn(8, 24) / 14f
    return (digits * 6.8f * scale + (padBase * scale).coerceAtLeast(padMin)).dp
}

internal fun codeGutterWidthDp(maxLineNumber: Int, fontSizeSp: Int = 14): Dp =
    lineNumberGutterWidthDp(maxLineNumber, fontSizeSp, padBase = 10f, padMin = 8f)

internal fun diffGutterWidthDp(maxLineNumber: Int, fontSizeSp: Int = 14): Dp =
    lineNumberGutterWidthDp(maxLineNumber, fontSizeSp, padBase = 12f, padMin = 10f)

internal fun fullFileDiffGutterWidthDp(maxLineNumber: Int, fontSizeSp: Int = 14): Dp {
    val scale = fontSizeSp.coerceIn(8, 24) / 14f
    return codeGutterWidthDp(maxLineNumber, fontSizeSp) + (12f * scale).coerceAtLeast(10f).dp
}

internal fun codeFocusHighlightColor(colors: ColorScheme): Color =
    if (codePaletteDark(colors)) Color(0xFF2A78D6).copy(alpha = 0.20f) else Color(0xFF2A78D6).copy(alpha = 0.12f)

internal fun codeFocusBarColor(colors: ColorScheme): Color =
    if (codePaletteDark(colors)) Color(0xFF6DA7EC) else Color(0xFF2A78D6)

internal class CodeChunk(
    val index: Int,
    val startLine: Int,
    val endLineExclusive: Int,
    val startChar: Int,
    val endChar: Int,
    val visualCols: Int = -1,
) {
    val lineCount: Int get() = endLineExclusive - startLine
}

internal class CodeLineTable(
    val code: String,
    val lineStarts: IntArray,
    val lineEnds: IntArray,
    val lineVisualCols: IntArray,
    val chunks: List<CodeChunk>,
    val widestLineIndex: Int,
    val secondWidestLineIndex: Int,
) {
    val lineCount: Int get() = lineStarts.size
    val isShort: Boolean
        get() = lineCount <= CODE_WINDOW_THRESHOLD_LINES && code.length <= CODE_WINDOW_THRESHOLD_CHARS

    fun lineText(lineIndex: Int): String =
        code.substring(lineStarts[lineIndex], lineEnds[lineIndex])
}

private fun isDoubleWidthBmpCode(code: Int): Boolean =
    code in 0x1100..0x115F ||
        code in 0x2F00..0xA4CF ||
        code in 0xAC00..0xD7A3 ||
        code in 0xF900..0xFAFF ||
        code in 0xFE10..0xFE19 ||
        code in 0xFE30..0xFE6F ||
        code in 0xFF00..0xFF60 ||
        code in 0xFFE0..0xFFE6

internal fun estimateVisualColumns(text: CharSequence, start: Int, end: Int): Int {
    var cols = 0
    var i = start
    while (i < end) {
        val ch = text[i]
        cols += when {
            ch == '\t' -> 4
            ch.code < 0x80 -> 1
            Character.isHighSurrogate(ch) && i + 1 < end && Character.isLowSurrogate(text[i + 1]) -> {
                i++
                2
            }
            isDoubleWidthBmpCode(ch.code) -> 2
            else -> 1
        }
        i++
    }
    return cols
}

private fun findSafeChunkSplit(code: String, start: Int, maxEnd: Int, hardEnd: Int): Int {
    val target = maxEnd.coerceAtMost(hardEnd)
    if (target >= hardEnd) return hardEnd
    val searchMin = (target - 128).coerceAtLeast(start + 1)
    var preferred = -1
    var i = target
    while (i > searchMin) {
        val ch = code[i - 1]
        if (ch == ' ' || ch == '\t' || ch == ',' || ch == ';' || ch == ')' || ch == '}' || ch == ']') {
            preferred = i
            break
        }
        i--
    }
    var split = if (preferred > start) preferred else target
    if (split in (start + 1) until hardEnd &&
        Character.isHighSurrogate(code[split - 1]) &&
        Character.isLowSurrogate(code[split])
    ) {
        split--
    }
    if (split <= start) {
        split = if (start + 1 < hardEnd &&
            Character.isHighSurrogate(code[start]) &&
            Character.isLowSurrogate(code[start + 1])
        ) {
            start + 2
        } else {
            start + 1
        }
    }
    return split
}

internal fun buildCodeLineTable(code: String): CodeLineTable {
    val len = code.length
    var capacity = 32
    var starts = IntArray(capacity)
    var ends = IntArray(capacity)
    var cols = IntArray(capacity)
    var lineCount = 0
    var lineStart = 0
    var widestIdx = 0
    var widestCols = -1
    var secondWidestIdx = -1
    var secondWidestCols = -1

    fun pushLine(s: Int, e: Int) {
        if (lineCount == capacity) {
            capacity *= 2
            starts = starts.copyOf(capacity)
            ends = ends.copyOf(capacity)
            cols = cols.copyOf(capacity)
        }
        val visualCols = estimateVisualColumns(code, s, e)
        starts[lineCount] = s
        ends[lineCount] = e
        cols[lineCount] = visualCols
        if (visualCols > widestCols) {
            secondWidestCols = widestCols
            secondWidestIdx = widestIdx
            widestCols = visualCols
            widestIdx = lineCount
        } else if (visualCols > secondWidestCols) {
            secondWidestCols = visualCols
            secondWidestIdx = lineCount
        }
        lineCount++
    }

    var i = 0
    while (i < len) {
        if (code[i] == '\n') {
            val lineEnd = if (i > lineStart && code[i - 1] == '\r') i - 1 else i
            pushLine(lineStart, lineEnd)
            lineStart = i + 1
        }
        i++
    }
    val tailEnd = if (len > lineStart && code[len - 1] == '\r') len - 1 else len
    pushLine(lineStart, tailEnd)

    val outStarts = starts.copyOf(lineCount)
    val outEnds = ends.copyOf(lineCount)
    val outCols = cols.copyOf(lineCount)
    val chunks = ArrayList<CodeChunk>((lineCount + CODE_CHUNK_LINES - 1) / CODE_CHUNK_LINES)
    var chunkStartLine = 0
    var chunkIndex = 0
    while (chunkStartLine < lineCount) {
        val lineStartChar = outStarts[chunkStartLine]
        val lineEndChar = outEnds[chunkStartLine]
        val firstLineChars = lineEndChar - lineStartChar
        if (firstLineChars > CODE_CHUNK_MAX_CHARS) {
            var sliceStart = lineStartChar
            while (sliceStart < lineEndChar) {
                val sliceEnd = findSafeChunkSplit(code, sliceStart, sliceStart + CODE_CHUNK_MAX_CHARS, lineEndChar)
                val sliceCols = estimateVisualColumns(code, sliceStart, sliceEnd)
                chunks += CodeChunk(
                    index = chunkIndex++,
                    startLine = chunkStartLine,
                    endLineExclusive = chunkStartLine + 1,
                    startChar = sliceStart,
                    endChar = sliceEnd,
                    visualCols = sliceCols,
                )
                sliceStart = sliceEnd
            }
            chunkStartLine++
            continue
        }
        var chunkEndLine = chunkStartLine + 1
        var chunkChars = firstLineChars
        while (chunkEndLine < lineCount && chunkEndLine - chunkStartLine < CODE_CHUNK_LINES) {
            val nextChars = outEnds[chunkEndLine] - outStarts[chunkEndLine] + 1
            if (chunkChars + nextChars > CODE_CHUNK_MAX_CHARS) break
            chunkChars += nextChars
            chunkEndLine++
        }
        chunks += CodeChunk(
            index = chunkIndex++,
            startLine = chunkStartLine,
            endLineExclusive = chunkEndLine,
            startChar = lineStartChar,
            endChar = outEnds[chunkEndLine - 1],
        )
        chunkStartLine = chunkEndLine
    }
    return CodeLineTable(
        code = code,
        lineStarts = outStarts,
        lineEnds = outEnds,
        lineVisualCols = outCols,
        chunks = chunks,
        widestLineIndex = widestIdx,
        secondWidestLineIndex = secondWidestIdx,
    )
}

internal data class CodeTextMetrics(
    val oneLinePx: Int,
    val lineStepPx: Int,
    val charWidthPx: Float,
)

private data class CodeTextMetricsKey(
    val fontSize: TextUnit,
    val lineHeight: TextUnit,
    val fontFamilyHash: Int,
    val letterSpacing: TextUnit,
    val fontFeatureSettings: String?,
    val platformStyle: PlatformTextStyle?,
    val lineHeightStyle: LineHeightStyle?,
    val density: Float,
    val fontScale: Float,
)

private val codeTextMetricsCache = HashMap<CodeTextMetricsKey, CodeTextMetrics>(16)

@Composable
internal fun rememberCodeTextMetrics(style: TextStyle): CodeTextMetrics {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val key = CodeTextMetricsKey(
        fontSize = style.fontSize,
        lineHeight = style.lineHeight,
        fontFamilyHash = style.fontFamily?.hashCode() ?: 0,
        letterSpacing = style.letterSpacing,
        fontFeatureSettings = style.fontFeatureSettings,
        platformStyle = style.platformStyle,
        lineHeightStyle = style.lineHeightStyle,
        density = density.density,
        fontScale = density.fontScale,
    )
    return remember(key, fontFamilyResolver, layoutDirection) {
        synchronized(codeTextMetricsCache) { codeTextMetricsCache[key] } ?: run {
            val measurer = TextMeasurer(fontFamilyResolver, density, layoutDirection, cacheSize = 4)
            val one = measurer.measure("0123456789", style = style, softWrap = false, maxLines = 1)
            val four = measurer.measure("M\nM\nM\nM", style = style, softWrap = false)
            val oneLinePx = one.size.height.coerceAtLeast(1)
            val lineStepPx = when {
                four.lineCount >= 3 -> (four.getLineTop(2) - four.getLineTop(1)).roundToInt().coerceAtLeast(1)
                four.lineCount >= 2 -> (four.getLineTop(1) - four.getLineTop(0)).roundToInt().coerceAtLeast(1)
                else -> oneLinePx
            }
            val charWidthPx = (one.size.width / 10f).coerceAtLeast(1f)
            val metrics = CodeTextMetrics(oneLinePx, lineStepPx, charWidthPx)
            synchronized(codeTextMetricsCache) {
                if (codeTextMetricsCache.size >= 32) codeTextMetricsCache.clear()
                codeTextMetricsCache[key] = metrics
            }
            metrics
        }
    }
}

@Composable
internal fun rememberCodeTokenIndex(
    code: String,
    language: String,
    streamingHint: Boolean? = null,
): CodeTokenIndex? {
    val normalized = remember(language) { normalizeCodeLanguage(language) }
    val plain = remember(code, normalized) { isPlainCodeLanguage(code, normalized) }
    if (plain) return null
    var mountedCode by remember(normalized) { mutableStateOf(code) }
    val streaming = streamingHint ?: (code != mountedCode)
    val immediate = remember(code, normalized) {
        cachedCodeTokenIndex(code, normalized)
            ?: if (!streaming && code.length <= IMMEDIATE_HIGHLIGHT_LIMIT) codeTokenIndex(code, normalized) else null
    }
    var readyIndex by remember(normalized) { mutableStateOf(immediate) }
    var lastCompletedAtMs by remember(normalized) { mutableLongStateOf(0L) }
    val activeIndex = immediate ?: readyIndex
    SideEffect {
        mountedCode = code
        if (immediate != null && readyIndex !== immediate) {
            readyIndex = immediate
        }
    }
    LaunchedEffect(code, normalized, streaming, immediate) {
        if (immediate != null) return@LaunchedEffect
        if (readyIndex?.code == code && readyIndex?.language == normalized) return@LaunchedEffect
        val cached = cachedCodeTokenIndex(code, normalized)
        if (cached != null) {
            readyIndex = cached
            return@LaunchedEffect
        }
        if (streaming) {
            val nowMs = System.nanoTime() / 1_000_000L
            if (lastCompletedAtMs != 0L && nowMs - lastCompletedAtMs < 100L) {
                delay(80L)
            }
        }
        val computed = withContext(Dispatchers.Default) {
            val ctx = coroutineContext
            codeTokenIndex(code, normalized, cacheResult = !streaming) { ctx.ensureActive() }
        }
        lastCompletedAtMs = System.nanoTime() / 1_000_000L
        readyIndex = computed
    }
    return when {
        activeIndex == null -> null
        activeIndex.code == code -> activeIndex
        code.startsWith(activeIndex.code) -> activeIndex
        else -> null
    }
}

@Composable
internal fun rememberDiffTokenIndex(
    lines: List<DiffLine>,
    language: String,
): DiffTokenIndex? {
    val normalized = remember(language) { normalizeCodeLanguage(language) }
    val totalChars = remember(lines) { lines.sumOf { it.text.length + 3 } }
    val immediate = remember(lines, normalized) {
        cachedDiffTokenIndex(lines, normalized)
            ?: if (totalChars <= IMMEDIATE_HIGHLIGHT_LIMIT) diffTokenIndex(lines, normalized) else null
    }
    val state = remember(lines, normalized) { mutableStateOf(immediate) }
    LaunchedEffect(state) {
        if (state.value != null) return@LaunchedEffect
        state.value = withContext(Dispatchers.Default) {
            val ctx = coroutineContext
            diffTokenIndex(lines, normalized) { ctx.ensureActive() }
        }
    }
    return state.value
}

private fun prefixTopsVisibleRange(
    prefixTops: IntArray,
    maxChunk: Int,
    totalHeightPx: Float,
    visTop: Float,
    visBottom: Float,
    lastChunkBottomOverride: Int = -1,
): Long {
    if (maxChunk < 0 || visBottom <= 0f || visTop >= totalHeightPx) return EMPTY_CHUNK_RANGE
    val clampedTop = visTop.coerceAtLeast(0f)
    val clampedBottom = visBottom.coerceAtMost(totalHeightPx)
    var lo = 0
    var hi = maxChunk
    var first = maxChunk
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val chunkBottom = if (mid == maxChunk && lastChunkBottomOverride >= 0) {
            lastChunkBottomOverride
        } else {
            prefixTops[mid + 1]
        }
        if (chunkBottom > clampedTop) {
            first = mid
            hi = mid - 1
        } else {
            lo = mid + 1
        }
    }
    lo = first
    hi = maxChunk
    var last = first
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (prefixTops[mid] < clampedBottom) {
            last = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return packInts(first, last)
}

internal class WrappedChunkLayoutState(
    val lineTable: CodeLineTable,
    val colsPerLine: Int,
    val lineStepPx: Int,
    previous: WrappedChunkLayoutState?,
) {
    val chunkCount: Int = lineTable.chunks.size
    var layoutVersion by mutableIntStateOf(0)
        private set
    private val estimatedHeights = IntArray(chunkCount)
    private val measuredHeights = IntArray(chunkCount) { -1 }
    private val prefixTops = IntArray(chunkCount + 1)
    private var partialTailIndex: Int = -1
    private var partialTailHeight: Int = -1

    init {
        val reusePrev = previous != null &&
            previous.colsPerLine == colsPerLine &&
            previous.lineStepPx == lineStepPx &&
            lineTable.code.startsWith(previous.lineTable.code)
        val reusableCount = if (reusePrev) {
            minOf((previous!!.chunkCount - 1).coerceAtLeast(0), chunkCount)
        } else {
            0
        }
        for (c in 0 until chunkCount) {
            val chunk = lineTable.chunks[c]
            var visualLines = 0
            if (chunk.visualCols >= 0) {
                visualLines = if (chunk.visualCols <= colsPerLine) {
                    1
                } else {
                    ((chunk.visualCols - 1) / colsPerLine) + 1
                }
            } else {
                for (line in chunk.startLine until chunk.endLineExclusive) {
                    val visualCols = lineTable.lineVisualCols[line]
                    visualLines += if (visualCols <= colsPerLine) {
                        1
                    } else {
                        ((visualCols - 1) / colsPerLine) + 1
                    }
                }
            }
            estimatedHeights[c] = (visualLines.coerceAtLeast(1) * lineStepPx).coerceAtLeast(lineStepPx)
            if (c < reusableCount &&
                previous!!.lineTable.chunks[c].startChar == chunk.startChar &&
                previous.lineTable.chunks[c].endChar == chunk.endChar
            ) {
                measuredHeights[c] = previous.measuredHeights[c]
            }
        }
        rebuildPrefixTops(0)
    }

    private fun heightAt(chunkIdx: Int): Int {
        val measured = measuredHeights[chunkIdx]
        return if (measured >= 0) measured else estimatedHeights[chunkIdx]
    }

    private fun rebuildPrefixTops(fromChunk: Int) {
        var acc = prefixTops[fromChunk]
        for (i in fromChunk until chunkCount) {
            acc += heightAt(i)
            prefixTops[i + 1] = acc
        }
    }

    fun chunkTopPx(chunkIdx: Int): Int = prefixTops[chunkIdx]

    fun recordMeasured(chunkIdx: Int, heightPx: Int, fullChunk: Boolean) {
        val clamped = heightPx.coerceAtLeast(lineStepPx)
        if (fullChunk) {
            var changed = false
            if (partialTailIndex == chunkIdx) {
                partialTailIndex = -1
                partialTailHeight = -1
                changed = true
            }
            val oldHeight = heightAt(chunkIdx)
            if (measuredHeights[chunkIdx] != clamped) {
                measuredHeights[chunkIdx] = clamped
                if (clamped != oldHeight) {
                    rebuildPrefixTops(chunkIdx)
                    changed = true
                }
            }
            if (changed) {
                layoutVersion++
            }
        } else {
            if (partialTailIndex != chunkIdx || partialTailHeight != clamped) {
                partialTailIndex = chunkIdx
                partialTailHeight = clamped
                layoutVersion++
            }
        }
    }

    fun maxRevealedChunk(visibleEnd: Int): Int {
        if (visibleEnd <= 0 || chunkCount == 0) return -1
        if (visibleEnd >= lineTable.code.length) return chunkCount - 1
        var lo = 0
        var hi = chunkCount - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lineTable.chunks[mid].startChar < visibleEnd) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    fun totalRevealedHeightPx(visibleEnd: Int): Int {
        val maxChunk = maxRevealedChunk(visibleEnd)
        if (maxChunk < 0) return lineStepPx
        val lastChunk = lineTable.chunks[maxChunk]
        return if (visibleEnd < lastChunk.endChar && partialTailIndex == maxChunk && partialTailHeight > 0) {
            prefixTops[maxChunk] + partialTailHeight
        } else {
            prefixTops[maxChunk + 1]
        }
    }

    fun visibleRange(visTop: Float, visBottom: Float, visibleEnd: Int): Long {
        layoutVersion
        val maxChunk = maxRevealedChunk(visibleEnd)
        if (maxChunk < 0) return EMPTY_CHUNK_RANGE
        val totalH = totalRevealedHeightPx(visibleEnd).toFloat()
        val lastBottomOverride = if (partialTailIndex == maxChunk && partialTailHeight > 0 && visibleEnd < lineTable.chunks[maxChunk].endChar) {
            prefixTops[maxChunk] + partialTailHeight
        } else {
            -1
        }
        return prefixTopsVisibleRange(prefixTops, maxChunk, totalH, visTop, visBottom, lastBottomOverride)
    }
}

@Composable
internal fun ViewportWrappedCode(
    lineTable: CodeLineTable,
    visibleEnd: Int,
    language: String,
    colors: ColorScheme,
    style: TextStyle,
    streamingHint: Boolean?,
    viewportTopPx: () -> Float,
    viewportHeightPx: () -> Float,
    showSoftWrapIndicators: Boolean,
    wrapIndicatorColor: Color,
    contentPaddingStart: Dp,
    contentPaddingEnd: Dp,
    modifier: Modifier = Modifier,
    textColor: Color = Color.Unspecified,
    textTag: String? = null,
    showSoftWrapGutter: Boolean = true,
) {
    val drawSoftWrapIndicators = showSoftWrapIndicators && showSoftWrapGutter
    val effectivePadStart = if (showSoftWrapGutter) contentPaddingStart else 0.dp
    val effectivePadEnd = if (showSoftWrapGutter) contentPaddingEnd else 0.dp
    val dark = codePaletteDark(colors)
    val palette = codePalette(dark)
    val code = lineTable.code
    val tokenIndex = rememberCodeTokenIndex(code, language, streamingHint)

    if (lineTable.isShort) {
        val safeEnd = visibleEnd.coerceIn(0, code.length)
        val spanFingerprint = tokenIndex?.chunkSpanFingerprint(0, safeEnd) ?: NO_TOKEN_INDEX_FINGERPRINT
        val annotated = remember(code, safeEnd, spanFingerprint, dark) {
            if (tokenIndex != null) {
                tokenIndex.slice(code, 0, safeEnd, palette)
            } else {
                AnnotatedString(if (safeEnd == code.length) code else code.substring(0, safeEnd))
            }
        }
        val wrapPath = remember { Path() }
        val layoutResultState = remember(style, textColor) { mutableStateOf<TextLayoutResult?>(null) }
        Box(
            modifier
                .fillMaxWidth()
                .then(
                    if (drawSoftWrapIndicators) {
                        Modifier.drawBehind {
                            val currentLayout = layoutResultState.value?.takeIf { it.layoutInput.text.length == annotated.length }
                            drawSoftWrapIndicators(currentLayout, wrapIndicatorColor, wrapPath, 0f, size.height)
                        }
                    } else {
                        Modifier
                    },
                )
                .padding(start = effectivePadStart, end = effectivePadEnd),
        ) {
            Text(
                text = annotated,
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (textTag != null) it.testTag(textTag) else it },
                color = textColor,
                fontFamily = style.fontFamily,
                style = style,
                softWrap = true,
                onTextLayout = { if (drawSoftWrapIndicators) layoutResultState.value = it },
            )
        }
        return
    }

    val metrics = rememberCodeTextMetrics(style)
    val density = LocalDensity.current
    val padStartPx = with(density) { effectivePadStart.roundToPx() }
    val padEndPx = with(density) { effectivePadEnd.roundToPx() }
    val previousStateRef = remember { arrayOfNulls<WrappedChunkLayoutState>(1) }

    BoxWithConstraints(
        modifier
            .fillMaxWidth()
            .let { if (textTag != null) it.testTag(textTag) else it },
    ) {
        val maxWidthPx = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            with(density) { 360.dp.roundToPx() }
        }
        val textWidthPx = (maxWidthPx - padStartPx - padEndPx).coerceAtLeast(1)
        val colsPerLine = (textWidthPx / metrics.charWidthPx).toInt().coerceAtLeast(8)
        val layoutState = remember(lineTable, colsPerLine, metrics.lineStepPx) {
            WrappedChunkLayoutState(
                lineTable = lineTable,
                colsPerLine = colsPerLine,
                lineStepPx = metrics.lineStepPx,
                previous = previousStateRef[0],
            ).also { previousStateRef[0] = it }
        }
        val activeRange by remember(layoutState, visibleEnd) {
            derivedStateOf {
                val top = viewportTopPx()
                val viewH = viewportHeightPx().coerceAtLeast(metrics.lineStepPx * 4f)
                val overscan = maxOf(viewH * 0.75f, metrics.lineStepPx * 10f)
                layoutState.visibleRange(top - overscan, top + viewH + overscan, visibleEnd)
            }
        }
        val firstChunk = unpackInt1(activeRange)
        val lastChunk = unpackInt2(activeRange)

        Layout(
            content = {
                if (firstChunk >= 0 && lastChunk >= firstChunk) {
                    for (chunkIdx in firstChunk..lastChunk) {
                        val chunk = lineTable.chunks[chunkIdx]
                        val chunkEnd = minOf(chunk.endChar, visibleEnd)
                        key(chunkIdx) {
                            ViewportWrappedCodeChunk(
                                code = code,
                                startChar = chunk.startChar,
                                endChar = chunkEnd,
                                tokenIndex = tokenIndex,
                                dark = dark,
                                style = style,
                                textColor = textColor,
                                showSoftWrapIndicators = drawSoftWrapIndicators,
                                wrapIndicatorColor = wrapIndicatorColor,
                                contentPaddingStart = effectivePadStart,
                                contentPaddingEnd = effectivePadEnd,
                            )
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { measurables, childOuterConstraints ->
            val targetWidth = if (childOuterConstraints.hasBoundedWidth) childOuterConstraints.maxWidth else maxWidthPx
            val childConstraints = Constraints(
                minWidth = targetWidth,
                maxWidth = targetWidth,
                minHeight = 0,
                maxHeight = Constraints.Infinity,
            )
            val placeables = if (measurables.isEmpty()) {
                emptyList()
            } else {
                measurables.mapIndexed { offset, measurable ->
                    val chunkIdx = firstChunk + offset
                    val placeable = measurable.measure(childConstraints)
                    val fullChunk = visibleEnd >= lineTable.chunks[chunkIdx].endChar
                    layoutState.recordMeasured(chunkIdx, placeable.height, fullChunk)
                    placeable
                }
            }
            val safeWidth = clampSafeLayoutWidthPx(targetWidth)
            val totalHeight = clampSafeLayoutHeightPx(layoutState.totalRevealedHeightPx(visibleEnd), safeWidth)
            layout(safeWidth, totalHeight) {
                for (i in placeables.indices) {
                    val y = layoutState.chunkTopPx(firstChunk + i)
                    if (y < totalHeight) {
                        placeables[i].placeRelative(0, y)
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewportWrappedCodeChunk(
    code: String,
    startChar: Int,
    endChar: Int,
    tokenIndex: CodeTokenIndex?,
    dark: Boolean,
    style: TextStyle,
    textColor: Color,
    showSoftWrapIndicators: Boolean,
    wrapIndicatorColor: Color,
    contentPaddingStart: Dp,
    contentPaddingEnd: Dp,
) {
    val palette = codePalette(dark)
    val chunkText = remember(code, startChar, endChar) {
        if (startChar >= endChar) "" else code.substring(startChar, endChar)
    }
    val spanFingerprint = tokenIndex?.chunkSpanFingerprint(startChar, endChar) ?: NO_TOKEN_INDEX_FINGERPRINT
    val annotated = remember(chunkText, startChar, endChar, spanFingerprint, dark) {
        if (tokenIndex != null) {
            tokenIndex.slice(code, startChar, endChar, palette)
        } else {
            AnnotatedString(chunkText)
        }
    }
    val wrapPath = remember { Path() }
    val layoutResultState = remember(style, textColor) { mutableStateOf<TextLayoutResult?>(null) }
    Box(
        Modifier
            .fillMaxWidth()
            .then(
                if (showSoftWrapIndicators) {
                    Modifier.drawBehind {
                        val currentLayout = layoutResultState.value?.takeIf { it.layoutInput.text.length == annotated.length }
                        drawSoftWrapIndicators(currentLayout, wrapIndicatorColor, wrapPath, 0f, size.height)
                    }
                } else {
                    Modifier
                },
            )
            .padding(start = contentPaddingStart, end = contentPaddingEnd),
    ) {
        Text(
            text = annotated,
            modifier = Modifier.fillMaxWidth(),
            color = textColor,
            fontFamily = style.fontFamily,
            style = style,
            softWrap = true,
            onTextLayout = { if (showSoftWrapIndicators) layoutResultState.value = it },
        )
    }
}

@Composable
internal fun rememberWidestLineWidthPx(
    lineTable: CodeLineTable,
    style: TextStyle,
): Int {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    return remember(lineTable, style, density, layoutDirection, fontFamilyResolver) {
        val measurer = TextMeasurer(fontFamilyResolver, density, layoutDirection, cacheSize = 4)
        var maxWidth = 0
        val idx1 = lineTable.widestLineIndex
        if (idx1 in 0 until lineTable.lineCount) {
            maxWidth = maxOf(
                maxWidth,
                measurer.measure(lineTable.lineText(idx1), style = style, softWrap = false, maxLines = 1).size.width,
            )
        }
        val idx2 = lineTable.secondWidestLineIndex
        if (idx2 in 0 until lineTable.lineCount && idx2 != idx1) {
            maxWidth = maxOf(
                maxWidth,
                measurer.measure(lineTable.lineText(idx2), style = style, softWrap = false, maxLines = 1).size.width,
            )
        }
        maxWidth
    }
}

internal fun computeUniformVisibleChunkRange(
    totalLines: Int,
    chunkCount: Int,
    lineStepPx: Int,
    oneLinePx: Int = lineStepPx,
    padTopPx: Float,
    visTop: Float,
    visBottom: Float,
): Long {
    if (totalLines <= 0 || chunkCount <= 0) return EMPTY_CHUNK_RANGE
    val totalHeightPx = padTopPx + (totalLines - 1) * lineStepPx.toFloat() + oneLinePx.toFloat()
    if (visBottom <= 0f || visTop >= totalHeightPx) return EMPTY_CHUNK_RANGE
    val firstLine = ((visTop - padTopPx) / lineStepPx.toFloat()).toInt().coerceIn(0, totalLines - 1)
    val lastLine = ((visBottom - padTopPx) / lineStepPx.toFloat()).toInt().coerceIn(firstLine, totalLines - 1)
    val firstChunk = (firstLine / CODE_CHUNK_LINES).coerceIn(0, chunkCount - 1)
    val lastChunk = (lastLine / CODE_CHUNK_LINES).coerceIn(firstChunk, chunkCount - 1)
    return packInts(firstChunk, lastChunk)
}

internal fun expectedNoWrapChunkHeightPx(lineCount: Int, metrics: CodeTextMetrics): Int =
    if (lineCount <= 0) 0 else ((lineCount - 1) * metrics.lineStepPx + metrics.oneLinePx).coerceAtLeast(metrics.oneLinePx)

internal fun countRevealedLines(lineTable: CodeLineTable, visibleEnd: Int): Int {
    val total = lineTable.lineCount
    if (total <= 1) return total
    val safeEnd = visibleEnd.coerceIn(0, lineTable.code.length)
    if (safeEnd >= lineTable.code.length) return total
    var lo = 0
    var hi = total
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (lineTable.lineStarts[mid] <= safeEnd) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }
    return lo.coerceIn(1, total)
}

internal class ChunkLayoutRegistry {
    private val slots = HashMap<Int, MutableState<TextLayoutResult?>>()

    fun slot(chunkIdx: Int): MutableState<TextLayoutResult?> =
        slots.getOrPut(chunkIdx) { mutableStateOf(null) }

    fun release(chunkIdx: Int, slot: MutableState<TextLayoutResult?>) {
        slot.value = null
        if (slots[chunkIdx] === slot) {
            slots.remove(chunkIdx)
        }
    }
}

private class UniformChunkLayoutState(
    val totalLines: Int,
    private val initialLineStepPx: Int,
    private val initialOneLinePx: Int,
) {
    val chunkCount: Int = if (totalLines <= 0) 0 else (totalLines + CODE_CHUNK_LINES - 1) / CODE_CHUNK_LINES
    var layoutVersion by mutableIntStateOf(0)
        private set
    private val lineCounts = IntArray(chunkCount) { c ->
        val start = c * CODE_CHUNK_LINES
        minOf(CODE_CHUNK_LINES, totalLines - start)
    }
    private val estimatedHeights = IntArray(chunkCount) { c ->
        val lines = lineCounts[c]
        ((lines - 1).coerceAtLeast(0) * initialLineStepPx + initialOneLinePx).coerceAtLeast(1)
    }
    private val measuredHeights = IntArray(chunkCount) { -1 }
    private val prefixTops = IntArray(chunkCount + 1)
    private var calibratedFullChunkHeightPx: Int = -1
    private var partialTailIndex: Int = -1
    private var partialTailHeight: Int = -1

    init {
        rebuildPrefixTops(0)
    }

    private fun heightAt(chunkIdx: Int): Int {
        val measured = measuredHeights[chunkIdx]
        return if (measured >= 0) measured else estimatedHeights[chunkIdx]
    }

    private fun rebuildPrefixTops(fromChunk: Int) {
        var acc = prefixTops[fromChunk]
        for (i in fromChunk until chunkCount) {
            acc += heightAt(i)
            prefixTops[i + 1] = acc
        }
    }

    fun chunkTopPx(chunkIdx: Int): Int = prefixTops[chunkIdx]

    fun chunkHeightPx(chunkIdx: Int): Int {
        layoutVersion
        return heightAt(chunkIdx)
    }

    fun totalHeightPx(): Int {
        layoutVersion
        return if (chunkCount <= 0) 0 else prefixTops[chunkCount]
    }

    fun revealedChunkHeightPx(chunkIdx: Int, revealedLines: Int): Int {
        layoutVersion
        val chunkStart = chunkIdx * CODE_CHUNK_LINES
        val chunkLines = (minOf(chunkStart + CODE_CHUNK_LINES, revealedLines) - chunkStart).coerceAtLeast(1)
        if (chunkLines >= lineCounts[chunkIdx]) {
            return heightAt(chunkIdx)
        }
        if (partialTailIndex == chunkIdx && partialTailHeight > 0) {
            return partialTailHeight
        }
        return ((chunkLines - 1) * initialLineStepPx + initialOneLinePx).coerceAtLeast(1)
    }

    fun totalRevealedHeightPx(revealedLines: Int): Int {
        layoutVersion
        if (chunkCount <= 0 || revealedLines <= 0) return 0
        val clamped = revealedLines.coerceAtMost(totalLines)
        if (clamped >= totalLines) return prefixTops[chunkCount]
        val lastChunk = (clamped - 1) / CODE_CHUNK_LINES
        return prefixTops[lastChunk] + revealedChunkHeightPx(lastChunk, clamped)
    }

    fun visibleRange(visTop: Float, visBottom: Float, revealedLines: Int): Long {
        layoutVersion
        if (chunkCount <= 0 || revealedLines <= 0) return EMPTY_CHUNK_RANGE
        val clamped = revealedLines.coerceAtMost(totalLines)
        if (clamped >= totalLines) return visibleRange(visTop, visBottom)
        val maxChunk = (clamped - 1) / CODE_CHUNK_LINES
        val totalH = totalRevealedHeightPx(clamped).toFloat()
        val lastBottomOverride = prefixTops[maxChunk] + revealedChunkHeightPx(maxChunk, clamped)
        return prefixTopsVisibleRange(prefixTops, maxChunk, totalH, visTop, visBottom, lastBottomOverride)
    }

    fun recordMeasured(chunkIdx: Int, heightPx: Int, fullChunk: Boolean = true) {
        val clamped = heightPx.coerceAtLeast(1)
        if (!fullChunk) {
            if (partialTailIndex != chunkIdx || partialTailHeight != clamped) {
                partialTailIndex = chunkIdx
                partialTailHeight = clamped
                layoutVersion++
            }
            return
        }
        if (partialTailIndex == chunkIdx) {
            partialTailIndex = -1
            partialTailHeight = -1
            layoutVersion++
        }
        val isFullChunk = lineCounts[chunkIdx] == CODE_CHUNK_LINES
        if (isFullChunk && calibratedFullChunkHeightPx != clamped) {
            calibratedFullChunkHeightPx = clamped
            measuredHeights[chunkIdx] = clamped
            for (i in 0 until chunkCount) {
                if (measuredHeights[i] < 0) {
                    val lines = lineCounts[i]
                    estimatedHeights[i] = if (lines == CODE_CHUNK_LINES) {
                        clamped
                    } else {
                        ((clamped.toFloat() / CODE_CHUNK_LINES) * lines).roundToInt().coerceAtLeast(1)
                    }
                }
            }
            rebuildPrefixTops(0)
            layoutVersion++
            return
        }
        val oldHeight = heightAt(chunkIdx)
        if (measuredHeights[chunkIdx] != clamped) {
            measuredHeights[chunkIdx] = clamped
            if (clamped != oldHeight) {
                rebuildPrefixTops(chunkIdx)
                layoutVersion++
            }
        }
    }

    fun visibleRange(visTop: Float, visBottom: Float): Long {
        layoutVersion
        if (chunkCount <= 0) return EMPTY_CHUNK_RANGE
        return prefixTopsVisibleRange(prefixTops, chunkCount - 1, prefixTops[chunkCount].toFloat(), visTop, visBottom)
    }
}

@Composable
internal fun ViewportNoWrapCodeBlock(
    code: String,
    visibleEnd: Int = code.length,
    language: String,
    colors: ColorScheme,
    style: TextStyle,
    streamingHint: Boolean?,
    hScroll: ScrollState,
    viewportTopPx: () -> Float,
    viewportHeightPx: () -> Float,
    gutterWidth: Dp = 0.dp,
    gutterBg: Color = Color.Transparent,
    gutterDividerColor: Color = Color.Transparent,
    gutterTextStyle: TextStyle = style,
    gutterPadEnd: Dp = 6.dp,
    lineNumberAt: ((Int) -> String)? = null,
    contentPaddingHorizontal: Dp = 12.dp,
    contentPaddingVertical: Dp = 8.dp,
    modifier: Modifier = Modifier,
    fontSizeSp: Int? = null,
    startLineNumber: Int = 1,
    focusLineRange: IntRange? = null,
    focusHighlightColor: Color = codeFocusHighlightColor(colors),
    focusBarColor: Color = codeFocusBarColor(colors),
) {
    val effectiveStyle = remember(style, fontSizeSp) {
        if (fontSizeSp != null) style.copy(fontSize = fontSizeSp.sp, lineHeight = codeLineHeightSp(fontSizeSp)) else style
    }
    val effectiveGutterStyle = remember(gutterTextStyle, effectiveStyle, fontSizeSp) {
        val baseSp = fontSizeSp ?: if (effectiveStyle.fontSize.isSp) effectiveStyle.fontSize.value.roundToInt() else 14
        gutterTextStyle.copy(
            fontSize = codeGutterFontSizeSp(baseSp),
            lineHeight = effectiveStyle.lineHeight,
            fontFeatureSettings = "tnum",
        )
    }
    val focusGutterStyle = remember(effectiveGutterStyle, focusBarColor) {
        effectiveGutterStyle.copy(color = focusBarColor)
    }
    val dark = codePaletteDark(colors)
    val palette = codePalette(dark)
    val safeEnd = visibleEnd.coerceIn(0, code.length)
    val lineTable = remember(code) { buildCodeLineTable(code) }
    val revealedLineCount = remember(lineTable, safeEnd) { countRevealedLines(lineTable, safeEnd) }
    val tokenIndex = rememberCodeTokenIndex(code, language, streamingHint)
    val hasGutter = lineNumberAt != null && gutterWidth > 0.dp
    val showDivider = hasGutter && gutterDividerColor.alpha > 0f
    val gutterMeasurer = if (hasGutter) rememberTextMeasurer(cacheSize = 256) else null

    if (lineTable.isShort) {
        val spanFingerprint = tokenIndex?.chunkSpanFingerprint(0, safeEnd) ?: NO_TOKEN_INDEX_FINGERPRINT
        val annotated = remember(code, safeEnd, spanFingerprint, dark) {
            if (tokenIndex != null) {
                tokenIndex.slice(code, 0, safeEnd, palette)
            } else {
                AnnotatedString(if (safeEnd == code.length) code else code.substring(0, safeEnd))
            }
        }
        val metrics = rememberCodeTextMetrics(effectiveStyle)
        val codeLayoutState = remember(code, effectiveStyle) { mutableStateOf<TextLayoutResult?>(null) }
        val expectedTextHeightPx = expectedNoWrapChunkHeightPx(revealedLineCount, metrics)
        var measuredTextHeightPx by remember(code, safeEnd, effectiveStyle) { mutableIntStateOf(expectedTextHeightPx) }
        Row(modifier.fillMaxWidth()) {
            if (hasGutter) {
                val dividerDp = if (showDivider) 1.dp else 0.dp
                val density = LocalDensity.current
                val totalHeightDp = remember(measuredTextHeightPx, contentPaddingVertical, density) {
                    val padTotalPx = with(density) { (contentPaddingVertical * 2).roundToPx().toLong() }
                    with(density) { clampSafeLayoutHeightPx(measuredTextHeightPx.toLong() + padTotalPx).toDp() }
                }
                Spacer(
                    Modifier
                        .width(gutterWidth + dividerDp)
                        .height(totalHeightDp)
                        .drawBehind {
                            val gutterW = gutterWidth.toPx()
                            val padV = contentPaddingVertical.toPx()
                            val padH = gutterPadEnd.toPx()
                            val barW = 2.dp.toPx()
                            val fallbackH = metrics.lineStepPx.toFloat()
                            if (gutterBg.alpha > 0f) {
                                drawRect(gutterBg, Offset.Zero, Size(gutterW, size.height))
                            }
                            val layout = codeLayoutState.value?.takeIf { it.layoutInput.text.length == annotated.length }
                            val measurer = gutterMeasurer!!
                            for (idx in 0 until revealedLineCount) {
                                val focused = focusLineRange != null && (startLineNumber + idx) in focusLineRange
                                val top = if (layout != null && idx < layout.lineCount) padV + layout.getLineTop(idx) else padV + idx * fallbackH
                                val bottom = if (layout != null && idx < layout.lineCount) padV + layout.getLineBottom(idx) else top + fallbackH
                                if (focused) {
                                    val rowH = (bottom - top).coerceAtLeast(1f)
                                    drawRect(focusHighlightColor, Offset(0f, top), Size(gutterW, rowH))
                                    drawRect(focusBarColor, Offset(0f, top), Size(barW, rowH))
                                }
                                val label = lineNumberAt!!(idx)
                                if (label.isEmpty()) continue
                                val m = measurer.measure(
                                    label,
                                    style = if (focused) focusGutterStyle else effectiveGutterStyle,
                                    softWrap = false,
                                    maxLines = 1,
                                )
                                val x = (gutterW - padH - m.size.width).coerceAtLeast(2f)
                                val y = if (layout != null && idx < layout.lineCount) {
                                    padV + layout.getLineBaseline(idx) - m.firstBaseline
                                } else {
                                    padV + idx * fallbackH + (fallbackH - m.size.height) / 2f
                                }
                                drawText(m, topLeft = Offset(x, y))
                            }
                            if (showDivider) {
                                drawRect(gutterDividerColor, Offset(gutterW, 0f), Size(1.dp.toPx(), size.height))
                            }
                        },
                )
            }
            Box(
                Modifier
                    .weight(1f)
                    .then(
                        if (focusLineRange != null) {
                            Modifier.drawBehind {
                                val padV = contentPaddingVertical.toPx()
                                val fallbackH = metrics.lineStepPx.toFloat()
                                val layout = codeLayoutState.value?.takeIf { it.layoutInput.text.length == annotated.length }
                                for (idx in 0 until revealedLineCount) {
                                    if ((startLineNumber + idx) !in focusLineRange) continue
                                    val top = if (layout != null && idx < layout.lineCount) padV + layout.getLineTop(idx) else padV + idx * fallbackH
                                    val bottom = if (layout != null && idx < layout.lineCount) padV + layout.getLineBottom(idx) else top + fallbackH
                                    drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, (bottom - top).coerceAtLeast(1f)))
                                }
                            }
                        } else {
                            Modifier
                        },
                    )
                    .padding(horizontal = contentPaddingHorizontal, vertical = contentPaddingVertical),
            ) {
                ConditionalLumaSelectionContainer {
                    Text(
                        text = annotated,
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(hScroll, overscrollEffect = null),
                        fontFamily = effectiveStyle.fontFamily,
                        style = effectiveStyle,
                        softWrap = false,
                        onTextLayout = { layout ->
                            codeLayoutState.value = layout
                            if (layout.size.height != measuredTextHeightPx) {
                                measuredTextHeightPx = layout.size.height
                            }
                        },
                    )
                }
            }
        }
        return
    }

    val metrics = rememberCodeTextMetrics(effectiveStyle)
    val density = LocalDensity.current
    val padHPx = with(density) { contentPaddingHorizontal.roundToPx() }
    val padVPx = with(density) { contentPaddingVertical.roundToPx() }
    val gutterWidthPx = with(density) { gutterWidth.roundToPx() }
    val dividerWidthPx = if (showDivider) with(density) { 1.dp.roundToPx().coerceAtLeast(1) } else 0
    val lineStepPx = metrics.lineStepPx
    val oneLinePx = metrics.oneLinePx
    val totalLines = lineTable.lineCount
    val widestLineWidthPx = rememberWidestLineWidthPx(lineTable, effectiveStyle)
    val chunkLayouts = remember(lineTable, effectiveStyle) { ChunkLayoutRegistry() }
    val uniformChunks = remember(lineTable) {
        val count = (lineTable.lineCount + CODE_CHUNK_LINES - 1) / CODE_CHUNK_LINES
        List(count) { c ->
            val startLine = c * CODE_CHUNK_LINES
            val endLine = minOf(startLine + CODE_CHUNK_LINES, lineTable.lineCount)
            CodeChunk(
                index = c,
                startLine = startLine,
                endLineExclusive = endLine,
                startChar = lineTable.lineStarts[startLine],
                endChar = lineTable.lineEnds[endLine - 1],
            )
        }
    }
    val layoutState = remember(totalLines, lineStepPx, oneLinePx, effectiveStyle) {
        UniformChunkLayoutState(totalLines, lineStepPx, oneLinePx)
    }
    val activeRange by remember(layoutState, lineStepPx, padVPx, revealedLineCount) {
        derivedStateOf {
            val top = viewportTopPx()
            val viewH = viewportHeightPx().coerceAtLeast(lineStepPx * 4f)
            val overscan = maxOf(viewH * 0.75f, lineStepPx * 8f)
            layoutState.visibleRange(top - overscan - padVPx, top + viewH + overscan - padVPx, revealedLineCount)
        }
    }
    val firstChunk = unpackInt1(activeRange)
    val lastChunk = unpackInt2(activeRange)

    Row(modifier.fillMaxWidth()) {
        if (hasGutter) {
            Layout(
                content = {
                    if (firstChunk >= 0 && lastChunk >= firstChunk) {
                        for (chunkIdx in firstChunk..lastChunk) {
                            val chunk = uniformChunks[chunkIdx]
                            val revealedInChunk = (minOf(chunk.endLineExclusive, revealedLineCount) - chunk.startLine).coerceAtLeast(0)
                            key(chunkIdx) {
                                val layoutSlot = chunkLayouts.slot(chunkIdx)
                                val chunkHeightPx = clampSafeLayoutHeightPx(layoutState.revealedChunkHeightPx(chunkIdx, revealedLineCount))
                                Spacer(
                                    Modifier
                                        .width(gutterWidth)
                                        .height(with(density) { chunkHeightPx.toDp() })
                                        .drawBehind {
                                            val gutterW = gutterWidth.toPx()
                                            val padH = gutterPadEnd.toPx()
                                            val barW = 2.dp.toPx()
                                            val fallbackH = lineStepPx.toFloat()
                                            val chunkLayout = layoutSlot.value
                                            val measurer = gutterMeasurer!!
                                            for (localIdx in 0 until revealedInChunk) {
                                                val globalIdx = chunk.startLine + localIdx
                                                val focused = focusLineRange != null && (startLineNumber + globalIdx) in focusLineRange
                                                val top = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineTop(localIdx) else localIdx * fallbackH
                                                val bottom = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineBottom(localIdx) else top + fallbackH
                                                if (focused) {
                                                    val rowH = (bottom - top).coerceAtLeast(1f)
                                                    drawRect(focusHighlightColor, Offset(0f, top), Size(gutterW, rowH))
                                                    drawRect(focusBarColor, Offset(0f, top), Size(barW, rowH))
                                                }
                                                val label = lineNumberAt!!(globalIdx)
                                                if (label.isEmpty()) continue
                                                val m = measurer.measure(
                                                    label,
                                                    style = if (focused) focusGutterStyle else effectiveGutterStyle,
                                                    softWrap = false,
                                                    maxLines = 1,
                                                )
                                                val x = (gutterW - padH - m.size.width).coerceAtLeast(2f)
                                                val y = if (chunkLayout != null && localIdx < chunkLayout.lineCount) {
                                                    chunkLayout.getLineBaseline(localIdx) - m.firstBaseline
                                                } else {
                                                    localIdx * fallbackH + (fallbackH - m.size.height) / 2f
                                                }
                                                drawText(m, topLeft = Offset(x, y))
                                            }
                                        },
                                )
                            }
                        }
                    }
                },
                modifier = Modifier.drawBehind {
                    if (gutterBg.alpha > 0f) {
                        drawRect(gutterBg, Offset.Zero, Size(gutterWidthPx.toFloat(), size.height))
                    }
                    if (showDivider) {
                        drawRect(gutterDividerColor, Offset(gutterWidthPx.toFloat(), 0f), Size(dividerWidthPx.toFloat(), size.height))
                    }
                },
            ) { measurables, _ ->
                val safeGutterWidth = clampSafeLayoutWidthPx(gutterWidthPx + dividerWidthPx)
                val heightWidthHint = maxOf(safeGutterWidth, widestLineWidthPx + padHPx * 2)
                val totalHeightPx = clampSafeLayoutHeightPx(padVPx.toLong() * 2L + layoutState.totalRevealedHeightPx(revealedLineCount).toLong(), heightWidthHint)
                val placeables = measurables.map { it.measure(Constraints(maxWidth = gutterWidthPx)) }
                layout(safeGutterWidth, totalHeightPx) {
                    for (i in placeables.indices) {
                        val y = padVPx + layoutState.chunkTopPx(firstChunk + i)
                        if (y < totalHeightPx) {
                            placeables[i].placeRelative(0, y)
                        }
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val viewportCodeWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 300.dp.roundToPx() }
            val minInnerTextWidthPx = maxOf((viewportCodeWidthPx - padHPx * 2).coerceAtLeast(1), widestLineWidthPx)
            val contentWidthPx = minInnerTextWidthPx + padHPx * 2
            Box(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(hScroll, overscrollEffect = null),
            ) {
                ConditionalLumaSelectionContainer(allowSelectAll = false) {
                    Layout(
                        content = {
                            if (firstChunk >= 0 && lastChunk >= firstChunk) {
                                for (chunkIdx in firstChunk..lastChunk) {
                                    val chunk = uniformChunks[chunkIdx]
                                    val chunkEndChar = minOf(chunk.endChar, safeEnd).coerceAtLeast(chunk.startChar)
                                    key(chunkIdx) {
                                        val layoutSlot = chunkLayouts.slot(chunkIdx)
                                        DisposableEffect(chunkLayouts, chunkIdx, layoutSlot) {
                                            onDispose { chunkLayouts.release(chunkIdx, layoutSlot) }
                                        }
                                        val chunkText = remember(code, chunk.startChar, chunkEndChar) {
                                            if (chunk.startChar >= chunkEndChar) "" else code.substring(chunk.startChar, chunkEndChar)
                                        }
                                        val spanFingerprint = tokenIndex?.chunkSpanFingerprint(chunk.startChar, chunkEndChar) ?: NO_TOKEN_INDEX_FINGERPRINT
                                        val annotated = remember(chunkText, chunk.startChar, chunkEndChar, spanFingerprint, dark) {
                                            if (tokenIndex != null) {
                                                tokenIndex.slice(code, chunk.startChar, chunkEndChar, palette)
                                            } else {
                                                AnnotatedString(chunkText)
                                            }
                                        }
                                        Text(
                                            text = annotated,
                                            fontFamily = effectiveStyle.fontFamily,
                                            style = effectiveStyle,
                                            softWrap = false,
                                            onTextLayout = { layoutSlot.value = it },
                                        )
                                    }
                                }
                            }
                        },
                        modifier = if (focusLineRange != null) {
                            Modifier.drawBehind {
                                layoutState.layoutVersion
                                if (firstChunk >= 0 && lastChunk >= firstChunk) {
                                    val fallbackH = lineStepPx.toFloat()
                                    for (chunkIdx in firstChunk..lastChunk) {
                                        val chunk = uniformChunks[chunkIdx]
                                        val revealedInChunk = (minOf(chunk.endLineExclusive, revealedLineCount) - chunk.startLine).coerceAtLeast(0)
                                        val chunkOriginY = padVPx.toFloat() + layoutState.chunkTopPx(chunkIdx).toFloat()
                                        val layout = chunkLayouts.slot(chunkIdx).value
                                        for (localIdx in 0 until revealedInChunk) {
                                            val globalIdx = chunk.startLine + localIdx
                                            if ((startLineNumber + globalIdx) !in focusLineRange) continue
                                            val top = chunkOriginY + if (layout != null && localIdx < layout.lineCount) layout.getLineTop(localIdx) else localIdx * fallbackH
                                            val bottom = chunkOriginY + if (layout != null && localIdx < layout.lineCount) layout.getLineBottom(localIdx) else (localIdx + 1) * fallbackH
                                            drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, (bottom - top).coerceAtLeast(1f)))
                                        }
                                    }
                                }
                            }
                        } else {
                            Modifier
                        },
                    ) { measurables, _ ->
                        val childConstraints = Constraints(
                            minWidth = minInnerTextWidthPx,
                            maxWidth = Constraints.Infinity,
                            minHeight = 0,
                            maxHeight = Constraints.Infinity,
                        )
                        var widestMeasured = minInnerTextWidthPx
                        val placeables = measurables.mapIndexed { offset, measurable ->
                            val chunkIdx = firstChunk + offset
                            val chunk = uniformChunks[chunkIdx]
                            val p = measurable.measure(childConstraints)
                            if (p.width > widestMeasured) widestMeasured = p.width
                            val fullChunk = revealedLineCount >= chunk.endLineExclusive && safeEnd >= chunk.endChar
                            layoutState.recordMeasured(chunkIdx, p.height, fullChunk)
                            p
                        }
                        val finalWidth = clampSafeLayoutWidthPx(maxOf(contentWidthPx, widestMeasured + padHPx * 2))
                        val finalHeight = clampSafeLayoutHeightPx(padVPx.toLong() * 2L + layoutState.totalRevealedHeightPx(revealedLineCount).toLong(), finalWidth)
                        layout(finalWidth, finalHeight) {
                            for (i in placeables.indices) {
                                val y = padVPx + layoutState.chunkTopPx(firstChunk + i)
                                if (y < finalHeight) {
                                    placeables[i].placeRelative(padHPx, y)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberDiffWidestLineWidthPx(
    hunks: List<ProcessEditHunk>,
    style: TextStyle,
): Int {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val fontFamilyResolver = LocalFontFamilyResolver.current
    return remember(hunks, style, density, layoutDirection, fontFamilyResolver) {
        var bestLine: String? = null
        var bestCols = -1
        var secondLine: String? = null
        var secondCols = -1
        for (hunk in hunks) {
            for (dLine in hunk.diffLines) {
                val cols = estimateVisualColumns(dLine.text, 0, dLine.text.length) + 2
                if (cols > bestCols) {
                    secondCols = bestCols
                    secondLine = bestLine
                    bestCols = cols
                    bestLine = "+ " + dLine.text
                } else if (cols > secondCols) {
                    secondCols = cols
                    secondLine = "+ " + dLine.text
                }
            }
        }
        val measurer = TextMeasurer(fontFamilyResolver, density, layoutDirection, cacheSize = 4)
        var maxWidth = 0
        bestLine?.let {
            maxWidth = maxOf(maxWidth, measurer.measure(it, style = style, softWrap = false, maxLines = 1).size.width)
        }
        secondLine?.let {
            maxWidth = maxOf(maxWidth, measurer.measure(it, style = style, softWrap = false, maxLines = 1).size.width)
        }
        maxWidth
    }
}

private fun isDiffLineFocused(line: DiffLine, focusLineRange: IntRange?): Boolean {
    if (focusLineRange == null) return false
    val target = line.newLine ?: line.oldLine ?: return false
    return target in focusLineRange
}

internal fun computeDiffChunkLineOffsets(
    diffLines: List<DiffLine>,
    startLine: Int = 0,
    endLine: Int = diffLines.size,
): Pair<IntArray, IntArray> {
    val count = (endLine - startLine).coerceAtLeast(0)
    val starts = IntArray(count)
    val ends = IntArray(count)
    var pos = 0
    for (localIdx in 0 until count) {
        if (localIdx > 0) pos += 1
        starts[localIdx] = pos
        pos += 2 + diffLines[startLine + localIdx].text.length
        ends[localIdx] = pos
    }
    return starts to ends
}

private class WrappedDiffChunkLayoutState(
    val diffLines: List<DiffLine>,
    val colsPerLine: Int,
    val lineStepPx: Int,
) {
    val chunkCount: Int = if (diffLines.isEmpty()) 0 else (diffLines.size + CODE_CHUNK_LINES - 1) / CODE_CHUNK_LINES
    var layoutVersion by mutableIntStateOf(0)
        private set
    private val estimatedHeights = IntArray(chunkCount)
    private val measuredHeights = IntArray(chunkCount) { -1 }
    private val prefixTops = IntArray(chunkCount + 1)

    init {
        for (c in 0 until chunkCount) {
            val startLine = c * CODE_CHUNK_LINES
            val endLine = minOf(startLine + CODE_CHUNK_LINES, diffLines.size)
            var visualLines = 0
            for (idx in startLine until endLine) {
                val cols = estimateVisualColumns(diffLines[idx].text, 0, diffLines[idx].text.length) + 2
                visualLines += if (cols <= colsPerLine) 1 else ((cols - 1) / colsPerLine) + 1
            }
            estimatedHeights[c] = (visualLines.coerceAtLeast(1) * lineStepPx).coerceAtLeast(lineStepPx)
        }
        rebuildPrefixTops(0)
    }

    private fun heightAt(chunkIdx: Int): Int {
        val measured = measuredHeights[chunkIdx]
        return if (measured >= 0) measured else estimatedHeights[chunkIdx]
    }

    private fun rebuildPrefixTops(fromChunk: Int) {
        var acc = prefixTops[fromChunk]
        for (i in fromChunk until chunkCount) {
            acc += heightAt(i)
            prefixTops[i + 1] = acc
        }
    }

    fun chunkTopPx(chunkIdx: Int): Int = prefixTops[chunkIdx]

    fun totalHeightPx(): Int {
        layoutVersion
        return if (chunkCount <= 0) 0 else prefixTops[chunkCount]
    }

    fun recordMeasured(chunkIdx: Int, heightPx: Int) {
        val clamped = heightPx.coerceAtLeast(lineStepPx)
        val oldHeight = heightAt(chunkIdx)
        if (measuredHeights[chunkIdx] != clamped) {
            measuredHeights[chunkIdx] = clamped
            if (clamped != oldHeight) {
                rebuildPrefixTops(chunkIdx)
                layoutVersion++
            }
        }
    }

    fun visibleRange(visTop: Float, visBottom: Float): Long {
        layoutVersion
        if (chunkCount <= 0) return EMPTY_CHUNK_RANGE
        return prefixTopsVisibleRange(prefixTops, chunkCount - 1, prefixTops[chunkCount].toFloat(), visTop, visBottom)
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawDiffGutterLine(
    dLine: DiffLine,
    top: Float,
    rowH: Float,
    baselineY: Float?,
    gutterW: Float,
    barW: Float,
    colPad: Float,
    addGutterBg: Color,
    addBarColor: Color,
    delGutterBg: Color,
    delBarColor: Color,
    focusLineRange: IntRange?,
    focusHighlightColor: Color,
    focusBarColor: Color,
    gutterNumStyle: TextStyle,
    addGutterStyle: TextStyle,
    delGutterStyle: TextStyle,
    gutterMeasurer: TextMeasurer,
) {
    when (dLine.kind) {
        DiffLineKind.ADDITION -> {
            drawRect(addGutterBg, Offset(0f, top), Size(gutterW, rowH))
            drawRect(addBarColor, Offset(0f, top), Size(barW, rowH))
        }
        DiffLineKind.DELETION -> {
            drawRect(delGutterBg, Offset(0f, top), Size(gutterW, rowH))
            drawRect(delBarColor, Offset(0f, top), Size(barW, rowH))
        }
        DiffLineKind.CONTEXT -> Unit
    }
    if (isDiffLineFocused(dLine, focusLineRange)) {
        drawRect(focusHighlightColor, Offset(0f, top), Size(gutterW, rowH))
        drawRect(focusBarColor, Offset(0f, top), Size(barW, rowH))
    }
    diffDisplayLineNumber(dLine)?.let { lineNum ->
        val numStyle = when (dLine.kind) {
            DiffLineKind.DELETION -> delGutterStyle
            DiffLineKind.ADDITION -> addGutterStyle
            DiffLineKind.CONTEXT -> gutterNumStyle
        }
        val m = gutterMeasurer.measure(lineNum.toString(), style = numStyle, softWrap = false, maxLines = 1)
        val x = (gutterW - colPad - m.size.width).coerceAtLeast(barW + 2f)
        val y = if (baselineY != null) baselineY - m.firstBaseline else top + (rowH - m.size.height) / 2f
        drawText(m, topLeft = Offset(x, y))
    }
}

@Composable
internal fun ViewportDiffHunkView(
    diffLines: List<DiffLine>,
    language: String,
    colors: ColorScheme,
    codeStyle: TextStyle,
    gutterNumStyle: TextStyle,
    gutterWidthDp: Dp,
    gutterDefaultBg: Color,
    borderColor: Color,
    addGutterBg: Color,
    addRowBg: Color,
    addBarColor: Color,
    delGutterBg: Color,
    delRowBg: Color,
    delBarColor: Color,
    vPad: Dp,
    hScroll: ScrollState,
    minCodeContentWidthPx: Int,
    viewportTopPx: () -> Float,
    viewportHeightPx: () -> Float,
    gutterMeasurer: TextMeasurer,
    modifier: Modifier = Modifier,
    softWrap: Boolean = false,
    fontSizeSp: Int? = null,
    focusLineRange: IntRange? = null,
    focusHighlightColor: Color = codeFocusHighlightColor(colors),
    focusBarColor: Color = codeFocusBarColor(colors),
    addEmphasisBg: Color = diffEmphasisBgColor(addBarColor, codePaletteDark(colors)),
    delEmphasisBg: Color = diffEmphasisBgColor(delBarColor, codePaletteDark(colors)),
) {
    val effectiveCodeStyle = remember(codeStyle, fontSizeSp) {
        if (fontSizeSp != null) codeStyle.copy(fontSize = fontSizeSp.sp, lineHeight = codeLineHeightSp(fontSizeSp)) else codeStyle
    }
    val effectiveGutterStyle = remember(gutterNumStyle, effectiveCodeStyle, fontSizeSp) {
        val baseSp = fontSizeSp ?: if (effectiveCodeStyle.fontSize.isSp) effectiveCodeStyle.fontSize.value.roundToInt() else 14
        gutterNumStyle.copy(
            fontSize = codeGutterFontSizeSp(baseSp),
            lineHeight = effectiveCodeStyle.lineHeight,
            fontFeatureSettings = "tnum",
        )
    }
    val delGutterStyle = remember(effectiveGutterStyle, delBarColor) {
        effectiveGutterStyle.copy(color = delBarColor.copy(alpha = 0.80f))
    }
    val addGutterStyle = remember(effectiveGutterStyle, addBarColor) {
        effectiveGutterStyle.copy(color = addBarColor.copy(alpha = 0.88f))
    }
    val intraline = rememberIntralineDiff(diffLines)
    if (softWrap) {
        ViewportWrappedDiffHunkView(
            diffLines = diffLines,
            language = language,
            colors = colors,
            codeStyle = effectiveCodeStyle,
            gutterNumStyle = effectiveGutterStyle,
            addGutterStyle = addGutterStyle,
            delGutterStyle = delGutterStyle,
            gutterWidthDp = gutterWidthDp,
            gutterDefaultBg = gutterDefaultBg,
            borderColor = borderColor,
            addGutterBg = addGutterBg,
            addRowBg = addRowBg,
            addBarColor = addBarColor,
            addEmphasisBg = addEmphasisBg,
            delGutterBg = delGutterBg,
            delRowBg = delRowBg,
            delBarColor = delBarColor,
            delEmphasisBg = delEmphasisBg,
            intraline = intraline,
            vPad = vPad,
            viewportTopPx = viewportTopPx,
            viewportHeightPx = viewportHeightPx,
            gutterMeasurer = gutterMeasurer,
            focusLineRange = focusLineRange,
            focusHighlightColor = focusHighlightColor,
            focusBarColor = focusBarColor,
            modifier = modifier,
        )
        return
    }
    val dark = codePaletteDark(colors)
    val palette = codePalette(dark)
    val metrics = rememberCodeTextMetrics(effectiveCodeStyle)
    val density = LocalDensity.current
    val lineStepPx = metrics.lineStepPx
    val totalLines = diffLines.size
    val totalChars = remember(diffLines) { diffLines.sumOf { it.text.length + 3 } }
    val diffIndex = rememberDiffTokenIndex(diffLines, language)
    val padVPx = with(density) { vPad.roundToPx() }
    val padHPx = with(density) { 8.dp.roundToPx() }
    val gutterWidthPx = with(density) { gutterWidthDp.roundToPx() }
    val dividerWidthPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }
    val isShort = totalLines <= CODE_WINDOW_THRESHOLD_LINES && totalChars <= CODE_WINDOW_THRESHOLD_CHARS

    if (isShort) {
        val annotated = remember(diffLines, diffIndex, dark) {
            diffIndex?.sliceLines(0, diffLines.size, palette) ?: plainDiffAnnotated(diffLines, 0, diffLines.size)
        }
        var codeLayout by remember(diffLines, effectiveCodeStyle) { mutableStateOf<TextLayoutResult?>(null) }
        val totalHeightDp = remember(codeLayout, totalLines, lineStepPx, vPad, density) {
            val textH = codeLayout?.size?.height?.toLong() ?: (totalLines.toLong() * lineStepPx.toLong())
            val padTotalPx = with(density) { (vPad * 2).roundToPx().toLong() }
            with(density) { clampSafeLayoutHeightPx(textH + padTotalPx).toDp() }
        }
        Row(modifier.fillMaxWidth()) {
            Spacer(
                Modifier
                    .width(gutterWidthDp + 1.dp)
                    .height(totalHeightDp)
                    .drawBehind {
                        val padPx = vPad.toPx()
                        val barW = 2.dp.toPx()
                        val gutterW = gutterWidthDp.toPx()
                        val dividerW = 1.dp.toPx()
                        val colPad = 4.dp.toPx()
                        val fallbackH = lineStepPx.toFloat()
                        val layout = codeLayout
                        drawRect(gutterDefaultBg, Offset.Zero, Size(gutterW, size.height))
                        for (idx in diffLines.indices) {
                            val dLine = diffLines[idx]
                            val top = if (layout != null && idx < layout.lineCount) padPx + layout.getLineTop(idx) else padPx + idx * fallbackH
                            val bottom = if (layout != null && idx < layout.lineCount) padPx + layout.getLineBottom(idx) else top + fallbackH
                            val rowH = (bottom - top).coerceAtLeast(1f)
                            val baselineY = if (layout != null && idx < layout.lineCount) padPx + layout.getLineBaseline(idx) else null
                            drawDiffGutterLine(
                                dLine = dLine,
                                top = top,
                                rowH = rowH,
                                baselineY = baselineY,
                                gutterW = gutterW,
                                barW = barW,
                                colPad = colPad,
                                addGutterBg = addGutterBg,
                                addBarColor = addBarColor,
                                delGutterBg = delGutterBg,
                                delBarColor = delBarColor,
                                focusLineRange = focusLineRange,
                                focusHighlightColor = focusHighlightColor,
                                focusBarColor = focusBarColor,
                                gutterNumStyle = effectiveGutterStyle,
                                addGutterStyle = addGutterStyle,
                                delGutterStyle = delGutterStyle,
                                gutterMeasurer = gutterMeasurer,
                            )
                        }
                        drawRect(borderColor, Offset(gutterW, 0f), Size(dividerW, size.height))
                    },
            )
            BoxWithConstraints(Modifier.weight(1f)) {
                val viewportCodeWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 260.dp.roundToPx() }
                val minWidthDp = with(density) { clampSafeLayoutWidthPx(maxOf(viewportCodeWidthPx, minCodeContentWidthPx + padHPx * 2)).toDp() }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(hScroll, overscrollEffect = null),
                ) {
                    ConditionalLumaSelectionContainer {
                        Box(
                            Modifier
                                .widthIn(min = minWidthDp)
                                .drawBehind {
                                    val padPx = vPad.toPx()
                                    val padStartPx = 8.dp.toPx()
                                    val cornerPx = 3.dp.toPx()
                                    val fallbackH = lineStepPx.toFloat()
                                    val layout = codeLayout
                                    for (idx in diffLines.indices) {
                                        val dLine = diffLines[idx]
                                        val focused = isDiffLineFocused(dLine, focusLineRange)
                                        val rowBg = when (dLine.kind) {
                                            DiffLineKind.ADDITION -> addRowBg
                                            DiffLineKind.DELETION -> delRowBg
                                            DiffLineKind.CONTEXT -> if (focused) focusHighlightColor else continue
                                        }
                                        val top = if (layout != null && idx < layout.lineCount) padPx + layout.getLineTop(idx) else padPx + idx * fallbackH
                                        val bottom = if (layout != null && idx < layout.lineCount) padPx + layout.getLineBottom(idx) else top + fallbackH
                                        val rowH = (bottom - top).coerceAtLeast(1f)
                                        drawRect(rowBg, Offset(0f, top), Size(size.width, rowH))
                                        if (focused && dLine.kind != DiffLineKind.CONTEXT) {
                                            drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, rowH))
                                        }
                                        if (layout != null && idx < layout.lineCount && dLine.kind != DiffLineKind.CONTEXT && intraline.hasRanges(idx)) {
                                            val emphasis = if (dLine.kind == DiffLineKind.ADDITION) addEmphasisBg else delEmphasisBg
                                            drawIntralineEmphasis(
                                                layout = layout,
                                                intraline = intraline,
                                                globalLineIdx = idx,
                                                lineStartInText = layout.getLineStart(idx),
                                                lineEndInText = layout.getLineEnd(idx, visibleEnd = false),
                                                prefixChars = 2,
                                                emphasisColor = emphasis,
                                                padStartPx = padStartPx,
                                                padTopPx = padPx,
                                                cornerRadiusPx = cornerPx,
                                            )
                                        }
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = vPad),
                        ) {
                            Text(
                                text = annotated,
                                fontFamily = effectiveCodeStyle.fontFamily,
                                style = effectiveCodeStyle,
                                softWrap = false,
                                onTextLayout = { codeLayout = it },
                            )
                        }
                    }
                }
            }
        }
        return
    }

    val oneLinePx = metrics.oneLinePx
    val chunkLayouts = remember(diffLines, effectiveCodeStyle) { ChunkLayoutRegistry() }
    val layoutState = remember(totalLines, lineStepPx, oneLinePx, effectiveCodeStyle) {
        UniformChunkLayoutState(totalLines, lineStepPx, oneLinePx)
    }
    val activeRange by remember(layoutState, lineStepPx, padVPx) {
        derivedStateOf {
            val top = viewportTopPx()
            val viewH = viewportHeightPx().coerceAtLeast(lineStepPx * 4f)
            val overscan = maxOf(viewH * 0.75f, lineStepPx * 8f)
            layoutState.visibleRange(top - overscan - padVPx, top + viewH + overscan - padVPx)
        }
    }
    val firstChunk = unpackInt1(activeRange)
    val lastChunk = unpackInt2(activeRange)

    Row(modifier.fillMaxWidth()) {
        Layout(
            content = {
                if (firstChunk >= 0 && lastChunk >= firstChunk) {
                    for (chunkIdx in firstChunk..lastChunk) {
                        val startLine = chunkIdx * CODE_CHUNK_LINES
                        val endLine = minOf(startLine + CODE_CHUNK_LINES, totalLines)
                        val chunkLinesCount = endLine - startLine
                        val chunkHeightPx = clampSafeLayoutHeightPx(layoutState.chunkHeightPx(chunkIdx))
                        key(chunkIdx) {
                            val layoutSlot = chunkLayouts.slot(chunkIdx)
                            Spacer(
                                Modifier
                                    .width(gutterWidthDp)
                                    .height(with(density) { chunkHeightPx.toDp() })
                                    .drawBehind {
                                        val barW = 2.dp.toPx()
                                        val gutterW = gutterWidthDp.toPx()
                                        val colPad = 4.dp.toPx()
                                        val fallbackH = lineStepPx.toFloat()
                                        val chunkLayout = layoutSlot.value
                                        for (localIdx in 0 until chunkLinesCount) {
                                            val dLine = diffLines[startLine + localIdx]
                                            val top = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineTop(localIdx) else localIdx * fallbackH
                                            val bottom = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineBottom(localIdx) else top + fallbackH
                                            val rowH = (bottom - top).coerceAtLeast(1f)
                                            val baselineY = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineBaseline(localIdx) else null
                                            drawDiffGutterLine(
                                                dLine = dLine,
                                                top = top,
                                                rowH = rowH,
                                                baselineY = baselineY,
                                                gutterW = gutterW,
                                                barW = barW,
                                                colPad = colPad,
                                                addGutterBg = addGutterBg,
                                                addBarColor = addBarColor,
                                                delGutterBg = delGutterBg,
                                                delBarColor = delBarColor,
                                                focusLineRange = focusLineRange,
                                                focusHighlightColor = focusHighlightColor,
                                                focusBarColor = focusBarColor,
                                                gutterNumStyle = effectiveGutterStyle,
                                                addGutterStyle = addGutterStyle,
                                                delGutterStyle = delGutterStyle,
                                                gutterMeasurer = gutterMeasurer,
                                            )
                                        }
                                    },
                            )
                        }
                    }
                }
            },
            modifier = Modifier.drawBehind {
                drawRect(gutterDefaultBg, Offset.Zero, Size(gutterWidthPx.toFloat(), size.height))
                drawRect(borderColor, Offset(gutterWidthPx.toFloat(), 0f), Size(dividerWidthPx.toFloat(), size.height))
            },
        ) { measurables, _ ->
            val safeGutterW = clampSafeLayoutWidthPx(gutterWidthPx + dividerWidthPx)
            val heightWidthHint = maxOf(safeGutterW, minCodeContentWidthPx + padHPx * 2)
            val totalHeightPx = clampSafeLayoutHeightPx(padVPx.toLong() * 2L + layoutState.totalHeightPx().toLong(), heightWidthHint)
            val placeables = measurables.map { it.measure(Constraints(maxWidth = gutterWidthPx)) }
            layout(safeGutterW, totalHeightPx) {
                for (i in placeables.indices) {
                    val y = padVPx + layoutState.chunkTopPx(firstChunk + i)
                    if (y < totalHeightPx) {
                        placeables[i].placeRelative(0, y)
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f)) {
            val viewportCodeWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 260.dp.roundToPx() }
            val minContentWidthPx = maxOf(viewportCodeWidthPx, minCodeContentWidthPx + padHPx * 2)
            Box(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(hScroll, overscrollEffect = null),
            ) {
                ConditionalLumaSelectionContainer {
                    Layout(
                        content = {
                            if (firstChunk >= 0 && lastChunk >= firstChunk) {
                                for (chunkIdx in firstChunk..lastChunk) {
                                    val startLine = chunkIdx * CODE_CHUNK_LINES
                                    val endLine = minOf(startLine + CODE_CHUNK_LINES, totalLines)
                                    val chunkLinesCount = endLine - startLine
                                    key(chunkIdx) {
                                        val layoutSlot = chunkLayouts.slot(chunkIdx)
                                        DisposableEffect(chunkLayouts, chunkIdx, layoutSlot) {
                                            onDispose { chunkLayouts.release(chunkIdx, layoutSlot) }
                                        }
                                        val rectCache = remember { IntralineRectCache() }
                                        val annotated = remember(diffLines, startLine, endLine, diffIndex, dark) {
                                            diffIndex?.sliceLines(startLine, endLine, palette)
                                                ?: plainDiffAnnotated(diffLines, startLine, endLine)
                                        }
                                        Box(
                                            Modifier
                                                .drawBehind {
                                                    val padStartPx = 8.dp.toPx()
                                                    val cornerPx = 3.dp.toPx()
                                                    val fallbackH = lineStepPx.toFloat()
                                                    val chunkLayout = layoutSlot.value
                                                    for (localIdx in 0 until chunkLinesCount) {
                                                        val globalIdx = startLine + localIdx
                                                        val dLine = diffLines[globalIdx]
                                                        val focused = isDiffLineFocused(dLine, focusLineRange)
                                                        val rowBg = when (dLine.kind) {
                                                            DiffLineKind.ADDITION -> addRowBg
                                                            DiffLineKind.DELETION -> delRowBg
                                                            DiffLineKind.CONTEXT -> if (focused) focusHighlightColor else continue
                                                        }
                                                        val top = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineTop(localIdx) else localIdx * fallbackH
                                                        val bottom = if (chunkLayout != null && localIdx < chunkLayout.lineCount) chunkLayout.getLineBottom(localIdx) else top + fallbackH
                                                        val rowH = (bottom - top).coerceAtLeast(1f)
                                                        drawRect(rowBg, Offset(0f, top), Size(size.width, rowH))
                                                        if (focused && dLine.kind != DiffLineKind.CONTEXT) {
                                                            drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, rowH))
                                                        }
                                                        if (chunkLayout != null && localIdx < chunkLayout.lineCount && dLine.kind != DiffLineKind.CONTEXT && intraline.hasRanges(globalIdx)) {
                                                            val emphasis = if (dLine.kind == DiffLineKind.ADDITION) addEmphasisBg else delEmphasisBg
                                                            drawIntralineEmphasis(
                                                                layout = chunkLayout,
                                                                intraline = intraline,
                                                                globalLineIdx = globalIdx,
                                                                lineStartInText = chunkLayout.getLineStart(localIdx),
                                                                lineEndInText = chunkLayout.getLineEnd(localIdx, visibleEnd = false),
                                                                prefixChars = 2,
                                                                emphasisColor = emphasis,
                                                                padStartPx = padStartPx,
                                                                padTopPx = 0f,
                                                                cornerRadiusPx = cornerPx,
                                                                rectCache = rectCache,
                                                            )
                                                        }
                                                    }
                                                }
                                                .padding(horizontal = 8.dp),
                                        ) {
                                            Text(
                                                text = annotated,
                                                fontFamily = effectiveCodeStyle.fontFamily,
                                                style = effectiveCodeStyle,
                                                softWrap = false,
                                                onTextLayout = { layoutSlot.value = it },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    ) { measurables, _ ->
                        val childConstraints = Constraints(
                            minWidth = minContentWidthPx,
                            maxWidth = Constraints.Infinity,
                            minHeight = 0,
                            maxHeight = Constraints.Infinity,
                        )
                        var widestMeasured = minContentWidthPx
                        val placeables = measurables.mapIndexed { offset, measurable ->
                            val chunkIdx = firstChunk + offset
                            val p = measurable.measure(childConstraints)
                            if (p.width > widestMeasured) widestMeasured = p.width
                            layoutState.recordMeasured(chunkIdx, p.height)
                            p
                        }
                        val finalWidth = clampSafeLayoutWidthPx(maxOf(minContentWidthPx, widestMeasured))
                        val finalHeight = clampSafeLayoutHeightPx(padVPx.toLong() * 2L + layoutState.totalHeightPx().toLong(), finalWidth)
                        layout(finalWidth, finalHeight) {
                            for (i in placeables.indices) {
                                val y = padVPx + layoutState.chunkTopPx(firstChunk + i)
                                if (y < finalHeight) {
                                    placeables[i].placeRelative(0, y)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewportWrappedDiffHunkView(
    diffLines: List<DiffLine>,
    language: String,
    colors: ColorScheme,
    codeStyle: TextStyle,
    gutterNumStyle: TextStyle,
    addGutterStyle: TextStyle,
    delGutterStyle: TextStyle,
    gutterWidthDp: Dp,
    gutterDefaultBg: Color,
    borderColor: Color,
    addGutterBg: Color,
    addRowBg: Color,
    addBarColor: Color,
    addEmphasisBg: Color,
    delGutterBg: Color,
    delRowBg: Color,
    delBarColor: Color,
    delEmphasisBg: Color,
    intraline: IntralineDiffIndex,
    vPad: Dp,
    viewportTopPx: () -> Float,
    viewportHeightPx: () -> Float,
    gutterMeasurer: TextMeasurer,
    focusLineRange: IntRange?,
    focusHighlightColor: Color,
    focusBarColor: Color,
    modifier: Modifier = Modifier,
) {
    val dark = codePaletteDark(colors)
    val palette = codePalette(dark)
    val metrics = rememberCodeTextMetrics(codeStyle)
    val density = LocalDensity.current
    val lineStepPx = metrics.lineStepPx
    val totalLines = diffLines.size
    val totalChars = remember(diffLines) { diffLines.sumOf { it.text.length + 3 } }
    val diffIndex = rememberDiffTokenIndex(diffLines, language)
    val padVPx = with(density) { vPad.roundToPx() }
    val padHPx = with(density) { 8.dp.roundToPx() }
    val gutterWidthPx = with(density) { gutterWidthDp.roundToPx() }
    val dividerWidthPx = with(density) { 1.dp.roundToPx().coerceAtLeast(1) }
    val isShort = totalLines <= CODE_WINDOW_THRESHOLD_LINES && totalChars <= CODE_WINDOW_THRESHOLD_CHARS

    if (isShort) {
        val annotated = remember(diffLines, diffIndex, dark) {
            diffIndex?.sliceLines(0, diffLines.size, palette) ?: plainDiffAnnotated(diffLines, 0, diffLines.size)
        }
        val (lineStarts, lineEnds) = remember(diffLines) { computeDiffChunkLineOffsets(diffLines, 0, diffLines.size) }
        var codeLayout by remember(diffLines, codeStyle) { mutableStateOf<TextLayoutResult?>(null) }
        val totalHeightDp = remember(codeLayout, totalLines, lineStepPx, vPad, density) {
            val textH = codeLayout?.size?.height?.toLong() ?: (totalLines.toLong() * lineStepPx.toLong())
            val padTotalPx = with(density) { (vPad * 2).roundToPx().toLong() }
            with(density) { clampSafeLayoutHeightPx(textH + padTotalPx).toDp() }
        }
        Row(modifier.fillMaxWidth()) {
            Spacer(
                Modifier
                    .width(gutterWidthDp + 1.dp)
                    .height(totalHeightDp)
                    .drawBehind {
                        val padPx = vPad.toPx()
                        val barW = 2.dp.toPx()
                        val gutterW = gutterWidthDp.toPx()
                        val dividerW = 1.dp.toPx()
                        val colPad = 4.dp.toPx()
                        val fallbackH = lineStepPx.toFloat()
                        val layout = codeLayout
                        val hasLayout = layout != null && layout.lineCount > 0
                        val textLen = annotated.length
                        drawRect(gutterDefaultBg, Offset.Zero, Size(gutterW, size.height))
                        for (idx in diffLines.indices) {
                            val dLine = diffLines[idx]
                            val startOff = lineStarts[idx].coerceIn(0, textLen)
                            val endOff = (lineEnds[idx] - 1).coerceIn(startOff, textLen)
                            val firstVL = if (hasLayout) layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1) else idx
                            val lastVL = if (hasLayout) layout!!.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1) else idx
                            val top = if (hasLayout) padPx + layout!!.getLineTop(firstVL) else padPx + idx * fallbackH
                            val bottom = if (hasLayout) padPx + layout!!.getLineBottom(lastVL) else top + fallbackH
                            val rowH = (bottom - top).coerceAtLeast(1f)
                            val baselineY = if (hasLayout) padPx + layout!!.getLineBaseline(firstVL) else null
                            drawDiffGutterLine(
                                dLine = dLine,
                                top = top,
                                rowH = rowH,
                                baselineY = baselineY,
                                gutterW = gutterW,
                                barW = barW,
                                colPad = colPad,
                                addGutterBg = addGutterBg,
                                addBarColor = addBarColor,
                                delGutterBg = delGutterBg,
                                delBarColor = delBarColor,
                                focusLineRange = focusLineRange,
                                focusHighlightColor = focusHighlightColor,
                                focusBarColor = focusBarColor,
                                gutterNumStyle = gutterNumStyle,
                                addGutterStyle = addGutterStyle,
                                delGutterStyle = delGutterStyle,
                                gutterMeasurer = gutterMeasurer,
                            )
                        }
                        drawRect(borderColor, Offset(gutterW, 0f), Size(dividerW, size.height))
                    },
            )
            Box(Modifier.weight(1f)) {
                ConditionalLumaSelectionContainer {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                val padPx = vPad.toPx()
                                val padStartPx = 8.dp.toPx()
                                val cornerPx = 3.dp.toPx()
                                val fallbackH = lineStepPx.toFloat()
                                val layout = codeLayout
                                val hasLayout = layout != null && layout.lineCount > 0
                                val textLen = annotated.length
                                for (idx in diffLines.indices) {
                                    val dLine = diffLines[idx]
                                    val focused = isDiffLineFocused(dLine, focusLineRange)
                                    val rowBg = when (dLine.kind) {
                                        DiffLineKind.ADDITION -> addRowBg
                                        DiffLineKind.DELETION -> delRowBg
                                        DiffLineKind.CONTEXT -> if (focused) focusHighlightColor else continue
                                    }
                                    val startOff = lineStarts[idx].coerceIn(0, textLen)
                                    val endOff = (lineEnds[idx] - 1).coerceIn(startOff, textLen)
                                    val firstVL = if (hasLayout) layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1) else idx
                                    val lastVL = if (hasLayout) layout!!.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1) else idx
                                    val top = if (hasLayout) padPx + layout!!.getLineTop(firstVL) else padPx + idx * fallbackH
                                    val bottom = if (hasLayout) padPx + layout!!.getLineBottom(lastVL) else top + fallbackH
                                    val rowH = (bottom - top).coerceAtLeast(1f)
                                    drawRect(rowBg, Offset(0f, top), Size(size.width, rowH))
                                    if (focused && dLine.kind != DiffLineKind.CONTEXT) {
                                        drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, rowH))
                                    }
                                    if (hasLayout && dLine.kind != DiffLineKind.CONTEXT && intraline.hasRanges(idx)) {
                                        val emphasis = if (dLine.kind == DiffLineKind.ADDITION) addEmphasisBg else delEmphasisBg
                                        drawIntralineEmphasis(
                                            layout = layout!!,
                                            intraline = intraline,
                                            globalLineIdx = idx,
                                            lineStartInText = lineStarts[idx],
                                            lineEndInText = lineEnds[idx],
                                            prefixChars = 2,
                                            emphasisColor = emphasis,
                                            padStartPx = padStartPx,
                                            padTopPx = padPx,
                                            cornerRadiusPx = cornerPx,
                                        )
                                    }
                                }
                            }
                            .padding(horizontal = 8.dp, vertical = vPad),
                    ) {
                        Text(
                            text = annotated,
                            modifier = Modifier.fillMaxWidth(),
                            fontFamily = codeStyle.fontFamily,
                            style = codeStyle,
                            softWrap = true,
                            onTextLayout = { codeLayout = it },
                        )
                    }
                }
            }
        }
        return
    }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val totalWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else with(density) { 360.dp.roundToPx() }
        val codeAreaWidthPx = (totalWidthPx - gutterWidthPx - dividerWidthPx).coerceAtLeast(1)
        val textWidthPx = (codeAreaWidthPx - padHPx * 2).coerceAtLeast(1)
        val colsPerLine = (textWidthPx / metrics.charWidthPx).toInt().coerceAtLeast(8)
        val layoutState = remember(diffLines, colsPerLine, lineStepPx) {
            WrappedDiffChunkLayoutState(diffLines, colsPerLine, lineStepPx)
        }
        val chunkLayouts = remember(diffLines, codeStyle, textWidthPx) { ChunkLayoutRegistry() }
        val chunkOffsetsCache = remember(diffLines) { HashMap<Int, Pair<IntArray, IntArray>>() }
        val activeRange by remember(layoutState) {
            derivedStateOf {
                val top = viewportTopPx()
                val viewH = viewportHeightPx().coerceAtLeast(lineStepPx * 4f)
                val overscan = maxOf(viewH * 0.75f, lineStepPx * 8f)
                layoutState.visibleRange(top - overscan - padVPx, top + viewH + overscan - padVPx)
            }
        }
        val firstChunk = unpackInt1(activeRange)
        val lastChunk = unpackInt2(activeRange)
        val totalHeightPx = clampSafeLayoutHeightPx(padVPx.toLong() * 2L + layoutState.totalHeightPx().toLong(), codeAreaWidthPx)

        Row(Modifier.fillMaxWidth()) {
            Spacer(
                Modifier
                    .width(gutterWidthDp + 1.dp)
                    .height(with(density) { totalHeightPx.toDp() })
                    .drawBehind {
                        layoutState.layoutVersion
                        val padPx = vPad.toPx()
                        val barW = 2.dp.toPx()
                        val gutterW = gutterWidthDp.toPx()
                        val dividerW = 1.dp.toPx()
                        val colPad = 4.dp.toPx()
                        val fallbackH = lineStepPx.toFloat()
                        drawRect(gutterDefaultBg, Offset.Zero, Size(gutterW, size.height))
                        if (firstChunk >= 0 && lastChunk >= firstChunk) {
                            for (chunkIdx in firstChunk..lastChunk) {
                                val startLine = chunkIdx * CODE_CHUNK_LINES
                                val endLine = minOf(startLine + CODE_CHUNK_LINES, totalLines)
                                val chunkTop = padPx + layoutState.chunkTopPx(chunkIdx).toFloat()
                                val layout = chunkLayouts.slot(chunkIdx).value
                                val hasLayout = layout != null && layout.lineCount > 0
                                val (starts, ends) = chunkOffsetsCache.getOrPut(chunkIdx) {
                                    computeDiffChunkLineOffsets(diffLines, startLine, endLine)
                                }
                                val textLen = if (ends.isNotEmpty()) ends.last() else 0
                                for (localIdx in 0 until (endLine - startLine)) {
                                    val dLine = diffLines[startLine + localIdx]
                                    val startOff = starts[localIdx].coerceIn(0, textLen)
                                    val endOff = (ends[localIdx] - 1).coerceIn(startOff, textLen)
                                    val firstVL = if (hasLayout) layout!!.getLineForOffset(startOff).coerceIn(0, layout.lineCount - 1) else localIdx
                                    val lastVL = if (hasLayout) layout!!.getLineForOffset(endOff).coerceIn(firstVL, layout.lineCount - 1) else localIdx
                                    val top = chunkTop + if (hasLayout) layout!!.getLineTop(firstVL) else localIdx * fallbackH
                                    val bottom = chunkTop + if (hasLayout) layout!!.getLineBottom(lastVL) else (localIdx + 1) * fallbackH
                                    val rowH = (bottom - top).coerceAtLeast(1f)
                                    val baselineY = if (hasLayout) chunkTop + layout!!.getLineBaseline(firstVL) else null
                                    drawDiffGutterLine(
                                        dLine = dLine,
                                        top = top,
                                        rowH = rowH,
                                        baselineY = baselineY,
                                        gutterW = gutterW,
                                        barW = barW,
                                        colPad = colPad,
                                        addGutterBg = addGutterBg,
                                        addBarColor = addBarColor,
                                        delGutterBg = delGutterBg,
                                        delBarColor = delBarColor,
                                        focusLineRange = focusLineRange,
                                        focusHighlightColor = focusHighlightColor,
                                        focusBarColor = focusBarColor,
                                        gutterNumStyle = gutterNumStyle,
                                        addGutterStyle = addGutterStyle,
                                        delGutterStyle = delGutterStyle,
                                        gutterMeasurer = gutterMeasurer,
                                    )
                                }
                            }
                        }
                        drawRect(borderColor, Offset(gutterW, 0f), Size(dividerW, size.height))
                    },
            )
            Box(Modifier.weight(1f)) {
                ConditionalLumaSelectionContainer {
                    Layout(
                        content = {
                            if (firstChunk >= 0 && lastChunk >= firstChunk) {
                                for (chunkIdx in firstChunk..lastChunk) {
                                    val startLine = chunkIdx * CODE_CHUNK_LINES
                                    val endLine = minOf(startLine + CODE_CHUNK_LINES, totalLines)
                                    key(chunkIdx) {
                                        val layoutSlot = chunkLayouts.slot(chunkIdx)
                                        DisposableEffect(chunkLayouts, chunkIdx, layoutSlot) {
                                            onDispose { chunkLayouts.release(chunkIdx, layoutSlot) }
                                        }
                                        val rectCache = remember { IntralineRectCache() }
                                        val annotated = remember(diffLines, startLine, endLine, diffIndex, dark) {
                                            diffIndex?.sliceLines(startLine, endLine, palette)
                                                ?: plainDiffAnnotated(diffLines, startLine, endLine)
                                        }
                                        val (starts, ends) = remember(chunkOffsetsCache, chunkIdx, startLine, endLine) {
                                            chunkOffsetsCache.getOrPut(chunkIdx) {
                                                computeDiffChunkLineOffsets(diffLines, startLine, endLine)
                                            }
                                        }
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .drawBehind {
                                                    val padStartPx = 8.dp.toPx()
                                                    val cornerPx = 3.dp.toPx()
                                                    val fallbackH = lineStepPx.toFloat()
                                                    val chunkLayout = layoutSlot.value
                                                    val hasLayout = chunkLayout != null && chunkLayout.lineCount > 0
                                                    val textLen = annotated.length
                                                    for (localIdx in 0 until (endLine - startLine)) {
                                                        val globalIdx = startLine + localIdx
                                                        val dLine = diffLines[globalIdx]
                                                        val focused = isDiffLineFocused(dLine, focusLineRange)
                                                        val rowBg = when (dLine.kind) {
                                                            DiffLineKind.ADDITION -> addRowBg
                                                            DiffLineKind.DELETION -> delRowBg
                                                            DiffLineKind.CONTEXT -> if (focused) focusHighlightColor else continue
                                                        }
                                                        val startOff = starts[localIdx].coerceIn(0, textLen)
                                                        val endOff = (ends[localIdx] - 1).coerceIn(startOff, textLen)
                                                        val firstVL = if (hasLayout) chunkLayout!!.getLineForOffset(startOff).coerceIn(0, chunkLayout.lineCount - 1) else localIdx
                                                        val lastVL = if (hasLayout) chunkLayout!!.getLineForOffset(endOff).coerceIn(firstVL, chunkLayout.lineCount - 1) else localIdx
                                                        val top = if (hasLayout) chunkLayout!!.getLineTop(firstVL) else localIdx * fallbackH
                                                        val bottom = if (hasLayout) chunkLayout!!.getLineBottom(lastVL) else top + fallbackH
                                                        val rowH = (bottom - top).coerceAtLeast(1f)
                                                        drawRect(rowBg, Offset(0f, top), Size(size.width, rowH))
                                                        if (focused && dLine.kind != DiffLineKind.CONTEXT) {
                                                            drawRect(focusHighlightColor, Offset(0f, top), Size(size.width, rowH))
                                                        }
                                                        if (hasLayout && dLine.kind != DiffLineKind.CONTEXT && intraline.hasRanges(globalIdx)) {
                                                            val emphasis = if (dLine.kind == DiffLineKind.ADDITION) addEmphasisBg else delEmphasisBg
                                                            drawIntralineEmphasis(
                                                                layout = chunkLayout!!,
                                                                intraline = intraline,
                                                                globalLineIdx = globalIdx,
                                                                lineStartInText = starts[localIdx],
                                                                lineEndInText = ends[localIdx],
                                                                prefixChars = 2,
                                                                emphasisColor = emphasis,
                                                                padStartPx = padStartPx,
                                                                padTopPx = 0f,
                                                                cornerRadiusPx = cornerPx,
                                                                rectCache = rectCache,
                                                            )
                                                        }
                                                    }
                                                }
                                                .padding(horizontal = 8.dp),
                                        ) {
                                            Text(
                                                text = annotated,
                                                modifier = Modifier.fillMaxWidth(),
                                                fontFamily = codeStyle.fontFamily,
                                                style = codeStyle,
                                                softWrap = true,
                                                onTextLayout = { layoutSlot.value = it },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { measurables, childOuterConstraints ->
                        val targetWidth = if (childOuterConstraints.hasBoundedWidth) childOuterConstraints.maxWidth else codeAreaWidthPx
                        val childConstraints = Constraints(
                            minWidth = targetWidth,
                            maxWidth = targetWidth,
                            minHeight = 0,
                            maxHeight = Constraints.Infinity,
                        )
                        val placeables = measurables.mapIndexed { offset, measurable ->
                            val chunkIdx = firstChunk + offset
                            val p = measurable.measure(childConstraints)
                            layoutState.recordMeasured(chunkIdx, p.height)
                            p
                        }
                        val safeWidth = clampSafeLayoutWidthPx(targetWidth)
                        val finalHeight = clampSafeLayoutHeightPx(padVPx.toLong() * 2L + layoutState.totalHeightPx().toLong(), safeWidth)
                        layout(safeWidth, finalHeight) {
                            for (i in placeables.indices) {
                                val y = padVPx + layoutState.chunkTopPx(firstChunk + i)
                                if (y < finalHeight) {
                                    placeables[i].placeRelative(0, y)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun plainDiffAnnotated(lines: List<DiffLine>, startLine: Int, endLine: Int): AnnotatedString {
    val sb = StringBuilder()
    for (idx in startLine until endLine) {
        if (idx > startLine) sb.append('\n')
        val line = lines[idx]
        val prefix = when (line.kind) {
            DiffLineKind.ADDITION -> "+ "
            DiffLineKind.DELETION -> "- "
            DiffLineKind.CONTEXT -> "  "
        }
        sb.append(prefix).append(line.text)
    }
    return AnnotatedString(sb.toString())
}

internal fun chunkLineCountOf(totalLines: Int): Int =
    if (totalLines <= 0) 0 else ceil(totalLines.toDouble() / CODE_CHUNK_LINES).toInt()
