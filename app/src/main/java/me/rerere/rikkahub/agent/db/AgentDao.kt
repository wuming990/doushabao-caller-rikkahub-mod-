package me.rerere.rikkahub.agent.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

// The local cursor is an internal event keyed by thread. Old installations have no cursor.
// Joining by primary key avoids scanning historical messages/usage on an ordinary row read.
data class AgentObservedRow(@androidx.room.Embedded val entry: AgentThreadEntity, val cursor: String?, val pictures: String? = null)
private const val OBSERVED_ROW = "SELECT t.*, c.detail AS cursor, p.detail AS pictures FROM agent_threads t LEFT JOIN agent_events c " +
    "ON c.id = 'v1055:cursor:' || t.id AND c.thread_id = t.id AND c.type = 'LOCAL_THREAD_CURSOR' " +
    "LEFT JOIN agent_events p ON p.id = 'v1070:images:' || t.id AND p.thread_id = t.id AND p.type = 'AGENT_PICTURES' "

@Dao
interface AgentThreadDao {

    @Query(OBSERVED_ROW + "WHERE t.id = :threadId")
    suspend fun observedThread(threadId: String): AgentObservedRow?

    @Query(OBSERVED_ROW + "WHERE t.conversation_id = :conversationId ORDER BY t.created_at ASC")
    suspend fun observedThreads(conversationId: String): List<AgentObservedRow>

    @Insert
    suspend fun insertThread(thread: AgentThreadEntity)

    @Update
    suspend fun updateThread(thread: AgentThreadEntity)

    @Query("SELECT * FROM agent_threads WHERE id = :threadId")
    suspend fun thread(threadId: String): AgentThreadEntity?

    @Query("SELECT * FROM agent_threads WHERE conversation_id = :conversationId ORDER BY created_at ASC")
    fun threadsFlow(conversationId: String): Flow<List<AgentThreadEntity>>

    // v222：STOPPING 也是活动态，必须计入并发额度，否则「停止中」的线程会被当成已释放，
    // 导致同时运行的子代理超过用户设置的上限。
    // v236：WAITING_AUTO_RETRY（退避等待）同理 —— 它几秒后还会发请求，必须占额度。
    @Query(
        "SELECT COUNT(*) FROM agent_threads " +
            "WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL', 'STOPPING', 'WAITING_AUTO_RETRY')"
    )
    suspend fun activeCount(): Int

    /**
     * v222：改为 REPLACE 冲突策略。
     *
     * 原因（v221 真实缺陷）：流式生成时每来一个数据块就 insert 一条全新消息，
     * 一次子代理运行会往库里塞几百上千条内容层层递增的重复记录，
     * 界面因此完全看不清子代理在干什么。
     * 现在同一条模型消息用稳定 id 覆盖写入，界面看到的是一条实时增长的消息。
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: AgentMessageEntity)

    @Query("SELECT * FROM agent_messages WHERE thread_id = :threadId ORDER BY created_at ASC")
    fun messagesFlow(threadId: String): Flow<List<AgentMessageEntity>>

    @Query(
        "UPDATE agent_threads SET status = 'INTERRUPTED', finished_at = :now " +
            "WHERE status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL', 'STOPPING', 'WAITING_AUTO_RETRY')"
    )
    suspend fun markInterruptedOnBoot(now: Long)

    @Query("SELECT * FROM agent_messages WHERE thread_id = :threadId ORDER BY created_at ASC")
    suspend fun messages(threadId: String): List<AgentMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: AgentEventEntity)

    /**
     * v251：普通事件流必须排除续跑检查点 —— 检查点是隐藏的内部原文，
     * 不是可见阶段事件，界面不得展示。
     *
     * v1032：TOKEN_USAGE 同样属于内部记账事件，也必须排除。
     * 不排除的话它会混进详情页的「工具调用轨迹（N 项动作）」把计数虚报，
     * 还会被 agentPhaseText 当成最近一次阶段读出来（界面写着写着变成「TOKEN_USAGE」）。
     */
    // v1055：FOLLOW_UP_TURN 单独显示为历史报告，不进普通轨迹。
    @Query(
        "SELECT * FROM agent_events WHERE thread_id = :threadId " +
            "AND type NOT IN ('RESUME_CHECKPOINT', 'TOKEN_USAGE') " +
            "AND type != 'FOLLOW_UP_TURN' AND type != 'LOCAL_THREAD_CURSOR' AND type != 'CODEX_AGENT_BINDING' AND type != 'AGENT_PICTURES' AND type != 'AGENT_PICTURE_READS' ORDER BY created_at ASC"
    )
    fun eventsFlow(threadId: String): Flow<List<AgentEventEntity>>

