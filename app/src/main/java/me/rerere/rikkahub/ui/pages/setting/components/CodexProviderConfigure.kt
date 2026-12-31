package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ui.toast.ToastType
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.codex.CodexAccount
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexOAuthManager
import me.rerere.rikkahub.data.codex.CodexOAuthStatus
import me.rerere.rikkahub.data.codex.CodexTokenStatus
import me.rerere.rikkahub.data.codex.CodexUsageWindow
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

@Composable
fun CodexProviderConfigure(
    provider: ProviderSetting.Codex,
    onEdit: (ProviderSetting.Codex) -> Unit,
) {
    val repository = koinInject<CodexAccountRepository>()
    val oauthManager = koinInject<CodexOAuthManager>()
    val providerManager = koinInject<ProviderManager>()
    val accounts by repository.accounts.collectAsStateWithLifecycle()
    val cachePosition by repository.cacheRoute.position.collectAsStateWithLifecycle()
    val cacheMode = cachePosition.enabled
    val oauthStatus by oauthManager.status.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val context = LocalContext.current
    val latestProvider by rememberUpdatedState(provider)
    val latestOnEdit by rememberUpdatedState(onEdit)
    var showJsonImport by remember { mutableStateOf(false) }
    var resetCardsAccountId by remember { mutableStateOf<String?>(null) }
    val canEnable = accounts.any { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID }

    LaunchedEffect(oauthStatus) {
        when (val status = oauthStatus) {
            is CodexOAuthStatus.Success -> {
                val providerForFetch = latestProvider
                runCatching {
                    providerManager.getProviderByType(providerForFetch).listModels(providerForFetch)
                }.onSuccess { models ->
                    val currentProvider = latestProvider
                    if (currentProvider.id == providerForFetch.id) {
                        latestOnEdit(currentProvider.copy(models = mergeCodexModels(currentProvider.models, models)))
                    }
                }
                toaster.show(
                    context.getString(R.string.codex_oauth_success),
                    type = ToastType.Success,
                )
                oauthManager.consumeResult()
            }

            is CodexOAuthStatus.Error -> {
                toaster.show(status.message, type = ToastType.Error)
                oauthManager.consumeResult()
            }

            else -> Unit
        }
    }

    if (showJsonImport) {
        CodexJsonImportDialog(
            repository = repository,
            onDismiss = { showJsonImport = false },
            onImported = {
                // v1052: owned by the provider PAGE, not the closed dialog; one refresh after each committed batch.
                scope.launch {
                    try {
                        val providerForFetch = latestProvider
                        val models = providerManager.getProviderByType(providerForFetch).listModels(providerForFetch)
                        val currentProvider = latestProvider
                        if (currentProvider.id == providerForFetch.id) {
                            latestOnEdit(currentProvider.copy(models = mergeCodexModels(currentProvider.models, models)))
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        toaster.show(context.getString(R.string.codex_json_models_failed), type = ToastType.Error)
                    }
                }
            },
        )
    }

    LaunchedEffect(resetCardsAccountId, accounts) {
        val selectedId = resetCardsAccountId ?: return@LaunchedEffect
        if (accounts.singleOrNull { it.id == selectedId } == null) {
            resetCardsAccountId = null
        }
    }

    resetCardsAccountId?.let { selectedId ->
        accounts.singleOrNull { it.id == selectedId }?.let { selectedAccount ->
            key(selectedAccount.id) {
                CodexResetCardsDialog(
                    repository = repository,
                    accountId = selectedAccount.id,
                    accountName = selectedAccount.name,
                    accountEmail = selectedAccount.email,
                    onDismiss = {
                        if (resetCardsAccountId == selectedAccount.id) {
                            resetCardsAccountId = null
                        }
                    },
                )
            }
        }
    }

    Column(
        // v1008：故意不套 verticalScroll —— 外层供应商详情页已经可滚动，
        // 再套一层会触发「infinite maximum height constraints」直接崩。滚动归外层。
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = provider.name,
            style = MaterialTheme.typography.headlineSmall,
        )
        Text(
            text = stringResource(R.string.codex_provider_description),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = oauthManager::startLogin,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.codex_sign_in))
        }
        OutlinedButton(
            onClick = { showJsonImport = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.codex_json_import_button))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.codex_enable),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!cacheMode || !canEnable) Text(
                    text = if (canEnable) {
                        stringResource(R.string.codex_round_robin_description)
                    } else {
                        stringResource(R.string.codex_sign_in_required)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = provider.enabled,
                onCheckedChange = { onEdit(provider.copy(enabled = it)) },
                enabled = provider.enabled || canEnable,
            )
        }

        AccountCacheToggle(cacheMode, repository.cacheRoute::setEnabled)

        CodexTrafficToggle(
            title = stringResource(R.string.codex_upload_compression),
            checked = provider.uploadCompression,
            onCheckedChange = { latestOnEdit(latestProvider.copy(uploadCompression = it)) },
        )
        CodexTrafficToggle(
            title = stringResource(R.string.codex_incremental_transfer),
            checked = provider.incrementalTransfer,
            onCheckedChange = { latestOnEdit(latestProvider.copy(incrementalTransfer = it)) },
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.codex_accounts_count, accounts.size),
                style = MaterialTheme.typography.titleMedium,
            )
            OutlinedButton(
                onClick = {
                    scope.launch {
                        refreshDisplayedAccounts({ repository.accounts.value.map { it.id } }, repository::refreshAll) { repository.refreshAccount(it) }
                    }
                },
                enabled = accounts.isNotEmpty(),
            ) {
                Text(stringResource(R.string.codex_check_status))
            }
        }

        if (accounts.isEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
            ) {
                Text(
                    text = stringResource(R.string.codex_no_accounts),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            AccountDisplayList(
                pool = DisplayPool.Codex,
                cacheRoute = repository.cacheRoute,
                selectable = { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID && !it.modelAccessRejected },
                accounts = accounts,
                id = { it.id },
                currentAccounts = { repository.accounts.value },
                label = { it.name },
            ) { account, uniquelyIdentified ->
                CodexAccountCard(
                    uniquelyIdentified = uniquelyIdentified,
                    account = account,
                    onEnabledChange = { enabled ->
                        scope.launch {
                            if (repository.accounts.value.count { it.id == account.id } != 1) return@launch
                            repository.setEnabled(account.id, enabled)
                        }
                    },
                    onRefresh = {
                        scope.launch {
                            if (repository.accounts.value.count { it.id == account.id } != 1) return@launch
                            runCatching { repository.refreshAccount(account.id) }
                                .onFailure {
                                    toaster.show(
                                        it.message ?: context.getString(
                                            R.string.codex_refresh_failed
                                        ),
                                        type = ToastType.Error,
                                    )
                                }
                        }
                    },
                    onReauthenticate = oauthManager::startLogin,
                    onResetCards = {
                        if (repository.accounts.value.count { it.id == account.id } == 1) {
                            resetCardsAccountId = account.id
                        }
                    },
                    onDelete = {
                        scope.launch {
                            if (repository.accounts.value.count { it.id == account.id } != 1) return@launch
                            repository.delete(account.id)
                            val current = latestProvider
                            if (current.id == provider.id && repository.accounts.value.isEmpty() && current.enabled) {
                                latestOnEdit(current.copy(enabled = false))
                            }
                        }
                    },
                )
            }
        }
    }
}

