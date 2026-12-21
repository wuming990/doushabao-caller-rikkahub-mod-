package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import java.util.UUID
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.account.AccountCacheRoute
import me.rerere.rikkahub.data.ai.account.CacheRouteState

// v1062: use the existing local, backup-excluded card order. No login names or tokens go here.
internal fun accountDisplaySalt(prefs: SharedPreferences): String = synchronized(prefs) {
    prefs.getString("install_salt", null) ?: UUID.randomUUID().toString().also {
        prefs.edit().putString("install_salt", it).apply()
    }
}

internal fun accountCacheRoute(context: Context, pool: DisplayPool): AccountCacheRoute {
    val prefs = context.applicationContext.getSharedPreferences("account_card_display_order", Context.MODE_PRIVATE)
    val enabled = "${pool.name}.cache.enabled"
    val current = "${pool.name}.cache.current"
    val advance = "${pool.name}.cache.advance"
    val pending = "${pool.name}.cache.pending"
    val beforePending = "${pool.name}.cache.beforePending"
    val beforeCurrent = "${pool.name}.cache.beforeCurrent"
    val salt by lazy { accountDisplaySalt(prefs) }
    val on = prefs.getBoolean(enabled, false)
    return AccountCacheRoute(
        initial = CacheRouteState(
            enabled = on,
            order = prefs.getString(pool.name, "").orEmpty(),
            current = if (on) prefs.getString(current, null) else null,
            advance = on && prefs.getBoolean(advance, false),
            pending = if (on) prefs.getString(pending, null) else null,
            beforePending = if (on) prefs.getString(beforePending, null) else null,
            beforeCurrent = if (on) prefs.getString(beforeCurrent, null) else null,
        ),
        keyFor = { id -> displayKey(salt, pool, id) },
    ) { state ->
        prefs.edit().putString(pool.name, state.order)
            .putBoolean(enabled, state.enabled)
            .putString(current, state.current)
            .putBoolean(advance, state.advance)
            .putString(pending, state.pending)
            .putString(beforePending, state.beforePending)
            .putString(beforeCurrent, state.beforeCurrent)
            .apply()
    }
}

@Composable
internal fun AccountCacheToggle(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = enabled, role = Role.Switch, onValueChange = onChange),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.account_cache_mode_title), style = MaterialTheme.typography.titleMedium)
            if (!enabled) Text(
                stringResource(R.string.account_cache_mode_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = enabled, onCheckedChange = null)
    }
}
