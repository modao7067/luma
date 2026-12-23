package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.session.SessionSummary
import io.github.modao7067.luma.gui.session.SessionView
import io.github.modao7067.luma.gui.session.SubAgentDetailView
import io.github.modao7067.luma.gui.session.SubAgentState
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCliProjectionDeltaTest {
    private fun baseView() = SessionView(
        summary = SessionSummary("s1", "Test", "root", "/workspace", cli = "Antigravity"),
    )

    private fun row(id: String, role: String, text: String, status: String = "completed", kind: String = "") =
        JSONObject()
            .put("id", id)
            .put("role", role)
            .put("text", text)
            .put("status", status)
            .put("kind", kind)
            .put("origin", "native")

    private fun baseSnapshot(vararg rows: JSONObject): JSONObject = JSONObject()
        .put("cli", "Antigravity")
        .put("nativeId", "cas-1")
        .put("connected", true)
        .put("connecting", false)
        .put("running", true)
        .put("inputEvidenceProtocol", 1)
        .put("receipts", JSONObject())
        .put("deltaMode", "full")
        .put("messages", JSONArray(rows.toList()))

    @Test
    fun tailStreamingDeltaPreservesPrefixObjectIdentity() {
        val full = baseSnapshot(
            row("u1", "user", "hi"),
            row("t1", "tool", "ls"),
            row("a1", "assistant", "stream-1", status = "running"),
        )
        val v1 = NativeCliProjection.view(full, baseView())
        assertEquals(3, v1.messages.size)

        val delta = JSONObject(full.toString())
            .put("deltaMode", "delta")
            .remove("messages").let {
                JSONObject(full.toString()).apply {
                    remove("messages")
                    put("deltaMode", "delta")
                    put("removeRowIds", JSONArray())
                    put("upsertRows", JSONArray(listOf(row("a1", "assistant", "stream-2", status = "running"))))
                }
            }
        val v2 = NativeCliProjection.view(delta, v1)
        assertEquals(3, v2.messages.size)
        assertSame(v1.messages[0], v2.messages[0])
        assertSame(v1.messages[1], v2.messages[1])
        assertEquals("stream-2", v2.messages[2].text)
    }

    @Test
    fun deltaHandlesAppendRemovalMiddleUpdateAndReceiptReconciliation() {
        val full = baseSnapshot(
            row("u1", "user", "first"),
            row("t1", "tool", "cmd"),
            row("a1", "assistant", "reply"),
        ).put("receipts", JSONObject().put("u1", "unknown"))
        val v1 = NativeCliProjection.view(full, baseView())
        assertEquals("pending", v1.messages[0].delivery)
        assertFalse(v1.messages[0].nativeInputEvidence)

        val delta = JSONObject()
            .put("cli", "Antigravity")
            .put("nativeId", "cas-1")
            .put("connected", true)
            .put("connecting", false)
            .put("running", false)
            .put("inputEvidenceProtocol", 1)
            .put("receipts", JSONObject().put("u1", "accepted"))
            .put("deltaMode", "delta")
            .put("removeRowIds", JSONArray(listOf("t1")))
            .put("upsertRows", JSONArray(listOf(
                row("u1", "user", "first"),
                row("a2", "assistant", "second"),
            )))
        val v2 = NativeCliProjection.view(delta, v1)
        assertEquals(listOf("u1", "a1", "a2"), v2.messages.map { it.id })
        assertEquals("", v2.messages[0].delivery)
        assertTrue(v2.messages[0].nativeInputEvidence)
        assertSame(v1.messages[2], v2.messages[1])
        assertEquals("second", v2.messages[2].text)
    }

    @Test
    fun projectSubAgentDetailPopulatesOnDemandMessages() {
        val agent = SubAgentState("child-1", name = "Researcher", role = "research", status = "succeeded", model = "flash")
        val initial = SubAgentDetailView(parentSessionId = "s1", agent = agent, loading = true)
        val detail = JSONObject()
            .put("cli", "Antigravity")
            .put("inputEvidenceProtocol", 1)
            .put("receipts", JSONObject())
            .put("messages", JSONArray(listOf(
                row("c1", "reasoning", "thinking", kind = "reasoning"),
                row("c2", "assistant", "done"),
            )))
        val projected = NativeCliProjection.projectSubAgentDetail(detail, agent, initial, emptyList())
        assertFalse(projected.loading)
        assertEquals(2, projected.messages.size)
        assertEquals("thinking", projected.messages[0].detail)
        assertEquals("done", projected.messages[1].text)
        assertEquals("flash", projected.modelLabel)
    }

    @Test
    fun projectSubAgentsPropagatesMessageCountAndRevisionChanges() {
        val snap1 = baseSnapshot().put(
            "subAgents",
            JSONArray(listOf(
                JSONObject()
                    .put("id", "child-1")
                    .put("name", "Worker")
                    .put("role", "research")
                    .put("status", "running")
                    .put("messageCount", 2)
                    .put("messagesRevision", 10L),
            )),
        )
        val v1 = NativeCliProjection.view(snap1, baseView())
        assertEquals(2, v1.subAgents[0].messageCount)
        assertEquals(10L, v1.subAgents[0].messagesRevision)

        val snap2 = baseSnapshot().put(
            "subAgents",
            JSONArray(listOf(
                JSONObject()
                    .put("id", "child-1")
                    .put("name", "Worker")
                    .put("role", "research")
                    .put("status", "running")
                    .put("messageCount", 5)
                    .put("messagesRevision", 14L),
            )),
        )
        val v2 = NativeCliProjection.view(snap2, v1)
        assertEquals(5, v2.subAgents[0].messageCount)
        assertEquals(14L, v2.subAgents[0].messagesRevision)
        assertFalse(v1.subAgents[0] == v2.subAgents[0])
    }
}
