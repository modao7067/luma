package io.github.modao7067.luma.gui.agent

data class ProtocolDiagnosticEvent(
    val session: String,
    val protocol: String,
    val module: String,
    val event: String,
    val site: String,
    val phase: String = "",
    val trace: String = "",
    val span: String = "",
    val attempt: Int = 0,
    val durationMs: Long = -1L,
    val result: String = "",
    val errorType: String = "",
    val httpStatus: Int = -1,
    val bytes: Long = -1L,
    val tool: String = "",
    val decision: String = "",
    val revision: String = "",
    val source: String = "live",
)

typealias ProtocolDiagnosticSink = (ProtocolDiagnosticEvent) -> Unit

internal fun diagnosticToolCategory(value: String): String = when (value.trim().lowercase(java.util.Locale.ROOT)) {
    "bash", "shell" -> "Bash"
    "command", "commandexecution", "command_execution" -> "CommandExecution"
    "read", "readfile", "read_file" -> "Read"
    "write", "writefile", "write_file" -> "Write"
    "edit" -> "Edit"
    "multiedit", "multi_edit" -> "MultiEdit"
    "glob" -> "Glob"
    "grep", "search" -> "Grep"
    "webfetch", "web_fetch", "fetch" -> "WebFetch"
    "websearch", "web_search" -> "WebSearch"
    "task", "subagent" -> "Task"
    "todowrite", "todo_write" -> "TodoWrite"
    "applypatch", "apply_patch", "patch" -> "ApplyPatch"
    "filechange", "file_change" -> "FileChange"
    "imageview", "image_view" -> "ImageView"
    "imagegeneration", "image_generation" -> "ImageGeneration"
    "notebookedit", "notebook_edit" -> "NotebookEdit"
    "askuserquestion", "ask_user_question" -> "AskUserQuestion"
    "listdir", "list_dir", "listfiles" -> "ListDir"
    else -> "other"
}

internal fun diagnosticErrorType(failure: Throwable): String = when (failure) {
    is java.net.SocketTimeoutException -> "ETIMEDOUT"
    is java.io.IOException -> "IOException"
    else -> failure.javaClass.simpleName.replace(Regex("[^A-Za-z0-9_]"), "").take(80).ifBlank { "IOException" }
}

internal fun codexDiagnosticOperation(method: String): String = when (method) {
    "initialize", "initialized" -> "initialize"
    "thread/start", "thread/resume", "thread/read", "thread/list" -> "sessions.connect"
    "turn/start", "turn/steer", "thread/queue/add", "thread/queue/start" -> "sessions.action.send"
    "turn/interrupt" -> "sessions.action.cancel"
    "command/exec" -> "command.exec"
    "thread/compact/start" -> "sessions.compact"
    "thread/settings/update" -> "sessions.settings.update"
    else -> "other"
}

internal fun openCodeDiagnosticOperation(path: String): String = when {
    path == "/api/info" -> "info"
    path == "/api/event" -> "events.subscribe"
    path.startsWith("/api/model") -> "models.list"
    path.startsWith("/api/agent") -> "agents.list"
    path.startsWith("/api/skill") -> "skills.list"
    path.startsWith("/api/mcp") -> "mcp.list"
    path.endsWith("/prompt") -> "sessions.action.send"
    path.contains("/permission/") -> "sessions.action.answer"
    path.contains("/form/") -> "sessions.action.answer"
    path.endsWith("/permission") -> "permissions.list"
    path.endsWith("/message") || path.contains("/message?") -> "sessions.snapshot"
    path.contains("/message/") -> "sessions.snapshot"
    path.endsWith("/diff") -> "sessions.diff"
    path.endsWith("/compact") -> "sessions.compact"
    path.contains("/inbox/") -> "sessions.queue.update"
    path.endsWith("/agent") -> "sessions.agent.update"
    path.startsWith("/api/session") -> "sessions.connect"
    else -> "other"
}
