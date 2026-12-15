package io.github.modao7067.luma.gui.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.packInts
import androidx.compose.ui.util.unpackInt1
import androidx.compose.ui.util.unpackInt2
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

private const val INTRALINE_MAX_LINE_CHARS = 1024
private const val INTRALINE_MAX_LCS_CELLS = 32_768
private const val INTRALINE_MAX_UNPAIRED_BLOCK = 24
private const val INTRALINE_MAX_EQUAL_BLOCK = 64
private const val INTRALINE_MAX_CACHE_CHARS = 512_000
private const val INTRALINE_CACHE_BUDGET_CHARS = 1_500_000
private const val INTRALINE_CACHE_MAX_ENTRIES = 64
internal const val INTRALINE_SYNC_LINE_LIMIT = 128

internal fun diffDisplayLineNumber(line: DiffLine): Int? = when (line.kind) {
    DiffLineKind.DELETION -> line.oldLine ?: line.newLine
    DiffLineKind.ADDITION, DiffLineKind.CONTEXT -> line.newLine ?: line.oldLine
}

internal fun diffRowBgColor(base: Color, dark: Boolean): Color =
    base.copy(alpha = if (dark) 0.13f else 0.09f)

internal fun diffGutterBgColor(base: Color, dark: Boolean): Color =
    base.copy(alpha = if (dark) 0.19f else 0.14f)

internal fun diffEmphasisBgColor(base: Color, dark: Boolean): Color =
    base.copy(alpha = if (dark) 0.34f else 0.24f)

internal class IntralineDiffIndex(
    val lineCount: Int,
    private val lineRangeStarts: IntArray,
    private val packedRanges: LongArray,
) {
    fun rangeStart(lineIndex: Int): Int =
        if (lineIndex in 0 until lineCount) lineRangeStarts[lineIndex] else 0

    fun rangeEnd(lineIndex: Int): Int =
        if (lineIndex in 0 until lineCount) lineRangeStarts[lineIndex + 1] else 0

    fun hasRanges(lineIndex: Int): Boolean =
        lineIndex in 0 until lineCount && lineRangeStarts[lineIndex] < lineRangeStarts[lineIndex + 1]

    fun packedRange(slot: Int): Long = packedRanges[slot]

    fun rangesOf(lineIndex: Int): List<IntRange> {
        val start = rangeStart(lineIndex)
        val end = rangeEnd(lineIndex)
        if (start >= end) return emptyList()
        val out = ArrayList<IntRange>(end - start)
        for (i in start until end) {
            val packed = packedRanges[i]
            val s = unpackInt1(packed)
            val e = unpackInt2(packed)
            if (e > s) out += s until e
        }
        return out
    }

    companion object {
        val EMPTY = IntralineDiffIndex(0, IntArray(1), LongArray(0))
    }
}

private data class IntralineCacheKey(val lines: List<Any>)

private val intralineCache = CharBudgetLruCache<IntralineCacheKey, IntralineDiffIndex>(
    maxEntries = INTRALINE_CACHE_MAX_ENTRIES,
    maxChars = INTRALINE_CACHE_BUDGET_CHARS,
    maxEntryChars = INTRALINE_MAX_CACHE_CHARS,
    minWeight = 1,
)

private fun getCachedIntraline(key: IntralineCacheKey): IntralineDiffIndex? = intralineCache.get(key)

private fun putCachedIntraline(key: IntralineCacheKey, index: IntralineDiffIndex, chars: Int) {
    intralineCache.put(key, index, chars)
}

internal fun clearIntralineCache() {
    intralineCache.clear()
}

internal fun cachedIntralineDiff(lines: List<DiffLine>): IntralineDiffIndex? =
    if (lines.isEmpty()) IntralineDiffIndex.EMPTY else getCachedIntraline(IntralineCacheKey(lines))

