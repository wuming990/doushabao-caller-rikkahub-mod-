package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    // 使用与 messages 相同的 JSON 编码，保守保留所有分支中出现的 URL。
    @Query("SELECT EXISTS(SELECT 1 FROM message_node WHERE instr(messages, :encodedFileUrl) > 0)")
    suspend fun hasFileReference(encodedFileUrl: String): Boolean

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    // 官方 3.1.0：消息节点数（重新生成的分支不另算）
    @Query("SELECT COUNT(*) FROM message_node")
    suspend fun countAll(): Int

    // 使用 @RawQuery 绕过 Room 编译期校验，以便使用 json_each() 虚拟表
    @RawQuery
    suspend fun getTokenStatsRaw(query: SupportSQLiteQuery): MessageTokenStats

    @RawQuery
    suspend fun getConversationTokenStatsRaw(query: SupportSQLiteQuery): ConversationTokenStats

    // v301：按「生成这条回答的模型」分组 —— 算钱要用（每个模型单价不同）
    @RawQuery
    suspend fun getConversationTokenStatsByModelRaw(query: SupportSQLiteQuery): List<ModelTokenStats>

    @RawQuery
    suspend fun getMessageCountPerDayRaw(query: SupportSQLiteQuery): List<MessageDayCount>
}

data class MessageTokenStats(
    val totalMessages: Int = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
)

/**
 * 单个对话的 token 累计（v297）。
 *
 * 口径说明（写在这里是为了让界面与统计页别再各算一套）：
 * - 每条消息优先取 `cumulativeUsage`（本次生成所有请求相加的真实消耗），
 *   没有该字段的老消息退回 `usage`（水位口径，会偏小，但总比没有好）；
 * - reasoningTokens 是 completionTokens 的**子集**（各家服务商都把思考算进输出计费），
 *   只作单列展示，绝不能再加进总数；
 * - 不含起标题 / 生成建议 / 压缩历史 / 翻译这些后台调用的消耗，也不含子代理的消耗
 *   （它们不落在本对话的消息上；界面必须如实标注，不能让用户拿这个数去跟账单对质）。
 */
data class ConversationTokenStats(
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val reasoningTokens: Long = 0,
    val usageMessages: Int = 0,
    val requestCount: Int = 0,
)

/**
 * v301：本对话里「按模型分组」的用量 —— 用来按各自单价算钱。
 *
 * modelId 取自消息上的 `modelId` 字段（每条回答都记着自己当时用的模型），
 * 所以一个对话中途换过模型也能分别计价。json_extract 取不到时为 null。
 * messageCount 只数**真正有用量的消息**（口径与 usageMessages 一致）——
 * 用户消息、纯占位消息不该被算成「未计价」。
 */
data class ModelTokenStats(
    val modelId: String? = null,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val messageCount: Int = 0,
    val requestCount: Int = 0,
    val billingJson: String? = null,
    val verifiedSingle: Int = 0,
)

data class MessageDayCount(val day: String, val count: Int)

// 官方 2.5.1：在 json_each() 的参数内校验 JSON，避免损坏行导致整个统计查询失败。
// 使用 CASE 而非依赖 WHERE 条件的求值顺序，无效 JSON 按空数组处理。
private const val VALID_MESSAGES_JSON = "CASE WHEN json_valid(mn.messages) THEN CASE WHEN json_type(mn.messages) = 'array' THEN mn.messages ELSE '[]' END ELSE '[]' END"

// SQLite json_each() 展开 messages JSON 数组，json_extract() 提取 Token 字段并聚合
private val TOKEN_STATS_SQL = SimpleSQLiteQuery(
    "SELECT COUNT(*) AS totalMessages, " +
        "COALESCE(SUM(CAST(${usageFieldSql("promptTokens")} AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(${usageFieldSql("completionTokens")} AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(${usageFieldSql("cachedTokens")} AS INTEGER)), 0) AS cachedTokens " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j WHERE j.type = 'object'"
)

/**
 * 单条消息的取数口径（v297）：有 cumulativeUsage 就用它（本次生成所有请求相加的真实消耗），
 * 老消息没这个字段就退回 usage（水位口径，会偏小，但总比没有好）。
 *
 * 全 App 统计页与本对话统计共用这一个函数，两处口径不会再各算一套。
 */
private fun usageFieldSql(field: String): String =
    "COALESCE(json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.cumulativeUsage.$field'), json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.usage.$field'))"

private fun sumOfUsageField(field: String): String =
    "COALESCE(SUM(CAST(${usageFieldSql(field)} AS INTEGER)), 0)"

/**
 * v304：请求次数（按次计价用）。
 *
 * - 有新账本 `cumulativeRequestCount` 就用它（每条回答真实发出去的请求数）；
 * - 老消息没有这个字段：只要它有用量报数，就按「至少 1 次」算 —— 按次计费时
 *   一次请求都没有却能出内容是矛盾的，宁可少算也不能算成 0 次；
 * - 既没新账本也没有用量 → 0 次（这类消息本来就不参与计价）。
 */
private fun sumOfRequestCount(): String =
    "COALESCE(SUM(CAST(COALESCE(json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.cumulativeRequestCount'), " +
        "CASE WHEN ${usageFieldSql("promptTokens")} > 0 OR ${usageFieldSql("completionTokens")} > 0 " +
        "OR ${usageFieldSql("totalTokens")} > 0 THEN 1 ELSE 0 END) AS INTEGER)), 0)"

