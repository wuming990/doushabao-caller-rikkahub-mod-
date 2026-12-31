package me.rerere.rikkahub.data.ai.transformers

import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.pages.chat.ExportOptions
import me.rerere.rikkahub.ui.pages.chat.buildMarkdownExport
import org.junit.Assert.*
import org.junit.Test

class ChatExportImagesTest {
    private val one = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGNgFTQGAABoAEqzpyNEAAAAAElFTkSuQmCC"
    private val two = "data:image/gif;base64,R0lGODlhAQABAIAAAAUEBAAAACwAAAAAAQABAAACAkQBADs="
    private val header = "# 旧文件\n\n*Exported on 2026-12-26*\n\n**User** · *then*:\n\n"
    private val legacy = header + "头\n![Image]($one)\n中\n![Tool Image]($two)\n尾\n---\n"
    private val doc = UIMessagePart.Document("file:///virtual/a.md", "a.md", "text/markdown")
    private val user = UIMessage.user("看看").let { it.copy(parts=it.parts + doc) }
    private val session = ChatExportImages()
    private val model = Model(abilities=listOf(ModelAbility.TOOL),inputModalities=listOf(Modality.IMAGE))
    private suspend fun prepare(list: List<UIMessage> = listOf(user), source: String = legacy, s: ChatExportImages? = session) =
        DocumentAsPromptTransformer.expand(list, s) { source }
    private fun ids(text: String) = Regex("image_id=([a-z0-9_]+)").findAll(text).map { it.groupValues[1] }.toList()
    private suspend fun read(id: String, s: ChatExportImages = session): UIMessagePart.Tool {
        val json = buildJsonObject { put("image_id", id) }
        return UIMessagePart.Tool("photo-id", s.tool.name, json.toString(), s.tool.execute(json))
    }
    private fun receipt(vararg calls: UIMessagePart.Tool) = UIMessage.assistant("test").copy(parts=calls.toList())
    private fun UIMessage.images() = getTools().flatMap { it.output }.filterIsInstance<UIMessagePart.Image>().map { it.url }
    private suspend fun id() = ids(prepare().first().toText()).first()
    @Test fun bothOldImageKindsGetMarkersAtTheirPositions() = runBlocking {
        val text = prepare().single().toText()
        assertFalse(text.contains("base64,"));assertFalse(text.contains("!["))
        assertTrue(text.indexOf("头") < text.indexOf("图片1") && text.indexOf("中") > text.indexOf("图片1"))
        assertTrue(text.indexOf("尾") > text.indexOf("图片2") && text.indexOf("中") < text.indexOf("图片2"))
        assertEquals(2,ids(text).toSet().size);assertTrue(session.hasImages())
    }
    @Test fun newExportToDocumentToTool() = runBlocking {
        val initial = UIMessage.user("用户照片").let { it.copy(parts=it.parts+UIMessagePart.Image(one)) }
        val cut = UIMessage.user("有效摘要").copy(isContextCheckpoint=true)
        val chat = Conversation(assistantId=Uuid.random(),title="测试",messageNodes=listOf(initial,cut).map { it.toMessageNode() })
        val text = buildMarkdownExport(chat,chat.currentMessages, ExportOptions())
        val view = prepare(source=text).single().toText()
        assertTrue(view.contains("有效摘要"));assertFalse(view.contains("base64"));assertFalse(view.contains("用户照片"))
        val requested = read(ids(view).single())
        assertTrue(requested.output.all { it is UIMessagePart.Text })
        assertEquals(listOf(one),prepare(listOf(user,receipt(requested)),text).last().images())
    }
    @Test fun nativeImageOnlyAfterRequestedAndNotPersisted() = runBlocking {
        val first = prepare().single()
        assertTrue(first.parts.none { it is UIMessagePart.Image })
        val ask = receipt(read(ids(first.toText()).last()))
        assertTrue(session.waiting());assertTrue(ask.images().isEmpty())
        val next = prepare(listOf(user, ask)).last()
        assertEquals(listOf(two),next.images());assertFalse(session.waiting());assertTrue(ask.images().isEmpty())
        assertFalse(ask.toString().contains("base64"))
    }
    @Test fun normalCodeFileUnchanged() = runBlocking {
        val sample = "# 标题\n\n```html\n<img src=\"$one\" />\n```"
        assertSame(sample, sample.exportImageView());assertTrue(prepare(source=sample).single().toText().contains(sample))
        assertFalse(session.hasImages())
    }
    @Test fun noReaderKeepsTextAndShortImageMarkers() = runBlocking {
        val text = prepare(s=null).single().toText()
        assertFalse(text.contains("base64"));assertFalse(text.contains("read_export_image"));assertTrue(text.contains("图片1"))
    }
    @Test fun urlsNeverBecomeTools() = runBlocking {
        val links = header+"![Image](file:///not-uploaded) [site](https://example.test)"
        assertTrue(prepare(source=links).single().toText().contains(links));assertFalse(session.hasImages())
    }
    @Test fun anotherChatCannotReadByNumber() = runBlocking {
        val other = ChatExportImages()
        assertTrue(read(id(),other).output.single().let { it is UIMessagePart.Text && it.metadata == null })
        assertFalse(other.waiting())
    }
    @Test fun malformedAndPathArgumentsAreRejected() = runBlocking {
        id();for (arg in listOf(JsonNull,JsonPrimitive("../x"),buildJsonObject { put("image_id","/private") })) {
            val out = session.tool.execute(arg);assertTrue(out.single().let { it is UIMessagePart.Text && it.metadata==null })
        };assertFalse(session.waiting())
    }
    @Test fun capabilityRequiresToolsAndVisionAndAttachment() {
        assertNotNull(ChatExportImages.create(model,null,listOf(user)))
        assertNull(ChatExportImages.create(model.copy(abilities=emptyList()),null,listOf(user)))
        assertNull(ChatExportImages.create(model.copy(inputModalities=listOf(Modality.TEXT)),null,listOf(user)))
        assertNull(ChatExportImages.create(model,null,listOf(UIMessage.user("x"))))
    }
    @Test fun toolNumberStableOnRetry() = runBlocking { assertEquals(id(),id()) }
    @Test fun staleReceiptDoesNotInjectImageIntoNewAnswer() = runBlocking {
        val stale = receipt(read(id()));val other=ChatExportImages()
        assertTrue(prepare(listOf(user,stale),s=other).last().images().isEmpty())
    }
    @Test fun editedFileDoesNotReuseOldImage() = runBlocking {
        val old = id();val pending = receipt(read(old));session.beforeWindow(listOf(user,pending));val new = prepare(listOf(user,pending),legacy.replace(one,two))
        assertTrue(new.last().images().isEmpty());assertFalse(ids(new.first().toText()).contains(old))
    }
    @Test fun removalInvalidatesReader() = runBlocking {
        val old = id();prepare(emptyList());assertFalse(session.hasImages());read(old);assertFalse(session.waiting())
    }
    @Test fun receiptBindsToRequestedImage() = runBlocking {
        val keys=ids(prepare().first().toText());val wrong=read(keys.first()).copy(input="""{"image_id":"${keys.last()}"}""")
        assertTrue(prepare(listOf(user,receipt(wrong))).last().images().isEmpty())
    }
    @Test fun pendingImageSurvivesMessageCountSlideOnlyOnce() = runBlocking {
        val old=receipt(read(id()));session.beforeWindow(listOf(user,old))
        assertEquals(listOf(one),prepare(listOf(old)).last().images());session.beforeWindow(listOf(user,old))
        assertTrue(prepare(listOf(old)).last().images().isEmpty());assertFalse(session.hasImages())
    }
    @Test fun pendingImageNeverCrossesCompressionBoundary() = runBlocking {
        val old=receipt(read(id()));val cut=UIMessage.user("summary").copy(isContextCheckpoint=true)
        session.beforeWindow(listOf(user,cut,old));assertTrue(prepare(listOf(cut,old)).last().images().isEmpty())
    }
    @Test fun twoFilesWithSameNameDoNotCollide() = runBlocking {
        val both=user.copy(parts=listOf(doc,doc.copy(url="file:///another/a.md")))
        val keys=ids(prepare(listOf(both)).single().toText());assertEquals(4,keys.toSet().size)
    }
    @Test fun noToolGrantFromSyntheticMessages() = runBlocking {
        val text=prepare(listOf(user.copy(isSynthetic=true))).single().toText()
        assertFalse(session.hasImages());assertFalse(text.contains("base64"))
    }
    @Test fun largeDataAbsentFromInitialPrompt() = runBlocking {
        // Actual decodable PNG with a 6.84 MB private ancillary chunk, including its CRC.
        val png = java.util.Base64.getDecoder().decode(one.substringAfter(','))
        val extra = ByteArray(6842250)
        val type = "prIv".toByteArray()
        val crc = java.util.zip.CRC32().apply { update(type); update(extra) }
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(out).use {
            it.write(png, 0, 33);it.writeInt(extra.size);it.write(type);it.write(extra);it.writeInt(crc.value.toInt())
            it.write(png, 33, png.size - 33)
        }
        val big=header+"![Image](data:image/png;base64,"+java.util.Base64.getEncoder().encodeToString(out.toByteArray())+")\nKEEP-TAIL"
        val t=prepare(source=big).single().toText();assertTrue(t.length < 600 && t.contains("KEEP-TAIL"));assertTrue(session.hasImages())
        val wrapped = header+"![Image](data:image/png;base64," + java.util.Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(out.toByteArray()) + ")\nWRAPPED-TAIL"
        val folded = prepare(source=wrapped).single().toText()
        assertTrue(folded.length < 600 && folded.contains("WRAPPED-TAIL"));assertEquals(ids(t), ids(folded))
    }
    @Test fun damagedImagesDoNotRestoreLargeText() = runBlocking {
        val t=prepare(source=header+"![Image](data:image/unknown;base64,"+"AAAA".repeat(10000)+")").single().toText()
        assertTrue(t.length < 500);assertFalse(session.hasImages())
    }
    @Test fun bomAndWindowsLineEndings() = runBlocking {
        val t=prepare(source="\uFEFF"+legacy.replace("\n","\r\n")).single().toText()
        assertEquals(2,ids(t).size);assertFalse(t.contains("base64"))
    }

