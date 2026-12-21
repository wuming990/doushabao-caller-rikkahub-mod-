package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.service.CompressionForks
import me.rerere.rikkahub.service.allowForkRedirect
import me.rerere.rikkahub.service.ForkNotice
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.navigateToChatPage
import kotlin.uuid.Uuid

// v1078: an ephemeral row, never an empty conversation or a copy of its attachments.
@Composable
internal fun PendingForkRows(
    routes: CompressionForks, navigator: Navigator, filter: (ForkNotice) -> Boolean,
) {
    val entries by routes.items.collectAsStateWithLifecycle()
    val pending = entries.values.filter { it.creating && filter(it) }
    if (pending.isEmpty()) return
    Column(Modifier.fillMaxWidth().heightIn(max = 104.dp).verticalScroll(rememberScrollState())) {
        pending.forEach { item ->
            Row(Modifier.fillMaxWidth().clickable {
                if (routes.items.value[item.source] == item) navigateToChatPage(navigator, item.source)
            }.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("正在压缩并另开 · ${item.title.ifBlank { "新对话" }}", maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
internal fun ForkCompressionNotice(
    routes: CompressionForks, navigator: Navigator, id: Uuid, input: ChatInputState, ready: Boolean,
) {
    val entries by routes.items.collectAsStateWithLifecycle()
    val page = navigator.currentChat
    val active = page?.id == id.toString()
    val plain = page != null && allowForkRedirect(page.nodeId, page.text, page.files.isNotEmpty(), page.showBack)
    val life by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsStateWithLifecycle()
    val foreground = active && life == Lifecycle.State.RESUMED
    val arrived = entries.values.any { it.target == id || it.staging == id }
    LaunchedEffect(id, foreground, arrived) {
        if (foreground && arrived && navigator.currentChat?.id == id.toString()) routes.opened(id)
    }
    val item = entries[id] ?: return
    fun open() {
        if (navigator.currentChat?.id != id.toString()) return
        val target = item.target ?: return
        if (routes.take(id, item) != null) navigateToChatPage(navigator, target, submittedAfter = item.previousUser)
    }
    // Do not steal focus from another chat, an incoming share, an edit or a second draft.
    LaunchedEffect(id, item, foreground, ready, plain) {
        if (item.target != null && foreground && plain && ready && input.isEmpty() && !input.isEditing() &&
            !input.hasPendingProcessing() && !input.hasFailedPending()) open()
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (item.target == null) {
            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(if (item.checking) "正在检查上下文…" else "正在压缩，完成后另开对话…",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            TextButton(onClick = { open() }) { Text("打开新对话") }
            TextButton(onClick = { routes.take(id, item) }) { Text("留在这里") }
        }
    }
}
