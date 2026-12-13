package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.i18n.tr

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.modao7067.luma.gui.runtime.AgentRuntime
import io.github.modao7067.luma.gui.ui.shapes.addSquircleRect
import io.github.modao7067.luma.gui.ui.thirdparty.miuix.overScrollVertical
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val summaryMemoryCache = ConcurrentHashMap<String, GlobalUsageSummary>()
private val limitsMemoryCache = ConcurrentHashMap<String, GlobalUsageLimits>()

private sealed interface UsageErrorState {
    data class Message(val text: String) : UsageErrorState
    data object SummaryLoadFailed : UsageErrorState
    data object LimitsLoadFailed : UsageErrorState
}

private fun JSONObject.safeString(key: String, fallback: String = ""): String =
    if (isNull(key)) fallback else optString(key, fallback)

private fun limitsCacheKey(environment: String, langCode: String): String =
    "$environment::$langCode"

internal const val SUMMARY_CACHE_PREF_PREFIX = "cached_summary_v5_"

private fun readCachedSummarySnapshot(
    prefs: android.content.SharedPreferences?,
    environment: String,
    periodId: String,
): GlobalUsageSummary? {
    val key = "$environment::$periodId"
    summaryMemoryCache[key]?.let { return it }
    val raw = prefs?.getString("$SUMMARY_CACHE_PREF_PREFIX$key", null)?.takeIf { it.isNotBlank() } ?: return null
    return runCatching { parseGlobalUsageSummary(JSONObject(raw)) }.getOrNull()?.also {
        summaryMemoryCache[key] = it
    }
}

private fun writeCachedSummarySnapshot(
    prefs: android.content.SharedPreferences?,
    environment: String,
    periodId: String,
    rawJson: JSONObject,
    parsed: GlobalUsageSummary,
) {
    val key = "$environment::$periodId"
    summaryMemoryCache[key] = parsed
    prefs?.edit()?.putString("$SUMMARY_CACHE_PREF_PREFIX$key", rawJson.toString())?.apply()
}

private fun readCachedLimitsSnapshot(
    prefs: android.content.SharedPreferences?,
    environment: String,
    langCode: String = LumaI18n.langCode(),
): GlobalUsageLimits? {
    val key = limitsCacheKey(environment, langCode)
    limitsMemoryCache[key]?.let { return it }
    val raw = prefs?.getString("cached_limits_v2_$key", null)?.takeIf { it.isNotBlank() } ?: return null
    return runCatching { parseGlobalUsageLimits(JSONObject(raw)) }.getOrNull()?.also {
        limitsMemoryCache[key] = it
    }
}

private fun writeCachedLimitsSnapshot(
    prefs: android.content.SharedPreferences?,
    environment: String,
    parsed: GlobalUsageLimits,
    langCode: String = LumaI18n.langCode(),
) {
    val key = limitsCacheKey(environment, langCode)
    limitsMemoryCache[key] = parsed
    prefs?.edit()?.putString("cached_limits_v2_$key", serializeGlobalUsageLimits(parsed).toString())?.apply()
}

internal fun serializeGlobalUsageLimits(limits: GlobalUsageLimits): JSONObject {
    val arr = JSONArray()
    for (p in limits.providers) {
        val winArr = JSONArray()
        for (w in p.windows) {
            val wObj = JSONObject()
                .put("id", w.id)
                .put("label", w.label)
                .put("usedPercent", w.usedPercent)
                .put("remainingPercent", w.remainingPercent)
            if (w.resetsAt != null) wObj.put("resetsAt", w.resetsAt)
            if (w.windowDurationMs != null) wObj.put("windowDurationMs", w.windowDurationMs)
            if (w.groupLabel != null) wObj.put("groupLabel", w.groupLabel)
            winArr.put(wObj)
        }
        val pObj = JSONObject()
            .put("cli", p.cli)
            .put("updatedAt", p.updatedAt)
            .put("source", p.source)
            .put("status", p.status)
            .put("windows", winArr)
        if (p.planType != null) pObj.put("planType", p.planType)
        if (p.message != null) pObj.put("message", p.message)
        p.credits?.let { c ->
            val cObj = JSONObject()
                .put("label", c.label)
                .put("used", c.used)
                .put("unit", c.unit)
            if (c.limit != null) cObj.put("limit", c.limit)
            if (c.remaining != null) cObj.put("remaining", c.remaining)
            pObj.put("credits", cObj)
        }
        arr.put(pObj)
    }
    return JSONObject()
        .put("generatedAt", limits.generatedAt)
        .put("providers", arr)
}

internal fun mergeHistoricalLimits(
    previous: GlobalUsageLimits?,
    incoming: GlobalUsageLimits,
): GlobalUsageLimits {
    if (previous == null || previous.providers.isEmpty()) return incoming
    val prevByCli = previous.providers
        .filter { it.windows.isNotEmpty() || it.credits != null }
        .associateBy { it.cli }
    if (prevByCli.isEmpty()) return incoming
    var changed = false
    val merged = incoming.providers.map { cur ->
        val hasData = cur.windows.isNotEmpty() || cur.credits != null
        val prev = prevByCli[cur.cli]
        if (!hasData && cur.status == "error" && prev != null) {
            changed = true
            prev.copy(
                source = "session_fallback",
                status = "ok",
                message = null,
            )
        } else {
            cur
        }
    }
    return if (changed) incoming.copy(providers = merged.sortedBy(::providerLimitSortRank)) else incoming
}

internal enum class UsageMetricView(private val zh: String, private val en: String) {
    STATS("统计", "Stats"),
    LIMITS("限额", "Quotas"),
    ;
    val label: String get() = tr(zh, en)
}

internal enum class UsagePeriodOption(val periodId: String, private val zh: String, private val en: String) {
    TODAY("today", "今日", "Today"),
    WEEK("week", "本周", "Week"),
    MONTH("month", "本月", "Month"),
    ALL("all", "累计", "All time"),
    ;
    val label: String get() = tr(zh, en)
}

internal data class CategoryCostBreakdown(
    val input: Double = 0.0,
    val cacheRead: Double = 0.0,
    val cacheWrite: Double = 0.0,
    val output: Double = 0.0,
) {
    val total: Double get() = input + cacheRead + cacheWrite + output
}

internal data class UsageTotals(
    val events: Int = 0,
    val uncachedInputTokens: Long = 0L,
    val cachedInputTokens: Long = 0L,
    val cacheCreationTokens: Long = 0L,
    val outputTokens: Long = 0L,
    val reasoningTokens: Long = 0L,
    val totalTokens: Long = 0L,
    val costUsd: Double = 0.0,
    val providerReportedCostUsd: Double = 0.0,
    val modelPricedCostUsd: Double = 0.0,
    val unpricedEvents: Int = 0,
    val unpricedTokens: Long = 0L,
    val cacheSavingsUsd: Double = 0.0,
    val categoryCostUsd: CategoryCostBreakdown = CategoryCostBreakdown(),
)

internal data class UsageBucketCliValue(
    val totalTokens: Long = 0L,
    val costUsd: Double = 0.0,
)

internal data class UsagePeriodBucket(
    val date: String,
    val label: String,
    val totalTokens: Long,
    val costUsd: Double,
    val byCli: Map<String, UsageBucketCliValue>,
    val endDate: String = date,
)

