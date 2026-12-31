package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.service.*
import org.junit.Assert.*
import org.junit.Test

class ShareHistoryTest {
    private val user = UIMessage.user("问甲")
    private val pic = UIMessagePart.Image("data:image/png;base64,YWJj")
    private val camera = UIMessagePart.Image("data:image/jpeg;base64,a2V5")
    private val photoUser = user.copy(parts = user.parts + pic)
    private val search = UIMessagePart.Tool("cid", "search_web", "{}", listOf(UIMessagePart.Text("旧资料"), camera))
    private val old = UIMessage.assistant("旧发言").let {
        it.copy(parts = it.parts + search + UIMessagePart.Reasoning("旧思考"), finishedAt = it.createdAt)
    }
    private val classic = UIMessage.user("摘要甲").copy(isContextCheckpoint = true)
    private val smart = UIMessage.user("摘要乙").copy(isSmartCompressionSummary = true, isContextCheckpoint = true)
    private val end = UIMessage.assistant("后续发言")
    private fun render(vararg chosen: UIMessage, mode: ChatExportContent = ChatExportContent.Current): String {
        val full = Conversation(assistantId = Uuid.random(), messageNodes = (listOf(UIMessage.user("未选")) + chosen).map { it.toMessageNode() })
        return buildMarkdownExport(full, chosen.toList(), ExportOptions(content = mode))
    }
    private fun String.excludes(vararg raw: String) { raw.forEach { assertFalse(it, contains(it)) } }
    private fun String.includes(vararg kept: String) { kept.forEach { assertTrue(it, contains(it)) } }

    @Test fun replacingClassicDropsOnlySupersededItems() {
        val result = render(user, old, classic, end)
        result.includes("经典压缩总结", "摘要甲", "后续发言")
        result.excludes("问甲", "旧资料", "旧发言", "旧思考", "未选", "**User**")
    }
    @Test fun smartRetainsProtectedWordsNotOldResults() {
        val result = render(user, old, smart, end)
        result.includes("问甲", "智能压缩总结", "摘要乙", "后续发言")
        result.excludes("旧发言", "旧资料", "旧思考", "未选")
        assertTrue(result.indexOf("问甲") < result.indexOf("摘要乙"))
    }
    @Test fun smartPhotosKeptButNotToolScreenshots() {
        val text = render(photoUser, old, smart)
        text.includes(pic.url, "问甲")
        text.excludes(camera.url, "**Tool**")
    }
    @Test fun smartPhotoOnlyIsNotDiscarded() {
        val text = render(user.copy(parts = listOf(pic)), old, smart)
        text.includes(pic.url, "摘要乙")
        text.excludes(camera.url, "问甲")
    }
    @Test fun classicPhotosDoNotRestoreOldText() {
        val text = render(photoUser, old, classic)
        text.includes(pic.url, "摘要甲")
        text.excludes(camera.url, "问甲", "旧资料")
    }
    @Test fun classicAppendixAppearsOnlyOnce() {
        val text = render(user, old, UIMessage.user("摘要甲\n1. 问甲").copy(isContextCheckpoint = true))
        assertEquals(1, Regex("问甲").findAll(text).count())
    }
    @Test fun smartThenClassicUsesOnlyLatest() {
        val text = render(user, old, smart, UIMessage.user("中间"), classic, end)
        text.includes("摘要甲", "后续发言")
        text.excludes("摘要乙", "问甲", "中间", "旧资料")
    }
    @Test fun classicThenSmartRetainsOnlyRecentWordsAndEarlierSelectedImages() {
        val text = render(photoUser, old, classic, UIMessage.user("中间"), smart, end)
        text.includes("摘要乙", "中间", pic.url)
        text.excludes("摘要甲", "问甲", "旧资料")
    }
    @Test fun consecutiveSmartCheckpointsDoNotDuplicate() {
        val text = render(photoUser, old, smart, UIMessage.user("总结丙").copy(isSmartCompressionSummary=true, isContextCheckpoint=true))
        text.excludes("摘要乙", "旧资料")
        assertEquals(1, Regex("问甲").findAll(text).count())
        assertEquals(1, Regex("data:image").findAll(text).count())
    }
    @Test fun bodyReplacementIsRespectedAfterCheckpoint() {
        val reply = old.copy(replyBrief = old.createBrief("后续简写", replaceBody = true))
        val text = render(smart, reply)
        text.includes("后续简写", "摘要乙")
        text.excludes("旧资料", "旧思考", "旧发言")
        assertSame(search, reply.parts[1])
    }
    @Test fun uncompressedAfterSummaryIsNotLost() {
        val text = render(classic, old)
        text.includes("旧资料", "旧发言", camera.url, "摘要甲")
    }
    @Test fun uncheckedCheckpointDoesNotImportAnUnselectedSummary() {
        val all = listOf(user, old, classic, end)
        val chat = Conversation(assistantId=Uuid.random(), messageNodes=all.map { it.toMessageNode() })
        val text = buildMarkdownExport(chat, listOf(old,end), ExportOptions())
        text.includes("旧发言", "后续发言")
        text.excludes("问甲", "摘要甲")
    }
    @Test fun fullArchiveRemainsIntact() {
        val text = render(photoUser, old, smart, end, mode=ChatExportContent.Original)
        text.includes("问甲", "旧资料", "旧发言", "旧思考", "摘要乙", camera.url, pic.url)
    }
    @Test fun textOnlyStillIncludesOnlySpeech() {
        val text = render(photoUser, old, classic, mode=ChatExportContent.BodyOnly)
        text.includes("问甲", "旧发言")
        text.excludes("data:image", "旧资料", "旧思考")
    }
    @Test fun classicForkPreservesWordsAndLabelsItsSummary() {
        val fork = classicForkResult("分叉甲", listOf(user, old), true)
        render(*fork.map { it.currentMessage }.toTypedArray()).includes("经典压缩总结", "分叉甲", "问甲")
    }
    @Test fun legacySmartLabelDoesNotCreateANewCut() {
        val text = render(user, smart.copy(isContextCheckpoint=false), end)
        text.includes("问甲", "智能压缩总结", "摘要乙", "后续发言")
    }
    @Test fun veryLargeToolDoesNotReachMarkdown() {
        val extra = old.copy(parts = listOf(search.copy(output = listOf(UIMessagePart.Text("x".repeat(9123000))))))
        val text = render(user, extra, smart, end)
        assertTrue(text.toByteArray().size < 1000)
        text.includes("问甲", "后续发言", "摘要乙")
    }
}