// v297：本对话累计。conversation_id 走绑定参数，不做字符串拼接
private val CONVERSATION_TOKEN_STATS_SQL: String =
    "SELECT ${sumOfUsageField("promptTokens")} AS promptTokens, " +
        "${sumOfUsageField("completionTokens")} AS completionTokens, " +
        "${sumOfUsageField("cachedTokens")} AS cachedTokens, " +
        "${sumOfUsageField("reasoningTokens")} AS reasoningTokens, " +
        // 三项任一 > 0 就算「这条消息有用量」：只报分项不报 total 的服务商也要被认出来
        "COALESCE(SUM(CASE WHEN ${usageFieldSql("promptTokens")} > 0 OR ${usageFieldSql("completionTokens")} > 0 OR ${usageFieldSql("totalTokens")} > 0 THEN 1 ELSE 0 END), 0) AS usageMessages, " +
        "${sumOfRequestCount()} AS requestCount " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j " +
        "WHERE mn.conversation_id = ? AND j.type = 'object'"

suspend fun MessageNodeDAO.getTokenStats(): MessageTokenStats = getTokenStatsRaw(TOKEN_STATS_SQL)

/** v301：按模型分组。同一套 COALESCE(累计, 水位) 口径，只是多一个 GROUP BY。 */
private val CONVERSATION_TOKEN_STATS_BY_MODEL_SQL: String =
    "SELECT json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.modelId') AS modelId, " +
        "${sumOfUsageField("promptTokens")} AS promptTokens, " +
        "${sumOfUsageField("completionTokens")} AS completionTokens, " +
        "${sumOfUsageField("cachedTokens")} AS cachedTokens, " +
        "COALESCE(SUM(CASE WHEN ${usageFieldSql("promptTokens")} > 0 OR ${usageFieldSql("completionTokens")} > 0 " +
        "OR ${usageFieldSql("totalTokens")} > 0 THEN 1 ELSE 0 END), 0) AS messageCount, " +
        "${sumOfRequestCount()} AS requestCount, NULL AS billingJson, 0 AS verifiedSingle " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j " +
        "WHERE mn.conversation_id = ? AND j.type = 'object' " +
        "GROUP BY json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.modelId')"

// v1061: project only numeric receipts and counters. Never group a long conversation into a single JSON blob.
internal val CONVERSATION_PRICING_SQL: String =
    "SELECT json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.modelId') AS modelId, " +
        "COALESCE(${usageFieldSql("promptTokens")}, 0) AS promptTokens, " +
        "COALESCE(${usageFieldSql("completionTokens")}, 0) AS completionTokens, " +
        "COALESCE(${usageFieldSql("cachedTokens")}, 0) AS cachedTokens, " +
        "CASE WHEN ${usageFieldSql("promptTokens")} > 0 OR ${usageFieldSql("completionTokens")} > 0 " +
        "OR ${usageFieldSql("totalTokens")} > 0 THEN 1 ELSE 0 END AS messageCount, " +
        "COALESCE(json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.cumulativeRequestCount'), " +
        "CASE WHEN ${usageFieldSql("promptTokens")} > 0 OR ${usageFieldSql("completionTokens")} > 0 " +
        "OR ${usageFieldSql("totalTokens")} > 0 THEN 1 ELSE 0 END) AS requestCount, " +
        "json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.billingRequests') AS billingJson, " +
        "CASE WHEN json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.cumulativeRequestCount') = 1 " +
        "AND COALESCE(json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '\$.stepCount'), 1) <= 1 THEN 1 ELSE 0 END AS verifiedSingle " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j WHERE mn.conversation_id = ? AND j.type = 'object'"

suspend fun MessageNodeDAO.getConversationPricingRows(conversationId: String): List<ModelTokenStats> =
    getConversationTokenStatsByModelRaw(SimpleSQLiteQuery(CONVERSATION_PRICING_SQL, arrayOf(conversationId)))

suspend fun MessageNodeDAO.getConversationTokenStatsByModel(conversationId: String): List<ModelTokenStats> =
    getConversationTokenStatsByModelRaw(
        SimpleSQLiteQuery(CONVERSATION_TOKEN_STATS_BY_MODEL_SQL, arrayOf(conversationId))
    )

suspend fun MessageNodeDAO.getConversationTokenStats(conversationId: String): ConversationTokenStats =
    getConversationTokenStatsRaw(
        SimpleSQLiteQuery(CONVERSATION_TOKEN_STATS_SQL, arrayOf(conversationId))
    )

// 按用户消息的 createdAt 字段（LocalDateTime ISO 字符串前10位即日期）统计每日消息数
suspend fun MessageNodeDAO.getMessageCountPerDay(startDate: String): List<MessageDayCount> =
    getMessageCountPerDayRaw(
        SimpleSQLiteQuery(
            "SELECT substr(json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '$.createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS count " +
                "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j " +
                "WHERE json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '$.role') = 'user' " +
                "AND json_extract(CASE WHEN j.type = 'object' THEN j.value ELSE '{}' END, '$.createdAt') >= ? " +
                "GROUP BY day",
            arrayOf(startDate)
        )
    )
