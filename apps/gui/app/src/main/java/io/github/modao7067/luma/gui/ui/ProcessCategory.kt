package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.tr

import io.github.modao7067.luma.gui.session.ConversationFileEdit
import io.github.modao7067.luma.gui.session.ConversationItem
import java.io.File
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal enum class ProcessCategory(private val zh: String, private val en: String) {
    Terminal("终端", "Terminal"), Edit("编辑", "Edit"), Read("读取", "Read"), Search("搜索", "Search"), WebSearch("网页搜索", "Web search"), Browse("浏览", "Browse"), Image("图片", "Image"), Tool("工具", "Tool"),
    ;
    val caption: String get() = tr(zh, en)
}

private val piToolCategories = mapOf(
    "bash" to ProcessCategory.Terminal, "powershell" to ProcessCategory.Terminal,
    "edit" to ProcessCategory.Edit, "write" to ProcessCategory.Edit,
    "read" to ProcessCategory.Read, "ls" to ProcessCategory.Read,
    "grep" to ProcessCategory.Search, "find" to ProcessCategory.Search,
)
private val openCodeToolCategories = mapOf(
    "shell" to ProcessCategory.Terminal,
    "edit" to ProcessCategory.Edit, "write" to ProcessCategory.Edit, "patch" to ProcessCategory.Edit,
    "read" to ProcessCategory.Read,
    "grep" to ProcessCategory.Search, "glob" to ProcessCategory.Search, "websearch" to ProcessCategory.WebSearch,
    "webfetch" to ProcessCategory.Browse,
    "experimental_image_generate" to ProcessCategory.Image,
    "generate_image" to ProcessCategory.Image,
    "generate_video" to ProcessCategory.Image,
)
private val claudeToolCategories = mapOf(
    "Bash" to ProcessCategory.Terminal, "PowerShell" to ProcessCategory.Terminal,
    "Read" to ProcessCategory.Read,
    "Write" to ProcessCategory.Edit, "Edit" to ProcessCategory.Edit, "MultiEdit" to ProcessCategory.Edit,
    "NotebookEdit" to ProcessCategory.Edit,
    "Glob" to ProcessCategory.Search, "Grep" to ProcessCategory.Search, "WebSearch" to ProcessCategory.WebSearch,
    "WebFetch" to ProcessCategory.Browse,
)
private val antigravityToolCategories = mapOf(
    "run_command" to ProcessCategory.Terminal,
    "send_command_input" to ProcessCategory.Terminal,
    "read_file" to ProcessCategory.Read,
    "view_file" to ProcessCategory.Read,
    "list_dir" to ProcessCategory.Read,
    "edit_file" to ProcessCategory.Edit,
    "write_file" to ProcessCategory.Edit,
    "grep_search" to ProcessCategory.Search,
    "find_by_name" to ProcessCategory.Search,
    "search_web" to ProcessCategory.WebSearch,
    "read_url_content" to ProcessCategory.Browse,
)
private val kimiToolCategories = mapOf(
    "Bash" to ProcessCategory.Terminal, "Shell" to ProcessCategory.Terminal,
    "Read" to ProcessCategory.Read, "ListDir" to ProcessCategory.Read,
    "Write" to ProcessCategory.Edit, "Edit" to ProcessCategory.Edit, "MultiEdit" to ProcessCategory.Edit, "NotebookEdit" to ProcessCategory.Edit,
    "Glob" to ProcessCategory.Search, "Grep" to ProcessCategory.Search, "WebSearch" to ProcessCategory.WebSearch,
    "WebFetch" to ProcessCategory.Browse,
)
private val deepSeekToolCategories = mapOf(
    "apply_patch" to ProcessCategory.Edit,
    "bash" to ProcessCategory.Terminal, "pwsh" to ProcessCategory.Terminal, "shell" to ProcessCategory.Terminal, "run_code" to ProcessCategory.Terminal,
    "read" to ProcessCategory.Read, "ls" to ProcessCategory.Read, "list_dir" to ProcessCategory.Read,
    "edit" to ProcessCategory.Edit, "write" to ProcessCategory.Edit, "patch" to ProcessCategory.Edit, "multi_edit" to ProcessCategory.Edit,
    "grep" to ProcessCategory.Search, "glob" to ProcessCategory.Search, "find" to ProcessCategory.Search,
    "web_search" to ProcessCategory.WebSearch,
    "web_fetch" to ProcessCategory.Browse,
)
private val grokToolCategories = mapOf(
    "bash" to ProcessCategory.Terminal, "shell" to ProcessCategory.Terminal, "run_command" to ProcessCategory.Terminal,
    "Bash" to ProcessCategory.Terminal, "Shell" to ProcessCategory.Terminal,
    "read" to ProcessCategory.Read, "read_file" to ProcessCategory.Read, "Read" to ProcessCategory.Read, "ls" to ProcessCategory.Read, "list_dir" to ProcessCategory.Read,
    "edit" to ProcessCategory.Edit, "edit_file" to ProcessCategory.Edit, "write" to ProcessCategory.Edit, "write_file" to ProcessCategory.Edit,
    "Edit" to ProcessCategory.Edit, "Write" to ProcessCategory.Edit, "MultiEdit" to ProcessCategory.Edit,
    "grep" to ProcessCategory.Search, "glob" to ProcessCategory.Search, "search" to ProcessCategory.Search, "Grep" to ProcessCategory.Search, "Glob" to ProcessCategory.Search,
    "web_search" to ProcessCategory.WebSearch, "WebSearch" to ProcessCategory.WebSearch,
    "web_fetch" to ProcessCategory.Browse, "WebFetch" to ProcessCategory.Browse,
    "image_gen" to ProcessCategory.Image, "image_edit" to ProcessCategory.Image,
    "video_gen" to ProcessCategory.Image, "image_to_video" to ProcessCategory.Image, "reference_to_video" to ProcessCategory.Image,
    "ImageGen" to ProcessCategory.Image, "ImageEdit" to ProcessCategory.Image,
    "VideoGen" to ProcessCategory.Image, "ImageToVideo" to ProcessCategory.Image, "ReferenceToVideo" to ProcessCategory.Image,
)
private val codeBuddyToolCategories = mapOf(
    "Bash" to ProcessCategory.Terminal, "Shell" to ProcessCategory.Terminal, "Terminal" to ProcessCategory.Terminal,
    "Read" to ProcessCategory.Read, "ListDir" to ProcessCategory.Read,
    "Write" to ProcessCategory.Edit, "Edit" to ProcessCategory.Edit, "MultiEdit" to ProcessCategory.Edit, "NotebookEdit" to ProcessCategory.Edit,
    "Glob" to ProcessCategory.Search, "Grep" to ProcessCategory.Search, "WebSearch" to ProcessCategory.WebSearch,
    "WebFetch" to ProcessCategory.Browse,
)
private val qoderToolCategories = mapOf(
    "Bash" to ProcessCategory.Terminal, "Shell" to ProcessCategory.Terminal, "bash" to ProcessCategory.Terminal, "shell" to ProcessCategory.Terminal, "run_command" to ProcessCategory.Terminal,
    "Read" to ProcessCategory.Read, "read" to ProcessCategory.Read, "read_file" to ProcessCategory.Read, "list_dir" to ProcessCategory.Read,
    "Write" to ProcessCategory.Edit, "Edit" to ProcessCategory.Edit, "MultiEdit" to ProcessCategory.Edit,
    "write" to ProcessCategory.Edit, "edit" to ProcessCategory.Edit, "edit_file" to ProcessCategory.Edit, "write_file" to ProcessCategory.Edit,
    "Glob" to ProcessCategory.Search, "Grep" to ProcessCategory.Search, "glob" to ProcessCategory.Search, "grep" to ProcessCategory.Search, "search" to ProcessCategory.Search,
    "WebSearch" to ProcessCategory.WebSearch, "web_search" to ProcessCategory.WebSearch,
    "WebFetch" to ProcessCategory.Browse, "web_fetch" to ProcessCategory.Browse,
)
private val antigravitySwarmTools = setOf("swarm", "post_message", "read_board", "swarm_wait")

internal fun JSONObject.safeTrimmedString(key: String): String {
    val value = opt(key)
    return if (value == null || value == JSONObject.NULL) "" else value.toString().trim()
}

private fun antigravitySwarmContext(item: ConversationItem): String? {
    if (item.input.isBlank()) return null
    val obj = runCatching { JSONObject(item.input) }.getOrNull() ?: return null
    return when (item.toolName) {
        "swarm" -> when (val action = obj.safeTrimmedString("action")) {
            "add" -> {
                val name = obj.safeTrimmedString("name")
                val tasksCount = obj.optJSONArray("tasks")?.length() ?: 0
                val n = obj.optInt("n", 0)
                val count = if (tasksCount > 0) tasksCount else if (n > 1) n else 0
                when {
                    count > 0 && name.isNotEmpty() -> tr("添加 $name ×$count", "Add $name ×$count")
                    count > 0 -> tr("添加 $count 个成员", "Add $count workers")
                    name.isNotEmpty() -> tr("添加 $name", "Add $name")
                    else -> tr("添加成员", "Add worker")
                }
            }
            "status" -> tr("查看状态", "Status")
            "models" -> tr("模型列表", "Models")
            "model" -> {
                val name = obj.safeTrimmedString("name")
                val model = obj.safeTrimmedString("model")
                val suffix = listOfNotNull(name.takeIf { it.isNotEmpty() }, model.takeIf { it.isNotEmpty() }).joinToString(" · ")
                if (suffix.isEmpty()) tr("切换模型", "Switch model") else tr("切换模型 · $suffix", "Switch model · $suffix")
            }
            "kill" -> {
                val name = obj.safeTrimmedString("name")
                if (name.isEmpty()) tr("结束成员", "Kill worker") else tr("结束 $name", "Kill $name")
            }
            "title" -> {
                val title = obj.safeTrimmedString("title")
                if (title.isEmpty()) tr("设置标题", "Set title") else tr("标题 · $title", "Title · $title")
            }
            else -> action.takeIf { it.isNotEmpty() }
        }
        "post_message" -> {
            val singleLine = obj.safeTrimmedString("text").replace(Regex("\\s+"), " ").trim()
            when {
                singleLine.isEmpty() -> null
                singleLine.length > 48 -> safeUtf16Prefix(singleLine, 48).trimEnd() + "…"
                else -> singleLine
            }
        }
        "read_board" -> when {
            obj.optBoolean("status", false) -> tr("成员状态", "Roster status")
            else -> {
                val seqs = obj.optJSONArray("seqs")
                if (seqs != null && seqs.length() > 0) {
                    (0 until seqs.length()).mapNotNull { i -> seqs.optInt(i, -1).takeIf { it >= 0 }?.let { "#$it" } }
                        .joinToString(", ").takeIf { it.isNotEmpty() }
                } else if (obj.has("since")) {
                    "since #${obj.optInt("since")}"
                } else null
            }
        }
        "swarm_wait" -> if (obj.has("since")) {
            val base = "since #${obj.optInt("since")}"
            if (obj.has("mentions_only") && !obj.optBoolean("mentions_only")) {
                tr("$base · 全部消息", "$base · all messages")
            } else base
        } else null
        else -> null
    }
}

internal fun processCategory(item: ConversationItem, cli: String = "Codex"): ProcessCategory = when (item.kind) {
    "commandExecution" -> processCommandCategory(item)
    "fileChange" -> ProcessCategory.Edit
    "webSearch" -> ProcessCategory.WebSearch
    "imageView", "imageGeneration" -> ProcessCategory.Image
    "mcpToolCall" -> ProcessCategory.Tool
    "tool" -> when {
        item.toolKind.isNotEmpty() -> when (item.toolKind) {
            "execute" -> ProcessCategory.Terminal
            "edit", "delete", "move" -> ProcessCategory.Edit
            "read" -> ProcessCategory.Read
            "search" -> nativeToolCategory(item, cli)?.takeIf { it == ProcessCategory.WebSearch } ?: ProcessCategory.Search
            "fetch" -> ProcessCategory.Browse
            "image_gen", "image_edit", "video_gen", "image_to_video", "reference_to_video" -> ProcessCategory.Image
            else -> nativeToolCategory(item, cli)?.takeIf { it == ProcessCategory.Image } ?: ProcessCategory.Tool
        }
        else -> nativeToolCategory(item, cli) ?: ProcessCategory.Tool
    }
    else -> ProcessCategory.Tool
}

private fun nativeToolCategory(item: ConversationItem, cli: String): ProcessCategory? = when (cli) {
    "pi" -> piToolCategories[item.toolName]
    "OpenCode" -> openCodeToolCategories[item.toolName]
    "Claude Code" -> claudeToolCategories[item.toolName]
    "Antigravity" -> antigravityToolCategories[item.toolName]
    "Kimi Code" -> kimiToolCategories[item.toolName]
    "DeepSeek Harness" -> deepSeekToolCategories[item.toolName]
    "Grok Build" -> grokToolCategories[item.toolName]
    "CodeBuddy Code" -> codeBuddyToolCategories[item.toolName]
    "Qoder CLI" -> qoderToolCategories[item.toolName]
    else -> null
}

internal val processInvocationKinds = setOf(
    "tool", "commandExecution", "fileChange", "webSearch", "imageView", "imageGeneration",
    "mcpToolCall", "dynamicToolCall", "collabAgentToolCall",
)