internal data class ProviderUsageTotal(
    val cli: String,
    val events: Int,
    val totalTokens: Long,
    val uncachedInputTokens: Long,
    val cachedInputTokens: Long,
    val cacheCreationTokens: Long,
    val outputTokens: Long,
    val reasoningTokens: Long,
    val costUsd: Double,
    val providerReportedCostUsd: Double,
    val modelPricedCostUsd: Double,
    val unpricedTokens: Long,
    val cacheSavingsUsd: Double = 0.0,
) {
    val totalInputTokens: Long get() = uncachedInputTokens + cachedInputTokens + cacheCreationTokens
    val cacheHitPercent: Int
        get() = if (totalInputTokens > 0L) {
            ((cachedInputTokens.toDouble() / totalInputTokens.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
        } else {
            0
        }
}

internal data class ModelUsageTotal(
    val cli: String,
    val model: String,
    val events: Int,
    val totalTokens: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val costUsd: Double,
    val costSource: String,
    val isVariantEndpoint: Boolean = false,
    val uiLabels: List<String> = emptyList(),
)

internal data class UsageActivityDay(
    val date: String,
    val totalTokens: Long,
    val costUsd: Double,
)

internal data class UsageActivitySummary(
    val days: List<UsageActivityDay> = emptyList(),
    val activeDays: Int = 0,
    val currentStreak: Int = 0,
    val longestStreak: Int = 0,
    val peakDayDate: String? = null,
    val peakDayTokens: Long = 0L,
    val activeMonths: Int = 0,
)

internal data class PricingSourceItem(
    val id: String,
    val name: String,
    val repo: String,
    val url: String,
    val siteUrl: String = "",
    val active: Boolean = false,
)

internal fun defaultPricingSourceItems(): List<PricingSourceItem> = listOf(
    PricingSourceItem(
        id = "models.dev",
        name = "models.dev",
        repo = "anomalyco/models.dev",
        url = "https://github.com/anomalyco/models.dev",
        siteUrl = "https://models.dev",
        active = false,
    ),
    PricingSourceItem(
        id = "litellm",
        name = "LiteLLM",
        repo = "BerriAI/litellm",
        url = "https://github.com/BerriAI/litellm",
        siteUrl = "https://models.litellm.ai",
        active = false,
    ),
)

internal data class UsagePricingSource(
    val mode: String = "builtin",
    val updatedAt: String = "",
    val modelCount: Int = 0,
    val sources: List<PricingSourceItem> = defaultPricingSourceItems(),
)

internal data class GlobalUsageSummary(
    val generatedAt: String = "",
    val period: String = "month",
    val days: Int = 30,
    val granularity: String = "day",
    val totals: UsageTotals = UsageTotals(),
    val buckets: List<UsagePeriodBucket> = emptyList(),
    val byProvider: List<ProviderUsageTotal> = emptyList(),
    val byModel: List<ModelUsageTotal> = emptyList(),
    val rolling30dCostByCli: Map<String, Double> = emptyMap(),
    val hasRolling30dCost: Boolean = false,
    val activity: UsageActivitySummary = UsageActivitySummary(),
    val pricingSource: UsagePricingSource = UsagePricingSource(),
    val bucketSize: Int = 1,
)

internal data class UsageLimitWindow(
    val id: String,
    val label: String,
    val usedPercent: Double,
    val remainingPercent: Double,
    val resetsAt: String? = null,
    val windowDurationMs: Long? = null,
    val groupLabel: String? = null,
)

internal data class UsageCreditsSnapshot(
    val label: String,
    val used: Double,
    val limit: Double? = null,
    val remaining: Double? = null,
    val unit: String = "USD",
)

internal data class ProviderLimitSnapshot(
    val cli: String,
    val planType: String? = null,
    val updatedAt: String = "",
    val source: String = "unavailable",
    val status: String = "unconfigured",
    val message: String? = null,
    val windows: List<UsageLimitWindow> = emptyList(),
    val credits: UsageCreditsSnapshot? = null,
)

internal data class GlobalUsageLimits(
    val generatedAt: String = "",
    val providers: List<ProviderLimitSnapshot> = emptyList(),
)

internal fun parseGlobalUsageSummary(json: JSONObject): GlobalUsageSummary {
    val t = json.optJSONObject("totals") ?: JSONObject()
    val cat = t.optJSONObject("categoryCostUsd") ?: JSONObject()
    val totals = UsageTotals(
        events = t.optInt("events", 0),
        uncachedInputTokens = t.optLong("uncachedInputTokens", 0L),
        cachedInputTokens = t.optLong("cachedInputTokens", 0L),
        cacheCreationTokens = t.optLong("cacheCreationTokens", 0L),
        outputTokens = t.optLong("outputTokens", 0L),
        reasoningTokens = t.optLong("reasoningTokens", 0L),
        totalTokens = t.optLong("totalTokens", 0L),
        costUsd = t.optDouble("costUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
        providerReportedCostUsd = t.optDouble("providerReportedCostUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
        modelPricedCostUsd = t.optDouble("modelPricedCostUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
        unpricedEvents = t.optInt("unpricedEvents", 0),
        unpricedTokens = t.optLong("unpricedTokens", 0L),
        cacheSavingsUsd = t.optDouble("cacheSavingsUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
        categoryCostUsd = CategoryCostBreakdown(
            input = cat.optDouble("input", 0.0).takeIf { it.isFinite() } ?: 0.0,
            cacheRead = cat.optDouble("cacheRead", 0.0).takeIf { it.isFinite() } ?: 0.0,
            cacheWrite = cat.optDouble("cacheWrite", 0.0).takeIf { it.isFinite() } ?: 0.0,
            output = cat.optDouble("output", 0.0).takeIf { it.isFinite() } ?: 0.0,
        ),
    )

    val bucketsArr = json.optJSONArray("buckets") ?: JSONArray()
    val buckets = buildList {
        for (i in 0 until bucketsArr.length()) {
            val b = bucketsArr.optJSONObject(i) ?: continue
            val byCliObj = b.optJSONObject("byCli") ?: JSONObject()
            val cliMap = mutableMapOf<String, UsageBucketCliValue>()
            val keys = byCliObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = byCliObj.optJSONObject(k) ?: continue
                cliMap[k] = UsageBucketCliValue(
                    totalTokens = v.optLong("totalTokens", 0L),
                    costUsd = v.optDouble("costUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                )
            }
            add(
                UsagePeriodBucket(
                    date = b.safeString("date"),
                    endDate = b.safeString("endDate").ifBlank { b.safeString("date") },
                    label = b.safeString("label"),
                    totalTokens = b.optLong("totalTokens", 0L),
                    costUsd = b.optDouble("costUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    byCli = cliMap,
                ),
            )
        }
    }

    val provArr = json.optJSONArray("byProvider") ?: JSONArray()
    val providers = buildList {
        for (i in 0 until provArr.length()) {
            val p = provArr.optJSONObject(i) ?: continue
            add(
                ProviderUsageTotal(
                    cli = p.safeString("cli", "unknown").ifBlank { "unknown" },
                    events = p.optInt("events", 0),
                    totalTokens = p.optLong("totalTokens", 0L),
                    uncachedInputTokens = p.optLong("uncachedInputTokens", 0L),
                    cachedInputTokens = p.optLong("cachedInputTokens", 0L),
                    cacheCreationTokens = p.optLong("cacheCreationTokens", 0L),
                    outputTokens = p.optLong("outputTokens", 0L),
                    reasoningTokens = p.optLong("reasoningTokens", 0L),
                    costUsd = p.optDouble("costUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    providerReportedCostUsd = p.optDouble("providerReportedCostUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    modelPricedCostUsd = p.optDouble("modelPricedCostUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    unpricedTokens = p.optLong("unpricedTokens", 0L),
                    cacheSavingsUsd = p.optDouble("cacheSavingsUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                ),
            )
        }
    }

    val modArr = json.optJSONArray("byModel") ?: JSONArray()
    val models = buildList {
        for (i in 0 until modArr.length()) {
            val m = modArr.optJSONObject(i) ?: continue
            val uiArr = m.optJSONArray("uiLabels")
            val uiLabels = if (uiArr != null) {
                buildList {
                    for (uIdx in 0 until uiArr.length()) {
                        val s = if (uiArr.isNull(uIdx)) "" else uiArr.optString(uIdx, "").trim()
                        if (s.isNotEmpty()) add(s)
                    }
                }
            } else {
                emptyList()
            }
            add(
                ModelUsageTotal(
                    cli = m.safeString("cli", "unknown").ifBlank { "unknown" },
                    model = m.safeString("model", "unknown").ifBlank { "unknown" },
                    events = m.optInt("events", 0),
                    totalTokens = m.optLong("totalTokens", 0L),
                    inputTokens = m.optLong("inputTokens", 0L),
                    outputTokens = m.optLong("outputTokens", 0L),
                    costUsd = m.optDouble("costUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    costSource = m.safeString("costSource", "unpriced").ifBlank { "unpriced" },
                    isVariantEndpoint = m.optBoolean("isVariantEndpoint", false),
                    uiLabels = uiLabels,
                ),
            )
        }
    }

    val hasRolling30dCost = json.has("rolling30dCostByCli") && !json.isNull("rolling30dCostByCli")
    val rollingCostObj = json.optJSONObject("rolling30dCostByCli") ?: JSONObject()
    val rollingCostMap = mutableMapOf<String, Double>()
    val rcKeys = rollingCostObj.keys()
    while (rcKeys.hasNext()) {
        val k = rcKeys.next()
        val v = rollingCostObj.optDouble(k, Double.NaN)
        if (v.isFinite() && v >= 0.0) rollingCostMap[k] = v
    }

    val actObj = json.optJSONObject("activity")
    val activity = if (actObj != null) {
        val actDaysArr = actObj.optJSONArray("days") ?: JSONArray()
        val actDays = buildList {
            for (i in 0 until actDaysArr.length()) {
                val d = actDaysArr.optJSONObject(i) ?: continue
                add(
                    UsageActivityDay(
                        date = d.safeString("date"),
                        totalTokens = d.optLong("totalTokens", 0L),
                        costUsd = d.optDouble("costUsd", 0.0).takeIf { it.isFinite() } ?: 0.0,
                    ),
                )
            }
        }
        UsageActivitySummary(
            days = actDays,
            activeDays = actObj.optInt("activeDays", 0),
            activeMonths = actObj.optInt("activeMonths", 0),
            currentStreak = actObj.optInt("currentStreak", 0),
            longestStreak = actObj.optInt("longestStreak", 0),
            peakDayDate = actObj.safeString("peakDayDate").takeIf { it.isNotBlank() && it != "null" },
            peakDayTokens = actObj.optLong("peakDayTokens", 0L),
        )
    } else {
        UsageActivitySummary()
    }

    val psObj = json.optJSONObject("pricingSource")
    val pricingSource = if (psObj != null) {
        val srcArr = psObj.optJSONArray("sources")
        val parsedSources = if (srcArr != null && srcArr.length() > 0) {
            buildList {
                for (i in 0 until srcArr.length()) {
                    val s = srcArr.optJSONObject(i) ?: continue
                    val url = s.safeString("url").trim()
                    val name = s.safeString("name").trim()
                    if (name.isEmpty() || url.isEmpty()) continue
                    add(
                        PricingSourceItem(
                            id = s.safeString("id", name).ifBlank { name },
                            name = name,
                            repo = s.safeString("repo"),
                            url = url,
                            siteUrl = s.safeString("siteUrl"),
                            active = s.optBoolean("active", false),
                        ),
                    )
                }
            }.ifEmpty { defaultPricingSourceItems() }
        } else {
            defaultPricingSourceItems()
        }
        UsagePricingSource(
            mode = psObj.safeString("mode", "builtin").ifBlank { "builtin" },
            updatedAt = psObj.safeString("updatedAt"),
            modelCount = psObj.optInt("modelCount", 0),
            sources = parsedSources,
        )
    } else {
        UsagePricingSource()
    }

    return GlobalUsageSummary(
        generatedAt = json.safeString("generatedAt"),
        period = json.safeString("period", "custom").ifBlank { "custom" },
        days = json.optInt("days", 30),
        bucketSize = json.optInt("bucketSize", 1).coerceAtLeast(1),
        granularity = json.safeString("granularity", "day").ifBlank { "day" },
        totals = totals,
        buckets = buckets,
        byProvider = providers,
        byModel = models,
        rolling30dCostByCli = rollingCostMap,
        hasRolling30dCost = hasRolling30dCost,
        activity = activity,
        pricingSource = pricingSource,
    )
}

internal fun parseGlobalUsageLimits(json: JSONObject): GlobalUsageLimits {
    val arr = json.optJSONArray("providers") ?: JSONArray()
    val providers = buildList {
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            val status = p.safeString("status", "unconfigured").ifBlank { "unconfigured" }
            if (status == "unconfigured") continue
            val winArr = p.optJSONArray("windows") ?: JSONArray()
            val windows = buildList {
                for (j in 0 until winArr.length()) {
                    val w = winArr.optJSONObject(j) ?: continue
                    val usedPct = w.optDouble("usedPercent", 0.0).takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 0.0
                    val remPct = w.optDouble("remainingPercent", 100.0).takeIf { it.isFinite() }?.coerceIn(0.0, 100.0) ?: 100.0
                    add(
                        UsageLimitWindow(
                            id = w.safeString("id"),
                            label = w.safeString("label"),
                            usedPercent = usedPct,
                            remainingPercent = remPct,
                            resetsAt = w.safeString("resetsAt").takeIf { it.isNotBlank() && it != "null" },
                            windowDurationMs = if (w.isNull("windowDurationMs")) null else w.optLong("windowDurationMs", 0L).takeIf { it > 0L },
                            groupLabel = w.safeString("groupLabel").takeIf { it.isNotBlank() && it != "null" },
                        ),
                    )
                }
            }
            val credObj = p.optJSONObject("credits")
            val credits = credObj?.let {
                val credLabel = it.safeString("label").trim()
                UsageCreditsSnapshot(
                    label = credLabel.ifEmpty { tr("额度", "Quota") },
                    used = it.optDouble("used", 0.0).takeIf { v -> v.isFinite() } ?: 0.0,
                    limit = if (it.isNull("limit")) null else it.optDouble("limit", Double.NaN).takeIf { v -> v.isFinite() },
                    remaining = if (it.isNull("remaining")) null else it.optDouble("remaining", Double.NaN).takeIf { v -> v.isFinite() },
                    unit = it.safeString("unit", "USD").ifBlank { "USD" },
                )
            }
            add(
                ProviderLimitSnapshot(
                    cli = p.safeString("cli"),
                    planType = p.safeString("planType").takeIf { it.isNotBlank() && it != "null" },
                    updatedAt = p.safeString("updatedAt"),
                    source = p.safeString("source", "unavailable").ifBlank { "unavailable" },
                    status = status,
                    message = p.safeString("message").takeIf { it.isNotBlank() && it != "null" },
                    windows = windows,
                    credits = credits,
                ),
            )
        }
    }.sortedBy(::providerLimitSortRank)
    return GlobalUsageLimits(
        generatedAt = json.safeString("generatedAt"),
        providers = providers,
    )
}

internal fun providerLimitSortRank(provider: ProviderLimitSnapshot): Int {
    val hasData = provider.windows.isNotEmpty() || provider.credits != null
    return when {
        hasData -> 0
        provider.status == "error" -> 1
        else -> 2
    }
}

internal fun parseIsoInstantMs(iso: String?): Long? {
    if (iso.isNullOrBlank()) return null
    return try {
        Instant.parse(iso.trim()).toEpochMilli()
    } catch (_: Exception) {
        try {
            OffsetDateTime.parse(iso.trim()).toInstant().toEpochMilli()
        } catch (_: Exception) {
            null
        }
    }
}

internal fun formatHistoricalUpdateTime(
    iso: String?,
    nowMs: Long = System.currentTimeMillis(),
    zoneId: ZoneId = ZoneId.systemDefault(),
): String? {
    val epochMs = parseIsoInstantMs(iso) ?: return null
    val targetZdt = Instant.ofEpochMilli(epochMs).atZone(zoneId)
    val nowZdt = Instant.ofEpochMilli(nowMs).atZone(zoneId)
    val targetDate = targetZdt.toLocalDate()
    val today = nowZdt.toLocalDate()
    val daysDiff = ChronoUnit.DAYS.between(targetDate, today)
    val timePart = String.format(Locale.ROOT, "%02d:%02d:%02d", targetZdt.hour, targetZdt.minute, targetZdt.second)
    return if (LumaI18n.isZh()) {
        when {
            daysDiff == 0L -> "${timePart}更新"
            daysDiff == 1L -> "昨天 ${timePart}更新"
            daysDiff == 2L -> "前天 ${timePart}更新"
            daysDiff in 3L..6L -> {
                val weekday = when (targetDate.dayOfWeek) {
                    DayOfWeek.MONDAY -> "星期一"
                    DayOfWeek.TUESDAY -> "星期二"
                    DayOfWeek.WEDNESDAY -> "星期三"
                    DayOfWeek.THURSDAY -> "星期四"
                    DayOfWeek.FRIDAY -> "星期五"
                    DayOfWeek.SATURDAY -> "星期六"
                    DayOfWeek.SUNDAY -> "星期日"
                }
                "$weekday ${timePart}更新"
            }
            else -> String.format(
                Locale.ROOT,
                "%04d.%02d.%02d %s更新",
                targetDate.year,
                targetDate.monthValue,
                targetDate.dayOfMonth,
                timePart,
            )
        }
    } else {
        when {
            daysDiff == 0L -> "Updated $timePart"
            daysDiff == 1L -> "Updated Yesterday $timePart"
            daysDiff == 2L -> "Updated 2d ago $timePart"
            daysDiff in 3L..6L -> {
                val weekday = when (targetDate.dayOfWeek) {
                    DayOfWeek.MONDAY -> "Mon"
                    DayOfWeek.TUESDAY -> "Tue"
                    DayOfWeek.WEDNESDAY -> "Wed"
                    DayOfWeek.THURSDAY -> "Thu"
                    DayOfWeek.FRIDAY -> "Fri"
                    DayOfWeek.SATURDAY -> "Sat"
                    DayOfWeek.SUNDAY -> "Sun"
                }
                "Updated $weekday $timePart"
            }
            else -> String.format(
                Locale.ROOT,
                "Updated %04d.%02d.%02d %s",
                targetDate.year,
                targetDate.monthValue,
                targetDate.dayOfMonth,
                timePart,
            )
        }
    }
}

internal fun computeResetTimeFraction(
    resetsAtIso: String?,
    windowDurationMs: Long?,
    nowMs: Long = System.currentTimeMillis(),
): Float? {
    val totalMs = windowDurationMs?.takeIf { it > 0L } ?: return null
    val resetMs = parseIsoInstantMs(resetsAtIso) ?: return null
    val leftMs = resetMs - nowMs
    if (leftMs <= 0L || leftMs >= totalMs) return null
    return (leftMs.toDouble() / totalMs.toDouble()).toFloat()
}

internal fun formatCompactTokens(tokens: Long): String = when {
    tokens >= 1_000_000_000L -> String.format(Locale.US, "%.2fB", tokens / 1_000_000_000.0)
    tokens >= 1_000_000L -> String.format(Locale.US, "%.1fM", tokens / 1_000_000.0)
    tokens >= 1_000L -> String.format(Locale.US, "%.1fK", tokens / 1_000_000.0 * 1_000.0)
    else -> tokens.toString()
}

private val LIMIT_LABEL_FIVE_HOUR_RE = Regex("(?i)(?:5-?hour|5\\s*小时|\\b5h)(?:\\s*(?:窗口|限额|订阅额度|订阅限额|配额)|\\s+(?:windows?|limits?|quotas?|subscription))?")
private val LIMIT_LABEL_SESSION_RE = Regex("(?i)\\bSession\\b|短期|主窗口")
private val LIMIT_LABEL_WEEKLY_FULL_RE = Regex("(?i)(?:\\b7d|每周)(?:\\s*(?:总窗口|窗口|订阅额度|订阅限额|限额|配额)|\\s+(?:overall|windows?|subscription|limits?|quotas?))")
private val LIMIT_LABEL_WEEKLY_VARIANT_RE = Regex("(?i)\\b7d\\s+(Sonnet|Opus)\\b")
private val LIMIT_LABEL_7D_RE = Regex("(?i)\\b7d\\b")
private val LIMIT_LABEL_WEEKLY_RE = Regex("(?i)\\bWeekly(?:\\s+(?:limit|quota|window|subscription))?\\b|每周|总窗口")
private val LIMIT_LABEL_MONTHLY_RE = Regex("(?i)(?:月度|每月)(?:订阅额度|订阅限额|额度|限额|配额|窗口)?|\\bMonthly(?:\\s+(?:subscription|credits|limit|quota|window))?\\b")
private val LIMIT_LABEL_CURRENT_RE = Regex("(?i)\\bCurrent\\b|当前")
private val LIMIT_LABEL_ZH_SUFFIX_RE = Regex("订阅额度|订阅限额|限额|窗口|配额")
private val LIMIT_LABEL_EN_SUFFIX_RE = Regex("(?i)\\b(?:subscription|windows?|limits?|quotas?)\\b")
private val LIMIT_LABEL_DUP_DOT_RE = Regex("\\s*·\\s*·\\s*")
private val LIMIT_LABEL_TRIM_DOT_RE = Regex("^[\\s·]+|[\\s·]+$")
private val LIMIT_LABEL_MULTI_SPACE_RE = Regex("\\s{2,}")

internal fun formatUsageLimitLabel(label: String): String {
    val raw = label.trim()
    if (raw.isEmpty()) return ""
    val session = tr("短期", "Session")
    val weekly = tr("每周", "Weekly")
    val monthly = tr("每月", "Monthly")
    val current = tr("当前", "Current")
    return raw
        .replace(LIMIT_LABEL_FIVE_HOUR_RE, session)
        .replace(LIMIT_LABEL_SESSION_RE, session)
        .replace(LIMIT_LABEL_WEEKLY_FULL_RE, weekly)
        .replace(LIMIT_LABEL_WEEKLY_VARIANT_RE, "$weekly · $1")
        .replace(LIMIT_LABEL_7D_RE, weekly)
        .replace(LIMIT_LABEL_WEEKLY_RE, weekly)
        .replace(LIMIT_LABEL_MONTHLY_RE, monthly)
        .replace(LIMIT_LABEL_CURRENT_RE, current)
        .replace(LIMIT_LABEL_ZH_SUFFIX_RE, "")
        .replace(LIMIT_LABEL_EN_SUFFIX_RE, "")
        .replace(LIMIT_LABEL_DUP_DOT_RE, " · ")
        .replace(LIMIT_LABEL_TRIM_DOT_RE, "")
        .replace(LIMIT_LABEL_MULTI_SPACE_RE, " ")
        .trim()
        .ifEmpty { current }
}

internal fun formatUsdCost(usd: Double, approximate: Boolean = false): String {
    if (!usd.isFinite() || usd <= 0.0) return "$0.00"
    val prefix = if (approximate) "~$" else "$"
    if (usd < 0.01) return "<$prefix" + "0.01"
    return prefix + String.format(Locale.US, "%.2f", usd)
}

internal fun formatRolling30dCost(rolling30dCostByCli: Map<String, Double>?, cli: String): String {
    val usd = rolling30dCostByCli?.let { it[cli] ?: 0.0 } ?: return "—"
    return formatUsdCost(usd, approximate = usd > 0.0)
}

internal fun formatUsageCreditsValue(cred: UsageCreditsSnapshot): String {
    val sym = when (cred.unit.trim().uppercase(Locale.US)) {
        "CNY", "RMB" -> "¥"
        "EUR" -> "€"
        else -> "$"
    }
    val safeLimit = cred.limit?.takeIf { it.isFinite() }
    val safeRemaining = cred.remaining?.takeIf { it.isFinite() }
    val safeUsed = cred.used.takeIf { it.isFinite() } ?: 0.0
    return when {
        safeLimit != null -> {
            val rem = String.format(Locale.US, "%.2f", safeRemaining ?: 0.0)
            val lim = String.format(Locale.US, "%.2f", safeLimit)
            tr("剩余 $sym$rem / $sym$lim", "$sym$rem left / $sym$lim")
        }
        safeRemaining != null -> {
            val rem = String.format(Locale.US, "%.2f", safeRemaining)
            tr("剩余 $sym$rem", "$sym$rem left")
        }
        else -> {
            val used = String.format(Locale.US, "%.2f", safeUsed)
            tr("已用 $sym$used", "$sym$used used")
        }
    }
}

internal fun resolveStatsSummary(
    summary: GlobalUsageSummary?,
    suppliedSummary: GlobalUsageSummary?,
    selectedPeriodId: String,
): GlobalUsageSummary? = summary?.takeIf { suppliedSummary != null || it.period == selectedPeriodId }

internal fun formatResetCountdown(resetsAtIso: String?, nowMs: Long = System.currentTimeMillis()): String? {
    val resetMs = parseIsoInstantMs(resetsAtIso) ?: return null
    val diffMs = resetMs - nowMs
    if (diffMs <= 0L) return tr("即将重置", "Resetting soon")
    val totalMins = (diffMs / 60_000L).toInt()
    val days = totalMins / (24 * 60)
    val hours = (totalMins % (24 * 60)) / 60
    val mins = totalMins % 60
    return when {
        days > 0 -> tr("${days}d ${hours}h 后重置", "Resets in ${days}d ${hours}h")
        hours > 0 -> tr("${hours}h ${mins}m 后重置", "Resets in ${hours}h ${mins}m")
        else -> tr("${max(1, mins)}m 后重置", "Resets in ${max(1, mins)}m")
    }
}

internal fun providerUsageColor(cli: String, darkTheme: Boolean = false): Color = when (cli) {
    "Codex" -> if (darkTheme) Color(0xFFD0D5DD) else Color(0xFF475569)
    "Claude Code" -> Color(0xFFD47B5A)
    "Antigravity" -> Color(0xFF8B7EC8)
    "OpenCode" -> Color(0xFF5698B4)
    "pi" -> Color(0xFF529E88)
    "DeepSeek Harness" -> Color(0xFF647CC4)
    "Kimi Code" -> Color(0xFFC47A96)
    "Grok Build" -> if (darkTheme) Color(0xFF9CA3AF) else Color(0xFF6B7280)
    "Qoder CLI" -> Color(0xFF5A9A96)
    "CodeBuddy Code" -> Color(0xFF7B80BD)
    else -> Color(0xFF788292)
}

private fun isDarkScheme(colors: ColorScheme): Boolean = colors.background.luminance() < 0.5f

private fun usageAccentTone(colors: ColorScheme, fraction: Float): Color =
    lerp(colors.surfaceContainerHighest, colors.primary, fraction.coerceIn(0f, 1f))

private fun usageTrackColor(colors: ColorScheme): Color =
    colors.surfaceContainerHighest

private fun usageHairlineColor(colors: ColorScheme): Color {
    val isDark = isDarkScheme(colors)
    return colors.outlineVariant.copy(alpha = if (isDark) 0.24f else 0.30f)
}

private fun resolvedProviderColor(cli: String, colors: ColorScheme): Color = when (cli) {
    "Codex" -> colors.primary
    "Grok Build" -> usageAccentTone(colors, 0.54f)
    else -> providerUsageColor(cli, darkTheme = isDarkScheme(colors))
}

private fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = TABULAR_NUMS_FEATURE)

@Composable
internal fun GlobalUsageDialog(
    environment: String = io.github.modao7067.luma.gui.GuiProduct.environment,
    onDismiss: () -> Unit,
    suppliedSummary: GlobalUsageSummary? = null,
    suppliedLimits: GlobalUsageLimits? = null,
) {
    GuiPageDialog(onDismissRequest = onDismiss) {
        GlobalUsageScreen(
            environment = environment,
            onDismiss = onDismiss,
            suppliedSummary = suppliedSummary,
            suppliedLimits = suppliedLimits,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlobalUsageScreen(
    environment: String = io.github.modao7067.luma.gui.GuiProduct.environment,
    onDismiss: () -> Unit,
    suppliedSummary: GlobalUsageSummary? = null,
    suppliedLimits: GlobalUsageLimits? = null,
) {
    val context = LocalContext.current
    val inspection = LocalInspectionMode.current
    val runtime = remember(context, inspection) { if (inspection) null else AgentRuntime(context) }
    val prefs = remember(context, inspection) {
        if (inspection) null else context.getSharedPreferences("luma_usage_prefs", Context.MODE_PRIVATE)
    }
    val scope = rememberCoroutineScope()

    val pagerState = rememberPagerState(initialPage = 0) { UsageMetricView.entries.size }
    var selectedPeriodName by rememberSaveable { mutableStateOf(UsagePeriodOption.MONTH.name) }
    val selectedPeriod = runCatching { UsagePeriodOption.valueOf(selectedPeriodName) }.getOrDefault(UsagePeriodOption.MONTH)

    val initialSummary = remember(environment) {
        suppliedSummary ?: readCachedSummarySnapshot(prefs, environment, selectedPeriod.periodId)
    }
    var summary by remember(environment) {
        mutableStateOf(initialSummary)
    }
    var lastKnownRolling30dCost by remember(environment, suppliedSummary) {
        mutableStateOf(
            when {
                suppliedSummary != null -> suppliedSummary.rolling30dCostByCli.takeIf { suppliedSummary.hasRolling30dCost }
                initialSummary?.hasRolling30dCost == true -> initialSummary.rolling30dCostByCli
                else -> null
            }
        )
    }
    LaunchedEffect(environment, suppliedSummary, prefs, initialSummary) {
        if (suppliedSummary != null || lastKnownRolling30dCost != null || prefs == null) return@LaunchedEffect
        val fallback = withContext(Dispatchers.IO) {
            UsagePeriodOption.entries.firstNotNullOfOrNull { option ->
                readCachedSummarySnapshot(prefs, environment, option.periodId)
                    ?.takeIf { it.hasRolling30dCost }
                    ?.rolling30dCostByCli
            }
        }
        if (fallback != null && lastKnownRolling30dCost == null) {
            lastKnownRolling30dCost = fallback
        }
    }
    val langCode = LumaI18n.langCode()
    var limits by remember(environment, langCode, suppliedLimits) {
        mutableStateOf(suppliedLimits ?: readCachedLimitsSnapshot(prefs, environment, langCode))
    }
    val statsSummary = resolveStatsSummary(summary, suppliedSummary, selectedPeriod.periodId)
    var loadingSummary by remember { mutableStateOf(statsSummary == null && !inspection) }
    var loadingLimits by remember(environment, langCode, suppliedLimits) {
        mutableStateOf((suppliedLimits ?: limits) == null && !inspection)
    }
    var manualRefreshing by remember(environment) { mutableStateOf(false) }
    var limitsFetchedInSession by remember(environment, langCode, suppliedLimits) {
        mutableStateOf(suppliedLimits != null)
    }
    var summaryRequestSeq by remember { mutableIntStateOf(0) }
    var limitsRequestSeq by remember { mutableIntStateOf(0) }
    var summaryJob by remember { mutableStateOf<Job?>(null) }
    var limitsJob by remember { mutableStateOf<Job?>(null) }
    var errorState by remember { mutableStateOf<UsageErrorState?>(null) }

    DisposableEffect(environment) {
        onDispose {
            summaryJob?.cancel()
            summaryJob = null
            limitsJob?.cancel()
            limitsJob = null
            manualRefreshing = false
            loadingSummary = false
            loadingLimits = false
        }
    }

    LaunchedEffect(langCode) {
        if (errorState is UsageErrorState.Message) errorState = null
    }

    fun currentSelectedPeriodId(): String =
        runCatching { UsagePeriodOption.valueOf(selectedPeriodName) }
            .getOrDefault(UsagePeriodOption.MONTH)
            .periodId

    fun refreshData(forceRefresh: Boolean) {
        val rt = runtime ?: return
        val tz = TimeZone.getDefault().id.ifBlank { "UTC" }
        val periodArg = currentSelectedPeriodId()
        val requestEnv = environment
        val requestLang = LumaI18n.langCode()

        if (forceRefresh) {
            manualRefreshing = true
            errorState = null
        } else {
            readCachedSummarySnapshot(prefs, requestEnv, periodArg)?.let { cached ->
                summary = cached
                if (cached.hasRolling30dCost) {
                    lastKnownRolling30dCost = cached.rolling30dCostByCli
                }
            }
        }

        val needLimits = forceRefresh || !limitsFetchedInSession || limits == null
        val reqId = ++summaryRequestSeq
        val limitsReqId = if (needLimits) ++limitsRequestSeq else 0
        loadingSummary = true
        if (needLimits) {
            loadingLimits = true
            limitsFetchedInSession = true
        }

        summaryJob?.cancel()
        summaryJob = scope.launch {
            try {
                val raw = rt.readGlobalUsageSummary(
                    environment = requestEnv,
                    timeZone = tz,
                    refresh = forceRefresh,
                    period = periodArg,
                )
                val parsed = parseGlobalUsageSummary(raw)
                writeCachedSummarySnapshot(prefs, requestEnv, periodArg, raw, parsed)
                if (summaryRequestSeq == reqId && environment == requestEnv && parsed.hasRolling30dCost) {
                    lastKnownRolling30dCost = parsed.rolling30dCostByCli
                }
                if (summaryRequestSeq == reqId && environment == requestEnv && currentSelectedPeriodId() == periodArg) {
                    summary = parsed
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (err: Exception) {
                if (summaryRequestSeq == reqId && environment == requestEnv && currentSelectedPeriodId() == periodArg) {
                    val activeStatsSummary = resolveStatsSummary(summary, suppliedSummary, periodArg)
                    if (forceRefresh || activeStatsSummary == null) {
                        errorState = err.message?.takeIf { it.isNotBlank() }?.let(UsageErrorState::Message)
                            ?: UsageErrorState.SummaryLoadFailed
                    }
                }
            } finally {
                if (summaryRequestSeq == reqId && environment == requestEnv) {
                    loadingSummary = false
                    if (!loadingLimits) {
                        manualRefreshing = false
                    }
                }
            }
        }

        if (needLimits) {
            limitsJob?.cancel()
            limitsJob = scope.launch {
                try {
                    val previous = readCachedLimitsSnapshot(prefs, requestEnv, requestLang)
                        ?: limits?.takeIf { environment == requestEnv && LumaI18n.langCode() == requestLang }
                    val raw = rt.readGlobalUsageLimits(requestEnv, fresh = forceRefresh)
                    val parsed = mergeHistoricalLimits(previous, parseGlobalUsageLimits(raw))
                    writeCachedLimitsSnapshot(prefs, requestEnv, parsed, requestLang)
                    if (limitsRequestSeq == limitsReqId && environment == requestEnv && LumaI18n.langCode() == requestLang) {
                        limits = parsed
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (err: Exception) {
                    if (limitsRequestSeq == limitsReqId && environment == requestEnv && LumaI18n.langCode() == requestLang) {
                        val activeMetricView = UsageMetricView.entries.getOrElse(pagerState.targetPage) { UsageMetricView.STATS }
                        if (forceRefresh || (activeMetricView == UsageMetricView.LIMITS && limits == null)) {
                            if (errorState == null) {
                                errorState = err.message?.takeIf { it.isNotBlank() }?.let(UsageErrorState::Message)
                                    ?: UsageErrorState.LimitsLoadFailed
                            }
                        }
                    }
                } finally {
                    if (limitsRequestSeq == limitsReqId && environment == requestEnv && LumaI18n.langCode() == requestLang) {
                        loadingLimits = false
                        if (!loadingSummary) {
                            manualRefreshing = false
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(environment, selectedPeriod, langCode) {
        if (suppliedSummary == null && !inspection) {
            refreshData(forceRefresh = false)
        }
    }

    val colors = MaterialTheme.colorScheme
    val isDark = isDarkScheme(colors)
    val pullToRefreshState = rememberPullToRefreshState()
    val statsListState = rememberLazyListState()
    val limitsListState = rememberLazyListState()
    val bottomContentPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 28.dp
    val onSelectMetric = remember(scope, pagerState) {
        { tab: UsageMetricView ->
            scope.launch {
                pagerState.animateScrollToPage(tab.ordinal)
            }
            Unit
        }
    }
    val onDismissError = remember { { errorState = null } }
    val onSelectPeriod = remember(prefs, environment) {
        { nextPeriod: UsagePeriodOption ->
            errorState = null
            readCachedSummarySnapshot(prefs, environment, nextPeriod.periodId)?.let { cached ->
                summary = cached
                if (cached.hasRolling30dCost) {
                    lastKnownRolling30dCost = cached.rolling30dCostByCli
                }
            }
            selectedPeriodName = nextPeriod.name
        }
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.background,
    ) {
        Column(Modifier.fillMaxSize()) {
            NativeDetailTopBar(
                onBack = onDismiss,
                backContentDescription = tr("关闭用量", "Close usage"),
                backTestTag = "usage-back",
                showDivider = true,
                centerContent = {
                    UsageMetricTabBar(
                        pagerState = pagerState,
                        onSelectMetric = onSelectMetric,
                    )
                },
                trailing = {
                    NativeTopBarIconButton(
                        onClick = {
                            if (!manualRefreshing) refreshData(forceRefresh = true)
                        },
                        contentDescription = tr("刷新用量", "Refresh usage"),
                        modifier = Modifier.testTag("usage-refresh"),
                    ) {
                        Box(Modifier.glyphPulse(manualRefreshing)) {
                            MenuIcon(MenuSymbol.REFRESH, size = 19.dp)
                        }
                    }
                },
            )
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .pullToRefresh(
                        isRefreshing = manualRefreshing,
                        state = pullToRefreshState,
                        onRefresh = {
                            if (!manualRefreshing) refreshData(forceRefresh = true)
                        },
                    ),
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxSize()
                        .overScrollVertical()
                        .testTag("usage-pager"),
                    verticalAlignment = Alignment.Top,
                ) { page ->
                    val pageView = UsageMetricView.entries.getOrElse(page) { UsageMetricView.STATS }
                    if (pageView == UsageMetricView.LIMITS) {
                        UsageLimitsPage(
                            listState = limitsListState,
                            environment = environment,
                            errorState = errorState,
                            onDismissError = onDismissError,
                            manualRefreshing = manualRefreshing,
                            limits = limits,
                            rolling30dCostByCli = lastKnownRolling30dCost,
                            loadingLimits = loadingLimits,
                            bottomContentPadding = bottomContentPadding,
                            colors = colors,
                            isDark = isDark,
                            langCode = langCode,
                        )
                    } else {
                        UsageStatsPage(
                            listState = statsListState,
                            selectedPeriod = selectedPeriod,
                            onSelectPeriod = onSelectPeriod,
                            errorState = errorState,
                            onDismissError = onDismissError,
                            manualRefreshing = manualRefreshing,
                            statsSummary = statsSummary,
                            loadingSummary = loadingSummary,
                            environment = environment,
                            bottomContentPadding = bottomContentPadding,
                            colors = colors,
                        )
                    }
                }

                PullToRefreshDefaults.Indicator(
                    state = pullToRefreshState,
                    isRefreshing = manualRefreshing,
                    containerColor = colors.surfaceContainerHigh,
                    color = colors.onSurface,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            }
        }
    }
}

@Composable
private fun UsageEnvironmentBadge(
    environment: String,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = colors.surfaceContainerLow,
        border = BorderStroke(0.5.dp, colors.outlineVariant.copy(alpha = 0.5f)),
        modifier = modifier,
    ) {
        Text(
            text = environmentLabel(environment),
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 12.sp,
                lineHeight = 16.sp,
            ),
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun UsageErrorBanner(
    errorState: UsageErrorState?,
    onDismiss: () -> Unit,
) {
    errorState?.let { err ->
        val msg = when (err) {
            is UsageErrorState.Message -> err.text
            UsageErrorState.SummaryLoadFailed -> tr("用量读取失败", "Failed to load usage")
            UsageErrorState.LimitsLoadFailed -> tr("限额读取失败", "Failed to load quotas")
        }
        ErrorNotice(msg, onDismiss)
    }
}

@Composable
private fun UsageLoadingPlaceholder(label: String) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 48.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = colors.primary,
        )
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
    }
}

@Composable
private fun UsageSection(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.2.sp,
                ),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            trailing?.invoke()
        }
        Surface(
            shape = LumaCardShape(22.dp),
            color = colors.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                Modifier.fillMaxWidth(),
                content = content,
            )
        }
    }
}

@Composable
private fun UsageHairlineDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier,
        thickness = 0.5.dp,
        color = usageHairlineColor(MaterialTheme.colorScheme),
    )
}

@Composable
private fun UsageMetricTabBar(
    pagerState: PagerState,
    onSelectMetric: (UsageMetricView) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val outerShape = remember { LumaCardShape(12.dp) }
    val itemShape = remember { LumaCardShape(9.dp) }
    val thumbColor = colors.secondaryContainer
    val selectedIndex by remember(pagerState) {
        derivedStateOf { pagerState.targetPage }
    }

    Surface(
        shape = outerShape,
        color = colors.surfaceContainerLow,
        modifier = Modifier
            .widthIn(max = 208.dp)
            .fillMaxWidth()
            .testTag("usage-metric-switcher"),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(3.dp)
                .height(28.dp)
                .drawWithCache {
                    val count = UsageMetricView.entries.size
                    val gapPx = 2.dp.toPx()
                    val tabWidth = if (count > 0) (size.width - gapPx * (count - 1)) / count.toFloat() else 0f
                    val thumbPath = Path().apply {
                        if (tabWidth > 0f && size.height > 0f) {
                            addSquircleRect(tabWidth, size.height, 9.dp.toPx())
                        }
                    }
                    onDrawBehind {
                        if (count <= 0) return@onDrawBehind
                        val maxIndex = (count - 1).coerceAtLeast(0).toFloat()
                        val progress = (pagerState.currentPage + pagerState.currentPageOffsetFraction).coerceIn(0f, maxIndex)
                        val left = progress * (tabWidth + gapPx)
                        translate(left = left, top = 0f) {
                            drawPath(path = thumbPath, color = thumbColor)
                        }
                    }
                },
        ) {
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UsageMetricView.entries.forEachIndexed { index, tab ->
                    val active = index == selectedIndex
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(itemShape)
                            .clickable(role = Role.Tab) {
                                haptic.tick()
                                onSelectMetric(tab)
                            }
                            .semantics { this.selected = active }
                            .testTag("usage-tab-${tab.name.lowercase()}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            tab.label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UsagePeriodSelector(
    selectedPeriod: UsagePeriodOption,
    onSelectPeriod: (UsagePeriodOption) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    val outerShape = remember { LumaCardShape(12.dp) }
    val itemShape = remember { LumaCardShape(9.dp) }
    val thumbColor = colors.secondaryContainer
    val animatedIndex = animateFloatAsState(
        targetValue = selectedPeriod.ordinal.toFloat(),
        animationSpec = PrismSprings.pagePush(),
        label = "usage-period-thumb",
    )

    Surface(
        shape = outerShape,
        color = colors.surfaceContainerLow,
        modifier = modifier,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(3.dp)
                .height(28.dp)
                .drawWithCache {
                    val count = UsagePeriodOption.entries.size
                    val gapPx = 2.dp.toPx()
                    val tabWidth = if (count > 0) (size.width - gapPx * (count - 1)) / count.toFloat() else 0f
                    val thumbPath = Path().apply {
                        if (tabWidth > 0f && size.height > 0f) {
                            addSquircleRect(tabWidth, size.height, 9.dp.toPx())
                        }
                    }
                    onDrawBehind {
                        if (count <= 0) return@onDrawBehind
                        val maxIndex = (count - 1).coerceAtLeast(0).toFloat()
                        val progress = animatedIndex.value.coerceIn(0f, maxIndex)
                        val left = progress * (tabWidth + gapPx)
                        translate(left = left, top = 0f) {
                            drawPath(path = thumbPath, color = thumbColor)
                        }
                    }
                },
        ) {
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UsagePeriodOption.entries.forEach { option ->
                    val active = selectedPeriod == option
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(itemShape)
                            .clickable(role = Role.Tab) {
                                haptic.tick()
                                onSelectPeriod(option)
                            }
                            .semantics { selected = active }
                            .testTag("usage-window-${option.periodId}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            option.label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = if (active) colors.onSecondaryContainer else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

private fun <T> buildStableKeyedItems(items: List<T>, baseKey: (T) -> String): List<Pair<String, T>> {
    val seen = HashMap<String, Int>(items.size)
    return items.map { item ->
        val base = baseKey(item)
        val count = seen[base] ?: 0
        seen[base] = count + 1
        val unique = if (count == 0) base else "$base#$count"
        unique to item
    }
}

@Composable
private fun UsageLimitsPage(
    listState: LazyListState,
    environment: String,
    errorState: UsageErrorState?,
    onDismissError: () -> Unit,
    manualRefreshing: Boolean,
    limits: GlobalUsageLimits?,
    rolling30dCostByCli: Map<String, Double>?,
    loadingLimits: Boolean,
    bottomContentPadding: Dp,
    colors: ColorScheme,
    isDark: Boolean,
    langCode: String,
) {
    val providers = remember(limits) {
        val sorted = limits?.providers.orEmpty()
            .filter { it.status != "unconfigured" }
            .sortedBy(::providerLimitSortRank)
        buildStableKeyedItems(sorted) { "limit:${it.cli}" }
    }
    val inspection = LocalInspectionMode.current
    val nowMs by produceState(initialValue = System.currentTimeMillis(), limits?.generatedAt, inspection) {
        value = System.currentTimeMillis()
        if (!inspection) {
            while (true) {
                delay(30_000L)
                value = System.currentTimeMillis()
            }
        }
    }
    val hasRolling30d = rolling30dCostByCli != null

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = bottomContentPadding,
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item(key = "limits-env", contentType = "env-badge") {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                UsageEnvironmentBadge(
                    environment = environment,
                    modifier = Modifier.testTag("usage-environment-limits"),
                )
            }
        }
        if (errorState != null) {
            item(key = "limits-error", contentType = "error") {
                UsageErrorBanner(errorState, onDismissError)
            }
        }
        if (!manualRefreshing && limits == null && loadingLimits) {
            item(key = "limits-loading", contentType = "loading") {
                UsageLoadingPlaceholder(tr("正在读取限额…", "Loading quotas…"))
            }
        } else if (providers.isEmpty() && !loadingLimits) {
            item(key = "limits-empty", contentType = "empty") {
                Surface(
                    shape = LumaCardShape(22.dp),
                    color = colors.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            tr("暂无限额数据", "No quota data"),
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        )
                        Text(
                            tr("登录订阅账号后刷新", "Sign in to a subscription, then refresh"),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            itemsIndexed(
                items = providers,
                key = { _, entry -> entry.first },
                contentType = { _, _ -> "provider-limit-card" },
            ) { _, (_, provider) ->
                ProviderLimitCard(
                    provider = provider,
                    rolling30dCost = rolling30dCostByCli?.get(provider.cli),
                    hasRolling30dCost = hasRolling30d,
                    nowMs = nowMs,
                    colors = colors,
                    isDark = isDark,
                    langCode = langCode,
                )
            }
        }
    }
}

@Composable
private fun ProviderLimitCard(
    provider: ProviderLimitSnapshot,
    rolling30dCost: Double?,
    hasRolling30dCost: Boolean,
    nowMs: Long,
    colors: ColorScheme,
    isDark: Boolean,
    langCode: String,
) {
    val hasWindows = provider.windows.isNotEmpty() || provider.credits != null
    val accent = resolvedProviderColor(provider.cli, colors)
    val isHistorical = provider.source == "session_fallback" || provider.source == "historical"
    val historicalLabel = remember(isHistorical, provider.updatedAt, nowMs, langCode) {
        if (isHistorical) formatHistoricalUpdateTime(provider.updatedAt, nowMs) else null
    }
    val rolling30dLabel = remember(hasRolling30dCost, rolling30dCost) {
        if (!hasRolling30dCost) "—" else formatUsdCost(rolling30dCost ?: 0.0, approximate = (rolling30dCost ?: 0.0) > 0.0)
    }

    Surface(
        shape = LumaCardShape(22.dp),
        color = colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    ProviderIcon(provider.cli, selected = hasWindows, size = 24.dp)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f, fill = false),
                    ) {
                        Text(
                            cliDisplayLabel(provider.cli),
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (!provider.planType.isNullOrBlank()) {
                            Text(
                                "· ${provider.planType}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                val statusHint = when {
                    isHistorical -> (historicalLabel ?: tr("历史", "History")) to colors.onSurfaceVariant
                    provider.status == "error" -> tr("读取失败", "Unavailable") to colors.error
                    !hasWindows -> tr("未配置", "Not configured") to colors.onSurfaceVariant
                    else -> null
                }
                if (statusHint != null) {
                    Text(
                        statusHint.first,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = statusHint.second,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }

            if (provider.windows.isNotEmpty()) {
                UsageHairlineDivider(Modifier.padding(horizontal = 16.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    provider.windows.forEach { window ->
                        LimitWindowRow(
                            window = window,
                            accentColor = accent,
                            nowMs = nowMs,
                            colors = colors,
                            isDark = isDark,
                            langCode = langCode,
                        )
                    }
                }
            }

            if (hasWindows) {
                UsageHairlineDivider(Modifier.padding(horizontal = 16.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    provider.credits?.let { cred ->
                        val credLabel = when (cred.label.trim()) {
                            "", "额度", "Quota" -> tr("额度", "Quota")
                            "账户余额", "Account balance" -> tr("账户余额", "Account balance")
                            "可用额度", "Available credits" -> tr("可用额度", "Available credits")
                            "额外用量", "Extra usage" -> tr("额外用量", "Extra usage")
                            else -> cred.label
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                credLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                            Text(
                                formatUsageCreditsValue(cred),
                                style = (if (provider.windows.isEmpty()) {
                                    MaterialTheme.typography.titleMedium.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                                } else {
                                    MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
                                }).tabular(),
                                color = colors.onSurface,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr("近 30 天 API 估算", "30-day API estimate"),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            rolling30dLabel,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold).tabular(),
                            color = colors.onSurface.copy(alpha = 0.85f),
                        )
                    }
                }
            }

            if (!hasWindows && !provider.message.isNullOrBlank()) {
                UsageHairlineDivider(Modifier.padding(horizontal = 16.dp))
                Text(
                    provider.message,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (provider.status == "error") colors.error else colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LimitWindowRow(
    window: UsageLimitWindow,
    accentColor: Color,
    nowMs: Long,
    colors: ColorScheme,
    isDark: Boolean,
    langCode: String,
) {
    val remaining = (window.remainingPercent.takeIf { it.isFinite() } ?: 100.0).coerceIn(0.0, 100.0)
    val resetTimeFraction = remember(window.resetsAt, window.windowDurationMs, nowMs) {
        computeResetTimeFraction(window.resetsAt, window.windowDurationMs, nowMs)
    }
    val countdown = remember(window.resetsAt, nowMs, langCode) { formatResetCountdown(window.resetsAt, nowMs) }
    val displayLabel = remember(window.label, langCode) { formatUsageLimitLabel(window.label) }

    val lowAlertColor = if (isDark) Color(0xFFE07476) else Color(0xFFC95154)
    val warnColor = if (isDark) Color(0xFFD9A354) else Color(0xFFC78B36)
    val barFillColor = when {
        remaining <= 10.0 -> lowAlertColor.copy(alpha = if (isDark) 0.82f else 0.78f)
        remaining <= 25.0 -> warnColor.copy(alpha = if (isDark) 0.74f else 0.68f)
        else -> accentColor.copy(alpha = if (isDark) 0.72f else 0.62f)
    }
    val trackColor = usageTrackColor(colors)
    val surfaceColor = colors.surfaceContainerLow
    val tickColor = colors.onSurface.copy(alpha = 0.78f)
    val percentStyle = MaterialTheme.typography.titleLarge.copy(
        fontSize = 22.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.4).sp,
        fontWeight = FontWeight.Bold,
    ).tabular()

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    displayLabel,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        fontSize = 14.sp,
                        lineHeight = 18.sp,
                        fontWeight = FontWeight.Medium,
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (countdown != null) {
                    Text(
                        countdown,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                "${remaining.roundToInt()}%",
                style = percentStyle,
                color = if (remaining <= 10.0) lowAlertColor else colors.onSurface,
            )
        }

        Box(
            Modifier
                .fillMaxWidth()
                .height(12.dp)
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    val clip = Path().apply {
                        if (w > 0f && h > 0f) {
                            addSquircleRect(w, h, 5.dp.toPx())
                        }
                    }
                    val minFillPx = 4.dp.toPx()
                    val inset = 4.dp.toPx()
                    val gapHalf = 2.dp.toPx()
                    val markerW = 1.6.dp.toPx()
                    val markerVPad = 1.5.dp.toPx()
                    val markerRadius = CornerRadius(markerW / 2f, markerW / 2f)
                    onDrawBehind {
                        clipPath(clip) {
                            drawRect(color = trackColor, size = size)
                            val rawFill = (w * (remaining.toFloat() / 100f)).coerceIn(0f, w)
                            val fillWidth = if (remaining > 0.0) max(rawFill, minFillPx).coerceAtMost(w) else 0f
                            if (fillWidth > 0.5f) {
                                drawRect(color = barFillColor, size = Size(fillWidth, h))
                            }
                        }

                        if (resetTimeFraction != null && resetTimeFraction in 0.02f..0.98f) {
                            val markerX = (w * resetTimeFraction).coerceIn(inset, max(inset, w - inset))
                            drawRect(
                                color = surfaceColor,
                                topLeft = Offset(max(0f, markerX - gapHalf), 0f),
                                size = Size(min(w, gapHalf * 2f), h),
                            )
                            drawRoundRect(
                                color = tickColor,
                                topLeft = Offset(max(0f, markerX - markerW / 2f), markerVPad),
                                size = Size(markerW, (h - markerVPad * 2f).coerceAtLeast(2f)),
                                cornerRadius = markerRadius,
                            )
                        }
                    }
                },
        )
    }
}

@Composable
private fun UsageStatsPage(
    listState: LazyListState,
    selectedPeriod: UsagePeriodOption,
    onSelectPeriod: (UsagePeriodOption) -> Unit,
    errorState: UsageErrorState?,
    onDismissError: () -> Unit,
    manualRefreshing: Boolean,
    statsSummary: GlobalUsageSummary?,
    loadingSummary: Boolean,
    environment: String,
    bottomContentPadding: Dp,
    colors: ColorScheme,
) {
    val displayedModels = remember(statsSummary?.byModel) {
        val sorted = statsSummary?.byModel.orEmpty()
            .sortedWith(compareByDescending<ModelUsageTotal> { it.totalTokens }.thenByDescending { it.costUsd })
            .take(24)
        buildStableKeyedItems(sorted) { "model:${it.cli}:${it.model}" }
    }
    val singleCardShape = remember { LumaCardShape(22.dp) }
    val topCardShape = remember { RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp) }
    val bottomCardShape = remember { RoundedCornerShape(bottomStart = 22.dp, bottomEnd = 22.dp) }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = bottomContentPadding,
        ),
    ) {
        item(key = "stats-period", contentType = "period-selector") {
            UsagePeriodSelector(
                selectedPeriod = selectedPeriod,
                onSelectPeriod = onSelectPeriod,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
            )
        }
        if (errorState != null) {
            item(key = "stats-error", contentType = "error") {
                Box(Modifier.padding(bottom = 16.dp)) {
                    UsageErrorBanner(errorState, onDismissError)
                }
            }
        }
        if (!manualRefreshing && statsSummary == null && loadingSummary) {
            item(key = "stats-env-loading", contentType = "env-badge") {
                UsageEnvironmentBadge(
                    environment = environment,
                    modifier = Modifier
                        .padding(bottom = 16.dp)
                        .testTag("usage-environment-stats"),
                )
            }
            item(key = "stats-loading", contentType = "loading") {
                UsageLoadingPlaceholder(tr("正在读取用量…", "Loading usage…"))
            }
        } else if (statsSummary == null) {
            if (!loadingSummary) {
                item(key = "stats-empty", contentType = "empty") {
                    Surface(
                        shape = singleCardShape,
                        color = colors.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                tr("暂无用量数据", "No usage data"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                            UsageEnvironmentBadge(
                                environment = environment,
                                modifier = Modifier.testTag("usage-environment-stats"),
                            )
                        }
                    }
                }
            }
        } else {
            item(key = "stats-hero", contentType = "hero-card") {
                UsageStatsHeroCard(
                    summary = statsSummary,
                    selectedPeriod = selectedPeriod,
                    environment = environment,
                    colors = colors,
                    modifier = Modifier.padding(bottom = 20.dp),
                )
            }
            if (statsSummary.byProvider.isNotEmpty()) {
                item(key = "stats-by-cli", contentType = "by-cli-section") {
                    UsageByCliSection(
                        summary = statsSummary,
                        colors = colors,
                        modifier = Modifier.padding(bottom = 20.dp),
                    )
                }
            }
            item(key = "stats-totals", contentType = "totals-grid") {
                Box(Modifier.padding(bottom = 20.dp)) {
                    TotalsMetricGrid(summary = statsSummary)
                }
            }
            if (statsSummary.totals.categoryCostUsd.total > 0.0) {
                item(key = "stats-cost-breakdown", contentType = "cost-breakdown") {
                    Box(Modifier.padding(bottom = 20.dp)) {
                        CostCategoryBreakdownCard(statsSummary.totals.categoryCostUsd)
                    }
                }
            }
            if (statsSummary.activity.days.isNotEmpty()) {
                item(key = "stats-heatmap", contentType = "activity-heatmap") {
                    Box(Modifier.padding(bottom = 20.dp)) {
                        UsageActivityHeatmapCard(activity = statsSummary.activity)
                    }
                }
            }
            if (displayedModels.isNotEmpty()) {
                item(key = "stats-top-models-header", contentType = "section-header") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 4.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr("模型排行", "Top models"),
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.2.sp,
                            ),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            tr("* API 费率估算", "* API estimate"),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant.copy(alpha = 0.8f),
                        )
                    }
                }
                val lastModelIndex = displayedModels.lastIndex
                itemsIndexed(
                    items = displayedModels,
                    key = { _, entry -> entry.first },
                    contentType = { _, _ -> "top-model-row" },
                ) { index, (_, m) ->
                    val rowShape = when {
                        lastModelIndex == 0 -> singleCardShape
                        index == 0 -> topCardShape
                        index == lastModelIndex -> bottomCardShape
                        else -> RectangleShape
                    }
                    Surface(
                        shape = rowShape,
                        color = colors.surfaceContainerLow,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (index == lastModelIndex) Modifier.padding(bottom = 20.dp) else Modifier),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            if (index > 0) {
                                UsageHairlineDivider(Modifier.padding(start = 16.dp))
                            }
                            UsageTopModelRow(model = m, colors = colors)
                        }
                    }
                }
            }
            item(key = "stats-pricing-footer", contentType = "pricing-footer") {
                PricingSourceFooter(pricingSource = statsSummary.pricingSource)
            }
        }
    }
}

internal fun GlobalUsageSummary.activePeriodCount(): Int = when {
    period == "all" && granularity == "month" && activity.activeMonths > 0 -> activity.activeMonths
    period == "all" && granularity == "day" && activity.activeDays > 0 -> activity.activeDays
    else -> buckets.count { it.totalTokens > 0L }
}

internal fun UsagePeriodBucket.detailTitle(): String {
    if (endDate == date) return tr("$date 明细", "$date details")
    val last = if (date.take(4) == endDate.take(4)) endDate.removePrefix(date.take(5)) else endDate
    return "$date – $last"
}

private fun GlobalUsageSummary.overviewTitle(periodOption: UsagePeriodOption): String {
    val title = tr("${periodOption.label}总览", "${periodOption.label} overview")
    if (periodOption != UsagePeriodOption.ALL) return title
    val interval = when {
        granularity == "day" && bucketSize == 1 -> return title
        granularity == "day" -> tr("每 ${bucketSize} 天", "Every $bucketSize days")
        granularity != "month" -> return title
        bucketSize == 1 -> tr("每月", "Monthly")
        bucketSize == 3 -> tr("每季度", "Quarterly")
        bucketSize == 6 -> tr("每半年", "Half-yearly")
        bucketSize == 12 -> tr("每年", "Yearly")
        bucketSize % 12 == 0 -> tr("每 ${bucketSize / 12} 年", "Every ${bucketSize / 12} years")
        else -> tr("每 ${bucketSize} 个月", "Every $bucketSize months")
    }
    return tr("$title · $interval", "All time · $interval")
}

@Composable
internal fun UsageStatsHeroCard(
    summary: GlobalUsageSummary,
    selectedPeriod: UsagePeriodOption,
    environment: String,
    colors: ColorScheme,
    modifier: Modifier = Modifier,
) {
    val totals = summary.totals
    val hasApproximate = totals.modelPricedCostUsd > 0.0
    var selectedBucketIdx by remember(
        summary.period, summary.granularity, summary.bucketSize, summary.buckets.firstOrNull()?.date, summary.buckets.size,
    ) { mutableStateOf<Int?>(null) }
    val activeBucket = selectedBucketIdx?.let { summary.buckets.getOrNull(it) }
    val providers = remember(summary.byProvider) { summary.byProvider.map { it.cli } }

    Surface(
        shape = LumaCardShape(22.dp),
        color = colors.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(horizontal = 18.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    activeBucket?.detailTitle() ?: summary.overviewTitle(selectedPeriod),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (activeBucket != null) colors.onSurface else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.width(8.dp))
                if (activeBucket != null) {
                    Text(
                        tr("返回总览", "Overview"),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                        color = colors.primary,
                        modifier = Modifier
                            .clip(LumaCardShape(6.dp))
                            .clickable(role = Role.Button) { selectedBucketIdx = null }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                } else {
                    UsageEnvironmentBadge(
                        environment = environment,
                        modifier = Modifier.testTag("usage-environment-stats"),
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                val heroTokens = activeBucket?.totalTokens ?: totals.totalTokens
                val heroCost = activeBucket?.costUsd ?: totals.costUsd
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        formatCompactTokens(heroTokens),
                        style = MaterialTheme.typography.displaySmall.copy(
                            fontSize = 34.sp,
                            lineHeight = 38.sp,
                            letterSpacing = (-0.8).sp,
                            fontWeight = FontWeight.Bold,
                        ).tabular(),
                        color = colors.onSurface,
                    )
                    Text(
                        "Token",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        formatUsdCost(heroCost, approximate = hasApproximate && heroCost > 0.0),
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 20.sp,
                            lineHeight = 26.sp,
                            letterSpacing = (-0.3).sp,
                            fontWeight = FontWeight.SemiBold,
                        ).tabular(),
                        color = colors.onSurface.copy(alpha = 0.78f),
                    )
                    Text(
                        tr("API 估算", "API estimate"),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }

            if (activeBucket != null) {
                val cliItems = remember(activeBucket) {
                    activeBucket.byCli.entries
                        .filter { it.value.totalTokens > 0L || it.value.costUsd > 0.0 }
                        .sortedByDescending { it.value.totalTokens }
                }
                if (cliItems.isEmpty()) {
                    Text(
                        tr("暂无记录", "No activity"),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                } else {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        cliItems.forEach { (cli, v) ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    Modifier
                                        .size(6.dp)
                                        .background(resolvedProviderColor(cli, colors), CircleShape),
                                )
                                Text(
                                    "${cliDisplayLabel(cli)} ${formatCompactTokens(v.totalTokens)} (${formatUsdCost(v.costUsd, approximate = true)})",
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            } else {
                val subParts = buildList {
                    add(tr("${totals.events} 次请求", "${totals.events} requests"))
                    if (totals.cacheSavingsUsd > 0.0) {
                        add(tr("缓存省 ${formatUsdCost(totals.cacheSavingsUsd, approximate = true)}", "Cache saved ${formatUsdCost(totals.cacheSavingsUsd, approximate = true)}"))
                    }
                    if (totals.providerReportedCostUsd > 0.0 && totals.modelPricedCostUsd > 0.0) {
                        add(tr("实报 ${formatUsdCost(totals.providerReportedCostUsd)}", "Reported ${formatUsdCost(totals.providerReportedCostUsd)}"))
                    }
                }
                Text(
                    subParts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    color = colors.onSurfaceVariant,
                )
            }

            if (summary.buckets.isNotEmpty()) {
                UsageStackedBarChart(
                    buckets = summary.buckets,
                    providers = providers,
                    selectedIndex = selectedBucketIdx,
                    onSelectBucket = { selectedBucketIdx = it },
                )
            }
        }
    }
}

@Composable
private fun UsageByCliSection(
    summary: GlobalUsageSummary,
    colors: ColorScheme,
    modifier: Modifier = Modifier,
) {
    var expandedClis by remember { mutableStateOf(emptySet<String>()) }
    val totalProviderTokens = remember(summary.byProvider) {
        summary.byProvider.sumOf { it.totalTokens }.toDouble().takeIf { it > 0.0 } ?: 1.0
    }
    val modelsByCli = remember(summary.byModel) {
        summary.byModel
            .groupBy { it.cli }
            .mapValues { (_, list) ->
                list.sortedWith(compareByDescending<ModelUsageTotal> { it.totalTokens }.thenByDescending { it.costUsd })
            }
    }
    val trackColor = usageTrackColor(colors)

    Box(modifier) {
        UsageSection(title = tr("CLI 用量", "By CLI")) {
            summary.byProvider.forEachIndexed { idx, p ->
                if (idx > 0) {
                    UsageHairlineDivider(Modifier.padding(start = 16.dp))
                }
                val share = (p.totalTokens.toDouble() / totalProviderTokens).coerceIn(0.0, 1.0)
                val pColor = resolvedProviderColor(p.cli, colors)
                val isExpanded = p.cli in expandedClis
                val cliModels = modelsByCli[p.cli].orEmpty()

                Column(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            expandedClis = if (isExpanded) expandedClis - p.cli else expandedClis + p.cli
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .background(pColor, CircleShape),
                            )
                            Text(
                                cliDisplayLabel(p.cli),
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${(share * 100.0).roundToInt()}%",
                                style = MaterialTheme.typography.labelSmall.tabular(),
                                color = colors.onSurfaceVariant,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                formatCompactTokens(p.totalTokens),
                                style = MaterialTheme.typography.bodyLarge.copy(
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ).tabular(),
                                color = colors.onSurface,
                            )
                            Text(
                                if (isExpanded) "▴" else "▾",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant.copy(alpha = 0.65f),
                            )
                        }
                    }

                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(trackColor),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(share.toFloat().coerceIn(0.015f, 1f))
                                .fillMaxHeight()
                                .clip(CircleShape)
                                .background(pColor),
                        )
                    }

                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            tr("${p.events} 次 · 缓存命中 ${p.cacheHitPercent}%", "${p.events} req · Cache ${p.cacheHitPercent}%"),
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            formatUsdCost(p.costUsd, approximate = p.modelPricedCostUsd > 0.0),
                            style = MaterialTheme.typography.labelSmall.tabular(),
                            color = colors.onSurfaceVariant,
                        )
                    }

                    AnimatedVisibility(
                        visible = isExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut(),
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            UsageHairlineDivider()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(IntrinsicSize.Min),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    Modifier
                                        .width(1.5.dp)
                                        .fillMaxHeight()
                                        .clip(CircleShape)
                                        .background(pColor.copy(alpha = 0.45f)),
                                )
                                Column(
                                    Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val detailMeta = buildList {
                                        add(tr("输入缓存命中 ${p.cacheHitPercent}%", "Input cache ${p.cacheHitPercent}%"))
                                        if (p.cacheSavingsUsd > 0.0) {
                                            add(tr("省 ${formatUsdCost(p.cacheSavingsUsd, approximate = true)}", "Saved ${formatUsdCost(p.cacheSavingsUsd, approximate = true)}"))
                                        }
                                        if (p.reasoningTokens > 0L) {
                                            add(tr("思考 ${formatCompactTokens(p.reasoningTokens)}", "Reasoning ${formatCompactTokens(p.reasoningTokens)}"))
                                        }
                                    }.joinToString(" · ")
                                    Text(
                                        detailMeta,
                                        style = MaterialTheme.typography.labelSmall.tabular(),
                                        color = colors.onSurfaceVariant,
                                    )

                                    cliModels.forEachIndexed { mIdx, m ->
                                        if (mIdx > 0) {
                                            UsageHairlineDivider()
                                        }
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Column(
                                                Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Text(
                                                    m.model,
                                                    style = MaterialTheme.typography.bodySmall.copy(
                                                        fontSize = 13.sp,
                                                        fontWeight = FontWeight.Medium,
                                                    ),
                                                    color = colors.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                val uiHint = if (m.uiLabels.isNotEmpty()) {
                                                    "${m.uiLabels.joinToString(" / ")} · "
                                                } else {
                                                    ""
                                                }
                                                Text(
                                                    tr(
                                                        "${uiHint}输入 ${formatCompactTokens(m.inputTokens)} · 输出 ${formatCompactTokens(m.outputTokens)}",
                                                        "${uiHint}In ${formatCompactTokens(m.inputTokens)} · Out ${formatCompactTokens(m.outputTokens)}",
                                                    ),
                                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                                    color = colors.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            val mCostTag = when (m.costSource) {
                                                "unpriced" -> tr("未定价", "Unpriced")
                                                "modelPriced", "mixed" -> formatUsdCost(m.costUsd) + "*"
                                                else -> formatUsdCost(m.costUsd)
                                            }
                                            Column(
                                                horizontalAlignment = Alignment.End,
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Text(
                                                    formatCompactTokens(m.totalTokens),
                                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold).tabular(),
                                                    color = colors.onSurface,
                                                )
                                                Text(
                                                    mCostTag,
                                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                                    color = colors.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UsageTopModelRow(
    model: ModelUsageTotal,
    colors: ColorScheme,
) {
    val mColor = resolvedProviderColor(model.cli, colors)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .background(mColor, CircleShape),
        )
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                model.model,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val uiSuffix = if (model.uiLabels.isNotEmpty()) " · ${model.uiLabels.first()}" else ""
            Text(
                tr(
                    "${cliDisplayLabel(model.cli)}$uiSuffix · 输入 ${formatCompactTokens(model.inputTokens)} · 输出 ${formatCompactTokens(model.outputTokens)}",
                    "${cliDisplayLabel(model.cli)}$uiSuffix · In ${formatCompactTokens(model.inputTokens)} · Out ${formatCompactTokens(model.outputTokens)}",
                ),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val costTag = when (model.costSource) {
                "unpriced" -> tr("未定价", "Unpriced")
                "modelPriced", "mixed" -> formatUsdCost(model.costUsd) + "*"
                else -> formatUsdCost(model.costUsd)
            }
            Text(
                formatCompactTokens(model.totalTokens),
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold).tabular(),
                color = colors.onSurface,
            )
            Text(
                costTag,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurfaceVariant,
            )
        }
    }
}

private val PRICING_SYNC_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

internal fun formatPricingSyncTime(iso: String, zoneId: ZoneId = ZoneId.systemDefault()): String? {
    val trimmed = iso.trim()
    if (trimmed.isEmpty()) return null
    val instant = runCatching { Instant.parse(trimmed) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
        ?: return null
    return PRICING_SYNC_FORMATTER.withZone(zoneId).format(instant)
}

@Composable
private fun PricingSourceFooter(pricingSource: UsagePricingSource) {
    val colors = MaterialTheme.colorScheme
    val uriHandler = LocalUriHandler.current
    val syncTime = remember(pricingSource.updatedAt) { formatPricingSyncTime(pricingSource.updatedAt) }
    val isRemoteActive = pricingSource.mode == "online" || pricingSource.mode == "cached"

    Column(
        Modifier
            .fillMaxWidth()
            .testTag("usage-pricing-source-footer")
            .padding(top = 2.dp, start = 4.dp, end = 4.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val headerText = if (isRemoteActive) {
            val detailParts = buildList {
                if (syncTime != null) add(tr("更新于 $syncTime", "updated $syncTime"))
                if (pricingSource.modelCount > 0) add(tr("${pricingSource.modelCount} 个模型", "${pricingSource.modelCount} models"))
            }
            if (detailParts.isNotEmpty()) {
                tr(
                    "费率（${detailParts.joinToString(" · ")}）",
                    "Rates (${detailParts.joinToString(" · ")})",
                )
            } else {
                tr("费率来源", "Rate sources")
            }
        } else {
            tr(
                "离线费率 · 刷新以更新",
                "Offline rates · Refresh to update",
            )
        }
        Text(
            headerText,
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = colors.onSurfaceVariant,
        )

        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            pricingSource.sources.forEach { src ->
                val label = "${src.name} ↗"
                Surface(
                    shape = CircleShape,
                    color = colors.surfaceContainerLow,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) {
                            val trimmedUrl = src.url.trim()
                            val lowerUrl = trimmedUrl.lowercase(Locale.US)
                            if (lowerUrl.startsWith("https://") || lowerUrl.startsWith("http://")) {
                                runCatching { uriHandler.openUri(trimmedUrl) }
                            }
                        },
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .background(
                                    if (src.active) colors.primary else colors.outline.copy(alpha = 0.55f),
                                    CircleShape,
                                ),
                        )
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        Text(
            tr(
                "按公开 API 费率估算",
                "Estimated at public API rates",
            ),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant.copy(alpha = 0.72f),
        )
    }
}

@Composable
private fun UsageActivityHeatmapCard(activity: UsageActivitySummary) {
    val colors = MaterialTheme.colorScheme
    val days = activity.days
    if (days.isEmpty()) return

    var selectedDayIdx by remember(days.size) { mutableStateOf<Int?>(null) }
    val inspectedDay = selectedDayIdx?.let { days.getOrNull(it) }
    val cols = (days.size + 6) / 7
    val maxLog = remember(days) {
        val peak = days.maxOfOrNull { it.totalTokens }?.coerceAtLeast(1L) ?: 1L
        ln(peak.toDouble() + 1.0).coerceAtLeast(1.0)
    }

    val emptyCell = colors.surfaceContainerHighest.copy(alpha = 0.72f)
    val highlightBorder = colors.primary
    val cellColors = remember(days, maxLog, colors) {
        List(days.size) { idx ->
            val tokens = days[idx].totalTokens
            if (tokens <= 0L) {
                emptyCell
            } else {
                val ratio = (ln(tokens.toDouble() + 1.0) / maxLog).toFloat().coerceIn(0.24f, 1f)
                usageAccentTone(colors, ratio)
            }
        }
    }

    UsageSection(title = tr("活跃记录", "Activity")) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(88.dp)
                    .pointerInput(days.size, cols) {
                        detectTapGestures { pos ->
                            if (cols <= 0) return@detectTapGestures
                            val c = ((pos.x / size.width) * cols).toInt().coerceIn(0, cols - 1)
                            val r = ((pos.y / size.height) * 7).toInt().coerceIn(0, 6)
                            val idx = c * 7 + r
                            if (idx in days.indices) {
                                selectedDayIdx = if (selectedDayIdx == idx) null else idx
                            }
                        }
                    }
                    .drawWithCache {
                        val gap = 2.5.dp.toPx()
                        val cellW = if (cols > 0) max(2f, (size.width - gap * (cols - 1)) / cols.toFloat()) else 0f
                        val cellH = max(2f, (size.height - gap * 6f) / 7f)
                        val cellSize = Size(cellW, cellH)
                        val radius = CornerRadius(2.5.dp.toPx(), 2.5.dp.toPx())
                        val highlightStroke = Stroke(width = 1.4.dp.toPx())
                        onDrawBehind {
                            if (cols <= 0) return@onDrawBehind
                            for (idx in cellColors.indices) {
                                val col = idx / 7
                                val row = idx % 7
                                val topLeft = Offset(col * (cellW + gap), row * (cellH + gap))
                                drawRoundRect(
                                    color = cellColors[idx],
                                    topLeft = topLeft,
                                    size = cellSize,
                                    cornerRadius = radius,
                                )
                                if (selectedDayIdx == idx) {
                                    drawRoundRect(
                                        color = highlightBorder,
                                        topLeft = topLeft,
                                        size = cellSize,
                                        cornerRadius = radius,
                                        style = highlightStroke,
                                    )
                                }
                            }
                        }
                    },
            )

            val footerText = if (inspectedDay != null) {
                "${inspectedDay.date} · ${formatCompactTokens(inspectedDay.totalTokens)} · ${formatUsdCost(inspectedDay.costUsd, approximate = inspectedDay.costUsd > 0.0)}"
            } else if (activity.peakDayDate != null && activity.peakDayTokens > 0L) {
                tr("峰值 ${activity.peakDayDate} · ${formatCompactTokens(activity.peakDayTokens)}", "Peak ${activity.peakDayDate} · ${formatCompactTokens(activity.peakDayTokens)}")
            } else {
                tr("保留历史日度记录", "Daily history retained")
            }
            Text(
                footerText,
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UsageStackedBarChart(
    buckets: List<UsagePeriodBucket>,
    providers: List<String>,
    selectedIndex: Int? = null,
    onSelectBucket: (Int?) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val maxBucketVal = remember(buckets) {
        buckets.maxOfOrNull { it.totalTokens.toDouble() }?.takeIf { it > 0.0 } ?: 1.0
    }
    val providerColors = remember(providers, colors) {
        providers.associateWith { resolvedProviderColor(it, colors) }
    }
    val fallbackBarColor = usageAccentTone(colors, 0.5f)
    val baselineColor = usageHairlineColor(colors)
    val selectedSlotTint = colors.primary.copy(alpha = 0.09f)
    val latestSelectedIndex by rememberUpdatedState(selectedIndex)
    val latestOnSelectBucket by rememberUpdatedState(onSelectBucket)

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(172.dp)
                .testTag("usage-stacked-bars")
                .pointerInput(buckets.size) {
                    detectTapGestures { offset ->
                        if (buckets.isEmpty() || size.width <= 0) return@detectTapGestures
                        val idx = ((offset.x / size.width) * buckets.size).toInt().coerceIn(0, buckets.lastIndex)
                        latestOnSelectBucket(if (latestSelectedIndex == idx) null else idx)
                    }
                }
                .drawWithCache {
                    val barPath = Path()
                    val count = buckets.size
                    val totalW = size.width
                    val totalH = size.height
                    val slotW = if (count > 0) totalW / count.toFloat() else 0f
                    val gap = (slotW * 0.18f).coerceIn(1.5f, 4.dp.toPx())
                    val barW = max(2f, slotW - gap)
                    val topRadius = CornerRadius(3.dp.toPx().coerceAtMost(barW / 2f), 3.dp.toPx().coerceAtMost(barW / 2f))
                    val slotCorner = CornerRadius(5.dp.toPx(), 5.dp.toPx())
                    val topInsetPx = 2.dp.toPx()
                    val baselineStrokePx = 0.5.dp.toPx()
                    onDrawBehind {
                        if (count == 0) return@onDrawBehind
                        for (idx in 0 until count) {
                            val bucket = buckets[idx]
                            val x = idx * slotW + gap / 2f
                            val isSelected = selectedIndex == idx
                            val alphaFactor = if (selectedIndex == null || isSelected) 1f else 0.30f
                            if (isSelected) {
                                drawRoundRect(
                                    color = selectedSlotTint,
                                    topLeft = Offset(idx * slotW, 0f),
                                    size = Size(slotW, totalH),
                                    cornerRadius = slotCorner,
                                )
                            }
                            val bucketTotal = bucket.totalTokens.toDouble()
                            if (bucketTotal > 0.0) {
                                val barTotalH = ((bucketTotal / maxBucketVal).toFloat().coerceIn(0.03f, 1f)) * (totalH - topInsetPx)
                                val barTop = (totalH - barTotalH).coerceAtLeast(0f)
                                barPath.rewind()
                                barPath.addRoundRect(
                                    RoundRect(
                                        rect = Rect(x, barTop, x + barW, totalH),
                                        topLeft = topRadius,
                                        topRight = topRadius,
                                        bottomLeft = CornerRadius.Zero,
                                        bottomRight = CornerRadius.Zero,
                                    ),
                                )
                                clipPath(barPath) {
                                    var currentBottom = totalH
                                    for (pIdx in providers.indices) {
                                        val cli = providers[pIdx]
                                        val cliSlot = bucket.byCli[cli] ?: continue
                                        val cliVal = cliSlot.totalTokens.toDouble()
                                        if (cliVal <= 0.0) continue
                                        val segH = ((cliVal / bucketTotal).toFloat() * barTotalH).coerceAtLeast(1.5f)
                                        val top = max(barTop, currentBottom - segH)
                                        val baseC = providerColors[cli] ?: fallbackBarColor
                                        drawRect(
                                            color = baseC.copy(alpha = alphaFactor),
                                            topLeft = Offset(x, top),
                                            size = Size(barW, (currentBottom - top).coerceAtLeast(0f)),
                                        )
                                        currentBottom = top
                                    }
                                }
                            }
                        }

                        drawLine(
                            color = baselineColor,
                            start = Offset(0f, totalH - baselineStrokePx),
                            end = Offset(totalW, totalH - baselineStrokePx),
                            strokeWidth = baselineStrokePx,
                        )
                    }
                },
        )

        if (buckets.size >= 2) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    buckets.first().label,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                )
                Text(
                    buckets[buckets.size / 2].label,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                )
                Text(
                    buckets.last().label,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = colors.onSurfaceVariant.copy(alpha = 0.78f),
                )
            }
        }

        if (providers.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                providers.forEach { cli ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .background(providerColors[cli] ?: usageAccentTone(colors, 0.5f), CircleShape),
                        )
                        Text(
                            cliDisplayLabel(cli),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CostCategoryBreakdownCard(breakdown: CategoryCostBreakdown) {
    val colors = MaterialTheme.colorScheme
    val total = breakdown.total.takeIf { it > 0.0 } ?: return
    val items = listOf(
        Triple(tr("输出与思考", "Output & reasoning"), breakdown.output, usageAccentTone(colors, 0.94f)),
        Triple(tr("缓存写入", "Cache write"), breakdown.cacheWrite, usageAccentTone(colors, 0.68f)),
        Triple(tr("未缓存输入", "Uncached input"), breakdown.input, usageAccentTone(colors, 0.44f)),
        Triple(tr("缓存读取", "Cache read"), breakdown.cacheRead, usageAccentTone(colors, 0.22f)),
    )
    val visible = items.filter { it.second > 0.0 }
    if (visible.isEmpty()) return

    UsageSection(title = tr("费用构成", "Cost breakdown")) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(8.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                visible.forEach { (_, value, color) ->
                    val frac = (value / total).toFloat().coerceAtLeast(0.015f)
                    Box(
                        Modifier
                            .weight(frac)
                            .fillMaxHeight()
                            .clip(LumaCardShape(3.dp))
                            .background(color),
                    )
                }
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                visible.forEach { (label, value, color) ->
                    val pct = ((value / total) * 100.0).roundToInt()
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(LumaCardShape(2.5.dp))
                                .background(color),
                        )
                        Text(
                            label,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            "${formatUsdCost(value, approximate = true)} ($pct%)",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold).tabular(),
                            color = colors.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TotalsMetricGrid(summary: GlobalUsageSummary) {
    val colors = MaterialTheme.colorScheme
    val totals = summary.totals
    val totalInput = totals.uncachedInputTokens + totals.cachedInputTokens + totals.cacheCreationTokens
    val cacheHitPct = if (totalInput > 0L) ((totals.cachedInputTokens.toDouble() / totalInput.toDouble()) * 100.0).roundToInt() else 0
    val unpricedPct = if (totals.totalTokens > 0L) ((totals.unpricedTokens.toDouble() / totals.totalTokens.toDouble()) * 100.0).roundToInt() else 0

    val activeBuckets = summary.activePeriodCount()
    val avgPerActive = if (activeBuckets > 0) totals.totalTokens / activeBuckets else 0L
    val avgTitle = when (summary.granularity) {
        "hour" -> tr("时均 Token", "Per active hour")
        "month" -> tr("月均 Token", "Per active month")
        else -> tr("日均 Token", "Per active day")
    }
    val avgSub = if (activeBuckets > 0) {
        when (summary.granularity) {
            "hour" -> tr("$activeBuckets 个活跃小时", "$activeBuckets active hours")
            "month" -> tr("$activeBuckets 个活跃月", "$activeBuckets active months")
            else -> tr("$activeBuckets 个活跃天", "$activeBuckets active days")
        }
    } else {
        tr("${totals.events} 次请求", "${totals.events} requests")
    }
    val cacheSavingsSub = if (totals.costUsd > 0.0 && totals.cacheSavingsUsd > 0.0) {
        tr(
            "约为费用 ${String.format(Locale.US, "%.1f", totals.cacheSavingsUsd / totals.costUsd)}x",
            "${String.format(Locale.US, "%.1f", totals.cacheSavingsUsd / totals.costUsd)}x raw cost",
        )
    } else {
        tr("相对未缓存输入费率", "vs. uncached input rate")
    }

    val cells = listOf(
        Triple(avgTitle, formatCompactTokens(avgPerActive), avgSub),
        Triple(tr("缓存节省", "Cache savings"), formatUsdCost(totals.cacheSavingsUsd, approximate = totals.cacheSavingsUsd > 0.0), cacheSavingsSub),
        Triple(tr("缓存输入", "Cached input"), formatCompactTokens(totals.cachedInputTokens), tr("命中率 $cacheHitPct%", "$cacheHitPct% hit rate")),
        Triple(tr("未缓存输入", "Uncached input"), formatCompactTokens(totals.uncachedInputTokens), if (totals.cacheCreationTokens > 0) tr("含写入 ${formatCompactTokens(totals.cacheCreationTokens)}", "incl. ${formatCompactTokens(totals.cacheCreationTokens)} write") else tr("直接输入", "Direct input")),
        Triple(tr("输出与思考", "Output & reasoning"), formatCompactTokens(totals.outputTokens + totals.reasoningTokens), if (totals.reasoningTokens > 0) tr("思考 ${formatCompactTokens(totals.reasoningTokens)}", "${formatCompactTokens(totals.reasoningTokens)} reasoning") else tr("模型输出", "Model output")),
        Triple(tr("未定价占比", "Unpriced share"), "$unpricedPct%", "${formatCompactTokens(totals.unpricedTokens)} tok"),
    )

    val hairline = usageHairlineColor(colors)
    UsageSection(title = tr("汇总指标", "Totals")) {
        for (rowIdx in 0 until 3) {
            if (rowIdx > 0) {
                UsageHairlineDivider()
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(IntrinsicSize.Min),
            ) {
                val left = cells[rowIdx * 2]
                val right = cells[rowIdx * 2 + 1]
                MetricGridCell(
                    title = left.first,
                    value = left.second,
                    subtitle = left.third,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(0.5.dp)
                        .background(hairline),
                )
                MetricGridCell(
                    title = right.first,
                    value = right.second,
                    subtitle = right.third,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun MetricGridCell(
    title: String,
    value: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(
            title,
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            value,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = 19.sp,
                lineHeight = 24.sp,
                letterSpacing = (-0.3).sp,
                fontWeight = FontWeight.SemiBold,
            ).tabular(),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = colors.onSurfaceVariant.copy(alpha = 0.80f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
