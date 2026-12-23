package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.SubAgentState
import io.github.modao7067.luma.gui.session.TaskPlan
import io.github.modao7067.luma.gui.session.TaskPlanEntry
import io.github.modao7067.luma.gui.session.TaskPlanEntryStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRowProjectionDifferentialTest {

    private data class ProjectionInput(
        val messages: List<ConversationItem>,
        val agents: List<SubAgentState> = emptyList(),
        val loading: Boolean = false,
        val activeTurnId: String? = null,
        val taskPlan: TaskPlan? = null,
    )

    private data class ProjectionOutput(
        val rows: List<ConversationRow>,
        val openProcessRowId: String?,
        val slotKeys: Map<String, String>,
        val durations: Map<String, Long>,
        val canonicalKeys: Map<String, String>,
        val topologyVersion: Int,
    )

    private class ProjectionHarness {
        val incrementalCache = SessionRowsIncrementalCache()
        val canonicalRowIds = HashMap<String, String>()
        val settledRowIds = HashSet<String>()
        val rowHeights = HashMap<String, Int>()
        val measuredRowHeights = HashMap<String, Int>()
        var prevRows: List<ConversationRow> = emptyList()

        val fastPathHits: Int get() = incrementalCache.fastPathHits
        val cacheHits: Int get() = incrementalCache.cacheHits
        val fullRecomputes: Int get() = incrementalCache.fullRecomputes
        fun project(input: ProjectionInput): ProjectionOutput {
            val (fullRows, fullOpenProcessRowId) = sessionConversationRows(
                messages = input.messages,
                agents = input.agents,
                loading = input.loading,
                activeTurnId = input.activeTurnId,
                taskPlan = input.taskPlan,
            )
            val fullSlotKeys = processGroupSlotKeys(fullRows)
            val fullDurations = buildMap<String, Long> {
                fullRows.forEachIndexed { idx, row ->
                    if (row.process) {
                        nativeProcessGroupDurationMs(
                            rows = fullRows,
                            rowIndex = idx,
                            turnOpen = row.id == fullOpenProcessRowId,
                        )?.let { put(row.id, it) }
                    }
                }
            }
            val incremental = incrementalCache.update(
                messages = input.messages,
                agents = input.agents,
                loading = input.loading,
                activeTurnId = input.activeTurnId,
                taskPlan = input.taskPlan,
            )
            assertEquals(fullRows, incremental.rows)
            assertEquals(fullOpenProcessRowId, incremental.openProcessRowId)
            assertEquals(fullSlotKeys, incremental.slotKeys)
            assertEquals(fullDurations, incremental.nativeProcessDurations)
            val rows = incremental.rows
            val openProcessRowId = incremental.openProcessRowId
            val slotKeys = incremental.slotKeys
            val durations = incremental.nativeProcessDurations
            val canonicalKeys = resolveCanonicalRowKeys(
                rows = rows,
                prevRows = prevRows,
                canonicalRowIds = canonicalRowIds,
                settledRowIds = settledRowIds,
                rowHeights = rowHeights,
                measuredRowHeights = measuredRowHeights,
            )
            assertEquals(rows.size, canonicalKeys.size)
            assertEquals(rows.size, canonicalKeys.values.toSet().size)
            val expectedProcessIds = rows.filter { it.process }.map { it.id }.toSet()
            assertEquals(expectedProcessIds, slotKeys.keys)
            rows.forEach { row ->
                assertTrue(row.entries.none { it.kind == "task_plan" })
            }
            val displayedPlan = resolveDisplayedTaskPlan(
                messages = input.messages,
                taskPlan = input.taskPlan,
                activeTurnId = input.activeTurnId,
                loading = input.loading,
                agents = input.agents,
            )
            val planRows = rows.filter { it.taskPlan != null }
            if (displayedPlan == null) {
                assertTrue(planRows.isEmpty())
            } else {
                assertEquals(1, planRows.size)
                assertEquals(displayedPlan.plan, planRows.single().taskPlan)
                assertEquals(displayedPlan.running, planRows.single().taskPlanRunning)
            }
            prevRows = rows
            return ProjectionOutput(
                rows = rows,
                openProcessRowId = openProcessRowId,
                slotKeys = slotKeys,
                durations = durations,
                canonicalKeys = canonicalKeys,
                topologyVersion = incremental.topologyVersion,
            )
        }
    }

    private fun userItem(
        id: String,
        text: String,
        delivery: String = "",
        timestampMs: Long = 0L,
    ) = ConversationItem(
        id = id,
        role = "user",
        text = text,
        delivery = delivery,
        timestampMs = timestampMs,
    )

    private fun assistantItem(
        id: String,
        text: String,
        turnId: String = "",
        timestampMs: Long = 0L,
    ) = ConversationItem(
        id = id,
        role = "assistant",
        text = text,
        turnId = turnId,
        timestampMs = timestampMs,
    )

    private fun toolItem(
        id: String,
        turnId: String = "",
        outcome: String = "running",
        detail: String = "",
        kind: String = "commandExecution",
        timestampMs: Long = 0L,
        completedAtMs: Long = 0L,
    ) = ConversationItem(
        id = id,
        role = "tool",
        text = "run-$id",
        detail = detail,
        kind = kind,
        outcome = outcome,
        turnId = turnId,
        timestampMs = timestampMs,
        completedAtMs = completedAtMs,
    )

    @Test
    fun consecutiveSameTurnToolsMergeIntoSingleProcessRowAcrossStreamingDeltas() {
        val harness = ProjectionHarness()
        val u1 = userItem("u1", "audit repository", timestampMs = 1_000L)
        val messages = mutableListOf(u1)

        val openOnly = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
        assertEquals(listOf("message:u1", "process:turn-open:message:u1"), openOnly.rows.map { it.id })
        assertEquals("process:turn-open:message:u1", openOnly.openProcessRowId)
        assertEquals(mapOf("process:turn-open:message:u1" to "u1:g0"), openOnly.slotKeys)
        assertTrue(openOnly.durations.isEmpty())

        for (i in 1..24) {
            val startTs = 1_000L + i * 200L
            val runningTool = toolItem(
                id = "t-$i",
                turnId = "turn-1",
                outcome = "running",
                detail = "step-$i-init",
                timestampMs = startTs,
            )
            messages += runningTool
            val runningOut = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
            assertEquals(listOf("message:u1", "process:t-1"), runningOut.rows.map { it.id })
            assertEquals(i, runningOut.rows[1].entries.size)
            assertEquals("process:t-1", runningOut.openProcessRowId)
            assertEquals(mapOf("process:t-1" to "u1:g0"), runningOut.slotKeys)
            assertNull(runningOut.durations["process:t-1"])

            messages[messages.lastIndex] = runningTool.copy(detail = "step-$i-init\nstep-$i-delta")
            val deltaOut = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
            assertEquals(listOf("message:u1", "process:t-1"), deltaOut.rows.map { it.id })
            assertEquals("step-$i-init\nstep-$i-delta", deltaOut.rows[1].entries.last().detail)
            assertEquals(runningOut.canonicalKeys, deltaOut.canonicalKeys)
            assertSame(runningOut.rows[0], deltaOut.rows[0])
            assertSame(runningOut.slotKeys, deltaOut.slotKeys)
            assertSame(runningOut.durations, deltaOut.durations)
            assertEquals(runningOut.topologyVersion, deltaOut.topologyVersion)

            messages[messages.lastIndex] = runningTool.copy(
                detail = "step-$i-done",
                outcome = "succeeded",
                completedAtMs = startTs + 150L,
            )
            val settledToolOut = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
            assertEquals(listOf("message:u1", "process:t-1"), settledToolOut.rows.map { it.id })
            assertNull(settledToolOut.durations["process:t-1"])
        }

        val turn1Closed = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = null))
        assertNull(turn1Closed.openProcessRowId)
        assertEquals(4_950L, turn1Closed.durations["process:t-1"])

        messages += toolItem("t-25", turnId = "turn-2", outcome = "succeeded", timestampMs = 7_000L, completedAtMs = 7_400L)
        val splitByTurnId = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = null))
        assertEquals(listOf("message:u1", "process:t-1", "process:t-25"), splitByTurnId.rows.map { it.id })
        assertEquals(24, splitByTurnId.rows[1].entries.size)
        assertEquals(1, splitByTurnId.rows[2].entries.size)
        assertEquals(mapOf("process:t-1" to "u1:g0", "process:t-25" to "u1:g1"), splitByTurnId.slotKeys)
        assertEquals(4_950L, splitByTurnId.durations["process:t-1"])
        assertEquals(400L, splitByTurnId.durations["process:t-25"])

        messages += userItem("u-rej", "rejected prompt", delivery = "rejected", timestampMs = 8_000L)
        messages += userItem("u2", "second turn", timestampMs = 9_000L)
        messages += toolItem("t-26", turnId = "turn-3", outcome = "succeeded", timestampMs = 9_200L, completedAtMs = 9_900L)
        val secondTurn = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = null))
        assertEquals("u2:g0", secondTurn.slotKeys["process:t-26"])
        assertEquals(900L, secondTurn.durations["process:t-26"])
    }

    @Test
    fun interleavedToolsAndAssistantRepliesProduceDistinctRowsWithStableSlotsAndDurations() {
        val harness = ProjectionHarness()
        val messages = mutableListOf(userItem("u1", "analyze and patch", timestampMs = 10_000L))

        messages += toolItem("t1", turnId = "turn-1", outcome = "succeeded", timestampMs = 10_200L, completedAtMs = 11_000L)
        messages += toolItem("t2", turnId = "turn-1", outcome = "succeeded", timestampMs = 11_100L, completedAtMs = 11_800L)
        val step1 = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
        assertEquals(listOf("message:u1", "process:t1"), step1.rows.map { it.id })
        assertEquals("process:t1", step1.openProcessRowId)
        assertNull(step1.durations["process:t1"])

        messages += assistantItem("a1", "Part 1", turnId = "turn-1", timestampMs = 12_500L)
        val step2 = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
        assertEquals(listOf("message:u1", "process:t1", "message:a1"), step2.rows.map { it.id })
        assertNull(step2.openProcessRowId)
        assertEquals(2_500L, step2.durations["process:t1"])

        var lastKeys = step2.canonicalKeys
        for (chunk in 1..5) {
            messages[messages.lastIndex] = messages.last().copy(text = messages.last().text + " chunk-$chunk")
            val delta = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
            assertEquals(listOf("message:u1", "process:t1", "message:a1"), delta.rows.map { it.id })
            assertEquals(mapOf("process:t1" to "u1:g0"), delta.slotKeys)
            assertEquals(2_500L, delta.durations["process:t1"])
            assertEquals(lastKeys, delta.canonicalKeys)
            lastKeys = delta.canonicalKeys
        }

        messages += toolItem("t3", turnId = "turn-1", outcome = "running", timestampMs = 13_000L)
        val step3 = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
        assertEquals(listOf("message:u1", "process:t1", "message:a1", "process:t3"), step3.rows.map { it.id })
        assertEquals("process:t3", step3.openProcessRowId)
        assertEquals(mapOf("process:t1" to "u1:g0", "process:t3" to "u1:g1"), step3.slotKeys)
        assertEquals(2_500L, step3.durations["process:t1"])
        assertNull(step3.durations["process:t3"])

        messages[messages.lastIndex] = messages.last().copy(outcome = "succeeded", completedAtMs = 13_900L)
        messages += toolItem("t4", turnId = "turn-1", outcome = "succeeded", timestampMs = 14_000L, completedAtMs = 14_600L)
        messages += assistantItem("a2", "Part 2", turnId = "turn-1", timestampMs = 15_000L)
        val step4 = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
        assertEquals(listOf("message:u1", "process:t1", "message:a1", "process:t3", "message:a2"), step4.rows.map { it.id })
        assertEquals(2, step4.rows[3].entries.size)
        assertEquals(2_500L, step4.durations["process:t1"])
        assertEquals(2_000L, step4.durations["process:t3"])

        messages += toolItem("t5", turnId = "turn-1", outcome = "succeeded", timestampMs = 15_400L, completedAtMs = 16_000L)
        messages += assistantItem("a3", "Final summary", turnId = "turn-1", timestampMs = 16_200L)
        val step5 = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
        assertEquals(
            listOf("message:u1", "process:t1", "message:a1", "process:t3", "message:a2", "process:t5", "message:a3"),
            step5.rows.map { it.id },
        )
        assertEquals(
            mapOf("process:t1" to "u1:g0", "process:t3" to "u1:g1", "process:t5" to "u1:g2"),
            step5.slotKeys,
        )
        assertEquals(800L, step5.durations["process:t5"])

        var streamingKeys = step5.canonicalKeys
        var prevDelta = step5
        for (chunk in 1..6) {
            messages[messages.lastIndex] = messages.last().copy(text = messages.last().text + "\nline-$chunk")
            val delta = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = "turn-1"))
            assertEquals(step5.rows.map { it.id }, delta.rows.map { it.id })
            assertEquals(step5.slotKeys, delta.slotKeys)
            assertEquals(step5.durations, delta.durations)
            assertEquals(streamingKeys, delta.canonicalKeys)
            for (idx in 0 until prevDelta.rows.lastIndex) {
                assertSame(prevDelta.rows[idx], delta.rows[idx])
            }
            assertSame(prevDelta.slotKeys, delta.slotKeys)
            assertSame(prevDelta.durations, delta.durations)
            assertEquals(prevDelta.topologyVersion, delta.topologyVersion)
            streamingKeys = delta.canonicalKeys
            prevDelta = delta
        }

        val finished = harness.project(ProjectionInput(messages = messages.toList(), activeTurnId = null))
        assertNull(finished.openProcessRowId)
        assertEquals(step5.slotKeys, finished.slotKeys)
        assertEquals(step5.durations, finished.durations)
        assertEquals(streamingKeys, finished.canonicalKeys)
    }

    @Test
    fun subAgentAttachmentUpdatesAndStandaloneAgentRowsPreserveRowIdentityAndOrder() {
        val harness = ProjectionHarness()
        val u1 = userItem("u1", "delegate investigation", timestampMs = 20_000L)
        val spawn = toolItem("spawn-1", turnId = "turn-1", outcome = "succeeded", timestampMs = 20_300L, completedAtMs = 21_000L)
        val a1 = assistantItem("a1", "Sub-agents running", turnId = "turn-1", timestampMs = 21_500L)
        val wait = toolItem("wait-1", turnId = "turn-1", outcome = "succeeded", timestampMs = 22_000L, completedAtMs = 24_000L)

        val sa1Running = SubAgentState(
            id = "sa-1",
            name = "Inspector",
            role = "worker",
            turnId = "turn-1",
            itemId = "spawn-1",
            status = "running",
            detail = "scanning",
            messages = listOf(assistantItem("sa1-m1", "scan", timestampMs = 20_400L)),
        )
        val step1 = harness.project(
            ProjectionInput(
                messages = listOf(u1, spawn),
                agents = listOf(sa1Running),
                activeTurnId = "turn-1",
            ),
        )
        assertEquals(listOf("message:u1", "process:spawn-1"), step1.rows.map { it.id })
        assertEquals(listOf("sa-1"), step1.rows[1].agents.map { it.id })
        assertNull(step1.durations["process:spawn-1"])

        val sa2Running = SubAgentState(
            id = "sa-2",
            name = "Verifier",
            role = "worker",
            turnId = "turn-1",
            itemId = "spawn-1",
            status = "running",
            detail = "checking",
            messages = listOf(assistantItem("sa2-m1", "check", timestampMs = 20_500L)),
        )
        val step2 = harness.project(
            ProjectionInput(
                messages = listOf(u1, spawn, a1, wait),
                agents = listOf(sa1Running, sa2Running),
                activeTurnId = "turn-1",
            ),
        )
        assertEquals(listOf("message:u1", "process:spawn-1", "message:a1", "process:wait-1"), step2.rows.map { it.id })
        assertEquals(listOf("sa-1", "sa-2"), step2.rows[1].agents.map { it.id })
        assertTrue(step2.rows[3].agents.isEmpty())
        assertNull(step2.durations["process:spawn-1"])

        val sa1Done = sa1Running.copy(
            status = "succeeded",
            detail = "done-1",
            messages = listOf(
                assistantItem("sa1-m1", "scan", timestampMs = 20_400L),
                toolItem("sa1-t1", outcome = "succeeded", timestampMs = 20_600L, completedAtMs = 21_400L),
            ),
        )
        val sa2Done = sa2Running.copy(
            status = "succeeded",
            detail = "done-2",
            messages = listOf(
                assistantItem("sa2-m1", "check", timestampMs = 20_500L),
                toolItem("sa2-t1", outcome = "succeeded", timestampMs = 20_700L, completedAtMs = 21_800L),
            ),
        )
        val step3 = harness.project(
            ProjectionInput(
                messages = listOf(u1, spawn, a1, wait),
                agents = listOf(sa1Done, sa2Done, sa1Done.copy(detail = "latest-dedup")),
                activeTurnId = null,
            ),
        )
        assertEquals(listOf("sa-1", "sa-2"), step3.rows[1].agents.map { it.id })
        assertEquals("latest-dedup", step3.rows[1].agents[0].detail)
        assertEquals(1_800L, step3.durations["process:spawn-1"])
        assertEquals(2_000L, step3.durations["process:wait-1"])

        val standaloneA = SubAgentState(id = "sa-3", role = "helper", turnId = "turn-1", itemId = "a1", status = "running")
        val standaloneB = SubAgentState(id = "sa-4", role = "helper", turnId = "turn-1", itemId = "a1", status = "succeeded")
        val orphan = SubAgentState(id = "sa-5", role = "orphan", turnId = "turn-99", status = "succeeded")
        val step4 = harness.project(
            ProjectionInput(
                messages = listOf(u1, spawn, a1, wait),
                agents = listOf(sa1Done, sa2Done, standaloneA, standaloneB, orphan),
                activeTurnId = null,
            ),
        )
        assertEquals(
            listOf("message:u1", "process:spawn-1", "message:a1", "agents:a1", "process:wait-1", "agents:turn-99"),
            step4.rows.map { it.id },
        )
        assertTrue(step4.rows[3].process)
        assertTrue(step4.rows[3].entries.isEmpty())
        assertEquals(listOf("sa-3", "sa-4"), step4.rows[3].agents.map { it.id })
        assertEquals(listOf("sa-5"), step4.rows[5].agents.map { it.id })
        assertEquals(
            mapOf(
                "process:spawn-1" to "u1:g0",
                "agents:a1" to "u1:g1",
                "process:wait-1" to "u1:g2",
                "agents:turn-99" to "u1:g3",
            ),
            step4.slotKeys,
        )
    }

    @Test
    fun taskPlanInsertionUpdateProgressAndSettlementFollowActiveTurnRules() {
        val harness = ProjectionHarness()
        val u1 = userItem("u1", "execute plan", timestampMs = 30_000L)
        val planMarker = toolItem("plan-item-1", turnId = "turn-1", kind = "task_plan", outcome = "succeeded")
        val runningPlan = TaskPlan(
            source = "agySteps",
            turnOrdinal = 1,
            entries = listOf(
                TaskPlanEntry("Step 1", TaskPlanEntryStatus.Completed),
                TaskPlanEntry("Step 2", TaskPlanEntryStatus.InProgress, activeText = "Running step 2"),
            ),
        )

        val step1 = harness.project(
            ProjectionInput(
                messages = listOf(u1, planMarker),
                activeTurnId = "turn-1",
                taskPlan = runningPlan,
            ),
        )
        assertEquals(listOf("message:u1", "process:turn-open:message:u1"), step1.rows.map { it.id })
        assertEquals(runningPlan, step1.rows[1].taskPlan)
        assertTrue(step1.rows[1].taskPlanRunning)

        val a1 = assistantItem("a1", "Progress update", turnId = "turn-1", timestampMs = 31_000L)
        val step2 = harness.project(
            ProjectionInput(
                messages = listOf(u1, planMarker, a1),
                activeTurnId = "turn-1",
                taskPlan = runningPlan,
            ),
        )
        assertEquals(listOf("message:u1", "process:task-plan:1", "message:a1"), step2.rows.map { it.id })
        assertTrue(step2.rows[1].process)
        assertTrue(step2.rows[1].entries.isEmpty())
        assertEquals(runningPlan, step2.rows[1].taskPlan)
        assertTrue(step2.rows[1].taskPlanRunning)
        assertEquals(mapOf("process:task-plan:1" to "u1:g0"), step2.slotKeys)

        val t1 = toolItem("t1", turnId = "turn-1", outcome = "succeeded", timestampMs = 31_500L, completedAtMs = 32_000L)
        val step3 = harness.project(
            ProjectionInput(
                messages = listOf(u1, planMarker, a1, t1),
                activeTurnId = "turn-1",
                taskPlan = runningPlan,
            ),
        )
        assertEquals(listOf("message:u1", "message:a1", "process:t1"), step3.rows.map { it.id })
        assertEquals(runningPlan, step3.rows[2].taskPlan)
        assertTrue(step3.rows[2].taskPlanRunning)
        assertEquals("process:t1", step3.openProcessRowId)

        val settledPlan = runningPlan.copy(
            entries = listOf(
                TaskPlanEntry("Step 1", TaskPlanEntryStatus.Completed),
                TaskPlanEntry("Step 2", TaskPlanEntryStatus.Completed),
            ),
        )
        val step4 = harness.project(
            ProjectionInput(
                messages = listOf(u1, planMarker, a1, t1),
                activeTurnId = "turn-1",
                taskPlan = settledPlan,
            ),
        )
        assertEquals(settledPlan, step4.rows[2].taskPlan)
        assertFalse(step4.rows[2].taskPlanRunning)

        val step5 = harness.project(
            ProjectionInput(
                messages = listOf(u1, planMarker, a1, t1),
                activeTurnId = null,
                taskPlan = runningPlan.copy(knownStatus = false),
            ),
        )
        assertTrue(step5.rows.all { it.taskPlan == null })

        val rejectedUser = userItem("u-bad", "rejected", delivery = "rejected", timestampMs = 33_000L)
        val u2 = userItem("u2", "turn two", timestampMs = 34_000L)
        val t2 = toolItem("t2", turnId = "turn-2", outcome = "running", timestampMs = 34_200L)
        val turn2Plan = runningPlan.copy(turnOrdinal = 2)
        val step6 = harness.project(
            ProjectionInput(
                messages = listOf(u1, planMarker, a1, t1, rejectedUser, u2, t2),
                activeTurnId = "turn-2",
                taskPlan = turn2Plan,
            ),
        )
        assertNull(step6.rows.first { it.id == "process:t1" }.taskPlan)
        val t2Row = step6.rows.first { it.id == "process:t2" }
        assertEquals(turn2Plan, t2Row.taskPlan)
        assertTrue(t2Row.taskPlanRunning)
        assertEquals(mapOf("process:t1" to "u1:g0", "process:t2" to "u2:g0"), step6.slotKeys)
    }

    @Test
    fun historyHydrationLoadingTransitionAndPendingDeliveryKeepRowKeysStableWithoutChurn() {
        val harness = ProjectionHarness()
        val u1 = userItem("u1", "first prompt", timestampMs = 40_000L)

        val loadingState = harness.project(
            ProjectionInput(
                messages = listOf(u1),
                loading = true,
                activeTurnId = "turn-1",
            ),
        )
        assertEquals(listOf("message:u1"), loadingState.rows.map { it.id })
        assertNull(loadingState.openProcessRowId)

        val readyState = harness.project(
            ProjectionInput(
                messages = listOf(u1),
                loading = false,
                activeTurnId = "turn-1",
            ),
        )
        assertEquals(listOf("message:u1", "process:turn-open:message:u1"), readyState.rows.map { it.id })
        assertEquals("process:turn-open:message:u1", readyState.openProcessRowId)
        assertEquals(loadingState.canonicalKeys["message:u1"], readyState.canonicalKeys["message:u1"])

        val a1 = assistantItem("a1", "first answer", turnId = "turn-1", timestampMs = 41_000L)
        val pendingU2 = userItem("client-u2", "second prompt", delivery = "pending", timestampMs = 42_000L)
        val pendingState = harness.project(
            ProjectionInput(
                messages = listOf(u1, a1, pendingU2),
                loading = false,
                activeTurnId = "turn-2",
            ),
        )
        assertEquals(listOf("message:u1", "message:a1", "message:client-u2"), pendingState.rows.map { it.id })
        assertNull(pendingState.openProcessRowId)
        harness.rowHeights["message:client-u2"] = 120
        harness.measuredRowHeights["message:client-u2"] = 124

        val nativeU2 = userItem("native-u2", "second prompt", delivery = "", timestampMs = 42_050L)
        val deliveredState = harness.project(
            ProjectionInput(
                messages = listOf(u1, a1, nativeU2),
                loading = false,
                activeTurnId = "turn-2",
            ),
        )
        assertEquals(
            listOf("message:u1", "message:a1", "message:native-u2", "process:turn-open:message:native-u2"),
            deliveredState.rows.map { it.id },
        )
        assertEquals("message:client-u2", deliveredState.canonicalKeys["message:native-u2"])
        assertEquals(120, harness.rowHeights["message:native-u2"])
        assertEquals(124, harness.measuredRowHeights["message:native-u2"])
        assertEquals("process:turn-open:message:native-u2", deliveredState.openProcessRowId)

        val backfill = listOf(
            userItem("hist-u0", "earlier prompt", timestampMs = 10_000L),
            toolItem("hist-t0", turnId = "turn-0", outcome = "succeeded", timestampMs = 10_200L, completedAtMs = 10_800L),
            assistantItem("hist-a0", "earlier answer", turnId = "turn-0", timestampMs = 11_000L),
            u1,
            a1,
            nativeU2,
            toolItem("native-t2", turnId = "turn-2", outcome = "running", timestampMs = 42_200L),
        )
        val hydrated = harness.project(
            ProjectionInput(
                messages = backfill,
                loading = false,
                activeTurnId = "turn-2",
            ),
        )
        assertEquals(
            listOf("message:hist-u0", "process:hist-t0", "message:hist-a0", "message:u1", "message:a1", "message:native-u2", "process:native-t2"),
            hydrated.rows.map { it.id },
        )
        assertEquals(mapOf("process:hist-t0" to "u1:g0", "process:native-t2" to "u3:g0"), hydrated.slotKeys)
        assertEquals(1_000L, hydrated.durations["process:hist-t0"])
        assertNull(hydrated.durations["process:native-t2"])
        assertEquals("message:client-u2", hydrated.canonicalKeys["message:native-u2"])

        val streamStep = backfill.dropLast(1) + backfill.last().copy(detail = "output line 1")
        val afterStream = harness.project(
            ProjectionInput(
                messages = streamStep,
                loading = false,
                activeTurnId = "turn-2",
            ),
        )
        assertEquals(hydrated.canonicalKeys, afterStream.canonicalKeys)
        assertEquals(hydrated.slotKeys, afterStream.slotKeys)
        assertEquals(hydrated.durations, afterStream.durations)
    }

    @Test
    fun fastPathCountersTimestampUpdateMidListEditAndStableAgentsTaskPlan() {
        val harness = ProjectionHarness()
        val u1 = userItem("u1", "run task", timestampMs = 1_000L)
        val t1 = toolItem("t1", turnId = "turn-1", outcome = "succeeded", timestampMs = 1_500L, completedAtMs = 2_000L)
        val a1 = assistantItem("a1", "working", turnId = "turn-1", timestampMs = 2_500L)
        val agents = listOf(SubAgentState(id = "sa-1", name = "A", role = "worker", turnId = "turn-1", itemId = "t1", status = "succeeded"))
        val taskPlan = TaskPlan(
            entries = listOf(TaskPlanEntry("Step 1", TaskPlanEntryStatus.Completed)),
            turnOrdinal = 1,
            source = "codex",
        )
        val initialMessages = listOf(u1, t1, a1)
        val s0 = harness.project(ProjectionInput(messages = initialMessages, agents = agents, activeTurnId = "turn-1", taskPlan = taskPlan))
        assertEquals(1, harness.fullRecomputes)
        assertEquals(0, harness.fastPathHits)

        val s0Same = harness.project(ProjectionInput(messages = initialMessages, agents = agents, activeTurnId = "turn-1", taskPlan = taskPlan))
        assertEquals(1, harness.cacheHits)
        assertEquals(1, harness.fullRecomputes)
        assertEquals(s0.rows, s0Same.rows)

        val a1DeltaTs = a1.copy(text = "working more", timestampMs = 3_500L)
        val s1 = harness.project(ProjectionInput(messages = listOf(u1, t1, a1DeltaTs), agents = agents, activeTurnId = "turn-1", taskPlan = taskPlan))
        assertEquals(1, harness.fastPathHits)
        assertEquals(1, harness.fullRecomputes)
        assertEquals(2_500L, s1.durations["process:t1"])

        val midEdited = listOf(u1, t1.copy(detail = "edited-mid"), a1DeltaTs)
        val s2 = harness.project(ProjectionInput(messages = midEdited, agents = agents, activeTurnId = "turn-1", taskPlan = taskPlan))
        assertEquals(1, harness.fastPathHits)
        assertEquals(2, harness.fullRecomputes)
        assertEquals("edited-mid", s2.rows[1].entries.single().detail)
    }
}
