package me.rerere.rikkahub.ui.pages.chat

import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.service.createBrief
import org.junit.Assert.*
import org.junit.Test

class ChatExportContentTest {
    private val photo = UIMessagePart.Image("data:image/png;base64,YWJj")
    private val query = UIMessage.user("先前的提问")
    private val tool = UIMessagePart.Tool(
        "call-001", "search_web", """{"query":"query-marker"}""",
        listOf(UIMessagePart.Text("result-marker" + "x".repeat(130000)), photo)
    )
    private val answer = UIMessage.assistant("正文").let {
        it.copy(parts = listOf(UIMessagePart.Text("先说"), UIMessagePart.Reasoning("thought-marker"),
            tool, UIMessagePart.Text("最后的代码")), finishedAt = it.createdAt, finishReason = "stop")
    }
    private val local = answer.copy(replyBrief = answer.createBrief("我的补充"))
    private val ai = answer.copy(replyBrief = answer.createBrief("决定用乙方案", replaceBody = true, modelName = "mock"))
    private val body = ExportOptions(content = ChatExportContent.BodyOnly)
    private val full = ExportOptions(content = ChatExportContent.Original)
    private fun render(vararg messages: UIMessage, options: ExportOptions = ExportOptions()): String {
        val chat = Conversation(assistantId = Uuid.random(), title = "不在选择里的标题",
            messageNodes = (listOf(query) + messages + UIMessage.user("之后的提问")).map { it.toMessageNode() })
        return buildMarkdownExport(chat, messages.toList(), options)
    }
    private fun assertAbsent(actual: String, vararg markers: String) = markers.forEach {
        assertFalse("unexpected marker: $it", actual.contains(it))
    }

    @Test fun defaultUsesLocalBriefEvenOnLastSelectedReply() {
        val text = render(query, local)
        assertTrue(text.contains("先前的提问") && text.contains("我的补充") && text.contains("最后的代码"))
        assertAbsent(text, "result-marker", "thought-marker", "data:image", "query-marker", "之后的提问")
        assertTrue(text.length < 1000)
    }

    @Test fun defaultRespectsAiReplacingTheWholeBody() {
        val text = render(ai)
        assertTrue(text.contains("决定用乙方案"))
        assertAbsent(text, "先说", "最后的代码", "result-marker", "thought-marker", "data:image", "先前的提问")
    }

    @Test fun noteIsNotAppendedTwice() {
        val text = render(answer.copy(replyBrief = answer.createBrief("工具小结", modelName = "mock")))
        assertTrue(text.contains("先说") && text.contains("最后的代码"))
        assertEquals(1, Regex("工具小结").findAll(text).count())
    }

    @Test fun automaticBriefAlsoTakesEffect() {
        val text = render(answer.copy(replyBrief = answer.createBrief(automatic = true)))
        assertTrue(text.contains("最后的代码"))
        assertAbsent(text, "result-marker", "data:image")
    }

    @Test fun uncompressedMessageInSameSelectionIsIntact() {
        val text = render(ai, UIMessage.user("第二问"), answer)
        assertTrue(text.indexOf("第二问") > text.indexOf("决定用乙方案"))
        assertEquals(1, Regex("result-marker").findAll(text).count())
        assertTrue(text.contains("data:image/png;base64,YWJj"))
    }

    @Test fun originalRetainsToolsImagesReasoningAndOldBody() {
        val text = render(ai, options = full)
        for (value in listOf("call-001", "query-marker", "result-marker", "thought-marker", "最后的代码", "data:image/png;base64,YWJj")) {
            assertTrue(value, text.contains(value))
        }
        assertAbsent(text, "决定用乙方案", "先前的提问", "之后的提问")
    }

    @Test fun restoredReplyExportsItsOriginalAgain() {
        val restored = ai.copy(replyBrief = ai.replyBrief!!.copy(enabled = false))
        val text = render(restored)
        assertTrue(text.contains("result-marker"))
        assertAbsent(text, "决定用乙方案")
    }

