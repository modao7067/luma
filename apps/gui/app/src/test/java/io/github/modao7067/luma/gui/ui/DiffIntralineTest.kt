package io.github.modao7067.luma.gui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffIntralineTest {
    private fun extractSegments(line: String, ranges: List<IntRange>): List<String> =
        ranges.map { line.substring(it.first, it.last + 1) }

    @Test fun `pairs cross-numbered hunk edits and isolates changed tokens like github diff`() {
        val old1 = """old = self.rows.get(self.chunk_id, item(self.chunk_id, role, kind="reasoning" if role == "reasoning" else ""))"""
        val old2 = """self.row({**old, "text": old["text"] + text(u.get("content")), "media": old.get("media", []) + self.media(u.get("content")), "status": "running"})"""
        val new1 = """old = self.rows.get(self.chunk_id) or item(self.chunk_id, role, kind="reasoning" if role == "reasoning" else "")"""
        val new2 = """self.row({**old, "text": old["text"] + text(u.get("content")), "media": old.get("media", []) + self.media(u.get("content")), "status": "running", **({"timestampMs": ts} if ts and not old.get("timestampMs") else {})})"""
        val lines = listOf(
            DiffLine(DiffLineKind.CONTEXT, 277, 296, "self.consumed(matched_echo)"),
            DiffLine(DiffLineKind.DELETION, 278, null, old1),
            DiffLine(DiffLineKind.DELETION, 279, null, old2),
            DiffLine(DiffLineKind.ADDITION, null, 297, new1),
            DiffLine(DiffLineKind.ADDITION, null, 298, new2),
            DiffLine(DiffLineKind.CONTEXT, 280, 299, """elif kind in ("tool_call", "tool_call_update"):"""),
        )
        val index = computeIntralineDiff(lines)
        assertTrue(index.rangesOf(0).isEmpty())
        assertEquals(listOf(",", ")"), extractSegments(old1, index.rangesOf(1)))
        assertTrue(index.rangesOf(2).isEmpty())
        assertEquals(listOf(") or"), extractSegments(new1, index.rangesOf(3)))
        assertEquals(
            listOf(""", **({"timestampMs": ts} if ts and not old.get("timestampMs") else {})"""),
            extractSegments(new2, index.rangesOf(4)),
        )
        assertTrue(index.rangesOf(5).isEmpty())
    }

    @Test fun `unequal deletion and addition blocks skip intraline emphasis like diff-highlight`() {
        val insertedLine = listOf(
            DiffLine(DiffLineKind.DELETION, 10, null, "val timeoutMs = 5000"),
            DiffLine(DiffLineKind.ADDITION, null, 20, "val header = buildHeader()"),
            DiffLine(DiffLineKind.ADDITION, null, 21, "val timeoutMs = 10000"),
        )
        val insertedIndex = computeIntralineDiff(insertedLine)
        for (i in insertedLine.indices) {
            assertTrue("expected no intraline emphasis on unequal line $i", insertedIndex.rangesOf(i).isEmpty())
        }

        val splitTernary = listOf(
            DiffLine(DiffLineKind.DELETION, 57, null, "        setTextColor(value == TerminalSession.COMMAND_RUNNING ? 0xffffffff"),
            DiffLine(DiffLineKind.ADDITION, null, 73, "        setTextColor(value == TerminalSession.COMMAND_BLOCKED ? LumaUi.BRAND_ACTIVE"),
            DiffLine(DiffLineKind.ADDITION, null, 74, "                : value == TerminalSession.COMMAND_RUNNING ? 0xffffffff"),
        )
        val splitTernaryIndex = computeIntralineDiff(splitTernary)
        for (i in splitTernary.indices) {
            assertTrue("expected no misleading emphasis on split ternary line $i", splitTernaryIndex.rangesOf(i).isEmpty())
        }

        val splitStatement = listOf(
            DiffLine(DiffLineKind.DELETION, 296, null, """                if "status" in u: changes["status"] = u["status"]"""),
            DiffLine(DiffLineKind.ADDITION, null, 316, """                if "status" in u:"""),
            DiffLine(DiffLineKind.ADDITION, null, 317, """                    changes["status"] = u["status"]"""),
            DiffLine(DiffLineKind.ADDITION, null, 318, """                    if ts and u["status"] in ("completed", "failed", "cancelled") and not old.get("completedAtMs"):"""),
            DiffLine(DiffLineKind.ADDITION, null, 319, """                        changes["completedAtMs"] = ts"""),
        )
        val splitIndex = computeIntralineDiff(splitStatement)
        for (i in splitStatement.indices) {
            assertTrue("expected no false emphasis on line $i", splitIndex.rangesOf(i).isEmpty())
        }

        val addedPrefixLine = listOf(
            DiffLine(DiffLineKind.DELETION, 270, null, """                            self.row(item(self.chunk_id, "user", "", origin="native"))"""),
            DiffLine(DiffLineKind.ADDITION, null, 288, """                            prev_ts = self.rows.get(self.chunk_id, {}).get("timestampMs") or ts"""),
            DiffLine(DiffLineKind.ADDITION, null, 289, """                            self.row(item(self.chunk_id, "user", "", origin="native", timestampMs=prev_ts))"""),
        )
        val addedPrefixIndex = computeIntralineDiff(addedPrefixLine)
        for (i in addedPrefixLine.indices) {
            assertTrue("expected no intraline emphasis on unequal line $i", addedPrefixIndex.rangesOf(i).isEmpty())
        }

        val finishChunk = listOf(
            DiffLine(DiffLineKind.DELETION, 446, null, """    def finish_chunk(self, status="completed"):"""),
            DiffLine(DiffLineKind.DELETION, 447, null, """        chunk_id = getattr(self, "chunk_id", None)"""),
            DiffLine(DiffLineKind.ADDITION, null, 469, """    def finish_chunk(self, status="completed", end_ms=None, chunk_id=None):"""),
            DiffLine(DiffLineKind.ADDITION, null, 470, """        if chunk_id is None: chunk_id = getattr(self, "chunk_id", None)"""),
        )
        val finishIndex = computeIntralineDiff(finishChunk)
        assertTrue(finishIndex.rangesOf(0).isEmpty())
        assertTrue(finishIndex.rangesOf(1).isEmpty())
        assertEquals(listOf(", end_ms=None, chunk_id=None"), extractSegments(finishChunk[2].text, finishIndex.rangesOf(2)))
        assertEquals(listOf("if chunk_id is None:"), extractSegments(finishChunk[3].text, finishIndex.rangesOf(3)))
    }

    @Test fun `short interior matches merge cleanly and pure whitespace shifts stay unemphasized`() {
        val mergedExpr = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "if (x == 1) return true;"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "if (y == 2) return true;"),
        )
        val mergedIndex = computeIntralineDiff(mergedExpr)
        assertEquals(listOf("x == 1"), extractSegments(mergedExpr[0].text, mergedIndex.rangesOf(0)))
        assertEquals(listOf("y == 2"), extractSegments(mergedExpr[1].text, mergedIndex.rangesOf(1)))

        val rewrittenCall = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "foo(a)"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "bar(b)"),
        )
        val rewrittenIndex = computeIntralineDiff(rewrittenCall)
        assertTrue(rewrittenIndex.rangesOf(0).isEmpty())
        assertTrue(rewrittenIndex.rangesOf(1).isEmpty())

        val indentAndEdit = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "    val timeout = 5000"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "        val timeout = 10000"),
        )
        val indentAndEditIndex = computeIntralineDiff(indentAndEdit)
        assertEquals(listOf("5000"), extractSegments(indentAndEdit[0].text, indentAndEditIndex.rangesOf(0)))
        assertEquals(listOf("10000"), extractSegments(indentAndEdit[1].text, indentAndEditIndex.rangesOf(1)))

        val indentOnly = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "    val keep = true"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "        val keep = true"),
        )
        val indentOnlyIndex = computeIntralineDiff(indentOnly)
        assertTrue(indentOnlyIndex.rangesOf(0).isEmpty())
        assertTrue(indentOnlyIndex.rangesOf(1).isEmpty())
    }

    @Test fun `unrelated replacements suppress noisy emphasis and word renames snap to identifiers`() {
        val unrelated = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "val x = alpha(1)"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "return omega.beta(99)"),
        )
        val unrelatedIndex = computeIntralineDiff(unrelated)
        assertTrue(unrelatedIndex.rangesOf(0).isEmpty())
        assertTrue(unrelatedIndex.rangesOf(1).isEmpty())

        val rename = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "val fooBar = compute(1)"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "val fooBaz = compute(1)"),
        )
        val renameIndex = computeIntralineDiff(rename)
        assertEquals(listOf("fooBar"), extractSegments(rename[0].text, renameIndex.rangesOf(0)))
        assertEquals(listOf("fooBaz"), extractSegments(rename[1].text, renameIndex.rangesOf(1)))
    }

    @Test fun `full file intraline diff matches unified diff behavior and stays bounded on long lines`() {
        val full = listOf(
            FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 1, 1, "fun demo() {"),
            FullFileDiffLine(FullFileDiffLineKind.REMOVED, 2, null, "    val retries = 2"),
            FullFileDiffLine(FullFileDiffLineKind.ADDED, null, 2, "    val retries = 5"),
            FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 3, 3, "}"),
        )
        val index = computeFullFileIntralineDiff(full)
        assertEquals(listOf("2"), extractSegments(full[1].text, index.rangesOf(1)))
        assertEquals(listOf("5"), extractSegments(full[2].text, index.rangesOf(2)))

        val longA = "x".repeat(2048) + "1"
        val longB = "x".repeat(2048) + "2"
        val longIndex = computeIntralineDiff(
            listOf(
                DiffLine(DiffLineKind.DELETION, 1, null, longA),
                DiffLine(DiffLineKind.ADDITION, null, 1, longB),
            ),
        )
        assertTrue(longIndex.rangesOf(0).isEmpty())
        assertTrue(longIndex.rangesOf(1).isEmpty())
    }

    @Test fun `single column line numbers prioritize new lines for context and additions`() {
        assertEquals(296, diffDisplayLineNumber(DiffLine(DiffLineKind.CONTEXT, 277, 296, "ctx")))
        assertEquals(278, diffDisplayLineNumber(DiffLine(DiffLineKind.DELETION, 278, null, "del")))
        assertEquals(297, diffDisplayLineNumber(DiffLine(DiffLineKind.ADDITION, null, 297, "add")))
        assertEquals(12, diffDisplayLineNumber(DiffLine(DiffLineKind.CONTEXT, 12, null, "fallback")))
        assertTrue(diffGutterWidthDp(999, 14).value < 36f)
        for (dark in listOf(false, true)) {
            val base = codePalette(dark).added
            assertTrue(diffRowBgColor(base, dark).alpha < diffGutterBgColor(base, dark).alpha)
            assertTrue(diffGutterBgColor(base, dark).alpha < diffEmphasisBgColor(base, dark).alpha)
        }
    }

    @Test fun `equal block pairing stays deterministic across multiple blocks and cache clears cleanly`() {
        val lines = listOf(
            DiffLine(DiffLineKind.DELETION, 1, null, "val firstTimeoutMs = 1500"),
            DiffLine(DiffLineKind.ADDITION, null, 1, "val firstTimeoutMs = 3000"),
            DiffLine(DiffLineKind.CONTEXT, 2, 2, "val divider = true"),
            DiffLine(DiffLineKind.DELETION, 3, null, "val secondRetryCount = 2"),
            DiffLine(DiffLineKind.DELETION, 4, null, "val secondBackoffMs = 250"),
            DiffLine(DiffLineKind.ADDITION, null, 3, "val secondRetryCount = 6"),
            DiffLine(DiffLineKind.ADDITION, null, 4, "val secondBackoffMs = 500"),
        )
        clearIntralineCache()
        assertNull(cachedIntralineDiff(lines))
        val first = computeIntralineDiff(lines)
        assertSame(first, cachedIntralineDiff(lines))
        assertEquals(listOf("1500"), extractSegments(lines[0].text, first.rangesOf(0)))
        assertEquals(listOf("3000"), extractSegments(lines[1].text, first.rangesOf(1)))
        assertEquals(listOf("2"), extractSegments(lines[3].text, first.rangesOf(3)))
        assertEquals(listOf("250"), extractSegments(lines[4].text, first.rangesOf(4)))
        assertEquals(listOf("6"), extractSegments(lines[5].text, first.rangesOf(5)))
        assertEquals(listOf("500"), extractSegments(lines[6].text, first.rangesOf(6)))

        clearIntralineCache()
        assertNull(cachedIntralineDiff(lines))
        val recomputed = computeIntralineDiff(lines)
        for (i in lines.indices) {
            assertEquals(first.rangesOf(i), recomputed.rangesOf(i))
        }
    }

    @Test fun `intraline rect width clamping applies viewport width dynamically`() {
        assertEquals(80f, clampIntralineRectWidth(drawLeft = 20f, unclampedWidth = 80f, viewportWidth = 200f), 0.001f)
        assertEquals(40f, clampIntralineRectWidth(drawLeft = 20f, unclampedWidth = 80f, viewportWidth = 60f), 0.001f)
        assertEquals(0f, clampIntralineRectWidth(drawLeft = 80f, unclampedWidth = 40f, viewportWidth = 60f), 0.001f)
    }
}
