package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.tr

import androidx.compose.runtime.Immutable
import org.commonmark.node.*
import org.commonmark.ext.gfm.tables.*
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.parser.Parser
import java.util.LinkedHashMap

internal enum class MarkdownKind {
    DOCUMENT, PARAGRAPH, HEADING, CODE_BLOCK, QUOTE, BULLET_LIST, ORDERED_LIST, TABLE,
    TABLE_HEAD, TABLE_BODY, TABLE_ROW, TABLE_CELL, RULE, HTML_BLOCK, TEXT, SOFT_BREAK,
    HARD_BREAK, CODE, STRONG, EMPHASIS, STRIKE, LINK, IMAGE, HTML_INLINE, MATH, INLINE_MATH,
    FOOTNOTE_REF, FOOTNOTES, FOOTNOTE_ITEM, OTHER,
}
@Immutable
internal data class MarkdownAst(
    val kind: MarkdownKind,
    val literal: String = "",
    val destination: String = "",
    val title: String = "",
    val number: Int = 1,
    val info: String = "",
    val header: Boolean = false,
    val alignment: String = "",
    val children: List<MarkdownAst> = emptyList(),
    val inlineUnits: Int = 0,
    val mediaCount: Int = 0,
    val revealUnits: Int = 0,
    val nodeCount: Int = 1,
) {
    internal val contentHash: Int = run {
        var h = kind.ordinal
        h = 31 * h + literal.hashCode()
        h = 31 * h + destination.hashCode()
        h = 31 * h + title.hashCode()
        h = 31 * h + number
        h = 31 * h + info.hashCode()
        h = 31 * h + if (header) 1231 else 1237
        h = 31 * h + alignment.hashCode()
        h = 31 * h + inlineUnits
        h = 31 * h + mediaCount
        h = 31 * h + revealUnits
        h = 31 * h + nodeCount
        h = 31 * h + children.size
        for (i in children.indices) {
            h = 31 * h + children[i].contentHash
        }
        h
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MarkdownAst) return false
        if (contentHash != other.contentHash ||
            kind != other.kind ||
            revealUnits != other.revealUnits ||
            nodeCount != other.nodeCount ||
            inlineUnits != other.inlineUnits ||
            mediaCount != other.mediaCount ||
            number != other.number ||
            header != other.header ||
            children.size != other.children.size ||
            literal.length != other.literal.length ||
            destination.length != other.destination.length ||
            literal != other.literal ||
            destination != other.destination ||
            title != other.title ||
            info != other.info ||
            alignment != other.alignment
        ) {
            return false
        }
        for (i in children.indices) {
            if (children[i] != other.children[i]) return false
        }
        return true
    }

    override fun hashCode(): Int = contentHash
}

internal class MarkdownIncrementalCheckpoint(
    val hasCr: Boolean,
    val hasFootnotes: Boolean,
    val hasRefDefOutsideFence: Boolean,
    val hasNormalizedLineDelta: Boolean,
    val allBlocksHaveSourceSpans: Boolean,
    val safeLimitOffset: Int,
)

@Immutable
internal data class MarkdownDocumentBlock(val offset: Int, val node: MarkdownAst)
@Immutable
internal data class MarkdownDocument(
    val source: String,
    val blocks: List<MarkdownDocumentBlock>,
    val configuration: String = MarkdownDocumentParser.CONFIGURATION,
    val complete: Boolean = true,
) {
    val revealUnits: Int = blocks.sumOf { it.node.revealUnits }
    val nodeCount: Int = blocks.sumOf { it.node.nodeCount }
    internal var incrementalCheckpoint: MarkdownIncrementalCheckpoint? = null
    private var cachedHash: Int = 0

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MarkdownDocument) return false
        if (complete != other.complete ||
            revealUnits != other.revealUnits ||
            nodeCount != other.nodeCount ||
            blocks.size != other.blocks.size ||
            source.length != other.source.length ||
            configuration != other.configuration
        ) {
            return false
        }
        val h1 = cachedHash
        val h2 = other.cachedHash
        if (h1 != 0 && h2 != 0 && h1 != h2) return false
        if (source != other.source) return false
        for (i in blocks.indices) {
            if (blocks[i] != other.blocks[i]) return false
        }
        return true
    }

    override fun hashCode(): Int {
        val existing = cachedHash
        if (existing != 0) return existing
        var h = source.hashCode()
        h = 31 * h + blocks.size
        for (i in blocks.indices) {
            val block = blocks[i]
            h = 31 * h + block.offset
            h = 31 * h + block.node.contentHash
        }
        h = 31 * h + configuration.hashCode()
        h = 31 * h + if (complete) 1231 else 1237
        cachedHash = h
        return h
    }
}
internal data class MarkdownSourcePart(val source: String, val math: Boolean, val offset: Int)
internal data class MarkdownFenceLine(val indent: Int, val char: Char, val length: Int, val info: String)

private val markdownContainerLanguages = setOf("markdown", "md", "gfm", "commonmark", "mdx", "rmd", "quarto")

internal fun isMarkdownContainerLanguage(info: String): Boolean =
    info.trim().substringBefore(' ').lowercase() in markdownContainerLanguages

internal data class MarkdownCardSummary(
    val title: String,
    val subtitle: String,
    val excerpt: String,
    val lineCount: Int,
    val codeBlockCount: Int,
)

