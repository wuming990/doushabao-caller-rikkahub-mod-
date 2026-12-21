package me.rerere.rikkahub.agent

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.agent.repo.InMemoryAgentThreadRepository
import me.rerere.rikkahub.agent.runtime.*
import me.rerere.rikkahub.agent.tools.*
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.AgentContextFeed
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.Base64
import me.rerere.ai.util.encodeBase64
import sun.misc.Unsafe

class AgentPicturesTest {
    private val raw = "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg=="
    private val pic = UIMessagePart.Image("data:image/png;base64,$raw")
    private val msg = UIMessage(role=MessageRole.USER,parts=listOf(pic))
    // A real local backend and file, no Android settings or keys. Only replace the workspace row lookup.
    private fun local(): Pair<WorkspaceRepository,java.io.File> {
        val dir = Files.createTempDirectory("agent-synthetic-").toFile()
        val manager = WorkspaceManager(dir)
        manager.ensureWorkspace("qa")
        val dao = Proxy.newProxyInstance(WorkspaceDAO::class.java.classLoader, arrayOf(WorkspaceDAO::class.java)) { _, method, args ->
            check(method.name=="getById" && args[0]=="qa")
            WorkspaceEntity("qa","qa","qa",createdAt=1L,updatedAt=1L)
        }
        val u = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible=true }.get(null) as Unsafe
        val repo = u.allocateInstance(WorkspaceRepository::class.java) as WorkspaceRepository
        for ((name,v) in mapOf("dao" to dao, "manager" to manager)) {
            WorkspaceRepository::class.java.getDeclaredField(name).apply { isAccessible=true }.set(repo,v)
        }
        return repo to manager.filesDir("qa")
    }
    @Test fun workspaceDeliversPixelsNotText() = runBlocking {
        val (repo,dir)=local()
        dir.resolve("sample.PNG").writeBytes(Base64.getDecoder().decode(raw))
        val reader=createAgentReadOnlyTools("qa",repo,1024).single { it.name=="workspace_read_file" }
        val got=reader.execute(buildJsonObject { put("path","/workspace/sample.PNG") })
        assertTrue("no image; types="+got.map { it.javaClass.simpleName },got.any { it is UIMessagePart.Image })
    }
    @Test fun historyProvidesAnImageHandle() {
        val s=AgentContextFeed.render(listOf(msg))
        assertTrue("only a placeholder, no image handle", "img_" in s && raw !in s)
    }
    @Test fun explicitStaleSelectionDoesNotStartATextOnlyTask() = runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val manager=AgentThreadManager(InMemoryAgentThreadRepository(),FakeAgentBackend(delayMillis=1,messageCount=1),scope,maxConcurrent=2)
            val t=createAgentControlTools("qa",manager).single { it.name=="spawn_agent" }
            val output=t.execute(Json.parseToJsonElement("""{"task":"check image", "image_ids":["img_not_in_conversation"]}"""))
            assertTrue("tool quietly ignored image_ids",(output.single() as UIMessagePart.Text).text.contains("error") && manager.list("qa").isEmpty())
        } finally { scope.cancel() }
    }
    private val other = UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAAD0lEQVR4nGP4/5+B4T8DAAz6Av6fcW1VAAAAAElFTkSuQmCC")
    private val last = UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwCE/wEM+gP92V8GAgAAAABJRU5ErkJggg==")
    private fun photoStory() = listOf(msg, UIMessage(role=MessageRole.ASSISTANT, parts=listOf(
        other, UIMessagePart.Tool("call","helper","{}",output=listOf(UIMessagePart.Text("secret text"),last)),
    )))
    private fun List<UIMessagePart>.urls()=filterIsInstance<UIMessagePart.Image>().map { it.url }
    private fun List<UIMessagePart>.labels()=filterIsInstance<UIMessagePart.Text>().joinToString { it.text }
    private fun args(vararg ids:String)=buildJsonObject { putJsonArray("image_ids"){ids.forEach { add(it) }} }
    private fun gallery(story:List<UIMessage> = photoStory())=AgentPictures(emptyList()) { story }
    @Test fun inventoryContainsNoBytesPathsOrParentText() = runBlocking {
        val list=gallery().readTool().execute(buildJsonObject {})
        assertTrue(list.urls().isEmpty()); val s=list.labels()
        assertTrue("img_" in s && "3" in s && "tool" in s)
        assertFalse(raw in s || "secret text" in s || "data:" in s)
    }
    @Test fun originalAndToolPicturesHaveUsableHandlesEvenWithNoWorkspace() = runBlocking {
        val story=photoStory();val feed=AgentContextFeed.render(story)
        val keys=Regex("img_[a-f0-9]+").findAll(feed).map { it.value }.toList()
        assertEquals(3,keys.distinct().size); assertFalse(raw in feed)
        val results=gallery(story).readTool().execute(args(keys[2],keys[0]))
        assertEquals(listOf(last.url,pic.url),results.urls());assertFalse(raw in results.labels())
    }
    @Test fun allKeepsSourceOrderAndDoesNotDependOnTheTextWindow() = runBlocking {
        val a=gallery();val calls=a.readTool()
        assertEquals(listOf(pic.url,other.url,last.url),calls.execute(args("all")).urls())
        assertEquals(listOf(last.url),calls.execute(args("latest")).urls())
        assertEquals(listOf(pic.url),calls.execute(args("last_user")).urls())
        assertEquals(listOf(other.url,pic.url),calls.execute(args("2","1","2")).urls())
    }
    @Test fun latestUserPhotoGroupIsNotTheLastGeneratedPicture() = runBlocking {
        val story=photoStory()+msg.copy(id=kotlin.uuid.Uuid.random(),parts=listOf(other,pic))+UIMessage.user("which one?")
        assertEquals(listOf(other.url,pic.url),gallery(story).readTool().execute(args("last_user")).urls())
    }
    @Test fun noRoleOrCountCutoffInAnExplicitVisualRequest()=runBlocking {
        val story=(1..65).map { msg.copy(id=kotlin.uuid.Uuid.random()) }
        val book=gallery(story);val keys=book.select(args("all"))!!
        assertEquals(65, keys.distinct().size)
        for (role in me.rerere.rikkahub.agent.model.AgentRole.entries) {
            val t=me.rerere.rikkahub.agent.model.AgentThread(conversationId="A",task="review",role=role,createdAt=java.time.Instant.EPOCH,imageIds=keys)
            val input=buildAgentInputMessages(t,emptyList(),false)
            assertEquals(65,book.attach(input,t.imageIds).first { it.role==MessageRole.USER }.parts.urls().size)
            assertTrue(input.all { it.parts.urls().isEmpty() })
        }
    }
    @Test fun idNotReboundIfImageWasDeletedReorderedOrEdited() = runBlocking {
        var source=listOf(msg);val book=AgentPictures(emptyList()) { source };val ids=book.select(args("latest"))!!
        source=listOf(msg.copy(parts=listOf(last)))
        val got=book.readTool().execute(args(ids.single()))
        assertTrue(got.urls().isEmpty() && "error" in got.labels())
        val direct=book.attach(listOf(UIMessage.user("compare")),ids).single()
        assertTrue(direct.parts.urls().isEmpty() && "未" in direct.toText())
        source=emptyList();assertTrue(book.readTool().execute(args("all")).urls().isEmpty())
    }
    @Test fun listAndReadNeverInterpretASuppliedConversationOrLocalPath() = runBlocking {
        val evil=msg.copy(parts=listOf(UIMessagePart.Text(pic.url),UIMessagePart.Image("file:///private/not-allowed.png")))
        val book=gallery(listOf(evil));val got=book.readTool().execute(args("all"))
        assertTrue(got.urls().isEmpty());assertFalse("private" in got.labels());assertFalse(raw in got.labels())
        assertTrue(book.readTool().execute(args("/upload/other.png")).urls().isEmpty())
    }
    @Test fun attachmentAndWorkspaceImageAppearWithoutNewManagedFile()=runBlocking {
        val (repo,dir)=local();val img=dir.resolve("附 图.png");img.writeBytes(Base64.getDecoder().decode(raw))
        val book=AgentPictures(listOf(dir)) { listOf(msg.copy(parts=listOf(UIMessagePart.Image(img.toURI().toASCIIString())))) }
        val fromChat=book.readTool().execute(args("all"));assertEquals(listOf(pic.url),fromChat.urls())
        val read=createAgentReadOnlyTools("qa",repo).single { it.name=="workspace_read_file" }
        assertEquals(listOf(pic.url),read.execute(buildJsonObject { put("path",img.name) }).urls())
        assertEquals(listOf(img.name),dir.list()!!.toList())
        assertEquals(raw,Base64.getEncoder().encodeToString(img.readBytes()))
    }
    @Test fun fileAccessStillCannotLeaveBoundFilesArea()=runBlocking {
        val (repo,dir)=local();val outside=dir.parentFile.resolve("escape.png");outside.writeBytes(Base64.getDecoder().decode(raw))
        val read=createAgentReadOnlyTools("qa",repo).single { it.name=="workspace_read_file" }
        Files.createSymbolicLink(dir.resolve("out.png").toPath(),outside.toPath())
        for (path in listOf("../escape.png","out.png")) {
            val got=runCatching { read.execute(buildJsonObject { put("path",path) }) }.getOrNull()
            assertTrue(got==null || got.urls().isEmpty())
        }
    }
    @Test fun jpegStaysAnImageAcrossOneKilobyteTextLimit()=runBlocking {
        val (repo,dir)=local();val file=dir.resolve("real.jPeG")
        val image=java.awt.image.BufferedImage(170,120,java.awt.image.BufferedImage.TYPE_INT_RGB)
        for(x in 0 until image.width) for(y in 0 until image.height) image.setRGB(x,y,(x*991)*(y+5))
        assertTrue(javax.imageio.ImageIO.write(image,"jpeg",file));assertTrue(file.length()>1024)
        val reader=withSmallAgentOutputLimit(createAgentReadOnlyTools("qa",repo,1024),1024).single { it.name=="workspace_read_file" }
        val out=reader.execute(buildJsonObject { put("path",file.name) })
        val uri=out.urls().single();assertTrue(uri.startsWith("data:image/jpeg;base64,"));assertArrayEquals(file.readBytes(),Base64.getDecoder().decode(uri.substringAfter(',')))
        val rendered=renderAgentMessageContent(UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Tool("c","workspace_read_file","{}",out))))
        assertFalse("data:image" in rendered);assertTrue("real.jPeG" in rendered)
    }
    @Test fun workspaceTextStillUsesLineSlicesAndCorruptPngIsNotGarbage()=runBlocking {
        val (repo,dir)=local();dir.resolve("not.png").writeText("not an image");dir.resolve("abc.txt").writeText("one\ntwo\nthree")
        val tool=createAgentReadOnlyTools("qa",repo,1024).single { it.name=="workspace_read_file" }
        val s=tool.execute(buildJsonObject { put("path","abc.txt");put("start_line",2) }).labels()
        assertTrue("two" in s && "one" !in s)
        val bad=tool.execute(buildJsonObject { put("path","not.png") });assertTrue("error" in bad.labels() && bad.urls().isEmpty());assertFalse("not an image" in bad.labels())
    }
    @Test fun readCancellationIsNotAReasonToRetry()=runBlocking {
        val abort=AgentPictures(emptyList()){ throw CancellationException("stop") }
        val problem=runCatching { abort.readTool().execute(args("latest")) }.exceptionOrNull()
        assertTrue(problem is CancellationException)
    }
    @Test fun ordinaryTextSelectionAttachesNothingAndDoesNotReadParent()=runBlocking {
        val never=AgentPictures(emptyList()){ error("retrieved parent") };val text=listOf(UIMessage.user("plain"))
        assertNull(never.select(buildJsonObject{}));assertSame(text,never.attach(text,emptyList()))
    }
    @Test fun noHiddenImageCapWhenInventoryNeedsAnotherPage()=runBlocking {
        val story=(1..180).map { msg.copy(id=kotlin.uuid.Uuid.random()) };val book=gallery(story)
        val tool=withSmallAgentOutputLimit(listOf(book.readTool()),1024).single()
        val page=tool.execute(buildJsonObject {put("offset",178);put("limit",2) }).labels()
        assertTrue("179" in page && "180" in page && "img_" in page)
        assertEquals(1,tool.execute(args("180")).urls().size)
    }
    @Test fun historyImageOnlyDocumentAndToolsDoNotLeakTextInGallery()=runBlocking {
        val doc=UIMessagePart.Document(pic.url,"private.png","image/png")
        val book=gallery(listOf(msg.copy(parts=listOf(doc,UIMessagePart.Text("other data")))))
        assertEquals(listOf(pic.url),book.readTool().execute(args("all")).urls())
        val desc=book.readTool().execute(buildJsonObject {}).labels(); assertFalse("private" in desc || "other data" in desc)
    }
    @Test fun dataUrlsUseCorrectEncodingInBothProviderForms()=runBlocking {
        val clip=gallery().readTool().execute(args("1")).filterIsInstance<UIMessagePart.Image>().single()
        assertEquals(raw,clip.encodeBase64(false).getOrThrow().base64)
        assertEquals(pic.url,clip.encodeBase64().getOrThrow().base64)
        assertEquals(pic.url,pic.encodeBase64(false).getOrThrow().base64)
    }
    @Test fun resumeKeepsTaskPicturesSeparateFromPartialAndContinue()=runBlocking {
        val book=gallery();val selected=book.select(args("2"))!!
        val thread=me.rerere.rikkahub.agent.model.AgentThread(conversationId="demo",task="check",createdAt=java.time.Instant.EPOCH)
        val msgs=buildAgentInputMessages(thread,emptyList(),true,checkpoint="prior output")
        val sent=book.attach(msgs,selected)
        assertEquals(listOf(other.url),sent[1].parts.urls());assertEquals(msgs.drop(2),sent.drop(2));assertEquals(msgs.first(),sent.first())
    }
    @Test fun onDemandListingDoesNotDependOnFullTranscriptOrMemoryPermission()=runBlocking {
        val book=gallery();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val manager=AgentThreadManager(InMemoryAgentThreadRepository(),FakeAgentBackend(delayMillis=1,messageCount=1),scope,maxConcurrent=4)
            val t=createAgentControlTools("qa",manager,pictures=book).associateBy { it.name }
            assertTrue("img_" in t.getValue("list_agent_images").execute(buildJsonObject {}).labels())
            val call=t.getValue("spawn_agent");val result=call.execute(Json.parseToJsonElement("""{"task":"pick","image_ids":["2"]}"""))
            val key=Json.parseToJsonElement(result.labels()).jsonObject.getValue("thread_id").jsonPrimitive.content
            val thread=manager.thread(key)!!;assertNull(thread.contextSummary);assertEquals(book.select(args("2")),thread.imageIds)
            assertFalse(raw in thread.toString());assertEquals(listOf(other.url),book.attach(listOf(UIMessage.user("verify")),thread.imageIds).single().parts.urls())
        } finally { scope.cancel() }
    }
    @Test fun fallbackReceivesTheSameImageAsUserMediaWithoutRerunningTheTool()=runBlocking {
        val out=gallery().readTool().execute(args("1"))
        val tool=UIMessagePart.Tool("call","read_conversation_images","{}",output=out)
        val assistant=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(tool))
        val before=listOf(UIMessage.user("check"), assistant)
        val frame=agentImageFrame(before,me.rerere.ai.provider.ProviderSetting.OpenAI())
        val sent=frame.outgoing(before)
        assertEquals(listOf(pic.url),sent.last().parts.urls());assertEquals(MessageRole.USER,sent.last().role)
        assertEquals(1,sent.sumOf{it.getTools().size});assertTrue(sent[1].getTools().single().isExecuted)
        assertEquals(listOf(pic.url),assistant.getTools().single().output.urls())
        assertTrue(sent[1].getTools().single().output.urls().isEmpty())
    }
    @Test fun taskPictureIsNotLostToShortAssistantWindowOrAddedTwice()=runBlocking {
        val book=gallery();val full=book.attach(listOf(UIMessage.user("first")),book.select(args("1"))!!)
        val view=agentImageFrame(full,me.rerere.ai.provider.ProviderSetting.Codex())
        val tail=UIMessage.assistant("next")
        val sent=view.outgoing(listOf(tail)); assertEquals(full+tail,sent)
        assertEquals(sent,view.outgoing(sent));assertEquals(listOf(pic.url),sent.flatMap{it.parts.urls()})
    }
    @Test fun followUpCanKeepReplaceAndClearTheSelectedImages()=runBlocking {
        val book=gallery();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val manager=AgentThreadManager(InMemoryAgentThreadRepository(),FakeAgentBackend(delayMillis=1,messageCount=1),scope,maxConcurrent=2)
            val tools=createAgentControlTools("qa",manager,pictures=book).associateBy { it.name }
            val job=tools.getValue("spawn_agent").execute(Json.parseToJsonElement("""{"task":"see","image_ids":["1"]}"""))
            val id=Json.parseToJsonElement(job.labels()).jsonObject.getValue("thread_id").jsonPrimitive.content
            assertEquals(book.select(args("1")),manager.awaitTurn("qa",id,0,5000)!!.imageIds)
            for ((turn,selection) in listOf(null,args("3"),args()).withIndex()) {
                val request=buildJsonObject {
                    put("thread_id",id);put("expected_turn",turn);put("instruction","next $turn")
                    if(selection!=null) put("image_ids",selection.getValue("image_ids"))
                }
                val ack=tools.getValue("follow_up_agent").execute(request)
                assertEquals(true,Json.parseToJsonElement(ack.labels()).jsonObject["ok"]?.jsonPrimitive?.boolean)
                val done=manager.awaitTurn("qa",id,turn+1,5000)!!
                assertEquals(book.select(selection?:args("1")),done.imageIds)
            }
        } finally {scope.cancel()}
    }
    @Test fun eachPipelineStageCanUseItsOwnSelection()=runBlocking {
        val book=gallery();val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val manager=AgentThreadManager(InMemoryAgentThreadRepository(),FakeAgentBackend(delayMillis=1,messageCount=1),scope,maxConcurrent=2)
            val t=createAgentControlTools("qa",manager,pictures=book).single{it.name=="run_agent_pipeline"}
            val response=t.execute(Json.parseToJsonElement("""{"image_ids":["1"],"stages":[{"task":"one"},{"task":"two","image_ids":["2"]},{"task":"three","image_ids":[]}]}"""))
            assertTrue(response.labels(),Json.parseToJsonElement(response.labels()).jsonObject.getValue("completed").jsonPrimitive.boolean)
            val rows=manager.list("qa").associateBy{it.task}
            assertEquals(book.select(args("1")),rows.getValue("one").imageIds)
            assertEquals(book.select(args("2")),rows.getValue("two").imageIds)
            assertTrue(rows.getValue("three").imageIds.isEmpty())
        } finally {scope.cancel()}
    }
    @Test fun explicitlyViewExtensionlessImagesOrReadSvgSource()=runBlocking {
        val (repo,dir)=local();dir.resolve("binary").writeBytes(Base64.getDecoder().decode(raw))
        dir.resolve("file.svg").writeText("<svg></svg>")
        val t=createAgentReadOnlyTools("qa",repo).single {it.name=="workspace_read_file"}
        assertEquals(listOf(pic.url),t.execute(buildJsonObject {put("path","binary");put("as_image",true)}).urls())
        assertTrue("svg" in t.execute(buildJsonObject {put("path","file.svg");put("as_image",false)}).labels())
    }
    @Test fun missingReferencePreventsTheWholePipelineBeforeAnyStageStarts()=runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val manager=AgentThreadManager(InMemoryAgentThreadRepository(),FakeAgentBackend(delayMillis=1,messageCount=1),scope,maxConcurrent=2)
            val t=createAgentControlTools("qa",manager,pictures=gallery()).single { it.name=="run_agent_pipeline" }
            val response=t.execute(Json.parseToJsonElement("""{"stages":[{"task":"ok"},{"task":"unknown","image_ids":["img_missing"]}]}"""))
            assertTrue("error" in response.labels());assertTrue(manager.list("qa").isEmpty())
        } finally {scope.cancel()}
    }
    @Test fun resumingWorkspaceReadUsesSameFileNotAChangedImageOrOtherTools()=runBlocking {
        val (repo,dir)=local();val file=dir.resolve("pic.png");file.writeBytes(Base64.getDecoder().decode(raw))
        val thread=me.rerere.rikkahub.agent.model.AgentThread(id="id",conversationId="A",task="check",workspaceId="qa",createdAt=java.time.Instant.EPOCH)
        val saved=InMemoryAgentThreadRepository();saved.insertThread(thread)
        val read=createAgentReadOnlyTools("qa",repo).single {it.name=="workspace_read_file"}
        val recorded=AgentPictureTrail(thread,0,gallery(),saved){true}.tracked(listOf(read)).single()
        val got=recorded.execute(buildJsonObject {put("path","pic.png")});assertEquals(listOf(pic.url),got.urls())
        val snapshot=buildAgentInputMessages(thread,emptyList(),true,checkpoint="first half")
        suspend fun retry(allowed:Boolean):List<UIMessage> = AgentPictureTrail(thread,0,gallery(),saved){allowed}.prepare(snapshot,listOf(read))
        assertEquals(listOf(pic.url),retry(true).flatMap {it.parts.urls()})
        assertTrue(retry(false).flatMap{it.parts.urls()}.isEmpty())
        file.writeBytes(Base64.getDecoder().decode(other.url.substringAfter(',')))
        val changed=retry(true); assertTrue(changed.flatMap{it.parts.urls()}.isEmpty());assertTrue("未替换" in changed[1].toText())
        assertEquals(snapshot.drop(2),changed.drop(2))
    }
    @Test fun sameTaskRestartCanSeeRequestedPhotoWhileAnotherTaskCannot()=runBlocking {
        val book=gallery();val full=book.snapshot()
        val thread=me.rerere.rikkahub.agent.model.AgentThread(id="one",conversationId="A",task="check",imageScope=full.scope,createdAt=java.time.Instant.EPOCH)
        val second=thread.copy(id="two")
        val repo=InMemoryAgentThreadRepository();repo.insertThread(thread);repo.insertThread(second)
        val tracked=AgentPictureTrail(thread,0,full,repo){false}.tracked(listOf(full.readTool())).single()
        assertEquals(listOf(pic.url,last.url),tracked.execute(args("1","3")).urls())
        for (t in listOf(thread,second)) {
            val retry=AgentPictureTrail(t,0,full,repo){false}.prepare(buildAgentInputMessages(t,emptyList(),true,checkpoint="history"),emptyList())
            assertEquals(if (t==thread) listOf(pic.url,last.url) else emptyList<String>(),retry.flatMap {it.parts.urls()})
        }
        val stored=repo.pictureReads("one","one:v1070:visual-reads")!!
        assertFalse(raw in stored || "data:" in stored)
    }
}
