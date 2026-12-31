package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.account.displayGroups
import me.rerere.rikkahub.data.ai.account.periodRank
import me.rerere.rikkahub.data.gemini.GeminiUsageWindow
import me.rerere.rikkahub.data.ai.account.GoogleRoster
import me.rerere.rikkahub.data.ai.account.GoogleSeat
import me.rerere.rikkahub.data.ai.account.GoogleUsage
import me.rerere.rikkahub.data.ai.account.QuotaLine
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun GoogleAccountCards(
    roster: GoogleRoster,
    busy: Boolean,
    refreshing: String?,
    identifying: String?,
    errorId: String?,
    onAdd: () -> Unit,
    onSelect: (String) -> Unit,
    onEnabledChange: (String, Boolean) -> Unit,
    onIdentify: (String) -> Unit,
    onOrder: (List<String>) -> Unit,
    onRename: (String, String) -> Unit,
    onRemove: (String) -> Unit,
    onKeep: (Boolean) -> Unit,
    onRefresh: (String) -> Unit,
    removeText: String,
) {
    val drag = remember { AccountPageDrag() }
    val dragging by remember(drag) { derivedStateOf { drag.ghost != null } }
    val live by rememberUpdatedState(roster)
    val idle by rememberUpdatedState(!busy && refreshing == null && identifying == null)
    val saveOrder by rememberUpdatedState(onOrder)
    val ids = roster.rows.map { it.id }
    val canDrag = idle && ids.size > 1
    val enabled = idle && !dragging
    fun canAct() = idle && drag.ghost == null && live == roster

    // Use the roster generation, not a separate display preference, as the drag baseline.
    val dragModifier = if (canDrag) {
        drag.listModifier(
            scrollState = LocalAccountPageScrollState.current,
            order = ids,
            rawIds = ids,
            preference = roster.epoch.toString(),
            currentPreference = { live.epoch.toString() },
            currentIds = { live.rows.map { it.id } },
            currentCardData = { live.rows },
            cardData = roster.rows,
            onSave = { encoded ->
                val order = encoded.lines()
                if (idle && live == roster && order != ids && order.size == ids.size && order.toSet() == ids.toSet()) {
                    saveOrder(order)
                }
            },
        )
    } else Modifier

    CompositionLocalProvider(LocalAccountDrag provides drag.takeIf { canDrag }) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { if (canAct()) onAdd() },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth().accountDragAction(),
            ) { Text("添加账号") }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("多账号保缓存", style = MaterialTheme.typography.titleSmall)
                    if (roster.keep) {
                        Text("当前账号额度用完后按顺序切换", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Switch(
                    checked = roster.keep,
                    onCheckedChange = { if (canAct()) onKeep(it) },
                    enabled = enabled,
                    modifier = Modifier.accountDragAction(),
                )
            }
            Box(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.fillMaxWidth().then(dragModifier),
                    verticalArrangement = Arrangement.spacedBy(AccountRowGap),
                ) {
                    roster.rows.forEachIndexed { index, row ->
                        key(row.id, row.instance) {
                            val slot = if (canDrag) drag.slotModifier(row.id) else Modifier
                            val card = if (canDrag) drag.cardModifier(row.id, index) else Modifier
                            Box(Modifier.fillMaxWidth().then(slot)) {
                                Box(Modifier.fillMaxWidth().then(card)) {
                                    GoogleAccountCard(
                                        row = row,
                                        title = roster.labelFor(row),
                                        current = row.enabled && roster.current == row.id,
                                        enabled = enabled,
                                        refreshing = refreshing == row.id,
                                        identifying = identifying == row.id,
                                        failed = errorId == row.id,
                                        removeText = removeText,
                                        onSelect = { if (canAct() && row.enabled) onSelect(row.id) },
                                        onEnabledChange = { if (canAct()) onEnabledChange(row.id, it) },
                                        onIdentify = { if (canAct()) onIdentify(row.id) },
                                        onRename = { if (canAct()) onRename(row.id, it) },
                                        onRemove = { if (canAct()) onRemove(row.id) },
                                        onRefresh = { if (canAct()) onRefresh(row.id) },
                                    )
                                }
                            }
                        }
                    }
                }
                if (canDrag) {
                    AccountDragGhost(drag, ids.size) { id -> roster.rows.firstOrNull { it.id == id }?.let { it.accountDescription(roster.labelFor(it)) } }
                }
            }
        }
    }
}

private fun GoogleSeat.accountDescription(label: String): String {
    val identity = email.ifBlank { localTag() }
    return if (label.equals(identity, ignoreCase = true)) label else "$label · $identity"
}