internal fun summarizeMarkdownCard(code: String): MarkdownCardSummary {
    val trimmed = code.trimEnd('\n', '\r')
    if (trimmed.isBlank()) {
        return MarkdownCardSummary(
            title = tr("Markdown 文档", "Markdown document"),
            subtitle = tr("Markdown 文档 · 0 行", "Markdown document · 0 lines"),
            excerpt = "",
            lineCount = 0,
            codeBlockCount = 0,
        )
    }
    val lines = trimmed.lines()
    val lineCount = lines.size
    var openFence: MarkdownFenceLine? = null
    var codeBlockCount = 0
    var headingTitle: String? = null
    var headingLineIndex = -1
    var firstContentTitle: String? = null
    var firstContentLineIndex = -1
    val contentLines = ArrayList<Pair<Int, String>>(8)
    for (index in lines.indices) {
        val raw = lines[index]
        val fence = parseMarkdownFence(raw)
        if (fence != null) {
            if (openFence == null) {
                openFence = fence
                codeBlockCount++
            } else if (fence.info.isEmpty() && fence.char == openFence.char && fence.length >= openFence.length) {
                openFence = null
            }
            continue
        }
        if (openFence != null) continue
        val clean = raw.trim()
        if (clean.isEmpty()) continue
        if (headingTitle == null && clean.startsWith("#")) {
            val stripped = clean.trimStart('#').trim().replace("`", "").replace("**", "")
            if (stripped.isNotEmpty()) {
                headingTitle = stripped
                headingLineIndex = index
            }
        }
        val strippedLine = clean
            .removePrefix("- ")
            .removePrefix("* ")
            .removePrefix("> ")
            .trimStart('#')
            .trim()
            .replace("`", "")
            .replace("**", "")
        if (strippedLine.isNotEmpty()) {
            if (firstContentTitle == null) {
                firstContentTitle = strippedLine
                firstContentLineIndex = index
            }
            if (contentLines.size < 6) {
                contentLines.add(index to strippedLine)
            }
        }
    }
    val titleIndex = if (headingTitle != null) headingLineIndex else firstContentLineIndex
    val rawTitle = headingTitle ?: firstContentTitle ?: tr("Markdown 文档", "Markdown document")
    val title = if (rawTitle.length > 44) safeUtf16Prefix(rawTitle, 44).trimEnd() + "…" else rawTitle
    val excerpt = contentLines
        .asSequence()
        .filter { it.first != titleIndex }
        .map { it.second }
        .take(2)
        .joinToString("\n")
    val subtitle = buildString {
        append(tr("Markdown 文档 · $lineCount 行", "Markdown document · $lineCount lines"))
        if (codeBlockCount > 0) {
            append(tr(" · 含 $codeBlockCount 个代码块", " · $codeBlockCount code blocks"))
        }
    }
    return MarkdownCardSummary(
        title = title,
        subtitle = subtitle,
        excerpt = excerpt,
        lineCount = lineCount,
        codeBlockCount = codeBlockCount,
    )
}

internal fun parseMarkdownFence(line: String): MarkdownFenceLine? {
    var indent = 0
    while (indent < line.length && (line[indent] == ' ' || line[indent] == '\t')) indent++
    if (indent >= line.length) return null
    val char = line[indent]
    if (char != '`' && char != '~') return null
    var length = 0
    while (indent + length < line.length && line[indent + length] == char) length++
    if (length < 3) return null
    val info = line.substring(indent + length).trim()
    if (char == '`' && info.contains('`')) return null
    return MarkdownFenceLine(indent, char, length, info)
}

private fun widenMarkdownFenceLine(line: String, fence: MarkdownFenceLine, targetLength: Int): String {
    if (targetLength <= fence.length) return line
    return buildString(line.length + targetLength - fence.length) {
        append(line, 0, fence.indent)
        repeat(targetLength) { append(fence.char) }
        append(line, fence.indent + fence.length, line.length)
    }
}

private val carouselSlideCommentRegex = Regex("<!--\\s*slide\\s*-->")

private fun parseStrictCommonMarkFence(line: String): MarkdownFenceLine? {
    var indent = 0
    while (indent < line.length && line[indent] == ' ' && indent < 3) indent++
    if (indent >= line.length) return null
    val char = line[indent]
    if (char != '`' && char != '~') return null
    var length = 0
    while (indent + length < line.length && line[indent + length] == char) length++
    if (length < 3) return null
    val info = line.substring(indent + length).trim()
    if (char == '`' && info.contains('`')) return null
    return MarkdownFenceLine(indent, char, length, info)
}

private data class NormalizedFenceLines(
    val lines: List<String>,
    val safeLimitLine: Int,
    val hasLineDelta: Boolean,
)

private fun normalizeMarkdownFenceLines(lines: List<String>): NormalizedFenceLines {
    val n = lines.size
    if (n < 2) return NormalizedFenceLines(lines, n, false)
    val parsed = arrayOfNulls<MarkdownFenceLine>(n)
    val fenceIndices = IntArray(n)
    var fenceCount = 0
    for (idx in 0 until n) {
        val f = parseMarkdownFence(lines[idx])
        if (f != null) {
            parsed[idx] = f
            fenceIndices[fenceCount++] = idx
        }
    }
    if (fenceCount < 2) return NormalizedFenceLines(lines, n, false)
    val maxBareBacktickAfter = IntArray(n)
    val maxBareTildeAfter = IntArray(n)
    var maxBacktick = 0
    var maxTilde = 0
    for (fk in fenceCount - 1 downTo 0) {
        val idx = fenceIndices[fk]
        maxBareBacktickAfter[idx] = maxBacktick
        maxBareTildeAfter[idx] = maxTilde
        val f = parsed[idx]!!
        if (f.info.isEmpty()) {
            if (f.char == '`') maxBacktick = maxOf(maxBacktick, f.length)
            else if (f.char == '~') maxTilde = maxOf(maxTilde, f.length)
        }
    }
    var result: MutableList<String>? = null
    val innerStepBudget = maxOf(n * 4, 4096)
    var totalInnerSteps = 0
    var fencePos = 0
    var safeLimitLine = n
    while (fencePos < fenceCount) {
        val i = fenceIndices[fencePos]
        val outer = parsed[i]!!
        val infoTag = outer.info.substringBefore(' ').lowercase()
        val isCarousel = infoTag == "carousel"
        val isMarkdownContainer = isCarousel || infoTag in markdownContainerLanguages
        val innerStack = mutableListOf<MarkdownFenceLine>()
        var maxInnerSameChar = 0
        var closeIndex = -1
        var closeFencePos = -1
        var firstBareCloseIndex = -1
        var firstBareClosePos = -1
        var hasIndentedBareInside = false
        var budgetExceeded = false
        var fk = fencePos + 1
        while (fk < fenceCount) {
            if (++totalInnerSteps > innerStepBudget) {
                budgetExceeded = true
                break
            }
            val j = fenceIndices[fk]
            val fence = parsed[j]!!
            if (isMarkdownContainer && fence.info.isEmpty() && fence.indent > outer.indent) {
                hasIndentedBareInside = true
            }
            if (firstBareCloseIndex == -1 && fence.info.isEmpty() && fence.char == outer.char && fence.length >= outer.length) {
                firstBareCloseIndex = j
                firstBareClosePos = fk
            }
            if (fence.info.isNotEmpty()) {
                innerStack.add(fence)
                if (fence.char == outer.char) maxInnerSameChar = maxOf(maxInnerSameChar, fence.length)
            } else if (innerStack.isNotEmpty()) {
                val top = innerStack.last()
                if (fence.char == top.char && fence.length >= top.length) {
                    innerStack.removeAt(innerStack.lastIndex)
                }
                if (fence.char == outer.char) maxInnerSameChar = maxOf(maxInnerSameChar, fence.length)
            } else if (
                isMarkdownContainer &&
                fence.indent > outer.indent &&
                (if (fence.char == '`') maxBareBacktickAfter[j] else maxBareTildeAfter[j]) >= fence.length
            ) {
                innerStack.add(fence)
                if (fence.char == outer.char) maxInnerSameChar = maxOf(maxInnerSameChar, fence.length)
            } else if (fence.char == outer.char && fence.length >= outer.length) {
                closeIndex = j
                closeFencePos = fk
                break
            }
            fk++
        }
        if (budgetExceeded) {
            safeLimitLine = minOf(safeLimitLine, i)
            break
        }
        if (isCarousel) {
            if (closeIndex == -1 || parsed[closeIndex]!!.indent > outer.indent || hasIndentedBareInside) {
                safeLimitLine = minOf(safeLimitLine, i)
            }
            val mutable = result ?: lines.toMutableList().also { result = it }
            mutable[i] = ""
            val endExclusive = if (closeIndex != -1) closeIndex else n
            if (closeIndex != -1) mutable[closeIndex] = ""
            var nestedFence: MarkdownFenceLine? = null
            for (k in (i + 1) until endExclusive) {
                val f = parsed[k]
                if (f != null) {
                    if (nestedFence == null) {
                        nestedFence = f
                    } else if (f.info.isEmpty() && f.char == nestedFence.char && f.length >= nestedFence.length) {
                        nestedFence = null
                    }
                } else if (nestedFence == null && mutable[k].contains("<!--")) {
                    val cleaned = mutable[k].replace(carouselSlideCommentRegex, "\n\n")
                    mutable[k] = if (cleaned.isBlank()) "" else cleaned
                }
            }
            fencePos = if (closeFencePos != -1) closeFencePos + 1 else fenceCount
        } else if (closeIndex != -1 || isMarkdownContainer) {
            if (closeIndex == -1 || (isMarkdownContainer && (parsed[closeIndex]!!.indent > outer.indent || hasIndentedBareInside))) {
                safeLimitLine = minOf(safeLimitLine, i)
            }
            if (maxInnerSameChar >= outer.length) {
                val targetLength = maxInnerSameChar + 1
                val mutable = result ?: lines.toMutableList().also { result = it }
                mutable[i] = widenMarkdownFenceLine(mutable[i], outer, targetLength)
                if (closeIndex != -1) {
                    val closeFence = parsed[closeIndex]!!
                    mutable[closeIndex] = widenMarkdownFenceLine(mutable[closeIndex], closeFence, targetLength)
                }
            }
            fencePos = if (closeFencePos != -1) closeFencePos + 1 else fenceCount
        } else {
            safeLimitLine = minOf(safeLimitLine, i)
            fencePos = if (firstBareClosePos != -1) firstBareClosePos + 1 else fenceCount
        }
    }
    return NormalizedFenceLines(result ?: lines, safeLimitLine, result != null)
}