internal fun processToolInvocations(entries: List<ConversationItem>): List<ConversationItem> {
    val calls = linkedMapOf<Triple<String, String, Int>, ConversationItem>()
    entries.forEachIndexed { index, item ->
        if (item.role != "tool" || item.kind !in processInvocationKinds) return@forEachIndexed
        calls[Triple(item.turnId, item.id, if (item.id.isBlank()) index else -1)] = item
    }
    return calls.values.toList()
}

internal fun processToolName(item: ConversationItem): String = item.toolName.takeIf { it.isNotBlank() }
    ?: when (item.kind) {
        "commandExecution" -> "shell"
        "tool" -> item.toolKind.ifBlank { tr("工具调用", "Tool call") }
        else -> item.kind.ifBlank { tr("工具事件", "Tool event") }
    }

private val agySystemActionDirectiveRegex = Regex(
    "(?m)^[ \\t]*YOU MUST TAKE ONE OF THE FOLLOWING TWO ACTIONS:[\\s\\S]*?(?:Never mix two or more languages in the same response\\.?|\\z)",
)
private val agyBgMetaLineRegex = Regex(
    "^(?:(?:Created|Completed|Updated) At:\\s+\\d{4}-\\d{2}-\\d{2}T\\S+|Task Description:\\s+.*|Tool is running as a background task with task id:\\s*\\S+.*|Task logs are available at:\\s*file://\\S+.*)$",
)
private val agyLeadTimestampLineRegex = Regex(
    "^(?:Created|Completed|Updated) At:\\s+\\d{4}-\\d{2}-\\d{2}T\\S+$",
)
private val agyCommandWrapperHeaderRegex = Regex(
    "^Command exited with code\\s+(-?\\d+)\\.?\\s*\\n+Command output:\\s*\\n?",
)

internal fun sanitizeProcessToolDetail(detail: String): String {
    if (detail.isBlank()) return ""
    val normalized = detail.replace("\r\n", "\n").replace("\r", "\n")
    val hasBgWrapper = normalized.contains("Tool is running as a background task with task id:") ||
        normalized.contains("Task logs are available at: file://") ||
        normalized.contains("YOU MUST TAKE ONE OF THE FOLLOWING TWO ACTIONS:")
    var cleaned = if (hasBgWrapper) {
        val withoutDirective = agySystemActionDirectiveRegex.replace(normalized, "")
        withoutDirective.lines()
            .filterNot { line -> agyBgMetaLineRegex.matches(line.trim()) }
            .joinToString("\n")
    } else {
        normalized
    }
    val lines = cleaned.lines()
    var leadIdx = 0
    while (leadIdx < lines.size && (lines[leadIdx].isBlank() || agyLeadTimestampLineRegex.matches(lines[leadIdx].trim()))) {
        leadIdx++
    }
    if (leadIdx > 0 && leadIdx < lines.size && agyCommandWrapperHeaderRegex.containsMatchIn(lines.drop(leadIdx).joinToString("\n"))) {
        cleaned = lines.drop(leadIdx).joinToString("\n")
    }
    agyCommandWrapperHeaderRegex.find(cleaned)?.let { match ->
        val exitCode = match.groupValues[1]
        val rest = cleaned.substring(match.range.last + 1)
        cleaned = if (exitCode == "0") rest else "$rest\n[exit $exitCode]".trimStart('\n')
    }
    return if (cleaned.isBlank()) "" else cleaned.trimEnd()
}

internal fun processLiveExcerpt(detail: String, maxChars: Int = 480): String {
    val sanitized = sanitizeProcessToolDetail(detail)
    if (sanitized.isEmpty()) return ""
    val kept = ArrayDeque<String>()
    var length = 0
    for (line in sanitized.lines().asReversed()) {
        if (length >= maxChars) break
        val clean = line.trimEnd()
        if (clean.isBlank()) continue
        kept.addFirst(clean)
        length += clean.length + 1
    }
    val text = kept.joinToString("\n")
    if (text.length <= maxChars) return text
    val step = if (maxChars >= 256) 64 else 1
    val rawStart = (text.length - maxChars).coerceAtLeast(0)
    val quantizedStart = if (step > 1) ((rawStart + step - 1) / step) * step else rawStart
    val sliceStart = safeUtf16SliceStart(text, quantizedStart.coerceIn(rawStart, text.length))
    return "…" + text.substring(sliceStart).trimStart()
}

internal fun processEntryLabel(item: ConversationItem, cli: String): String = when {
    item.kind == "commandExecution" -> when (processCommandCategory(item)) {
        ProcessCategory.Read -> "read"
        ProcessCategory.Search -> "search"
        else -> processToolName(item)
    }
    item.toolName.isNotBlank() -> item.toolName
    item.kind == "reasoning" -> "thought"
    item.kind == "subAgentActivity" -> "Subagent activity"
    item.kind == "compaction" -> "Compaction"
    item.kind == "tool" && item.toolKind.isBlank() -> "Tool call"
    item.kind.isBlank() && cli == "OpenCode" && item.outcome == "failed" -> "Error"
    item.kind.isBlank() -> "Tool event"
    else -> processToolName(item)
}

private data class ShellCommandPresentation(val shell: String, val script: String)

private fun shellWord(command: String, start: Int): Pair<String, Int>? {
    var at = start
    while (at < command.length && command[at].isWhitespace()) at++
    if (at == command.length) return null
    val word = StringBuilder()
    var quote: Char? = null
    var active = false
    while (at < command.length) {
        val ch = command[at++]
        when {
            quote == '\'' -> if (ch == '\'') quote = null else word.append(ch)
            ch == '\\' -> {
                if (at == command.length) return null
                val next = command[at++]
                if (quote == '"' && next !in "\"\\$`\n") word.append('\\')
                if (next != '\n') word.append(next)
                active = true
            }
            quote == '"' -> if (ch == '"') quote = null else word.append(ch)
            ch == '\'' || ch == '"' -> {
                quote = ch
                active = true
            }
            ch in ";|&<>" -> return null
            ch.isWhitespace() -> if (active) return word.toString() to at
            else -> {
                word.append(ch)
                active = true
            }
        }
    }
    if (quote != null || !active) return null
    return word.toString() to at
}

private fun unwrapShellCommand(command: String): ShellCommandPresentation? {
    if (command.length > LIBRARY_HIGHLIGHT_LIMIT) return null
    val first = shellWord(command, 0) ?: return null
    val shell = first.first.substringAfterLast('/')
    if (shell !in setOf("bash", "zsh", "sh")) return null
    val second = shellWord(command, first.second) ?: return null
    if (second.first !in setOf("-c", "-lc")) return null
    val third = shellWord(command, second.second) ?: return null
    var rest = third.second
    while (rest < command.length && command[rest].isWhitespace()) rest++
    if (rest != command.length) return null
    return ShellCommandPresentation(shell, third.first)
}

private data class TerminalJsonInput(val command: String?)

private val terminalSummaryKeys = listOf("displaySummary", "toolSummary", "description", "summary")
private val explicitToolSummaryKeys = listOf("displaySummary", "toolSummary")
private val terminalCommandKeys = listOf("command", "CommandLine", "cmd")
private val searchPrimaryKeys = listOf("pattern", "Pattern", "Query", "query", "glob", "include")
private val searchScopeKeys = listOf("path", "SearchPath", "SearchDirectory", "directory", "dir")
private val searchInputKeys = searchPrimaryKeys + searchScopeKeys
private val webSearchQueryKeys = listOf("query", "Query", "q")
private val browseUrlKeys = listOf("url", "Url", "URL", "uri")
private val filePathKeys = listOf("file_path", "filePath", "Path", "path", "TargetFile", "DirectoryPath", "AbsolutePath")
private val toolSummaryControlRegex = Regex(
    "\\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][\\s\\S]*?(?:\\u0007|\\u001B\\\\)|[()][ -~]|[78=>])|\\u009B[0-?]*[ -/]*[@-~]|\\u009D[\\s\\S]*?(?:\\u0007|\\u009C)|[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F-\\u009F]",
)
private val toolSummarySpaceRegex = Regex("\\s+")

private fun cleanToolSummary(raw: String): String =
    toolSummarySpaceRegex.replace(toolSummaryControlRegex.replace(raw, ""), " ").trim()

private fun parseToolInputObject(input: String, keyHints: List<String>): JSONObject? {
    if (input.length > LIBRARY_HIGHLIGHT_LIMIT) return null
    val trimmed = input.trim()
    if (trimmed.length < 2 || trimmed.first() != '{' || trimmed.last() != '}') return null
    if (keyHints.none { trimmed.contains("\"$it\"") }) return null
    return runCatching { JSONObject(trimmed) }.getOrNull()
}

private fun toolInputSummary(input: String, keys: List<String>, skipLabel: String = ""): String? {
    val obj = parseToolInputObject(input, keys) ?: return null
    for (key in keys) {
        val value = obj.opt(key)
        if (value is String) {
            val cleaned = cleanToolSummary(value)
            if (cleaned.isNotEmpty() && !cleaned.equals(skipLabel, ignoreCase = true)) return cleaned
        }
    }
    return null
}

private fun toolInputCategoryContext(input: String, category: ProcessCategory, skipLabel: String): String? {
    val target = when (category) {
        ProcessCategory.Search -> {
            val obj = parseToolInputObject(input, searchInputKeys) ?: return null
            val primary = searchPrimaryKeys.firstNotNullOfOrNull { key ->
                (obj.opt(key) as? String)?.let(::cleanToolSummary)?.takeIf { it.isNotEmpty() }
            }.orEmpty()
            val scope = searchScopeKeys.firstNotNullOfOrNull { key ->
                (obj.opt(key) as? String)?.let(::cleanToolSummary)?.takeIf { it.isNotEmpty() }
            }.orEmpty()
            when {
                primary.isNotEmpty() && scope.isNotEmpty() -> "$primary ($scope)"
                primary.isNotEmpty() -> primary
                scope.isNotEmpty() -> scope
                else -> ""
            }
        }
        ProcessCategory.WebSearch -> toolInputSummary(input, webSearchQueryKeys, skipLabel = skipLabel).orEmpty()
        ProcessCategory.Browse -> toolInputSummary(input, browseUrlKeys, skipLabel = skipLabel).orEmpty()
        ProcessCategory.Read, ProcessCategory.Edit -> toolInputSummary(input, filePathKeys, skipLabel = skipLabel).orEmpty()
        else -> ""
    }
    return target.takeIf { it.isNotEmpty() && !it.equals(skipLabel, ignoreCase = true) }
}

private fun toolInputCommandFirstLine(input: String): String? {
    val obj = parseToolInputObject(input, terminalCommandKeys) ?: return null
    for (key in terminalCommandKeys) {
        val value = obj.opt(key)
        if (value is String && value.isNotBlank()) {
            val unwrapped = unwrapShellCommand(value.trim())?.script ?: value
            val firstLine = unwrapped.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            if (!firstLine.isNullOrEmpty()) return firstLine
        }
    }
    return null
}

private fun terminalJsonInput(input: String): TerminalJsonInput? {
    if (input.length > LIBRARY_HIGHLIGHT_LIMIT) return null
    val trimmed = input.trim()
    if (trimmed.length < 2 || trimmed.first() != '{' || trimmed.last() != '}') return null
    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    var command: String? = null
    val keys = obj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val value = obj.opt(key)
        when {
            key == "command" || key == "CommandLine" || key == "cmd" -> if (value is String && value.isNotEmpty()) command = value
            key == "displaySummary" || key == "description" || key == "toolSummary" || key == "summary" || key == "WaitMsBeforeAsync" || key == "IsDaemon" -> Unit
            (key == "run_in_background" || key == "background" || key == "is_background") && value == false -> Unit
            value == null || value == JSONObject.NULL || value is String && value.isEmpty() -> Unit
            else -> return TerminalJsonInput(null)
        }
    }
    return TerminalJsonInput(command)
}

private const val MAX_JSON_FORMAT_DEPTH = 32
private const val MAX_DIFF_PREVIEW_LINES = 2000

private fun scanMultilineJsonContainers(
    value: Any?,
    depth: Int,
    multilineContainers: java.util.IdentityHashMap<Any, Boolean>,
): Int {
    if (depth > MAX_JSON_FORMAT_DEPTH) return -1
    return when (value) {
        is String -> if ('\n' in value || '\r' in value) 1 else 0
        is JSONObject -> {
            var has = false
            val keys = value.keys()
            while (keys.hasNext()) {
                val res = scanMultilineJsonContainers(value.opt(keys.next()), depth + 1, multilineContainers)
                if (res < 0) return -1
                if (res > 0) has = true
            }
            if (has) multilineContainers[value] = true
            if (has) 1 else 0
        }
        is JSONArray -> {
            var has = false
            for (i in 0 until value.length()) {
                val res = scanMultilineJsonContainers(value.opt(i), depth + 1, multilineContainers)
                if (res < 0) return -1
                if (res > 0) has = true
            }
            if (has) multilineContainers[value] = true
            if (has) 1 else 0
        }
        else -> 0
    }
}