@Composable
private fun GoogleAccountCard(
    row: GoogleSeat,
    title: String,
    current: Boolean,
    enabled: Boolean,
    refreshing: Boolean,
    identifying: Boolean,
    failed: Boolean,
    removeText: String,
    onSelect: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onIdentify: () -> Unit,
    onRename: (String) -> Unit,
    onRemove: () -> Unit,
    onRefresh: () -> Unit,
) {
    val description = row.accountDescription(title)
    var rename by remember(row.title) { mutableStateOf<String?>(null) }
    var removing by remember(row.title) { mutableStateOf(false) }
    val choice = if (row.enabled) AccountChoice(current, false, false, onSelect) else null
    CompositionLocalProvider(LocalAccountChoice provides choice) {
        GeminiLoginCard(
            name = title,
            email = row.email.takeUnless { it.equals(title, ignoreCase = true) }.orEmpty(),
            checked = row.enabled,
            uniquelyIdentified = enabled,
            onEnabledChange = onEnabledChange,
            switchModifier = Modifier.semantics { contentDescription = "启用账号 $description" },
            missingEmail = {
                if (row.email.isBlank()) {
                    Text(row.localTag(), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TextButton(onClick = onIdentify, enabled = enabled, modifier = Modifier.accountDragAction()) {
                        Text(if (identifying) "识别中…" else "识别邮箱")
                    }
                }
            },
        ) {
            if (!row.enabled) Text("已停用", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            row.usage?.let { GoogleUsageDetails(it, System.currentTimeMillis()) }
            if (failed && !refreshing) {
                Text("刷新失败", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onRefresh, enabled = enabled, modifier = Modifier.accountDragAction()) {
                    Text(if (refreshing) "刷新中…" else "刷新额度")
                }
                TextButton(onClick = { rename = row.title }, enabled = enabled, modifier = Modifier.accountDragAction()) {
                    Text("改名")
                }
                TextButton(onClick = { removing = true }, enabled = enabled, modifier = Modifier.accountDragAction()) {
                    Text(removeText, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }

    if (removing || rename != null) {
        val dismiss = { removing = false; rename = null }
        val name = rename.orEmpty().trim()
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(if (removing) removeText else "改名") },
            text = {
                if (removing) {
                    Text("确定${removeText}“$description”吗？")
                } else {
                    OutlinedTextField(
                        value = rename.orEmpty(),
                        onValueChange = { rename = it },
                        singleLine = true,
                        label = { Text("账号名称") },
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth().accountDragAction(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (removing) onRemove() else onRename(name)
                        dismiss()
                    },
                    enabled = enabled && (removing || name.isNotEmpty()),
                    modifier = Modifier.accountDragAction(),
                ) { Text(if (removing) removeText else "确定") }
            },
            dismissButton = {
                TextButton(onClick = dismiss, modifier = Modifier.accountDragAction()) { Text("取消") }
            },
        )
    }
}

@Composable
private fun GoogleUsageDetails(usage: GoogleUsage, now: Long) {
    val tier = usage.tier?.takeIf { it.isNotBlank() }
    Text(
        text = (tier?.let { "$it · " } ?: "") + "上次刷新 ${googleUsageTime(usage.checkedAt)}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    // v1091: same labels, progress and date as the existing Gemini OAuth cards. Keep
    // the original decimal precision, non-percentage balances and stale-data treatment.
    usage.displayGroups().forEach { (group, lines) ->
        if (group.isNotBlank()) Text(group, style = MaterialTheme.typography.labelLarge)
        lines.forEach { line ->
            val fraction = line.remaining
            val expired = line.resetAt?.let { it <= now } == true
            val label = when (line.periodRank()) {
                0 -> stringResource(R.string.gemini_quota_window_5h)
                1 -> stringResource(R.string.gemini_quota_window_weekly)
                else -> line.window
            }
            if (!expired && fraction != null && fraction in 0.0..1.0) {
                GeminiUsageRow(
                    label = label,
                    window = GeminiUsageWindow(fraction, line.resetAt?.div(1000L)),
                    exactRemaining = "剩余 ${googlePercent(fraction)}",
                )
                line.amount?.takeIf { it.isNotBlank() }?.let {
                    Text("余额 $it", style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                Text(if (expired) "$label · 待刷新" else googleQuotaText(line, now),
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

private fun googleUsageTime(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(millis))

private fun googlePercent(fraction: Double): String = when {
    fraction == 0.0 -> "0%"
    fraction < 0.01 -> "<1%"
    fraction > 0.999 && fraction < 1.0 -> ">99.9%"
    else -> BigDecimal.valueOf(fraction).movePointRight(2).setScale(1, RoundingMode.HALF_UP)
        .stripTrailingZeros().toPlainString() + "%"
}

internal fun googleQuotaText(line: QuotaLine, now: Long): String {
    val window = when (line.window.trim().lowercase()) {
        "5h", "5 小时" -> "5小时"
        "week", "weekly", "7d" -> "周"
        "balance" -> "余额"
        else -> line.window.trim()
    }
    val reset = line.resetAt
    if (reset != null && reset <= now) return "$window 待刷新".trim()
    val fraction = line.remaining?.takeIf { it in 0.0..1.0 }
    val amount = line.amount?.takeIf { it.isNotBlank() }
    return buildList {
        if (fraction != null) {
            val percent = googlePercent(fraction)
            add("${window}剩余 $percent")
        } else if (window.isNotEmpty() && (window != "余额" || amount == null)) {
            add(window)
        }
        if (amount != null) add("余额 $amount")
        if (reset != null) add("${googleUsageTime(reset)} 重置")
    }.joinToString(" · ")
}