internal fun cachedFullFileIntralineDiff(lines: List<FullFileDiffLine>): IntralineDiffIndex? =
    if (lines.isEmpty()) IntralineDiffIndex.EMPTY else getCachedIntraline(IntralineCacheKey(lines))

@Composable
internal fun rememberIntralineDiff(lines: List<DiffLine>): IntralineDiffIndex {
    val inspection = LocalInspectionMode.current
    val immediate = remember(lines, inspection) {
        cachedIntralineDiff(lines)
            ?: if (inspection || lines.size <= INTRALINE_SYNC_LINE_LIMIT) computeIntralineDiff(lines) else null
    }
    var computed by remember(lines) { mutableStateOf(immediate ?: IntralineDiffIndex.EMPTY) }
    LaunchedEffect(lines, immediate) {
        if (immediate != null) {
            if (computed !== immediate) computed = immediate
            return@LaunchedEffect
        }
        computed = withContext(Dispatchers.Default) { computeIntralineDiff(lines) }
    }
    return immediate ?: computed
}

@Composable
internal fun rememberFullFileIntralineDiff(lines: List<FullFileDiffLine>): IntralineDiffIndex {
    val inspection = LocalInspectionMode.current
    val immediate = remember(lines, inspection) {
        cachedFullFileIntralineDiff(lines)
            ?: if (inspection || lines.size <= INTRALINE_SYNC_LINE_LIMIT) computeFullFileIntralineDiff(lines) else null
    }
    var computed by remember(lines) { mutableStateOf(immediate ?: IntralineDiffIndex.EMPTY) }
    LaunchedEffect(lines, immediate) {
        if (immediate != null) {
            if (computed !== immediate) computed = immediate
            return@LaunchedEffect
        }
        computed = withContext(Dispatchers.Default) { computeFullFileIntralineDiff(lines) }
    }
    return immediate ?: computed
}

internal fun computeIntralineDiff(lines: List<DiffLine>): IntralineDiffIndex {
    if (lines.isEmpty()) return IntralineDiffIndex.EMPTY
    val key = IntralineCacheKey(lines)
    getCachedIntraline(key)?.let { return it }
    var totalChars = 0
    for (i in lines.indices) totalChars += lines[i].text.length
    val index = computeIntralineDiffCore(
        count = lines.size,
        kindAt = { idx ->
            when (lines[idx].kind) {
                DiffLineKind.DELETION -> -1
                DiffLineKind.ADDITION -> 1
                DiffLineKind.CONTEXT -> 0
            }
        },
        textAt = { idx -> lines[idx].text },
    )
    putCachedIntraline(key, index, totalChars)
    return index
}

internal fun computeFullFileIntralineDiff(lines: List<FullFileDiffLine>): IntralineDiffIndex {
    if (lines.isEmpty()) return IntralineDiffIndex.EMPTY
    val key = IntralineCacheKey(lines)
    getCachedIntraline(key)?.let { return it }
    var totalChars = 0
    for (i in lines.indices) totalChars += lines[i].text.length
    val index = computeIntralineDiffCore(
        count = lines.size,
        kindAt = { idx ->
            when (lines[idx].kind) {
                FullFileDiffLineKind.REMOVED -> -1
                FullFileDiffLineKind.ADDED -> 1
                FullFileDiffLineKind.CONTEXT -> 0
            }
        },
        textAt = { idx -> lines[idx].text },
    )
    putCachedIntraline(key, index, totalChars)
    return index
}

