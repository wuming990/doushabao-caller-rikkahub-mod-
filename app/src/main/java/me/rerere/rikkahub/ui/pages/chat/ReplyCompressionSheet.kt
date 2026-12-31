package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.ReplyDraftState
import me.rerere.rikkahub.data.ai.replySummaryPrompt
import me.rerere.rikkahub.data.ai.replySummaryRequest
import me.rerere.rikkahub.data.ai.replySummarySource
import me.rerere.rikkahub.data.ai.replySummaryTarget
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.*

@Composable
internal fun ReplyDraftBar(task: ReplyDraftState, conversation: Conversation, vm: ChatVM, open: (MessageNode) -> Unit) {
    val node = conversation.messageNodes.firstOrNull { it.id == task.nodeId }?.takeIf {
        it.currentMessage == task.source &&
            conversation.containsBriefSource(it)
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        val status = when {
            node == null -> "原回复已切换或变化"
            task.job != null -> "正在生成单条摘要…"
            task.problem != null -> "单条摘要未生成"
            else -> "摘要待确认 · 尚未应用"
        }
        Text(status, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (node != null) TextButton(onClick = { open(node) }) { Text("查看") }
        TextButton(onClick = { vm.dismissReplyDraft(task.key) }) { Text(if (task.job != null) "取消" else "清除预览") }
    }
}

private data class ReplyPreview(val parts: List<UIMessagePart>, val before: ReplyEstimate, val after: ReplyEstimate, val note: String, val replace: Boolean)

@Composable
private fun ReplyPreviewDialog(text: String, dismiss: () -> Unit) {
    val chunks = remember(text) {
        buildList {
            var start = 0
            while (start < text.length) {
                var end = minOf(text.length, start + 1600)
                if (end < text.length && text[end - 1].isHighSurrogate()) end--
                add(text.substring(start, end))
                start = end
            }
        }
    }
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("文字预览", style = MaterialTheme.typography.titleMedium)
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(chunks) { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
                TextButton(onClick = dismiss, modifier = Modifier.align(Alignment.End)) { Text("返回") }
            }
        }
    }
}

internal class ReplyExtra {
    var text by mutableStateOf("")

    fun submit(start: (String) -> Boolean): Boolean {
        if (!start(text)) return false
        text = ""
        return true
    }
}

