package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.account.CacheRouteState

// v1072: use the live routing key, not a matching display name or the row's position.
internal fun CacheRouteState.currentRow(keys: List<String>, selectable: (Int) -> Boolean): Int? {
    if (!enabled || advance || current == null) return null
    val index = keys.indexOf(current)
    return index.takeIf { it >= 0 && keys.lastIndexOf(current) == it && selectable(it) }
}

internal data class CacheMarks(val current: Int?, val pending: Int?, val switching: Boolean)

internal fun CacheRouteState.marks(keys: List<String>, selectable: (Int) -> Boolean): CacheMarks {
    val next = pending?.let { keys.indexOf(it) }?.takeIf { it >= 0 && keys.lastIndexOf(pending) == it && selectable(it) }
    return CacheMarks(currentRow(keys, selectable), next.takeIf { enabled }, enabled && pending != null)
}

internal data class AccountChoice(val current: Boolean, val pending: Boolean, val switching: Boolean, val onSelect: () -> Unit)
internal val LocalAccountChoice = compositionLocalOf<AccountChoice?> { null }

@Composable
internal fun AccountCacheAction() = AccountCacheAction(enabled = true)

@Composable
internal fun AccountCacheAction(enabled: Boolean) {
    val choice = LocalAccountChoice.current ?: return
    if ((choice.current && !choice.switching) || choice.pending) {
        Text(
            text = stringResource(if (choice.pending) R.string.account_cache_next else R.string.account_cache_in_use),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
    } else {
        TextButton(onClick = choice.onSelect, enabled = enabled, modifier = Modifier.accountDragAction()) {
            Text(stringResource(if (choice.current) R.string.account_cache_keep else R.string.account_cache_switch))
        }
    }
}
