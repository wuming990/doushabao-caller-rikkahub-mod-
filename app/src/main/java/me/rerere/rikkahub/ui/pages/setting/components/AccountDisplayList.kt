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
import java.util.UUID

internal val AccountRowGap = 16.dp

@Composable
internal fun <T> AccountDisplayList(
    pool: DisplayPool,
    accounts: List<T>,
    id: (T) -> String,
    currentAccounts: () -> List<T>,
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
    val localSalt = remember(prefs) {
        prefs.getString("install_salt", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("install_salt", it).apply()
        }
    }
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
    val drag = remember(pool) { AccountPageDrag() }
    val dragModifier = if (canDrag) {
        Text(stringResource(R.string.account_display_order_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                saved = newOrder
                prefs.edit().putString(pool.name, newOrder).apply()
            },
        )
    } else Modifier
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
                        CompositionLocalProvider(LocalAccountDrag provides drag.takeIf { canDrag }) {
                            content(byKey.getValue(rowKey), true)
                        }
                    }
                }
            }
        }
    }
}