@Composable
internal fun ReplyCompressionSheet(
    node: MessageNode, conversation: Conversation, settings: Settings, vm: ChatVM,
    active: ReplyDraftState?, busy: Boolean, close: () -> Unit,
) {
    val msg = node.currentMessage
    val valid = conversation.containsBriefSource(node)
    val task = active?.takeIf { it.nodeId == node.id && it.source == msg }
    val saved = msg.replyBrief?.takeIf { it.enabled }
    val scope = rememberCoroutineScope()
    var ai by remember { mutableStateOf(task != null || saved?.modelName != null) }
    var include by remember(task?.key) { mutableStateOf(task?.includeBody ?: (saved?.replaceBody == true)) }
    val fixedAvailable = settings.replySummaryTarget(conversation, true, include) != null
    var fixed by remember { mutableStateOf(task?.fixed ?: fixedAvailable) }
    val instructions = remember(msg.id) { ReplyExtra() }
    var localNote by remember { mutableStateOf(saved?.note?.takeIf { saved.modelName == null }.orEmpty()) }
    var draftNote by remember(task?.key, task?.draft, include) {
        mutableStateOf(task?.draft?.text ?: saved?.takeIf { task == null && it.modelName != null && it.replaceBody == include }?.note.orEmpty())
    }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf<String?>(null) }
    val pending = task?.job != null
    val target = settings.replySummaryTarget(conversation, fixed, include)
    val replace = ai && include
    val note = if (ai) draftNote else localNote
    val before by produceState<ReplyEstimate?>(null, msg) { value = withContext(Dispatchers.Default) { msg.replyEstimate() } }
    val preview by produceState<ReplyPreview?>(null, msg, note, replace, before) {
        val original = before ?: return@produceState
        value = withContext(Dispatchers.Default) {
            val parts = msg.briefParts(note, replace)
            ReplyPreview(parts, original, msg.copy(parts = parts).replyEstimate(), note, replace)
        }
    }
    val current = preview?.takeIf { it.note == note && it.replace == replace }
    val aiUsage = task?.draft?.usage ?: if (task == null) saved?.summaryUsage else null
    val modelLabel = task?.draft?.target ?: if (task == null && saved?.replaceBody == include) saved.modelName else null
    val canApply = valid && !busy && !pending && !saving && current != null && (!ai || (note.isNotBlank() && modelLabel != null))
    fun apply(restore: Boolean) {
        if (saving || !valid || busy || pending || (!restore && !canApply)) return
        saving = true
        scope.launch {
            try {
                val brief = withContext(Dispatchers.Default) {
                    if (restore) msg.createBrief(enabled = false)
                    else msg.createBrief(note, replace, modelName = if (ai) modelLabel else null, summaryUsage = if (ai) aiUsage else null)
                }
                vm.applyReplyBrief(node, brief)
                task?.let { vm.dismissReplyDraft(it.key) }
                close()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "保存未成功，请确认原回复仍在、对话空闲后重试。" }
            finally { saving = false }
        }
    }
    Dialog(onDismissRequest = { if (!saving) close() }) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 650.dp).padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(if (saved != null) "管理单条精简" else "压缩此条回复", style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("只改变普通聊天以后带给模型的内容，原文仍可查看。", style = MaterialTheme.typography.bodySmall)
                    current?.let { view ->
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(14.dp)) {
                            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val size = view.before
                                Text("文字估算  ${size.total} → ${view.after.total} tokens", style = MaterialTheme.typography.titleSmall)
                                Text("正文 ${size.body} · 工具 ${size.tools} · 子代理 ${size.agents} · 其他 ${size.other}", style = MaterialTheme.typography.bodySmall)
                                if (size.mediaUnknown) Text("图片、音视频和文件占用未知，未计入估算。正文附件保留。", style = MaterialTheme.typography.bodySmall)
                                if (view.after.total >= size.total) Text("当前方案没有减少文字占用。", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(!ai, { ai = false }, { Text("本地精简") }, enabled = !pending && !saving)
                        FilterChip(ai, { ai = true }, { Text("AI 压缩") }, enabled = !saving)
                    }
                    if (!ai) {
                        Text("不调用模型。保留全部正文、提问原答和附件，略去工具详情及思考过程。", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(localNote, { localNote = it }, label = { Text("补充要保留的信息（选填）") }, maxLines = 5, enabled = !saving, modifier = Modifier.fillMaxWidth())
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("用固定压缩模型", Modifier.weight(1f))
                            Switch(fixed, { fixed = it }, enabled = !pending && !saving && (fixedAvailable || fixed))
                        }
                        Text((if (fixed) "固定：" else "当前：") + (target?.label ?: "模型不可用"), style = MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("同时压缩正文", Modifier.weight(1f))
                            Switch(include, { include = it; draftNote = "" }, enabled = !pending && !saving && task?.draft == null)
                        }
                        Text("仅把本条工具文字、勾选的正文和补充要求交给上方模型。材料可能含私人信息，生成会额外消耗额度。", style = MaterialTheme.typography.bodySmall)
                        if (task == null) {
                            OutlinedTextField(instructions.text, { instructions.text = it }, label = { Text("压缩要求（选填）") }, maxLines = 4, enabled = !saving, modifier = Modifier.fillMaxWidth())
                            TextButton(onClick = {
                                val prompt = settings.replySummaryPrompt(include)
                                val extra = instructions.text
                                scope.launch {
                                    reading = withContext(Dispatchers.Default) {
                                        val source = msg.replySummarySource(prompt.includeBody)
                                        if (source.isBlank()) "暂无可提炼的文字。可选择同时压缩正文。"
                                        else replySummaryRequest(source, extra, prompt).single().toText()
                                    }
                                }
                            }) { Text("查看将发送的提示词和材料") }
                        }
                        if (task == null && active != null) Text("本对话还有另一条摘要待处理，请先查看或清除它。")
                        if (task != null) {
                            if (pending) Text("正在生成，可收起后切换对话。")
                            task.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            TextButton(onClick = { vm.dismissReplyDraft(task.key); draftNote = "" }, enabled = !saving) {
                                Text(if (pending) "取消生成" else "清除本次预览，重新选择")
                            }
                        } else {
                            Button(
                                onClick = {
                                    if (target != null && instructions.submit { vm.startReplyDraft(node, fixed, target, include, it) }) {
                                        error = null; draftNote = ""
                                    }
                                },
                                enabled = active == null && target != null && !busy && valid && !saving,
                            ) { Text("生成摘要（消耗额度）") }
                        }
                        if (modelLabel != null && !pending) {
                            Text("摘要来源：$modelLabel", style = MaterialTheme.typography.bodySmall)
                            Text(aiUsage?.let { "摘要单独用量：输入 ${it.promptTokens} · 输出 ${it.completionTokens}" } ?: "摘要用量未上报", style = MaterialTheme.typography.bodySmall)
                            OutlinedTextField(draftNote, { draftNote = it }, label = { Text("摘要，可编辑") }, maxLines = 8, enabled = !saving, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (current != null && (!ai || note.isNotBlank())) TextButton(onClick = {
                        scope.launch { reading = withContext(Dispatchers.Default) { current.parts.joinToString("\n\n") { when (it) {
                            is UIMessagePart.Text -> it.text
                            is UIMessagePart.Notice -> "[后台通知] ${it.text}"
                            is UIMessagePart.Document -> "[文件] ${it.fileName}"
                            else -> "[保留原附件]"
                        } } } }
                    }) { Text("查看精简后的完整内容") }
                    Text("可能影响缓存命中。已产生的消耗不变。若以后整体压缩移除了原消息，本条将无法单独恢复。", style = MaterialTheme.typography.bodySmall)
                    if (saved != null) TextButton(onClick = { apply(true) }, enabled = valid && !saving && !busy && !pending) { Text("恢复完整上下文") }
                    if (!valid) Text("原回复已变化，请重新打开。") else if (busy) Text("对话正在处理，结束后可以应用。")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = close, enabled = !saving) { Text(if (task != null) "收起" else "取消") }
                    Button(onClick = { apply(false) }, enabled = canApply) { Text(if (saving) "保存中" else "确认应用") }
                }
            }
        }
    }
    reading?.let { ReplyPreviewDialog(it) { reading = null } }
}
