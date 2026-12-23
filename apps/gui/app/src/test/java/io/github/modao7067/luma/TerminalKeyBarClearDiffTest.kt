package io.github.modao7067.luma

import com.termux.terminal.TextStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalKeyBarClearDiffTest {
    private val defaultPalette = IntArray(259).apply {
        this[8] = 0xff6e738d.toInt()
        this[256] = 0xffe4eaf5.toInt()
        this[257] = 0xff171d2b.toInt()
    }
    private val normalStyle = TextStyle.encodeFrameStyle(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.COLOR_INDEX_BACKGROUND, 0)
    private val dimStyle = TextStyle.encodeFrameStyle(TextStyle.COLOR_INDEX_FOREGROUND, TextStyle.COLOR_INDEX_BACKGROUND, TextStyle.CHARACTER_ATTRIBUTE_DIM)
    private val grayPaletteStyle = TextStyle.encodeFrameStyle(0xff6e738d.toInt(), TextStyle.COLOR_INDEX_BACKGROUND, 0)
    private val grayRgbStyle = TextStyle.encodeFrameStyle(0xff808080.toInt(), TextStyle.COLOR_INDEX_BACKGROUND, 0)

    private fun snapshot(
        cols: Int,
        cursorRow: Int,
        cursorCol: Int,
        rows: List<String>,
        wraps: BooleanArray = BooleanArray(rows.size),
        styleAt: ((Int, Int) -> Long)? = { _, _ -> normalStyle },
        wrappedFromAbove: Boolean = false,
    ): TerminalKeyBar.ScreenSnapshot {
        val cells = Array(rows.size) { r ->
            val line = Array(cols) { " " }
            val text = rows[r]
            var c = 0
            var i = 0
            while (i < text.length && c < cols) {
                val cp = text.codePointAt(i)
                val chars = Character.charCount(cp)
                val wide = cp >= 0x4E00 && cp <= 0x9FFF
                line[c] = text.substring(i, i + chars)
                if (wide && c + 1 < cols) {
                    line[c + 1] = ""
                    c += 2
                } else {
                    c += 1
                }
                i += chars
            }
            line
        }
        val styles = styleAt?.let { fn ->
            Array(rows.size) { r -> LongArray(cols) { c -> fn(r, c) } }
        }
        return TerminalKeyBar.ScreenSnapshot(
            rows.size,
            cols,
            cursorRow,
            cursorCol,
            cells,
            styles,
            wraps,
            defaultPalette,
            wrappedFromAbove,
        )
    }

    @Test
    fun extractsNormalSingleLineClear() {
        val before = snapshot(20, 0, 10, listOf("$ echo old", ""))
        val after = snapshot(20, 0, 2, listOf("$ ", ""))
        assertEquals("echo old", TerminalKeyBar.extractClearedText(before, after, false))
    }

    @Test
    fun returnsNullOnEmptyPromptClear() {
        val before = snapshot(20, 0, 2, listOf("$ ", ""))
        val after = snapshot(20, 0, 2, listOf("$ ", ""))
        assertNull(TerminalKeyBar.extractClearedText(before, after, false))
    }

    @Test
    fun extractsWhenCursorWasInMiddleOfRealInput() {
        val beforeStart = snapshot(20, 0, 2, listOf("$ echo old", ""))
        val after = snapshot(20, 0, 2, listOf("$ ", ""))
        assertEquals("echo old", TerminalKeyBar.extractClearedText(beforeStart, after, true))

        val beforeMid = snapshot(20, 0, 7, listOf("$ echo old", ""))
        assertEquals("echo old", TerminalKeyBar.extractClearedText(beforeMid, after, true))
    }

    @Test
    fun excludesGrayAndDimAutosuggestionAfterCursor() {
        val line = "$ echo hello --suggested"
        val after = snapshot(30, 0, 2, listOf("$ ", ""))

        val dimBefore = snapshot(30, 0, 12, listOf(line, ""), styleAt = { _, c -> if (c >= 12) dimStyle else normalStyle })
        assertEquals("echo hello", TerminalKeyBar.extractClearedText(dimBefore, after, false))
        assertEquals("echo hello", TerminalKeyBar.extractClearedText(dimBefore, after, true))

        val paletteBefore = snapshot(30, 0, 12, listOf(line, ""), styleAt = { _, c -> if (c >= 12) grayPaletteStyle else normalStyle })
        assertEquals("echo hello", TerminalKeyBar.extractClearedText(paletteBefore, after, false))

        val rgbBefore = snapshot(30, 0, 12, listOf(line, ""), styleAt = { _, c -> if (c >= 12) grayRgbStyle else normalStyle })
        assertEquals("echo hello", TerminalKeyBar.extractClearedText(rgbBefore, after, false))
    }

    @Test
    fun handlesMidLineEditWithTrailingGhostSuggestionAndRejectsAmbiguousSuffix() {
        val line = "$ echo hello --suggested"
        val after = snapshot(30, 0, 2, listOf("$ ", ""))

        val midWithGhost = snapshot(30, 0, 8, listOf(line, ""), styleAt = { _, c -> if (c >= 12) grayPaletteStyle else normalStyle })
        assertEquals("echo hello", TerminalKeyBar.extractClearedText(midWithGhost, after, true))

        val commentBefore = snapshot(30, 0, 9, listOf("$ echo a # note", ""), styleAt = { _, c -> if (c >= 9) grayPaletteStyle else normalStyle })
        assertNull(TerminalKeyBar.extractClearedText(commentBefore, after, true))

        val unstyledSuggestion = snapshot(30, 0, 12, listOf(line, ""))
        assertNull(TerminalKeyBar.extractClearedText(unstyledSuggestion, after, false))

        val noStyles = snapshot(30, 0, 12, listOf(line, ""), styleAt = null)
        assertNull(TerminalKeyBar.extractClearedText(noStyles, after, true))
    }

    @Test
    fun rejectsVimScrollAndFullScreenRedraw() {
        val before = snapshot(
            40,
            8,
            0,
            (61..69).map { "item 0$it" } + listOf("69,1          Bot"),
        )
        val after = snapshot(
            40,
            4,
            0,
            (56..64).map { "item 0$it" } + listOf("60,1          85%"),
        )
        assertNull(TerminalKeyBar.extractClearedText(before, after, true))
    }

    @Test
    fun rejectsMultiLineExplicitNewlineAndNonWrappedOverflow() {
        val pasteBefore = snapshot(40, 1, 11, listOf("$ echo first", "echo second", ""))
        val pasteAfter = snapshot(40, 0, 2, listOf("$ ", "", ""))
        assertNull(TerminalKeyBar.extractClearedText(pasteBefore, pasteAfter, true))

        val zshBefore = snapshot(40, 1, 24, listOf("$ echo ABCDEFGHABCDEFGHABCDEFGHABCDEFG", "HABCDEFGHABCDEFGHEND", ""))
        val zshAfter = snapshot(40, 0, 2, listOf("$ ", "", ""))
        assertNull(TerminalKeyBar.extractClearedText(zshBefore, zshAfter, false))
    }

    @Test
    fun rejectsScrolledOffPromptAndFullViewportCommand() {
        val tenRows = List(9) { "abcdefabcdefabcdefabcdefabcdefabcdefabcd" } + listOf("abcdef")
        val tenWraps = BooleanArray(10) { it < 9 }
        val clearedRows = listOf("ab") + List(9) { "" }

        val fullScreenBefore = snapshot(40, 9, 6, tenRows, wraps = tenWraps)
        val fullScreenAfter = snapshot(40, 0, 2, clearedRows)
        assertNull(TerminalKeyBar.extractClearedText(fullScreenBefore, fullScreenAfter, false))

        val wrappedAboveBefore = snapshot(40, 1, 6, listOf("abcdef", "ghijkl", ""), wraps = booleanArrayOf(true, false, false), wrappedFromAbove = true)
        val wrappedAboveAfter = snapshot(40, 0, 2, listOf("ab", "", ""))
        assertNull(TerminalKeyBar.extractClearedText(wrappedAboveBefore, wrappedAboveAfter, false))
    }

    @Test
    fun ignoresIntermediateForwardCursorMoveAndDownwardMove() {
        val beforeMove = snapshot(20, 0, 2, listOf("$ echo old", ""))
        val afterCtrlE = snapshot(20, 0, 10, listOf("$ echo old", ""))
        assertNull(TerminalKeyBar.extractClearedText(beforeMove, afterCtrlE, true))

        val beforeDown = snapshot(20, 0, 2, listOf("$ ", ""))
        val afterDown = snapshot(20, 1, 2, listOf("$ ", "$ "))
        assertNull(TerminalKeyBar.extractClearedText(beforeDown, afterDown, false))
    }

    @Test
    fun joinsNormalWrappedRowsWhenSurroundingRowsUnchanged() {
        val before = snapshot(
            cols = 10,
            cursorRow = 1,
            cursorCol = 4,
            rows = listOf("$ abcdefgh", "ijkl", ""),
            wraps = booleanArrayOf(true, false, false),
        )
        val after = snapshot(
            cols = 10,
            cursorRow = 0,
            cursorCol = 2,
            rows = listOf("$ ", "", ""),
            wraps = booleanArrayOf(false, false, false),
        )
        assertEquals("abcdefghijkl", TerminalKeyBar.extractClearedText(before, after, false))
    }

    @Test
    fun stripsUnchangedRightPromptAndHandlesTuiPlaceholder() {
        val rpBefore = snapshot(24, 0, 10, listOf("$ echo old         12:34", ""))
        val rpAfter = snapshot(24, 0, 2, listOf("$                  12:34", ""))
        assertEquals("echo old", TerminalKeyBar.extractClearedText(rpBefore, rpAfter, false))

        val tuiBefore = snapshot(24, 0, 7, listOf("> hello                |", ""))
        val tuiAfter = snapshot(24, 0, 2, listOf("> Type a message...    |", ""))
        assertEquals("hello", TerminalKeyBar.extractClearedText(tuiBefore, tuiAfter, false))

        val emptyTuiBefore = snapshot(24, 0, 2, listOf("> Type a message...    |", ""))
        val emptyTuiAfter = snapshot(24, 0, 2, listOf("> Type a message...    |", ""))
        assertNull(TerminalKeyBar.extractClearedText(emptyTuiBefore, emptyTuiAfter, false))
    }

    @Test
    fun handlesWideCharactersAndTrailingSpace() {
        val cjkBefore = snapshot(20, 0, 10, listOf("$ 你好世界", ""))
        val cjkAfter = snapshot(20, 0, 2, listOf("$ ", ""))
        assertEquals("你好世界", TerminalKeyBar.extractClearedText(cjkBefore, cjkAfter, false))

        val spaceBefore = snapshot(20, 0, 7, listOf("$ echo ", ""))
        val spaceAfter = snapshot(20, 0, 2, listOf("$ ", ""))
        assertEquals("echo ", TerminalKeyBar.extractClearedText(spaceBefore, spaceAfter, false))
    }

    @Test
    fun allowsWrappedLongPromptAndRejectsAmbiguousWideWrapPad() {
        val promptBefore = snapshot(
            cols = 40,
            cursorRow = 1,
            cursorCol = 7,
            rows = listOf("user@host:/workspace/projects/somelongna", "me$ pwd", ""),
            wraps = booleanArrayOf(true, false, false),
        )
        val promptAfter = snapshot(
            cols = 40,
            cursorRow = 1,
            cursorCol = 4,
            rows = listOf("user@host:/workspace/projects/somelongna", "me$ ", ""),
            wraps = booleanArrayOf(true, false, false),
        )
        assertEquals("pwd", TerminalKeyBar.extractClearedText(promptBefore, promptAfter, false))

        val padBefore = snapshot(
            cols = 40,
            cursorRow = 1,
            cursorCol = 8,
            rows = listOf("u@h:/tmp$ cat ./xxxxxxxxxxxxxxxxxxxxxxx ", "中文.txt", ""),
            wraps = booleanArrayOf(true, false, false),
        )
        val padAfter = snapshot(
            cols = 40,
            cursorRow = 0,
            cursorCol = 10,
            rows = listOf("u@h:/tmp$ ", "", ""),
            wraps = booleanArrayOf(false, false, false),
        )
        assertNull(TerminalKeyBar.extractClearedText(padBefore, padAfter, false))

        val exactFitBefore = snapshot(
            cols = 40,
            cursorRow = 1,
            cursorCol = 8,
            rows = listOf("u@h:/tmp$ cat ./xxxxxxxxxxxxxxxxxxxxxxxx", "中文.txt", ""),
            wraps = booleanArrayOf(true, false, false),
        )
        assertEquals(
            "cat ./xxxxxxxxxxxxxxxxxxxxxxxx中文.txt",
            TerminalKeyBar.extractClearedText(exactFitBefore, padAfter, false),
        )
    }
}
