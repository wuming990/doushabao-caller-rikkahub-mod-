package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.agent.model.AgentModelUsage
import me.rerere.rikkahub.agent.model.AgentThreadUsage
import me.rerere.rikkahub.ui.components.ai.ModelPrice
import org.junit.Assert.*
import org.junit.Test

class V1042PanelTest {
    // Exercise the actual card grouping, including search text and click target, not a copy of the rules.
    private fun cards(vararg messages: UIMessage): List<*> {
        val fn = Class.forName("me.rerere.rikkahub.ui.pages.chat.ChatListPreviewKt").getDeclaredMethod("toPreviewRounds", List::class.java)
        fn.isAccessible = true
        return fn.invoke(null, messages.map { MessageNode.of(it) }) as List<*>
    }
    private fun field(card: Any?, name: String): Any? = card!!.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(card)
    private val old = UIMessage.user(CodexCompaction.withSummaryPrefix("关键摘要"))
    private val reply = UIMessage.user("后续回复").copy(role = MessageRole.ASSISTANT)
    @Test fun oldSmartSummaryGetsOwnSearchableJumpCard() {
        val rows = cards(UIMessage.user("保留的原话"), old, reply)
        assertEquals(3, rows.size); assertEquals(true, field(rows[1], "checkpoint")); assertEquals("关键摘要", field(rows[1], "userText")); assertEquals(1, field(rows[1], "firstIndex")); assertEquals(2, field(rows[2], "firstIndex"))
    }
    @Test fun newSmartMarkerSurvivesSaveAndDoesNotCutHistory() {
        val marked = UIMessage.user("本次生成的摘要").copy(isSmartCompressionSummary = true)
        val json = kotlinx.serialization.json.Json
        val reloaded = json.decodeFromString(UIMessage.serializer(), json.encodeToString(UIMessage.serializer(), marked))
        assertFalse(reloaded.isContextCheckpoint)
        assertEquals(true, field(cards(reloaded, reply).first(), "checkpoint"))
        val history = listOf(UIMessage.user("保留的原话"), reloaded, reply)
        assertEquals(history, history.limitContext(0))
    }
    @Test fun ordinaryQuotationAndAssistantAndClassicStayDistinct() {
        assertEquals(false, field(cards(UIMessage.user("引用：" + old.toText())).single(), "checkpoint"))
        assertEquals(false, field(cards(old.copy(parts = old.parts + me.rerere.ai.ui.UIMessagePart.Text("另一段"))).single(), "checkpoint"))
        assertEquals(false, field(cards(old.copy(parts = old.parts + me.rerere.ai.ui.UIMessagePart.Image(url = "file:///fixture.png"))).single(), "checkpoint"))
        assertEquals(false, field(cards(old.copy(role=MessageRole.ASSISTANT)).single(), "checkpoint"))
        assertEquals(false, field(cards(UIMessage.user("[Context checkpoint] 我自己写的")).single(), "checkpoint"))
        assertEquals(true, field(cards(UIMessage.user("经典").copy(isContextCheckpoint=true)).single(), "checkpoint"))
    }
    private fun usage(model: String, input: Long, output: Long, requests: Int) = AgentThreadUsage(promptTokens=input,completionTokens=output,attempts=1,requests=requests,byModel=listOf(AgentModelUsage(modelId=model,promptTokens=input,completionTokens=output,requests=requests,attempts=1)))
    @Test fun totalUsesUnroundedCostsAndBothModelPrices() {
        val a=usage("a",300,20,1); val b=usage("b",500,40,2)
        val text=agentTotalsHeader(listOf(a,b)) { if(it=="a") ModelPrice(perRequest=0.06461) else ModelPrice(perRequest=0.09263) }.orEmpty()
        assertTrue(text,text.contains("860")); assertTrue(text,text.contains("0.2499"))
    }
    @Test fun unknownPricesNotPassedOffAsFree() {
        val a=usage("a",300,20,1); val b=usage("b",500,40,2)
        assertNull(agentTotalsHeader(emptyList(),null)); assertTrue(agentTotalsHeader(listOf(a),null).orEmpty().contains("—")); assertTrue(agentTotalsHeader(listOf(a)) { null }.orEmpty().contains("—")); assertTrue(agentTotalsHeader(listOf(a,b)) { if(it=="a") ModelPrice(perRequest=1.0) else null }.orEmpty().contains("部分未计"))
    }
}