private data class FootnoteDefinitionDraft(
    val key: String,
    val label: String,
    val body: String,
    val offset: Int,
)

private data class MarkdownSplitSource(
    val parts: List<MarkdownSourcePart>,
    val footnotes: LinkedHashMap<String, FootnoteDefinitionDraft>,
    val hasRefDefOutsideFence: Boolean,
    val safeLimitOffset: Int,
    val hasNormalizedLineDelta: Boolean,
)

private val footnoteDefStartRegex = Regex("""^ {0,3}\[\^([^\s\[\]\n]+)\]:(?:[ \t]+(.*)|[ \t]*)$""")
private val footnoteRefRegex = Regex("""\[\^([^\s\[\]\n]+)\]""")
private val footnoteInterruptHeadingRegex = Regex("""^ {0,3}#{1,6}(?:[ \t]|$)""")
private val footnoteInterruptRuleRegex = Regex("""^ {0,3}(?:(?:\*[ \t]*){3,}|(?:-[ \t]*){3,}|(?:_[ \t]*){3,})$""")
private val footnoteInterruptListRegex = Regex("""^ {0,3}(?:[-*+][ \t]+|\d{1,9}[.)][ \t]+)""")

private fun leadingIndentSpaces(line: String): Int {
    if (line.isEmpty()) return 0
    if (line[0] == '\t') return 4
    var spaces = 0
    while (spaces < line.length && line[spaces] == ' ') spaces++
    return if (spaces < line.length) spaces else 0
}

private fun isFootnoteIndentedContinuation(line: String): Boolean = leadingIndentSpaces(line) >= 2

private fun stripFootnoteIndent(line: String, maxSpaces: Int): String {
    if (line.isEmpty()) return line
    if (line[0] == '\t') return line.substring(1)
    var strip = 0
    val limit = maxSpaces.coerceIn(1, 4)
    while (strip < limit && strip < line.length && line[strip] == ' ') strip++
    return line.substring(strip)
}

private fun interruptsFootnoteParagraph(line: String): Boolean {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return true
    if (parseMarkdownFence(line) != null) return true
    if (trimmed.startsWith("$$") || trimmed.startsWith("\\[")) return true
    if (trimmed.startsWith(">") || trimmed.startsWith("|")) return true
    if (footnoteDefStartRegex.matches(line)) return true
    if (footnoteInterruptHeadingRegex.containsMatchIn(line)) return true
    if (footnoteInterruptRuleRegex.matches(line)) return true
    if (footnoteInterruptListRegex.containsMatchIn(line)) return true
    return false
}

internal fun markdownSourceParts(source: String): List<MarkdownSourcePart> =
    splitMarkdownSource(source, extractFootnotes = false).parts