internal fun mergeCodexModels(existing: List<Model>, refreshed: List<Model>): List<Model> {
    val refreshedByModelId = refreshed.associateBy(Model::modelId)
    val merged = existing.map { model ->
        refreshedByModelId[model.modelId]?.let { refreshedModel ->
            model.copy(
                inputModalities = refreshedModel.inputModalities,
                outputModalities = refreshedModel.outputModalities,
                abilities = refreshedModel.abilities,
            )
        } ?: model
    }
    val existingModelIds = existing.mapTo(mutableSetOf(), Model::modelId)
    return merged + refreshed.filterNot { it.modelId in existingModelIds }
}

@Composable
private fun CodexTrafficToggle(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun CodexAccountCard(
    account: CodexAccount,
    uniquelyIdentified: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onReauthenticate: () -> Unit,
    onResetCards: () -> Unit,
    onDelete: () -> Unit,
) {
    var showDeleteConfirmation by remember { mutableStateOf(false) }

    if (showDeleteConfirmation && uniquelyIdentified) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirmation = false },
            title = { Text(stringResource(R.string.codex_remove_account_title)) },
            text = { Text(stringResource(R.string.codex_remove_account_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirmation = false
                        onDelete()
                    }
                ) {
                    Text(
                        stringResource(R.string.codex_remove),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirmation = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(account.name, style = MaterialTheme.typography.titleMedium)
                    if (account.email.isNotBlank()) {
                        Text(
                            account.email,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                AccountCacheAction()
                Switch(
                    modifier = Modifier.accountDragAction(),
                    enabled = uniquelyIdentified,
                    checked = account.enabled,
                    onCheckedChange = onEnabledChange,
                )
            }

            Text(
                text = when (account.tokenStatus) {
                    CodexTokenStatus.AVAILABLE -> stringResource(R.string.codex_token_available)
                    CodexTokenStatus.EXPIRED -> stringResource(R.string.codex_token_expired)
                    CodexTokenStatus.INVALID -> stringResource(R.string.codex_token_unavailable)
                    CodexTokenStatus.UNKNOWN -> stringResource(R.string.codex_token_not_checked)
                },
                style = MaterialTheme.typography.labelMedium,
                color = when (account.tokenStatus) {
                    CodexTokenStatus.AVAILABLE -> MaterialTheme.colorScheme.primary
                    CodexTokenStatus.INVALID, CodexTokenStatus.EXPIRED -> MaterialTheme.colorScheme.error
                    CodexTokenStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            account.usage?.primary?.let {
                CodexUsageRow(
                    window = it,
                    fallbackName = stringResource(R.string.codex_five_hour_limit),
                )
            }
            account.usage?.secondary?.let {
                CodexUsageRow(
                    window = it,
                    fallbackName = stringResource(R.string.codex_weekly_limit),
                )
            }

            HorizontalDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(modifier = Modifier.accountDragAction(), enabled = uniquelyIdentified, onClick = onRefresh) {
                    Text(stringResource(R.string.codex_refresh))
                }
                TextButton(modifier = Modifier.accountDragAction(), onClick = onReauthenticate) {
                    Text(stringResource(R.string.codex_reauthenticate))
                }
                TextButton(modifier = Modifier.accountDragAction(), enabled = uniquelyIdentified, onClick = { showDeleteConfirmation = true }) {
                    Text(
                        stringResource(R.string.delete),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            OutlinedButton(
                enabled = uniquelyIdentified,
                onClick = onResetCards,
                modifier = Modifier.fillMaxWidth().accountDragAction(),
            ) {
                Text(stringResource(R.string.codex_reset_cards_button))
            }
        }
    }
}

@Composable
private fun CodexUsageRow(
    window: CodexUsageWindow,
    fallbackName: String,
) {
    val remaining = (100.0 - window.usedPercent).coerceIn(0.0, 100.0)
    val name = when (window.windowMinutes) {
        300L -> stringResource(R.string.codex_five_hour_limit)
        10_080L -> stringResource(R.string.codex_weekly_limit)
        43_200L -> stringResource(R.string.codex_monthly_limit)
        null -> fallbackName
        else -> stringResource(R.string.codex_minute_limit, window.windowMinutes)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(name, style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.codex_percent_remaining, remaining.roundToInt()),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        LinearProgressIndicator(
            progress = { (remaining / 100.0).toFloat() },
            modifier = Modifier.fillMaxWidth(),
        )
        window.resetsAt?.let { epochSeconds ->
            Text(
                text = stringResource(
                    R.string.codex_resets_at,
                    RESET_FORMAT.format(Instant.ofEpochSecond(epochSeconds)),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private val RESET_FORMAT: DateTimeFormatter = DateTimeFormatter
    .ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())
