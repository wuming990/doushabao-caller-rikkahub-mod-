package me.rerere.rikkahub.ui.pages.home

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapLatest
import me.rerere.rikkahub.data.files.ChatDraftStore
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.pages.chat.ConversationListItem
import me.rerere.rikkahub.ui.pages.chat.conversationDateLabel
import me.rerere.rikkahub.ui.pages.chat.withConversationHeaders
import kotlin.uuid.Uuid

class HomeVM(
    private val context: Application,
    settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    private val drafts: ChatDraftStore,
) : ViewModel() {
    internal val unsentDrafts = drafts.homeUpdates.mapLatest {
        try { drafts.unsentDrafts(conversationRepo::existsConversationById) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { emptyList() }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(0, 0), emptyList())

    // 全部会话，不按助手、不按文件夹拆分；按置顶和日期分组
    val conversations: Flow<PagingData<ConversationListItem>> = settingsStore.settingsFlow
        .map { it.displaySetting.conversationSortOrder }
        .distinctUntilChanged()
        .flatMapLatest { sortOrder ->
            conversationRepo.getAllConversationsPaging(sortOrder).map { pagingData ->
                pagingData.withConversationHeaders(sortOrder) { context.conversationDateLabel(it) }
            }
        }
        .cachedIn(viewModelScope)

    // 正在生成回复的会话
    internal val forkTransfers get() = chatService.forkTransfers
    val generatingIds: StateFlow<Set<Uuid>> = chatService.getConversationJobs()
        .map { it.keys }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    fun togglePinned(conversation: Conversation) {
        viewModelScope.launch { chatService.toggleConversationPinned(conversation.id) }
    }

    fun regenerateTitle(conversation: Conversation) {
        viewModelScope.launch {
            // v1061: a paged row deliberately has no message nodes. Fetch the real conversation for the title.
            val full = conversationRepo.getConversationById(conversation.id) ?: return@launch
            chatService.generateTitle(full.id, full, force = true, fromHome = true)
        }
    }

    fun deleteConversation(id: Uuid, onSuccess: () -> Unit) {
        viewModelScope.launch {
            try {
                chatService.deleteFromHome(id)
                onSuccess()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                android.widget.Toast.makeText(context, me.rerere.rikkahub.R.string.setting_files_page_delete_failed_toast, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
}
