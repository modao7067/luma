package io.github.modao7067.luma.gui.session

import io.github.modao7067.luma.gui.i18n.tr

import android.content.Context
import android.util.AtomicFile
import io.github.modao7067.luma.gui.agent.obj
import io.github.modao7067.luma.gui.agent.objects
import io.github.modao7067.luma.gui.agent.stringOrNull
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SessionRecord(
    val id: String, var title: String, val environment: String, var cwd: String,
    var model: String = "", var effort: String = "", var threadId: String? = null,
    var draft: String = "", var creationUnknown: Boolean = false,
    var submissionId: String? = null, var submissionText: String? = null,
    val images: MutableList<StoredImage> = mutableListOf(),
    var submissionImages: List<String> = emptyList(),
    var needsName: Boolean = threadId == null,
    var requireLoaded: Boolean = false,
    var queueTransfer: String? = null,
    val cli: String = "Codex",
    val skills: MutableList<DraftSkill> = mutableListOf(),
    var submissionSkills: List<String> = emptyList(),
    val useNativeTitle: Boolean = false,
    var draftRevision: Long = 0,
    var submissionDraftRevision: Long = 0,
    var submissionState: String = "unknown",
    var submissionDeadlineMs: Long = 0,
    var submissionRecovery: String = "",
    var submissionImageData: List<StoredImage> = emptyList(),
    var submissionSkillData: List<DraftSkill> = emptyList(),
    val deliveryResults: MutableMap<String, String> = linkedMapOf(),
    var manualTitle: String? = title.trim().takeIf { !useNativeTitle && it.isNotEmpty() && !SessionTitlePolicy.isUnnamed(it) },
    var nativeTitle: String? = title.takeIf { useNativeTitle && !SessionTitlePolicy.isUnnamed(it) }?.let { SessionTitlePolicy.validNativeTitle(cli, it) },
    var messageTitle: String? = null,
    val initialNativeTitle: String? = title.trim().takeIf { needsName && !useNativeTitle && it.isNotEmpty() },
    var submissionExternal: Boolean = false,
    var nativeProtocol: String? = null,
    val submissions: MutableList<StoredSubmission> = mutableListOf(),
    var externalSocket: String? = null,
    val queueDismissals: MutableList<StoredQueueDismissal> = mutableListOf(),
    var observationRequired: Boolean = false,
    val receiptRecoveryRequired: MutableSet<String> = linkedSetOf(),
    val dismissedAsyncQuestionItems: MutableSet<String> = linkedSetOf(),
    var lastActiveAt: Long = 0L,
    var unread: Boolean = false,
    val processDurations: MutableMap<String, Long> = linkedMapOf(),
    var initialPermission: String = "",
    var initialPreset: String = "",
    var boundCwd: String? = cwd,
    var pendingRebind: StoredPendingRebind? = null,
)
data class StoredPendingRebind(
    val targetCwd: String,
    val previousThreadId: String? = null,
    val previousBoundCwd: String? = null,
    val stage: String = STAGE_DESTROY_OLD,
    val model: String = "",
    val effort: String = "",
    val speed: String = "",
    val permission: String = "",
    val permissionGroups: Map<String, String> = emptyMap(),
    val planMode: Boolean = false,
    val preset: String = "",
) {
    companion object {
        const val STAGE_DESTROY_OLD = "destroy_old"
        const val STAGE_CONNECT_NEW = "connect_new"
        const val STAGE_APPLY_CONFIG = "apply_config"
    }
}
data class StoredSubmission(
    val id: String, val text: String, val images: List<StoredImage> = emptyList(), val skills: List<DraftSkill> = emptyList(),
    val external: Boolean = false, val draftRevision: Long = 0, var state: String = "pending",
    var nativeQueued: Boolean = false, val settings: Map<String, String> = emptyMap(),
    var queuePresentation: Boolean = false, var nativeConsumed: Boolean = false,
    var dismissed: Boolean = false, var nativeQueueId: String? = null,
    var takebackId: String? = null, var takebackState: String = "", var takebackDraftRevision: Long = 0,
    var restoredToComposer: Boolean = false,
    var livePendingObserved: Boolean = false,
    var baselineNativeUserIds: Set<String>? = null,
    var matchedNativeUserId: String? = null,
    var durablePersisted: Boolean = true,
    var unsavedBlockedSeq: Long = 0L,
    var nativeDispatched: Boolean = false,
    var localAttemptToken: Long = 0L,
)
data class StoredQueueDismissal(val id: String, val clientUserMessageId: String? = null,
    var nativeQueueId: String? = null, var hostOwned: Boolean = false, var state: String = "waiting")