    @Test fun failedReadStillInWindowCannotSupplyOldPixels() = runBlocking {
        val pending = receipt(read(id()));session.beforeWindow(listOf(user,pending))
        val result = prepare(listOf(user,pending), "[ERROR, file not found: a.md]")
        assertTrue(result.last().images().isEmpty());assertFalse(session.hasImages())
    }
    @Test fun codeInsideChatExportRemainsCode() = runBlocking {
        val code = "`data:image/png;base64,YWJj`\n```html\n<img src=\"$one\" />\n![Image]($two)\n```\n"
        val view = prepare(source=header+code+"![Image]($one)\n---\n").single().toText()
        assertTrue(view.contains(code));assertEquals(1,ids(view).size)
    }
    @Test fun malformedLongEncodingIsNotReplayed() = runBlocking {
        val md = header+"![Tool Image](data:image/png;base64,AAAA!"+"Y".repeat(130000)+")\nAFTER\n---\n"
        val result = prepare(source=md).single().toText()
        assertTrue(result.length < 600 && result.contains("AFTER"));assertFalse(session.hasImages())
    }
    @Test fun wrappedValidPictureIsReassembled() = runBlocking {
        val md = header+"![Image]("+one.dropLast(40)+"\n"+one.takeLast(40)+")\nAFTER\n---\n"
        val result = prepare(source=md).single().toText()
        assertFalse(result.contains(one.takeLast(12)));assertTrue(result.contains("AFTER"))
        val picked = read(ids(result).single())
        assertEquals(listOf(one),prepare(listOf(user,receipt(picked)),md).last().images())
    }
    @Test fun fakePngAndWrongTypeCannotBecomeARequest() = runBlocking {
        val md=header+"![Image](data:image/png;base64,YWJj)\n![Image](${one.replace("png","jpeg")})\n---\n"
        val text=prepare(source=md).single().toText()
        assertFalse(session.hasImages());assertFalse(text.contains("base64"))
    }
    @Test fun oldNullAttachmentShowsExplanationNotFakeLink() = runBlocking {
        val text=prepare(source=header+"![Image](null)\n---\n").single().toText()
        assertFalse(text.contains("![Image](null)"));assertFalse(session.hasImages())
    }
    @Test fun reportWithDifferentHeadingIsNotAnExport() = runBlocking {
        val ordinary="# Report\n\n*Exported on Monday*\n\n**说明**\n![Image]($one)\n"
        assertSame(ordinary,ordinary.exportImageView())
    }
    @Test fun realResponseWireOmitsPayloadUntilTheCorrectToolCall() = runBlocking {
        val api = me.rerere.ai.provider.providers.openai.ResponseAPI(okhttp3.OkHttpClient())
        val method = api.javaClass.declaredMethods.single { it.name.startsWith("buildMessages") && it.parameterCount == 1 }
        method.isAccessible = true
        val initial = prepare()
        val sent = requireNotNull(method.invoke(api, initial)).toString()
        assertFalse(sent.contains("base64,"));assertTrue(sent.contains("read_export_image"))
        val selected = read(ids(initial.first().toText()).last())
        val next = prepare(listOf(user, receipt(selected)))
        val envelope = requireNotNull(method.invoke(api, next)).toString()
        assertTrue(envelope.contains("input_image") && envelope.contains(two) && !envelope.contains(one))
    }

