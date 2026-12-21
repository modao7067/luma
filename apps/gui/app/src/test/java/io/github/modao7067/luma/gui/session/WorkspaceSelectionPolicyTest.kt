package io.github.modao7067.luma.gui.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceSelectionPolicyTest {
    @Test fun normalizeWorkspacePathHandlesSlashesAndRejectsInvalidInputs() {
        assertEquals("/", normalizeWorkspacePath("/"))
        assertEquals("/", normalizeWorkspacePath("///"))
        assertEquals("/workspace/project", normalizeWorkspacePath(" /workspace//project/ "))
        assertNull(normalizeWorkspacePath("workspace/project"))
        assertNull(normalizeWorkspacePath(""))
        assertNull(normalizeWorkspacePath("/workspace\nproject"))
    }

    @Test fun displayNameAndParentHintExtractExpectedSegments() {
        assertEquals("/", workspaceDisplayName("/"))
        assertEquals("workspace", workspaceDisplayName("/workspace"))
        assertEquals("project", workspaceDisplayName("/workspace/project/"))
        assertEquals("", workspaceParentHint("/"))
        assertEquals("/", workspaceParentHint("/workspace"))
        assertEquals("/workspace", workspaceParentHint("/workspace/project"))
    }

    @Test fun pickerListPinsDefaultAndCapsBaseAtFiveWithManualSixthSlot() {
        val recents = listOf("/workspace/a", "/workspace/b", "/workspace/c", "/workspace/d", "/workspace/e")
        val inList = buildWorkspacePickerList("/workspace/b", recents)
        assertEquals(
            listOf("/workspace", "/workspace/a", "/workspace/b", "/workspace/c", "/workspace/d"),
            inList.baseItems,
        )
        assertNull(inList.manualSlot)
        assertEquals(5, inList.allItems.size)

        val manual = buildWorkspacePickerList("/tmp/custom", recents)
        assertEquals(5, manual.baseItems.size)
        assertEquals("/tmp/custom", manual.manualSlot)
        assertEquals(6, manual.allItems.size)
        assertEquals("/tmp/custom", manual.allItems.last())
    }

    @Test fun duplicateDisplayNamesAreFlaggedForParentDisambiguation() {
        val model = buildWorkspacePickerList("/tmp/docs", listOf("/workspace/docs", "/workspace/project"))
        assertEquals(setOf("docs"), model.duplicateNames)
    }

    @Test fun recordRecentWorkspaceDeduplicatesAndExcludesDefault() {
        val afterDefault = recordRecentWorkspace(listOf("/workspace/project"), "/workspace")
        assertEquals(listOf("/workspace/project"), afterDefault)

        val updated = recordRecentWorkspace(listOf("/workspace/a", "/workspace/b"), "/workspace/b/")
        assertEquals(listOf("/workspace/b", "/workspace/a"), updated)

        val encoded = encodeRecentWorkspaces(updated)
        assertEquals(updated, decodeRecentWorkspaces(encoded))
    }

    @Test fun seedRecentWorkspacesUsesActiveNonDefaultSessionsNewestFirst() {
        val records = listOf(
            SessionRecord("1", "a", "noroot", "/workspace/old", threadId = "t1", lastActiveAt = 10L),
            SessionRecord("2", "b", "noroot", "/workspace", threadId = "t2", lastActiveAt = 20L),
            SessionRecord("3", "c", "noroot", "/workspace/new", threadId = "t3", lastActiveAt = 30L),
            SessionRecord("4", "d", "root", "/workspace/other-env", threadId = "t4", lastActiveAt = 40L),
            SessionRecord("5", "e", "noroot", "/workspace/empty", threadId = null, lastActiveAt = 50L),
        )
        val seeded = seedRecentWorkspacesFromRecords(records, "noroot")
        assertEquals(listOf("/workspace/new", "/workspace/old"), seeded)
        assertTrue(decodeRecentWorkspaces("invalid-json").isEmpty())
    }

    @Test fun boundWorkspaceTrackingPersistsSeparatelyFromTargetCwd() {
        val record = SessionRecord("1", "a", "noroot", "/workspace/b", threadId = "t1", boundCwd = "/workspace/a")
        assertTrue(needsWorkspaceRebind(record))
        assertFalse(isWorkspaceConfirmedForSend(record))
        assertEquals("/workspace/a", effectiveConnectCwd(record))

        val decoded = decodeSessionIndex(encodeSessionIndex(listOf(record))).single()
        assertEquals("/workspace/b", decoded.cwd)
        assertEquals("/workspace/a", decoded.boundCwd)
        assertTrue(needsWorkspaceRebind(decoded))
        assertFalse(isWorkspaceConfirmedForSend(decoded))

        decoded.cwd = "/workspace/a"
        assertFalse(needsWorkspaceRebind(decoded))
        assertTrue(isWorkspaceConfirmedForSend(decoded))

        val unboundWithThread = SessionRecord("2", "b", "noroot", "/workspace/b", threadId = "t2", boundCwd = null)
        assertTrue(needsWorkspaceRebind(unboundWithThread))
        assertFalse(isWorkspaceConfirmedForSend(unboundWithThread))
        val encodedUnbound = encodeSessionIndex(listOf(unboundWithThread))
        val rawUnbound = encodedUnbound.getJSONArray("sessions").getJSONObject(0)
        assertTrue(rawUnbound.has("boundCwd"))
        assertTrue(rawUnbound.isNull("boundCwd"))
        val decodedUnbound = decodeSessionIndex(encodedUnbound).single()
        assertNull(decodedUnbound.boundCwd)
        assertEquals("/workspace/b", decodedUnbound.cwd)
        assertTrue(needsWorkspaceRebind(decodedUnbound))
        assertFalse(isWorkspaceConfirmedForSend(decodedUnbound))
    }

    @Test fun legacySessionIndexWithoutBoundCwdInfersFromThreadId() {
        val json = org.json.JSONObject(
            """{"version":1,"sessions":[
                {"id":"s1","title":"t","environment":"noroot","cwd":"/workspace/a","threadId":"th1"},
                {"id":"s2","title":"t","environment":"noroot","cwd":"/workspace/b"}
            ]}"""
        )
        val records = decodeSessionIndex(json)
        assertEquals("/workspace/a", records[0].boundCwd)
        assertEquals("/workspace/b", records[1].boundCwd)
    }

    @Test fun pendingRebindRoundTripsThroughSessionIndexAndBlocksIdleRelease() {
        val pending = StoredPendingRebind(
            targetCwd = "/workspace/b",
            previousThreadId = "old-thread",
            previousBoundCwd = "/workspace/a",
            stage = StoredPendingRebind.STAGE_APPLY_CONFIG,
            model = "gpt-5",
            effort = "high",
            speed = "fast",
            permission = "strict",
            permissionGroups = linkedMapOf("fs" to "read-only"),
            planMode = true,
            preset = "planner",
        )
        val record = SessionRecord(
            id = "s-rebind",
            title = "t",
            environment = "noroot",
            cwd = "/workspace/b",
            threadId = "new-thread",
            boundCwd = "/workspace/b",
            pendingRebind = pending,
        )
        val decoded = decodeSessionIndex(encodeSessionIndex(listOf(record))).single()
        assertEquals(pending, decoded.pendingRebind)
        val copied = decoded.snapshot()
        assertEquals(pending, copied.pendingRebind)
        assertTrue(SessionIdlePolicy.restoreObservation(decoded, emptyList()))
        val connectedView = SessionView(SessionSummary(decoded.id, decoded.title, decoded.environment, decoded.cwd), connected = true)
        assertFalse(SessionIdlePolicy.eligible(decoded, connectedView))
    }
}
