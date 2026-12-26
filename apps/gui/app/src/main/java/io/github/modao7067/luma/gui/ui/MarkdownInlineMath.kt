package io.github.modao7067.luma.gui.ui

import org.commonmark.node.CustomNode
import org.commonmark.parser.beta.InlineContentParser
import org.commonmark.parser.beta.InlineContentParserFactory
import org.commonmark.parser.beta.InlineParserState
import org.commonmark.parser.beta.ParsedInline
import org.commonmark.parser.beta.Scanner

internal class InlineMathNode(val expression: String, val source: String) : CustomNode()

internal object InlineMathParserFactory : InlineContentParserFactory {
    override fun getTriggerCharacters(): Set<Char> = setOf('$', '\\')
    override fun create(): InlineContentParser = InlineMathParser
}

private object InlineMathParser : InlineContentParser {
    private const val MAX_SCAN_CHARS = 4096
    private const val STRUCTURE_CHARS = "\\^_={"
    private const val PROSE_LEADING_CHARS = ",.;:!?)]，。；：！？、）"

    override fun tryParse(state: InlineParserState): ParsedInline? {
        val scanner = state.scanner()
        return if (scanner.peek() == '\\') parseParenthesized(scanner) else parseDollar(scanner)
    }

    private fun parseParenthesized(scanner: Scanner): ParsedInline? {
        val start = scanner.position()
        scanner.next()
        if (!scanner.next('(')) return ParsedInline.none()
        val expression = StringBuilder()
        while (expression.length < MAX_SCAN_CHARS) {
            when (val ch = scanner.peek()) {
                Scanner.END -> return ParsedInline.none()
                '\\' -> {
                    scanner.next()
                    if (scanner.next(')')) return finish(scanner, start, expression.toString())
                    expression.append(ch)
                    appendEscaped(scanner, expression)
                }
                else -> {
                    expression.append(if (ch == '\n') ' ' else ch)
                    scanner.next()
                }
            }
        }
        return ParsedInline.none()
    }

    private fun parseDollar(scanner: Scanner): ParsedInline? {
        val before = scanner.peekPreviousCodePoint()
        if (before == '$'.code || isAsciiLetter(before)) return ParsedInline.none()
        val start = scanner.position()
        val markerLength = scanner.matchMultiple('$')
        if (markerLength > 2) return ParsedInline.none()
        if (markerLength == 1 && scanner.peek().isWhitespace()) return ParsedInline.none()
        val expression = StringBuilder()
        while (expression.length < MAX_SCAN_CHARS) {
            when (val ch = scanner.peek()) {
                Scanner.END, '\n' -> return ParsedInline.none()
                '\\' -> {
                    scanner.next()
                    expression.append(ch)
                    appendEscaped(scanner, expression)
                }
                '$' -> {
                    if (scanner.matchMultiple('$') != markerLength) return ParsedInline.none()
                    val content = expression.toString()
                    if (markerLength == 1 && !isPlausibleDollarMath(content, scanner.peek())) return ParsedInline.none()
                    return finish(scanner, start, content)
                }
                else -> {
                    expression.append(ch)
                    scanner.next()
                }
            }
        }
        return ParsedInline.none()
    }

    private fun appendEscaped(scanner: Scanner, expression: StringBuilder) {
        val escaped = scanner.peek()
        if (escaped == Scanner.END || escaped == '\n') return
        expression.append(escaped)
        scanner.next()
    }

    private fun finish(
        scanner: Scanner,
        start: org.commonmark.parser.beta.Position,
        content: String,
    ): ParsedInline? {
        val expression = content.trim()
        if (expression.isEmpty()) return ParsedInline.none()
        val end = scanner.position()
        val source = scanner.getSource(start, end).content.replace('\n', ' ')
        return ParsedInline.of(InlineMathNode(expression, source), end)
    }

    private fun isPlausibleDollarMath(content: String, after: Char): Boolean {
        if (content.isEmpty() || content.last().isWhitespace()) return false
        if (after in '0'..'9' || isAsciiLetter(after.code)) return false
        if (content.any { it in STRUCTURE_CHARS }) return true
        if (content.first() in PROSE_LEADING_CHARS) return false
        return content.none(TypesetEngine::isCjkIdeograph)
    }

    private fun isAsciiLetter(codePoint: Int): Boolean =
        codePoint in 'a'.code..'z'.code || codePoint in 'A'.code..'Z'.code
}