private inline fun computeIntralineDiffCore(
    count: Int,
    kindAt: (Int) -> Int,
    textAt: (Int) -> String,
): IntralineDiffIndex {
    if (count == 0) return IntralineDiffIndex.EMPTY
    val perLine = arrayOfNulls<LongArray>(count)
    var hasAny = false
    var i = 0
    while (i < count) {
        if (kindAt(i) != -1) {
            i++
            continue
        }
        val delStart = i
        while (i < count && kindAt(i) == -1) i++
        val delEnd = i
        if (i >= count || kindAt(i) != 1) continue
        val addStart = i
        while (i < count && kindAt(i) == 1) i++
        val addEnd = i
        val delCount = delEnd - delStart
        val addCount = addEnd - addStart
        if (delCount == addCount) {
            if (delCount > INTRALINE_MAX_EQUAL_BLOCK) continue
            for (k in 0 until delCount) {
                val dIdx = delStart + k
                val aIdx = addStart + k
                if (computePairRanges(textAt(dIdx), textAt(aIdx), perLine, dIdx, aIdx, minSimilarity = 0.22f)) {
                    hasAny = true
                }
            }
        } else if (delCount <= INTRALINE_MAX_UNPAIRED_BLOCK && addCount <= INTRALINE_MAX_UNPAIRED_BLOCK) {
            if (pairUnequalBlock(delStart, delCount, addStart, addCount, textAt, perLine)) {
                hasAny = true
            }
        }
    }
    if (!hasAny) {
        return IntralineDiffIndex(count, IntArray(count + 1), LongArray(0))
    }
    val starts = IntArray(count + 1)
    var totalRanges = 0
    for (idx in 0 until count) {
        starts[idx] = totalRanges
        val arr = perLine[idx]
        if (arr != null) totalRanges += arr.size
    }
    starts[count] = totalRanges
    val packed = LongArray(totalRanges)
    var cursor = 0
    for (idx in 0 until count) {
        val arr = perLine[idx] ?: continue
        arr.copyInto(packed, destinationOffset = cursor)
        cursor += arr.size
    }
    return IntralineDiffIndex(count, starts, packed)
}

private inline fun pairUnequalBlock(
    delStart: Int,
    delCount: Int,
    addStart: Int,
    addCount: Int,
    textAt: (Int) -> String,
    perLine: Array<LongArray?>,
): Boolean {
    val scores = FloatArray(delCount * addCount)
    val scratch = IntArray(96)
    for (di in 0 until delCount) {
        val dt = textAt(delStart + di)
        for (ai in 0 until addCount) {
            val at = textAt(addStart + ai)
            val sim = fastLineSimilarity(dt, at, scratch)
            scores[di * addCount + ai] = if (sim >= 0.68f) sim else 0f
        }
    }
    val dp = FloatArray((delCount + 1) * (addCount + 1))
    val cols = addCount + 1
    for (di in delCount - 1 downTo 0) {
        for (ai in addCount - 1 downTo 0) {
            val skipDel = dp[(di + 1) * cols + ai]
            val skipAdd = dp[di * cols + (ai + 1)]
            var best = if (skipDel >= skipAdd) skipDel else skipAdd
            val sc = scores[di * addCount + ai]
            if (sc > 0f) {
                val take = sc + dp[(di + 1) * cols + (ai + 1)]
                if (take > best) best = take
            }
            dp[di * cols + ai] = best
        }
    }
    var hasAny = false
    var di = 0
    var ai = 0
    while (di < delCount && ai < addCount) {
        val cur = dp[di * cols + ai]
        val sc = scores[di * addCount + ai]
        if (sc > 0f && abs(cur - (sc + dp[(di + 1) * cols + (ai + 1)])) < 1e-4f) {
            val dIdx = delStart + di
            val aIdx = addStart + ai
            if (computePairRanges(textAt(dIdx), textAt(aIdx), perLine, dIdx, aIdx, minSimilarity = 0.55f)) {
                hasAny = true
            }
            di++
            ai++
        } else if (dp[(di + 1) * cols + ai] >= dp[di * cols + (ai + 1)]) {
            di++
        } else {
            ai++
        }
    }
    return hasAny
}