private fun appendFormattedJsonValue(
    out: StringBuilder,
    value: Any?,
    indent: String,
    depth: Int,
    maxOutputChars: Int,
    multilineContainers: java.util.IdentityHashMap<Any, Boolean>,
): Boolean {
    if (depth > MAX_JSON_FORMAT_DEPTH || out.length > maxOutputChars) return false
    when (value) {
        null, JSONObject.NULL -> {
            if (out.length + 4 > maxOutputChars) return false
            out.append("null")
        }
        is String -> {
            val normalized = value.replace("\r\n", "\n").replace("\r", "\n")
            if ('\n' in normalized) {
                val childIndent = "$indent  "
                val lines = normalized.split('\n')
                for (line in lines) {
                    if (out.length + 1 + childIndent.length + line.length > maxOutputChars) return false
                    out.append('\n').append(childIndent).append(line)
                }
            } else {
                if (out.length + normalized.length > maxOutputChars) return false
                out.append(normalized)
            }
        }
        is JSONObject -> {
            if (value.length() == 0) {
                if (out.length + 2 > maxOutputChars) return false
                out.append("{}")
            } else if (!multilineContainers.containsKey(value)) {
                val rendered = value.toString()
                if (out.length + rendered.length > maxOutputChars) return false
                out.append(rendered)
            } else {
                val childIndent = "$indent  "
                val keys = value.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val child = value.opt(key)
                    if (out.length + 2 + childIndent.length + key.length > maxOutputChars) return false
                    out.append('\n').append(childIndent).append(key).append(':')
                    val isMultilineChild = (child is String && ('\n' in child || '\r' in child)) ||
                        ((child is JSONObject || child is JSONArray) && multilineContainers.containsKey(child))
                    if (!isMultilineChild) {
                        if (out.length + 1 > maxOutputChars) return false
                        out.append(' ')
                    }
                    if (!appendFormattedJsonValue(out, child, childIndent, depth + 1, maxOutputChars, multilineContainers)) return false
                }
            }
        }
        is JSONArray -> {
            if (value.length() == 0) {
                if (out.length + 2 > maxOutputChars) return false
                out.append("[]")
            } else if (!multilineContainers.containsKey(value)) {
                val rendered = value.toString()
                if (out.length + rendered.length > maxOutputChars) return false
                out.append(rendered)
            } else {
                val childIndent = "$indent  "
                for (i in 0 until value.length()) {
                    val elem = value.opt(i)
                    if (out.length + 2 + childIndent.length > maxOutputChars) return false
                    out.append('\n').append(childIndent).append('-')
                    val isMultilineElem = (elem is String && ('\n' in elem || '\r' in elem)) ||
                        ((elem is JSONObject || elem is JSONArray) && multilineContainers.containsKey(elem))
                    if (!isMultilineElem) {
                        if (out.length + 1 > maxOutputChars) return false
                        out.append(' ')
                    }
                    if (!appendFormattedJsonValue(out, elem, childIndent, depth + 1, maxOutputChars, multilineContainers)) return false
                }
            }
        }
        else -> {
            val rendered = value.toString()
            if (out.length + rendered.length > maxOutputChars) return false
            out.append(rendered)
        }
    }
    return true
}