private fun splitMarkdownSource(
    source: String,
    extractFootnotes: Boolean,
    baseOffset: Int = 0,
): MarkdownSplitSource {
    val rawLines = source.lines()
    val normalized = normalizeMarkdownFenceLines(rawLines)
    val lines = normalized.lines
    val fenceSafeLimitLine = normalized.safeLimitLine
    val result = mutableListOf<MarkdownSourcePart>()
    val footnotes = LinkedHashMap<String, FootnoteDefinitionDraft>()
    val text = StringBuilder(); val math = StringBuilder()
    var openFence: MarkdownFenceLine? = null; var mathClose: String? = null
    var strictFence: MarkdownFenceLine? = null
    var offset = baseOffset; var textOffset = baseOffset; var mathOffset = baseOffset
    var openFenceStartOffset = Int.MAX_VALUE
    var safeLimitOffset = Int.MAX_VALUE
    var hasRefDefOutsideFence = false
    val mayContainFootnotes = extractFootnotes && source.contains("[^")
    fun flush() { if (text.isNotEmpty()) { result += MarkdownSourcePart(text.toString(), false, textOffset); text.clear() } }
    var index = 0
    while (index < lines.size) {
        if (index == fenceSafeLimitLine) {
            safeLimitOffset = minOf(safeLimitOffset, offset)
        }
        val line = lines[index]
        val rawLength = rawLines[index].length
        val t = line.trim()
        if (mathClose != null) {
            if (t.endsWith(mathClose)) {
                math.append(line.substringBeforeLast(mathClose))
                result += MarkdownSourcePart(math.toString().trim(), true, mathOffset)
                math.clear(); mathClose = null; textOffset = offset + rawLength + 1
            } else math.append(line).append('\n')
            offset += rawLength + 1
            index++
            continue
        }
        val fence = parseMarkdownFence(line)
        if (fence != null) {
            if (openFence == null) {
                openFence = fence
                openFenceStartOffset = offset
            } else if (fence.info.isEmpty() && fence.char == openFence.char && fence.length >= openFence.length) {
                openFence = null
                openFenceStartOffset = Int.MAX_VALUE
            }
        }
        val strict = parseStrictCommonMarkFence(line)
        if (strict != null) {
            if (strictFence == null) {
                strictFence = strict
            } else if (strict.info.isEmpty() && strict.char == strictFence.char && strict.length >= strictFence.length) {
                strictFence = null
            }
        }
        if (strictFence == null && !hasRefDefOutsideFence && line.contains("]:")) {
            hasRefDefOutsideFence = true
        }
        if (openFence == null && mayContainFootnotes) {
            val defMatch = footnoteDefStartRegex.matchEntire(line)
            if (defMatch != null) {
                val label = defMatch.groupValues[1]
                val key = label.lowercase()
                val firstRest = defMatch.groupValues[2]
                val defOffset = offset
                val bodyLines = mutableListOf<String>()
                if (firstRest.isNotEmpty()) bodyLines.add(firstRest)
                var defFence = parseMarkdownFence(firstRest)
                var baseIndent = 0
                var nextIdx = index + 1
                while (nextIdx < lines.size) {
                    val candidate = lines[nextIdx]
                    if (defFence != null) {
                        val stripped = stripFootnoteIndent(candidate, if (baseIndent > 0) baseIndent else 4)
                        val closing = parseMarkdownFence(stripped)
                        if (closing != null && closing.info.isEmpty() && closing.char == defFence.char && closing.length >= defFence.length) {
                            defFence = null
                        }
                        bodyLines.add(stripped)
                        nextIdx++
                        continue
                    }
                    if (candidate.isBlank()) {
                        var look = nextIdx + 1
                        while (look < lines.size && lines[look].isBlank()) look++
                        if (look < lines.size && isFootnoteIndentedContinuation(lines[look]) && !footnoteDefStartRegex.matches(lines[look])) {
                            if (bodyLines.isNotEmpty()) bodyLines.add("")
                            nextIdx = look
                            continue
                        }
                        break
                    }
                    if (footnoteDefStartRegex.matches(candidate)) break
                    if (isFootnoteIndentedContinuation(candidate)) {
                        if (baseIndent == 0) {
                            baseIndent = leadingIndentSpaces(candidate).coerceIn(2, 4)
                        }
                        val stripped = stripFootnoteIndent(candidate, baseIndent)
                        val innerFence = parseMarkdownFence(stripped)
                        if (innerFence != null) defFence = innerFence
                        bodyLines.add(stripped)
                        nextIdx++
                        continue
                    }
                    if (bodyLines.isEmpty() || interruptsFootnoteParagraph(candidate)) break
                    bodyLines.add(candidate.trimStart())
                    nextIdx++
                }
                val defBody = bodyLines.joinToString("\n").trimEnd()
                if (defBody.isNotBlank()) {
                    footnotes.putIfAbsent(key, FootnoteDefinitionDraft(key, label, defBody, defOffset))
                    if (text.isEmpty()) textOffset = offset
                    for (consumed in index until nextIdx) {
                        val len = rawLines[consumed].length
                        if (len > 0) text.append(" ".repeat(len))
                        text.append('\n')
                        offset += len + 1
                    }
                    index = nextIdx
                    continue
                }
            }
        }
        if (openFence == null && (t.startsWith("$$") || t.startsWith("\\["))) {
            flush(); mathOffset = offset
            val open = t.take(2); val close = if (open == "$$") "$$" else "\\]"
            val rest = t.drop(2)
            if (rest.endsWith(close)) {
                result += MarkdownSourcePart(rest.dropLast(2).trim(), true, offset)
                textOffset = offset + rawLength + 1
            } else { mathClose = close; math.append(rest).append('\n') }
        } else { if (text.isEmpty()) textOffset = offset; text.append(line).append('\n') }
        offset += rawLength + 1
        index++
    }
    if (openFence != null) {
        safeLimitOffset = minOf(safeLimitOffset, openFenceStartOffset)
    }
    if (mathClose != null) {
        safeLimitOffset = minOf(safeLimitOffset, mathOffset)
        if (text.isEmpty()) textOffset = mathOffset
        text.append(if (mathClose == "$$") "$$" else "\\[").append(math)
    }
    flush()
    return MarkdownSplitSource(result.toList(), footnotes, hasRefDefOutsideFence, safeLimitOffset, normalized.hasLineDelta)
}

private fun Node.childNodes(): List<Node> = buildList { var node = firstChild; while (node != null) { add(node); node = node.next } }

private fun rawSourceForNode(node: Node, partSource: String?): String? {
    if (partSource == null) return null
    val spans = node.sourceSpans
    if (spans.isEmpty()) return null
    if (spans.size == 1) {
        val s = spans[0]
        val end = s.inputIndex + s.length
        return if (s.inputIndex in 0..partSource.length && end in s.inputIndex..partSource.length) {
            partSource.substring(s.inputIndex, end)
        } else null
    }
    val sb = StringBuilder()
    for (s in spans) {
        val end = s.inputIndex + s.length
        if (s.inputIndex !in 0..partSource.length || end !in s.inputIndex..partSource.length) return null
        sb.append(partSource, s.inputIndex, end)
    }
    return sb.toString()
}

private fun escapedLiteralPositions(literal: String, rawSlice: String?): BooleanArray? {
    if (rawSlice == null || rawSlice == literal || '\\' !in rawSlice) return null
    val escaped = BooleanArray(literal.length)
    var r = 0
    var l = 0
    while (l < literal.length && r < rawSlice.length) {
        if (rawSlice[r] == '\\' && r + 1 < rawSlice.length && rawSlice[r + 1] == literal[l]) {
            escaped[l] = true
            r += 2
            l++
        } else if (rawSlice[r] == literal[l]) {
            r++
            l++
        } else if (rawSlice[r] == '&') {
            val semi = rawSlice.indexOf(';', r + 1)
            if (semi > r && semi - r <= 32) {
                r = semi + 1
                l++
            } else {
                r++
            }
        } else {
            r++
        }
    }
    return escaped
}

