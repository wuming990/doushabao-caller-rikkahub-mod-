package me.rerere.rikkahub.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.util.Log
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.ConversationSortOrder
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.computePreview
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates
import java.time.Instant
import kotlin.uuid.Uuid

private const val SAVE_NODES_BATCH_SIZE = 32
private const val TAG = "ConversationRepository"

class ConversationRepository @JvmOverloads constructor(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val appScope: AppScope = AppScope(),
) {
    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    private val rebuildIndexMutex = Mutex()

    // v1061: retain only IDs and positions, never plaintext, of rows that could not be decoded.
    // Reads and replacements are serialized by the same database transaction. The normal path is unchanged.
    private val skippedNodes = java.util.concurrent.ConcurrentHashMap<String, Map<String, Int>>()
    // v1061: a best-effort decoded view is not a license to replace the original bytes.
    private val recoveredNodes = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    private fun recoveryDigest(messages: List<UIMessage>): String {
        val payload = JsonInstant.encodeToString(messages)
        return java.security.MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> {
        return conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        ).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun getTitlesOfAssistant(assistantId: Uuid): Set<String> =
        conversationDAO.getTitlesOfAssistant(assistantId.toString()).toSet()

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    /** 不分助手、不分文件夹的全部会话，IM 模式的会话列表用 */
    fun getAllConversationsPaging(
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getAllPaging(sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME)
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(
        assistantId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getUnfiledConversationsOfAssistantPaging(
                assistantId = assistantId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(
        folderId: Uuid,
        sortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
    ): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = {
            conversationDAO.getConversationsOfFolderPaging(
                folderId = folderId.toString(),
                sortByCreateTime = sortOrder == ConversationSortOrder.CREATE_TIME,
            )
        }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString(), sortByCreateTime = false),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else {
            null
        }
    }

    /**
     * v324：只读会话元数据（含固定配置），**不加载消息节点**。
     *
     * 与 [getConversationById] 的差别只在开销：后者会 loadMessageNodes 把整份历史读进内存。
     * 子代理装配联网工具只需要 assistantId 与 config 两个字段，用全量版本等于让每一次派发
     * 都付出一趟与对话长度成正比的读取 —— 独立审查抓到的正是这条回归（长对话十几万上文时
     * 尤其明显，而且编程位、审查位根本不需要联网判定也在白查）。
     *
     * ⚠️ 返回的 Conversation.messageNodes 恒为空。不要拿它去渲染、导出、统计或判断历史，
     * 那些场景必须用 [getConversationById]。
     */
    suspend fun getConversationMetadataById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString()) ?: return null
        return conversationEntityToConversation(entity, emptyList())
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun countConversationsByAssistant(): Map<Uuid, Int> {
        return conversationDAO.countByAssistant().mapNotNull { row ->
            runCatching { Uuid.parse(row.assistantId) }.getOrNull()?.let { it to row.count }
        }.toMap()
    }

    // v1061: only an explicitly confirmed IM deletion blocks late upserts during this process.
    private val removedFromHome = java.util.concurrent.ConcurrentHashMap.newKeySet<Uuid>()
    internal fun wasRemovedFromHome(id: Uuid): Boolean = id in removedFromHome

    internal suspend fun deleteFromHome(conversation: Conversation) {
        removedFromHome.add(conversation.id)
        try { deleteConversation(conversation) }
        catch (error: Throwable) {
            if (existsConversationById(conversation.id)) removedFromHome.remove(conversation.id)
            throw error
        }
    }

    suspend fun insertConversation(conversation: Conversation) = writeNewConversation(conversation, restoring = false)

    // v1061: restoring an intentional import is different from a late autosave. Lift the marker only after commit.
    internal suspend fun importConversation(conversation: Conversation) = writeNewConversation(conversation, restoring = true)

    private suspend fun writeNewConversation(conversation: Conversation, restoring: Boolean) {
        database.withTransaction {
            if (!restoring && wasRemovedFromHome(conversation.id)) return@withTransaction
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
        }
        if (restoring) removedFromHome.remove(conversation.id)
        if (!wasRemovedFromHome(conversation.id)) {
            withIndexRecovery(Unit) { messageFtsManager.indexConversation(conversation) }
        }
    }

    suspend fun updateConversation(conversation: Conversation) {
        val retainedForSearch = database.withTransaction {
            if (wasRemovedFromHome(conversation.id)) return@withTransaction null
            conversationDAO.update(
                conversationToConversationEntity(conversation)
            )
            val id = conversation.id.toString()
            val skipped = skippedNodes[id].orEmpty()
            val retained = if (skipped.isEmpty()) emptyMap() else {
                val rewritten = conversation.messageNodes.mapTo(hashSetOf()) { it.id.toString() }
                skipped.filterKeys { it !in rewritten }
            }
            val recovered = recoveredNodes[id].orEmpty()
            val unchanged = if (recovered.isEmpty()) emptyMap() else conversation.messageNodes.mapNotNull { node ->
                val key = node.id.toString()
                val stored = recovered[key] ?: return@mapNotNull null
                if (recoveryDigest(node.messages) == stored) key to stored else null
            }.toMap()
            // Only the few recovered rows with changed metadata need a raw-body overlay.
            val merged = mutableMapOf<String, String>()
            if (recovered.isNotEmpty()) conversation.messageNodes.forEach { node ->
                val key = node.id.toString()
                if (key in recovered && key !in unchanged) {
                    val original = database.openHelper.readableDatabase.query(
                        "SELECT messages FROM message_node WHERE conversation_id = ? AND id = ?",
                        arrayOf(id, key),
                    ).use { cursor -> check(cursor.moveToFirst()); cursor.getString(0) }
                    merged[key] = mergeRecoveredContent(original, node.messages)
                }
            }
            val keep = retained.keys + unchanged.keys
            if (keep.isEmpty()) {
                messageNodeDAO.deleteByConversation(id)
            } else {
                // v1061: keep unreadable records byte-for-byte in SQLite when the user continues a chat.
                database.openHelper.writableDatabase.execSQL(
                    "DELETE FROM message_node WHERE conversation_id = ? AND id NOT IN (SELECT value FROM json_each(?))",
                    arrayOf(id, JsonInstant.encodeToString(keep.toList())),
                )
            }
            saveMessageNodes(id, conversation.messageNodes, retained.values.toSet(), unchanged.keys, merged)
            // Retire recovered skip tickets only after the write above succeeded. A later explicit delete must stick.
            if (retained.isEmpty()) skippedNodes.remove(id) else skippedNodes[id] = retained
            val protected = if (merged.isEmpty()) unchanged else unchanged + conversation.messageNodes.mapNotNull { node ->
                val key = node.id.toString()
                if (key in merged && merged.getValue(key) != JsonInstant.encodeToString(node.messages).replaceLoneSurrogates()) {
                    key to recoveryDigest(node.messages)
                } else null
            }.toMap()
            if (protected.isEmpty()) recoveredNodes.remove(id) else recoveredNodes[id] = protected
            retained.keys
        } ?: return
        if (!wasRemovedFromHome(conversation.id)) {
            withIndexRecovery(Unit) { messageFtsManager.indexConversation(conversation, retainedForSearch) }
        }
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        val conversationId = conversation.id.toString()
        withIndexRecovery(Unit) { messageFtsManager.deleteConversation(conversationId) }
        database.withTransaction {
            // 收藏表和会话没有外键，要单独删
            favoriteDAO.deleteNodeFavoritesOfConversation(conversationId)
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
        }
        skippedNodes.remove(conversationId)
        recoveredNodes.remove(conversationId)
        filesManager.deleteChatFiles(fullConversation.files)
    }

    /** 删除这些节点的收藏，节点从会话里移除后调用 */
    suspend fun deleteNodeFavorites(conversationId: Uuid, nodeIds: Collection<Uuid>) {
        nodeIds
            .map { NodeFavoriteAdapter.buildRefKey(conversationId.toString(), it.toString()) }
            .chunked(500)
            .forEach { favoriteDAO.deleteByRefKeys(it) }
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
    ) = withIndexRecovery(emptyList()) {
        messageFtsManager.search(keyword, sort, assistantId?.let { listOf(it.toString()) })
    }

    /** 只在 [assistantIds] 这些助手的对话里搜索 */
    suspend fun searchMessagesOfAssistants(keyword: String, assistantIds: Set<Uuid>) =
        withIndexRecovery(emptyList()) {
            messageFtsManager.search(keyword, MessageSearchSort.RELEVANCE, assistantIds.map { it.toString() })
        }

    /**
     * 消息索引只是搜索用的派生数据，出错不能连累会话的保存和删除。
     * 索引报 SQLITE_CORRUPT 且主库完好时，重置索引表、在后台重建全部索引，本次操作返回 [fallback]；
     * 主库本身损坏则原样抛出。
     */
    private suspend fun <T> withIndexRecovery(fallback: T, block: suspend () -> T): T = try {
        block()
    } catch (e: SQLiteDatabaseCorruptException) {
        Log.e(TAG, "withIndexRecovery: message index operation hit corruption", e)
        // 删表和安排重建要一起做完：调用方（比如被 collectLatest 取消的搜索）若在两者之间被取消，
        // 索引表已经清空又不会再报错，搜索就一直是空的
        val recovered = withContext(NonCancellable) {
            messageFtsManager.resetIfOnlyIndexCorrupt().also { reset ->
                if (reset) {
                    appScope.launch {
                        runCatching { rebuildAllIndexes() }.onFailure {
                            if (it is CancellationException) throw it
                            Log.e(TAG, "withIndexRecovery: rebuilding message index failed", it)
                        }
                    }
                }
            }
        }
        if (!recovered) throw e
        fallback
    }

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) =
        rebuildIndexMutex.withLock {
            messageFtsManager.deleteAll()
            val allIds = conversationDAO.getAllIds()
            val total = allIds.size
            allIds.forEachIndexed { index, id ->
                // 读会话和写索引放进同一个事务：事务持有写锁，并发的保存只能整个排在它之前或之后，
                // 不会在读出旧消息之后、写索引之前插进来，被这里用旧内容覆盖掉新索引
                database.withTransaction {
                    val entity = conversationDAO.getConversationById(id) ?: return@withTransaction
                    val nodes = loadMessageNodes(entity.id)
                    messageFtsManager.indexConversation(
                        conversationEntityToConversation(entity, nodes),
                        keepUnreadable = skippedNodes[entity.id].orEmpty().keys,
                    )
                }
                onProgress(index + 1, total)
            }
        }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]", // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions).replaceLoneSurrogates(),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            config = conversation.config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() } ?: "",
            preview = conversation.computePreview().replaceLoneSurrogates(),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            lorebookIds = JsonInstant.decodeFromString(conversationEntity.lorebookIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            config = conversationEntity.config.ifEmpty { null }?.let { JsonInstant.decodeFromString(it) },
            preview = conversationEntity.preview,
        )
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    suspend fun updatePinStatus(conversationId: Uuid, isPinned: Boolean) {
        conversationDAO.updatePinStatus(
            id = conversationId.toString(),
            isPinned = isPinned,
        )
    }

    suspend fun updateConversationAssistant(conversationId: Uuid, assistantId: Uuid) {
        conversationDAO.updateAssistantId(conversationId.toString(), assistantId.toString())
    }

    /**
     * 只更新会话持有的配置（含注入绑定和工作目录），不重写消息节点。
     */
    suspend fun updateConversationConfig(conversation: Conversation) {
        conversationDAO.updateConfig(
            id = conversation.id.toString(),
            config = conversation.config?.let { JsonInstant.encodeToString(it).replaceLoneSurrogates() } ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            lorebookIds = JsonInstant.encodeToString(conversation.lorebookIds),
            workspaceCwd = conversation.workspaceCwd ?: "",
        )
    }

    suspend fun updateTitle(conversationId: Uuid, title: String) {
        conversationDAO.updateTitle(conversationId.toString(), title)
    }

    suspend fun updateCustomSystemPrompt(conversationId: Uuid, customSystemPrompt: String?) {
        conversationDAO.updateCustomSystemPrompt(conversationId.toString(), customSystemPrompt ?: "")
    }

    suspend fun updateChatSuggestions(conversationId: Uuid, chatSuggestions: List<String>) {
        conversationDAO.updateChatSuggestions(
            id = conversationId.toString(),
            chatSuggestions = JsonInstant.encodeToString(chatSuggestions).replaceLoneSurrogates(),
        )
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            preview = entity.preview,
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val nodes = mutableListOf<MessageNode>()
            val skipped = mutableMapOf<String, Int>()
            val recoveredDigests = mutableMapOf<String, String>()
            var offset = 0
            val pageSize = 64
            while (true) {
                val page = try {
                    messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset)
                } catch (e: CancellationException) {
                    // CancellationException 是 IllegalStateException 的子类，必须先重新抛出，否则取消后会在事务内无限循环
                    throw e
                } catch (e: Exception) {
                    if (e !is SQLiteBlobTooBigException && e !is IllegalStateException) throw e
                    // v1061: use the lightweight index to recover readable neighbours rather than dropping 64 rows.
                    val keys = database.openHelper.readableDatabase.query(
                        "SELECT id, node_index FROM message_node WHERE conversation_id = ? ORDER BY node_index ASC LIMIT ? OFFSET ?",
                        arrayOf<Any>(conversationId, pageSize, offset),
                    ).use { cursor ->
                        buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getInt(1)) }
                    }
                    if (keys.isEmpty()) break
                    val recovered = mutableListOf<MessageNodeEntity>()
                    keys.forEachIndexed { index, (id, position) ->
                        val row = try {
                            messageNodeDAO.getNodesOfConversationPaged(conversationId, 1, offset + index)
                                .singleOrNull()?.takeIf { it.id == id }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            if (failure !is SQLiteBlobTooBigException && failure !is IllegalStateException) throw failure
                            null
                        }
                        if (row == null) skipped[id] = position else recovered.add(row)
                    }
                    offset += keys.size - recovered.size
                    if (recovered.isEmpty()) continue
                    recovered
                }
                if (page.isEmpty()) break
                page.forEach { entity ->
                    val messages = decodeNodeMessages(entity) { displayed ->
                        recoveredDigests[entity.id] = recoveryDigest(displayed)
                    }
                    val nodeId = Uuid.parseOrNull(entity.id)
                    if (messages == null || nodeId == null || entity.selectIndex !in messages.indices) {
                        skipped[entity.id] = entity.nodeIndex
                        return@forEach
                    }
                    nodes.add(
                        MessageNode(
                            id = nodeId,
                            messages = messages,
                            selectIndex = entity.selectIndex,
                            isFavorite = favoriteNodeIds.contains(nodeId)
                        )
                    )
                }
                offset += page.size
            }
            // Do not forget a previously skipped page until those rows are explicitly included in a save.
            if (skipped.isNotEmpty()) skippedNodes[conversationId] = skippedNodes[conversationId].orEmpty() + skipped
            if (recoveredDigests.isNotEmpty()) recoveredNodes[conversationId] = recoveredNodes[conversationId].orEmpty() + recoveredDigests
            nodes
        }
    }

    private fun decodeNodeMessages(
        entity: MessageNodeEntity,
        recovered: (List<UIMessage>) -> Unit,
    ): List<UIMessage>? {
        try {
            return JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
        } catch (e: SerializationException) {
            // 旧版本写入的落单代理字符可能吞掉了 JSON 里的引号或反斜杠，先尝试还原
            val repaired = entity.messages.splitSqliteMergedSurrogates()
            if (repaired != entity.messages) {
                try {
                    return JsonInstant.decodeFromString<List<UIMessage>>(repaired).also {
                        recovered(it)
                        Log.w(TAG, "decodeNodeMessages: recovered one message node")
                    }
                } catch (_: SerializationException) {
                }
            }
            Log.w(TAG, "decodeNodeMessages: preserved one unreadable message node")
            return null
        }
    }

    private suspend fun saveMessageNodes(
        conversationId: String,
        nodes: List<MessageNode>,
        retainedSlots: Set<Int> = emptySet(),
        keepOriginal: Set<String> = emptySet(),
        merged: Map<String, String> = emptyMap(),
    ) {
        val slots = RetainedNodeSlots(retainedSlots)
        // 分批序列化和写入：长对话整份 JSON 可能有几十 MB，不能一次全部放在内存里
        nodes.asSequence().chunked(SAVE_NODES_BATCH_SIZE).forEach { batch ->
            val entities = batch.mapNotNull { node ->
                val position = slots.next()
                if (node.id.toString() in keepOriginal) {
                    database.openHelper.writableDatabase.execSQL(
                        "UPDATE message_node SET node_index = ?, select_index = ? WHERE conversation_id = ? AND id = ?",
                        arrayOf<Any>(position, node.selectIndex, conversationId, node.id.toString()),
                    )
                    return@mapNotNull null
                }
                MessageNodeEntity(
                    id = node.id.toString(),
                    conversationId = conversationId,
                    nodeIndex = position,
                    messages = merged[node.id.toString()] ?: JsonInstant.encodeToString(node.messages).replaceLoneSurrogates(),
                    selectIndex = node.selectIndex
                )
            }
            if (entities.isNotEmpty()) messageNodeDAO.insertAll(entities)
        }
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
    val preview: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