private fun fastLineSimilarity(a: String, b: String, counts: IntArray = IntArray(96)): Float {
    if (a.length > INTRALINE_MAX_LINE_CHARS || b.length > INTRALINE_MAX_LINE_CHARS) return 0f
    var aStart = 0
    var aEnd = a.length
    while (aStart < aEnd && a[aStart].isWhitespace()) aStart++
    while (aEnd > aStart && a[aEnd - 1].isWhitespace()) aEnd--
    var bStart = 0
    var bEnd = b.length
    while (bStart < bEnd && b[bStart].isWhitespace()) bStart++
    while (bEnd > bStart && b[bEnd - 1].isWhitespace()) bEnd--
    val aLen = aEnd - aStart
    val bLen = bEnd - bStart
    if (aLen == 0 || bLen == 0) return 0f
    if (aLen == bLen && a.regionMatches(aStart, b, bStart, aLen)) return 1f
    val maxLen = maxOf(aLen, bLen)
    val minLen = minOf(aLen, bLen)
    if (minLen * 4 < maxLen) return 0f
    var p = 0
    while (p < minLen && a[aStart + p] == b[bStart + p]) p++
    var s = 0
    while (s < minLen - p && a[aEnd - 1 - s] == b[bEnd - 1 - s]) s++
    val edgeMatch = p + s
    if (edgeMatch * 2 >= maxLen) {
        return (edgeMatch.toFloat() / maxLen.toFloat()).coerceAtMost(1f)
    }
    counts.fill(0)
    var aNonWs = 0
    for (idx in aStart + p until aEnd - s) {
        val ch = a[idx]
        if (!ch.isWhitespace()) {
            aNonWs++
            val bucket = ch.code - 32
            if (bucket in 0 until 96) counts[bucket]++
        }
    }
    var bNonWs = 0
    var overlap = 0
    for (idx in bStart + p until bEnd - s) {
        val ch = b[idx]
        if (!ch.isWhitespace()) {
            bNonWs++
            val bucket = ch.code - 32
            if (bucket in 0 until 96 && counts[bucket] > 0) {
                counts[bucket]--
                overlap++
            }
        }
    }
    val edgeNonWs = countNonWhitespace(a, aStart, aStart + p) + countNonWhitespace(a, aEnd - s, aEnd)
    val denom = edgeNonWs + maxOf(aNonWs, bNonWs)
    if (denom <= 0) return 0f
    return ((edgeNonWs + overlap).toFloat() / denom.toFloat()).coerceIn(0f, 1f)
}

private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

private fun countNonWhitespace(s: String, start: Int, end: Int): Int {
    var c = 0
    for (i in start until end) {
        if (!s[i].isWhitespace()) c++
    }
    return c
}