private fun splitFootnoteRefTextNodes(
    literal: String,
    rawSlice: String?,
    footnoteKeys: Set<String>,
): List<MarkdownAst>? {
    if (footnoteKeys.isEmpty() || "[^" !in literal) return null
    val escaped = escapedLiteralPositions(literal, rawSlice)
    var cursor = 0
    var parts: MutableList<MarkdownAst>? = null
    for (match in footnoteRefRegex.findAll(literal)) {
        val start = match.range.first
        if (escaped != null && start < escaped.size && escaped[start]) continue
        val key = match.groupValues[1].lowercase()
        if (key !in footnoteKeys) continue
        val list = parts ?: mutableListOf<MarkdownAst>().also { parts = it }
        if (start > cursor) {
            val prefix = literal.substring(cursor, start)
            list.add(MarkdownAst(MarkdownKind.TEXT, literal = prefix, inlineUnits = prefix.length, revealUnits = prefix.length))
        }
        list.add(
            MarkdownAst(
                kind = MarkdownKind.FOOTNOTE_REF,
                literal = "[$key]",
                destination = key,
                inlineUnits = key.length + 2,
                revealUnits = key.length + 2,
            ),
        )
        cursor = match.range.last + 1
    }
    val out = parts ?: return null
    if (cursor < literal.length) {
        val suffix = literal.substring(cursor)
        out.add(MarkdownAst(MarkdownKind.TEXT, literal = suffix, inlineUnits = suffix.length, revealUnits = suffix.length))
    }
    return out
}

private fun resolveSoftBreaks(nodes: List<MarkdownAst>): List<MarkdownAst> {
    if (nodes.none { it.kind == MarkdownKind.SOFT_BREAK }) return nodes
    return nodes.mapIndexed { index, node ->
        if (node.kind == MarkdownKind.SOFT_BREAK &&
            joinsWithoutSpace(edgeCodePoint(nodes.getOrNull(index - 1), last = true), edgeCodePoint(nodes.getOrNull(index + 1), last = false))
        ) {
            node.copy(literal = "", inlineUnits = 0, revealUnits = 0)
        } else {
            node
        }
    }
}

private fun edgeCodePoint(node: MarkdownAst?, last: Boolean): Int? = when (node?.kind) {
    MarkdownKind.TEXT -> when {
        node.literal.isEmpty() -> null
        last -> node.literal.codePointBefore(node.literal.length)
        else -> node.literal.codePointAt(0)
    }
    MarkdownKind.STRONG, MarkdownKind.EMPHASIS, MarkdownKind.STRIKE, MarkdownKind.LINK ->
        edgeCodePoint(if (last) node.children.lastOrNull() else node.children.firstOrNull(), last)
    else -> null
}

private fun joinsWithoutSpace(before: Int?, after: Int?): Boolean {
    if (before == null || after == null) return false
    val beforeCjk = isUnspacedCjk(before)
    val afterCjk = isUnspacedCjk(after)
    return (beforeCjk && (afterCjk || isSharedPunctuation(after))) || (afterCjk && isSharedPunctuation(before))
}

private fun isUnspacedCjk(codePoint: Int): Boolean =
    codePoint !in 0xAC00..0xD7AF && !isSharedPunctuation(codePoint) &&
        (TypesetEngine.isCjkIdeographCodePoint(codePoint) ||
            (codePoint <= 0xFFFF && TypesetEngine.isCjkPunctuation(codePoint.toChar())))

private fun isSharedPunctuation(codePoint: Int): Boolean =
    codePoint == '“'.code || codePoint == '”'.code || codePoint == '‘'.code || codePoint == '’'.code ||
        codePoint == '…'.code || codePoint == '—'.code

internal fun freezeMarkdownNode(node: Node): MarkdownAst = freezeMarkdownNode(node, null, emptySet())

private fun freezeMarkdownNode(
    node: Node,
    partSource: String?,
    footnoteKeys: Set<String>,
): MarkdownAst {
    val children = buildList {
        for (rawChild in node.childNodes()) {
            if (rawChild is Text && footnoteKeys.isNotEmpty()) {
                val split = splitFootnoteRefTextNodes(rawChild.literal, rawSourceForNode(rawChild, partSource), footnoteKeys)
                if (split != null) {
                    addAll(split)
                    continue
                }
            }
            val frozen = freezeMarkdownNode(rawChild, partSource, footnoteKeys)
            if (frozen.kind == MarkdownKind.CODE_BLOCK && frozen.literal.isBlank()) continue
            add(frozen)
        }
    }.let(::resolveSoftBreaks)
    val kind = when (node) {
        is Document -> MarkdownKind.DOCUMENT; is Paragraph -> MarkdownKind.PARAGRAPH
        is Heading -> MarkdownKind.HEADING; is FencedCodeBlock, is IndentedCodeBlock -> MarkdownKind.CODE_BLOCK
        is BlockQuote -> MarkdownKind.QUOTE; is BulletList -> MarkdownKind.BULLET_LIST; is OrderedList -> MarkdownKind.ORDERED_LIST
        is TableBlock -> MarkdownKind.TABLE; is TableHead -> MarkdownKind.TABLE_HEAD; is TableBody -> MarkdownKind.TABLE_BODY
        is TableRow -> MarkdownKind.TABLE_ROW; is TableCell -> MarkdownKind.TABLE_CELL; is ThematicBreak -> MarkdownKind.RULE
        is HtmlBlock -> MarkdownKind.HTML_BLOCK; is Text -> MarkdownKind.TEXT; is SoftLineBreak -> MarkdownKind.SOFT_BREAK
        is HardLineBreak -> MarkdownKind.HARD_BREAK; is Code -> MarkdownKind.CODE; is StrongEmphasis -> MarkdownKind.STRONG
        is Emphasis -> MarkdownKind.EMPHASIS; is Strikethrough -> MarkdownKind.STRIKE; is Link -> MarkdownKind.LINK
        is Image -> MarkdownKind.IMAGE; is HtmlInline -> MarkdownKind.HTML_INLINE
        is InlineMathNode -> MarkdownKind.INLINE_MATH; else -> MarkdownKind.OTHER
    }
    val literal = when (node) { is Text -> node.literal; is Code -> node.literal; is HtmlInline -> node.literal; is HtmlBlock -> node.literal
        is FencedCodeBlock -> node.literal.trimEnd('\n'); is IndentedCodeBlock -> node.literal.trimEnd('\n')
        is InlineMathNode -> node.expression; is SoftLineBreak -> " "; else -> "" }
    val destination = when (node) { is Link -> node.destination; is Image -> node.destination; is InlineMathNode -> node.source; else -> "" }
    val media = when {
        kind == MarkdownKind.IMAGE -> 1
        kind == MarkdownKind.LINK && markdownResourceLink(destination) -> 1
        (kind == MarkdownKind.HTML_INLINE || kind == MarkdownKind.HTML_BLOCK) && literal.contains("agent-embed", ignoreCase = true) -> agentEmbedMediaCount(literal)
        else -> children.sumOf { it.mediaCount }
    }
    val inline = when (kind) {
        MarkdownKind.TEXT, MarkdownKind.FOOTNOTE_REF, MarkdownKind.SOFT_BREAK -> literal.length
        MarkdownKind.HTML_INLINE -> if (isAgentEmbedInlineTag(literal)) 0 else literal.length
        MarkdownKind.HARD_BREAK -> 1
        MarkdownKind.INLINE_MATH -> destination.length
        MarkdownKind.CODE -> literal.length + 2
        MarkdownKind.IMAGE -> 0
        MarkdownKind.LINK -> children.sumOf { it.inlineUnits }
        else -> children.sumOf { it.inlineUnits }
    }
    val number = when (node) { is Heading -> node.level; is OrderedList -> node.markerStartNumber ?: 1; else -> 1 }
    val units = when (kind) {
        MarkdownKind.PARAGRAPH, MarkdownKind.HEADING, MarkdownKind.TABLE_CELL -> inline + media
        MarkdownKind.CODE_BLOCK -> literal.length.coerceAtLeast(1)
        MarkdownKind.HTML_BLOCK -> literal.length
        MarkdownKind.RULE -> 1
        MarkdownKind.BULLET_LIST, MarkdownKind.ORDERED_LIST -> children.mapIndexed { index, child ->
            val marker = if (kind == MarkdownKind.ORDERED_LIST) "${number + index}." else "•"
            marker.length + child.revealUnits
        }.sum()
        else -> children.sumOf { it.revealUnits }.takeIf { children.isNotEmpty() } ?: inline
    }
    return MarkdownAst(kind, literal, destination, (node as? Link)?.title.orEmpty(), number,
        (node as? FencedCodeBlock)?.info?.substringBefore(' ').orEmpty(), (node as? TableCell)?.isHeader ?: false,
        (node as? TableCell)?.alignment?.name.orEmpty(), children.toList(), inline, media, units, 1 + children.sumOf { it.nodeCount })
}