data class StoredImage(val id: String, val uri: String, val path: String, val name: String)
internal fun SessionRecord.snapshot(): SessionRecord = copy(
    images = images.toMutableList(),
    submissionImages = submissionImages.toList(),
    skills = skills.toMutableList(),
    submissionSkills = submissionSkills.toList(),
    submissionImageData = submissionImageData.toList(),
    submissionSkillData = submissionSkillData.toList(),
    deliveryResults = LinkedHashMap(deliveryResults),
    submissions = submissions.map {
        it.copy(
            images = it.images.toList(),
            skills = it.skills.toList(),
            settings = LinkedHashMap(it.settings),
            baselineNativeUserIds = it.baselineNativeUserIds?.toSet(),
        )
    }.toMutableList(),
    queueDismissals = queueDismissals.map { it.copy() }.toMutableList(),
    receiptRecoveryRequired = LinkedHashSet(receiptRecoveryRequired),
    dismissedAsyncQuestionItems = LinkedHashSet(dismissedAsyncQuestionItems),
    processDurations = LinkedHashMap(processDurations),
    pendingRebind = pendingRebind?.let { it.copy(permissionGroups = LinkedHashMap(it.permissionGroups)) },
)
internal fun SessionNavigation.snapshot(): SessionNavigation = SessionNavigation(
    initialized = initialized,
    selectedId = selectedId,
    blank = BlankSessionDraft(
        key = blank.key,
        cli = blank.cli,
        cwd = blank.cwd,
        text = blank.text,
        images = blank.images.toMutableList(),
        skills = blank.skills.toMutableList(),
    ),
)
private fun JSONObject.toStoredImage(): StoredImage =
    StoredImage(getString("id"), getString("uri"), getString("path"), getString("name"))

private fun JSONObject.toDraftSkill(): DraftSkill =
    DraftSkill(getString("id"), getString("name"), getString("path"))

private fun StoredImage.toJson(): JSONObject =
    obj("id" to id, "uri" to uri, "path" to path, "name" to name)

private fun DraftSkill.toJson(): JSONObject =
    obj("id" to id, "name" to name, "path" to path)

