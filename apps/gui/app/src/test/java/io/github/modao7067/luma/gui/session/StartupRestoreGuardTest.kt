package io.github.modao7067.luma.gui.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StartupRestoreGuardTest {
    @get:Rule val tempDir = TemporaryFolder()

    private fun newGuard(name: String): StartupRestoreGuard =
        StartupRestoreGuard(tempDir.root.resolve("$name.json"))

    @Test fun twoConsecutiveUnfinishedUiRestoresFallbackOnThirdLaunchAndClearGuard() {
        val guard = newGuard("guard-loop")

        val launch1 = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals("s1", launch1.selectedId)
        assertNull(launch1.fallbackSessionId)
        assertEquals(0, launch1.priorFailures)
        assertTrue(launch1.armed)
        assertEquals(StartupRestoreState("noroot", "s1", 0, inFlight = true), guard.load())

        val launch2 = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals("s1", launch2.selectedId)
        assertNull(launch2.fallbackSessionId)
        assertEquals(1, launch2.priorFailures)
        assertTrue(launch2.armed)
        assertEquals(StartupRestoreState("noroot", "s1", 1, inFlight = true), guard.load())

        val launch3 = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertNull(launch3.selectedId)
        assertEquals("s1", launch3.fallbackSessionId)
        assertEquals(2, launch3.priorFailures)
        assertFalse(launch3.armed)
        assertEquals(StartupRestoreState(), guard.load())
    }

    @Test fun renderedFrameResetsPriorFailureCount() {
        val guard = newGuard("guard-healthy")

        guard.evaluateStartup("noroot", "s1", armImmediately = true)
        val launch2 = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals(1, launch2.priorFailures)

        guard.markRendered("noroot", "s1")
        assertEquals(StartupRestoreState(), guard.load())

        val launch3 = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals("s1", launch3.selectedId)
        assertNull(launch3.fallbackSessionId)
        assertEquals(0, launch3.priorFailures)
    }

    @Test fun cleanBackgroundStopNeverAccumulatesStrikesButPreservesPriorCrashStrike() {
        val guard = newGuard("guard-stop")

        repeat(5) {
            val decision = guard.evaluateStartup("noroot", "s1", armImmediately = true)
            assertEquals("s1", decision.selectedId)
            assertEquals(0, decision.priorFailures)
            guard.disarmInFlight("noroot", "s1")
            assertEquals(StartupRestoreState(), guard.load())
        }

        guard.evaluateStartup("noroot", "s1", armImmediately = true)
        val afterOneCrash = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals(1, afterOneCrash.priorFailures)
        guard.disarmInFlight("noroot", "s1")
        assertEquals(StartupRestoreState("noroot", "s1", 1, inFlight = false), guard.load())

        val resumedAndCrashed = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals("s1", resumedAndCrashed.selectedId)
        assertEquals(1, resumedAndCrashed.priorFailures)

        val fallback = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertNull(fallback.selectedId)
        assertEquals("s1", fallback.fallbackSessionId)
    }

    @Test fun backgroundNonUiWakeDoesNotAddStrikeAndCorruptFileRecoversCleanly() {
        val file = tempDir.root.resolve("guard-bg.json")
        val guard = StartupRestoreGuard(file)

        guard.evaluateStartup("noroot", "s1", armImmediately = true)
        repeat(4) {
            val bg = guard.evaluateStartup("noroot", "s1", armImmediately = false)
            assertEquals("s1", bg.selectedId)
            assertEquals(1, bg.priorFailures)
            assertFalse(bg.armed)
        }

        file.writeText("{not-valid-json")
        val recovered = guard.evaluateStartup("noroot", "s1", armImmediately = true)
        assertEquals("s1", recovered.selectedId)
        assertEquals(0, recovered.priorFailures)
    }
}