private fun collectFootnoteRefOrder(
    node: MarkdownAst,
    footnoteKeys: Set<String>,
    numberByKey: LinkedHashMap<String, Int>,
    queue: ArrayDeque<String>,
) {
    if (node.kind == MarkdownKind.FOOTNOTE_REF) {
        val key = node.destination
        if (key in footnoteKeys && key !in numberByKey) {
            numberByKey[key] = numberByKey.size + 1
            queue.addLast(key)
        }
        return
    }
    for (child in node.children) {
        collectFootnoteRefOrder(child, footnoteKeys, numberByKey, queue)
    }
}

private fun stampFootnoteNumbers(node: MarkdownAst, numberByKey: Map<String, Int>): MarkdownAst {
    if (node.kind == MarkdownKind.FOOTNOTE_REF) {
        val assigned = numberByKey[node.destination] ?: return node
        val text = "[$assigned]"
        if (node.number == assigned && node.literal == text && node.inlineUnits == text.length && node.revealUnits == text.length) {
            return node
        }
        return node.copy(literal = text, number = assigned, inlineUnits = text.length, revealUnits = text.length)
    }
    if (node.children.isEmpty()) return node
    var changed = false
    val updatedChildren = node.children.map { child ->
        val stamped = stampFootnoteNumbers(child, numberByKey)
        if (stamped !== child) changed = true
        stamped
    }
    if (!changed) return node
    val inline = when (node.kind) {
        MarkdownKind.TEXT, MarkdownKind.HTML_INLINE, MarkdownKind.FOOTNOTE_REF, MarkdownKind.SOFT_BREAK -> node.literal.length
        MarkdownKind.HARD_BREAK -> 1
        MarkdownKind.INLINE_MATH -> node.destination.length
        MarkdownKind.CODE -> node.literal.length + 2
        MarkdownKind.IMAGE -> 0
        else -> updatedChildren.sumOf { it.inlineUnits }
    }
    val units = when (node.kind) {
        MarkdownKind.PARAGRAPH, MarkdownKind.HEADING, MarkdownKind.TABLE_CELL -> inline + node.mediaCount
        MarkdownKind.CODE_BLOCK -> node.literal.length.coerceAtLeast(1)
        MarkdownKind.HTML_BLOCK -> node.literal.length
        MarkdownKind.RULE -> 1
        MarkdownKind.BULLET_LIST, MarkdownKind.ORDERED_LIST -> updatedChildren.mapIndexed { index, child ->
            val marker = if (node.kind == MarkdownKind.ORDERED_LIST) "${node.number + index}." else "•"
            marker.length + child.revealUnits
        }.sum()
        else -> updatedChildren.sumOf { it.revealUnits }.takeIf { updatedChildren.isNotEmpty() } ?: inline
    }
    return node.copy(
        children = updatedChildren,
        inlineUnits = inline,
        revealUnits = units,
        nodeCount = 1 + updatedChildren.sumOf { it.nodeCount },
    )
}

internal class MarkdownDocumentParser {
    private val parser = Parser.builder().extensions(
        listOf(TablesExtension.create(), StrikethroughExtension.builder().requireTwoTildes(true).build()),
    )
        .customInlineContentParserFactory(InlineMathParserFactory)
        .includeSourceSpans(org.commonmark.parser.IncludeSourceSpans.BLOCKS_AND_INLINES).build()
    private val parseCount = java.util.concurrent.atomic.AtomicLong()
    private val parseNanosTotal = java.util.concurrent.atomic.AtomicLong()
    private val reusedBlockCount = java.util.concurrent.atomic.AtomicLong()
    private val incrementalHitCount = java.util.concurrent.atomic.AtomicLong()
    val parses: Long get() = parseCount.get()
    val parseNanos: Long get() = parseNanosTotal.get()
    val reusedBlocks: Long get() = reusedBlockCount.get()
    val incrementalHits: Long get() = incrementalHitCount.get()

    private class FragmentParseResult(
        val blocks: List<MarkdownDocumentBlock>,
        val allHaveSourceSpans: Boolean,
    )

