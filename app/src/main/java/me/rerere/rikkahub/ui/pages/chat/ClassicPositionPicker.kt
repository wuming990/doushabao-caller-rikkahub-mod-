package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.ClassicBoundary
import me.rerere.rikkahub.service.ClassicTimeline
import me.rerere.rikkahub.ui.context.LocalSettings

// v1068: static, local snapshot until the user confirms. No model call or setting write here.
@Composable
internal fun ClassicPositionPicker(
    source: Conversation,
    initial: ClassicBoundary?,
    dismiss: () -> Unit,
    choose: (ClassicBoundary) -> Unit,
) {
    val settings = LocalSettings.current
    val assistant = remember(settings.assistants, source.assistantId) { settings.getAssistantById(source.assistantId) }
    val models = remember(settings.providers) { settings.providers.flatMap { it.models }.associateBy { it.id } }
    val timeline = remember(source) { ClassicTimeline(source) }
    var selection by remember { mutableStateOf(initial) }
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val overview by produceState<List<PreviewRound>?>(null, timeline) {
        value = withContext(Dispatchers.Default) { positionRows(timeline) }
    }
    val all = overview.orEmpty()
    // Never reuse the previous search result for a different query, even while a long search runs.
    val matches = key(term, timeline, overview != null) {
        val found by produceState<List<PreviewRound>?>(null) {
            value = if (term.isEmpty()) all else withContext(Dispatchers.Default) {
                all.mapNotNull { ensureActive(); it.searchHit(term) }
            }
        }
        found
    }
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val visiblePick = remember(selection, matches) {
        selection?.takeIf { pick -> matches?.any { it.id == pick.anchor } == true }
    }
    LaunchedEffect(matches, term) {
        if (!matches.isNullOrEmpty()) {
            val index = if (term.isEmpty()) selection?.compressedRounds?.minus(1) ?: 0 else 0
            listState.scrollToItem(index.coerceIn(matches.indices))
        }
    }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.imePadding().padding(12.dp).widthIn(max = 620.dp).fillMaxWidth().fillMaxHeight(.94f),
            shape = MaterialTheme.shapes.extraLarge) {
            BoxWithConstraints {
                // A keyboard or large font can leave less room than all the controls together.
                // Use a bounded, scrollable results list inside a scrollable form in that case.
                val compact = maxHeight < 400.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
                val form = if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier
                Column(modifier = form.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!compact) Text("选择保留位置", style = MaterialTheme.typography.titleLarge)
                    PreviewSearchBar(query, { query = it }, matches.orEmpty().size, all.size)
                    val current = selection
                    Text(when {
                        all.size < 2 && overview != null -> "需要至少两轮新对话才能选位置。"
                        current != null && visiblePick == null -> "已选位置不在当前结果中，请改选或清空搜索。"
                        current != null -> "本段压缩 ${current.compressedRounds} 轮 · 保留 ${current.keptRounds} 轮"
                        else -> "点击要保留的第一轮，它前面的内容会被压缩。"
                    }, style = MaterialTheme.typography.bodyMedium)
                    val results = if (compact) Modifier.height(210.dp) else Modifier.weight(1f)
                    LazyColumn(results.fillMaxWidth(), state = listState, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (timeline.marker >= 0) item {
                            Text("上次压缩位置 · 仅显示之后的对话", style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        if (overview == null || matches == null) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        else if (matches.isEmpty() && term.isNotEmpty()) item { Text("没有找到匹配内容") }
                        else items(matches, key = { it.id }) { row ->
                            val picked = current?.anchor == row.id
                            val first = row.firstIndex == timeline.starts.firstOrNull()
                            val rank = timeline.starts.binarySearch(row.firstIndex) + 1
                            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                if (picked) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.primary, thickness = 2.dp)
                                    Text("↑ 压缩前面    ↓ 从这里开始保留", style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary)
                                }
                                Text(if (first) "第 1 轮 · 前面没有可压缩的对话" else "第 $rank 轮",
                                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                PreviewRoundCard(round = row, query = term, assistant = assistant, model = row.reply?.modelId?.let(models::get),
                                    isCurrent = picked, enabled = !first, onClick = {
                                        selection = timeline.pick(row.id)
                                        keyboard?.hide()
                                    })
                            }
                        }
                    }
                    if (current != null) Text("从第 ${current.compressedRounds + 1} 轮保留：${current.source.messageNodes[current.end].currentMessage.compactLabel()}",
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = dismiss) { Text("取消") }
                        Button(onClick = { visiblePick?.let(choose) }, enabled = visiblePick != null) { Text("确认位置") }
                    }
                }
            }
        }
    }
}

internal fun UIMessage.compactLabel(): String {
    val snippet = parts.asSequence().filterIsInstance<UIMessagePart.Text>().map { it.text }.firstOrNull { it.isNotBlank() }
        ?.take(96)?.replace('\n', ' ')?.replace('\r', ' ')
    val label = when {
        !snippet.isNullOrBlank() -> snippet
        parts.any { it is UIMessagePart.Image } -> "[图片]"
        parts.any { it is UIMessagePart.Video } -> "[视频]"
        parts.any { it is UIMessagePart.Audio } -> "[音频]"
        parts.any { it is UIMessagePart.Document } -> "[文件]"
        parts.any { it is UIMessagePart.Tool } -> "[工具调用]"
        else -> "[无正文]"
    }
    return (when (role) { MessageRole.USER -> "你："; MessageRole.ASSISTANT -> "AI："; else -> "" }) + label
}

@Composable
internal fun ClassicRangePreview(cut: ClassicBoundary) {
    val nodes = cut.source.messageNodes
    val end = cut.end
    val from = if (cut.byPosition) remember(cut) { ClassicTimeline(cut.source).starts[cut.compressedRounds - 1] } else end - 1
    val last = nodes[from].currentMessage.compactLabel()
    val next = nodes.getOrNull(end)?.currentMessage?.compactLabel() ?: "无（保留 0 条）"
    val header = if (cut.byPosition) "本段压缩 ${cut.compressedRounds} 轮 · 保留 ${cut.keptRounds} 轮" else "保留最近 ${cut.keep} 条消息"
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(header, style = MaterialTheme.typography.titleSmall)
            cut.earlierActive?.let { count ->
                Text(if (count == 0) "上次摘要也会合并。" else "另合并上次智能摘要及之前仍有效的 $count 条消息。",
                    style = MaterialTheme.typography.bodySmall)
            }
            Text((if (cut.byPosition) "最后压缩的一轮 · " else "压缩到 · ") + last,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            HorizontalDivider(color = MaterialTheme.colorScheme.primary)
            Text("开始保留 · $next", style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
