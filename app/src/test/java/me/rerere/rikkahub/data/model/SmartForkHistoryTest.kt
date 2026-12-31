package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkahub.service.forSmartRequest
import me.rerere.rikkahub.service.isSmartCard
import me.rerere.rikkahub.service.withSmartCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class SmartForkHistoryTest {
    private val file = "file:///data/upload/old.png"
    private val question = UIMessage.user("预算 5000").copy(
        parts = listOf(UIMessagePart.Text("预算 5000"), UIMessagePart.Image(file)),
    )
    private val answer = UIMessage.assistant("old answer")
    private val root = Conversation.ofId(
        Uuid.random(), messages = listOf(question.toMessageNode(), answer.toMessageNode()),
    )
    private val classic = UIMessage.user("classic").copy(isContextCheckpoint = true)

    private fun Conversation.append(message: UIMessage) = copy(messageNodes = messageNodes + message.toMessageNode())
    private fun Conversation.card(text: String) = withSmartCard(UIMessage.user(text))
    private fun Conversation.request() = currentMessages.forSmartRequest().limitContext(0)
    private fun Conversation.texts() = currentMessages.map { it.toText() }

    // 先取分支点（含）当时的真实请求作对照，再追加后续消息和卡片，不能用整段会话算期望值。
    private fun Conversation.checkFork(target: UIMessage = currentMessages.last()): Conversation {
        val expected = request()
        val source = append(UIMessage.user("later")).card("future summary")
        val fork = source.fork(target.id, emptySet(), fromLastCheckpoint = true) {
            error("Unexpected attachment copy: $it")
        }!!
        val actual = fork.request()
        assertEquals(expected.map { it.role }, actual.map { it.role })
        expected.zip(actual).forEach { (before, after) -> assertEquals(before.toText(), after.toText()) }
        return fork
    }

    @Test
    fun `smart fork keeps only quoted text before the card and all answer versions after it`() {
        val first = UIMessage.assistant("first")
        val second = UIMessage.assistant("selected")
        val versions = MessageNode(messages = listOf(first, second), selectIndex = 1)
        val prefix = root.append(UIMessage.user("不要红色")).card("summary").append(UIMessage.user("next"))
        val fork = prefix.copy(messageNodes = prefix.messageNodes + versions).checkFork(first)

        assertEquals(listOf("预算 5000", "不要红色", "summary", "next", "selected"), fork.texts())
        assertTrue(fork.currentMessages[2].isSmartCard())
        assertTrue(fork.messageNodes.flatMap { it.messages }.all { m -> m.parts.all { it is UIMessagePart.Text } })
        assertEquals(versions.messages, fork.messageNodes.last().messages)
        assertEquals(1, fork.messageNodes.last().selectIndex)
    }

    @Test
    fun `fork at second smart card keeps each real turn once and only the latest card`() {
        val fork = root.card("one").append(UIMessage.user("again")).append(UIMessage.assistant("old reply"))
            .card("two").checkFork()

        assertEquals(listOf("预算 5000", "again", "two"), fork.texts())
        assertTrue(fork.currentMessages.last().isSmartCard())
    }

    @Test
    fun `smart fork cannot quote across a classic checkpoint`() {
        val fork = root.card("obsolete").append(classic).append(UIMessage.user("fresh"))
            .card("current").append(UIMessage.user("continue")).checkFork()

        assertEquals(listOf("fresh", "current", "continue"), fork.texts())
    }

    @Test
    fun `one oversized turn retains exactly the original truncation after forking`() {
        val text = "start" + "x".repeat(120_000) + "end"
        val prefix = Conversation.ofId(Uuid.random(), messages = listOf(UIMessage.user(text).toMessageNode()))
            .card("summary")
        val quote = prefix.request().first().toText()
        assertTrue(quote.startsWith("start") && quote.endsWith("end") && quote.length < text.length)
        prefix.checkFork()
    }

    @Test
    fun `full fork still copies the archive and its attachment`() {
        val prefix = root.card("summary").append(UIMessage.user("next"))
        val fork = prefix.fork(prefix.currentMessages.last().id, emptySet(), fromLastCheckpoint = false) { "$it.copy" }!!

        assertEquals(prefix.texts(), fork.texts())
        assertEquals("$file.copy", (fork.currentMessages.first().parts.last() as UIMessagePart.Image).url)
        assertTrue(fork.currentMessages[2].isSmartCard())
    }

    @Test
    fun `target before the first smart card keeps the original history`() {
        val source = root.card("later")
        val fork = source.fork(answer.id, emptySet(), fromLastCheckpoint = true) { it }!!

        assertEquals(root.currentMessages, fork.currentMessages)
    }

    @Test
    fun `later classic checkpoint still starts the fork without smart quotes`() {
        val next = UIMessage.user("next")
        val fork = root.card("obsolete").append(classic).append(next).checkFork()

        assertEquals(listOf(classic, next), fork.currentMessages)
    }
}
