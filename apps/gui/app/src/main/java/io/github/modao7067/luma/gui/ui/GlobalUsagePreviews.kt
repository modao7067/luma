package io.github.modao7067.luma.gui.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.LumaTheme
import java.time.LocalDate

internal fun allTimeUsageFixture(quarterly: Boolean = false): GlobalUsageSummary {
    val names = listOf("Antigravity", "Codex", "Claude Code", "OpenCode")
    val first = if (quarterly) LocalDate.of(2017, 1, 1) else LocalDate.of(2026, 10, 1)
    fun boundary(i: Int) = if (quarterly) first.plusMonths(3L * i) else first.plusDays(2L * i)
    val count = if (quarterly) 40 else 45
    val buckets = List(count) { i ->
        val values = names.mapIndexed { j, name ->
            val tokens = ((i * (17 + j * 12) + 3) % 23 + 1) * (i + 5L) * (4 - j) * 100_000L
            name to UsageBucketCliValue(tokens, tokens / 1_000_000.0)
        }.toMap()
        val start = boundary(i)
        val end = boundary(i + 1).minusDays(1)
        val anchor = if (i == count - 1) end else start
        UsagePeriodBucket(
            start.toString(), if (quarterly) anchor.toString().take(7) else anchor.toString().takeLast(5),
            values.values.sumOf { it.totalTokens }, values.values.sumOf { it.costUsd }, values, end.toString(),
        )
    }
    val providers = names.map { name ->
        val tokens = buckets.sumOf { it.byCli.getValue(name).totalTokens }
        val cost = tokens / 1_000_000.0
        ProviderUsageTotal(name, count, tokens, tokens, 0L, 0L, 0L, 0L, cost, 0.0, cost, 0L)
    }
    return GlobalUsageSummary(
        period = "all", days = (boundary(count).toEpochDay() - first.toEpochDay()).toInt(),
        granularity = if (quarterly) "month" else "day", bucketSize = if (quarterly) 3 else 2,
        buckets = buckets, byProvider = providers,
        totals = UsageTotals(
            events = count * names.size, totalTokens = buckets.sumOf { it.totalTokens },
            costUsd = buckets.sumOf { it.costUsd }, modelPricedCostUsd = buckets.sumOf { it.costUsd },
        ),
    )
}

@Composable
private fun UsageOverviewPreview(quarterly: Boolean) = LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = quarterly) {
    Surface {
        UsageStatsHeroCard(
            allTimeUsageFixture(quarterly), UsagePeriodOption.ALL, "root", MaterialTheme.colorScheme,
            Modifier.padding(16.dp),
        )
    }
}

@Preview(name = "Usage · 90 days", widthDp = 393)
@Composable internal fun UsageNinetyDaysPreview() = UsageOverviewPreview(false)

@Preview(name = "Usage · 10 years", widthDp = 340)
@Composable internal fun UsageTenYearsPreview() = UsageOverviewPreview(true)
