package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.i18n.tr

import io.github.modao7067.luma.gui.session.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.nio.file.Paths

object OpenCodeProjection {
    fun cwd(session: JSONObject, fallback: String): String = session.optJSONObject("location")?.stringOrNull("directory") ?: session.stringOrNull("cwd") ?: fallback
    fun modelKey(ref: JSONObject) = ref.getString("providerID") + "/" + ref.getString("id")
    fun modelRef(id: String, variant: String = ""): JSONObject {
        require(id.contains('/')) { tr("请选择 OpenCode 提供的模型", "Select a model provided by OpenCode") }
        return obj("providerID" to id.substringBefore('/'), "id" to id.substringAfter('/')).apply { if (variant.isNotBlank()) put("variant", variant) }
    }
    fun models(rows: JSONArray): List<ModelOption> = rows.objects().filter { it.optBoolean("enabled") }.map { m ->
        ModelOption(modelKey(m), m.optString("name", m.getString("id")),
            m.optJSONArray("variants")?.objects().orEmpty().map { it.getString("id") },
            "image" in m.optJSONObject("capabilities")?.optJSONArray("input")?.strings().orEmpty())
    }
    fun agents(rows: JSONArray): List<RequestChoice> = rows.objects()
        .filter { !it.optBoolean("hidden", false) && it.optString("mode") in setOf("primary", "all") }
        .map { RequestChoice(it.getString("id"), it.optString("name", it.getString("id")), it.optString("description")) }
    private fun fileResource(file: JSONObject): MediaResource? {
        val mime = file.optString("mime", file.optString("mimeType"))
        val source = file.stringOrNull("uri")
            ?: file.optJSONObject("source")?.stringOrNull("uri")
            ?: file.optJSONObject("source")?.stringOrNull("path")
            ?: file.stringOrNull("url")
            ?: file.stringOrNull("path")
            ?: file.stringOrNull("data")?.takeIf { it.isNotBlank() }?.let {
                if (it.startsWith("data:")) it else "data:${mime.ifBlank { "application/octet-stream" }};base64,$it"
            }
            ?: return null
        if (!MediaProjection.isAllowedProjectedSource(source)) return null
        return MediaResource(source, file.optString("name"), mime)
    }
    private val syntheticSavedMediaRegex = Regex(
        """(?:Saved\s+(?:image|video)\s*(?::|to|at)\s*|saved\s+(?:to|at)\s+)([^\r\n]+?)(?:\s+\([^\r\n)]*\))?\.?(?=$|\r|\n)""",
        RegexOption.IGNORE_CASE,
    )
    private val mediaExtensionRegex = Regex(
        """\.(?:png|jpe?g|webp|gif|bmp|avif|mp4|webm|mov|mkv|avi|m4v)$""",
        RegexOption.IGNORE_CASE,
    )
    private fun extractSyntheticMedia(text: String, metaPath: String, isVideo: Boolean): List<MediaResource> {
        val paths = LinkedHashSet<String>()
        syntheticSavedMediaRegex.findAll(text).forEach { match ->
            val cand = match.groupValues[1].trim().trimEnd('.', ',', ';', ')', '"', '\'', '`')
            if (cand.isNotBlank()) paths.add(cand)
        }
        if (paths.isEmpty()) {
            text.lineSequence().forEach { line ->
                val trimmed = line.trim().trim('"', '\'', '`').trimEnd('.', ',', ';')
                if ((trimmed.startsWith("/") || trimmed.startsWith("file://")) && mediaExtensionRegex.containsMatchIn(trimmed)) {
                    paths.add(trimmed)
                }
            }
        }
        if (paths.isEmpty() && metaPath.isNotBlank() && mediaExtensionRegex.containsMatchIn(metaPath)) {
            paths.add(metaPath)
        }
        val defaultMime = if (isVideo) "video/*" else "image/*"
        return paths.filter(MediaProjection::isAllowedProjectedSource).map { path ->
            MediaResource(path, path.substringAfterLast('/'), defaultMime)
        }
    }
    private fun extractMetadataPatch(metadata: JSONObject?): String {
        val files = metadata?.optJSONArray("files") ?: return ""
        val patches = ArrayList<String>(files.length())
        for (i in 0 until files.length()) {
            val patch = files.optJSONObject(i)?.optString("patch").orEmpty().trim()
            if (patch.isNotEmpty()) patches.add(patch)
        }
        return patches.joinToString("\n\n")
    }
    private fun normalizeEpochMs(raw: Long): Long = when {
        raw < 1_000_000_000L -> 0L
        raw < 10_000_000_000L -> raw * 1000L
        raw > 10_000_000_000_000L -> raw / 1000L
        else -> raw
    }
    private fun JSONObject?.epochMs(vararg keys: String): Long {
        if (this == null) return 0L
        for (k in keys) {
            val v = normalizeEpochMs(optLong(k, 0L))
            if (v > 0L) return v
        }
        return 0L
    }
    fun message(m: JSONObject): List<ConversationItem> {
        val id = m.getString("id")
        val mTime = m.optJSONObject("time")
        val mCreated = mTime.epochMs("created")
        val mCompleted = mTime.epochMs("completed")
        return when (m.optString("type")) {
            "user" -> {
                val files = m.optJSONArray("files")?.objects().orEmpty()
                listOf(ConversationItem(id, "user", m.optString("text"), media = files.mapNotNull(::fileResource),
                    userContent = if (m.optJSONObject("metadata")?.optString("source") == "subagent") UserMessageContent()
                        else UserMessageContent(m.optString("text"), files.map {
                            val resolved = fileResource(it)
                            val kind = if (resolved?.mimeType?.startsWith("image/") == true) tr("图片", "Image") else tr("文件", "File")
                            SessionTitlePolicy.attachment(kind, resolved?.source, it.stringOrNull("name"))
                        }),
                    timestampMs = mCreated))
            }
            "assistant" -> m.optJSONArray("content")?.objects().orEmpty().mapIndexed { index, part ->
                val key = "$id:$index"
                val done = m.optJSONObject("time")?.has("completed") == true
                val pTime = part.optJSONObject("time")
                when (part.optString("type")) {
                    "text" -> {
                        val textTs = pTime.epochMs("start", "created").let { if (it > 0L) it else if (index == 0) mCreated else 0L }
                        ConversationItem(key, "assistant", part.optString("text"), timestampMs = textTs)
                    }
                    "reasoning" -> {
                        val rStart = pTime.epochMs("start", "created").let { if (it > 0L) it else mCreated }
                        val rEnd = pTime.epochMs("end", "completed").let { if (it > 0L) it else if (done) mCompleted else 0L }
                        val reasoningDone = done || (pTime != null && (
                            (!pTime.isNull("end") && pTime.optLong("end", 0L) > 0L) ||
                                (!pTime.isNull("completed") && (pTime.optLong("completed", 0L) > 0L || pTime.optBoolean("completed", false)))
                            ))
                        ConversationItem(key, "tool", tr("思考", "Thought"), part.optString("text"), kind = "reasoning",
                            outcome = if (reasoningDone) "succeeded" else "running",
                            timestampMs = rStart, completedAtMs = rEnd)
                    }
                    "tool" -> {
                        val state = part.optJSONObject("state") ?: JSONObject()
                        val status = state.optString("status")
                        val output = state.optJSONArray("content")?.objects().orEmpty()
                            .map { it.stringOrNull("text") ?: MediaProjection.display(it) }
                            .filter { it.isNotBlank() }
                            .joinToString("\n")
                            .ifBlank { state.stringOrNull("output").orEmpty() }
                        val metadataPatch = extractMetadataPatch(state.optJSONObject("metadata"))
                        val primaryDetail = metadataPatch.ifBlank { output }
                        val sTime = state.optJSONObject("time")
                        val tStart = pTime.epochMs("start", "created", "ran").let {
                            if (it > 0L) it else sTime.epochMs("start", "created").let { s -> if (s > 0L) s else mCreated }
                        }
                        val settled = status == "completed" || status == "error"
                        val tEnd = if (settled) pTime.epochMs("end", "completed").let {
                            if (it > 0L) it else sTime.epochMs("end", "completed").let { s -> if (s > 0L) s else if (done) mCompleted else 0L }
                        } else 0L
                        val parsedTodo = part.optString("name") == "todowrite" && status != "error" && parseTodoEntries(state) != null
                        ConversationItem("$id:tool:${part.getString("id")}", "tool", part.optString("name"),
                            detail = listOf(primaryDetail, state.optJSONObject("error")?.optString("message").orEmpty()).filter { it.isNotBlank() }.joinToString("\n"),
                            status = status, media = MediaProjection.blocks(state.opt("content")), kind = if (parsedTodo) "task_plan" else "tool", input = state.optJSONObject("input")?.toString(2).orEmpty(),
                            toolName = part.stringOrNull("name").orEmpty(),
                            outcome = when (status) { "completed" -> "succeeded"; "error" -> "failed"; else -> "running" },
                            timestampMs = tStart, completedAtMs = tEnd)
                    }
                    else -> {
                        val blocks = MediaProjection.blocks(part)
                        ConversationItem(key, "assistant", "", media = blocks,
                            detail = if (blocks.isEmpty()) MediaProjection.display(part) else "", kind = "attachment",
                            timestampMs = pTime.epochMs("start", "created").let { if (it > 0L) it else mCreated })
                    }
                }
            } + listOfNotNull(m.optJSONObject("error")?.let {
                ConversationItem("$id:error", "tool", tr("执行失败", "Execution failed"), it.optString("message", it.toString()), outcome = "failed",
                    timestampMs = if (mCompleted > 0L) mCompleted else mCreated)
            })
            "idle" -> listOfNotNull(m.optJSONObject("error")?.let {
                ConversationItem(id, "tool", tr("执行失败", "Execution failed"), it.optString("message", it.toString()), outcome = "failed",
                    timestampMs = if (mCompleted > 0L) mCompleted else mCreated)
            })
            "compaction" -> listOf(ConversationItem(id, "tool", tr("上下文压缩", "Context compaction"), m.optString("summary"), kind = "compaction",
                timestampMs = mCreated, completedAtMs = if (mCompleted > 0L) mCompleted else mCreated))
            "synthetic" -> {
                val meta = m.optJSONObject("metadata")
                val source = meta?.optString("source").orEmpty()
                if (source == "subagent") emptyList()
                else {
                    val body = m.optString("text").trim()
                    val state = meta?.optString("state").orEmpty()
                    val outcome = when (state) {
                        "error", "failed" -> "failed"
                        "cancelled", "aborted" -> "cancelled"
                        "running", "pending" -> "running"
                        else -> "succeeded"
                    }
                    val doneAt = if (outcome == "running") 0L else if (mCompleted > 0L) mCompleted else mCreated
                    when (source) {
                        "generate_image", "generate_video" -> {
                            val media = extractSyntheticMedia(body, meta?.stringOrNull("path").orEmpty().trim(), source == "generate_video")
                            if (media.isNotEmpty()) {
                                listOf(ConversationItem(id, "assistant", body, media = media, kind = "attachment", status = "completed", timestampMs = mCreated))
                            } else if (body.isNotEmpty()) {
                                listOf(ConversationItem(id, "tool", source, detail = body, status = state, kind = "tool", toolName = source, outcome = outcome, timestampMs = mCreated, completedAtMs = doneAt))
                            } else emptyList()
                        }
                        "shell" -> {
                            val command = meta?.stringOrNull("command").orEmpty().trim()
                            if (command.isEmpty() && body.isEmpty()) emptyList()
                            else listOf(ConversationItem(id, "tool", command.ifEmpty { tr("后台命令", "Background shell") }, detail = body, status = state, kind = "tool",
                                toolName = "shell", toolKind = "execute", input = if (command.isNotEmpty()) obj("command" to command).toString() else "",
                                outcome = outcome, timestampMs = mCreated, completedAtMs = doneAt))
                        }
                        else -> if (body.isEmpty()) emptyList()
                        else listOf(ConversationItem(id, "tool", source.ifBlank { tr("系统通知", "Notice") }, detail = body, status = state, kind = "notice",
                            outcome = outcome, timestampMs = mCreated, completedAtMs = doneAt))
                    }
                }
            }
            "shell" -> {
                val meta = m.optJSONObject("metadata")
                val command = (m.stringOrNull("command") ?: meta?.stringOrNull("command")).orEmpty().trim()
                val output = (m.stringOrNull("output") ?: m.stringOrNull("text")).orEmpty()
                val exitCode = if (m.has("exitCode") && !m.isNull("exitCode")) m.optInt("exitCode") else null
                val status = m.optString("status")
                val outcome = when {
                    status == "running" || status == "pending" -> "running"
                    status == "error" || status == "failed" || (exitCode != null && exitCode != 0) -> "failed"
                    status == "cancelled" || status == "aborted" -> "cancelled"
                    else -> "succeeded"
                }
                if (command.isEmpty() && output.isBlank()) emptyList()
                else listOf(ConversationItem(id, "tool", command.ifEmpty { "shell" }, detail = output, status = status, kind = "tool",
                    toolName = "shell", toolKind = "execute", input = if (command.isNotEmpty()) obj("command" to command).toString() else "",
                    outcome = outcome, timestampMs = mCreated,
                    completedAtMs = if (outcome == "running") 0L else if (mCompleted > 0L) mCompleted else mCreated,
                    commandExitCode = exitCode))
            }
            "skill" -> {
                val meta = m.optJSONObject("metadata")
                val skillName = (m.stringOrNull("name") ?: meta?.stringOrNull("name") ?: m.stringOrNull("skill")).orEmpty().trim()
                val body = m.optString("text").trim()
                if (skillName.isEmpty() && body.isEmpty()) emptyList()
                else listOf(ConversationItem(id, "tool", if (skillName.isNotEmpty()) "Skill · $skillName" else "Skill", detail = body, kind = "notice",
                    outcome = "succeeded", timestampMs = mCreated, completedAtMs = if (mCompleted > 0L) mCompleted else mCreated))
            }
            "system" -> {
                val body = m.optString("text").trim()
                if (body.isEmpty()) emptyList()
                else listOf(ConversationItem(id, "tool", tr("系统消息", "System"), detail = body, kind = "notice",
                    outcome = "succeeded", timestampMs = mCreated, completedAtMs = if (mCompleted > 0L) mCompleted else mCreated))
            }
            else -> emptyList()
        }
    }
    fun subAgents(messages: List<JSONObject>, childSnapshots: Map<String, JSONObject> = emptyMap(),
        activeIds: Set<String> = emptySet(), parentId: String? = null): List<SubAgentState> {
        val lastCallAt = mutableMapOf<String, Long>()
        val terminalAt = mutableMapOf<String, Long>()
        val agents = linkedMapOf<String, SubAgentState>()
        messages.forEach { message ->
            val messageId = message.optString("id")
            message.optJSONArray("content")?.objects().orEmpty().filter { it.optString("type") == "tool" && it.optString("name") == "subagent" }.forEach partLoop@ { part ->
                val state = part.optJSONObject("state") ?: JSONObject()
                val metadata = state.optJSONObject("metadata") ?: JSONObject()
                val id = metadata.stringOrNull("sessionID") ?: return@partLoop
                val old = agents[id] ?: SubAgentState(id)
                val input = state.optJSONObject("input") ?: JSONObject()
                val native = metadata.optString("status")
                val time = part.optJSONObject("time")
                lastCallAt[id] = time?.optLong("ran", time.optLong("created")) ?: message.optJSONObject("time")?.optLong("created") ?: 0L
                if (native == "completed" && state.optString("status") != "error") terminalAt[id] = time?.optLong("completed", time.optLong("created")) ?: 0L
                agents[id] = old.copy(itemId = old.itemId.ifEmpty { "$messageId:tool:${part.getString("id")}" },
                    role = input.stringOrNull("agent") ?: old.role, task = input.stringOrNull("prompt") ?: old.task,
                    name = input.stringOrNull("description") ?: old.name,
                    status = if (state.optString("status") == "error") "unknown" else when (native) { "running" -> "running"; "completed" -> "succeeded"; else -> old.status },
                    nativeStatus = native.ifEmpty { old.nativeStatus },
                    detail = (state.optJSONArray("content")?.objects().orEmpty().mapNotNull { it.stringOrNull("text") } +
                        listOfNotNull(state.optJSONObject("error")?.stringOrNull("message"))).joinToString("\n"))
            }
            val meta = message.optJSONObject("metadata")
            if (meta?.optString("source") == "subagent") {
                val id = meta.stringOrNull("childID") ?: return@forEach
                val old = agents[id] ?: SubAgentState(id, itemId = messageId)
                val native = meta.optString("state")
                if (native in setOf("completed", "error", "cancelled")) terminalAt[id] = message.optJSONObject("time")?.optLong("created") ?: 0L
                agents[id] = old.copy(role = meta.stringOrNull("agent") ?: old.role,
                    nativeStatus = native, status = when (native) { "completed" -> "succeeded"; "error" -> "failed"; "cancelled" -> "cancelled"; "running" -> "running"; else -> "unknown" })
            }
        }
        if (parentId != null) {
            childSnapshots.values.forEach { child ->
                val id = child.stringOrNull("id") ?: return@forEach
                if (child.optString("parentID") == parentId && id !in agents) {
                    agents[id] = SubAgentState(
                        id = id,
                        name = child.stringOrNull("title")?.takeIf { it.isNotBlank() } ?: tr("子代理", "Sub-agent"),
                        role = child.stringOrNull("agent")?.takeIf { it.isNotBlank() } ?: "subagent",
                    )
                }
            }
        }
        return agents.values.map { agent ->
            val child = childSnapshots[agent.id]?.takeIf { it.optString("id") == agent.id && (parentId == null || it.optString("parentID") == parentId) }
                ?: return@map agent
            val enriched = agent.copy(
                name = agent.name.ifBlank { child.stringOrNull("title").orEmpty() },
                role = agent.role.ifBlank { child.stringOrNull("agent").orEmpty() },
            )
            if (agent.id in activeIds) return@map enriched.copy(status = "running", nativeStatus = "active", detail = if (agent.status in setOf("succeeded", "failed", "cancelled")) "" else agent.detail)
            val time = child.optJSONObject("time")
            val busyAt = time?.let { if (it.has("busy")) it.optLong("busy") else null }
            val idleAt = time?.let { if (it.has("idle")) it.optLong("idle") else null }
            if (busyAt != null && (idleAt == null || busyAt > idleAt)) return@map enriched.copy(status = "running", nativeStatus = "active", detail = if (agent.status in setOf("succeeded", "failed", "cancelled")) "" else agent.detail)
            if (agent.status in setOf("succeeded", "failed", "cancelled") && (idleAt == null || idleAt <= (terminalAt[agent.id] ?: 0L))) return@map enriched
            if (idleAt == null || idleAt < (lastCallAt[agent.id] ?: 0L)) return@map enriched.copy(status = "unknown")
            val native = child.optString("outcome")
            enriched.copy(status = when (native) { "succeeded" -> "succeeded"; "failed" -> "failed"; "interrupted" -> "cancelled"; else -> "unknown" }, nativeStatus = native)
        }
    }
    fun childLifecycleEvent(event: JSONObject, childIds: Set<String>, parentId: String? = null): Boolean {
        val type = event.optString("type")
        val data = event.optJSONObject("data") ?: return false
        if (parentId != null && type in setOf("session.created", "session.forked") && data.optString("parentID") == parentId) {
            return true
        }
        return data.optString("sessionID") in childIds && type in setOf(
            "session.execution.started", "session.execution.succeeded", "session.execution.failed",
            "session.execution.interrupted", "session.idle", "session.renamed", "session.deleted",
        )
    }

