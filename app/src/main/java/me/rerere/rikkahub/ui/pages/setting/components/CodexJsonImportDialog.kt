package me.rerere.rikkahub.ui.pages.setting.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.codex.CodexAccountRepository
import me.rerere.rikkahub.data.codex.CodexJsonImportError
import me.rerere.rikkahub.data.codex.CodexJsonImportReport
import me.rerere.rikkahub.data.codex.claimCodexJsonImportInput

// v1052: keep login credentials only in this dialog's in-memory state; never save, log, or display raw errors.
@Composable
internal fun CodexJsonImportDialog(
    repository: CodexAccountRepository,
    onDismiss: () -> Unit,
    onImported: () -> Unit,
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val dismissCallback by rememberUpdatedState(onDismiss)
    val importedCallback by rememberUpdatedState(onImported)
    var input by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var completed by remember { mutableStateOf(0) }
    var total by remember { mutableStateOf(0) }
    var report by remember { mutableStateOf<CodexJsonImportReport?>(null) }
    var message by remember { mutableStateOf<Int?>(null) }
    var operation by remember { mutableStateOf<Job?>(null) }
    val busy = reading || importing
    val dismiss = {
        operation?.cancel()
        input = ""
        dismissCallback()
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            input = ""
            report = null
            message = null
            reading = true
            operation = scope.launch {
                try {
                    input = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                            ?: throw java.io.IOException("Unable to read selected file")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    message = R.string.codex_json_file_failed
                } finally {
                    reading = false
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.codex_json_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    stringResource(R.string.codex_json_help),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    stringResource(R.string.codex_json_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it
                        report = null
                        message = null
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.codex_json_input_label)) },
                    minLines = 3,
                    maxLines = 6,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                input = clipboardManager.getText()?.text.orEmpty()
                                report = null
                                message = null
                            },
                        ) {
                            Text(stringResource(R.string.codex_json_paste))
                        }
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                filePicker.launch(
                                    arrayOf(
                                        "application/json",
                                        "text/json",
                                        "text/plain",
                                        "application/octet-stream",
                                    )
                                )
                            },
                        ) {
                            Text(stringResource(R.string.codex_json_choose_file))
                        }
                    }
                    TextButton(enabled = !busy, onClick = { visible = !visible }) {
                        Text(
                            stringResource(
                                if (visible) R.string.codex_json_hide_input else R.string.codex_json_show_input
                            )
                        )
                    }
                }
                if (busy) {
                    LinearProgressIndicator(
                        progress = { if (total > 0) completed.toFloat() / total else 0f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        if (reading) stringResource(R.string.codex_json_reading_file)
                        else stringResource(R.string.codex_json_progress, completed, total),
                    )
                    Text(
                        stringResource(R.string.codex_json_stop_note),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                message?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error)
                }
                report?.let { result ->
                    Text(stringResource(R.string.codex_json_summary, result.successCount, result.failureCount, result.duplicateCount))
                    result.items.forEach { item ->
                        if (item.duplicateOf != null) {
                            Text(stringResource(R.string.codex_json_item_duplicate, item.position, item.duplicateOf))
                        } else if (item.error == null) {
                            Text(
                                stringResource(
                                    R.string.codex_json_item_success,
                                    item.position,
                                    item.accountLabel.orEmpty(),
                                )
                            )
                        } else {
                            val reason = stringResource(codexJsonErrorResource(item.error))
                            val status = item.httpStatus
                                ?.let { stringResource(R.string.codex_json_http_status, it) }
                                .orEmpty()
                            Text(
                                stringResource(
                                    R.string.codex_json_item_failure,
                                    item.position,
                                    reason + status,
                                ),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (!busy) {
                TextButton(
                    enabled = input.isNotBlank(),
                    onClick = startImport@ {
                        val pasted = claimCodexJsonImportInput(input, reading || importing) {
                            importing = true
                        } ?: return@startImport
                        input = ""
                        completed = 0
                        total = 0
                        report = null
                        message = null
                        val committed = AtomicBoolean(false)
                        operation = scope.launch {
                            try {
                                val result = repository.importJsonAccounts(pasted, commitSignal = committed) { done, count ->
                                    withContext(Dispatchers.Main.immediate) {
                                        completed = done
                                        total = count
                                    }
                                }
                                report = result
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                message = R.string.codex_json_error_unknown
                            } finally {
                                importing = false
                                // v1052: synchronous parent-scope notification survives this dialog being cancelled/closed.
                                if (committed.get()) importedCallback()
                            }
                        }
                    },
                ) {
                    Text(stringResource(R.string.codex_json_start_import))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss) {
                Text(stringResource(if (busy) R.string.codex_json_stop else R.string.codex_json_close))
            }
        },
    )
}

private fun codexJsonErrorResource(error: CodexJsonImportError): Int = when (error) {
    CodexJsonImportError.EMPTY_INPUT -> R.string.codex_json_error_empty
    CodexJsonImportError.INVALID_JSON -> R.string.codex_json_error_json
    CodexJsonImportError.MISSING_REFRESH_TOKEN -> R.string.codex_json_error_missing
    CodexJsonImportError.UNSUPPORTED_FORMAT -> R.string.codex_json_error_format
    CodexJsonImportError.REFRESH_FAILED -> R.string.codex_json_error_refresh
    CodexJsonImportError.INVALID_TOKEN_RESPONSE -> R.string.codex_json_error_response
    CodexJsonImportError.IDENTITY_FAILED -> R.string.codex_json_error_identity
    CodexJsonImportError.STORAGE_FAILED -> R.string.codex_json_error_storage
    CodexJsonImportError.NETWORK_FAILED -> R.string.codex_json_error_network
    CodexJsonImportError.ACCOUNT_CHANGED -> R.string.codex_json_error_changed
    CodexJsonImportError.UNKNOWN -> R.string.codex_json_error_unknown
}