internal fun formatMultilineJsonObject(obj: JSONObject, maxChars: Int = LIBRARY_HIGHLIGHT_LIMIT): String? = runCatching {
    if (obj.length() == 0) return@runCatching null
    val multilineContainers = java.util.IdentityHashMap<Any, Boolean>()
    if (scanMultilineJsonContainers(obj, 0, multilineContainers) <= 0) return@runCatching null
    val rawCheck = obj.toString()
    if (rawCheck.length > maxChars) return@runCatching null
    val maxOutputChars = (maxChars.toLong() * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val out = StringBuilder(rawCheck.length)
    val keys = obj.keys()
    var first = true
    while (keys.hasNext()) {
        val key = keys.next()
        val value = obj.opt(key)
        if (!first) {
            if (out.length + 1 > maxOutputChars) return@runCatching null
            out.append('\n')
        }
        first = false
        if (out.length + key.length + 1 > maxOutputChars) return@runCatching null
        out.append(key).append(':')
        val isMultilineValue = (value is String && ('\n' in value || '\r' in value)) ||
            ((value is JSONObject || value is JSONArray) && multilineContainers.containsKey(value))
        if (!isMultilineValue) {
            if (out.length + 1 > maxOutputChars) return@runCatching null
            out.append(' ')
        }
        if (!appendFormattedJsonValue(out, value, "", 1, maxOutputChars, multilineContainers)) return@runCatching null
    }
    out.toString()
}.getOrNull()

internal fun formatMultilineJsonParameters(input: String): String? {
    if (input.length > LIBRARY_HIGHLIGHT_LIMIT) return null
    val trimmed = input.trim()
    if (trimmed.length < 2 || trimmed.first() != '{' || trimmed.last() != '}') return null
    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    return formatMultilineJsonObject(obj, LIBRARY_HIGHLIGHT_LIMIT)
}

internal data class ProcessInputPresentation(
    val code: String,
    val language: String,
    val caption: String,
)

internal fun processInputPresentation(item: ConversationItem, cli: String): ProcessInputPresentation {
    val category = processCategory(item, cli)
    if (category != ProcessCategory.Terminal && (item.kind != "commandExecution" || category == ProcessCategory.Read)) {
        formatMultilineJsonParameters(item.input)?.let { expanded ->
            return ProcessInputPresentation(expanded, "config", "Parameters")
        }
        return ProcessInputPresentation(item.input, tr("参数", "params"), "Parameters")
    }
    val trimmed = item.input.trim()
    val objectInput = trimmed.length >= 2 && trimmed.first() == '{' && trimmed.last() == '}'
    if (item.input.length > LIBRARY_HIGHLIGHT_LIMIT && objectInput) {
        return ProcessInputPresentation(item.input, "json", "Parameters")
    }
    val json = terminalJsonInput(item.input)
    if (json != null && json.command == null) {
        formatMultilineJsonParameters(item.input)?.let { expanded ->
            return ProcessInputPresentation(expanded, "config", "Parameters")
        }
        return ProcessInputPresentation(item.input, "json", "Parameters")
    }
    val command = json?.command ?: item.input
    val wrapped = unwrapShellCommand(command)
    return ProcessInputPresentation(wrapped?.script ?: command, "shell", wrapped?.shell ?: "shell")
}

internal fun processEntryContext(item: ConversationItem, cli: String): String {
    val label = processEntryLabel(item, cli)
    val raw = if (item.kind == "reasoning") {
        val lines = item.detail.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val first = lines.firstOrNull().orEmpty()
        val chosen = if (first.equals("Thinking Process:", ignoreCase = true)) {
            lines.drop(1).firstOrNull { it.startsWith("**") && it.endsWith("**") && it.length > 4 } ?: first
        } else first
        chosen.replace("**", "")
    } else item.text
    if (cli == "Antigravity" && item.toolName in antigravitySwarmTools) {
        antigravitySwarmContext(item)?.takeIf { it.isNotEmpty() }?.let { return it }
        if (raw == "Run $label") return ""
    }
    val category = processCategory(item, cli)
    val isTerminalCommand = category == ProcessCategory.Terminal || (item.kind == "commandExecution" && category != ProcessCategory.Read)
    if (isTerminalCommand) {
        toolInputSummary(item.input, terminalSummaryKeys, skipLabel = label)?.let { return it }
    }
    fun terminalSummary(value: String): String =
        if (!isTerminalCommand) value else unwrapShellCommand(value)?.script ?: value
    val baseContext = when {
        raw == label || raw in setOf("工具", "工具调用", "Tool", "Tool call") -> ""
        item.kind == "mcpToolCall" && raw.trim() == "·" -> ""
        raw.startsWith("$label · ") -> terminalSummary(raw.removePrefix("$label · ").trim())
        raw.startsWith("$label:") -> terminalSummary(raw.removePrefix("$label:").trim())
        raw.endsWith(" · $label") -> terminalSummary(raw.removeSuffix(" · $label").trim())
        else -> when (item.kind) {
            "webSearch" -> raw.removePrefix("搜索 · ").removePrefix("Search · ")
            "fileChange" -> raw.takeUnless { it == "文件变更" || it == "File changes" }.orEmpty()
            "imageView" -> raw.takeUnless { it == "查看图片" || it == "View image" }.orEmpty()
            "imageGeneration" -> raw.takeUnless { it == "生成图片" || it == "Generate image" }.orEmpty()
            "subAgentActivity" -> if (cli == "Codex" && (raw == "子代理活动" || raw == "Sub-agent activity")) "" else raw
            "compaction" -> if (cli == "OpenCode" && (raw == "上下文压缩" || raw == "Context compaction")) "" else raw
            "commandExecution" -> if (cli == "Codex" && item.input.isBlank() && (raw == "命令" || raw == "Command")) "" else raw
            "collabAgentToolCall" -> if (cli == "Codex") when (raw) {
                "分派子代理" -> "Spawn subagent"
                "等待子代理" -> "Wait for subagent"
                "联系子代理" -> "Contact subagent"
                "继续子代理" -> "Resume subagent"
                "关闭子代理" -> "Close subagent"
                "中断子代理" -> "Interrupt subagent"
                "查看子代理" -> "List subagents"
                "子代理操作" -> "Subagent operation"
                else -> raw
            } else raw
            "" -> if ((cli == "OpenCode" && item.outcome == "failed" && (raw == "执行失败" || raw == "Execution failed")) ||
                (cli == "Codex" && (raw == "工具事件" || raw == "Tool event"))) "" else raw
            else -> raw
        }.let(::terminalSummary)
    }
    if (isTerminalCommand) {
        return baseContext.ifBlank { toolInputCommandFirstLine(item.input).orEmpty() }
    }
    if (item.kind != "reasoning" && (baseContext.isBlank() || baseContext == "Run $label")) {
        toolInputSummary(item.input, explicitToolSummaryKeys, skipLabel = label)?.let { return it }
        toolInputCategoryContext(item.input, category, skipLabel = label)?.let { return it }
    }
    return baseContext
}

internal fun processInputLanguage(item: ConversationItem, cli: String): String = processInputPresentation(item, cli).language

internal val ConversationItem.hasToolErrorOutput: Boolean
    get() = outcome == "failed" && kind != "commandExecution" && kind != "reasoning"

internal fun processOutputLanguage(item: ConversationItem): String = when {
    item.hasToolErrorOutput -> tr("output · 错误", "output · error")
    item.kind == "fileChange" -> "diff"
    else -> "output"
}

internal fun processInputCaption(item: ConversationItem, cli: String): String = processInputPresentation(item, cli).caption

internal fun processOutputCaption(item: ConversationItem): String = when {
    item.hasToolErrorOutput -> "Error"
    item.kind == "fileChange" -> "Diff"
    else -> "Output"
}

internal data class ReadCodeLine(val lineNumber: Int, val text: String)

internal data class ProcessReadPreview(
    val filePath: String,
    val fileName: String,
    val parentDir: String,
    val language: String,
    val rangeLabel: String,
    val cleanText: String,
    val lines: List<ReadCodeLine>,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val resolveFromFile: Boolean = true,
    val sourceLinesKnown: Boolean = true,
)

internal enum class DiffLineKind { CONTEXT, DELETION, ADDITION }

internal data class DiffLine(
    val kind: DiffLineKind,
    val oldLine: Int?,
    val newLine: Int?,
    val text: String,
)

internal data class ProcessEditPreview(
    val filePath: String,
    val fileName: String,
    val parentDir: String,
    val language: String,
    val addedCount: Int,
    val removedCount: Int,
    val diffLines: List<DiffLine>,
    val hunks: List<List<DiffLine>> = if (diffLines.isEmpty()) emptyList() else listOf(diffLines),
    val hasRealLineNumbers: Boolean = false,
    val sourceDiff: String? = null,
    val emptyReason: EmptyEditReason? = null,
)

internal data class ProcessEditHunk(
    val headerLabel: String,
    val diffLines: List<DiffLine>,
)

internal data class ProcessEditFile(val preview: ProcessEditPreview, val hunks: List<ProcessEditHunk>)

internal data class MergedProcessEdit(
    val id: String,
    val entries: List<ConversationItem>,
    val toolLabel: String,
    val filePath: String,
    val fileName: String,
    val parentDir: String,
    val language: String,
    val addedCount: Int,
    val removedCount: Int,
    val hunks: List<ProcessEditHunk>,
    val editCount: Int,
    val outcome: String,
    val files: List<ProcessEditFile> = emptyList(),
    val sourceDiffs: List<String> = emptyList(),
    val emptyReason: EmptyEditReason? = null,
)

internal const val MAX_PROCESS_PREVIEW_CHARS = 512 * 1024
internal const val MAX_PROCESS_DIFF_LINES = 5000
internal const val MAX_PROCESS_DISPLAY_ROWS = 400

private val showingLinesRegex = Regex("""^Showing lines (\d+)-(\d+) of (\d+)""")
private val bracketShowingLinesRegex = Regex("""^\[Showing lines (\d+)-(\d+) of (\d+).*]$""")
private val piMoreLinesFooterRegex = Regex("""^\[\d+ more lines in file\. Use offset=\d+ to continue\.]$""")
private val openCodeReadFileRegex = Regex("""^Read file .+, lines? (\d+)(?:-(\d+))?$""")
private val openCodeReadDirRegex = Regex("""^Read directory .+, entries? (\d+)(?:-(\d+))?$""")
private val numberedLineRegex = Regex("""^\s*(\d+)(?::\s?|\t|→)(.*)$""")
private val unifiedHunkRegex = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@""")
private val startingAtLineRegex = Regex("""starting at line (\d+)""")

private fun isReadWrapperHeaderLine(trimmed: String): Boolean =
    trimmed.startsWith("Created At:") ||
        trimmed.startsWith("Completed At:") ||
        trimmed == "<file>" ||
        trimmed == "<content>" ||
        trimmed == "<entries>" ||
        (trimmed.startsWith("<path>") && trimmed.endsWith("</path>")) ||
        (trimmed.startsWith("<type>") && trimmed.endsWith("</type>"))

private fun isReadWrapperFooterLine(trimmed: String): Boolean =
    trimmed.startsWith("[Output truncated") ||
        trimmed.startsWith("(End of file") ||
        trimmed.startsWith("(Results are truncated") ||
        bracketShowingLinesRegex.matches(trimmed) ||
        piMoreLinesFooterRegex.matches(trimmed) ||
        trimmed == "</file>" ||
        trimmed == "</content>" ||
        trimmed == "</entries>"

internal fun splitFileDisplay(rawPath: String, fallback: String): Triple<String, String, String> {
    val clean = rawPath.trim().removePrefix("file://").removePrefix("sandbox://").trimEnd('/')
    if (clean.isBlank()) return Triple("", fallback, "")
    val name = clean.substringAfterLast('/').ifBlank { clean }
    val parentRaw = clean.substringBeforeLast('/', "")
    val parent = if (parentRaw.isBlank()) "" else {
        val segs = parentRaw.trim('/').split('/').filter { it.isNotBlank() }
        when {
            segs.isEmpty() -> "/"
            segs.size == 1 -> "${segs[0]}/"
            else -> "${segs.takeLast(2).joinToString("/")}/"
        }
    }
    val ext = name.substringAfterLast('.', "").lowercase()
    return Triple(clean, name, parent to ext).let { Triple(clean, name, parent) }
}

private fun extractPathFromItem(item: ConversationItem): String {
    if (item.input.isNotBlank()) {
        runCatching {
            val json = JSONObject(item.input)
            for (key in listOf("Path", "path", "file_path", "filePath", "TargetFile", "target_file", "AbsolutePath", "file")) {
                val v = json.optString(key, "").trim()
                if (v.isNotBlank()) return v
            }
        }
    }
    val text = item.text.trim()
    if (item.kind == "fileChange" && text in setOf("文件变更", "File changes")) return ""
    for (prefix in listOf("File ", "Read ", "Edit ", "Write ", "读取 ", "编辑 ")) {
        if (text.startsWith(prefix)) {
            val candidate = text.removePrefix(prefix).trim()
            if (candidate.isNotBlank()) return candidate
        }
    }
    if (text.contains('/') || text.contains('.')) {
        val token = text.split(Regex("\\s+")).lastOrNull { it.contains('/') || it.contains('.') }.orEmpty()
        if (token.isNotBlank()) return token
    }
    return ""
}

internal data class ProcessReadTabHeader(
    val fileName: String,
    val rangeLabel: String,
)

private fun countLinesInRange(text: String, start: Int, end: Int, maxLines: Int): Int {
    if (end <= start) return 0
    var count = 1
    var pos = start
    while (pos < end && count < maxLines) {
        val ch = text[pos]
        if (ch == '\n') {
            count++
        } else if (ch == '\r') {
            count++
            if (pos + 1 < end && text[pos + 1] == '\n') pos++
        }
        pos++
    }
    return count
}

private fun nextLineBounds(text: String, pos: Int, end: Int): Triple<Int, Int, Int> {
    var i = pos
    while (i < end && text[i] != '\n' && text[i] != '\r') i++
    var next = i
    if (next < end && text[next] == '\r') next++
    if (next < end && text[next] == '\n') next++
    return Triple(pos, i, next)
}

private fun prevLineBounds(text: String, start: Int, end: Int): Triple<Int, Int, Int> {
    var lineEnd = end
    var prevEnd = end
    if (lineEnd > start && text[lineEnd - 1] == '\n') {
        lineEnd--
        prevEnd = lineEnd
        if (lineEnd > start && text[lineEnd - 1] == '\r') {
            lineEnd--
            prevEnd = lineEnd
        }
    } else if (lineEnd > start && text[lineEnd - 1] == '\r') {
        lineEnd--
        prevEnd = lineEnd
    }
    var lineStart = lineEnd
    while (lineStart > start && text[lineStart - 1] != '\n' && text[lineStart - 1] != '\r') lineStart--
    return Triple(lineStart, lineEnd, if (lineStart < prevEnd) lineStart else prevEnd)
}

internal fun parseProcessReadTabHeader(item: ConversationItem, cli: String): ProcessReadTabHeader {
    if (item.kind == "commandExecution") {
        val source = commandReadSource(item)
            ?: return ProcessReadTabHeader(
                fileName = if (item.commandActions.size > 1) tr("合并读取输出", "Combined read output") else tr("读取输出", "Read output"),
                rangeLabel = "",
            )
        val fileName = source.path.substringAfterLast('/')
        var end = minOf(item.detail.length, MAX_PROCESS_PREVIEW_CHARS)
        if (end > 0 && item.detail[end - 1] == '\n') end--
        if (end <= 0) return ProcessReadTabHeader(fileName, "")
        val lineCount = countLinesInRange(item.detail, 0, end, MAX_PROCESS_DIFF_LINES)
        var firstNum = source.startLine
        var lastNum = source.startLine + lineCount - 1
        if (source.numbered) {
            val numberedTab = Regex("""^\s*([0-9]+)\t.*$""")
            val (fs, fe, _) = nextLineBounds(item.detail, 0, end)
            numberedTab.matchEntire(item.detail.substring(fs, fe))?.groupValues?.get(1)?.toIntOrNull()?.let { firstNum = it }
            if (lineCount < MAX_PROCESS_DIFF_LINES) {
                val (ls, le, _) = prevLineBounds(item.detail, 0, end)
                numberedTab.matchEntire(item.detail.substring(ls, le))?.groupValues?.get(1)?.toIntOrNull()?.let { lastNum = it }
            }
        }
        return ProcessReadTabHeader(fileName, "L$firstNum-$lastNum")
    }
    val rawPath = extractPathFromItem(item)
    val fileName = splitFileDisplay(rawPath, processEntryLabel(item, cli)).second
    var startLine: Int? = null
    var endLine: Int? = null
    if (item.input.isNotBlank()) {
        runCatching {
            val json = JSONObject(item.input)
            val s = json.optInt("StartLine", json.optInt("start_line", json.optInt("offset", -1)))
            val e = json.optInt("EndLine", json.optInt("end_line", -1))
            val limit = json.optInt("limit", -1)
            if (s > 0) startLine = s
            if (e > 0) endLine = e else if (s > 0 && limit > 0) endLine = (s.toLong() + limit.toLong() - 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
    val detail = item.detail
    val detailLen = minOf(detail.length, MAX_PROCESS_PREVIEW_CHARS)
    var bodyStart = 0
    var strippedHeader = false
    var headerSteps = 0
    while (bodyStart < detailLen && headerSteps < 16) {
        headerSteps++
        val (ls, le, next) = nextLineBounds(detail, bodyStart, detailLen)
        val trimmed = detail.substring(ls, le).trim()
        if (strippedHeader && trimmed.isEmpty()) {
            bodyStart = next
            continue
        }
        if (isReadWrapperHeaderLine(trimmed)) {
            strippedHeader = true
            bodyStart = next
            continue
        }
        val m = showingLinesRegex.find(trimmed)
            ?: openCodeReadFileRegex.find(trimmed)
            ?: openCodeReadDirRegex.find(trimmed)
        if (m != null) {
            val parsedStart = m.groupValues[1].toIntOrNull()
            val parsedEnd = m.groupValues[2].toIntOrNull() ?: parsedStart
            startLine = parsedStart ?: startLine
            endLine = parsedEnd ?: endLine
            strippedHeader = true
            bodyStart = next
            continue
        }
        break
    }
    var bodyEnd = detailLen
    var strippedFooter = false
    var footerSteps = 0
    while (bodyEnd > bodyStart && footerSteps < 8) {
        footerSteps++
        val (ls, le, prev) = prevLineBounds(detail, bodyStart, bodyEnd)
        val tail = detail.substring(ls, le).trim()
        bracketShowingLinesRegex.find(tail)?.let { m ->
            val parsedStart = m.groupValues[1].toIntOrNull()
            val parsedEnd = m.groupValues[2].toIntOrNull() ?: parsedStart
            startLine = parsedStart ?: startLine
            endLine = parsedEnd ?: endLine
        }
        if (isReadWrapperFooterLine(tail)) {
            strippedFooter = true
            bodyEnd = prev
            continue
        }
        if (strippedFooter && tail.isEmpty()) {
            bodyEnd = prev
            continue
        }
        break
    }
    if (startLine == null && bodyEnd > bodyStart) {
        val (fls, fle, _) = nextLineBounds(detail, bodyStart, bodyEnd)
        val firstLine = detail.substring(fls, fle)
        val firstMatch = numberedLineRegex.matchEntire(firstLine)
        val lineCount = countLinesInRange(detail, bodyStart, bodyEnd, MAX_PROCESS_DIFF_LINES)
        if (firstMatch != null) {
            val firstNum = firstMatch.groupValues[1].toIntOrNull() ?: 1
            startLine = firstNum
            var lastNum = firstNum + (lineCount - 1).coerceAtLeast(0)
            if (lineCount < MAX_PROCESS_DIFF_LINES) {
                val (lls, lle, _) = prevLineBounds(detail, bodyStart, bodyEnd)
                numberedLineRegex.matchEntire(detail.substring(lls, lle))?.groupValues?.get(1)?.toIntOrNull()?.let { lastNum = it }
            }
            endLine = lastNum
        } else {
            startLine = 1
            endLine = lineCount.coerceAtLeast(1)
        }
    }
    val rangeLabel = when {
        startLine != null && endLine != null && endLine >= startLine -> "L$startLine-$endLine"
        startLine != null -> "L$startLine"
        else -> ""
    }
    return ProcessReadTabHeader(fileName, rangeLabel)
}

internal fun parseProcessReadFileName(item: ConversationItem, cli: String): String {
    if (item.kind == "commandExecution") return commandReadSource(item)?.path?.substringAfterLast('/').orEmpty()
    val rawPath = extractPathFromItem(item)
    return splitFileDisplay(rawPath, processEntryLabel(item, cli)).second
}

internal fun parseProcessReadPreview(item: ConversationItem, cli: String): ProcessReadPreview {
    if (item.kind == "commandExecution") {
        return commandReadPreview(item) ?: ProcessReadPreview("", "", "", "", "", "", emptyList(), resolveFromFile = false)
    }
    val rawPath = extractPathFromItem(item)
    val (cleanPath, fileName, parentDir) = splitFileDisplay(rawPath, processEntryLabel(item, cli))
    val ext = resolveFileCodeLanguage(cleanPath.ifBlank { fileName })
    var startLine: Int? = null
    var endLine: Int? = null
    if (item.input.isNotBlank()) {
        runCatching {
            val json = JSONObject(item.input)
            val s = json.optInt("StartLine", json.optInt("start_line", json.optInt("offset", -1)))
            val e = json.optInt("EndLine", json.optInt("end_line", -1))
            val limit = json.optInt("limit", -1)
            if (s > 0) startLine = s
            if (e > 0) endLine = e else if (s > 0 && limit > 0) endLine = (s.toLong() + limit.toLong() - 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
    val boundedDetail = safeUtf16Prefix(item.detail, MAX_PROCESS_PREVIEW_CHARS)
    val rawLines = boundedDetail.lines()
    var bodyStartIndex = 0
    var strippedHeader = false
    while (bodyStartIndex < rawLines.size) {
        val line = rawLines[bodyStartIndex].trim()
        if (strippedHeader && line.isEmpty()) {
            bodyStartIndex++
            continue
        }
        if (isReadWrapperHeaderLine(line)) {
            strippedHeader = true
            bodyStartIndex++
            continue
        }
        val m = showingLinesRegex.find(line)
            ?: openCodeReadFileRegex.find(line)
            ?: openCodeReadDirRegex.find(line)
        if (m != null) {
            val parsedStart = m.groupValues[1].toIntOrNull()
            val parsedEnd = m.groupValues[2].toIntOrNull() ?: parsedStart
            startLine = parsedStart ?: startLine
            endLine = parsedEnd ?: endLine
            strippedHeader = true
            bodyStartIndex++
            continue
        }
        break
    }
    var bodyEndIndex = rawLines.size
    var strippedFooter = false
    while (bodyEndIndex > bodyStartIndex) {
        val tail = rawLines[bodyEndIndex - 1].trim()
        bracketShowingLinesRegex.find(tail)?.let { m ->
            val parsedStart = m.groupValues[1].toIntOrNull()
            val parsedEnd = m.groupValues[2].toIntOrNull() ?: parsedStart
            startLine = parsedStart ?: startLine
            endLine = parsedEnd ?: endLine
        }
        if (isReadWrapperFooterLine(tail)) {
            strippedFooter = true
            bodyEndIndex--
            continue
        }
        if (strippedFooter && tail.isEmpty()) {
            bodyEndIndex--
            continue
        }
        break
    }
    val rawBodyLines = rawLines.subList(bodyStartIndex, bodyEndIndex)
    val bodyLines = if (rawBodyLines.size > MAX_PROCESS_DIFF_LINES) rawBodyLines.subList(0, MAX_PROCESS_DIFF_LINES) else rawBodyLines
    val nonBlank = bodyLines.filter { it.isNotBlank() }
    val numberedCount = nonBlank.count { numberedLineRegex.matches(it) }
    val hasNumberPrefix = numberedCount > 0 && (
        numberedCount == nonBlank.size ||
            (numberedLineRegex.matches(nonBlank.first()) && numberedCount * 5 >= nonBlank.size * 4)
        )
    val parsedLines = if (hasNumberPrefix) {
        var lastNum = (startLine ?: 1) - 1
        bodyLines.map { line ->
            val m = numberedLineRegex.matchEntire(line)
            if (m != null) {
                val n = m.groupValues[1].toIntOrNull() ?: (lastNum + 1)
                lastNum = n
                ReadCodeLine(n, m.groupValues[2])
            } else {
                lastNum += 1
                ReadCodeLine(lastNum, line)
            }
        }
    } else {
        val base = startLine ?: 1
        bodyLines.mapIndexed { idx, line -> ReadCodeLine(base + idx, line) }
    }
    if (startLine == null && parsedLines.isNotEmpty()) {
        startLine = parsedLines.first().lineNumber
        endLine = parsedLines.last().lineNumber
    }
    val rangeLabel = when {
        startLine != null && endLine != null && endLine >= startLine -> "L$startLine-$endLine"
        startLine != null -> "L$startLine"
        else -> ""
    }
    val cleanText = parsedLines.joinToString("\n") { it.text }
    val resolvedLang = resolveFileCodeLanguage(cleanPath.ifBlank { fileName }, cleanText).ifBlank { ext }
    return ProcessReadPreview(
        filePath = cleanPath,
        fileName = fileName,
        parentDir = parentDir,
        language = resolvedLang,
        rangeLabel = rangeLabel,
        cleanText = cleanText,
        lines = parsedLines,
        startLine = startLine,
        endLine = endLine,
    )
}

internal fun hasProcessReadPreview(item: ConversationItem): Boolean =
    item.kind != "commandExecution" || processCommandCategory(item) == ProcessCategory.Read

internal fun hasSingleFileReadPreview(item: ConversationItem): Boolean =
    item.kind != "commandExecution" || commandReadSource(item) != null

internal fun populateReadPreviewFromText(preview: ProcessReadPreview, rawFileText: String): ProcessReadPreview {
    if (rawFileText.isEmpty()) return preview
    val allLines = rawFileText.lines()
    if (allLines.isEmpty()) return preview
    val s = (preview.startLine ?: 1).coerceIn(1, allLines.size)
    val e = (preview.endLine ?: (s + 399)).coerceIn(s, allLines.size)
    val sliced = allLines.subList(s - 1, e)
    val codeLines = sliced.mapIndexed { idx, line -> ReadCodeLine(s + idx, line) }
    val clean = sliced.joinToString("\n")
    val range = preview.rangeLabel.ifBlank {
        if (preview.startLine != null || preview.endLine != null || e < allLines.size) "L$s-$e" else ""
    }
    val resolvedLang = preview.language.ifBlank {
        resolveFileCodeLanguage(preview.filePath.ifBlank { preview.fileName }, rawFileText)
    }
    return preview.copy(
        language = resolvedLang,
        rangeLabel = range,
        cleanText = clean,
        lines = codeLines,
        startLine = s,
        endLine = e,
    )
}

private fun findPatienceAnchors(
    oldLines: List<String>,
    oStart: Int,
    oEnd: Int,
    newLines: List<String>,
    nStart: Int,
    nEnd: Int,
): List<Pair<Int, Int>> {
    val oldUnique = HashMap<String, Int>((oEnd - oStart).coerceAtLeast(16))
    for (i in oStart until oEnd) {
        val s = oldLines[i]
        if (s.isBlank()) continue
        oldUnique[s] = if (oldUnique.containsKey(s)) -1 else i
    }
    val newUnique = HashMap<String, Int>((nEnd - nStart).coerceAtLeast(16))
    for (j in nStart until nEnd) {
        val s = newLines[j]
        if (s.isBlank() || oldUnique[s] ?: -1 < 0) continue
        newUnique[s] = if (newUnique.containsKey(s)) -1 else j
    }
    val pairs = ArrayList<Pair<Int, Int>>()
    for (i in oStart until oEnd) {
        val s = oldLines[i]
        if (oldUnique[s] == i) {
            val j = newUnique[s] ?: -1
            if (j >= 0) pairs += (i to j)
        }
    }
    if (pairs.isEmpty()) return emptyList()

    val k = pairs.size
    val tails = IntArray(k)
    val tailIdx = IntArray(k)
    val prevIdx = IntArray(k) { -1 }
    var len = 0
    for (idx in 0 until k) {
        val nVal = pairs[idx].second
        var lo = 0
        var hi = len
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (tails[mid] < nVal) lo = mid + 1 else hi = mid
        }
        tails[lo] = nVal
        tailIdx[lo] = idx
        if (lo > 0) prevIdx[idx] = tailIdx[lo - 1]
        if (lo == len) len++
    }
    val lis = ArrayList<Pair<Int, Int>>(len)
    var cur = tailIdx[len - 1]
    while (cur >= 0) {
        lis += pairs[cur]
        cur = prevIdx[cur]
    }
    lis.reverse()
    return lis
}

private fun computeFullLineDiff(
    oldLines: List<String>,
    newLines: List<String>,
    baseLineOffset: Int = 0,
): List<DiffLine> {
    if (oldLines.isEmpty() && newLines.isEmpty()) return emptyList()
    val out = ArrayList<DiffLine>(oldLines.size + newLines.size)

    fun diffSlice(oStart: Int, oEnd: Int, nStart: Int, nEnd: Int, depth: Int) {
        var os = oStart
        var ns = nStart
        while (os < oEnd && ns < nEnd && oldLines[os] == newLines[ns]) {
            out += DiffLine(DiffLineKind.CONTEXT, baseLineOffset + os + 1, baseLineOffset + ns + 1, oldLines[os])
            os++
            ns++
        }
        var oe = oEnd
        var ne = nEnd
        while (oe > os && ne > ns && oldLines[oe - 1] == newLines[ne - 1]) {
            oe--
            ne--
        }

        val rN = oe - os
        val rM = ne - ns
        if (rN == 0) {
            for (j in ns until ne) {
                out += DiffLine(DiffLineKind.ADDITION, null, baseLineOffset + j + 1, newLines[j])
            }
        } else if (rM == 0) {
            for (i in os until oe) {
                out += DiffLine(DiffLineKind.DELETION, baseLineOffset + i + 1, null, oldLines[i])
            }
        } else if (rN.toLong() * rM.toLong() <= 200_000L) {
            val dp = Array(rN + 1) { IntArray(rM + 1) }
            for (i in rN - 1 downTo 0) {
                val oLine = oldLines[os + i]
                val row = dp[i]
                val nextRow = dp[i + 1]
                for (j in rM - 1 downTo 0) {
                    row[j] = if (oLine == newLines[ns + j]) 1 + nextRow[j + 1] else maxOf(nextRow[j], row[j + 1])
                }
            }
            var i = 0
            var j = 0
            while (i < rN && j < rM) {
                if (oldLines[os + i] == newLines[ns + j]) {
                    out += DiffLine(DiffLineKind.CONTEXT, baseLineOffset + os + i + 1, baseLineOffset + ns + j + 1, oldLines[os + i])
                    i++
                    j++
                } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                    out += DiffLine(DiffLineKind.DELETION, baseLineOffset + os + i + 1, null, oldLines[os + i])
                    i++
                } else {
                    out += DiffLine(DiffLineKind.ADDITION, null, baseLineOffset + ns + j + 1, newLines[ns + j])
                    j++
                }
            }
            while (i < rN) {
                out += DiffLine(DiffLineKind.DELETION, baseLineOffset + os + i + 1, null, oldLines[os + i])
                i++
            }
            while (j < rM) {
                out += DiffLine(DiffLineKind.ADDITION, null, baseLineOffset + ns + j + 1, newLines[ns + j])
                j++
            }
        } else {
            val anchors = if (depth < 12) findPatienceAnchors(oldLines, os, oe, newLines, ns, ne) else emptyList()
            if (anchors.isNotEmpty()) {
                var curO = os
                var curN = ns
                for ((ao, an) in anchors) {
                    diffSlice(curO, ao, curN, an, depth + 1)
                    out += DiffLine(DiffLineKind.CONTEXT, baseLineOffset + ao + 1, baseLineOffset + an + 1, oldLines[ao])
                    curO = ao + 1
                    curN = an + 1
                }
                diffSlice(curO, oe, curN, ne, depth + 1)
            } else {
                for (i in os until oe) {
                    out += DiffLine(DiffLineKind.DELETION, baseLineOffset + i + 1, null, oldLines[i])
                }
                for (j in ns until ne) {
                    out += DiffLine(DiffLineKind.ADDITION, null, baseLineOffset + j + 1, newLines[j])
                }
            }
        }

        var so = oe
        var sn = ne
        while (so < oEnd && sn < nEnd) {
            out += DiffLine(DiffLineKind.CONTEXT, baseLineOffset + so + 1, baseLineOffset + sn + 1, oldLines[so])
            so++
            sn++
        }
    }

    diffSlice(0, oldLines.size, 0, newLines.size, 0)
    return out
}

private fun computeLineDiffHunks(
    oldText: String,
    newText: String,
    baseLineOffset: Int = 0,
    contextRadius: Int = 3,
): List<List<DiffLine>> {
    val oldLines = if (oldText.isEmpty()) emptyList() else oldText.lines()
    val newLines = if (newText.isEmpty()) emptyList() else newText.lines()
    if (oldText.length + newText.length > MAX_PROCESS_PREVIEW_CHARS ||
        oldLines.size > MAX_PROCESS_DIFF_LINES ||
        newLines.size > MAX_PROCESS_DIFF_LINES
    ) {
        var os = 0
        var ns = 0
        while (os < oldLines.size && ns < newLines.size && oldLines[os] == newLines[ns]) {
            os++
            ns++
        }
        var oe = oldLines.size
        var ne = newLines.size
        while (oe > os && ne > ns && oldLines[oe - 1] == newLines[ne - 1]) {
            oe--
            ne--
        }
        if (os == oe && ns == ne) {
            val head = oldLines.take(24).mapIndexed { idx, line ->
                DiffLine(DiffLineKind.CONTEXT, baseLineOffset + idx + 1, baseLineOffset + idx + 1, line)
            }
            return if (head.isEmpty()) emptyList() else listOf(head)
        }
        val fallback = ArrayList<DiffLine>(minOf((oe - os) + (ne - ns) + 6, MAX_DIFF_PREVIEW_LINES))
        val ctxBefore = (os - contextRadius).coerceAtLeast(0)
        for (k in ctxBefore until os) {
            if (fallback.size >= MAX_DIFF_PREVIEW_LINES) break
            fallback += DiffLine(DiffLineKind.CONTEXT, baseLineOffset + k + 1, baseLineOffset + k + 1, oldLines[k])
        }
        val delBudget = (MAX_DIFF_PREVIEW_LINES - fallback.size).coerceAtLeast(0)
        val halfBudget = (delBudget / 2).coerceAtLeast(1)
        val delEnd = minOf(oe, os + if (ne - ns > halfBudget) halfBudget else delBudget)
        for (i in os until delEnd) {
            if (fallback.size >= MAX_DIFF_PREVIEW_LINES) break
            fallback += DiffLine(DiffLineKind.DELETION, baseLineOffset + i + 1, null, oldLines[i])
        }
        for (j in ns until ne) {
            if (fallback.size >= MAX_DIFF_PREVIEW_LINES) break
            fallback += DiffLine(DiffLineKind.ADDITION, null, baseLineOffset + j + 1, newLines[j])
        }
        val ctxAfterEnd = (oe + contextRadius).coerceAtMost(oldLines.size)
        for (k in oe until ctxAfterEnd) {
            if (fallback.size >= MAX_DIFF_PREVIEW_LINES) break
            val nIdx = ne + (k - oe)
            fallback += DiffLine(DiffLineKind.CONTEXT, baseLineOffset + k + 1, baseLineOffset + nIdx + 1, oldLines[k])
        }
        return listOf(fallback)
    }
    val full = computeFullLineDiff(oldLines, newLines, baseLineOffset)
    if (full.isEmpty()) return emptyList()

    val changedIndices = full.indices.filter { full[it].kind != DiffLineKind.CONTEXT }
    if (changedIndices.isEmpty()) return listOf(full.take(24))

    val ranges = ArrayList<IntRange>()
    var curStart = (changedIndices[0] - contextRadius).coerceAtLeast(0)
    var curEnd = (changedIndices[0] + contextRadius).coerceAtMost(full.lastIndex)
    for (k in 1 until changedIndices.size) {
        val c = changedIndices[k]
        val s = (c - contextRadius).coerceAtLeast(0)
        val e = (c + contextRadius).coerceAtMost(full.lastIndex)
        if (s <= curEnd + 1) {
            curEnd = maxOf(curEnd, e)
        } else {
            ranges += (curStart..curEnd)
            curStart = s
            curEnd = e
        }
    }
    ranges += (curStart..curEnd)
    val bounded = ArrayList<List<DiffLine>>(ranges.size)
    var totalLines = 0
    for (r in ranges) {
        val remaining = MAX_DIFF_PREVIEW_LINES - totalLines
        if (remaining <= 0) break
        val endExclusive = minOf(r.last + 1, r.first + remaining)
        if (endExclusive > r.first) {
            val slice = full.subList(r.first, endExclusive)
            bounded += slice
            totalLines += slice.size
        }
    }
    return bounded
}

private data class ParsedUnifiedDiff(
    val path: String,
    val flatLines: List<DiffLine>,
    val hunks: List<List<DiffLine>>,
    val hasHunkHeaders: Boolean,
    val addedCount: Int,
    val removedCount: Int,
)

private fun parseUnifiedDiff(raw: String): ParsedUnifiedDiff {
    var path = ""
    val hunks = mutableListOf<MutableList<DiffLine>>()
    var currentHunk = mutableListOf<DiffLine>()
    var sawHunkHeader = false
    var oldLine = 1
    var newLine = 1
    var addedCount = 0
    var removedCount = 0
    var keptLines = 0
    val boundedRaw = safeUtf16Prefix(raw, MAX_PROCESS_PREVIEW_CHARS * 4)
    for (line in boundedRaw.lineSequence()) {
        when {
            line.startsWith("Created At:") || line.startsWith("Completed At:") -> continue
            line.startsWith("Index: ") || line.startsWith("===") -> continue
            line.startsWith("+++ b/") -> path = line.removePrefix("+++ b/").substringBefore('\t').trim()
            line.startsWith("+++ ") && path.isBlank() -> path = line.removePrefix("+++ ").substringBefore('\t').trim()
            line.startsWith("*** Update File:") -> path = line.removePrefix("*** Update File:").trim()
            line.startsWith("*** Add File:") -> path = line.removePrefix("*** Add File:").trim()
            line.startsWith("--- ") || line.startsWith("diff --git") || line.startsWith("index ") -> continue
            line.startsWith("@@") -> {
                if (keptLines < MAX_PROCESS_DIFF_LINES) {
                    if (currentHunk.isNotEmpty()) {
                        hunks += currentHunk
                        currentHunk = mutableListOf()
                    }
                    val m = unifiedHunkRegex.find(line)
                    if (m != null) {
                        sawHunkHeader = true
                        oldLine = m.groupValues[1].toIntOrNull() ?: oldLine
                        newLine = m.groupValues[2].toIntOrNull() ?: newLine
                    }
                } else if (unifiedHunkRegex.containsMatchIn(line)) {
                    sawHunkHeader = true
                }
            }
            line.startsWith("+") -> {
                addedCount++
                if (keptLines < MAX_PROCESS_DIFF_LINES) {
                    currentHunk += DiffLine(DiffLineKind.ADDITION, null, newLine++, line.substring(1))
                    keptLines++
                }
            }
            line.startsWith("-") -> {
                removedCount++
                if (keptLines < MAX_PROCESS_DIFF_LINES) {
                    currentHunk += DiffLine(DiffLineKind.DELETION, oldLine++, null, line.substring(1))
                    keptLines++
                }
            }
            line.startsWith(" ") -> {
                if (keptLines < MAX_PROCESS_DIFF_LINES) {
                    currentHunk += DiffLine(DiffLineKind.CONTEXT, oldLine++, newLine++, line.substring(1))
                    keptLines++
                }
            }
        }
    }
    if (currentHunk.isNotEmpty()) hunks += currentHunk
    return ParsedUnifiedDiff(path, hunks.flatten(), hunks, sawHunkHeader, addedCount, removedCount)
}

internal fun isApplyPatchInput(item: ConversationItem): Boolean =
    item.kind == "tool" && item.toolName == "apply_patch" && item.input.contains("*** Begin Patch") &&
        !item.detail.lineSequence().any { unifiedHunkRegex.containsMatchIn(it) }

internal fun hasProcessEditPreview(item: ConversationItem, cli: String = "Codex"): Boolean {
    if (item.kind == "commandExecution") return false
    if (item.fileEdits.isNotEmpty()) return true
    if (isApplyPatchInput(item)) return parseProcessEditPreviews(item, cli).isNotEmpty()
    val input = item.input
    if (input.contains("\"Target\"") || input.contains("\"Replacement\"") ||
        input.contains("\"old_string\"") || input.contains("\"new_string\"") ||
        input.contains("\"oldString\"") || input.contains("\"newString\"") ||
        input.contains("\"oldText\"") || input.contains("\"newText\"") ||
        input.contains("\"Content\"") || input.contains("\"content\"")
    ) return true
    val detail = item.detail
    if (detail.contains("@@ ") || detail.contains("*** Begin Patch") || detail.contains("diff --git") ||
        input.contains("@@ ") || input.contains("*** Begin Patch") || input.contains("diff --git")
    ) return true
    val raw = if (detail.contains("@@") || detail.contains("+++")) detail else "$input\n$detail"
    var hasPatchHeader = false
    var hasPlusHeader = false
    var hasMinusHeader = false
    var hasChangeLine = false
    for (line in raw.lineSequence()) {
        if (line.startsWith("@@") && unifiedHunkRegex.containsMatchIn(line)) return true
        when {
            line.startsWith("*** Update File:") || line.startsWith("*** Add File:") || line.startsWith("*** Delete File:") -> hasPatchHeader = true
            line.startsWith("+++ ") -> hasPlusHeader = true
            line.startsWith("--- ") -> hasMinusHeader = true
            (line.startsWith("+") && !line.startsWith("+++")) || (line.startsWith("-") && !line.startsWith("---")) -> hasChangeLine = true
        }
        if ((hasPatchHeader || (hasPlusHeader && hasMinusHeader)) && hasChangeLine) return true
    }
    return false
}

private data class ContentFingerprint(
    val length: Int,
    val h0: Long,
    val h1: Long,
    val h2: Long,
    val h3: Long,
)

private fun fingerprintOf(value: String): ContentFingerprint {
    val digest = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    fun longAt(offset: Int): Long =
        ((digest[offset].toLong() and 0xFFL) shl 56) or
            ((digest[offset + 1].toLong() and 0xFFL) shl 48) or
            ((digest[offset + 2].toLong() and 0xFFL) shl 40) or
            ((digest[offset + 3].toLong() and 0xFFL) shl 32) or
            ((digest[offset + 4].toLong() and 0xFFL) shl 24) or
            ((digest[offset + 5].toLong() and 0xFFL) shl 16) or
            ((digest[offset + 6].toLong() and 0xFFL) shl 8) or
            (digest[offset + 7].toLong() and 0xFFL)
    return ContentFingerprint(value.length, longAt(0), longAt(8), longAt(16), longAt(24))
}

private data class EditPreviewCacheKey(
    val id: String,
    val outcome: String,
    val kind: String,
    val toolName: String,
    val textFp: ContentFingerprint,
    val inputFp: ContentFingerprint,
    val detailFp: ContentFingerprint,
    val cli: String,
    val langCode: String,
)

private const val MAX_EDIT_PREVIEW_CACHE_ENTRIES = 64
private const val MAX_EDIT_PREVIEW_CACHE_CHARS = 512 * 1024

private class EditPreviewCacheEntry(val previews: List<ProcessEditPreview>, val chars: Int)

private val editPreviewCacheLock = Any()
private val editPreviewCache = LinkedHashMap<EditPreviewCacheKey, EditPreviewCacheEntry>(32, 0.75f, true)
private var editPreviewCacheTotalChars = 0

internal fun clearEditPreviewCache() {
    synchronized(editPreviewCacheLock) {
        editPreviewCache.clear()
        editPreviewCacheTotalChars = 0
    }
}

private fun editPreviewWeightChars(preview: ProcessEditPreview): Int =
    preview.diffLines.sumOf { it.text.length + 16 } + preview.filePath.length + 64

internal fun parseProcessEditPreview(item: ConversationItem, cli: String): ProcessEditPreview =
    parseProcessEditPreviews(item, cli).firstOrNull()
        ?: ProcessEditPreview("", processEntryLabel(item, cli), "", "", 0, 0, emptyList())

private fun parseProcessEditPreviews(item: ConversationItem, cli: String): List<ProcessEditPreview> {
    val edits = codexFileEdits(item)
    if (edits.isNotEmpty()) return edits.map { parseFileEdit(it, processEntryLabel(item, cli)) }
    val patch = isApplyPatchInput(item)
    if (patch && (item.outcome != "succeeded" || item.detail.trimStart().startsWith("Patch stopped"))) return emptyList()
    val cacheKey = EditPreviewCacheKey(
        id = item.id,
        outcome = item.outcome,
        kind = item.kind,
        toolName = item.toolName,
        textFp = fingerprintOf(item.text),
        inputFp = fingerprintOf(item.input),
        detailFp = fingerprintOf(item.detail),
        cli = cli,
        langCode = io.github.modao7067.luma.gui.i18n.LumaI18n.langCode(),
    )
    synchronized(editPreviewCacheLock) { editPreviewCache[cacheKey]?.previews }?.let { return it }
    val computed = if (patch) parseApplyPatchPreviews(item.input) else listOf(computeProcessEditPreview(item, cli))
    val weight = computed.sumOf(::editPreviewWeightChars)
    if (weight <= MAX_EDIT_PREVIEW_CACHE_CHARS) {
        synchronized(editPreviewCacheLock) {
            editPreviewCache.remove(cacheKey)?.let { editPreviewCacheTotalChars -= it.chars }
            editPreviewCache[cacheKey] = EditPreviewCacheEntry(computed, weight)
            editPreviewCacheTotalChars += weight
            val it = editPreviewCache.entries.iterator()
            while ((editPreviewCache.size > MAX_EDIT_PREVIEW_CACHE_ENTRIES || editPreviewCacheTotalChars > MAX_EDIT_PREVIEW_CACHE_CHARS) && it.hasNext()) {
                val eldest = it.next()
                editPreviewCacheTotalChars -= eldest.value.chars
                it.remove()
            }
        }
    }
    return computed
}

private fun codexFileEdits(item: ConversationItem): List<ConversationFileEdit> {
    if (item.fileEdits.isNotEmpty()) return item.fileEdits
    if (item.kind != "fileChange" || item.input.startsWith('{')) return emptyList()
    val paths = item.input.split('\n')
    if (paths.any { it.isBlank() || it.any(Char::isISOControl) }) return emptyList()
    if (!item.detail.startsWith(paths.first() + "\n")) return emptyList()
    var bodyStart = paths.first().length + 1
    return buildList {
        paths.forEachIndexed { index, path ->
            val nextHeader = paths.getOrNull(index + 1)?.let { "\n\n$it\n" }
            val end = if (nextHeader == null) item.detail.length else item.detail.indexOf(nextHeader, bodyStart)
            if (end < bodyStart) return emptyList()
            add(ConversationFileEdit(path, item.detail.substring(bodyStart, end)))
            bodyStart = end + (nextHeader?.length ?: 0)
        }
    }
}

internal fun isEditPreviewPath(path: String): Boolean =
    isAllowedReadPreviewSource(path) && path.none(Char::isISOControl) && !path.endsWith('/') && !path.endsWith('\\')

private fun parseFileEdit(edit: ConversationFileEdit, fallback: String): ProcessEditPreview {
    val path = edit.path.takeIf(::isEditPreviewPath).orEmpty()
    val parsed = parseUnifiedDiff(edit.diff)
    val (cleanPath, name, parent) = splitFileDisplay(path, fallback)
    return ProcessEditPreview(
        filePath = cleanPath,
        fileName = name,
        parentDir = parent,
        language = resolveFileCodeLanguage(cleanPath),
        addedCount = parsed.addedCount,
        removedCount = parsed.removedCount,
        diffLines = parsed.flatLines,
        hunks = parsed.hunks,
        hasRealLineNumbers = parsed.hasHunkHeaders,
        sourceDiff = edit.diff.takeIf { parsed.hasHunkHeaders },
    )
}

private fun computeProcessEditPreview(item: ConversationItem, cli: String): ProcessEditPreview {
    var rawPath = extractPathFromItem(item)
    var diffLines = emptyList<DiffLine>()
    var hunks = emptyList<List<DiffLine>>()
    var hasRealLineNumbers = false
    var exactAdded: Int? = null
    var exactRemoved: Int? = null
    val detail = item.detail
    if (detail.contains("@@ ") || detail.contains("*** Begin Patch") || detail.contains("diff --git")) {
        val parsed = parseUnifiedDiff(detail)
        if (rawPath.isBlank() && parsed.path.isNotBlank()) rawPath = parsed.path
        diffLines = parsed.flatLines
        hunks = parsed.hunks
        hasRealLineNumbers = parsed.hasHunkHeaders
        exactAdded = parsed.addedCount
        exactRemoved = parsed.removedCount
    }
    if (diffLines.isEmpty() && item.input.isNotBlank()) {
        runCatching {
            val json = JSONObject(item.input)
            val editsArray = json.optJSONArray("edits")
            val oldStr = when {
                json.has("Target") -> json.optString("Target", "")
                json.has("old_string") -> json.optString("old_string", "")
                json.has("oldString") -> json.optString("oldString", "")
                json.has("oldText") -> json.optString("oldText", "")
                else -> null
            }
            val newStr = when {
                json.has("Replacement") -> json.optString("Replacement", "")
                json.has("new_string") -> json.optString("new_string", "")
                json.has("newString") -> json.optString("newString", "")
                json.has("newText") -> json.optString("newText", "")
                else -> null
            }
            val startLineFromDetail = startingAtLineRegex.find(detail)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
            val baseOffset = (startLineFromDetail ?: 1) - 1
            if (editsArray != null && editsArray.length() > 0) {
                val builtHunks = mutableListOf<List<DiffLine>>()
                var totalLines = 0
                for (idx in 0 until editsArray.length()) {
                    if (totalLines >= MAX_DIFF_PREVIEW_LINES) break
                    val entry = editsArray.optJSONObject(idx) ?: continue
                    val entryOld = when {
                        entry.has("oldText") -> entry.optString("oldText", "")
                        entry.has("old_string") -> entry.optString("old_string", "")
                        entry.has("oldString") -> entry.optString("oldString", "")
                        entry.has("old_str") -> entry.optString("old_str", "")
                        entry.has("Target") -> entry.optString("Target", "")
                        else -> null
                    }
                    val entryNew = when {
                        entry.has("newText") -> entry.optString("newText", "")
                        entry.has("new_string") -> entry.optString("new_string", "")
                        entry.has("newString") -> entry.optString("newString", "")
                        entry.has("new_str") -> entry.optString("new_str", "")
                        entry.has("Replacement") -> entry.optString("Replacement", "")
                        else -> null
                    }
                    if (entryOld != null || entryNew != null) {
                        for (hunk in computeLineDiffHunks(entryOld.orEmpty(), entryNew.orEmpty())) {
                            val remaining = MAX_DIFF_PREVIEW_LINES - totalLines
                            if (remaining <= 0) break
                            val bounded = if (hunk.size > remaining) hunk.subList(0, remaining) else hunk
                            if (bounded.isNotEmpty()) {
                                builtHunks += bounded
                                totalLines += bounded.size
                            }
                        }
                    }
                }
                hunks = builtHunks
                diffLines = builtHunks.flatten()
            } else if (oldStr != null || newStr != null) {
                hunks = computeLineDiffHunks(oldStr.orEmpty(), newStr.orEmpty(), baseLineOffset = baseOffset)
                diffLines = hunks.flatten()
                if (startLineFromDetail != null) hasRealLineNumbers = true
            } else {
                val content = when {
                    json.has("Content") -> json.optString("Content", "")
                    json.has("content") -> json.optString("content", "")
                    else -> null
                }
                if (content != null) {
                    diffLines = content.lines().take(200).mapIndexed { idx, line ->
                        DiffLine(DiffLineKind.ADDITION, null, idx + 1, line)
                    }
                    hunks = if (diffLines.isEmpty()) emptyList() else listOf(diffLines)
                    hasRealLineNumbers = true
                }
            }
        }
    }
    if (diffLines.isEmpty()) {
        val parsed = parseUnifiedDiff(if (detail.contains("@@") || detail.contains("+++")) detail else item.input + "\n" + detail)
        if (rawPath.isBlank() && parsed.path.isNotBlank()) rawPath = parsed.path
        diffLines = parsed.flatLines
        hunks = parsed.hunks
        hasRealLineNumbers = parsed.hasHunkHeaders
        exactAdded = parsed.addedCount
        exactRemoved = parsed.removedCount
    }
    val (cleanPath, fileName, parentDir) = splitFileDisplay(rawPath, processEntryLabel(item, cli))
    val ext = resolveFileCodeLanguage(cleanPath.ifBlank { fileName })
    val added = exactAdded ?: diffLines.count { it.kind == DiffLineKind.ADDITION }
    val removed = exactRemoved ?: diffLines.count { it.kind == DiffLineKind.DELETION }
    return ProcessEditPreview(
        filePath = cleanPath,
        fileName = fileName,
        parentDir = parentDir,
        language = ext,
        addedCount = added,
        removedCount = removed,
        diffLines = diffLines,
        hunks = hunks,
        hasRealLineNumbers = hasRealLineNumbers,
    )
}

internal fun formatProcessReadBatchSummary(entries: List<ConversationItem>, cli: String): String {
    val counts = linkedMapOf<String, Int>()
    for (entry in entries) {
        val name = parseProcessReadFileName(entry, cli)
        if (name.isNotBlank()) counts[name] = (counts[name] ?: 0) + 1
    }
    return counts.entries.joinToString(", ") { (name, count) ->
        if (count > 1) "$name ×$count" else name
    }
}

internal fun mergeConsecutiveProcessEdits(entries: List<ConversationItem>, cli: String): List<MergedProcessEdit> {
    val groups = mutableListOf<MutableList<Pair<ConversationItem, List<ProcessEditPreview>>>>()
    for (item in entries) {
        val previews = parseProcessEditPreviews(item, cli)
        if (previews.isEmpty()) continue
        val pair = item to previews
        val last = groups.lastOrNull()
        val prevPath = last?.lastOrNull()?.second?.singleOrNull()?.takeIf { it.emptyReason == null }?.filePath.orEmpty()
        val currPath = previews.singleOrNull()?.takeIf { it.emptyReason == null }?.filePath.orEmpty()
        if (last != null && prevPath.isNotBlank() && prevPath == currPath) {
            last += pair
        } else {
            groups += mutableListOf(pair)
        }
    }
    return groups.map { group ->
        val items = group.map { it.first }
        val previews = group.flatMap { it.second }
        val multiFile = (group.singleOrNull()?.second?.size ?: 0) > 1
        val firstPreview = previews.first()
        val labels = items.map { processEntryLabel(it, cli) }.distinct()
        val toolLabel = if (labels.size == 1) labels.single() else "edit"
        val files = if (multiFile) previews.map { ProcessEditFile(it, labeledEditHunks(listOf(it))) } else emptyList()
        val hunks = if (multiFile) emptyList() else labeledEditHunks(previews)
        val total = if (multiFile) files.sumOf { maxOf(1, it.hunks.size) } else hunks.size
        val outcome = when {
            items.any { it.outcome == "running" } -> "running"
            items.any { it.outcome == "failed" } -> "failed"
            items.all { it.outcome == "cancelled" } -> "cancelled"
            else -> items.last().outcome
        }
        MergedProcessEdit(
            id = items.first().id,
            entries = items,
            toolLabel = toolLabel,
            filePath = if (multiFile) "" else firstPreview.filePath,
            fileName = if (multiFile) "" else firstPreview.fileName,
            parentDir = if (multiFile) "" else firstPreview.parentDir,
            language = if (multiFile) "" else firstPreview.language,
            addedCount = previews.sumOf { it.addedCount },
            removedCount = previews.sumOf { it.removedCount },
            hunks = hunks,
            editCount = maxOf(items.size, total),
            outcome = outcome,
            files = files,
            emptyReason = previews.singleOrNull()?.emptyReason,
            sourceDiffs = if (!multiFile && previews.all { it.sourceDiff != null }) {
                previews.mapNotNull { it.sourceDiff }
            } else emptyList(),
        )
    }
}

private fun labeledEditHunks(previews: List<ProcessEditPreview>): List<ProcessEditHunk> {
    val rawHunks = previews.flatMap { preview ->
        preview.hunks.filter { it.isNotEmpty() }.map { preview.hasRealLineNumbers to it }
    }
    val total = rawHunks.size
    return rawHunks.mapIndexed { idx, (realLines, lines) ->
        val firstLine = lines.firstNotNullOfOrNull { it.newLine } ?: lines.firstNotNullOfOrNull { it.oldLine }
        val lastLine = lines.asReversed().firstNotNullOfOrNull { it.newLine } ?: lines.asReversed().firstNotNullOfOrNull { it.oldLine }
        val rangePrefix = if (realLines && firstLine != null) {
            if (lastLine != null && lastLine > firstLine) "L$firstLine–$lastLine · " else "L$firstLine · "
        } else ""
        val label = if (total > 1) tr("${rangePrefix}第 ${idx + 1}/$total 处", "${rangePrefix}Edit ${idx + 1}/$total") else rangePrefix.removeSuffix(" · ")
        ProcessEditHunk(label, lines)
    }
}

internal const val PROCESS_FOLD_DEFAULT_LINES = 16
internal const val PROCESS_INLINE_EXPAND_MAX_LINES = 200
internal const val PROCESS_INLINE_EXPAND_MAX_CHARS = 24_000
internal const val PROCESS_INLINE_CODE_EXPAND_MAX_CHARS = 128_000
internal const val PROCESS_FOLD_ESTIMATED_CHARS_PER_LINE = 64
internal const val PROCESS_TOOL_ARG_MULTILINE_CHARS = 400

internal data class ProcessToolArgument(
    val key: String,
    val value: String,
    val multiline: Boolean = false,
)

internal sealed interface ProcessToolInputBlock {
    data class ShellCommand(
        val command: String,
        val extraArgs: List<ProcessToolArgument> = emptyList(),
    ) : ProcessToolInputBlock

    data class Arguments(
        val entries: List<ProcessToolArgument>,
    ) : ProcessToolInputBlock

    data class RawText(
        val text: String,
    ) : ProcessToolInputBlock
}

internal data class ProcessFileTarget(
    val path: String,
    val fileName: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
)

internal data class ProcessTextFold(
    val foldedText: String,
    val totalLines: Int,
    val truncated: Boolean,
    val exceedsInlineLimit: Boolean,
)

private val rejectedReadPreviewSchemes = setOf("content:", "android.resource:", "http:", "https:", "data:")

internal fun isAllowedReadPreviewSource(rawPath: String): Boolean {
    val trimmed = rawPath.trim()
    if (trimmed.isEmpty() || '\u0000' in trimmed) return false
    val lower = trimmed.lowercase(Locale.ROOT)
    if (rejectedReadPreviewSchemes.any { lower.startsWith(it) }) return false
    val schemeMatch = Regex("^[A-Za-z][A-Za-z0-9+.-]*:").find(lower)
    if (schemeMatch != null && schemeMatch.value !in setOf("file:", "sandbox:")) return false
    return true
}

private val internalSchedulerMetaKeys = setOf(
    "toolSummary",
    "displaySummary",
    "WaitMsBeforeAsync",
    "IsDaemon",
)

private val backgroundFalseMetaKeys = setOf(
    "run_in_background",
    "background",
    "is_background",
)

private fun jsonValueHasNewline(value: Any?, depth: Int = 0): Boolean {
    if (depth > MAX_JSON_FORMAT_DEPTH) return false
    return when (value) {
        is String -> '\n' in value || '\r' in value
        is JSONObject -> {
            val keys = value.keys()
            while (keys.hasNext()) {
                if (jsonValueHasNewline(value.opt(keys.next()), depth + 1)) return true
            }
            false
        }
        is JSONArray -> {
            for (i in 0 until value.length()) {
                if (jsonValueHasNewline(value.opt(i), depth + 1)) return true
            }
            false
        }
        else -> false
    }
}

private fun appendEscapedJsonString(out: StringBuilder, text: String) {
    out.append('"')
    for (i in text.indices) {
        when (val ch = text[i]) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (ch.code < 0x20) {
                out.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
            } else {
                out.append(ch)
            }
        }
    }
    out.append('"')
}

private fun appendDeterministicJson(
    out: StringBuilder,
    value: Any?,
    pretty: Boolean,
    indent: Int,
    depth: Int,
    maxChars: Int,
) {
    if (out.length >= maxChars) return
    if (depth > MAX_JSON_FORMAT_DEPTH) {
        out.append("…")
        return
    }
    when (value) {
        null, JSONObject.NULL -> out.append("null")
        is String -> appendEscapedJsonString(out, value)
        is Boolean, is Number -> out.append(value.toString())
        is JSONObject -> {
            val sortedKeys = value.keys().asSequence().toList().sorted()
            if (sortedKeys.isEmpty()) {
                out.append("{}")
                return
            }
            out.append('{')
            val childIndent = indent + 2
            sortedKeys.forEachIndexed { idx, key ->
                if (out.length >= maxChars) return
                if (idx > 0) out.append(',')
                if (pretty) {
                    out.append('\n')
                    repeat(childIndent) { out.append(' ') }
                }
                appendEscapedJsonString(out, key)
                out.append(if (pretty) ": " else ":")
                appendDeterministicJson(out, value.opt(key), pretty, childIndent, depth + 1, maxChars)
            }
            if (pretty) {
                out.append('\n')
                repeat(indent) { out.append(' ') }
            }
            out.append('}')
        }
        is JSONArray -> {
            val len = value.length()
            if (len == 0) {
                out.append("[]")
                return
            }
            out.append('[')
            val childIndent = indent + 2
            for (i in 0 until len) {
                if (out.length >= maxChars) return
                if (i > 0) out.append(',')
                if (pretty) {
                    out.append('\n')
                    repeat(childIndent) { out.append(' ') }
                }
                appendDeterministicJson(out, value.opt(i), pretty, childIndent, depth + 1, maxChars)
            }
            if (pretty) {
                out.append('\n')
                repeat(indent) { out.append(' ') }
            }
            out.append(']')
        }
        else -> appendEscapedJsonString(out, value.toString())
    }
}

internal fun parseProcessToolArguments(
    input: String,
    headerDetail: String? = null,
    skipKeys: Set<String> = emptySet(),
): List<ProcessToolArgument>? {
    if (input.length > MAX_PROCESS_PREVIEW_CHARS) return null
    val trimmed = input.trim()
    if (trimmed.length < 2 || trimmed.first() != '{' || trimmed.last() != '}') return null
    val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    val normalizedHeader = headerDetail?.replace("\r\n", "\n")?.replace("\r", "\n")?.trim()?.takeIf { it.isNotEmpty() }
    val sortedKeys = obj.keys().asSequence().toList().sorted()
    val result = ArrayList<ProcessToolArgument>(sortedKeys.size)
    for (key in sortedKeys) {
        if (key in skipKeys || key in internalSchedulerMetaKeys) continue
        val value = obj.opt(key)
        if (value == null || value == JSONObject.NULL) continue
        if (key in backgroundFalseMetaKeys && value == false) continue
        when (value) {
            is String -> {
                val normalized = value.replace("\r\n", "\n").replace("\r", "\n")
                if (normalized.isBlank()) continue
                if (normalizedHeader != null && normalized.trim() == normalizedHeader) continue
                val multiline = '\n' in normalized || normalized.length > PROCESS_TOOL_ARG_MULTILINE_CHARS
                result += ProcessToolArgument(key = key, value = normalized, multiline = multiline)
            }
            is JSONObject, is JSONArray -> {
                val compactBuilder = StringBuilder()
                appendDeterministicJson(
                    out = compactBuilder,
                    value = value,
                    pretty = false,
                    indent = 0,
                    depth = 0,
                    maxChars = MAX_PROCESS_PREVIEW_CHARS,
                )
                val compact = compactBuilder.toString()
                if (normalizedHeader != null && compact == normalizedHeader) continue
                val needsMultiline = compact.length > PROCESS_TOOL_ARG_MULTILINE_CHARS || jsonValueHasNewline(value)
                val rendered = if (needsMultiline) {
                    val prettyBuilder = StringBuilder(compact.length + 64)
                    appendDeterministicJson(
                        out = prettyBuilder,
                        value = value,
                        pretty = true,
                        indent = 0,
                        depth = 0,
                        maxChars = MAX_PROCESS_PREVIEW_CHARS,
                    )
                    prettyBuilder.toString()
                } else {
                    compact
                }
                result += ProcessToolArgument(key = key, value = rendered, multiline = needsMultiline)
            }
            else -> {
                val rendered = value.toString().trim()
                if (rendered.isEmpty()) continue
                if (normalizedHeader != null && rendered == normalizedHeader) continue
                result += ProcessToolArgument(key = key, value = rendered, multiline = false)
            }
        }
    }
    return result
}

internal fun parseProcessToolInput(
    item: ConversationItem,
    cli: String,
    headerDetail: String? = null,
): ProcessToolInputBlock? {
    if (item.input.isBlank()) return null
    val category = processCategory(item, cli)
    val isTerminal = category == ProcessCategory.Terminal || (item.kind == "commandExecution" && category != ProcessCategory.Read)
    val trimmed = item.input.trim()
    val looksLikeJsonObject = trimmed.length >= 2 && trimmed.first() == '{' && trimmed.last() == '}'
    if (isTerminal) {
        if (looksLikeJsonObject && trimmed.length <= MAX_PROCESS_PREVIEW_CHARS) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null) {
                var commandKey: String? = null
                var commandValue: String? = null
                for (key in terminalCommandKeys) {
                    val candidate = obj.opt(key)
                    if (candidate is String && candidate.isNotBlank()) {
                        commandKey = key
                        commandValue = candidate
                        break
                    }
                }
                if (commandKey != null && commandValue != null) {
                    val unwrapped = unwrapShellCommand(commandValue.trim())?.script ?: commandValue
                    val normalizedCmd = unwrapped.replace("\r\n", "\n").replace("\r", "\n")
                    val extraArgs = parseProcessToolArguments(
                        input = trimmed,
                        headerDetail = headerDetail,
                        skipKeys = setOf(commandKey),
                    ).orEmpty()
                    return ProcessToolInputBlock.ShellCommand(command = normalizedCmd, extraArgs = extraArgs)
                }
                val args = parseProcessToolArguments(trimmed, headerDetail = headerDetail)
                if (args != null) return ProcessToolInputBlock.Arguments(args)
            }
        } else if (!looksLikeJsonObject) {
            val unwrapped = unwrapShellCommand(trimmed)?.script ?: item.input
            val normalizedCmd = unwrapped.replace("\r\n", "\n").replace("\r", "\n")
            return ProcessToolInputBlock.ShellCommand(command = normalizedCmd)
        }
    }
    if (looksLikeJsonObject) {
        parseProcessToolArguments(trimmed, headerDetail = headerDetail)?.let { args ->
            return ProcessToolInputBlock.Arguments(args)
        }
    }
    return ProcessToolInputBlock.RawText(item.input.replace("\r\n", "\n").replace("\r", "\n"))
}

private val nonViewableFileToolNames = setOf(
    "list_dir",
    "ListDir",
    "ls",
    "glob",
    "Glob",
    "find_by_name",
    "find",
)

private val singleFileTargetKeys = listOf(
    "file_path",
    "filePath",
    "Path",
    "path",
    "TargetFile",
    "target_file",
    "AbsolutePath",
    "file",
)

private val knownExtensionlessFileNames = setOf(
    "makefile",
    "gnumakefile",
    "dockerfile",
    "gradlew",
    "cmakelists.txt",
    "readme",
    "license",
    "changelog",
    "notice",
    "procfile",
    "gemfile",
    "rakefile",
    "podfile",
    "vagrantfile",
)

private fun looksLikeFileName(name: String): Boolean {
    if (name.isBlank() || name == "." || name == "..") return false
    val dotIdx = name.lastIndexOf('.')
    if (dotIdx in 1 until name.lastIndex) return true
    if (name.startsWith('.') && name.length > 1) return true
    return name.lowercase(Locale.ROOT) in knownExtensionlessFileNames
}

internal fun processItemViewableFile(item: ConversationItem, cli: String): ProcessFileTarget? {
    if (item.kind in setOf("reasoning", "subAgent", "subAgentActivity", "compaction", "webSearch", "imageView", "imageGeneration")) {
        return null
    }
    if (item.toolName in nonViewableFileToolNames) return null
    val trimmedDetail = item.detail.trimStart()
    if (trimmedDetail.startsWith("Read directory ") || trimmedDetail.contains("<type>directory</type>")) {
        return null
    }
    val category = processCategory(item, cli)
    var rawPath = ""
    var startLine: Int? = null
    var endLine: Int? = null
    if (item.kind == "commandExecution") {
        val source = commandReadSource(item) ?: return null
        rawPath = source.path
        startLine = source.startLine
        val endIdx = minOf(item.detail.length, MAX_PROCESS_PREVIEW_CHARS).let { len ->
            if (len > 0 && item.detail[len - 1] == '\n') len - 1 else len
        }
        if (endIdx > 0) {
            val lineCount = countLinesInRange(item.detail, 0, endIdx, MAX_PROCESS_DIFF_LINES)
            if (lineCount > 0) endLine = source.startLine + lineCount - 1
        }
    } else {
        if (item.input.isNotBlank() && item.input.length <= MAX_PROCESS_PREVIEW_CHARS) {
            val trimmedInput = item.input.trim()
            if (trimmedInput.length >= 2 && trimmedInput.first() == '{' && trimmedInput.last() == '}') {
                runCatching { JSONObject(trimmedInput) }.getOrNull()?.let { json ->
                    for (key in singleFileTargetKeys) {
                        val candidate = (json.opt(key) as? String)?.trim().orEmpty()
                        if (candidate.isNotEmpty()) {
                            rawPath = candidate
                            break
                        }
                    }
                    val s = json.optInt("StartLine", json.optInt("start_line", json.optInt("offset", json.optInt("line", -1))))
                    val e = json.optInt("EndLine", json.optInt("end_line", -1))
                    val limit = json.optInt("limit", -1)
                    if (s > 0) startLine = s
                    if (e > 0) {
                        endLine = e
                    } else if (s > 0 && limit > 0) {
                        endLine = (s.toLong() + limit.toLong() - 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    }
                }
            }
        }
        if (rawPath.isBlank() && (item.kind == "fileChange" || category == ProcessCategory.Read || category == ProcessCategory.Edit)) {
            val diffPath = if (item.detail.contains("+++ ")) parseUnifiedDiff(item.detail).path else ""
            rawPath = diffPath.ifBlank { extractPathFromItem(item) }
        }
    }
    val trimmedPath = rawPath.trim()
    if (trimmedPath.isEmpty()) return null
    if (!isAllowedReadPreviewSource(trimmedPath)) return null
    if ('\n' in trimmedPath || '\r' in trimmedPath || '*' in trimmedPath || '?' in trimmedPath || '[' in trimmedPath || ']' in trimmedPath) {
        return null
    }
    if (trimmedPath.endsWith("/") || trimmedPath.endsWith("\\")) return null
    val cleanPath = trimmedPath.removePrefix("file://").removePrefix("sandbox://")
    if (cleanPath.isBlank() || cleanPath == "." || cleanPath == ".." || cleanPath == "/") return null
    val normalizedSlashes = cleanPath.replace('\\', '/')
    if (normalizedSlashes.endsWith("/")) return null
    val fileName = normalizedSlashes.substringAfterLast('/')
    if (fileName.isBlank() || fileName == "." || fileName == "..") return null
    if (category == ProcessCategory.Search && !looksLikeFileName(fileName)) return null
    val normalizedEnd = endLine?.takeIf { startLine == null || it >= startLine }
    return ProcessFileTarget(
        path = cleanPath,
        fileName = fileName,
        startLine = startLine,
        endLine = normalizedEnd,
    )
}

internal fun formatProcessLineRangeLabel(startLine: Int?, endLine: Int?): String = when {
    startLine != null && endLine != null && endLine > startLine -> "L$startLine-$endLine"
    startLine != null -> "L$startLine"
    else -> ""
}

internal fun computeProcessTextFold(
    text: String,
    maxVisualLines: Int = PROCESS_FOLD_DEFAULT_LINES,
    estimatedCharsPerLine: Int = PROCESS_FOLD_ESTIMATED_CHARS_PER_LINE,
): ProcessTextFold {
    if (text.isEmpty()) {
        return ProcessTextFold("", 0, truncated = false, exceedsInlineLimit = false)
    }
    val safePerLine = estimatedCharsPerLine.coerceAtLeast(16)
    val safeMaxLines = maxVisualLines.coerceAtLeast(1)
    var totalLines = 1
    for (i in text.indices) {
        if (text[i] == '\n') totalLines++
    }
    val exceedsInlineLimit = totalLines > PROCESS_INLINE_EXPAND_MAX_LINES || text.length > PROCESS_INLINE_EXPAND_MAX_CHARS
    var usedVisualLines = 0
    var pos = 0
    val len = text.length
    var truncated = false
    val folded = StringBuilder(minOf(len, safeMaxLines * safePerLine + 16))
    while (pos <= len) {
        val nextNl = text.indexOf('\n', pos)
        val lineEnd = if (nextNl >= 0) nextNl else len
        val lineLen = lineEnd - pos
        val lineVisualWeight = ((lineLen.coerceAtLeast(1) + safePerLine - 1) / safePerLine).coerceAtLeast(1)
        if (usedVisualLines + lineVisualWeight <= safeMaxLines) {
            if (pos > 0) folded.append('\n')
            folded.append(text, pos, lineEnd)
            usedVisualLines += lineVisualWeight
            if (nextNl < 0) break
            pos = nextNl + 1
        } else {
            val remainingLines = safeMaxLines - usedVisualLines
            if (remainingLines > 0 && lineLen > 0) {
                val budgetChars = remainingLines * safePerLine
                var cutEnd = pos + minOf(lineLen, budgetChars)
                if (cutEnd in (pos + 1) until lineEnd &&
                    Character.isHighSurrogate(text[cutEnd - 1]) &&
                    Character.isLowSurrogate(text[cutEnd])
                ) {
                    cutEnd--
                }
                if (pos > 0) folded.append('\n')
                folded.append(text, pos, cutEnd).append('…')
            }
            truncated = true
            break
        }
    }
    return ProcessTextFold(
        foldedText = if (truncated) folded.toString() else text,
        totalLines = totalLines,
        truncated = truncated,
        exceedsInlineLimit = exceedsInlineLimit,
    )
}

internal fun buildMergedUnifiedDiff(merged: MergedProcessEdit): String {
    merged.sourceDiffs.singleOrNull()?.let { return it }
    if (merged.sourceDiffs.isNotEmpty()) {
        return merged.sourceDiffs.joinToString("\n") { it.trimEnd('\n') }
    }
    if (merged.hunks.isEmpty()) {
        return merged.entries.joinToString("\n") { it.detail }.trim()
    }
    if (merged.hunks.any { hunk -> hunk.diffLines.any { it.oldLine == null && it.newLine == null } }) return ""
    val target = merged.filePath.ifBlank { merged.fileName }.ifBlank { "file" }
    return buildString {
        append("--- a/").append(target).append('\n')
        append("+++ b/").append(target).append('\n')
        merged.hunks.forEach { hunk ->
            val lines = hunk.diffLines
            if (lines.isEmpty()) return@forEach
            val oldStart = lines.firstNotNullOfOrNull { it.oldLine } ?: 1
            val newStart = lines.firstNotNullOfOrNull { it.newLine } ?: 1
            val oldCount = lines.count { it.kind != DiffLineKind.ADDITION }
            val newCount = lines.count { it.kind != DiffLineKind.DELETION }
            append("@@ -").append(oldStart).append(',').append(oldCount)
                .append(" +").append(newStart).append(',').append(newCount).append(" @@\n")
            lines.forEach { line ->
                val prefix = when (line.kind) {
                    DiffLineKind.ADDITION -> '+'
                    DiffLineKind.DELETION -> '-'
                    DiffLineKind.CONTEXT -> ' '
                }
                append(prefix).append(line.text).append('\n')
            }
        }
    }.trimEnd('\n')
}
