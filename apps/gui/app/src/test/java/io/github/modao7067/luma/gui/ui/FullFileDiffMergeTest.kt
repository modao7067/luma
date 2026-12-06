package io.github.modao7067.luma.gui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullFileDiffMergeTest {
    @Test
    fun singleHunkSplicesDeletedAndAddedLinesIntoFullFileWithAccurateLineNumbers() {
        val fullFile = listOf(
            "package demo",
            "",
            "fun compute(x: Int): Int {",
            "    val doubled = x * 2",
            "    val adjusted = doubled + 1",
            "    return adjusted",
            "}",
            "val tail = true",
        ).joinToString("\n") + "\n"

        val diff = """
            --- a/src/Demo.kt
            +++ b/src/Demo.kt
            @@ -3,4 +3,5 @@
             fun compute(x: Int): Int {
            -    return x + 1
            +    val doubled = x * 2
            +    val adjusted = doubled + 1
            +    return adjusted
             }
        """.trimIndent()

        val merged = mergeFullFileWithUnifiedDiff(fullFile, diff)
        assertEquals(9, merged.size)

        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 1, 1, "package demo"), merged[0])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 2, 2, ""), merged[1])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 3, 3, "fun compute(x: Int): Int {"), merged[2])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.REMOVED, 4, null, "    return x + 1"), merged[3])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.ADDED, null, 4, "    val doubled = x * 2"), merged[4])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.ADDED, null, 5, "    val adjusted = doubled + 1"), merged[5])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.ADDED, null, 6, "    return adjusted"), merged[6])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 5, 7, "}"), merged[7])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 6, 8, "val tail = true"), merged[8])
    }

    @Test
    fun multiHunkEditPreservesAllUnchangedMiddleLines() {
        val fullLines = (1..30).map { idx ->
            when (idx) {
                5 -> "val editedTop = 500"
                25 -> "val editedBottom = 2500"
                else -> "val line$idx = $idx"
            }
        }
        val diff = """
            --- a/src/Multi.kt
            +++ b/src/Multi.kt
            @@ -4,3 +4,3 @@
             val line4 = 4
            -val line5 = 5
            +val editedTop = 500
             val line6 = 6
            @@ -24,3 +24,3 @@
             val line24 = 24
            -val line25 = 25
            +val editedBottom = 2500
             val line26 = 26
        """.trimIndent()

        val merged = mergeFullFileWithUnifiedDiff(fullLines.joinToString("\n"), diff)
        assertEquals(32, merged.size)
        assertEquals(FullFileDiffLineKind.REMOVED, merged[4].kind)
        assertEquals("val line5 = 5", merged[4].text)
        assertEquals(FullFileDiffLineKind.ADDED, merged[5].kind)
        assertEquals("val editedTop = 500", merged[5].text)
        assertEquals(FullFileDiffLineKind.CONTEXT, merged[15].kind)
        assertEquals("val line15 = 15", merged[15].text)
        assertEquals(FullFileDiffLineKind.REMOVED, merged[25].kind)
        assertEquals("val line25 = 25", merged[25].text)
        assertEquals(FullFileDiffLineKind.ADDED, merged[26].kind)
        assertEquals("val editedBottom = 2500", merged[26].text)
        assertEquals(30, merged.last().newLine)
    }

    @Test
    fun multiStepMergedEditsWithLineDriftAndOverlappingContextAlignCleanly() {
        val fullLines = listOf(
            "line1",
            "line2",
            "insertedA",
            "insertedB",
            "line3",
            "line4",
            "line5",
            "line6_new",
            "line7",
            "line8",
            "line9_new",
            "line10",
        )
        val mergedMultiStepDiff = """
            --- a/src/Steps.kt
            +++ b/src/Steps.kt
            @@ -6,3 +6,3 @@
             line5
            -line6_old
            +line6_new
             line7
            @@ -2,3 +2,5 @@
             line2
            +insertedA
            +insertedB
             line3
             line4
            @@ -9,4 +11,4 @@
             line7
             line8
            -line9_old
            +line9_new
             line10
        """.trimIndent()

        val merged = mergeFullFileWithUnifiedDiff(fullLines.joinToString("\n"), mergedMultiStepDiff)
        val emittedNewLines = merged.filter { it.kind != FullFileDiffLineKind.REMOVED }.map { it.text }
        assertEquals(fullLines, emittedNewLines)

        assertTrue(merged.any { it.kind == FullFileDiffLineKind.ADDED && it.text == "insertedA" && it.newLine == 3 })
        assertTrue(merged.any { it.kind == FullFileDiffLineKind.ADDED && it.text == "insertedB" && it.newLine == 4 })
        assertTrue(merged.any { it.kind == FullFileDiffLineKind.REMOVED && it.text == "line6_old" })
        assertTrue(merged.any { it.kind == FullFileDiffLineKind.ADDED && it.text == "line6_new" && it.newLine == 8 })
        assertTrue(merged.any { it.kind == FullFileDiffLineKind.REMOVED && it.text == "line9_old" })
        assertTrue(merged.any { it.kind == FullFileDiffLineKind.ADDED && it.text == "line9_new" && it.newLine == 11 })
    }

    @Test
    fun localDriftAnchoringFindsShiftedHunkWithinWindow() {
        val fullLines = (1..40).map { idx ->
            when (idx) {
                26 -> "fun targetAfterShift() = 99"
                else -> "val row$idx = $idx"
            }
        }
        val driftedDiff = """
            @@ -15,3 +15,3 @@
             val row25 = 25
            -fun targetBeforeShift() = 1
            +fun targetAfterShift() = 99
             val row27 = 27
        """.trimIndent()

        val merged = mergeFullFileWithUnifiedDiff(fullLines.joinToString("\n"), driftedDiff)
        val removedIdx = merged.indexOfFirst { it.kind == FullFileDiffLineKind.REMOVED }
        val addedIdx = merged.indexOfFirst { it.kind == FullFileDiffLineKind.ADDED }
        assertEquals(25, removedIdx)
        assertEquals(26, addedIdx)
        assertEquals("fun targetBeforeShift() = 1", merged[removedIdx].text)
        assertEquals("fun targetAfterShift() = 99", merged[addedIdx].text)
        assertEquals(26, merged[addedIdx].newLine)
    }

    @Test
    fun pureAdditionsAndPureDeletionsHandleFileBoundaries() {
        val createdDiff = """
            --- /dev/null
            +++ b/src/NewFile.kt
            @@ -0,0 +1,3 @@
            +first
            +second
            +third
        """.trimIndent()
        val created = mergeFullFileWithUnifiedDiff("first\nsecond\nthird\n", createdDiff)
        assertEquals(3, created.size)
        assertTrue(created.all { it.kind == FullFileDiffLineKind.ADDED && it.oldLine == null })
        assertEquals(listOf(1, 2, 3), created.map { it.newLine })

        val deletedTopDiff = """
            --- a/src/Trim.kt
            +++ b/src/Trim.kt
            @@ -1,2 +0,0 @@
            -gone1
            -gone2
        """.trimIndent()
        val deletedTop = mergeFullFileWithUnifiedDiff("kept1\nkept2\n", deletedTopDiff)
        assertEquals(4, deletedTop.size)
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.REMOVED, 1, null, "gone1"), deletedTop[0])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.REMOVED, 2, null, "gone2"), deletedTop[1])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 3, 1, "kept1"), deletedTop[2])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 4, 2, "kept2"), deletedTop[3])

        val deletedMidDiff = """
            @@ -3,1 +2,0 @@
            -removedMiddle
        """.trimIndent()
        val deletedMid = mergeFullFileWithUnifiedDiff("a\nb\nc\n", deletedMidDiff)
        assertEquals(4, deletedMid.size)
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 1, 1, "a"), deletedMid[0])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 2, 2, "b"), deletedMid[1])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.REMOVED, 3, null, "removedMiddle"), deletedMid[2])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.CONTEXT, 4, 3, "c"), deletedMid[3])

        val emptiedDiff = """
            @@ -1,2 +0,0 @@
            -lastA
            -lastB
        """.trimIndent()
        val emptied = mergeFullFileWithUnifiedDiff("", emptiedDiff)
        assertEquals(2, emptied.size)
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.REMOVED, 1, null, "lastA"), emptied[0])
        assertEquals(FullFileDiffLine(FullFileDiffLineKind.REMOVED, 2, null, "lastB"), emptied[1])
    }

    @Test
    fun invalidOrUnmatchedDiffFallsBackToUnmodifiedFullFileLines() {
        val full = "alpha\nbeta\ngamma\n"
        val fromInvalid = mergeFullFileWithUnifiedDiff(full, "not a unified diff payload")
        assertEquals(3, fromInvalid.size)
        assertTrue(fromInvalid.all { it.kind == FullFileDiffLineKind.CONTEXT })
        assertEquals(listOf("alpha", "beta", "gamma"), fromInvalid.map { it.text })
        assertEquals(listOf(1, 2, 3), fromInvalid.map { it.newLine })

        val fromBlank = mergeFullFileWithUnifiedDiff(full, "   ")
        assertEquals(fromInvalid, fromBlank)
    }

    @Test
    fun windowedStartLineNumberAnchorsInWindowHunkAndSkipsOutOfWindowHunk() {
        val windowText = (500..510).joinToString("\n") { idx ->
            if (idx == 505) "val updated505 = true" else "val line$idx = $idx"
        }
        val diff = """
            @@ -10,3 +10,3 @@
             val line10 = 10
            -val old11 = 11
            +val new11 = 11
             val line12 = 12
            @@ -504,3 +504,3 @@
             val line504 = 504
            -val line505 = 505
            +val updated505 = true
             val line506 = 506
        """.trimIndent()

        val merged = mergeFullFileWithUnifiedDiff(windowText, diff, startLineNumber = 500)
        assertEquals(12, merged.size)
        assertTrue(merged.none { it.text.contains("old11") || it.text.contains("new11") })
        val removed = merged.first { it.kind == FullFileDiffLineKind.REMOVED }
        val added = merged.first { it.kind == FullFileDiffLineKind.ADDED }
        assertEquals("val line505 = 505", removed.text)
        assertEquals(505, removed.oldLine)
        assertNull(removed.newLine)
        assertEquals("val updated505 = true", added.text)
        assertEquals(505, added.newLine)
    }

    @Test
    fun constraintsHeightClampAndCompactGutterWidthsStayWithinSafeBounds() {
        assertEquals(MAX_SAFE_CONSTRAINTS_HEIGHT_PX, clampSafeLayoutHeightPx(509_961))
        assertEquals(MAX_SAFE_CONSTRAINTS_HEIGHT_PX, clampSafeLayoutHeightPx(2_000_000L, widthPx = 1_080))
        assertTrue(clampSafeLayoutHeightPx(200_000, widthPx = 16_000) <= 60_000)
        assertTrue(clampSafeLayoutHeightPx(200_000, widthPx = 120_000) <= 8_000)
        assertEquals(0, clampSafeLayoutHeightPx(-50))
        assertEquals(200_000, clampSafeLayoutWidthPx(500_000))

        assertTrue(codeGutterWidthDp(99, 14).value < 26f)
        assertTrue(codeGutterWidthDp(999, 14).value < 33f)
        assertTrue(codeGutterWidthDp(9999, 14).value < 40f)
        assertTrue(diffGutterWidthDp(999, 14).value < 54f)
        assertTrue(fullFileDiffGutterWidthDp(999, 14).value > codeGutterWidthDp(999, 14).value)
    }
}
