package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import androidx.compose.runtime.collectAsState
import me.rerere.rikkahub.data.ai.account.AccountCacheRoute

internal val AccountRowGap = 16.dp

@Composable
internal fun <T> AccountDisplayList(
    pool: DisplayPool,
    accounts: List<T>,
    id: (T) -> String,
    currentAccounts: () -> List<T>,
    cacheRoute: AccountCacheRoute? = null,
    selectable: (T) -> Boolean = { true },
    label: (T) -> String,
    content: @Composable (T, Boolean) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { context.getSharedPreferences("account_card_display_order", Context.MODE_PRIVATE) }
    var saved by remember(prefs, pool) { mutableStateOf(prefs.getString(pool.name, "").orEmpty()) }
    DisposableEffect(prefs, pool) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p, k ->
            if (k == pool.name || k == null) saved = p.getString(pool.name, "").orEmpty()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        saved = prefs.getString(pool.name, "").orEmpty()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val localSalt = remember(prefs) { accountDisplaySalt(prefs) }
    val position = cacheRoute?.position?.collectAsState()?.value
    val cacheMode = position?.enabled == true
    val liveIds = accounts.map(id)
    val keys = remember(pool, liveIds, localSalt) { accountRowKeys(localSalt, pool, liveIds) }
    if (keys == null) {
        Text(stringResource(R.string.account_display_order_conflict), style = MaterialTheme.typography.bodySmall)
        val idCounts = remember(liveIds) { liveIds.groupingBy { it }.eachCount() }
        accounts.forEachIndexed { index, account ->
            key(pool, index, account) { content(account, idCounts.getValue(liveIds[index]) == 1) }
        }
        return
    }
    val byKey = remember(accounts, keys) { keys.zip(accounts).toMap() }
    val renderedPreference = saved
    val initial = remember(keys, renderedPreference) { displayedIds(keys, renderedPreference) }
    if (initial.isEmpty()) return
    val canDrag = initial.size > 1
    val marks = position?.marks(keys) { selectable(accounts[it]) }
    val active = marks?.current
    val pending = marks?.pending
    if (cacheMode) {
        val unnamed = stringResource(R.string.account_display_order_unnamed)
        val current = active?.let { label(accounts[it]).ifBlank { unnamed } }
        val next = pending?.let { label(accounts[it]).ifBlank { unnamed } }
        Text(
            text = when {
                current != null && next != null -> stringResource(R.string.account_cache_transition, current, next)
                next != null -> stringResource(R.string.account_cache_start, next)
                current != null && marks.switching -> stringResource(R.string.account_cache_advance, current)
                current != null -> stringResource(R.string.account_cache_current, current)
                else -> stringResource(R.string.account_cache_waiting)
            },
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    val drag = remember(pool) { AccountPageDrag() }
    val dragModifier = if (canDrag) {
        Text(stringResource(if (cacheMode) R.string.account_cache_order_hint else R.string.account_display_order_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        drag.listModifier(
            scrollState = LocalAccountPageScrollState.current,
            order = initial,
            rawIds = liveIds,
            preference = renderedPreference,
            currentPreference = { prefs.getString(pool.name, "").orEmpty() },
            currentIds = { currentAccounts().map(id) },
            currentCardData = currentAccounts,
            cardData = accounts,
            onSave = { newOrder ->
                if (cacheRoute != null) cacheRoute.reordered(newOrder)
                else prefs.edit().putString(pool.name, newOrder).apply()
                saved = newOrder
            },
        )
    } else Modifier
    Box(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().then(dragModifier),
            verticalArrangement = Arrangement.spacedBy(AccountRowGap),
        ) {
            initial.forEachIndexed { index, rowKey ->
                key(rowKey) {
                    val slot = if (canDrag) drag.slotModifier(rowKey) else Modifier
                    val card = if (canDrag) drag.cardModifier(rowKey, index) else Modifier
                    Box(Modifier.fillMaxWidth().then(slot)) {
                        Box(Modifier.fillMaxWidth().then(card)) {
                            val row = byKey.getValue(rowKey)
                            val choice = if (marks != null && cacheMode && selectable(row)) {
                                AccountChoice(
                                    current = active != null && keys[active] == rowKey,
                                    pending = pending != null && keys[pending] == rowKey,
                                    switching = marks.switching,
                                    onSelect = {
                                        val live = currentAccounts()
                                        if (live.map(id) == liveIds && drag.ghost == null) {
                                            cacheRoute.selectStart(id(row), liveIds) { selectable(live[it]) }
                                        }
                                    },
                                )
                            } else null
                            CompositionLocalProvider(
                                LocalAccountDrag provides drag.takeIf { canDrag },
                                LocalAccountChoice provides choice,
                            ) {
                                content(row, true)
                            }
                        }
                    }
                }
            }
        }
        if (canDrag) {
            AccountDragGhost(drag, initial.size) { key -> byKey[key]?.let(label) }
        }
    }
}
