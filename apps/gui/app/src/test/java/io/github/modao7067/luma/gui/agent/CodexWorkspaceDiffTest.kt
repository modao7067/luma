package io.github.modao7067.luma.gui.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CodexWorkspaceDiffTest {
    private data class Call(val command: List<String>, val cwd: String, val outputBytesCap: Int, val timeoutMs: Int)

    private class Fake(private val respond: (List<String>, Int, Int) -> ExecResult) {
        val calls = mutableListOf<Call>()
        val executor: WorkspaceDiffExecutor = { command, cwd, cap, timeout ->
            calls += Call(command, cwd, cap, timeout)
            respond(command, cap, timeout)
        }
        fun commands(): List<List<String>> = calls.map { it.command }
    }

    private val unstaged = listOf("git", "--no-pager", "diff", "--no-textconv", "--no-ext-diff", "--submodule=short", "--ignore-submodules=dirty")
    private val staged = listOf("git", "--no-pager", "diff", "--cached", "--no-textconv", "--no-ext-diff", "--submodule=short", "--ignore-submodules=dirty")
    private val listUntracked = listOf("git", "-c", "core.quotePath=false", "ls-files", "--others", "--exclude-standard")
    private fun untracked(path: String) = listOf("git", "--no-pager", "diff", "--no-textconv", "--no-ext-diff", "--no-index", "--", "/dev/null", path)

    private fun isProbe(command: List<String>) = command == listOf("git", "rev-parse", "--is-inside-work-tree")

    @Test fun mergesUnstagedStagedAndUntrackedWithReadOnlyCommandsAndBoundedCaps() = runBlocking {
        val unstagedDiff = "diff --git a/A.kt b/A.kt\n@@ -1 +1 @@\n-a\n+b\n"
        val stagedDiff = "diff --git a/B.kt b/B.kt\n@@ -1 +1 @@\n-c\n+d\n"
        val fake = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged -> ExecResult(0, unstagedDiff)
                command == staged -> ExecResult(0, stagedDiff)
                command == listUntracked -> ExecResult(0, "new.txt\n")
                command == untracked("new.txt") -> ExecResult(1, "diff --git a/dev/null b/new.txt\n@@ -0,0 +1,1 @@\n+n\n")
                else -> error("Unexpected command $command")
            }
        }
        val result = CodexWorkspaceDiff.collect(fake.executor, "/repo", "turn fallback")
        assertEquals(CodexWorkspaceDiff.GIT_WORKSPACE, result.source)
        assertEquals("", result.warning)
        assertFalse(result.truncated)
        assertEquals(0, result.omittedUntracked)
        assertTrue(result.diff.startsWith(unstagedDiff))
        assertTrue(result.diff.contains(stagedDiff))
        assertTrue(result.diff.contains("diff --git a/dev/null b/new.txt"))
        assertEquals(listOf(
            listOf("git", "rev-parse", "--is-inside-work-tree"),
            unstaged,
            staged,
            listUntracked,
            untracked("new.txt"),
        ), fake.commands())
        assertTrue(fake.calls.all { it.cwd == "/repo" && it.timeoutMs == CodexWorkspaceDiff.COMMAND_TIMEOUT_MS })
        assertEquals(65_536, fake.calls.first { it.command == listUntracked }.outputBytesCap)
        assertTrue(fake.calls.filter { it.command == unstaged || it.command == staged || it.command == untracked("new.txt") }.all { it.outputBytesCap in 1..CodexWorkspaceDiff.BYTE_BUDGET })
        fake.commands().forEach { command ->
            assertFalse(command.contains("write"))
            assertFalse(command.contains("--output"))
            assertFalse(command.contains("add"))
        }
    }

    @Test fun unbornHeadUsesStagedDiffWithoutComparingHead() = runBlocking {
        val stagedDiff = "diff --git a/First.kt b/First.kt\nnew file mode 100644\n@@ -0,0 +1,1 @@\n+first\n"
        val fake = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged -> ExecResult(0, "")
                command == staged -> ExecResult(0, stagedDiff)
                command == listUntracked -> ExecResult(0, "")
                else -> error("Unexpected command $command")
            }
        }
        val result = CodexWorkspaceDiff.collect(fake.executor, "/unborn", "")
        assertEquals(CodexWorkspaceDiff.GIT_WORKSPACE, result.source)
        assertEquals(stagedDiff, result.diff)
        assertFalse(result.truncated)
        assertTrue(fake.commands().none { it.any { part -> part == "HEAD" } })
    }

    @Test fun unicodeUntrackedPathIsPassedVerbatimAndNoIndexExitOneIsSuccess() = runBlocking {
        val path = "文档/ünïcode file.kt"
        val diff = "diff --git a/dev/null b/$path\n@@ -0,0 +1,1 @@\n+内容\n"
        val fake = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged || command == staged -> ExecResult(0, "")
                command == listUntracked -> ExecResult(0, "$path\n调研.txt\n")
                command == untracked(path) -> ExecResult(1, diff)
                command == untracked("调研.txt") -> ExecResult(1, "diff --git a/dev/null b/调研.txt\n@@ -0,0 +1,1 @@\n+数据\n")
                else -> error("Unexpected command $command")
            }
        }
        val result = CodexWorkspaceDiff.collect(fake.executor, "/repo", "")
        assertEquals(CodexWorkspaceDiff.GIT_WORKSPACE, result.source)
        assertTrue(result.diff.contains(diff))
        assertTrue(result.diff.contains("调研.txt"))
        assertTrue(fake.commands().contains(untracked(path)))
        assertTrue(fake.commands().contains(untracked("调研.txt")))
        assertFalse(result.truncated)
        assertFalse(result.diff.contains('\uFFFD'))
    }

    @Test fun untrackedNoIndexZeroIsAcceptedAndRealFailureThrows() = runBlocking {
        val zero = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged || command == staged -> ExecResult(0, "")
                command == listUntracked -> ExecResult(0, "empty.txt\n")
                command == untracked("empty.txt") -> ExecResult(0, "")
                else -> error("Unexpected command $command")
            }
        }
        val emptyResult = CodexWorkspaceDiff.collect(zero.executor, "/repo", "")
        assertEquals("", emptyResult.diff)
        assertEquals(CodexWorkspaceDiff.GIT_WORKSPACE, emptyResult.source)
        assertFalse(emptyResult.truncated)
        val failedUntracked = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged || command == staged -> ExecResult(0, "")
                command == listUntracked -> ExecResult(0, "bad.txt\n")
                command == untracked("bad.txt") -> ExecResult(2, "", "fatal: bad")
                else -> error("Unexpected command $command")
            }
        }
        try {
            CodexWorkspaceDiff.collect(failedUntracked.executor, "/repo", "")
            fail("Expected real failure")
        } catch (failure: IOException) {
            assertTrue(failure.message!!.contains("2"))
        }
        val failedUnstaged = Fake { command, _, _ ->
            if (isProbe(command)) ExecResult(0, "true\n") else ExecResult(128, "", "fatal: index")
        }
        try {
            CodexWorkspaceDiff.collect(failedUnstaged.executor, "/repo", "")
            fail("Expected git failure")
        } catch (failure: IOException) {
            assertTrue(failure.message!!.contains("128"))
        }
    }

    @Test fun nonGitDirectoryFallsBackToTurnDiffOrEmptyResult() = runBlocking {
        val fallbackFake = Fake { command, _, _ -> if (isProbe(command)) ExecResult(128, "", "fatal: not a git repository") else error("Unexpected command $command") }
        val fallback = CodexWorkspaceDiff.collect(fallbackFake.executor, "/plain", "--- a\n+++ b\n@@ -1 +1 @@\n-a\n+b\n")
        assertEquals(CodexWorkspaceDiff.TURN_DIFF_FALLBACK, fallback.source)
        assertEquals("--- a\n+++ b\n@@ -1 +1 @@\n-a\n+b\n", fallback.diff)
        assertFalse(fallback.truncated)
        assertEquals("", fallback.warning)
        assertEquals(1, fallbackFake.calls.size)
        val falseFake = Fake { command, _, _ -> if (isProbe(command)) ExecResult(0, "false\n") else error("Unexpected command $command") }
        val empty = CodexWorkspaceDiff.collect(falseFake.executor, "/plain", "")
        assertEquals(CodexWorkspaceDiff.EMPTY_NON_GIT, empty.source)
        assertEquals("", empty.diff)
        assertFalse(empty.truncated)
        assertEquals(0, empty.omittedUntracked)
        val blankFallback = CodexWorkspaceDiff.collect(falseFake.executor, "/plain", " \n")
        assertEquals(CodexWorkspaceDiff.EMPTY_NON_GIT, blankFallback.source)
        assertEquals("", blankFallback.diff)
    }

    @Test fun byteBudgetCutsAtUtf8BoundaryAndStopsLaterCollection() = runBlocking {
        val oversized = "diff --git a/Big.kt b/Big.kt\n" + "中".repeat(180_000)
        val fake = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged -> ExecResult(0, oversized)
                else -> error("Collection continued after budget exhaustion: $command")
            }
        }
        val result = CodexWorkspaceDiff.collect(fake.executor, "/repo", "")
        assertTrue(result.truncated)
        assertTrue(result.diff.toByteArray(Charsets.UTF_8).size <= CodexWorkspaceDiff.BYTE_BUDGET)
        assertFalse(result.diff.contains('\uFFFD'))
        assertTrue(result.diff.all { it == '中' || it == '\n' || it == 'd' || it == 'i' || it == 'f' || it == ' ' || it == '-' || it == 'g' || it == 't' || it == 'a' || it == '/' || it == 'b' || it == '.' || it == 'B' || it == 'k' || it == '@' })
        assertEquals(listOf(listOf("git", "rev-parse", "--is-inside-work-tree"), unstaged), fake.commands())
    }

    @Test fun untrackedCollectionIsCappedAtSixtyFourFiles() = runBlocking {
        val paths = (1..70).map { "file-$it.txt" }
        val fake = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged || command == staged -> ExecResult(0, "")
                command == listUntracked -> ExecResult(0, paths.joinToString("\n") + "\n")
                command.contains("--no-index") -> {
                    val path = command.last()
                    assertEquals(1, command.count { it == "--" })
                    ExecResult(1, "diff --git a/dev/null b/$path\n@@ -0,0 +1,1 @@\n+x\n")
                }
                else -> error("Unexpected command $command")
            }
        }
        val result = CodexWorkspaceDiff.collect(fake.executor, "/repo", "")
        assertEquals(CodexWorkspaceDiff.GIT_WORKSPACE, result.source)
        assertTrue(result.truncated)
        assertEquals(6, result.omittedUntracked)
        assertEquals(64, fake.commands().count { it.contains("--no-index") })
        assertTrue(result.diff.contains("file-64.txt"))
        assertFalse(result.diff.contains("file-65.txt"))
        val exact = Fake { command, _, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged || command == staged -> ExecResult(0, "")
                command == listUntracked -> ExecResult(0, paths.take(64).joinToString("\n") + "\n")
                command.contains("--no-index") -> ExecResult(1, "diff --git a/dev/null b/${command.last()}\n@@ -0,0 +1,2 @@\n+x\n+y\n")
                else -> error("Unexpected command $command")
            }
        }
        val exactResult = CodexWorkspaceDiff.collect(exact.executor, "/repo", "")
        assertFalse(exactResult.truncated)
        assertEquals(0, exactResult.omittedUntracked)
        assertEquals(64, exact.commands().count { it.contains("--no-index") })
    }

    @Test fun remainingBudgetStopsUntrackedFilesAndReportsOmissionsAndWarnings() = runBlocking {
        val fake = Fake { command, cap, _ ->
            when {
                isProbe(command) -> ExecResult(0, "true\n")
                command == unstaged -> ExecResult(0, "x".repeat(100))
                command == staged -> ExecResult(0, "", "warning: staged warning\n")
                command == listUntracked -> ExecResult(0, "a.txt\nb.txt\nc.txt\n")
                command.contains("--no-index") -> ExecResult(1, "t".repeat(cap), "")
                else -> error("Unexpected command $command")
            }
        }
        val result = CodexWorkspaceDiff.collect(fake.executor, "/repo", "")
        assertTrue(result.truncated)
        assertTrue(result.warning.contains("warning: staged warning"))
        assertEquals(CodexWorkspaceDiff.BYTE_BUDGET, result.diff.toByteArray(Charsets.UTF_8).size)
        assertEquals(2, result.omittedUntracked)
        assertEquals(1, fake.commands().count { it.contains("--no-index") })
    }
}
