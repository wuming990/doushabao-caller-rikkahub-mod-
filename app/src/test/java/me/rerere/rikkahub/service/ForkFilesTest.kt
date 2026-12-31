package me.rerere.rikkahub.service

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.files.openForkSource
import me.rerere.rikkahub.data.model.localFileUrls
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ForkFilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val lost = "file:///upload/not-available.png"
    private val valid = "file:///upload/image.png"
    private val child = "file:///upload/new.png"
    private val remote = "https://example.org/keep"
    private val answer = UIMessage.assistant("ok").let { it.copy(finishedAt=it.createdAt, parts=listOf(
        UIMessagePart.Text("ok"), UIMessagePart.Image(valid), UIMessagePart.Audio(remote),
        UIMessagePart.Tool("call","read","{}",output=listOf(UIMessagePart.Image(lost)),approvalState=ToolApprovalState.Approved),
    )) }

    @Test fun onlyMissingSourceCanBeSkippedAndNoOriginalPathIsShared() = runBlocking {
        val absent = folder.root.resolve("not-there").toPath()
        val existing = folder.newFile("real").apply { writeText("bytes") }.toPath()
        val copied = mutableListOf<String>()
        val urls = listOf(lost,valid,lost)
        val copies=stageForkCopies(urls, { url ->
            copied += url
            openForkSource(if (url==lost) absent else existing).use { assertEquals("bytes",it.reader().readText()) }
            child
        }, { fail("no rollback on success") })
        assertEquals(listOf(lost,valid),copied)
        assertEquals(mapOf(valid to child),copies)
        val clone=answer.copyForBranch(copies)
        assertEquals(setOf(child),clone.parts.localFileUrls())
        assertEquals(setOf(valid,lost),answer.parts.localFileUrls())
        assertEquals(remote,(clone.parts[2] as UIMessagePart.Audio).url)
        val tool=clone.getTools().single()
        assertTrue(tool.isExecuted && !tool.canResumeExecution)
        assertEquals(ToolApprovalState.Approved,tool.approvalState)
        assertTrue((tool.output.single() as UIMessagePart.Text).text.contains("缺失"))
        assertFalse(tool.output.toString().contains("not-available"))
    }
    @Test fun missingInNestedToolDoesNotReactivateRawHistory() {
        val brief=answer.createBrief(note="summary",replaceBody=true)
        val source=answer.copy(replyBrief=brief)
        val clone=source.copyForBranch(mapOf(valid to child))
        assertTrue(clone.isBriefActive())
        assertTrue(clone.forRequest().getTools().isEmpty())
        assertTrue(clone.forRequest().toText().contains("summary"))
        assertFalse(clone.forRequest().toText().contains("ok"))
        assertTrue(source.isBriefActive())
        val stale=source.copy(parts=source.parts+UIMessagePart.Text("edit"))
        assertFalse(stale.copyForBranch(mapOf(valid to child)).isBriefActive())
        val disabled=source.copy(replyBrief=brief.copy(enabled=false)).copyForBranch(mapOf(valid to child))
        assertFalse(disabled.isBriefActive())
        assertTrue(disabled.copy(replyBrief=disabled.replyBrief!!.copy(enabled=true)).isBriefActive())
    }
    @Test fun allFourMissingKindsLeaveAReadableNoticeAndNoBrokenUri() {
        val original=UIMessage.user("").copy(parts=listOf(UIMessagePart.Audio(lost),UIMessagePart.Image(lost),
            UIMessagePart.Video(lost),UIMessagePart.Document(lost,"report.pdf")))
        val copy=original.copyForBranch(emptyMap())
        assertTrue(copy.isValidToUpload());assertTrue(copy.parts.localFileUrls().isEmpty())
        assertEquals(4,copy.parts.filterIsInstance<UIMessagePart.Text>().count { it.text.contains("缺失") })
        assertTrue(copy.parts.none { it.toString().contains(lost) })
    }
    @Test fun failedDestinationOrCancellationStillRollsBackOnlyNewCopies() = runBlocking {
        for (failure in listOf(NoSuchFileException("target"), IOException("ENOSPC"), AccessDeniedException("source"), CancellationException("stop"))) {
            val rolled=mutableListOf<String>()
            val err=runCatching { stageForkCopies(listOf(valid,lost),{ if(it==lost) throw failure;child },{rolled.addAll(it)}) }.exceptionOrNull()
            assertSame(failure,err);assertEquals(listOf(child),rolled)
        }
    }
    @Test fun failuresDoNotBlameMissingFilesOrLeakNames() {
        assertTrue(forkFailureText(IOException("no space left on device: /private" )).contains("空间不足"))
        assertTrue(forkFailureText(AccessDeniedException("/private")).contains("权限"))
        assertFalse(forkFailureText(IOException("/private")).contains("private"))
        assertTrue(forkFailureText(ForkSaveFailure(IOException("/private"))).contains("保存"))
        assertTrue(forkFailureText(ForkSaveFailure(IOException("ENOSPC"))).contains("空间不足"))
    }

    @Test fun missingFileIsNotAUserInstructionEvenWhenTheUserWroteTheSameText() {
        val literal=UIMessage.user("[原附件已缺失]")
        val missing=UIMessage.user("").copy(parts=listOf(UIMessagePart.Image(lost))).copyForBranch(emptyMap())
        val card=UIMessage.user("summary").copy(isContextCheckpoint=true,isSmartCompressionSummary=true)
        val huge=UIMessage.user("a".repeat(79000))
        val result=listOf(huge,literal,missing,card).forSmartRequest()
        assertEquals(listOf(huge.toText(),literal.toText(),"summary"),result.map { it.toText() })
        assertEquals(listOf(literal.toText()),listOf(literal,missing).smartUserWords())
        assertEquals(1,classicVerbatimUserAppendix(listOf(literal,missing)).split(literal.toText()).size-1)
    }
}