    @Test fun editedReplyDoesNotInheritAnOutdatedSummary() {
        val text = render(ai.copy(parts = listOf(UIMessagePart.Text("改写后"))))
        assertTrue(text.contains("改写后"))
        assertAbsent(text, "决定用乙方案")
    }

    @Test fun currentBranchOnlyWithoutMutatingOtherVersions() {
        val node = MessageNode(messages = listOf(answer, ai), selectIndex = 1)
        val selected = listOf(node.currentMessage)
        val projected = selected.messagesForExport(ChatExportContent.Current).single()
        assertTrue(projected.toText().contains("决定用乙方案"))
        assertTrue(projected.getTools().isEmpty())
        assertSame(tool, node.currentMessage.getTools().single())
        assertSame(ai, selected.messagesForExport(ChatExportContent.Original).single())
        assertSame(answer, node.messages.first())
    }

    @Test fun defaultKeepsDirectAttachmentsButNotToolScreenshots() {
        val direct = UIMessagePart.Image("data:image/jpeg;base64,eHl6")
        val original = answer.copy(parts = answer.parts + direct)
        val text = render(original.copy(replyBrief = original.createBrief()))
        assertTrue(text.contains("data:image/jpeg;base64,eHl6"))
        assertAbsent(text, "YWJj", "result-marker")
    }

    @Test fun compactedQuestionAndAnswerStillAvailable() {
        val ask = UIMessagePart.Tool("ask1", "ask_user", "选甲还是乙", listOf(UIMessagePart.Text("duplicate")),
            ToolApprovalState.Answered("选乙"))
        val raw = answer.copy(parts = answer.parts + ask)
        val text = render(raw.copy(replyBrief = raw.createBrief("结论", replaceBody = true)))
        assertTrue(text.contains("选甲还是乙") && text.contains("选乙") && text.contains("结论"))
        assertAbsent(text, "duplicate", "result-marker")
    }

    @Test fun pureBodyIsOnlyTheVisibleUserAndAssistantText() {
        val mixed = query.copy(parts = query.parts + listOf(photo, UIMessagePart.Notice("系统", "通知内容"),
            UIMessagePart.Document("file:///do-not-open", "原文件", "text/plain")))
        val text = render(mixed, local, options = body)
        assertTrue(text.contains("先前的提问") && text.indexOf("先说") < text.indexOf("最后的代码") && text.contains("先说"))
        assertAbsent(text, "thought-marker", "query-marker", "result-marker", "call-001", "原文件", "通知内容",
            "我的补充", "历史调用", "data:image", "不在选择里的标题")
    }

    @Test fun bodyOnlyShowsActualStatementNotAnAddedToolSummary() {
        val text = render(ai, options = body)
        assertTrue(text.contains("最后的代码"))
        assertAbsent(text, "决定用乙方案", "result-marker", "search_web", "历史调用")
    }

    @Test fun noEmptyPlaceholderOrAccidentalOriginalWhenBodyIsEmpty() {
        val none = listOf(answer.copy(parts = listOf(tool, photo)), UIMessage.user("   "),
            query.copy(role = MessageRole.SYSTEM), query.copy(role = MessageRole.TOOL))
        assertTrue(none.messagesForExport(ChatExportContent.BodyOnly).isEmpty())
        assertTrue(render(*none.toTypedArray(), options = body).isEmpty())
    }

    @Test fun bodyExcludesMediaInHtmlAndMarkdownButKeepsTextLinks() {
        val source = "甲 ![图](https://example.test/a(b).png) 乙 <img src=\"file:///photo\" /> 丙 [资料](https://example.test/doc)"
        val text = render(UIMessage.user(source), options = body)
        assertAbsent(text, "![图]", "a(b).png", "<img", "file:///photo")
        assertTrue(text.contains("甲") && text.contains("乙") && text.contains("丙 [资料](https://example.test/doc)"))
    }

    @Test fun bodyDoesNotStripCodeExamples() {
        val code = "示例：`![文字](test.png)`\n\n```html\n<img src=\"file:///demo\" />\n```\n\nif (a < b && b > c)"
        assertTrue(render(UIMessage.assistant(code), options = body).contains(code))
    }

