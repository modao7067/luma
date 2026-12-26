package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.i18n.tr
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import java.io.IOException

object CodexWorkspaceDiff {
    data class ExecResult(val exitCode: Int, val stdout: String = "", val stderr: String = "")

    data class WorkspaceDiffResult(
        val diff: String,
        val source: String,
        val truncated: Boolean = false,
        val warning: String = "",
        val omittedUntracked: Int = 0,
    )

    const val BYTE_BUDGET = 524_288
    const val COMMAND_TIMEOUT_MS = 15_000
    const val MAX_UNTRACKED_FILES = 64
    const val UNTRACKED_LIST_BYTES = 65_536
    const val GIT_WORKSPACE = "git_workspace"
    const val TURN_DIFF_FALLBACK = "turn_diff_fallback"
    const val EMPTY_NON_GIT = "empty_non_git"
    private const val PROBE_BYTES = 4_096
    private val PROBE_COMMAND = listOf("git", "rev-parse", "--is-inside-work-tree")
    private val UNSTAGED_COMMAND = listOf("git", "--no-pager", "diff", "--no-textconv", "--no-ext-diff", "--submodule=short", "--ignore-submodules=dirty")
    private val STAGED_COMMAND = listOf("git", "--no-pager", "diff", "--cached", "--no-textconv", "--no-ext-diff", "--submodule=short", "--ignore-submodules=dirty")
    private val UNTRACKED_LIST_COMMAND = listOf("git", "-c", "core.quotePath=false", "ls-files", "--others", "--exclude-standard")

    suspend fun collect(
        executor: suspend (command: List<String>, cwd: String, outputBytesCap: Int, timeoutMs: Int) -> ExecResult,
        cwd: String,
        fallbackTurnDiff: String = "",
        byteBudget: Int = BYTE_BUDGET,
        timeoutMs: Int = COMMAND_TIMEOUT_MS,
        maxUntracked: Int = MAX_UNTRACKED_FILES,
    ): WorkspaceDiffResult {
        val probe = executor(PROBE_COMMAND, cwd, PROBE_BYTES, timeoutMs)
        if (probe.exitCode != 0 || probe.stdout.trim() != "true") {
            return if (fallbackTurnDiff.isNotBlank()) {
                WorkspaceDiffResult(fallbackTurnDiff, TURN_DIFF_FALLBACK)
            } else {
                WorkspaceDiffResult("", EMPTY_NON_GIT)
            }
        }
        val warnings = mutableListOf<String>()
        val builder = StringBuilder()
        var remaining = byteBudget.coerceAtLeast(0)
        var truncated = false
        var omittedUntracked = 0
        fun addWarning(stderr: String) {
            val clean = stderr.trim()
            if (clean.isNotEmpty() && clean !in warnings) warnings += clean
        }
        suspend fun collectDiff(command: List<String>) {
            if (remaining <= 0) {
                truncated = true
                return
            }
            val cap = remaining
            val result = executor(command, cwd, cap, timeoutMs)
            if (result.exitCode != 0) throw IOException(tr("git 命令退出码 ${result.exitCode}", "git command exited with ${result.exitCode}") + result.stderr.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty())
            addWarning(result.stderr)
            val output = result.stdout
            if (output.isNotBlank()) {
                if (output.toByteArray(Charsets.UTF_8).size >= cap) truncated = true
                val (left, cut) = appendWithinBudget(builder, output, remaining)
                remaining = left
                if (cut) truncated = true
            }
            if (remaining <= 0) truncated = true
        }
        collectDiff(UNSTAGED_COMMAND)
        collectDiff(STAGED_COMMAND)
        if (remaining <= 0) {
            truncated = true
        } else {
            val listed = executor(UNTRACKED_LIST_COMMAND, cwd, UNTRACKED_LIST_BYTES, timeoutMs)
            if (listed.exitCode != 0) throw IOException(tr("git 命令退出码 ${listed.exitCode}", "git command exited with ${listed.exitCode}") + listed.stderr.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty())
            addWarning(listed.stderr)
            if (listed.stdout.toByteArray(Charsets.UTF_8).size >= UNTRACKED_LIST_BYTES) truncated = true
            val paths = listed.stdout.split('\n').map { it.removeSuffix("\r") }.filter { it.isNotEmpty() }
            val selected = paths.take(maxUntracked.coerceAtLeast(0))
            if (paths.size > selected.size) {
                truncated = true
                omittedUntracked += paths.size - selected.size
            }
            for ((index, path) in selected.withIndex()) {
                if (remaining <= 0) {
                    truncated = true
                    omittedUntracked += selected.size - index
                    break
                }
                val cap = remaining
                val result = executor(listOf("git", "--no-pager", "diff", "--no-textconv", "--no-ext-diff", "--no-index", "--", "/dev/null", path), cwd, cap, timeoutMs)
                if (result.exitCode != 0 && result.exitCode != 1) throw IOException(tr("git 命令退出码 ${result.exitCode}", "git command exited with ${result.exitCode}") + result.stderr.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty())
                addWarning(result.stderr)
                val output = result.stdout
                if (output.isNotBlank()) {
                    if (output.toByteArray(Charsets.UTF_8).size >= cap) truncated = true
                    val (left, cut) = appendWithinBudget(builder, output, remaining)
                    remaining = left
                    if (cut) truncated = true
                }
                if (remaining <= 0) {
                    truncated = true
                    if (index + 1 < selected.size) omittedUntracked += selected.size - index - 1
                    break
                }
            }
        }
        return WorkspaceDiffResult(
            diff = builder.toString(),
            source = GIT_WORKSPACE,
            truncated = truncated,
            warning = warnings.joinToString("\n"),
            omittedUntracked = omittedUntracked,
        )
    }