internal fun decodeSessionIndex(root: JSONObject): List<SessionRecord> {
    require(root.optInt("version") == 1) { tr("会话索引版本不兼容，原文件已保留", "Incompatible session index version; original file preserved") }
    return root.getJSONArray("sessions").objects().mapIndexed { index, value ->
        SessionRecord(value.getString("id"), value.getString("title"), value.getString("environment"), value.getString("cwd"),
            value.optString("model"), value.optString("effort"), value.stringOrNull("threadId"), value.optString("draft"),
            value.optBoolean("creationUnknown"), value.stringOrNull("submissionId"), value.stringOrNull("submissionText"),
            value.optJSONArray("images")?.objects()?.map { it.toStoredImage() }?.toMutableList() ?: mutableListOf(),
            value.optJSONArray("submissionImages")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
            value.optBoolean("needsName", value.stringOrNull("threadId") == null), value.optBoolean("requireLoaded"), value.stringOrNull("queueTransfer"), value.optString("cli", "Codex"),
            value.optJSONArray("skills")?.objects()?.map { it.toDraftSkill() }?.toMutableList() ?: mutableListOf(),
            value.optJSONArray("submissionSkills")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(), value.optBoolean("useNativeTitle"),
            draftRevision = value.optLong("draftRevision"), submissionDraftRevision = value.optLong("submissionDraftRevision"),
            submissionState = value.optString("submissionState", "unknown"), submissionDeadlineMs = value.optLong("submissionDeadlineMs"),
            submissionRecovery = value.optString("submissionRecovery"),
            submissionImageData = value.optJSONArray("submissionImageData")?.objects()?.map { it.toStoredImage() }.orEmpty(),
            submissionSkillData = value.optJSONArray("submissionSkillData")?.objects()?.map { it.toDraftSkill() }.orEmpty(),
            submissionExternal = value.optBoolean("submissionExternal"),
            nativeProtocol = value.stringOrNull("nativeProtocol"),
            externalSocket = value.stringOrNull("externalSocket"),
            receiptRecoveryRequired = value.optJSONArray("receiptRecoveryRequired")?.let { a ->
                (0 until a.length()).map { a.getString(it) }.toMutableSet()
            } ?: linkedSetOf(),
            dismissedAsyncQuestionItems = value.optJSONArray("dismissedAsyncQuestionItems")?.let { a ->
                (0 until a.length()).map { a.getString(it) }.toMutableSet()
            } ?: linkedSetOf(),
            lastActiveAt = value.optLong("lastActiveAt", 0L).let { if (it > 0L) it else (index + 1).toLong() },
            unread = value.optBoolean("unread", false),
            observationRequired = if (value.has("observationRequired")) value.optBoolean("observationRequired")
                else value.stringOrNull("threadId") != null,
            initialNativeTitle = value.stringOrNull("initialNativeTitle") ?: value.getString("title").trim().takeIf {
                !value.has("initialNativeTitle") && value.optBoolean("needsName", value.stringOrNull("threadId") == null) &&
                    !value.optBoolean("useNativeTitle") && it.isNotEmpty()
            },
            initialPermission = value.optString("initialPermission"),
            initialPreset = value.optString("initialPreset"),
            boundCwd = if (value.has("boundCwd")) value.stringOrNull("boundCwd") else value.getString("cwd"),
            pendingRebind = value.optJSONObject("pendingRebind")?.let { pr ->
                val groups = linkedMapOf<String, String>()
                pr.optJSONObject("permissionGroups")?.let { g ->
                    g.keys().forEach { k ->
                        val v = g.optString(k)
                        if (k.isNotBlank() && v.isNotBlank()) groups[k] = v
                    }
                }
                val rawStage = pr.optString("stage", StoredPendingRebind.STAGE_DESTROY_OLD)
                val normalizedStage = when (rawStage) {
                    StoredPendingRebind.STAGE_DESTROY_OLD,
                    StoredPendingRebind.STAGE_CONNECT_NEW,
                    StoredPendingRebind.STAGE_APPLY_CONFIG -> rawStage
                    else -> StoredPendingRebind.STAGE_DESTROY_OLD
                }
                StoredPendingRebind(
                    targetCwd = pr.optString("targetCwd").ifBlank { value.getString("cwd") },
                    previousThreadId = pr.stringOrNull("previousThreadId"),
                    previousBoundCwd = pr.stringOrNull("previousBoundCwd"),
                    stage = normalizedStage,
                    model = pr.optString("model"),
                    effort = pr.optString("effort"),
                    speed = pr.optString("speed"),
                    permission = pr.optString("permission"),
                    permissionGroups = groups,
                    planMode = pr.optBoolean("planMode"),
                    preset = pr.optString("preset"),
                )
            }).also { record ->
                if (value.has("manualTitle")) record.manualTitle = value.stringOrNull("manualTitle")?.takeIf { it.isNotBlank() }
                if (value.has("nativeTitle")) record.nativeTitle = SessionTitlePolicy.validNativeTitle(record.cli, value.stringOrNull("nativeTitle"))
                record.messageTitle = value.stringOrNull("messageTitle")?.takeIf { it.isNotBlank() }
                value.optJSONArray("queueDismissals")?.objects()?.forEach { item ->
                    record.queueDismissals += StoredQueueDismissal(item.getString("id"), item.stringOrNull("clientUserMessageId"),
                        item.stringOrNull("nativeQueueId"), item.optBoolean("hostOwned"), item.optString("state", "waiting"))
                }
                value.optJSONArray("submissions")?.objects()?.forEach { item ->
                    val dismissed = item.optBoolean("dismissed")
                    val rawState = item.optString("state", "unknown")
                    val normalizedState = if (rawState == "pending" && !dismissed) "unknown" else rawState
                    record.submissions += StoredSubmission(item.getString("id"), item.getString("text"),
                        item.optJSONArray("images")?.objects()?.map { it.toStoredImage() }.orEmpty(),
                        item.optJSONArray("skills")?.objects()?.map { it.toDraftSkill() }.orEmpty(),
                        item.optBoolean("external"), item.optLong("draftRevision"), normalizedState,
                        item.optBoolean("nativeQueued"), item.optJSONObject("settings")?.let { settings -> settings.keys().asSequence().associateWith { settings.getString(it) } }.orEmpty(),
                        item.optBoolean("queuePresentation"), item.optBoolean("nativeConsumed"), dismissed, item.stringOrNull("nativeQueueId"),
                        item.stringOrNull("takebackId"), item.optString("takebackState"), item.optLong("takebackDraftRevision"),
                        item.optBoolean("restoredToComposer"),
                        nativeDispatched = item.optBoolean("nativeDispatched"))
                }
                SubmissionLedger.migrate(record)
                SessionTitlePolicy.refresh(record)
                value.optJSONObject("processDurations")?.let { durations ->
                    durations.keys().forEach { key ->
                        val ms = durations.optLong(key, 0L)
                        if (key.isNotBlank() && ms > 0L) record.processDurations[key] = ms
                    }
                }
            }
    }
}
internal fun encodeSessionIndex(records: Collection<SessionRecord>): JSONObject {
    return obj("version" to 1, "sessions" to JSONArray(records.map { r ->
        obj("id" to r.id, "title" to r.title, "environment" to r.environment, "cwd" to r.cwd, "boundCwd" to (r.boundCwd ?: JSONObject.NULL),
            "pendingRebind" to r.pendingRebind?.let { pr ->
                obj(
                    "targetCwd" to pr.targetCwd,
                    "previousThreadId" to pr.previousThreadId,
                    "previousBoundCwd" to pr.previousBoundCwd,
                    "stage" to pr.stage,
                    "model" to pr.model,
                    "effort" to pr.effort,
                    "speed" to pr.speed,
                    "permission" to pr.permission,
                    "permissionGroups" to JSONObject(pr.permissionGroups),
                    "planMode" to pr.planMode,
                    "preset" to pr.preset,
                )
            },
            "model" to r.model, "effort" to r.effort, "threadId" to r.threadId, "draft" to r.draft,
            "creationUnknown" to r.creationUnknown, "submissionId" to r.submissionId, "submissionText" to r.submissionText,
            "submissionImages" to JSONArray(r.submissionImages), "needsName" to r.needsName, "requireLoaded" to r.requireLoaded, "queueTransfer" to r.queueTransfer, "cli" to r.cli,
            "skills" to JSONArray(r.skills.map { it.toJson() }),
            "submissionSkills" to JSONArray(r.submissionSkills), "useNativeTitle" to r.useNativeTitle,
            "manualTitle" to r.manualTitle, "nativeTitle" to r.nativeTitle, "messageTitle" to r.messageTitle,
            "initialNativeTitle" to r.initialNativeTitle,
            "initialPermission" to r.initialPermission.takeIf { it.isNotBlank() },
            "initialPreset" to r.initialPreset.takeIf { it.isNotBlank() },
            "draftRevision" to r.draftRevision, "submissionDraftRevision" to r.submissionDraftRevision,
            "submissionState" to r.submissionState, "submissionDeadlineMs" to r.submissionDeadlineMs, "submissionRecovery" to r.submissionRecovery,
            "submissionExternal" to r.submissionExternal,
            "nativeProtocol" to r.nativeProtocol, "externalSocket" to r.externalSocket, "observationRequired" to r.observationRequired,
            "lastActiveAt" to r.lastActiveAt, "unread" to r.unread,
            "receiptRecoveryRequired" to JSONArray(r.receiptRecoveryRequired.toList()),
            "dismissedAsyncQuestionItems" to JSONArray(r.dismissedAsyncQuestionItems.toList()),
            "queueDismissals" to JSONArray(r.queueDismissals.map { d -> obj("id" to d.id, "clientUserMessageId" to d.clientUserMessageId,
                "nativeQueueId" to d.nativeQueueId, "hostOwned" to d.hostOwned, "state" to d.state) }),
            "submissions" to JSONArray(r.submissions.map { m -> obj("id" to m.id, "text" to m.text, "external" to m.external, "draftRevision" to m.draftRevision, "state" to m.state, "nativeQueued" to m.nativeQueued, "settings" to JSONObject(m.settings),
                "queuePresentation" to m.queuePresentation, "nativeConsumed" to m.nativeConsumed, "dismissed" to m.dismissed, "nativeQueueId" to m.nativeQueueId,
                "takebackId" to m.takebackId, "takebackState" to m.takebackState, "takebackDraftRevision" to m.takebackDraftRevision,
                "restoredToComposer" to m.restoredToComposer,
                "nativeDispatched" to m.nativeDispatched,
                "images" to JSONArray(m.images.map { it.toJson() }),
                "skills" to JSONArray(m.skills.map { it.toJson() })) }),
            "submissionImageData" to JSONArray(r.submissionImageData.map { it.toJson() }),
            "submissionSkillData" to JSONArray(r.submissionSkillData.map { it.toJson() }),
            "images" to JSONArray(r.images.map { it.toJson() }),
            "processDurations" to JSONObject().apply { r.processDurations.forEach { (k, v) -> if (v > 0L) put(k, v) } })
    }))
}
class SessionStore internal constructor(
    private val baseFile: File,
    private val writer: (File, ByteArray) -> Unit = CoalescingAtomicFileWriter.Companion::defaultWriteAtomic,
) {
    constructor(context: Context) : this(File(context.filesDir, "codex-sessions.json"))
    internal var navigation = SessionNavigation(); private set
    fun load(): List<SessionRecord> {
        fileWriter.drainWrites(baseFile.absolutePath, rethrowError = false)
        if (!baseFile.exists() && !File("${baseFile.path}.bak").exists()) return emptyList()
        val atomic = AtomicFile(baseFile)
        val bytes = atomic.readFully()
        val root = JSONObject(String(bytes, Charsets.UTF_8))
        val records = decodeSessionIndex(root)
        navigation = decodeNavigation(root.optJSONObject("navigation"))
        return records
    }
    private fun verifyWritableTarget() = fileWriter.verifyWritableTarget(baseFile)
    fun save(records: Collection<SessionRecord>, onCommitted: (() -> Unit)? = null) {
        verifyWritableTarget()
        fileWriter.enqueueWrite(
            target = baseFile,
            payload = SessionPayload(records.map { it.snapshot() }, navigation.snapshot()),
            writer = writer,
            onCommitted = onCommitted,
            trackForFlush = true,
            snapshotSeq = fileWriter.nextSnapshotSeq(),
        )
    }
    fun saveDurable(records: Collection<SessionRecord>) {
        verifyWritableTarget()
        val batch = fileWriter.enqueueWrite(
            target = baseFile,
            payload = SessionPayload(records.map { it.snapshot() }, navigation.snapshot()),
            writer = writer,
            onCommitted = null,
            trackForFlush = false,
            snapshotSeq = fileWriter.nextSnapshotSeq(),
        )
        fileWriter.awaitBatch(batch)
    }
    suspend fun saveDurableAsync(
        records: Collection<SessionRecord>,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        val recordsSnapshot = records.map { it.snapshot() }
        val navigationSnapshot = navigation.snapshot()
        val batch = fileWriter.enqueueWrite(
            target = baseFile,
            payload = SessionPayload(recordsSnapshot, navigationSnapshot),
            writer = writer,
            onCommitted = null,
            trackForFlush = false,
            snapshotSeq = fileWriter.nextSnapshotSeq(),
        )
        withContext(dispatcher) {
            fileWriter.awaitBatch(batch)
        }
    }
    fun flush() = fileWriter.drainWrites(baseFile.absolutePath, rethrowError = true)
    private data class SessionPayload(
        val records: List<SessionRecord>,
        val navigation: SessionNavigation,
    )
    private companion object {
        private val fileWriter = CoalescingAtomicFileWriter<SessionPayload>(
            threadName = "LumaSessionStore",
            pathNotWritableMessage = { file -> tr("会话存储路径不可写: ${file.path}", "Session store path is not writable: ${file.path}") },
            writeFailedFallback = { tr("无法写入会话存储", "Failed to write session store") },
            verifyInWorker = true,
            serialize = { payload ->
                val root = encodeSessionIndex(payload.records)
                if (payload.navigation.initialized) root.put("navigation", encodeNavigation(payload.navigation))
                root.toString().toByteArray(Charsets.UTF_8)
            },
        )
    }
}
