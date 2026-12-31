package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.ReplyPromptPart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ui.CardGroup

private val ReplyPromptPart.title: String
    get() = when (this) {
        ReplyPromptPart.COMMON -> "通用精简规则"
        ReplyPromptPart.TOOLS -> "仅精简工具过程"
        ReplyPromptPart.BODY -> "同时精简正文"
    }

@Composable
internal fun ReplyPromptEditor(settings: Settings, vm: SettingVM, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<ReplyPromptPart?>(null) }
    var draft by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    fun save(part: ReplyPromptPart) {
        val text = draft
        if (saving || settings.init || text.isBlank()) return
        saving = true
        failed = false
        scope.launch {
            try {
                vm.saveReplyPrompt(part, text)
            } catch (e: CancellationException) {
                saving = false
                throw e
            } catch (_: Exception) {
                saving = false
                failed = true
                return@launch
            }
            onDismiss()
        }
    }

    Dialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(
            modifier = Modifier.systemBarsPadding().imePadding().padding(12.dp).widthIn(max = 600.dp),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val part = editing
                Text(part?.title ?: "单条回复精简提示词", style = MaterialTheme.typography.titleLarge)
                if (part == null) {
                    CardGroup(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        ReplyPromptPart.entries.forEach { option ->
                            item(
                                onClick = {
                                    // 只在选中时读取一次，避免设置回流覆盖正在编辑的草稿。
                                    if (!settings.init) {
                                        draft = option.text(settings)
                                        editing = option
                                    }
                                },
                                headlineContent = { Text(option.title) },
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = {
                            draft = it
                            failed = false
                        },
                        enabled = !saving,
                        isError = draft.isBlank(),
                        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                        minLines = 5,
                        maxLines = 15,
                    )
                    if (failed) {
                        Text(stringResource(R.string.media_creation_page_save_failed), color = MaterialTheme.colorScheme.error)
                    }
                }
                FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (part != null) {
                        TextButton(
                            enabled = !saving,
                            onClick = {
                                draft = part.defaultText
                                failed = false
                            },
                        ) { Text(stringResource(R.string.setting_model_page_reset_to_default)) }
                    }
                    TextButton(enabled = !saving, onClick = { if (!saving) onDismiss() }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                    if (part != null) {
                        Button(
                            enabled = !saving && !settings.init && draft.isNotBlank(),
                            onClick = { save(part) },
                        ) {
                            Text(
                                when {
                                    saving -> "保存中"
                                    failed -> stringResource(R.string.media_creation_page_retry)
                                    else -> stringResource(R.string.common_save)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