    suspend fun collect(rpc: CodexRpc, cwd: String, fallbackTurnDiff: String = ""): WorkspaceDiffResult =
        collect(rpcExecutor(rpc), cwd, fallbackTurnDiff)

    fun rpcExecutor(rpc: CodexRpc): suspend (command: List<String>, cwd: String, outputBytesCap: Int, timeoutMs: Int) -> ExecResult = { command, cwd, outputBytesCap, timeoutMs ->
        val params = obj("command" to JSONArray(command), "cwd" to cwd, "outputBytesCap" to outputBytesCap, "timeoutMs" to timeoutMs)
        try {
            val result = withTimeout(timeoutMs.toLong()) { rpc.request("command/exec", params) }
            ExecResult(result.optInt("exitCode"), result.optString("stdout"), result.optString("stderr"))
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ExecResult(124, "", tr("Git 命令执行超时", "Git command timed out"))
        }
    }

    private fun appendWithinBudget(builder: StringBuilder, text: String, remaining: Int): Pair<Int, Boolean> {
        if (text.isEmpty() || remaining <= 0) return remaining to false
        val prefix = if (builder.isNotEmpty() && !builder.endsWith("\n")) "\n" else ""
        val suffix = if (!text.endsWith("\n")) "\n" else ""
        val candidate = prefix + text + suffix
        val bytes = candidate.toByteArray(Charsets.UTF_8)
        if (bytes.size <= remaining) {
            builder.append(candidate)
            return (remaining - bytes.size) to false
        }
        val cut = utf8PrefixLength(bytes, remaining)
        builder.append(String(bytes, 0, cut, Charsets.UTF_8))
        return 0 to true
    }

    private fun utf8PrefixLength(bytes: ByteArray, limit: Int): Int {
        if (limit >= bytes.size) return bytes.size
        var end = limit.coerceAtLeast(0)
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return end
    }
}

typealias ExecResult = CodexWorkspaceDiff.ExecResult
typealias WorkspaceDiffResult = CodexWorkspaceDiff.WorkspaceDiffResult
typealias WorkspaceDiffExecutor = suspend (command: List<String>, cwd: String, outputBytesCap: Int, timeoutMs: Int) -> ExecResult
