package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.SubAgentState
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class SubAgentTimelineTest {
    private fun withLocale(locale: Locale, block: () -> Unit) {
        val savedLocale = Locale.getDefault()
        val savedOverride = LumaI18n.overrideLanguage
        val savedProp = System.getProperty("luma.lang")
        try {
            System.clearProperty("luma.lang")
            Locale.setDefault(locale)
            LumaI18n.resetForTest()
            block()
        } finally {
            Locale.setDefault(savedLocale)
            if (savedProp == null) System.clearProperty("luma.lang") else System.setProperty("luma.lang", savedProp)
            LumaI18n.resetForTest()
            LumaI18n.overrideLanguage = savedOverride
        }
    }

    @Test fun namelessAgentsDoNotShareTheirRoleAsTheirOnlyIdentity() {
        val first = SubAgentState("00000000-0000-4000-8000-000000000001", role = "worker")
        val second = first.copy(id = "00000000-0000-4000-8000-000000000002")
        withLocale(Locale.CHINA) {
            assertNotEquals(subAgentTitle(first), subAgentTitle(second))
            assertEquals("子代理 · 00000001", subAgentTitle(first))
            assertEquals("LumaChild", subAgentTitle(first.copy(id = "LumaChild")))
        }
        withLocale(Locale.US) {
            assertNotEquals(subAgentTitle(first), subAgentTitle(second))
            assertEquals("Sub-agent · 00000001", subAgentTitle(first))
            assertEquals("LumaChild", subAgentTitle(first.copy(id = "LumaChild")))
        }
    }

    @Test fun nativeIdentityStaysWithFirstToolAcrossWaitAndAnswer() {
        val messages = listOf(ConversationItem("spawn", "tool", turnId = "t1"),
            ConversationItem("answer", "assistant", turnId = "t1"), ConversationItem("wait", "tool", turnId = "t1"))
        val agents = listOf(SubAgentState("one", itemId = "spawn", turnId = "t1"), SubAgentState("two", itemId = "spawn", turnId = "t1"))
        val rows = conversationRows(messages, agents)
        assertEquals(listOf("one", "two"), rows.first().agents.map { it.id })
        assertEquals("message:answer", rows[1].id)
        assertTrue(rows.last().agents.isEmpty())
        assertEquals(rows.map { it.id }, conversationRows(messages, agents.map { it.copy(status = "succeeded") }).map { it.id })
    }
    @Test fun differentTurnsAndMissingParentNeverMergeIntoWrongWork() {
        val messages = listOf(ConversationItem("a", "tool", turnId = "t1"), ConversationItem("b", "tool", turnId = "t2"))
        val rows = conversationRows(messages, listOf(SubAgentState("one", turnId = "t2"), SubAgentState("two", turnId = "t3")))
        assertEquals(3, rows.size)
        assertTrue(rows[0].agents.isEmpty())
        assertEquals("one", rows[1].agents.single().id)
        assertEquals("agents:t3", rows[2].id)
        assertTrue(rows[2].entries.isEmpty())
    }
    @Test fun completionCountsNeverComeFromParentToolOutcome() {
        val rows = conversationRows(listOf(ConversationItem("spawn", "tool", outcome = "succeeded")),
            listOf(SubAgentState("child", itemId = "spawn", status = "running")))
        assertEquals("running", rows.single().agents.single().status)
        withLocale(Locale.CHINA) {
            assertEquals("等待中", subAgentStatus("pending"))
            assertEquals("已关闭", subAgentStatus("closed"))
            assertEquals("状态待确认", subAgentStatus("anything"))
        }
        withLocale(Locale.US) {
            assertEquals("Pending", subAgentStatus("pending"))
            assertEquals("Closed", subAgentStatus("closed"))
            assertEquals("Pending", subAgentStatus("anything"))
        }
        assertFalse(processEntryRetained(ConversationItem("closed", "tool", kind = "subAgent", outcome = "closed")))
        assertTrue(processEntryRetained(ConversationItem("legacy-closed", "tool", outcome = "closed")))
        assertTrue(processEntryRetained(ConversationItem("unknown", "tool", outcome = "unknown")))
    }

    @Test fun subAgentProcessItemUsesLocalizedNamelessTitle() {
        val nameless = SubAgentState("00000000-0000-4000-8000-000000000001", role = "swarm")
        withLocale(Locale.CHINA) {
            assertEquals("子代理 · 00000001", subAgentProcessItem(nameless).text)
        }
        withLocale(Locale.US) {
            assertEquals("Sub-agent · 00000001", subAgentProcessItem(nameless).text)
        }
    }

    @Test fun claudeOneToOneSpawnToolsReplaceInPlaceWhilePreservingRowAnchorAndDuration() {
        val tools = listOf(
            ConversationItem("tool-1", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "running", timestampMs = 1_000L, completedAtMs = 4_000L),
            ConversationItem("tool-2", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "running", timestampMs = 1_200L, completedAtMs = 5_000L),
            ConversationItem("tool-3", "tool", text = "Task", kind = "tool", toolName = "Task", outcome = "succeeded", timestampMs = 1_400L, completedAtMs = 6_000L),
            ConversationItem("tool-4", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "succeeded", timestampMs = 1_600L, completedAtMs = 7_000L),
        )
        val agents = listOf(
            SubAgentState("a1", name = "Worker A", role = "general-purpose", itemId = "tool-1", status = "running"),
            SubAgentState("a2", name = "Worker B", role = "general-purpose", itemId = "tool-2", status = "running"),
            SubAgentState("a3", name = "Worker C", role = "Explore", itemId = "tool-3", status = "succeeded"),
            SubAgentState("a4", name = "Worker D", role = "general-purpose", itemId = "tool-4", status = "succeeded"),
        )
        val rows = conversationRows(tools, agents)
        assertEquals(1, rows.size)
        val row = rows.single()
        assertEquals("process:tool-1", row.id)
        assertEquals(4, row.entries.size)
        assertEquals(8, processGroupEntries(row).size)
        val displayed = processGroupDisplayEntries(row, "Claude Code")
        assertEquals(listOf("subagent:a1", "subagent:a2", "subagent:a3", "subagent:a4"), displayed.map { it.id })
        assertEquals(listOf("Worker A", "Worker B", "Worker C", "Worker D"), displayed.map { it.text })
        withLocale(Locale.CHINA) {
            assertEquals("正在召唤子代理…", processGroupCaption(displayed, "Claude Code"))
        }
        assertNull(nativeProcessGroupDurationMs(rows, 0))
        val settledRow = row.copy(
            entries = tools.map { it.copy(outcome = "succeeded") },
            agents = agents.map { it.copy(status = "succeeded") },
        )
        val settledDisplay = processGroupDisplayEntries(settledRow, "Claude Code")
        withLocale(Locale.CHINA) {
            assertEquals("4 步", processGroupCaption(settledDisplay, "Claude Code"))
        }
        withLocale(Locale.US) {
            assertEquals("4 steps", processGroupCaption(settledDisplay, "Claude Code"))
        }
        val duration = nativeProcessGroupDurationMs(listOf(settledRow), 0)
        assertEquals(6_000L, duration)
    }

    @Test fun claudeInPlaceReplacementPreservesReadBatchBarrierOrder() {
        val read1 = ConversationItem("r1", "tool", text = "a.kt", kind = "tool", toolName = "Read", toolKind = "read", input = "{\"file_path\":\"a.kt\"}", outcome = "succeeded")
        val spawn = ConversationItem("t1", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "succeeded")
        val read2 = ConversationItem("r2", "tool", text = "b.kt", kind = "tool", toolName = "Read", toolKind = "read", input = "{\"file_path\":\"b.kt\"}", outcome = "succeeded")
        val agent = SubAgentState("a1", name = "Check", itemId = "t1", status = "succeeded")
        val row = conversationRows(listOf(read1, spawn, read2), listOf(agent)).single()
        val displayed = processGroupDisplayEntries(row, "Claude Code")
        assertEquals(listOf("r1", "subagent:a1", "r2"), displayed.map { it.id })
        val slices = groupProcessRunSlices(displayed, "Claude Code", null)
        assertEquals(3, slices.size)
        assertTrue(slices.all { it is ProcessRunSlice.Single })
    }

    @Test fun claudeDisplayDedupRespectsAllSafetyBoundaries() {
        val preSpawn = ConversationItem("t-pre", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "running")
        assertEquals(listOf("t-pre"), processGroupDisplayEntries(conversationRows(listOf(preSpawn), emptyList()).single(), "Claude Code").map { it.id })

        val oneToManyTool = ConversationItem("t-many", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "running")
        val manyRow = conversationRows(
            listOf(oneToManyTool),
            listOf(SubAgentState("m1", itemId = "t-many", status = "running"), SubAgentState("m2", itemId = "t-many", status = "running")),
        ).single()
        assertEquals(listOf("t-many", "subagent:m1", "subagent:m2"), processGroupDisplayEntries(manyRow, "Claude Code").map { it.id })

        for (badOutcome in listOf("failed", "cancelled")) {
            val badTool = ConversationItem("t-$badOutcome", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = badOutcome)
            val badRow = conversationRows(listOf(badTool), listOf(SubAgentState("b1", itemId = badTool.id, status = "failed"))).single()
            assertEquals(listOf(badTool.id, "subagent:b1"), processGroupDisplayEntries(badRow, "Claude Code").map { it.id })
        }

        val withMedia = ConversationItem("t-media", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "succeeded", media = listOf(MediaResource("file:///x.png", "x.png", "image/png")))
        val mediaRow = conversationRows(listOf(withMedia), listOf(SubAgentState("a-media", itemId = "t-media", status = "succeeded"))).single()
        assertEquals(listOf("t-media", "subagent:a-media"), processGroupDisplayEntries(mediaRow, "Claude Code").map { it.id })

        val withImage = ConversationItem("t-img", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "succeeded", images = listOf("file:///y.png"))
        val imgRow = conversationRows(listOf(withImage), listOf(SubAgentState("a-img", itemId = "t-img", status = "succeeded"))).single()
        assertEquals(listOf("t-img", "subagent:a-img"), processGroupDisplayEntries(imgRow, "Claude Code").map { it.id })

        val normalTool = ConversationItem("t-other-cli", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "running")
        val otherCliRow = conversationRows(listOf(normalTool), listOf(SubAgentState("k1", itemId = "t-other-cli", status = "running"))).single()
        for (cli in listOf("Kimi Code", "CodeBuddy Code", "Codex")) {
            assertEquals(listOf("t-other-cli", "subagent:k1"), processGroupDisplayEntries(otherCliRow, cli).map { it.id })
        }

        val bashTool = ConversationItem("t-bash", "tool", text = "ls", kind = "tool", toolName = "Bash", outcome = "succeeded")
        val bashRow = conversationRows(listOf(bashTool), listOf(SubAgentState("b-sub", itemId = "t-bash", status = "succeeded"))).single()
        assertEquals(listOf("t-bash", "subagent:b-sub"), processGroupDisplayEntries(bashRow, "Claude Code").map { it.id })

        val dupRow = ConversationRow(
            "process:t-dup",
            listOf(ConversationItem("t-dup", "tool", text = "Agent", kind = "tool", toolName = "Agent", outcome = "running")),
            listOf(SubAgentState("d1", name = "One", itemId = "t-dup", status = "running"), SubAgentState("d1", name = "One", itemId = "t-dup", status = "running")),
        )
        assertEquals(listOf("subagent:d1"), processGroupDisplayEntries(dupRow, "Claude Code").map { it.id })
    }
}
