package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.session.ConversationItem
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CodexProjectionTest {
    private fun fileChange(vararg changes: JSONObject): ConversationItem {
        val array = JSONArray()
        changes.forEach { array.put(it) }
        return CodexProjection.item(obj("id" to "edit", "type" to "fileChange", "status" to "inProgress", "changes" to array))
    }

    @Test fun movePathSupportsBothWireSpellingsAndChangeLevelFallbacks() {
        val snake = fileChange(obj("path" to "src/Old.kt", "kind" to obj("type" to "update", "move_path" to "src/New.kt"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
        assertEquals("src/New.kt", snake.fileEdits.single().path)
        val camel = fileChange(obj("path" to "src/Old.kt", "kind" to obj("type" to "update", "movePath" to "src/Camel.kt"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
        assertEquals("src/Camel.kt", camel.fileEdits.single().path)
        val changeSnake = fileChange(obj("move_path" to "src/ChangeSnake.kt", "kind" to obj("type" to "update"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
        assertEquals("src/ChangeSnake.kt", changeSnake.fileEdits.single().path)
        val changeCamel = fileChange(obj("movePath" to "src/ChangeCamel.kt", "kind" to obj("type" to "update"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
        assertEquals("src/ChangeCamel.kt", changeCamel.fileEdits.single().path)
        val plain = fileChange(obj("path" to "src/Plain.kt", "kind" to obj("type" to "update"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
        assertEquals("src/Plain.kt", plain.fileEdits.single().path)
        val missing = fileChange(obj("kind" to obj("type" to "update"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
        assertTrue(missing.fileEdits.isEmpty())
    }

    @Test fun addAndDeleteWrapRawContentButNeverDoubleWrapUnifiedDiffHeaders() {
        val addRaw = fileChange(obj("path" to "Added.kt", "kind" to obj("type" to "add"), "diff" to "one\ntwo\n"))
        assertEquals("@@ -0,0 +1,2 @@\n+one\n+two\n", addRaw.fileEdits.single().diff)
        val deleteRaw = fileChange(obj("path" to "Removed.kt", "kind" to obj("type" to "delete"), "diff" to "old\n"))
        assertEquals("@@ -1,1 +0,0 @@\n-old\n", deleteRaw.fileEdits.single().diff)
        val addUnified = "diff --git a/Added.kt b/Added.kt\n--- /dev/null\n+++ b/Added.kt\n@@ -0,0 +1,2 @@\n+one\n+two\n"
        assertEquals(addUnified, fileChange(obj("path" to "Added.kt", "kind" to obj("type" to "add"), "diff" to addUnified)).fileEdits.single().diff)
        val hunkOnly = "@@ -0,0 +1,1 @@\n+one\n"
        assertEquals(hunkOnly, fileChange(obj("path" to "Added.kt", "kind" to obj("type" to "add"), "diff" to hunkOnly)).fileEdits.single().diff)
        val headers = listOf("--- /dev/null\n+++ b/X.kt\n@@ -0,0 +1,1 @@\n+one\n", "+++ b/X.kt\n@@ -0,0 +1,1 @@\n+one\n")
        headers.forEach { header ->
            assertEquals(header, fileChange(obj("path" to "X.kt", "kind" to obj("type" to "add"), "diff" to header)).fileEdits.single().diff)
        }
        val deleteUnified = "diff --git a/Removed.kt b/Removed.kt\n--- a/Removed.kt\n+++ /dev/null\n@@ -1 +0,0 @@\n-old\n"
        assertEquals(deleteUnified, fileChange(obj("path" to "Removed.kt", "kind" to obj("type" to "delete"), "diff" to deleteUnified)).fileEdits.single().diff)
    }

    @Test fun patchUpdateBuildsFreshFileChangeAndPreservesTerminalState() {
        assertNull(CodexProjection.fileChangePatchUpdate("edit", null, null, "turn"))
        val changes = JSONArray()
            .put(obj("path" to "src/A.kt", "kind" to obj("type" to "update", "move_path" to "src/B.kt"), "diff" to "@@ -1 +1 @@\n-a\n+b"))
            .put(obj("path" to "src/C.kt", "kind" to obj("type" to "add"), "diff" to "line\n"))
        val fresh = CodexProjection.fileChangePatchUpdate("edit", changes, null, "turn-1")!!
        assertEquals("edit", fresh.id)
        assertEquals("fileChange", fresh.kind)
        assertEquals("turn-1", fresh.turnId)
        assertEquals("inProgress", fresh.status)
        assertEquals("running", fresh.outcome)
        assertEquals(listOf("src/B.kt", "src/C.kt"), fresh.fileEdits.map { it.path })
        assertEquals("src/A.kt\nsrc/C.kt", fresh.input)
        assertTrue(fresh.detail.contains("src/A.kt"))
        assertTrue(fresh.detail.contains("@@ -0,0 +1,1 @@"))
        val previous = ConversationItem("edit", "tool", status = "completed", outcome = "succeeded", kind = "fileChange", turnId = "old")
        val updated = CodexProjection.fileChangePatchUpdate("edit", changes, previous, "turn-2")!!
        assertEquals("completed", updated.status)
        assertEquals("succeeded", updated.outcome)
        assertEquals("turn-2", updated.turnId)
        assertEquals(listOf("src/B.kt", "src/C.kt"), updated.fileEdits.map { it.path })
        val blankPrevious = ConversationItem("edit", "tool", kind = "fileChange")
        val defaulted = CodexProjection.fileChangePatchUpdate("edit", JSONArray(), blankPrevious, "")!!
        assertEquals("inProgress", defaulted.status)
        assertEquals("running", defaulted.outcome)
        assertTrue(defaulted.fileEdits.isEmpty())
    }

    @Test fun fileChangeItemKeepsPerFileEditsAndPathSummary() {
        val item = fileChange(
            obj("path" to "src/A.kt", "kind" to obj("type" to "update"), "diff" to "@@ -1 +1 @@\n-a\n+b"),
            obj("path" to "src/B.kt", "kind" to obj("type" to "add"), "diff" to "c\n"),
        )
        assertEquals("fileChange", item.kind)
        assertEquals("src/A.kt\nsrc/B.kt", item.input)
        assertEquals(listOf("src/A.kt", "src/B.kt"), item.fileEdits.map { it.path })
        assertEquals(2, item.fileEdits.size)
    }
}