private fun computePairRanges(
    oldLine: String,
    newLine: String,
    perLine: Array<LongArray?>,
    oldIdx: Int,
    newIdx: Int,
    minSimilarity: Float,
): Boolean {
    val oldLen = oldLine.length
    val newLen = newLine.length
    if (oldLen == 0 || newLen == 0 || oldLine == newLine) return false
    if (oldLen > INTRALINE_MAX_LINE_CHARS || newLen > INTRALINE_MAX_LINE_CHARS) return false

    val minLen = minOf(oldLen, newLen)
    var prefix = 0
    while (prefix < minLen && oldLine[prefix] == newLine[prefix]) prefix++
    while (prefix > 0 && isWordChar(oldLine[prefix - 1]) &&
        ((prefix < oldLen && isWordChar(oldLine[prefix])) || (prefix < newLen && isWordChar(newLine[prefix])))
    ) {
        prefix--
    }

    var suffix = 0
    val maxSuffix = minLen - prefix
    while (suffix < maxSuffix && oldLine[oldLen - 1 - suffix] == newLine[newLen - 1 - suffix]) suffix++
    while (suffix > 0 && isWordChar(oldLine[oldLen - suffix]) &&
        ((oldLen - suffix > prefix && isWordChar(oldLine[oldLen - suffix - 1])) ||
            (newLen - suffix > prefix && isWordChar(newLine[newLen - suffix - 1])))
    ) {
        suffix--
    }

    val oldMidStart = prefix
    val oldMidEnd = oldLen - suffix
    val newMidStart = prefix
    val newMidEnd = newLen - suffix

    if (oldMidStart >= oldMidEnd && newMidStart >= newMidEnd) return false

    val totalNonWs = maxOf(countNonWhitespace(oldLine, 0, oldLen), countNonWhitespace(newLine, 0, newLen))
    if (totalNonWs <= 0) return false

    if (oldMidStart >= oldMidEnd) {
        val commonNonWs = countNonWhitespace(oldLine, 0, oldLen)
        if (commonNonWs.toFloat() / totalNonWs.toFloat() < minSimilarity) return false
        val trimmed = trimRangeIfHasNonWhitespace(newLine, newMidStart, newMidEnd)
        if (trimmed == 0L) return false
        perLine[newIdx] = longArrayOf(trimmed)
        return true
    }
    if (newMidStart >= newMidEnd) {
        val commonNonWs = countNonWhitespace(newLine, 0, newLen)
        if (commonNonWs.toFloat() / totalNonWs.toFloat() < minSimilarity) return false
        val trimmed = trimRangeIfHasNonWhitespace(oldLine, oldMidStart, oldMidEnd)
        if (trimmed == 0L) return false
        perLine[oldIdx] = longArrayOf(trimmed)
        return true
    }

    val oldToks = tokenizeSlice(oldLine, oldMidStart, oldMidEnd)
    val newToks = tokenizeSlice(newLine, newMidStart, newMidEnd)
    val aCount = oldToks.count
    val bCount = newToks.count

    if (aCount == 0 || bCount == 0 || aCount.toLong() * bCount.toLong() > INTRALINE_MAX_LCS_CELLS.toLong()) {
        val commonNonWs = countNonWhitespace(oldLine, 0, prefix) + countNonWhitespace(oldLine, oldLen - suffix, oldLen)
        if (commonNonWs.toFloat() / totalNonWs.toFloat() < minSimilarity) return false
        perLine[oldIdx] = longArrayOf(packInts(oldMidStart, oldMidEnd))
        perLine[newIdx] = longArrayOf(packInts(newMidStart, newMidEnd))
        return true
    }

    val cols = bCount + 1
    val dp = IntArray((aCount + 1) * cols)
    for (ai in aCount - 1 downTo 0) {
        val aHash = oldToks.hashes[ai]
        val aStart = oldToks.starts[ai]
        val aEnd = oldToks.ends[ai]
        val aLen = aEnd - aStart
        val rowOff = ai * cols
        val nextRowOff = (ai + 1) * cols
        for (bi in bCount - 1 downTo 0) {
            val matched = aHash == newToks.hashes[bi] &&
                aLen == newToks.ends[bi] - newToks.starts[bi] &&
                oldLine.regionMatches(aStart, newLine, newToks.starts[bi], aLen)
            dp[rowOff + bi] = if (matched) {
                dp[nextRowOff + bi + 1] + 1
            } else {
                val down = dp[nextRowOff + bi]
                val right = dp[rowOff + bi + 1]
                if (down >= right) down else right
            }
        }
    }

    val oldMatched = BooleanArray(aCount)
    val newMatched = BooleanArray(bCount)
    var commonMidNonWs = 0
    var ai = 0
    var bi = 0
    while (ai < aCount && bi < bCount) {
        val aStart = oldToks.starts[ai]
        val aLen = oldToks.ends[ai] - aStart
        val matched = oldToks.hashes[ai] == newToks.hashes[bi] &&
            aLen == newToks.ends[bi] - newToks.starts[bi] &&
            oldLine.regionMatches(aStart, newLine, newToks.starts[bi], aLen)
        if (matched && dp[ai * cols + bi] == dp[(ai + 1) * cols + bi + 1] + 1) {
            oldMatched[ai] = true
            newMatched[bi] = true
            commonMidNonWs += countNonWhitespace(oldLine, aStart, aStart + aLen)
            ai++
            bi++
        } else if (dp[(ai + 1) * cols + bi] >= dp[ai * cols + bi + 1]) {
            ai++
        } else {
            bi++
        }
    }

    val edgeCommonNonWs = countNonWhitespace(oldLine, 0, prefix) + countNonWhitespace(oldLine, oldLen - suffix, oldLen)
    val totalCommonNonWs = edgeCommonNonWs + commonMidNonWs
    if (totalCommonNonWs.toFloat() / totalNonWs.toFloat() < minSimilarity) return false

    val oldRanges = buildMergedUnmatchedRanges(oldLine, oldToks, oldMatched)
    val newRanges = buildMergedUnmatchedRanges(newLine, newToks, newMatched)
    if (oldRanges.isEmpty() && newRanges.isEmpty()) return false
    if (oldRanges.isNotEmpty()) perLine[oldIdx] = oldRanges
    if (newRanges.isNotEmpty()) perLine[newIdx] = newRanges
    return true
}