    @Test fun approvalRebuildsJustTheCurrentAttachmentIndex() = runBlocking {
        val number=id()
        val call=UIMessagePart.Tool("pending",session.tool.name,"""{"image_id":"$number"}""")
        val answered=UIMessagePart.Tool("question","ask_user","{}",approvalState=ToolApprovalState.Answered("ok"))
        val resumed=ChatExportImages()
        resumed.prepareResumedBatch(listOf(call,answered),listOf(user,receipt(call,answered))) { legacy }
        val done=call.copy(output=resumed.tool.execute(call.inputAsJson()))
        assertEquals(listOf(one),prepare(listOf(user,receipt(done)),s=resumed).last().images())
    }
    @Test fun changedOrRemovedFileNeverRebuildsOldApproval() = runBlocking {
        val number=id();val call=UIMessagePart.Tool("id",session.tool.name,"{}")
        val resumed=ChatExportImages();resumed.prepareResumedBatch(listOf(call),listOf(user)) { legacy.replace(one,two) }
        read(number,resumed);assertFalse(resumed.waiting())
        resumed.prepareResumedBatch(listOf(call),emptyList()) { error("should not read") };assertFalse(resumed.hasImages())
    }
    @Test fun changedFileDuringSlideCannotSupplyOldImage() = runBlocking {
        val pending=receipt(read(id()));session.beforeWindow(listOf(user,pending))
        val res=prepare(listOf(pending),legacy.replace(one,two));assertTrue(res.last().images().isEmpty())
    }
    @Test fun newRealAttachmentAfterUnfinishedCodeBlock() = runBlocking {
        val original = UIMessage.user("```html").let { it.copy(parts=it.parts+UIMessagePart.Image(one)) }
        val chat=Conversation(assistantId=Uuid.random(),messageNodes=listOf(original.toMessageNode()))
        val md=buildMarkdownExport(chat,chat.currentMessages,ExportOptions())
        val text=prepare(source=md).first().toText()
        assertTrue(text.contains("```html"));assertEquals(1,ids(text).size);assertFalse(text.contains("base64,"))
    }