    fun queue(rows: JSONArray): List<QueueEntry> = rows.objects().map { row ->
        val user = row.optString("type") == "user"
        QueueEntry(row.getString("id"), row.optJSONObject("payload")?.optString("text")?.takeIf { it.isNotBlank() } ?: when(row.optString("type")) { "compaction" -> tr("压缩上下文", "Compact context"); "move" -> tr("切换工作目录", "Change working directory"); else -> tr("原生待发任务", "Native queued task") },
            if (row.optString("delivery") == "steer") tr("等待追加", "Pending steer") else tr("已排队", "Queued"), canEdit = false, canSteer = user, canRemove = user,
            clientUserMessageId = row.getString("id").takeIf { user })
    }
    fun permission(row: JSONObject) = UserRequest("permission:" + row.getString("id"), tr("OpenCode 权限请求", "OpenCode permission request"),
        listOf(row.optString("action"), row.optJSONArray("resources")?.strings().orEmpty().joinToString("\n"), row.optString("message")).filter { it.isNotBlank() }.joinToString("\n\n"),
        listOf(RequestChoice("once", tr("允许一次", "Allow once")), RequestChoice("always", tr("记住并允许", "Always allow")), RequestChoice("reject", tr("拒绝", "Reject"))))
    fun supportsForm(row: JSONObject) = row.getJSONArray("fields").objects().all {
        it.optString("type") in listOf("string", "number", "integer", "boolean", "multiselect") && !it.optBoolean("hidden") && it.optJSONArray("when").let { a -> a == null || a.length() == 0 }
    }
    fun promptFiles(text: String, images: List<StoredImage>, cwd: String): JSONArray {
        val files = JSONArray()
        if ('\u0000' in cwd) return files
        val base = cwd.ifBlank { "/" }
        val seen = LinkedHashSet<String>()
        for (img in images) {
            if (img.path.isBlank() || '\u0000' in img.path) continue
            val raw = if (img.path.startsWith('/')) img.path else "$base/${img.path}"
            val norm = runCatching { Paths.get(raw).normalize().toString() }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            if (seen.add(norm)) {
                val uri = URI("file", "", norm, null).toASCIIString()
                files.put(obj("uri" to uri, "name" to img.name.ifBlank { norm.substringAfterLast('/') }))
            }
        }
        for (norm in CodexProjection.mentionedPaths(text, cwd)) {
            if (seen.add(norm)) {
                val uri = URI("file", "", norm, null).toASCIIString()
                files.put(obj("uri" to uri, "name" to norm.substringAfterLast('/')))
            }
        }
        return files
    }
    fun form(row: JSONObject): UserRequest {
        if (!supportsForm(row)) return UserRequest("form:" + row.getString("id"), row.optString("title", "Answer"), tr("该原生表单包含条件或外部字段，请在官方终端回答。", "This native form has conditional or external fields; answer it in the official terminal."))
        return UserRequest("form:" + row.getString("id"), row.optString("title", "Answer"), "", questions = row.getJSONArray("fields").objects().map { f ->
            val isBoolean = f.optString("type") == "boolean"
            val opts = if (isBoolean) emptyList() else f.optJSONArray("options")?.objects().orEmpty()
            RequestQuestion(
                id = f.getString("key"),
                header = f.optString("title", f.getString("key")),
                prompt = f.optString("description"),
                options = if (isBoolean) listOf(tr("是", "Yes"), tr("否", "No")) else opts.map { it.optString("label", it.getString("value")) },
                multiple = f.optString("type") == "multiselect",
                allowOther = !isBoolean && (f.optBoolean("custom") || !f.has("options")),
                required = f.optBoolean("required"),
                optionValues = if (opts.isEmpty()) emptyList() else List(opts.size) { "\u0000opt:$it" },
            )
        }, skipChoice = "skip")
    }
    fun formReply(row: JSONObject, answers: Map<String, List<String>>): JSONObject {
        check(supportsForm(row))
        val answer = JSONObject()
        row.getJSONArray("fields").objects().forEach { f ->
            val key = f.getString("key"); val values = answers[key].orEmpty()
            val options = f.optJSONArray("options")?.objects().orEmpty()
            val mapped = values.map { value ->
                when {
                    value.startsWith("\u0000opt:") -> {
                        val idx = value.removePrefix("\u0000opt:").toIntOrNull()
                        require(idx != null && idx in options.indices) { tr("选项索引无效", "Invalid option index") }
                        options[idx].getString("value")
                    }
                    value.startsWith("\u0000raw:") -> value.removePrefix("\u0000raw:")
                    else -> {
                        val matches = options.filter { it.optString("label", it.getString("value")) == value }
                        when {
                            matches.size > 1 -> throw IllegalArgumentException(tr("选项标签重复，无法按标签唯一定位", "Duplicate option labels; cannot disambiguate by label"))
                            matches.size == 1 -> matches[0].getString("value")
                            else -> value
                        }
                    }
                }
            }
            if (mapped.isEmpty() && !f.optBoolean("required")) return@forEach
            require(mapped.isNotEmpty()) { tr("请填写 ${f.optString("title", key)}", "Please fill in ${f.optString("title", key)}") }
            answer.put(key, when (f.getString("type")) {
                "boolean" -> when (mapped.first()) { "是", "Yes", "yes", "true" -> true; "否", "No", "no", "false" -> false; else -> error(tr("请选择是或否", "Please select Yes or No")) }
                "integer" -> mapped.first().toLongOrNull() ?: error(tr("请输入整数", "Please enter an integer"))
                "number" -> mapped.first().toDoubleOrNull()?.takeIf { it.isFinite() } ?: error(tr("请输入有效数字", "Please enter a valid number"))
                "multiselect" -> JSONArray(mapped)
                else -> mapped.first()
            })
        }
        return obj("answer" to answer)
    }
    private fun parseTodoEntries(state: JSONObject): List<TaskPlanEntry>? {
        val rawTodos = state.optJSONObject("metadata")?.optJSONArray("todos")
            ?: state.optJSONObject("output")?.optJSONArray("todos")
            ?: state.optJSONObject("input")?.optJSONArray("todos")
            ?: return null
        val entries = ArrayList<TaskPlanEntry>(rawTodos.length())
        for (i in 0 until rawTodos.length()) {
            val row = rawTodos.optJSONObject(i) ?: return null
            val text = (row.stringOrNull("content") ?: row.stringOrNull("title") ?: row.stringOrNull("description"))?.trim().orEmpty()
            if (text.isEmpty()) return null
            entries.add(
                TaskPlanEntry(
                    text = text,
                    status = NativeCliProjection.parseTaskPlanStatus(row.stringOrNull("status")),
                    priority = row.stringOrNull("priority").orEmpty(),
                ),
            )
        }
        return entries
    }
    fun taskPlan(messages: List<JSONObject>, previous: TaskPlan? = null): TaskPlan? {
        var userOrdinal = 0
        var latest: TaskPlan? = null
        messages.forEach { message ->
            when (message.optString("type")) {
                "user" -> {
                    if (message.optJSONObject("metadata")?.optString("source") != "subagent") {
                        userOrdinal++
                    }
                }
                "assistant" -> {
                    val messageId = message.optString("id")
                    message.optJSONArray("content")?.objects().orEmpty().forEach { part ->
                        if (part.optString("type") != "tool" || part.optString("name") != "todowrite") return@forEach
                        val state = part.optJSONObject("state") ?: return@forEach
                        if (state.optString("status") == "error") return@forEach
                        val entries = parseTodoEntries(state) ?: return@forEach
                        latest = if (entries.isEmpty()) null else TaskPlan(
                            source = "openCodeTodo",
                            entries = entries,
                            sourceItemId = "$messageId:tool:${part.optString("id")}",
                            turnOrdinal = userOrdinal,
                            knownStatus = true,
                        )
                    }
                }
            }
        }
        val fresh = latest ?: return null
        return if (previous != null && previous == fresh) previous else fresh
    }
    fun metrics(session: JSONObject, messages: List<JSONObject> = emptyList(), models: JSONArray = JSONArray()): List<Metric> =
        OpenCodeUsage.metrics(session, messages, models)
}