private class SliceTokens(
    val starts: IntArray,
    val ends: IntArray,
    val hashes: IntArray,
    val count: Int,
)

private fun tokenizeSlice(text: String, start: Int, end: Int): SliceTokens {
    val cap = ((end - start) / 2).coerceIn(8, 256)
    var starts = IntArray(cap)
    var ends = IntArray(cap)
    var hashes = IntArray(cap)
    var count = 0
    var i = start
    while (i < end) {
        val tokStart = i
        val ch = text[i]
        when {
            isWordChar(ch) -> {
                i++
                while (i < end && isWordChar(text[i])) i++
            }
            ch.isWhitespace() -> {
                i++
                while (i < end && text[i].isWhitespace()) i++
            }
            else -> i++
        }
        var h = 0
        for (p in tokStart until i) {
            h = 31 * h + text[p].code
        }
        if (count == starts.size) {
            val next = starts.size * 2
            starts = starts.copyOf(next)
            ends = ends.copyOf(next)
            hashes = hashes.copyOf(next)
        }
        starts[count] = tokStart
        ends[count] = i
        hashes[count] = h
        count++
    }
    return SliceTokens(starts, ends, hashes, count)
}

private fun trimRangeIfHasNonWhitespace(text: String, start: Int, end: Int): Long {
    if (end <= start) return 0L
    var s = start
    var e = end
    while (s < e && text[s].isWhitespace()) s++
    if (s == e) return packInts(start, end)
    while (e > s && text[e - 1].isWhitespace()) e--
    return packInts(s, e)
}

private fun buildMergedUnmatchedRanges(text: String, toks: SliceTokens, matched: BooleanArray): LongArray {
    var out = LongArray(8)
    var count = 0
    for (i in 0 until toks.count) {
        if (matched[i]) continue
        val s = toks.starts[i]
        val e = toks.ends[i]
        if (e <= s) continue
        if (count > 0) {
            val prev = out[count - 1]
            val prevStart = unpackInt1(prev)
            val prevEnd = unpackInt2(prev)
            val gap = s - prevEnd
            if (gap == 0 || (gap in 1..2 && isAllWhitespace(text, prevEnd, s))) {
                out[count - 1] = packInts(prevStart, e)
                continue
            }
        }
        if (count == out.size) out = out.copyOf(out.size * 2)
        out[count++] = packInts(s, e)
    }
    if (count == 0) return LongArray(0)
    var write = 0
    for (i in 0 until count) {
        val packed = out[i]
        val trimmed = trimRangeIfHasNonWhitespace(text, unpackInt1(packed), unpackInt2(packed))
        if (trimmed != 0L) {
            out[write++] = trimmed
        }
    }
    return if (write == 0) LongArray(0) else if (write == out.size) out else out.copyOf(write)
}

