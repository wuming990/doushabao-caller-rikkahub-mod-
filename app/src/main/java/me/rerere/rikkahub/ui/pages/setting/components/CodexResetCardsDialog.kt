package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexResetException
import me.rerere.rikkahub.data.codex.CodexResetAttempt
import me.rerere.rikkahub.data.codex.CodexResetOutcome
import me.rerere.rikkahub.data.codex.CodexResetWallet

@Composable
internal fun CodexResetCardsDialog(
    repository: CodexAccountRepository,
    accountId: String,
    accountName: String,
    accountEmail: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val dismissCallback by rememberUpdatedState(onDismiss)
    val operationGate = remember(accountId) { AtomicBoolean(false) }

    var wallet by remember(accountId) { mutableStateOf<CodexResetWallet?>(null) }
    var lastHttpStatus by remember(accountId) { mutableStateOf<Int?>(null) }
    var walletReadSucceeded by remember(accountId) { mutableStateOf(false) }
    var pendingAttempt by remember(accountId) { mutableStateOf<CodexResetAttempt?>(null) }
    var pendingReadSucceeded by remember(accountId) { mutableStateOf(false) }
    var selectedCredit by remember(accountId) { mutableStateOf<SelectedResetCredit?>(null) }
    var confirmation by remember(accountId) { mutableStateOf<ResetConfirmation?>(null) }
    var loading by remember(accountId) { mutableStateOf(true) }
    var busy by remember(accountId) { mutableStateOf(false) }
    var needsRecheck by remember(accountId) { mutableStateOf(false) }
    var noticeResource by remember(accountId) { mutableStateOf<Int?>(null) }
    var syncResource by remember(accountId) { mutableStateOf<Int?>(null) }
    var operation by remember(accountId) { mutableStateOf<Job?>(null) }

    suspend fun readSnapshot(): ResetReadSnapshot {
        var savedAttempt: CodexResetAttempt? = null
        var attemptReadSucceeded = false
        try {
            savedAttempt = repository.pendingReset(accountId)
            attemptReadSucceeded = true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the failure non-sensitive; the dialog never displays server response bodies.
        }

        var currentWallet: CodexResetWallet? = null
        var walletSucceeded = false
        var walletStatus: Int? = null
        try {
            currentWallet = repository.readResetCards(accountId)
            walletSucceeded = true
        } catch (e: CodexResetException) {
            walletStatus = e.httpStatus
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the failure non-sensitive; the dialog never displays server response bodies.
        }

        return ResetReadSnapshot(
            walletStatus = walletStatus,
            pendingAttempt = savedAttempt,
            pendingReadSucceeded = attemptReadSucceeded,
            wallet = currentWallet,
            walletReadSucceeded = walletSucceeded,
        )
    }

    fun applySnapshot(snapshot: ResetReadSnapshot) {
        lastHttpStatus = snapshot.walletStatus
        pendingAttempt = snapshot.pendingAttempt
        pendingReadSucceeded = snapshot.pendingReadSucceeded
        wallet = snapshot.wallet
        walletReadSucceeded = snapshot.walletReadSucceeded
    }

    suspend fun synchronizeAfterOutcome(refreshAccount: Boolean) {
        var failed = false
        if (refreshAccount) {
            try {
                repository.refreshAccount(accountId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            }
        }
        val snapshot = readSnapshot()
        applySnapshot(snapshot)
        if (!snapshot.pendingReadSucceeded || !snapshot.walletReadSucceeded) {
            failed = true
        }
        syncResource = if (failed) {
            R.string.codex_reset_refresh_failed
        } else {
            R.string.codex_reset_refresh_complete
        }
    }

    fun startRecoveryCheck() {
        if (!operationGate.compareAndSet(false, true)) return
        busy = true
        loading = true
        confirmation = null
        selectedCredit = null
        noticeResource = null
        syncResource = null
        pendingAttempt = null
        pendingReadSucceeded = false
        operation = scope.launch {
            try {
                val snapshot = readSnapshot()
                applySnapshot(snapshot)
                when {
                    !snapshot.pendingReadSucceeded || !snapshot.walletReadSucceeded -> {
                        noticeResource = R.string.codex_reset_read_failed
                    }
                    snapshot.pendingAttempt != null -> {
                        confirmation = ResetConfirmation(
                            attempt = snapshot.pendingAttempt,
                            isRecovery = true,
                        )
                    }
                    else -> {
                        needsRecheck = false
                        noticeResource = R.string.codex_reset_no_pending
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                loading = false
                busy = false
                operationGate.set(false)
            }
        }
    }

    fun startRedemption(attempt: CodexResetAttempt) {
        if (!operationGate.compareAndSet(false, true)) return
        busy = true
        loading = false
        confirmation = null
        noticeResource = null
        syncResource = null
        selectedCredit = null
        lastHttpStatus = null
        operation = scope.launch {
            try {
                when (repository.redeemReset(accountId, attempt)) {
                    CodexResetOutcome.RESET -> {
                        noticeResource = R.string.codex_reset_outcome_reset
                        needsRecheck = false
                        synchronizeAfterOutcome(refreshAccount = true)
                    }
                    CodexResetOutcome.ALREADY_REDEEMED -> {
                        noticeResource = R.string.codex_reset_outcome_already
                        needsRecheck = false
                        synchronizeAfterOutcome(refreshAccount = true)
                    }
                    CodexResetOutcome.NOTHING_TO_RESET -> {
                        noticeResource = R.string.codex_reset_outcome_nothing
                        needsRecheck = false
                        synchronizeAfterOutcome(refreshAccount = false)
                    }
                    CodexResetOutcome.NO_CREDIT -> {
                        noticeResource = R.string.codex_reset_outcome_no_credit
                        needsRecheck = false
                        synchronizeAfterOutcome(refreshAccount = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? CodexResetException)?.httpStatus
                lastHttpStatus = status
                // A transport or server failure may have happened after the request was accepted.
                // Never create another request here; require a read-only pending check first.
                pendingAttempt = null
                pendingReadSucceeded = false
                needsRecheck = true
                noticeResource = if (status in setOf(400, 401, 403, 404, 422) && repository.pendingReset(accountId) == null)
                    R.string.codex_reset_rejected else R.string.codex_reset_outcome_unknown
                syncResource = null
            } finally {
                busy = false
                operationGate.set(false)
            }
        }
    }

    fun confirmRedemption() {
        val requested = confirmation ?: return
        if (needsRecheck && !requested.isRecovery) return
        if (!requested.isRecovery && (!pendingReadSucceeded || pendingAttempt != null)) return
        // Fresh attempts are created once when the review confirmation is opened. The final
        // confirmation always reuses that fixed attempt; the repository persists it before POST.
        startRedemption(requested.attempt)
    }

    LaunchedEffect(accountId) {
        try {
            applySnapshot(readSnapshot())
            if (!pendingReadSucceeded || !walletReadSucceeded) {
                noticeResource = R.string.codex_reset_read_failed
            }
        } finally {
            loading = false
        }
    }

    val canCheckPending = pendingAttempt != null || needsRecheck ||
        (!pendingReadSucceeded || !walletReadSucceeded) && !loading
    val canChoose = !busy && !loading && walletReadSucceeded && pendingReadSucceeded &&
        pendingAttempt == null && !needsRecheck && wallet?.ownerKey != null && wallet?.availableCount != 0
    val selectedForConfirmation = selectedCredit
    val dismiss = {
        operation?.cancel()
        dismissCallback()
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            Text(
                stringResource(
                    if (confirmation != null) R.string.codex_reset_confirm_title
                    else R.string.codex_reset_dialog_title
                )
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(accountName, style = MaterialTheme.typography.titleMedium)
                if (accountEmail.isNotBlank()) {
                    Text(
                        accountEmail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                val currentConfirmation = confirmation
                if (currentConfirmation != null) {
                    if (currentConfirmation.isRecovery) {
                        Text(stringResource(R.string.codex_reset_recovery_confirmation))
                    } else {
                        Text(stringResource(R.string.codex_reset_fresh_confirmation))
                        selectedForConfirmation?.let { selected ->
                            val selectedName = if (selected.creditId == null) {
                                stringResource(R.string.codex_reset_official_choice)
                            } else {
                                wallet?.cards
                                    ?.firstOrNull { it.id == selected.creditId }
                                    ?.title
                                    ?.takeIf(String::isNotBlank)
                                    ?: stringResource(R.string.codex_reset_card_title_unknown)
                            }
                            Text(stringResource(R.string.codex_reset_selected_item, selectedName))
                        }
                    }
                } else {
                    Text(
                        stringResource(R.string.codex_reset_help),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    if (loading || busy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.codex_reset_working))
                    }

                    noticeResource?.let { resource ->
                        Text(
                            stringResource(resource),
                            color = if (resource == R.string.codex_reset_outcome_unknown ||
                                resource == R.string.codex_reset_read_failed
                            ) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    lastHttpStatus?.let { Text(stringResource(R.string.codex_reset_http_status, it)) }
                    syncResource?.let { resource ->
                        Text(
                            stringResource(resource),
                            color = if (resource == R.string.codex_reset_refresh_failed)
                                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (pendingAttempt != null) {
                        Text(
                            stringResource(R.string.codex_reset_pending_warning),
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (canCheckPending) {
                        OutlinedButton(
                            onClick = ::startRecoveryCheck,
                            enabled = !busy && !loading,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(
                                    if (pendingAttempt != null || needsRecheck)
                                        R.string.codex_reset_continue_checking
                                    else R.string.codex_reset_retry_checking
                                )
                            )
                        }
                    }

                    wallet?.let { currentWallet ->
                        if (currentWallet.ownerKey == null) Text(stringResource(R.string.codex_reset_sign_in_for_identity))
                        Text(
                            currentWallet.availableCount?.let {
                                stringResource(R.string.codex_reset_available_count, it)
                            } ?: stringResource(R.string.codex_reset_count_unknown),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        if (currentWallet.availableCount == 0) {
                            Text(
                                stringResource(R.string.codex_reset_zero_available),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (currentWallet.availableCount != null &&
                            currentWallet.availableCount != currentWallet.cards.size
                        ) {
                            Text(
                                stringResource(
                                    R.string.codex_reset_card_details_mismatch,
                                    currentWallet.availableCount,
                                    currentWallet.cards.size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (currentWallet.cards.isEmpty()) {
                            Text(
                                stringResource(R.string.codex_reset_no_details),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            currentWallet.cards.forEach { card ->
                                val selected = selectedCredit?.creditId == card.id
                                Card(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = canChoose) {
                                            selectedCredit = SelectedResetCredit(card.id)
                                            noticeResource = null
                                            syncResource = null
                                        },
                                    colors = CardDefaults.cardColors(
                                        containerColor = if (selected)
                                            MaterialTheme.colorScheme.secondaryContainer
                                        else MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp),
                                        ) {
                                            Text(
                                                card.title?.takeIf(String::isNotBlank)
                                                    ?: stringResource(R.string.codex_reset_card_title_unknown),
                                                style = MaterialTheme.typography.titleSmall,
                                            )
                                            Text(
                                                card.description?.takeIf(String::isNotBlank)
                                                    ?: stringResource(R.string.codex_reset_card_details_unknown),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                card.type?.takeIf(String::isNotBlank)?.let {
                                                    stringResource(R.string.codex_reset_card_type, it)
                                                } ?: stringResource(R.string.codex_reset_card_type_unknown),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            val expiry = card.expiresAt?.let(::formatResetExpiry)
                                            Text(
                                                if (card.expiresAt == null) {
                                                    stringResource(R.string.codex_reset_expiration_not_provided)
                                                } else if (expiry != null) {
                                                    stringResource(R.string.codex_reset_card_expires, expiry)
                                                } else {
                                                    stringResource(R.string.codex_reset_expiration_unknown)
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        RadioButton(
                                            selected = selected,
                                            onClick = {
                                                if (canChoose) {
                                                    selectedCredit = SelectedResetCredit(card.id)
                                                    noticeResource = null
                                                    syncResource = null
                                                }
                                            },
                                            enabled = canChoose,
                                        )
                                    }
                                }
                            }
                        }

                        if (currentWallet.allowUnspecified && currentWallet.availableCount != 0) {
                            val selected = selectedCredit?.creditId == null && selectedCredit != null
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = canChoose) {
                                        selectedCredit = SelectedResetCredit(creditId = null)
                                        noticeResource = null
                                        syncResource = null
                                    },
                                colors = CardDefaults.cardColors(
                                    containerColor = if (selected)
                                        MaterialTheme.colorScheme.secondaryContainer
                                    else MaterialTheme.colorScheme.surfaceContainerHigh,
                                ),
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(3.dp),
                                    ) {
                                        Text(
                                            stringResource(R.string.codex_reset_official_choice),
                                            style = MaterialTheme.typography.titleSmall,
                                        )
                                        Text(
                                            stringResource(R.string.codex_reset_official_choice_description),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    RadioButton(
                                        selected = selected,
                                        onClick = {
                                            if (canChoose) {
                                                selectedCredit = SelectedResetCredit(creditId = null)
                                                noticeResource = null
                                                syncResource = null
                                            }
                                        },
                                        enabled = canChoose,
                                    )
                                }
                            }
                        } else if ((currentWallet.availableCount ?: 0) > 0 && currentWallet.cards.isEmpty() && !currentWallet.allowUnspecified) {
                            Text(
                                stringResource(R.string.codex_reset_unlisted_blocked),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                loading || busy -> TextButton(onClick = {}, enabled = false) {
                    Text(stringResource(R.string.codex_reset_working))
                }
                confirmation != null -> TextButton(onClick = ::confirmRedemption) {
                    Text(
                        stringResource(
                            if (confirmation?.isRecovery == true)
                                R.string.codex_reset_confirm_recovery
                            else R.string.codex_reset_confirm_fresh
                        )
                    )
                }
                else -> TextButton(
                    onClick = {
                        val choice = selectedCredit
                        if (choice != null && canChoose) {
                            confirmation = ResetConfirmation(
                                attempt = CodexResetAttempt(
                                    requestId = UUID.randomUUID().toString(),
                                    creditId = choice.creditId,
                                    ownerKey = wallet?.ownerKey ?: return@TextButton,
                                ),
                                isRecovery = false,
                            )
                        }
                    },
                    enabled = selectedCredit != null && canChoose,
                ) {
                    Text(stringResource(R.string.codex_reset_review))
                }
            }
        },
        dismissButton = {
            if (confirmation != null && !busy && !loading) {
                TextButton(onClick = { confirmation = null }) {
                    Text(stringResource(R.string.cancel))
                }
            } else {
                TextButton(onClick = dismiss) {
                    Text(stringResource(R.string.cancel))
                }
            }
        },
    )
}

private data class ResetReadSnapshot(
    val walletStatus: Int?,
    val pendingAttempt: CodexResetAttempt?,
    val pendingReadSucceeded: Boolean,
    val wallet: CodexResetWallet?,
    val walletReadSucceeded: Boolean,
)

private data class SelectedResetCredit(val creditId: String?)

private data class ResetConfirmation(
    val attempt: CodexResetAttempt,
    val isRecovery: Boolean,
)

private val RESET_CARD_EXPIRY_FORMAT: DateTimeFormatter = DateTimeFormatter
    .ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())

private fun formatResetExpiry(epochSeconds: Long): String? = try {
    RESET_CARD_EXPIRY_FORMAT.format(Instant.ofEpochSecond(epochSeconds))
} catch (_: Exception) {
    null
}