    @Query("SELECT detail FROM agent_events WHERE id = :eventId AND thread_id = :threadId AND type = 'AGENT_PICTURE_READS'")
    suspend fun pictureReads(threadId: String, eventId: String): String?

    @Query("SELECT detail FROM agent_events WHERE id = :eventId AND thread_id = :threadId AND type = 'CODEX_AGENT_BINDING'")
    suspend fun codexBinding(threadId: String, eventId: String): String?

    @Query("SELECT detail FROM agent_events WHERE thread_id = :threadId AND type = 'FOLLOW_UP_TURN' ORDER BY id ASC")
    fun followUpTurnDetailsFlow(threadId: String): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM agent_events WHERE id = :eventId AND thread_id = :threadId AND type = 'FOLLOW_UP_MCP_PAUSED')")
    suspend fun followUpMcpPaused(threadId: String, eventId: String): Boolean

    @Query("SELECT COUNT(*) FROM agent_events WHERE thread_id = :threadId AND type = 'FOLLOW_UP_TURN'")
    suspend fun followUpTurnCount(threadId: String): Int

    /** 同一轮只能插入一次，不能走普通事件的 REPLACE。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFollowUpTurn(event: AgentEventEntity): Long

    @Query(
        "DELETE FROM agent_events WHERE thread_id = :threadId AND type = 'FOLLOW_UP_TURN' " +
            "AND id = :eventId AND detail = :detail"
    )
    suspend fun deleteFollowUpTurn(threadId: String, eventId: String, detail: String): Int

    @Query(
        "SELECT detail FROM agent_events WHERE thread_id = :threadId " +
            "AND type = 'RESUME_CHECKPOINT' AND id = :checkpointId"
    )
    suspend fun followUpCheckpoint(threadId: String, checkpointId: String): String?

    /**
     * v1032：某段对话下所有子代理的 token 用量事件。
     *
     * 为什么按 conversation 而不是按 thread 查：聊天页的活动面板要一次列出多条线程，
     * 每条线程单独建一个 Flow 会变成 N 份订阅；这里一条 Flow 全覆盖，
     * 而且 agent_events 里 TOKEN_USAGE 每种尝试只有一行（稳定 id + REPLACE），量很小。
     * 用 Room 的 Flow 而不是自己攒内存状态，是为了让「内存实时值」和「重开App后的值」
     * 是同一份数据 —— 两处口径不一致是最难查的一类毛病。
     */
    @Query(
        "SELECT * FROM agent_events WHERE type = 'TOKEN_USAGE' " +
            "AND thread_id IN (SELECT id FROM agent_threads WHERE conversation_id = :conversationId) " +
            "ORDER BY created_at ASC"
    )
    fun tokenUsageEventsFlow(conversationId: String): Flow<List<AgentEventEntity>>

    /**
     * v251：读取该线程最近一次续跑检查点（未裁剪的完整原文）。
     * 检查点按稳定 id 覆盖写入 agent_events 表，因此按 created_at 取最新一条即可。
     */
    @Query(
        "SELECT detail FROM agent_events WHERE thread_id = :threadId " +
            "AND type = 'RESUME_CHECKPOINT' ORDER BY created_at DESC LIMIT 1"
    )
    suspend fun resumeCheckpoint(threadId: String): String?
}
