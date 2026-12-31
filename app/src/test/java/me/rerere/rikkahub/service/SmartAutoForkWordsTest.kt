package me.rerere.rikkahub.service

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.agent.expandNotices
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class SmartAutoForkWordsTest {
    private fun chat(vararg messages: UIMessage) = Conversation(
        assistantId = Uuid.random(), messageNodes = messages.map { it.toMessageNode() },
    )

    private fun summary(text: String) = UIMessage.user(CodexCompaction.withSummaryPrefix(text))
        .copy(isSmartCompressionSummary = true)

    private fun Conversation.append(message: UIMessage) = copy(messageNodes = messageNodes + message.toMessageNode())
    private fun Conversation.classic(text: String) = insertContextCheckpoint(messageNodes.last().id, text)!!

    private val longText = "开头\n" + "甲".repeat(18000) + "\n\n中段锚：不要改名\n  保留缩进\n" +
        "乙".repeat(18000) + "\n结尾"

    @Test fun selectedWordsSurviveAlternatingClassicAndSmartCheckpoints() {
        val versions = MessageNode(
            messages = listOf(UIMessage.user("未选初稿"), UIMessage.user("选中修订"), UIMessage.user("未选末稿")),
            selectIndex = 1,
        )
        val removed = UIMessage.user("已删除的条件")
        val original = Conversation(assistantId = Uuid.random(), messageNodes = listOf(versions))
            .append(removed).append(UIMessage.assistant("旧方案"))
        val selected = original.classic("经典一" + classicVerbatimUserAppendix(original.currentMessages))
            .deleteMessage(removed.id)!!.append(UIMessage.user("预算五千"))
            .withSmartCard(summary("智能一")).append(UIMessage.user("不要上传"))
            .classic("经典二").append(UIMessage.user("保留原件"))
            .withSmartCard(summary("智能二")).append(UIMessage.user("现在开始"))
        val before = JsonInstant.encodeToString(selected)
        val result = selected.autoSmartForkResult(summary("交接"))
        val messages = result.map { it.messages.single() }
        assertEquals(listOf("选中修订", "预算五千", "不要上传", "保留原件", "现在开始", CodexCompaction.withSummaryPrefix("交接")),
            messages.map { it.toText() })
        assertEquals(messages.last(), messages.single { it.isSmartCompressionSummary })
        assertTrue(messages.all { it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isSynthetic })
        val sourceIds = selected.messageNodes.flatMap { it.messages }.map { it.id }.toSet()
        assertTrue(messages.none { it.id in sourceIds })
        assertEquals(before, JsonInstant.encodeToString(selected))
    }

    @Test fun onlyRealTextPartsSurviveAndATypedMissingLabelIsStillSpeech() {
        val missing = UIMessagePart.Text("[原附件已缺失]", buildJsonObject {
            put(CodexCompaction.MISSING_FORK_FILE, JsonPrimitive(true))
        })
        val notice = UIMessagePart.Notice("后台任务", "完成通知")
        val tool = UIMessagePart.Tool("id", "read", "{}", listOf(UIMessagePart.Text("工具结果")))
        val reply = UIMessage.assistant("旧回答").copy(parts = listOf(
            UIMessagePart.Text("旧回答"), UIMessagePart.Reasoning("旧推理"), tool, notice, UIMessagePart.Text("尾声"),
        ))
        val synthetic = listOf(reply).expandNotices().single { it.role == MessageRole.USER }
        assertTrue(synthetic.isSynthetic)
        val image = UIMessagePart.Image("file:///old.png")
        fun user(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.USER, parts = parts.toList())
        val source = chat(
            classicForkResult("经典分支旧摘要", emptyList(), false).single().currentMessage,
            summary("上次另开摘要"), UIMessage.user("编辑过的摘要").copy(isSmartCompressionSummary = true),
            UIMessage.user(CodexCompaction.withSummaryPrefix("无标记旧摘要")), UIMessage.user("[Context checkpoint] legacy"),
            reply, synthetic, user(notice), user(tool), user(image), user(missing), UIMessage.user("   "),
            user(UIMessagePart.Text("附件前"), missing, UIMessagePart.Text("附件后"), image),
            UIMessage.user("[原附件已缺失]"),
        )
        val result = source.autoSmartForkResult(summary("新摘要")).map { it.messages.single() }
        assertEquals(listOf("附件前\n\n附件后", "[原附件已缺失]", CodexCompaction.withSummaryPrefix("新摘要")),
            result.map { (it.parts.single() as UIMessagePart.Text).text })
    }

    @Test fun oversizedMultilineTextAndIdenticalShortTurnsAreNeverTruncatedOrDeduplicated() {
        val source = chat(UIMessage.user("最早决定"), UIMessage.user("好"), UIMessage.user(longText),
            UIMessage.user("好"), UIMessage.user("好")).withSmartCard(summary("旧卡片"))
        val messages = source.autoSmartForkResult(summary("新卡片")).map { it.currentMessage }
        assertEquals(6, messages.size)
        assertEquals(6, messages.map { it.id }.toSet().size)
        assertTrue(messages[2].toText().contains("中段锚：不要改名\n  保留缩进"))
        assertEquals(listOf("最早决定", "好", longText, "好", "好", CodexCompaction.withSummaryPrefix("新卡片")),
            messages.map { it.toText() })
    }

    @Test fun firstRequestAndNextForkKeepTheWholePrefixAfterRestoreEvenWithLimitOne() = runBlocking {
        suspend fun fork(source: Conversation, note: String, input: String): Conversation {
            val draft = source.copy(id = Uuid.random())
            val saved = mutableListOf<Conversation>()
            stageReplyFork(draft, { true }, { confirm ->
                check(confirm())
                draft.autoSmartForkResult(summary(note))
            }) { saved.add(it.withFirstForkInput(listOf(UIMessagePart.Text(input)))) }
            return JsonInstant.decodeFromString<Conversation>(JsonInstant.encodeToString(saved.single()))
        }
        fun Conversation.request() = currentMessages.forSmartRequest().limitedWithSummary(1).map { it.toText() }
        val source = chat(UIMessage.user("第一条")).classic("旧边界").append(UIMessage.user(longText))
            .withSmartCard(summary("旧摘要"))
        val first = fork(source, "第一次摘要", "第一次输入")
        assertEquals(listOf("第一条", longText, CodexCompaction.withSummaryPrefix("第一次摘要"), "第一次输入"), first.request())
        val next = fork(first.append(UIMessage.assistant("第一次回答")), "第二次摘要", "第二次输入")
        val expected = listOf("第一条", longText, "第一次输入", CodexCompaction.withSummaryPrefix("第二次摘要"), "第二次输入")
        assertEquals(expected, next.currentMessages.map { it.toText() })
        assertEquals(expected, next.request())
    }

    @Test fun manualFullAndCheckpointOnlyForksStillRespectTheirChosenRanges() {
        val source = chat(UIMessage.user("边界之前"), UIMessage.assistant("原回答"))
            .classic("经典边界").append(UIMessage.user("边界之后"))
            .withSmartCard(summary("手动分支起点")).append(UIMessage.user("末条"))
        val end = source.messageNodes.lastIndex
        assertEquals(source.messageNodes, source.forkSlice(end, false))
        val slice = source.forkSlice(end, true).map { it.currentMessage }
        assertEquals(listOf("边界之后", CodexCompaction.withSummaryPrefix("手动分支起点"), "末条"), slice.map { it.toText() })
        assertTrue(slice[1].isSmartCard())
    }

    @Test fun classicForkStillFollowsTheProtectionSwitch() {
        val source = chat(UIMessage.user("边界之前")).classic("旧摘要").append(UIMessage.user(longText))
        val plain = classicForkResult("经典摘要", source.currentMessages, false).single().currentMessage
        assertEquals("经典摘要", plain.toText())
        assertTrue(plain.isForkSummary())
        assertEquals(listOf("边界之前", longText, "经典摘要"),
            classicForkResult("经典摘要", source.currentMessages, true).map { it.currentMessage.toText() })
    }

    @Test fun inPlaceSmartCardStillUsesTheOriginalTwentyThousandTokenBudget() {
        val source = chat(UIMessage.user("更早原话"), UIMessage.user("x".repeat(120000)))
        val compact = source.withSmartCard(summary("原地"))
        val bounded = "x".repeat(40000) + "…10000 tokens truncated…" + "x".repeat(40000)
        assertEquals(source.messageNodes, compact.messageNodes.dropLast(1))
        assertEquals(listOf(bounded), source.currentMessages.smartUserWords())
        assertEquals(listOf(bounded, CodexCompaction.withSummaryPrefix("原地")), smartCompressionHistory(compact).map { it.toText() })
    }

    @Test fun leadingCodeIndentationAndFinalNewlineSurviveAutoTransfer() {
        val words = "    line 1\n        line 2\n"
        val mixed = UIMessage.user(words).copy(parts = listOf(UIMessagePart.Image("file:///before.png"),
            UIMessagePart.Text(words), UIMessagePart.Audio("file:///after.wav")))
        val target = chat(mixed, UIMessage.user(words)).autoSmartForkResult(summary("ok"))
        assertEquals(listOf(words, words), target.dropLast(1).map { it.currentMessage.toText() })
    }

    @Test fun failedSummaryOrChangedSelectionCannotSaveAFork() = runBlocking {
        val source = chat(UIMessage.user("原话")).withSmartCard(summary("旧卡片"))
        val draft = source.copy(id = Uuid.random())
        val saved = mutableListOf<Conversation>()
        val failure = IllegalStateException("摘要失败")
        val failed = runCatching { stageReplyFork(draft, { true }, { throw failure }) { saved.add(it) } }
        assertSame(failure, failed.exceptionOrNull())
        var live = source
        val stale = runCatching {
            stageReplyFork(draft, { live.sameBriefSelection(source) }, { confirm ->
                check(confirm())
                val result = draft.autoSmartForkResult(summary("过期摘要"))
                live = source.upsertMessage(source.messageNodes.first().id, UIMessage.user("修改后的原话"))
                result
            }) { saved.add(it) }
        }
        assertEquals("修改后的原话", live.currentMessages.first().toText())
        assertTrue(stale.exceptionOrNull() is IllegalStateException)
        assertTrue(saved.isEmpty())
    }

    @Test fun editingACopiedSmartSummaryKeepsItsIdentityWithoutOverwritingOldVersion() {
        val old = summary("old")
        val c = chat(UIMessage.user("first"),old,UIMessage.user("last"))
        val edited = c.copy(messageNodes=editMessageNodes(c.messageNodes,old.id,listOf(UIMessagePart.Text("correction")))!!)
        assertEquals(old, edited.messageNodes[1].messages.first())
        assertEquals(2,edited.messageNodes[1].messages.size)
        assertTrue(edited.currentMessages[1].isSmartCompressionSummary)
        assertEquals(listOf("first","correction","last"),edited.currentMessages.limitedWithSummary(1).map {it.toText()})
        val output = edited.autoSmartForkResult(summary("next"))
        assertEquals(listOf("first","last"),output.dropLast(1).map {it.currentMessage.toText()})
    }

    @Test fun aNonSelectedImportedSummaryDoesNotSilenceAnExistingUserTurn() {
        val real=UIMessage.user("keep this")
        val c=Conversation(assistantId=Uuid.random(),messageNodes=listOf(MessageNode(messages=listOf(real,summary("unused")),selectIndex=0)))
        assertEquals(listOf("keep this"),c.autoSmartForkResult(summary("new")).dropLast(1).map{it.currentMessage.toText()})
    }
    @Test fun aLegacyEditedSmartSummaryDoesNotReappearAsUserSpeech() {
        val legacy=MessageNode(messages=listOf(summary("old"),UIMessage.user("edited summary")),selectIndex=1)
        val c=Conversation(assistantId=Uuid.random(),messageNodes=listOf(legacy,UIMessage.user("not a summary").toMessageNode()))
        assertEquals(listOf("not a summary"),c.autoSmartForkResult(summary("new")).dropLast(1).map{it.currentMessage.toText()})
    }
}