private fun isAllWhitespace(text: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (!text[i].isWhitespace()) return false
    }
    return true
}

internal class IntralineRectCache {
    private var cachedLayout: TextLayoutResult? = null
    private var cachedIntraline: IntralineDiffIndex? = null
    private var cachedPadStartPx: Float = Float.NaN
    private var cachedPadTopPx: Float = Float.NaN
    private var cachedDensity: Float = Float.NaN
    private var cachedPrefixChars: Int = -1
    private val lineRects = HashMap<Long, FloatArray>()

    internal fun getOrCompute(
        layout: TextLayoutResult,
        intraline: IntralineDiffIndex,
        globalLineIdx: Int,
        lineStartInText: Int,
        lineEndInText: Int,
        prefixChars: Int,
        padStartPx: Float,
        padTopPx: Float,
        vInset: Float,
        hPad: Float,
        density: Float,
    ): FloatArray {
        if (cachedLayout !== layout ||
            cachedIntraline !== intraline ||
            cachedPadStartPx != padStartPx ||
            cachedPadTopPx != padTopPx ||
            cachedDensity != density ||
            cachedPrefixChars != prefixChars
        ) {
            cachedLayout = layout
            cachedIntraline = intraline
            cachedPadStartPx = padStartPx
            cachedPadTopPx = padTopPx
            cachedDensity = density
            cachedPrefixChars = prefixChars
            lineRects.clear()
        }
        val lineKey = packInts(globalLineIdx, lineStartInText)
        lineRects[lineKey]?.let { return it }
        val computed = computeUnclampedIntralineRects(
            layout = layout,
            intraline = intraline,
            globalLineIdx = globalLineIdx,
            lineStartInText = lineStartInText,
            lineEndInText = lineEndInText,
            prefixChars = prefixChars,
            padStartPx = padStartPx,
            padTopPx = padTopPx,
            vInset = vInset,
            hPad = hPad,
        )
        lineRects[lineKey] = computed
        return computed
    }
}

private val EMPTY_INTRALINE_RECTS = FloatArray(0)

internal fun clampIntralineRectWidth(drawLeft: Float, unclampedWidth: Float, viewportWidth: Float): Float {
    val maxW = (viewportWidth - drawLeft).coerceAtLeast(0f)
    return unclampedWidth.coerceAtMost(maxW)
}