    @Test fun oldExportDoesNotCarryAnUnclosedFenceIntoNextUserMessage() = runBlocking {
        val start=UIMessage.assistant("```html\nunfinished")
        val next=UIMessage.user("另一条消息").let { it.copy(parts=it.parts+UIMessagePart.Image(one)) }
        val convo=Conversation(assistantId=Uuid.random(),title="旧会话",messageNodes=listOf(start,next).map { it.toMessageNode() })
        val md=buildMarkdownExport(convo,convo.currentMessages,ExportOptions(content=me.rerere.rikkahub.ui.pages.chat.ChatExportContent.Original))
        val out=prepare(source=md).single().toText()
        assertEquals(1,ids(out).size);assertFalse(out.contains("base64"));assertTrue(out.contains("unfinished"))
    }
    @Test fun inlineBackticksAreNotAnUnclosedFence() = runBlocking {
        val md=header+"```example```\n![Image]($one)\n---\n"
        val out=prepare(source=md).single().toText();assertEquals(1,ids(out).size);assertTrue(out.contains("```example```"))
    }
    @Test fun markdownTutorialContainingAnExportIsNotAnUploadOfThatExport() = runBlocking {
        val tutorial="# 使用教程\n\n```markdown\n"+legacy+"\n```\n"
        assertSame(tutorial,tutorial.exportImageView())
        prepare(source=tutorial);assertFalse(session.hasImages())
    }
    @Test fun brokenWrappedDataCannotConsumeTheNextImageOrLeakItsTail() = runBlocking {
        val md=header+"![Image](data:image/png;base64,AAAA\n!"+"Y".repeat(130000)+")\nAFTER\n![Image]($one)\n---\n"
        val result = prepare(source=md).single().toText()
        assertTrue(result.length < 600 && result.contains("AFTER"));assertEquals(1,ids(result).size)
    }
    @Test fun emptyContainersAreNotPictures() = runBlocking {
        val jpg=java.util.Base64.getEncoder().encodeToString(byteArrayOf(-1,-40,-1,-1,-39))
        val webp=java.util.Base64.getEncoder().encodeToString("RIFF    WEBP        ".toByteArray())
        val md=header+"![Image](data:image/jpeg;base64,$jpg)\n![Image](data:image/webp;base64,$webp)\n---\n"
        val result=prepare(source=md).single().toText();assertFalse(result.contains("base64"));assertFalse(session.hasImages())
    }

