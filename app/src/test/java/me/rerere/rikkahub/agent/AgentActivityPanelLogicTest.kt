package me.rerere.rikkahub.agent

import me.rerere.rikkahub.agent.model.AgentEvent
import me.rerere.rikkahub.agent.model.AgentThread
import me.rerere.rikkahub.agent.model.AgentThreadStatus
import me.rerere.rikkahub.ui.pages.chat.agentErrorDetails
import me.rerere.rikkahub.ui.pages.chat.agentStatusText
import me.rerere.rikkahub.ui.pages.chat.closableAgentThreadIds
import me.rerere.rikkahub.ui.pages.chat.visibleAgentThreads
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * v220 门禁：「代理活动」面板必须有关闭渠道。
 *
 * 用户实际反馈：代理线程堆积后面板点开根本关不上，没有关闭入口。
 * 修复语义：
 * - CLOSED 线程不再出现在面板上（记录仍保留在 AgentDatabase 中）；
 * - 「清空已结束」只关闭终态线程，运行中的绝不受影响；
 * - 全部线程都被关闭后面板整体消失。
 */
class AgentActivityPanelLogicTest {

    private fun thread(id: String, status: AgentThreadStatus, error: String? = null) = AgentThread(
        id = id,
        conversationId = "conv-1",
        task = "任务 $id",
        status = status,
        error = error,
        createdAt = Instant.now(),
    )

    @Test
    fun `已关闭的线程不再显示在面板上`() {
        val threads = listOf(
            thread("a", AgentThreadStatus.RUNNING),
            thread("b", AgentThreadStatus.CLOSED),
            thread("c", AgentThreadStatus.SUCCEEDED),
        )

        assertEquals(listOf("a", "c"), visibleAgentThreads(threads).map { it.id })
    }

    @Test
    fun `全部关闭后面板没有任何可显示内容`() {
        val threads = listOf(
            thread("a", AgentThreadStatus.CLOSED),
            thread("b", AgentThreadStatus.CLOSED),
        )

        assertTrue(visibleAgentThreads(threads).isEmpty())
    }

    @Test
    fun `清空已结束只挑终态线程且跳过已关闭的`() {
        val threads = listOf(
            thread("queued", AgentThreadStatus.QUEUED),
            thread("running", AgentThreadStatus.RUNNING),
            thread("succeeded", AgentThreadStatus.SUCCEEDED),
            thread("failed", AgentThreadStatus.FAILED),
            thread("stopped", AgentThreadStatus.STOPPED),
            thread("interrupted", AgentThreadStatus.INTERRUPTED),
            thread("closed", AgentThreadStatus.CLOSED),
        )

        assertEquals(
            listOf("succeeded", "failed", "stopped", "interrupted"),
            closableAgentThreadIds(threads),
        )
    }

    @Test
    fun `运行中的线程永远不会被清空已结束波及`() {
        val threads = listOf(
            thread("running", AgentThreadStatus.RUNNING),
            thread("queued", AgentThreadStatus.QUEUED),
            thread("waiting", AgentThreadStatus.WAITING_APPROVAL),
        )

        assertTrue(closableAgentThreadIds(threads).isEmpty())
    }

    @Test
    fun `失败线程外层只提示点开查看原因`() {
        val text = agentStatusText(thread("f", AgentThreadStatus.FAILED, error = "接口返回网页"))

        assertTrue(text.contains("失败"))
        assertTrue(text.contains("点开"))
        assertTrue(!text.contains("接口返回网页"))
    }