private fun computeUnclampedIntralineRects(
    layout: TextLayoutResult,
    intraline: IntralineDiffIndex,
    globalLineIdx: Int,
    lineStartInText: Int,
    lineEndInText: Int,
    prefixChars: Int,
    padStartPx: Float,
    padTopPx: Float,
    vInset: Float,
    hPad: Float,
): FloatArray {
    val rStart = intraline.rangeStart(globalLineIdx)
    val rEnd = intraline.rangeEnd(globalLineIdx)
    if (rStart >= rEnd) return EMPTY_INTRALINE_RECTS
    val textLen = layout.layoutInput.text.length
    if (textLen <= 0 || layout.lineCount <= 0) return EMPTY_INTRALINE_RECTS
    val codeStart = lineStartInText + prefixChars
    val safeLineEnd = lineEndInText.coerceIn(codeStart.coerceAtMost(textLen), textLen)
    if (safeLineEnd <= codeStart) return EMPTY_INTRALINE_RECTS
    var buf = FloatArray(((rEnd - rStart).coerceAtLeast(1)) * 4)
    var count = 0
    for (slot in rStart until rEnd) {
        val packed = intraline.packedRange(slot)
        val absStart = (codeStart + unpackInt1(packed)).coerceIn(codeStart, safeLineEnd)
        val absEnd = (codeStart + unpackInt2(packed)).coerceIn(absStart, safeLineEnd)
        if (absEnd <= absStart) continue
        val firstVL = layout.getLineForOffset(absStart).coerceIn(0, layout.lineCount - 1)
        val lastVL = layout.getLineForOffset((absEnd - 1).coerceAtLeast(absStart)).coerceIn(firstVL, layout.lineCount - 1)
        for (vl in firstVL..lastVL) {
            val vlStart = layout.getLineStart(vl)
            val vlEnd = layout.getLineEnd(vl, visibleEnd = false).coerceAtMost(safeLineEnd)
            val segStart = maxOf(absStart, vlStart)
            val segEnd = minOf(absEnd, vlEnd)
            if (segEnd <= segStart) continue
            val firstBox = layout.getBoundingBox(segStart)
            val lastBox = layout.getBoundingBox(segEnd - 1)
            val x0 = padStartPx + minOf(firstBox.left, lastBox.left)
            val x1 = padStartPx + maxOf(firstBox.right, lastBox.right)
            if (x1 <= x0) continue
            val top = padTopPx + layout.getLineTop(vl) + vInset
            val bottom = padTopPx + layout.getLineBottom(vl) - vInset
            if (bottom <= top) continue
            val drawLeft = (x0 - hPad).coerceAtLeast(0f)
            val unclampedWidth = (x1 - x0 + hPad * 2f).coerceAtLeast(2f)
            if (count + 4 > buf.size) {
                buf = buf.copyOf(buf.size * 2)
            }
            buf[count] = drawLeft
            buf[count + 1] = top
            buf[count + 2] = unclampedWidth
            buf[count + 3] = bottom - top
            count += 4
        }
    }
    return when {
        count == 0 -> EMPTY_INTRALINE_RECTS
        count == buf.size -> buf
        else -> buf.copyOf(count)
    }
}

internal fun DrawScope.drawIntralineEmphasis(
    layout: TextLayoutResult,
    intraline: IntralineDiffIndex,
    globalLineIdx: Int,
    lineStartInText: Int,
    lineEndInText: Int,
    prefixChars: Int,
    emphasisColor: Color,
    padStartPx: Float,
    padTopPx: Float,
    cornerRadiusPx: Float,
    rectCache: IntralineRectCache? = null,
) {
    val rStart = intraline.rangeStart(globalLineIdx)
    val rEnd = intraline.rangeEnd(globalLineIdx)
    if (rStart >= rEnd) return
    val vInset = 0.5.dp.toPx()
    val hPad = 0.75.dp.toPx()
    val rects = if (rectCache != null) {
        rectCache.getOrCompute(
            layout = layout,
            intraline = intraline,
            globalLineIdx = globalLineIdx,
            lineStartInText = lineStartInText,
            lineEndInText = lineEndInText,
            prefixChars = prefixChars,
            padStartPx = padStartPx,
            padTopPx = padTopPx,
            vInset = vInset,
            hPad = hPad,
            density = density,
        )
    } else {
        computeUnclampedIntralineRects(
            layout = layout,
            intraline = intraline,
            globalLineIdx = globalLineIdx,
            lineStartInText = lineStartInText,
            lineEndInText = lineEndInText,
            prefixChars = prefixChars,
            padStartPx = padStartPx,
            padTopPx = padTopPx,
            vInset = vInset,
            hPad = hPad,
        )
    }
    if (rects.isEmpty()) return
    val corner = CornerRadius(cornerRadiusPx, cornerRadiusPx)
    val viewportW = size.width
    var i = 0
    while (i + 3 < rects.size) {
        val drawLeft = rects[i]
        val top = rects[i + 1]
        val drawWidth = clampIntralineRectWidth(drawLeft, rects[i + 2], viewportW)
        val height = rects[i + 3]
        if (drawWidth > 0f && height > 0f) {
            drawRoundRect(
                color = emphasisColor,
                topLeft = Offset(drawLeft, top),
                size = Size(drawWidth, height),
                cornerRadius = corner,
            )
        }
        i += 4
    }
}
