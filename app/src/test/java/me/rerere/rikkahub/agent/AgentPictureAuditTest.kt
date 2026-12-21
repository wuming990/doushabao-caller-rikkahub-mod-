package me.rerere.rikkahub.agent
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.util.Base64
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkahub.agent.tools.*
import me.rerere.rikkahub.agent.runtime.*
import me.rerere.rikkahub.agent.model.*
import me.rerere.rikkahub.agent.repo.InMemoryAgentThreadRepository
import org.junit.Assert.*
import org.junit.Test
class AgentPictureAuditTest {
    private val img="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg=="
    private fun message(value:String)=UIMessage(role=MessageRole.USER,parts=listOf(UIMessagePart.Image(value)))
    private fun input(key:String)=buildJsonObject { putJsonArray("image_ids"){ add(key) } }
    @Test fun retainedHeaderIsNotAPicture()=runBlocking {
        val bytes=Base64.getDecoder().decode(img.substringAfter(',')).copyOf(24)
        val row=message("data:image/png;base64,"+Base64.getEncoder().encodeToString(bytes));val gallery=AgentPictures(emptyList()){listOf(row)}
        assertTrue("accepted 24-byte PNG",gallery.readTool().execute(input("latest")).none { it is UIMessagePart.Image })
    }
    @Test fun jpegMetadataCannotReachTheProvider()=runBlocking {
        val b=java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(java.awt.image.BufferedImage(28,17,1),"jpeg",b)
        val image=b.toByteArray();val sample="Exif\u0000\u0000SYNTHETIC-GPS-123".toByteArray();val data=image.copyOf(2)+ byteArrayOf(-1,-31,0,(sample.size+2).toByte())+sample+image.copyOfRange(2,image.size)
        val row=message("data:image/jpeg;base64,"+Base64.getEncoder().encodeToString(data));val gallery=AgentPictures(emptyList()){listOf(row)}
        val got=gallery.readTool().execute(input("all")).filterIsInstance<UIMessagePart.Image>().single()
        assertFalse("metadata leaked",String(Base64.getDecoder().decode(got.url.substringAfter(',')),Charsets.ISO_8859_1).contains("SYNTHETIC-GPS"))
    }
    @Test fun urlIsNotAnInlineImage()=runBlocking {
        val row=message("https://images.invalid/test.jpg");val gallery=AgentPictures(emptyList()){listOf(row)}
        val pic=gallery.readTool().execute(input("1")).filterIsInstance<UIMessagePart.Image>().single()
        val user=UIMessage(role=MessageRole.USER, parts=listOf(pic))
        val actual=agentImageFrame(listOf(user),ProviderSetting.Google()).outgoing(listOf(user))
        assertTrue("URL forwarded in inline image slot", actual.flatMap { it.parts }.none { it is UIMessagePart.Image && it.url.startsWith("https:") })
    }
    @Test fun branchSwitchCannotRedirectLatest()=runBlocking {
        val a=message(img);var branch=a
        val gallery=AgentPictures(emptyList()){listOf(branch)};val reader=gallery.readTool()
        reader.execute(buildJsonObject{});branch=message("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC")
        for(k in listOf("latest","all","1"))assertTrue("redirected $k to a different message",reader.execute(input(k)).none { it is UIMessagePart.Image && it.url!=img })
    }
    @Test fun imageIdsSurviveSmallToolLimit()=runBlocking {
        val rows=List(36){message(img)};val gallery=AgentPictures(emptyList()){rows}; val tool=withSmallAgentOutputLimit(listOf(gallery.readTool()),1024).single()
        val r=tool.execute(input("all"));val call=UIMessagePart.Tool("read",tool.name,"{}",output=r)
        val incoming=listOf(UIMessage.user("check"),UIMessage(role=MessageRole.ASSISTANT,parts=listOf(call)))
        val sent=agentImageFrame(incoming,ProviderSetting.Codex()).outgoing(incoming)
        val parts=sent.last().getTools().single().output;assertEquals(36,parts.count{it is UIMessagePart.Image})
        assertTrue("labels detached",parts.withIndex().filter{ it.value is UIMessagePart.Image }.all{ (i,_)->(parts.getOrNull(i-1) as? UIMessagePart.Text)?.text?.contains("img_")==true })
    }
    @Test fun resumedAgentDoesNotLoseOnDemandInput()=runBlocking {
        val row=message(img);val gallery=AgentPictures(emptyList()){listOf(row)}
        val task=AgentThread(task="compare",conversationId="demo",createdAt=java.time.Instant.EPOCH)
        val repo=InMemoryAgentThreadRepository();repo.insertThread(task)
        val trail=AgentPictureTrail(task,0,gallery,repo){false};val tool=trail.tracked(listOf(gallery.readTool())).single();val output=tool.execute(input("latest"));assertTrue(output.any {it is UIMessagePart.Image})
        val next=AgentPictureTrail(task,0,gallery,repo){false}.prepare(buildAgentInputMessages(task,emptyList(),true,checkpoint="working"),emptyList())
        assertEquals(listOf(img),next.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>().map {it.url})
        val later=AgentPictureTrail(task,1,gallery,repo){false}.prepare(buildAgentInputMessages(task,emptyList(),false),emptyList())
        assertTrue(later.flatMap { it.parts }.none {it is UIMessagePart.Image})
        assertTrue("restart is text only",next.flatMap { it.parts }.any { it is UIMessagePart.Image })
    }
    @Test fun invalidJpegAndTruncatedPngCannotPoisonOtherPictures()=runBlocking {
        val badJpeg=byteArrayOf(-1,-40,-1)+ByteArray(23)
        val png=Base64.getDecoder().decode(img.substringAfter(','))
        val rows=listOf(message("data:image/jpeg;base64,"+Base64.getEncoder().encodeToString(badJpeg)),message(img),
            message("data:image/png;base64,"+Base64.getEncoder().encodeToString(png.copyOf(png.size-6))))
        val output=AgentPictures(emptyList()){rows}.readTool().execute(input("all"))
        assertEquals(listOf(img),output.filterIsInstance<UIMessagePart.Image>().map { it.url })
        assertEquals(2,output.filterIsInstance<UIMessagePart.Text>().count {"未" in it.text})
    }
    @Test fun wholeSourceIsPinnedBeforeFirstPictureIsRequested()=runBlocking {
        var source=listOf(message(img));val book=AgentPictures(emptyList()){source}.snapshot()
        val serialized=book.scope!!;assertFalse("data:image" in serialized.toString())
        source=listOf(message(img))
        for (i in listOf("1","all","last_user","latest")) {
            val output=AgentPictures(emptyList(),serialized){source}.readTool().execute(input(i))
            assertTrue(output.none {it is UIMessagePart.Image})
        }
    }
    @Test fun missingFirstEntryDoesNotCauseSubstitutionBySecondPicture()=runBlocking {
        val first=message(img);val second=message(img);var source=listOf(first,second)
        val catalog=AgentPictures(emptyList()){source}.snapshot();source=listOf(second)
        val reader=catalog.readTool();assertTrue(reader.execute(input("1")).none {it is UIMessagePart.Image})
        assertEquals(1,reader.execute(input("2")).count { it is UIMessagePart.Image })
    }
    @Test fun lowMemoryUsesActualBudgetNotAPhotoCount()=runBlocking {
        val rows=listOf(message(img),message(img));val gallery=AgentPictures(emptyList()){rows}
        val inMsg=gallery.attach(listOf(UIMessage.user("check")),gallery.select(input("all"))!!)
        val transform=agentImageFrame(inMsg,ProviderSetting.Codex());val first=transform.outgoing(inMsg,img.length*5L)
        assertTrue("内存" in first.single().toText());assertEquals(1,first.single().parts.count {it is UIMessagePart.Image})
        assertEquals(2,transform.outgoing(inMsg,img.length*20L).single().parts.count {it is UIMessagePart.Image})
        assertTrue(runCatching {checkPictureSize(Int.MAX_VALUE,Int.MAX_VALUE,Long.MAX_VALUE)}.isFailure)
    }
    @Test fun remoteLinksStayUsableOnUrlCapableChannelsAndNeverBecomeGoogleBytes()=runBlocking {
        val row=message("https://images.invalid/one.jpg");val book=AgentPictures(emptyList()){listOf(row)}
        val got=book.readTool().execute(input("1"));val tool=UIMessagePart.Tool("x","read_conversation_images","{}",got)
        val msgs=listOf(UIMessage.user("see"),UIMessage(role=MessageRole.ASSISTANT,parts=listOf(tool)))
        for (provider in listOf(ProviderSetting.Claude(),ProviderSetting.Google(),ProviderSetting.GeminiOAuth())) {
            val actual=agentImageFrame(msgs,provider).outgoing(msgs).last().getTools().single().output
            assertTrue(actual.none {it is UIMessagePart.Image});assertTrue(actual.any {it is UIMessagePart.Text && "网络地址" in it.text})
        }
        assertEquals(1,agentImageFrame(msgs,ProviderSetting.Codex()).outgoing(msgs).last().getTools().single().output.count {it is UIMessagePart.Image})
    }
    @Test fun zeroComponentJpegMustNotCountAsValidImage() {
        val fake="ffd8ffc00008080001000100ffda000600003f0000ffd9".hexToByteArray()
        assertNull("zero-component JPEG is not an image",runCatching {picturePayload(fake)}.getOrNull())
    }
    @Test fun fileAtSamePathCannotSilentlyChangeOnRetry()=runBlocking {
        val root=java.nio.file.Files.createTempDirectory("agent-retry-").toFile();val f=root.resolve("one.png")
        f.writeBytes(Base64.getDecoder().decode(img.substringAfter(',')))
        val row=message(f.toURI().toASCIIString());val book=AgentPictures(listOf(root)){listOf(row)}.snapshot()
        val thread=AgentThread(id="pic",task="look",conversationId="chat",createdAt=java.time.Instant.EPOCH,imageIds=book.select(input("1"))!!)
        val repo=InMemoryAgentThreadRepository();repo.insertThread(thread)
        suspend fun send()=AgentPictureTrail(thread,0,book,repo){false}.prepare(listOf(UIMessage.user("question")),emptyList()).single()
        assertEquals(img,send().parts.filterIsInstance<UIMessagePart.Image>().single().url)
        f.writeBytes(Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC"))
        val actual=send();assertFalse("silently attached a replacement",actual.parts.any { it is UIMessagePart.Image });assertTrue("未" in actual.toText())
    }
    @Test fun newestReadWinsOverPreviouslySentPicturesWhenOnlyOneFits()=runBlocking {
        val rows=listOf(message(img),message("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC"));val gallery=AgentPictures(emptyList()){rows}.snapshot()
        val original=gallery.attach(listOf(UIMessage.user("question")),gallery.select(input("1"))!!)
        val tools=gallery.readTool();val result=tools.execute(input("2"));val two=result.filterIsInstance<UIMessagePart.Image>().single()
        val budget=5L*maxOf(img.length,two.url.length)
        val assistant=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Tool("r",tools.name,"{}",result)))
        val frame=agentImageFrame(original,ProviderSetting.Codex())
        val out=frame.outgoing(original+assistant,budget)
        assertTrue("new picture starved by old picture",out.last().getTools().single().output.contains(two))
        assertFalse(out.first().parts.any {it is UIMessagePart.Image})
        val repeat=assistant.copy(parts=listOf(UIMessagePart.Tool("r2",tools.name,"{}",tools.execute(input("2")))))
        assertTrue(frame.outgoing(original+assistant+repeat,budget).last().getTools().single().output.contains(two))
        val task=AgentThread(id="priority",task="look",conversationId="chat",createdAt=java.time.Instant.EPOCH,imageIds=gallery.select(input("1"))!!)
        val repo=InMemoryAgentThreadRepository();repo.insertThread(task)
        val t=AgentPictureTrail(task,0,gallery,repo){false};t.tracked(listOf(tools)).single().execute(input("2"))
        val next=AgentPictureTrail(task,0,gallery,repo){false}.prepare(listOf(UIMessage.user("next")), emptyList())
        val restored=agentImageFrame(next,ProviderSetting.Google()).outgoing(next,budget)
        assertEquals(two.url,restored.single().parts.filterIsInstance<UIMessagePart.Image>().single().url)
    }
    @Test fun parentListAndNumberMustNotJumpToOtherBranch()=runBlocking {
        val first=message(img);var branch=first;val original=AgentPictures(emptyList()){listOf(branch)}
        val listed=original.indexTool().execute(buildJsonObject{});assertTrue(listed.isNotEmpty())
        val old=original.select(input("1"))!!
        branch=message("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC")
        val candidate=runCatching { original.snapshotForDispatch().select(input("1")) }.getOrNull()
        assertTrue("selected a different branch after listing",candidate==null || candidate==old)
    }
    @Test fun temporarilyMissingConversationCannotFreezeARealEmptyIndex()=runBlocking {
        var failed=true;val first=message(img)
        val book=AgentPictures(emptyList()) { if(failed)error("temporarily unavailable") else listOf(first) }
        val got=runCatching {book.snapshotForDispatch()};failed=false
        assertTrue("persisted outage as no images",got.isFailure || !got.getOrThrow().scope.isNullOrEmpty())
        assertTrue(book.snapshotForDispatch().select(input("latest"))!!.isNotEmpty())
    }
    @Test fun compactLargeCameraJpegIsNotChargedForAnUnneededFullBitmap() {
        val source=java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(java.awt.image.BufferedImage(8000,6000,java.awt.image.BufferedImage.TYPE_BYTE_GRAY),"jpeg",source)
        val bytes=source.toByteArray();assertTrue(bytes.size < 2000000)
        val parsed=runCatching {picturePayload(bytes)}.getOrNull()
        assertNotNull("compressed data does not require a full bitmap",parsed);assertEquals(8000,parsed!!.width);assertEquals(6000,parsed.height)
    }
    @Test fun jpegWithZeroPrecisionIsNotAUsablePicture()=runBlocking {
        val b=java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(java.awt.image.BufferedImage(32,24,1),"jpeg",b)
        val bytes=b.toByteArray();val pos=(0 until bytes.size-4).first{bytes[it]==(-1).toByte() && bytes[it+1]==(-64).toByte()}
        assertEquals(8,bytes[pos+4].toInt());bytes[pos+4]=0
        val pictures=listOf(message(img),message("data:image/jpeg;base64,"+Base64.getEncoder().encodeToString(bytes)))
        val result=AgentPictures(emptyList()){pictures}.readTool().execute(input("all"))
        assertEquals("invalid precision arrived as second picture",1,result.count{it is UIMessagePart.Image})
    }
    @Test fun trackingRejectsEditedPhotoEvenWhenRereadBetweenAttempts()=runBlocking {
        val root=java.nio.file.Files.createTempDirectory("resuming-pictures-").toFile();val file=root.resolve("one.png")
        file.writeBytes(Base64.getDecoder().decode(img.substringAfter(',')))
        val row=message(file.toURI().toASCIIString());val source=AgentPictures(listOf(root)){listOf(row)}.snapshot()
        val thread=AgentThread(id="p",task="look",conversationId="chat",createdAt=java.time.Instant.EPOCH,imageIds=source.select(input("1"))!!)
        val repo=InMemoryAgentThreadRepository();repo.insertThread(thread)
        val t=AgentPictureTrail(thread,0,source,repo){false};val req=listOf(UIMessage.user("question"))
        assertEquals(img,t.prepare(req,emptyList()).single().parts.filterIsInstance<UIMessagePart.Image>().single().url)
        file.writeBytes(Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC"))
        val returned=t.tracked(listOf(source.readTool())).single().execute(input("1"))
        assertTrue("same-ID reread replaced bound image",returned.none{it is UIMessagePart.Image})
        assertTrue(returned.any{it is UIMessagePart.Text && "变" in it.text})
        val resumed=AgentPictureTrail(thread,0,source,repo){false}.prepare(req,emptyList())
        assertTrue(resumed.single().parts.none {it is UIMessagePart.Image})
        file.writeBytes(Base64.getDecoder().decode(img.substringAfter(',')))
        assertEquals(img,t.prepare(req,emptyList()).single().parts.filterIsInstance<UIMessagePart.Image>().single().url)
    }
    @Test fun rereadingFirstPhotoKeepsPairOrderButPrioritizesTheFirstWhenMemoryIsLow()=runBlocking {
        val second="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC";val photos=listOf(message(img),message(second))
        val gallery=AgentPictures(emptyList()){photos}.snapshot()
        val thread=AgentThread(id="p",task="compare",conversationId="chat",createdAt=java.time.Instant.EPOCH,imageIds=gallery.select(input("all"))!!)
        val repo=InMemoryAgentThreadRepository();repo.insertThread(thread);val req=listOf(UIMessage.user("compare"))
        val t=AgentPictureTrail(thread,0,gallery,repo){false};val initial=t.prepare(req,emptyList())
        val read=t.tracked(listOf(gallery.readTool())).single().execute(input("1"));assertTrue(read.any{it is UIMessagePart.Image})
        val next=AgentPictureTrail(thread,0,gallery,repo){false}.prepare(req,emptyList())
        fun urls(input:List<UIMessage>)=input.flatMap {it.parts}.filterIsInstance<UIMessagePart.Image>().map {it.url}
        assertEquals("re-reading A must not reverse A and B",urls(initial),urls(next))
        val frame=agentImageFrame(next,ProviderSetting.Codex())
        assertEquals(listOf(img,second),urls(frame.outgoing(next)))
        assertEquals(listOf(img),urls(frame.outgoing(next,5L*maxOf(img.length,second.length))))
    }
}