    @Test
    fun `详情错误保留当前错误和每次失败事件并去重`() {
        val now = Instant.now()
        val events = listOf(
            AgentEvent(threadId = "f", type = "FAILED", detail = "[RECOVERABLE] 接口返回网页", createdAt = now),
            AgentEvent(threadId = "f", type = "AUTO_RETRY_FAILED", detail = "第1次自动重试仍失败：接口返回网页", createdAt = now.plusSeconds(1)),
            AgentEvent(threadId = "f", type = "TOOL_RESULT", detail = "正常结果", createdAt = now.plusSeconds(2)),
            AgentEvent(threadId = "f", type = "FAILED", detail = "[RECOVERABLE] 接口返回网页", createdAt = now.plusSeconds(3)),
        )
        val details = agentErrorDetails(thread("f", AgentThreadStatus.FAILED, error = "接口返回网页"), events)

        // 「重复原因移到最新」：再次出现的 FAILED 排在重试那条之后，详情页默认取末尾即最近一次。
        assertEquals(2, details.size)
        assertTrue(details[0], details[0].contains("第1次自动重试"))
        assertTrue(details[1], details[1].contains("[RECOVERABLE]"))
        // thread.error 与某条事件原因相同时，不再重复列一份「当前错误」。
        assertTrue(details.none { it.contains("当前错误") })
    }

    @Test
    fun `模型超时和重试原因在成功后仍可查到`() {
        val t = thread("f", AgentThreadStatus.SUCCEEDED)
        val now = Instant.now()
        val rows = listOf(
            AgentEvent(threadId = t.id, type = "MODEL_RETRY", detail = "HTTP 429，正在重试", createdAt = now.plusSeconds(1)),
            AgentEvent(threadId = t.id, type = "TIMEOUT", detail = "工具连续5分钟无结果", createdAt = now),
            AgentEvent(threadId = "other", type = "FAILED", detail = "其他代理", createdAt = now),
            AgentEvent(threadId = t.id, type = "STOPPED", detail = "用户主动停止", createdAt = now),
        )
        assertEquals(listOf("工具连续5分钟无结果", "HTTP 429，正在重试"), agentErrorDetails(t, rows))
    }

    @Test
    fun `自动重试与换候选模型的原因也能在详情里查到`() {
        val t = thread("f", AgentThreadStatus.FAILED)
        val now = Instant.now()
        val rows = listOf(
            AgentEvent(threadId = t.id, type = "AUTO_RETRY", detail = "上游错误（RECOVERABLE），5 秒后自动续跑（第 1/2 次）", createdAt = now),
            AgentEvent(threadId = t.id, type = "MODEL_ROTATE", detail = "续跑次数用完，自动换下一个候选模型", createdAt = now.plusSeconds(1)),
            AgentEvent(threadId = t.id, type = "AUTO_CONTINUE", detail = "话没说完，3 秒后自动从断点接着写", createdAt = now.plusSeconds(2)),
        )
        val details = agentErrorDetails(t, rows)
        assertEquals(3, details.size)
        assertTrue(details[0], details[0].contains("5 秒后自动续跑"))
        assertTrue(details[1], details[1].contains("自动换下一个候选模型"))
        assertTrue(details[2], details[2].contains("从断点接着写"))
    }

    @Test
    fun `只有落库的当前错误时仍然显示它`() {
        val details = agentErrorDetails(thread("f", AgentThreadStatus.FAILED, error = "接口返回网页"), emptyList())
        assertEquals(listOf("当前错误：接口返回网页"), details)
    }

    @Test
    fun `同一失败原因再次发生时详情页默认展示最近那次`() {
        val now = Instant.now()
        val rows = listOf(
            AgentEvent(threadId = "f", type = "FAILED", detail = "接口限流", createdAt = now),
            AgentEvent(threadId = "f", type = "FAILED", detail = "工具执行失败", createdAt = now.plusSeconds(1)),
            AgentEvent(threadId = "f", type = "FAILED", detail = "接口限流", createdAt = now.plusSeconds(2)),
        )
        val details = agentErrorDetails(thread("f", AgentThreadStatus.FAILED, error = "接口限流"), rows)

        assertEquals(listOf("工具执行失败", "接口限流"), details)
    }

    @Test
    fun `每个状态都有可读文案不会露出枚举名`() {
        AgentThreadStatus.entries.forEach { status ->
            val text = agentStatusText(thread("x", status))
            assertTrue("状态 $status 缺少中文文案", text.isNotBlank())
            assertTrue("状态 $status 直接暴露了枚举名: $text", !text.contains(status.name))
        }
    }
}
