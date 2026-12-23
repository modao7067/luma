package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.SessionSummary
import io.github.modao7067.luma.gui.session.SessionView
import io.github.modao7067.luma.gui.session.TaskPlan
import io.github.modao7067.luma.gui.session.TaskPlanEntry
import io.github.modao7067.luma.gui.session.TaskPlanEntryStatus
import io.github.modao7067.luma.gui.ui.processGroupHasActive
import io.github.modao7067.luma.gui.ui.resolveDisplayedTaskPlan
import io.github.modao7067.luma.gui.ui.selectTaskPlanWindow
import io.github.modao7067.luma.gui.ui.sessionConversationRows
import io.github.modao7067.luma.gui.ui.taskPlanHeaderText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPlanProjectionTest {
    private fun baseView() = SessionView(SessionSummary("s1", "Test", "local", "/tmp"))

    @Test fun nativeCliProjectionNormalizesStatusesAndReusesUnchangedPlan() {
        val snapshot = JSONObject(
            """
            {
              "cli": "Antigravity",
              "nativeId": "c1",
              "connected": true,
              "running": true,
              "messages": [],
              "subAgents": [],
              "taskPlan": {
                "source": "agySteps",
                "turnOrdinal": 2,
                "entries": [
                  {"text": "Done item", "status": "done"},
                  {"text": "Active item", "status": "in_progress", "activeText": "Working"},
                  {"text": "Skipped item", "status": "skipped"},
                  {"text": "Failed item", "status": "failed"},
                  {"text": "Cancelled item", "status": "cancelled"},
                  {"text": "Pending item", "status": "pending"}
                ]
              }
            }
            """.trimIndent(),
        )
        val first = NativeCliProjection.view(snapshot, baseView())
        val plan = first.taskPlan
        assertNotNull(plan)
        assertEquals(
            listOf(
                TaskPlanEntryStatus.Completed,
                TaskPlanEntryStatus.InProgress,
                TaskPlanEntryStatus.Skipped,
                TaskPlanEntryStatus.Failed,
                TaskPlanEntryStatus.Cancelled,
                TaskPlanEntryStatus.Pending,
            ),
            plan!!.entries.map { it.status },
        )
        assertEquals("Working", plan.entries[1].activeText)
        val second = NativeCliProjection.view(snapshot, first)
        assertSame(plan, second.taskPlan)
    }

    @Test fun codexProjectionAndHydrationBoundaryPreservePlanUpdates() {
        val params = JSONObject(
            """
            {
              "threadId": "th-1",
              "turnId": "tu-1",
              "explanation": "Checking tests",
              "plan": [
                {"step": "Compile module", "status": "completed"},
                {"step": "Run suite", "status": "inProgress"}
              ]
            }
            """.trimIndent(),
        )
        val plan = CodexProjection.taskPlan(params, turnOrdinal = 3)
        assertNotNull(plan)
        assertEquals("codexPlan", plan!!.source)
        assertEquals("Checking tests", plan.explanation)
        assertEquals(3, plan.turnOrdinal)
        assertEquals(listOf(TaskPlanEntryStatus.Completed, TaskPlanEntryStatus.InProgress), plan.entries.map { it.status })
        assertNull(CodexProjection.taskPlan(JSONObject("""{"plan":[]}"""), turnOrdinal = 3))

        val boundary = HydrationBoundary()
        boundary.turns(5, "th-1")
        val planEvent = JSONObject().put("method", "turn/plan/updated").put("params", params)
        val startEvent = JSONObject().put("method", "turn/started").put("params", JSONObject().put("threadId", "th-1"))
        assertTrue(boundary.shouldReplay(2, planEvent))
        assertFalse(boundary.shouldReplay(2, startEvent))
    }

    @Test fun openCodeProjectionExtractsTodoWriteAndMarksValidPartAsTaskPlan() {
        val user = JSONObject("""{"id":"m1","type":"user","text":"Implement feature"}""")
        val todoOk = JSONObject(
            """
            {
              "id": "m2",
              "type": "assistant",
              "content": [
                {
                  "id": "p1",
                  "type": "tool",
                  "name": "todowrite",
                  "state": {
                    "status": "completed",
                    "metadata": {
                      "todos": [
                        {"content": "Edit code", "status": "completed"},
                        {"content": "Verify build", "status": "in_progress"},
                        {"content": "Drop obsolete", "status": "cancelled"}
                      ]
                    }
                  }
                }
              ]
            }
            """.trimIndent(),
        )
        val todoFailed = JSONObject(
            """
            {
              "id": "m3",
              "type": "assistant",
              "content": [
                {
                  "id": "p2",
                  "type": "tool",
                  "name": "todowrite",
                  "state": {"status": "error", "error": {"message": "denied"}}
                }
              ]
            }
            """.trimIndent(),
        )
        assertEquals("task_plan", OpenCodeProjection.message(todoOk).single().kind)
        assertEquals("tool", OpenCodeProjection.message(todoFailed).single().kind)
        val plan = OpenCodeProjection.taskPlan(listOf(user, todoOk, todoFailed))
        assertNotNull(plan)
        assertEquals("openCodeTodo", plan!!.source)
        assertEquals(1, plan.turnOrdinal)
        assertEquals(
            listOf(TaskPlanEntryStatus.Completed, TaskPlanEntryStatus.InProgress, TaskPlanEntryStatus.Cancelled),
            plan.entries.map { it.status },
        )
    }

    @Test fun taskPlanStaysRunningThroughProgressAndCollapsesOnSettlementOrTurnEnd() {
        val activePlan = TaskPlan(
            source = "agySteps",
            turnOrdinal = 1,
            entries = listOf(
                TaskPlanEntry("Step 1", TaskPlanEntryStatus.Completed),
                TaskPlanEntry("Step 2", TaskPlanEntryStatus.InProgress),
                TaskPlanEntry("Step 3", TaskPlanEntryStatus.Pending),
            ),
        )
        val turn1Tools = listOf(
            ConversationItem("u1", "user", "Do task"),
            ConversationItem("tp1", "tool", "update_steps", kind = "task_plan", outcome = "succeeded"),
            ConversationItem("t1", "tool", "Run test", kind = "tool", outcome = "running"),
        )
        val liveDisplayed = resolveDisplayedTaskPlan(turn1Tools, activePlan, activeTurnId = "turn-1", loading = false)
        assertNotNull(liveDisplayed)
        assertTrue(liveDisplayed!!.running)

        val (liveRows, _) = sessionConversationRows(turn1Tools, emptyList(), loading = false, activeTurnId = "turn-1", taskPlan = activePlan)
        val liveProcess = liveRows.last()
        assertEquals(listOf("t1"), liveProcess.entries.map { it.id })
        assertEquals(activePlan, liveProcess.taskPlan)
        assertTrue(liveProcess.taskPlanRunning)

        val turn1WithReply = turn1Tools + ConversationItem("a1", "assistant", "Checks are running; I will continue.")
        val (progressRows, openProcessRowId) = sessionConversationRows(
            turn1WithReply, emptyList(), loading = false, activeTurnId = "turn-1", taskPlan = activePlan,
        )
        assertNull(openProcessRowId)
        assertTrue(progressRows.first { it.process }.taskPlanRunning)
        assertEquals("a1", progressRows.last().entries.single().id)

        val bgWaitingDisplayed = resolveDisplayedTaskPlan(turn1WithReply, activePlan, activeTurnId = null, loading = false)
        assertNotNull(bgWaitingDisplayed)
        assertTrue(bgWaitingDisplayed!!.running)

        val turn1SettledWithReply = listOf(
            ConversationItem("u1", "user", "Do task"),
            ConversationItem("t1", "tool", "Run test", kind = "tool", outcome = "succeeded"),
            ConversationItem("a1", "assistant", "Paused"),
        )
        val endedDisplayed = resolveDisplayedTaskPlan(turn1SettledWithReply, activePlan, activeTurnId = null, loading = false)
        assertNotNull(endedDisplayed)
        assertFalse(endedDisplayed!!.running)
        val (endedRows, _) = sessionConversationRows(
            turn1SettledWithReply,
            emptyList(),
            loading = false,
            activeTurnId = null,
            taskPlan = activePlan,
        )
        val endedProcess = endedRows.first { it.process }
        assertFalse(processGroupHasActive(endedProcess.entries, turnOpen = false))
        assertEquals(activePlan, endedProcess.taskPlan)
        assertFalse(endedProcess.taskPlanRunning)

        val runningSub = io.github.modao7067.luma.gui.session.SubAgentState(
            id = "sub-1", name = "Worker", role = "research", turnId = "u1", itemId = "t1", status = "running",
        )
        val (subActiveRows, _) = sessionConversationRows(
            turn1SettledWithReply,
            listOf(runningSub),
            loading = false,
            activeTurnId = null,
            taskPlan = activePlan,
        )
        assertTrue(subActiveRows.first { it.process }.taskPlanRunning)
        val (subDoneRows, _) = sessionConversationRows(
            turn1SettledWithReply,
            listOf(runningSub.copy(status = "succeeded")),
            loading = false,
            activeTurnId = null,
            taskPlan = activePlan,
        )
        assertFalse(subDoneRows.first { it.process }.taskPlanRunning)

        val completedPlan = activePlan.copy(
            entries = listOf(
                TaskPlanEntry("Step 1", TaskPlanEntryStatus.Completed),
                TaskPlanEntry("Step 2", TaskPlanEntryStatus.Skipped),
                TaskPlanEntry("Step 3", TaskPlanEntryStatus.Cancelled),
            ),
        )
        assertEquals(3, completedPlan.settledCount)
        assertTrue(completedPlan.isAllSettled)
        assertTrue(taskPlanHeaderText(completedPlan, collapsed = true, running = false).contains("3/3"))
        val completedDisplayed = resolveDisplayedTaskPlan(turn1Tools, completedPlan, activeTurnId = "turn-1", loading = false)
        assertNotNull(completedDisplayed)
        assertFalse(completedDisplayed!!.running)
        assertEquals(1, completedDisplayed.targetUserOrdinal)

        val failedSettledPlan = activePlan.copy(
            entries = listOf(
                TaskPlanEntry("Step 1", TaskPlanEntryStatus.Completed),
                TaskPlanEntry("Step 2", TaskPlanEntryStatus.Failed),
                TaskPlanEntry("Step 3", TaskPlanEntryStatus.Skipped),
            ),
        )
        assertEquals(3, failedSettledPlan.settledCount)
        assertTrue(failedSettledPlan.isAllSettled)
        assertTrue(taskPlanHeaderText(failedSettledPlan, collapsed = true, running = false).contains("3/3"))
        val failedSettledDisplayed = resolveDisplayedTaskPlan(turn1Tools, failedSettledPlan, activeTurnId = "turn-1", loading = false)
        assertNotNull(failedSettledDisplayed)
        assertFalse(failedSettledDisplayed!!.running)

        val turn2Unrelated = turn1WithReply + listOf(
            ConversationItem("u2", "user", "New unrelated question"),
            ConversationItem("t2", "tool", "Read file", kind = "tool", outcome = "running"),
        )
        val staleDisplayed = resolveDisplayedTaskPlan(turn2Unrelated, activePlan, activeTurnId = "turn-2", loading = false)
        assertNotNull(staleDisplayed)
        assertFalse(staleDisplayed!!.running)
        assertEquals(1, staleDisplayed.targetUserOrdinal)
        val (turn2Rows, _) = sessionConversationRows(turn2Unrelated, emptyList(), loading = false, activeTurnId = "turn-2", taskPlan = activePlan)
        val turn1ProcessRow = turn2Rows.first { it.process }
        val turn2ProcessRow = turn2Rows.last { it.process }
        assertEquals(activePlan, turn1ProcessRow.taskPlan)
        assertFalse(turn1ProcessRow.taskPlanRunning)
        assertNull(turn2ProcessRow.taskPlan)

        val degradedPlan = activePlan.copy(knownStatus = false)
        assertTrue(resolveDisplayedTaskPlan(turn1WithReply, degradedPlan, activeTurnId = "turn-1", loading = false)!!.running)
        assertNull(resolveDisplayedTaskPlan(turn1SettledWithReply, degradedPlan, activeTurnId = null, loading = false))
        assertNull(resolveDisplayedTaskPlan(turn2Unrelated, degradedPlan, activeTurnId = "turn-2", loading = false))

        val syntheticRows = sessionConversationRows(
            listOf(
                ConversationItem("u1", "user", "Plan only"),
                ConversationItem("a1", "assistant", "Should I proceed?"),
            ),
            emptyList(),
            loading = false,
            activeTurnId = null,
            taskPlan = activePlan,
        ).first
        assertEquals(3, syntheticRows.size)
        assertTrue(syntheticRows[1].process)
        assertEquals(activePlan, syntheticRows[1].taskPlan)
        assertEquals("a1", syntheticRows[2].entries.single().id)
    }

    @Test fun focusWindowCentersAroundInProgressEntry() {
        val entries = (1..12).map { i ->
            TaskPlanEntry(
                text = "Step $i",
                status = when {
                    i < 6 -> TaskPlanEntryStatus.Completed
                    i == 6 -> TaskPlanEntryStatus.InProgress
                    else -> TaskPlanEntryStatus.Pending
                },
            )
        }
        val window = selectTaskPlanWindow(entries, maxVisible = 7)
        assertEquals(7, window.entries.size)
        assertEquals(3, window.hiddenBefore)
        assertEquals(2, window.hiddenAfter)
        assertEquals("Step 4", window.entries.first().text)
        assertEquals("Step 10", window.entries.last().text)
    }
}