    private fun parseFragmentBlocks(
        parts: List<MarkdownSourcePart>,
        footnoteKeys: Set<String>,
        onParse: () -> Unit,
    ): FragmentParseResult {
        var allHaveSourceSpans = true
        val blocks = buildList {
            parts.forEach { part ->
                if (part.math) {
                    val node = MarkdownAst(MarkdownKind.MATH, literal = part.source, revealUnits = part.source.length.coerceAtLeast(1))
                    add(MarkdownDocumentBlock(part.offset, node))
                } else {
                    onParse()
                    val document = parser.parse(part.source)
                    document.childNodes().forEachIndexed { index, raw ->
                        val node = freezeMarkdownNode(raw, part.source, footnoteKeys)
                        if (node.kind == MarkdownKind.CODE_BLOCK && node.literal.isBlank()) return@forEachIndexed
                        val firstSpan = raw.sourceSpans.firstOrNull()
                        if (firstSpan == null) allHaveSourceSpans = false
                        val at = part.offset + (firstSpan?.inputIndex ?: index)
                        add(MarkdownDocumentBlock(at, node))
                    }
                }
            }
        }
        return FragmentParseResult(blocks, allHaveSourceSpans)
    }

    private fun isSafeAnchorLineStart(source: String, offset: Int, prevLen: Int): Boolean {
        if (offset < 2 || offset >= prevLen) return false
        if (source[offset - 1] != '\n') return false
        var prevLinePos = offset - 2
        while (prevLinePos >= 0 && source[prevLinePos] != '\n') {
            val c = source[prevLinePos]
            if (c != ' ' && c != '\t') return false
            prevLinePos--
        }
        val firstNewline = source.indexOf('\n', offset)
        if (firstNewline < 0 || firstNewline >= prevLen) return false
        val ch = source[offset]
        if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') return false
        if (ch == '-' || ch == '+' || ch == '*' || ch == '>' || ch == '|' || ch == '<' || ch == '=' || ch == '[' || ch == '~' || ch == '`') return false
        if (ch in '0'..'9') return false
        return true
    }

    private fun hasCarriageReturnInRange(source: String, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (source[i] == '\r') return true
        }
        return false
    }

    private fun tryIncrementalParse(
        source: String,
        complete: Boolean,
        previous: MarkdownDocument,
        onParse: () -> Unit,
    ): Pair<MarkdownDocument, Long>? {
        val checkpoint = previous.incrementalCheckpoint ?: return null
        if (checkpoint.hasCr || checkpoint.hasFootnotes || checkpoint.hasRefDefOutsideFence || checkpoint.hasNormalizedLineDelta || !checkpoint.allBlocksHaveSourceSpans) {
            return null
        }
        val prevSource = previous.source
        val prevLen = prevSource.length
        if (source.length <= prevLen || prevLen == 0 || prevSource[prevLen - 1] == '\r') return null
        if (!source.startsWith(prevSource)) return null
        if (hasCarriageReturnInRange(source, prevLen, source.length)) return null

        val prevBlocks = previous.blocks
        if (prevBlocks.size < 3) return null
        var anchorIdx = -1
        for (k in prevBlocks.size - 2 downTo 1) {
            val candidateOffset = prevBlocks[k].offset
            if (candidateOffset > checkpoint.safeLimitOffset) continue
            if (prevBlocks[k - 1].node.kind == MarkdownKind.HTML_BLOCK) continue
            if (isSafeAnchorLineStart(source, candidateOffset, prevLen)) {
                anchorIdx = k
                break
            }
        }
        if (anchorIdx < 1) return null

        val anchorBlock = prevBlocks[anchorIdx]
        val anchorOffset = anchorBlock.offset
        val tail = source.substring(anchorOffset)
        val tailSplit = splitMarkdownSource(tail, extractFootnotes = true, baseOffset = anchorOffset)
        if (tailSplit.hasRefDefOutsideFence || tailSplit.hasNormalizedLineDelta || tailSplit.footnotes.isNotEmpty()) return null

        val tailParsed = parseFragmentBlocks(tailSplit.parts, emptySet(), onParse)
        if (!tailParsed.allHaveSourceSpans) return null
        val tailBlocks = tailParsed.blocks
        if (tailBlocks.isEmpty()) return null
        if (tailBlocks[0].offset != anchorOffset || tailBlocks[0].node != anchorBlock.node) return null

        val merged = ArrayList<MarkdownDocumentBlock>(anchorIdx + tailBlocks.size)
        for (i in 0 until anchorIdx) {
            merged.add(prevBlocks[i])
        }
        merged.add(anchorBlock)
        var reused = (anchorIdx + 1).toLong()
        for (i in 1 until tailBlocks.size) {
            val candidate = tailBlocks[i]
            var retained: MarkdownDocumentBlock? = null
            for (pIdx in (anchorIdx + 1) until prevBlocks.size) {
                val oldBlock = prevBlocks[pIdx]
                if (oldBlock.offset == candidate.offset) {
                    if (oldBlock.node == candidate.node) {
                        retained = oldBlock
                    }
                    break
                }
            }
            if (retained != null) {
                reused++
                merged.add(retained)
            } else {
                merged.add(candidate)
            }
        }
        val doc = MarkdownDocument(source, merged, complete = complete)
        doc.incrementalCheckpoint = MarkdownIncrementalCheckpoint(
            hasCr = false,
            hasFootnotes = false,
            hasRefDefOutsideFence = false,
            hasNormalizedLineDelta = false,
            allBlocksHaveSourceSpans = true,
            safeLimitOffset = tailSplit.safeLimitOffset,
        )
        return doc to reused
    }

    fun parse(source: String, complete: Boolean, previous: MarkdownDocument? = null): MarkdownDocument {
        val begin = System.nanoTime()
        var localParses = 0L
        var localReused = 0L
        val validPrevious = previous?.takeIf { it.configuration == CONFIGURATION }
        if (validPrevious != null) {
            val incremental = tryIncrementalParse(source, complete, validPrevious) { localParses++ }
            if (incremental != null) {
                localReused = incremental.second
                incrementalHitCount.incrementAndGet()
                if (localParses > 0L) parseCount.addAndGet(localParses)
                if (localReused > 0L) reusedBlockCount.addAndGet(localReused)
                parseNanosTotal.addAndGet(System.nanoTime() - begin)
                return incremental.first
            }
        }
        val old = validPrevious?.blocks?.associateBy { it.offset }.orEmpty()
        val hasCr = hasCarriageReturnInRange(source, 0, source.length)
        val split = splitMarkdownSource(source, extractFootnotes = true)
        val footnoteDefs = split.footnotes
        val footnoteKeys = footnoteDefs.keys
        val rawBodyParsed = parseFragmentBlocks(split.parts, footnoteKeys) { localParses++ }
        val rawBodyBlocks = rawBodyParsed.blocks

        val finalRawBlocks = if (footnoteDefs.isEmpty()) {
            rawBodyBlocks
        } else {
            val parsedDefBodies = LinkedHashMap<String, List<MarkdownAst>>(footnoteDefs.size)
            for ((key, draft) in footnoteDefs) {
                val defParts = splitMarkdownSource(draft.body, extractFootnotes = false).parts
                parsedDefBodies[key] = parseFragmentBlocks(defParts, footnoteKeys) { localParses++ }.blocks.map { it.node }
            }
            val numberByKey = LinkedHashMap<String, Int>(footnoteDefs.size)
            val queue = ArrayDeque<String>()
            rawBodyBlocks.forEach { block ->
                collectFootnoteRefOrder(block.node, footnoteKeys, numberByKey, queue)
            }
            while (queue.isNotEmpty()) {
                val key = queue.removeFirst()
                parsedDefBodies[key]?.forEach { defNode ->
                    collectFootnoteRefOrder(defNode, footnoteKeys, numberByKey, queue)
                }
            }
            for (key in footnoteDefs.keys) {
                if (key !in numberByKey) {
                    numberByKey[key] = numberByKey.size + 1
                }
            }
            val stampedBody = rawBodyBlocks.map { block ->
                MarkdownDocumentBlock(block.offset, stampFootnoteNumbers(block.node, numberByKey))
            }
            val items = numberByKey.entries.map { (key, num) ->
                val draft = footnoteDefs[key]!!
                val itemChildren = parsedDefBodies[key].orEmpty().map { stampFootnoteNumbers(it, numberByKey) }
                val markerLen = "$num.".length
                val itemReveal = markerLen + itemChildren.sumOf { it.revealUnits }
                val itemNodeCount = 1 + itemChildren.sumOf { it.nodeCount }
                MarkdownAst(
                    kind = MarkdownKind.FOOTNOTE_ITEM,
                    literal = draft.label,
                    destination = key,
                    number = num,
                    children = itemChildren,
                    revealUnits = itemReveal,
                    nodeCount = itemNodeCount,
                )
            }
            val footnotesNode = MarkdownAst(
                kind = MarkdownKind.FOOTNOTES,
                children = items,
                revealUnits = 1 + items.sumOf { it.revealUnits },
                nodeCount = 1 + items.sumOf { it.nodeCount },
            )
            val footnotesOffset = footnoteDefs.values.first().offset
            stampedBody + MarkdownDocumentBlock(footnotesOffset, footnotesNode)
        }

        val blocks = if (old.isEmpty()) {
            finalRawBlocks
        } else {
            finalRawBlocks.map { block ->
                val retained = old[block.offset]?.takeIf { it.node == block.node }
                if (retained != null) {
                    localReused++
                    retained
                } else {
                    block
                }
            }
        }
        if (localParses > 0L) parseCount.addAndGet(localParses)
        if (localReused > 0L) reusedBlockCount.addAndGet(localReused)
        parseNanosTotal.addAndGet(System.nanoTime() - begin)
        return MarkdownDocument(source, blocks.toList(), complete = complete).also { doc ->
            doc.incrementalCheckpoint = MarkdownIncrementalCheckpoint(
                hasCr = hasCr,
                hasFootnotes = footnoteDefs.isNotEmpty(),
                hasRefDefOutsideFence = split.hasRefDefOutsideFence,
                hasNormalizedLineDelta = split.hasNormalizedLineDelta,
                allBlocksHaveSourceSpans = rawBodyParsed.allHaveSourceSpans,
                safeLimitOffset = split.safeLimitOffset,
            )
        }
    }
    companion object { const val CONFIGURATION = "commonmark-0.32.0:gfm-tables+strike2+footnotes:math-fences+inline:v6" }
}