    private fun oldFile(title:String, text:String):String {
        val row=UIMessage.user(text).let { it.copy(parts=it.parts+UIMessagePart.Image(one)) }
        val convo=Conversation(assistantId=Uuid.random(),title=title,messageNodes=listOf(row.toMessageNode()))
        return buildMarkdownExport(convo,convo.currentMessages, ExportOptions(content=me.rerere.rikkahub.ui.pages.chat.ChatExportContent.Original))
    }
    @Test fun legacyTitleWithLineBreaks() = runBlocking {
        val text=prepare(source=oldFile("旧会话\n第二行","开始")).single().toText()
        assertEquals(1,ids(text).size);assertTrue(text.contains("第二行"));assertFalse(text.contains("base64"))
    }
    @Test fun nestedExampleInLegacyExportCannotDropRealPicture() = runBlocking {
        val code="```markdown\n---\n**User** · *then*:\n\n示例\n![Image]($two)\n```"
        val md=oldFile("标题",code)
        val text=prepare(source=md).single().toText()
        assertTrue(text.contains(code));assertFalse(text.contains(one));assertEquals(1,ids(text).size)
    }
    @Test fun damagedImageWithoutClosingParenthesisKeepsParagraph() = runBlocking {
        val md=header+"![Image](data:image/png;base64,AAAA\n请保留这句话(重要)\nAFTER\n---\n"
        val text=prepare(source=md).single().toText();assertTrue(text.contains("请保留这句话(重要)"));assertFalse(text.contains("base64"))
    }
    @Test fun oldRealAttachmentAfterUnfinishedFenceAtMessageEnd() = runBlocking {
        val text=prepare(source=oldFile("标题","```html\nunfinished")).single().toText()
        assertTrue(text.contains("unfinished"));assertFalse(text.contains(one));assertEquals(1,ids(text).size)
    }
    @Test fun quotedLegacyExampleAndPhotoInsideNewExportStayDistinct() = runBlocking {
        val code="```markdown\n\n---\n**User** · *then*:\n\n示例\n![Image]($two)\n```"
        val row=UIMessage.user(code).let { it.copy(parts=it.parts+UIMessagePart.Image(one)) }
        val convo=Conversation(assistantId=Uuid.random(),title="新版",messageNodes=listOf(row.toMessageNode()))
        val text=prepare(source=buildMarkdownExport(convo,convo.currentMessages, ExportOptions())).single().toText()
        assertTrue(text.contains(code));assertFalse(text.contains(one));assertEquals(1,ids(text).size)
    }

    @Test fun legacyMultiplePhotosAfterUnfinishedCodeAreAllAvailable() = runBlocking {
        val row=UIMessage.user("```md\nunfinished").let {
            it.copy(parts=it.parts+listOf(UIMessagePart.Image(one),UIMessagePart.Image(two),UIMessagePart.Image(one)))
        }
        val chat=Conversation(assistantId=Uuid.random(),title="旧图",messageNodes=listOf(row.toMessageNode()))
        val md=buildMarkdownExport(chat,chat.currentMessages,ExportOptions(content=me.rerere.rikkahub.ui.pages.chat.ChatExportContent.Original))
        val text=prepare(source=md).single().toText()
        assertFalse(text.contains("base64,"));assertEquals(3,ids(text).toSet().size)
        val calls=ids(text).map { read(it) }
        assertEquals(listOf(one,two,one),prepare(listOf(user,receipt(*calls.toTypedArray())),md).last().images())
    }
    @Test fun legacyConsecutiveImageExamplesInCodeAreNotAttachments() = runBlocking {
        val code="~~~md\n![Image]($one)\n![Image]($two)\n~~~"
        val md=oldFile("示例",code)
        val text=prepare(source=md).single().toText()
        assertTrue(text.contains(code));assertEquals(1,ids(text).size)
    }
}