    @Test fun inlineBase64AndToolPayloadNeverReappearInBody() {
        val photoInText = "开头 ![image](data:image/png;base64," + "ZWZm".repeat(65000) + ") 结尾"
        val text = render(UIMessage.assistant(photoInText), options = body)
        assertTrue(text.length < 300 && text.contains("开头") && text.contains("结尾"))
        assertAbsent(text, "data:image", "ZWZm")
    }

    @Test fun bodyKeepsLongUserContentWithoutTruncation() {
        val long = "甲乙😀".repeat(42000) + "最后不能丢"
        assertTrue(render(UIMessage.user(long), options = body).contains(long))
    }

    @Test fun bodyDoesNotTurnToolOutputsIntoTextBlocks() {
        val projected = listOf(query, local).messagesForExport(ChatExportContent.BodyOnly)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), projected.map { it.role })
        assertTrue(projected.flatMap { it.parts }.all { it is UIMessagePart.Text })
        assertEquals(listOf("先说", "最后的代码"), projected.last().parts.map { (it as UIMessagePart.Text).text })
    }

    @Test fun oldReasoningSwitchDoesNotBringToolsBackInBriefs() {
        val off = ExportOptions(includeReasoning = false)
        assertFalse(render(answer, options = off).contains("thought-marker"))
        assertTrue(render(answer, options = off).contains("result-marker"))
        assertAbsent(render(local, options = off), "result-marker", "thought-marker", "data:image")
    }

    @Test fun orderAndSelectedSubsetWinOverCheckpointAndUnselectedHistory() {
        val c = UIMessage.user("选中的摘要").copy(isContextCheckpoint = true)
        // v1087: the selected classic summary replaces the old text only in the current view.
        val archive = render(query, c, ai, options = full)
        assertTrue(archive.indexOf("先前的提问") >= 0 && archive.indexOf("选中的摘要") > archive.indexOf("先前的提问"))
        assertTrue(archive.indexOf("最后的代码") > archive.indexOf("选中的摘要"))
        val text = render(query, c, ai)
        assertAbsent(text, "先前的提问", "最后的代码")
        assertTrue(text.contains("经典压缩总结"))
        assertTrue(text.indexOf("决定用乙方案") > text.indexOf("选中的摘要"))
        assertAbsent(text, "之后的提问", "result-marker")
    }

    @Test fun imageOnlyReferenceDefinitionDoesNotBecomeAnEmptyBodyWithALeakedUrl() {
        val text = render(UIMessage.user("![图][p]\n\n[p]: https://example.test/private.png"), options = body)
        assertTrue(text.isEmpty())
    }

    @Test fun imageOnlyDefinitionBeforeTheMessageIsRemovedToo() {
        val text = render(UIMessage.user("[p]: data:image/svg+xml,%3Csvg%3E\n\n片头 ![图][P] 片尾"), options = body)
        assertTrue(text.contains("片头") && text.contains("片尾"))
        assertAbsent(text, "data:image", "%3Csvg", "[p]:", "![图]")
    }

    @Test fun keepReferenceSharedByAnOrdinaryLink() {
        val text = render(UIMessage.user("![图][p] [原文][P]\n\n[p]: https://example.test/path"), options = body)
        assertTrue(text.contains("[原文][P]") && text.contains("[p]: https://example.test/path"))
        assertAbsent(text, "![图]")
    }

    @Test fun shortImageReferencesAreNotExposed() {
        val text = render(UIMessage.user("说明 ![图][]\n\n[图]: https://example.test/image"), options = body)
        assertTrue(text.contains("说明"))
        assertAbsent(text, "https://example.test/image", "![图]", "[图]:")
    }

    @Test fun codeContainingImageDataIsStillCode() {
        val text = "`const icon='data:image/png;base64,YWJj'`\n\n```html\n<img src='data:image/png;base64,ZWZm'>\n```"
        val rendered = render(UIMessage.assistant(text + "\n\n![删掉这张](data:image/png;base64,dGVzdA==)"), options = body)
        assertTrue(rendered.contains(text))
        assertAbsent(rendered, "dGVzdA==", "删掉这张")
    }

    @Test fun hugeToolContentStillCompactOnDefaultExport() {
        val large = tool.copy(output = listOf(UIMessagePart.Text("x".repeat(9_123_000)), photo))
        val raw = answer.copy(parts = listOf(large, UIMessagePart.Text("最后一段")))
        val marked = raw.copy(replyBrief = raw.createBrief())
        val brief = render(marked)
        assertTrue(brief.length < 1000 && brief.contains("最后一段"))
        assertFalse(brief.contains("data:image"))
        assertTrue(render(marked, options = full).length > 9_123_000)
    }

    @Test fun hiddenThinkingAlsoStaysHiddenInsideToolResults() {
        val raw = answer.copy(parts = listOf(tool.copy(output = listOf(UIMessagePart.Reasoning("nested"), UIMessagePart.Text("result")))))
        assertTrue(render(raw, options = full).contains("nested"))
        val hidden = render(raw, options = full.copy(includeReasoning = false))
        assertTrue(hidden.contains("result"))
        assertFalse(hidden.contains("nested"))
    }

    @Test fun closingOldSheetNeverDeliversRawFileToNewSheet() = runBlocking {
        val oldScope = CoroutineScope(coroutineContext + Job())
        val started = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        val deliveries = mutableListOf<String>()
        val oldJob = oldScope.launchChatExport(
            generate = {
                started.complete(Unit)
                withContext(NonCancellable) { late.await() }
                File("raw.md")
            },
            onReady = { deliveries.add(it.name) },
            onError = { deliveries.add("error") },
        )
        started.await()
        oldScope.cancel()
        launchChatExport({ File("compact.md") }, { deliveries.add(it.name) }, { fail() }).join()
        late.complete(Unit)
        oldJob.join()
        assertEquals(listOf("compact.md"), deliveries)
    }

    @Test fun failedPreparationDoesNotDeliverAnotherFile() = runBlocking {
        var failure: String? = null
        var deliveries = 0
        launchChatExport({ error("no dialogue") }, { deliveries++ }, { failure = it.message }).join()
        assertEquals(0, deliveries)
        assertEquals("no dialogue", failure)
    }

    @Test fun sharedMediaDefinitionKeepsCaptionWithoutThePayload() {
        val original = "![图][p] [查看原图][p]\n\n[p]: data:image/png;base64," + "YWJj".repeat(280000)
        val value = render(UIMessage.user(original), options = body)
        assertTrue(value.contains("查看原图"))
        assertAbsent(value, "YWJj", "data:image", "[p]:")
        assertTrue(value.length < 150)
    }

    @Test fun sharedEscapedSvgDefinitionIsNotDialogue() {
        val original = "![图][p] [查看原图][p]\n\n[p]: data:image/svg+xml,%3Csvg%3E"
        val value = render(UIMessage.assistant(original), options = body)
        assertTrue(value.contains("查看原图"))
        assertAbsent(value, "%3Csvg", "data:image", "[p]:")
    }

    @Test fun orphanMediaDefinitionDoesNotBypassEmptyBodyCheck() {
        listOf("image/png", "audio/mpeg", "video/mp4").forEach { mime ->
            assertTrue(render(UIMessage.user("[p]: data:$mime;base64,YWJj"), options = body).isEmpty())
        }
    }

    @Test fun ordinaryCodeAndUnusedTextDefinitionRemainUnmodified() {
        val literal = "```md\n[p]: data:image/png;base64,YWJj\n```\n\n[other]: https://example.test/reference"
        val text = render(UIMessage.user(literal), options = body)
        assertTrue(text.contains(literal))
    }

    @Test fun inlineMediaLinkKeepsVisibleTextButNotEmbeddedSvg() {
        val original = "看看 [图的说明](data:image/svg+xml,%3Csvg%3E) 然后 [普通链接](https://example.test/)"
        val text = render(UIMessage.user(original), options = body)
        assertTrue(text.contains("图的说明") && text.contains("[普通链接](https://example.test/)"))
        assertAbsent(text, "data:image", "%3Csvg")
    }

    @Test fun svgWithCommasInThePathIsNotCutAtAComma() {
        val example = "[查看](data:image/svg+xml,%3Csvg%3E%3Cpath%20d=%22M0,0L9,9%22/%3E%3C/svg%3E)"
        val text = render(UIMessage.user("之前 $example 后面"), options = body)
        assertTrue(text.contains("之前 查看 后面"))
        assertAbsent(text, "data:image", "0L9", "%3E")
    }

    @Test fun longSvgCoordinatesNeverReachAnExport() {
        val src = "[查看](data:image/svg+xml,%3Csvg%3EM0," + "0L9,9;".repeat(85000) + "%3C/svg%3E) 结束"
        val text = render(UIMessage.user(src), options = body)
        assertTrue(text.length < 120 && text.contains("查看") && text.contains("结束"))
        assertAbsent(text, "0L9", "%3E", "data:image")
    }

    @Test fun linkedThumbnailAloneDoesNotProduceEmptyLink() {
        val img = "[![缩略图](thumb.png)](https://example.test/original.png)"
        assertTrue(render(UIMessage.user(img), options = body).isEmpty())
    }

    @Test fun linkedThumbnailWithCaptionKeepsNormalLinkAndCaption() {
        val img = "[查看![缩略图](thumb.png)](https://example.test/original.png)"
        val text = render(UIMessage.user(img), options = body)
        assertTrue(text.contains("[查看](https://example.test/original.png)"))
        assertAbsent(text, "thumb.png")
    }

    @Test fun referencedThumbnailAloneDoesNotLeaveTheOriginalLink() {
        val img = "[![缩略图][thumb]][big]\n\n[thumb]: thumb.png\n[big]: big.png"
        assertTrue(render(UIMessage.user(img), options = body).isEmpty())
    }

    @Test fun unrelatedLiteralAndMarkupAfterPayloadAreStillIntact() {
        val sample = "`a=data:image/png;base64,YWJj`"
        val s = "[查看](data:image/svg+xml,%3Csvg%3EM0,0L1,2%3C/svg%3E) $sample [正常](https://example.test)"
        val text = render(UIMessage.user(s), options = body)
        assertTrue(text.contains(sample) && text.contains("[正常](https://example.test)"))
        assertAbsent(text, "0L1", "%3E")
    }

    @Test fun httpsSearchQueryIsNotAnEmbeddedImage() {
        val source = "[检索](https://example.test/search?q=data:image/png)"
        assertTrue(render(UIMessage.user(source), options = body).contains(source))
    }

    @Test fun regularUrlKeepsReferencesAndQueryEvenWhenItMentionsMediaSyntax() {
        val source = "[资料][doc]\n\n[doc]: https://example.test/search?q=data:image/png"
        assertTrue(render(UIMessage.assistant(source), options = body).contains(source))
    }

    @Test fun linkedHtmlPreviewWithoutWordsIsNotDialogue() {
        val source = "[<img src=\"thumb.png\" width=\"80\">](https://example.test/private.png)"
        assertTrue(render(UIMessage.user(source), options = body).isEmpty())
    }

    @Test fun linkedHtmlPreviewWithWordsRetainsOrdinaryLink() {
        val source = "[说明<img src='thumb.png'>](https://example.test/page)"
        assertTrue(render(UIMessage.user(source), options = body).contains("[说明](https://example.test/page)"))
    }

    @Test fun literalHtmlInsideCodeInLinkLabelIsText() {
        val source = "[`<img src='example.png'>`](https://example.test/docs)"
        assertTrue(render(UIMessage.user(source), options = body).contains(source))
    }

    @Test fun angleBracketMediaUrlDoesNotKeepItsTarget() {
        val text = render(UIMessage.user("[图片说明](<data:image/svg+xml,M0,1L2,3%3E>)"), options = body)
        assertTrue(text.contains("图片说明"))
        assertAbsent(text, "data:image", "1L2", "%3E")
    }

    @Test fun htmlPictureOnlyAnchorIsNotDialogue() {
        val source = "<a href=\"https://example.test/full.png\"><img src=\"thumb.png\"/></a>"
        assertTrue(render(UIMessage.user(source), options = body).isEmpty())
    }
}