internal data class MarkdownCacheUsage(val entries: Int, val sourceUnits: Int, val nodes: Int, val hits: Long, val misses: Long, val rejected: Long)
internal class MarkdownDocumentCache(
    private val sourceBudget: Int = 512 * 1024, private val maxEntries: Int = 48,
    private val maxSource: Int = 128 * 1024, private val nodeBudget: Int = 32768, private val maxNodes: Int = 8192,
) {
    private data class Key(val source: String, val configuration: String)
    private val entries = LinkedHashMap<Key, MarkdownDocument>(16, .75f, true)
    private var recentLargeKey: Key? = null
    private var recentLargeDoc: MarkdownDocument? = null
    private var sources = 0; private var nodes = 0; private var hits = 0L; private var misses = 0L; private var rejected = 0L
    init { require(sourceBudget > 0 && maxEntries > 0 && maxSource in 1..sourceBudget && nodeBudget > 0 && maxNodes in 1..nodeBudget) }
    @Synchronized fun peek(source: String): MarkdownDocument? {
        val key = Key(source, MarkdownDocumentParser.CONFIGURATION)
        if (source.length > maxSource) {
            return if (recentLargeKey == key) recentLargeDoc else null
        }
        return entries[key] ?: if (recentLargeKey == key) recentLargeDoc else null
    }
    @Synchronized fun get(source: String): MarkdownDocument? {
        val value = peek(source); if (value == null) misses++ else hits++; return value
    }
    @Synchronized fun put(document: MarkdownDocument) {
        if (!document.complete) return
        val key = Key(document.source, document.configuration)
        if (document.source.length > maxSource || document.nodeCount > maxNodes) {
            rejected++
            recentLargeKey = key
            recentLargeDoc = document
            return
        }
        entries.remove(key)?.let { sources -= it.source.length; nodes -= it.nodeCount }
        entries[key] = document; sources += document.source.length; nodes += document.nodeCount
        while (entries.size > maxEntries || sources > sourceBudget || nodes > nodeBudget) {
            val first = entries.entries.iterator(); val old = first.next().value; first.remove()
            sources -= old.source.length; nodes -= old.nodeCount
        }
    }
    @Synchronized fun usage() = MarkdownCacheUsage(entries.size, sources, nodes, hits, misses, rejected)
}

internal fun markdownVisibleEnd(text: String, requested: Int): Int {
    var end = requested.coerceIn(0, text.length)
    if (end in 1 until text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
    return end
}

internal fun safeUtf16Prefix(text: String, maxChars: Int): String {
    val end = markdownVisibleEnd(text, maxChars)
    return if (end == text.length) text else text.substring(0, end)
}

internal fun safeUtf16SliceStart(text: String, requestedStart: Int): Int {
    var start = requestedStart.coerceIn(0, text.length)
    if (start in 1 until text.length && Character.isHighSurrogate(text[start - 1]) && Character.isLowSurrogate(text[start])) start++
    return start
}
