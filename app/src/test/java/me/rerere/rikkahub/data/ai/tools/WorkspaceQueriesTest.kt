package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.dao.WorkspaceDAO
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import sun.misc.Unsafe
import java.io.File
import me.rerere.workspace.*
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WorkspaceQueriesTest {
    @get:Rule val tmp = TemporaryFolder()
    private val commands = mutableListOf<String>()
    // Translate only the synthetic mount. Run the actual write script and parse its real result.
    private val runner = object : WorkspaceShellRunner {
        override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
            commands += context.command
            val cmd = context.command.replace("/workspace/", context.filesDir.absolutePath + "/")
            val result = HostShellRunner().execute(context.copy(command=cmd))
            return result.copy(stdout=result.stdout.replace(context.filesDir.absolutePath + "/","/workspace/"))
        }
    }
    private val manager by lazy { WorkspaceManager(tmp.newFolder(),shellRunner=runner).also { it.ensureWorkspace("qa") } }
    private val dir: File get() = manager.filesDir("qa")
    private var row = WorkspaceEntity("qa", "test", "qa", "READY", 1L, 1L)
    private var lookups = 0
    private val repo by lazy {
        val dao = Proxy.newProxyInstance(WorkspaceDAO::class.java.classLoader, arrayOf(WorkspaceDAO::class.java)) { _, method, args ->
            check(method.name == "getById" && args[0] == row.id)
            lookups++
            row
        }
        val u = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        (u.allocateInstance(WorkspaceRepository::class.java) as WorkspaceRepository).also { result ->
            for ((key, value) in mapOf("dao" to dao, "manager" to manager)) {
                WorkspaceRepository::class.java.getDeclaredField(key).apply { isAccessible = true }.set(result, value)
            }
        }
    }
    private suspend fun tools() = createPrimaryWorkspaceTools("qa", repo)
    private suspend fun call(name: String, path: String, vararg opts: Pair<String, Any>): JsonObject {
        val tool = tools().singleOrNull { it.name == "workspace_$name" } ?: throw AssertionError("missing $name")
        val request = buildJsonObject {
            put("path", "/workspace/$path")
            for ((key, v) in opts) put(key, when (v) {
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            })
        }
        lookups = 0
        val text = (tool.execute(request).single() as UIMessagePart.Text).text
        assertTrue("page too large for the chat", text.length <= 32768)
        return Json.parseToJsonElement(text).jsonObject
    }
    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }
    @Test fun oldReadStillWorksInOneLookup() = runBlocking {
        dir.resolve("x").writeText("a\nb\n")
        assertEquals("a\nb\n", call("read_file", "x").value("text"))
        assertEquals(1, lookups)
    }
    @Test fun allNewQueriesRespectTheReadApproval() = runBlocking {
        row = row.copy(toolApprovals = """{"workspace_read_file":true}""")
        val keys = setOf("read_lines", "list_files", "find_files", "search_text", "stat", "archive").map { "workspace_$it" }
        val primary = tools().filter { it.name in keys }
        assertEquals(keys.toSet(), primary.map { it.name }.toSet())
        assertTrue(primary.all { it.needsApproval(JsonObject(emptyMap())) })
        assertTrue(createWorkspaceTools("qa", repo).none { it.name in keys })
    }
    @Test fun remoteNeverOffersLocalShortcuts() = runBlocking {
        row = row.copy(type = "SSH")
        assertEquals(listOf("workspace_read_file", "workspace_shell", "workspace_publish_file"), tools().map { it.name })
    }
    @Test fun fileAndDirectoryInfoWithoutStartingShell() = runBlocking {
        dir.resolve("small").writeText("abc")
        assertEquals("3", call("stat", "small").value("size_bytes"))
        assertEquals("directory", call("stat", "").value("type"))
    }
    @Test fun pagesOfNamesAreStableAndNestedFindIsDistinctFromListing() = runBlocking {
        dir.resolve("sub").mkdir(); dir.resolve("sub/test.kt").writeText("test")
        dir.resolve("first.kt").writeText("first"); dir.resolve("x.txt").createNewFile()
        val list = call("list_files", "", "limit" to 2)
        val rest = call("list_files", "", "limit" to 2, "cursor" to list.value("next_cursor"))
        assertEquals(listOf("/workspace/first.kt", "/workspace/sub", "/workspace/x.txt"), (list.items()+rest.items()).map { it.value("path") })
        assertEquals("false",rest.value("has_more"))
        assertEquals(listOf("/workspace/first.kt", "/workspace/sub/test.kt"), call("find_files", "", "pattern" to "*.kt").items().map { it.value("path") })
    }
    @Test fun tailAndRangeHandleMixedLineEndings() = runBlocking {
        dir.resolve("test").writeText("start\r\n二\rthree\nend\n")
        assertEquals("二\nthree",call("read_lines", "test", "start_line" to 2,"line_count" to 2).value("text"))
        assertEquals("three\nend",call("read_lines", "test", "tail_lines" to 2).value("text"))
        dir.resolve("test").writeText("start\nnew")
        assertEquals("new",call("read_lines", "test", "tail_lines" to 1).value("text"))
    }
    @Test fun partialLongLineContinuesWithoutLosingUnicodeOrRescanningStaleText() = runBlocking {
        val text = "🧁a\t".repeat(12000)
        dir.resolve("book").writeText(text)
        var page=call("read_lines","book"); val all=StringBuilder(page.value("text"));var pages=1
        while (page.value("has_more")=="true") {
            check(++pages<55); page=call("read_lines","book","cursor" to page.value("next_cursor")); all.append(page.value("text"))
        }
        assertTrue(pages>1); assertEquals(text, all.toString())
    }
    @Test fun largeTextTailCanBeSearchedAndReadPastLegacyLimit() = runBlocking {
        dir.resolve("log").bufferedWriter().use { out -> repeat(9000) {out.write("z".repeat(1024)+"\n")}; out.write("最后一行 abc") }
        assertEquals("9001",call("search_text","log","query" to "最后一行").items().single().value("line"))
        assertEquals("最后一行 abc",call("read_lines","log","tail_lines" to 1).value("text"))
    }
    @Test fun searchesMultipleWordsEvenAcrossChunkBoundaries() = runBlocking {
        dir.resolve("z").writeText(" ".repeat(8191)+"needle\nxxxx\nbird\nneedle bird")
        val q=JsonArray(listOf(JsonPrimitive("needle"),JsonPrimitive("bird")))
        val data=call("search_text","","queries" to q)
        assertEquals(listOf("1","3","4"),data.items().map { it.value("line") })
        assertTrue(data.items().first().value("text").contains("needle"))
    }
    @Test fun searchContinuesPastOneHundredAndShowsChangedContents() = runBlocking {
        val f=dir.resolve("many");f.writeText("frog\n".repeat(123))
        val first=call("search_text","many","query" to "frog","limit" to 100)
        assertEquals(100, first.items().size);assertEquals("true",first.value("has_more"))
        val last=call("search_text","many","query" to "frog","cursor" to first.value("next_cursor"))
        assertEquals(23,last.items().size);assertEquals("123",last.items().last().value("line"))
        val stamp=f.lastModified(); f.writeText("tree\n".repeat(123));f.setLastModified(stamp)
        assertEquals(0,call("search_text","many","query" to "frog").items().size)
    }
    @Test fun linksAndBinaryFilesAreNotReportedAsAnExhaustiveMiss() = runBlocking {
        val outside=tmp.newFile().apply {writeText("secret")}
        Files.createSymbolicLink(dir.resolve("ref").toPath(),outside.toPath())
        dir.resolve("raw").writeBytes(byteArrayOf(0,1,2))
        val p=call("search_text","","query" to "secret")
        assertTrue(p.items().isEmpty());assertEquals("2",p.value("skipped"))
        assertTrue(runCatching { call("read_lines","ref") }.isFailure)
        assertTrue(runCatching { call("stat","../outside") }.isFailure)
    }
    @Test fun apkInspectionDoesNotExtractOrExecute() = runBlocking {
        ZipOutputStream(dir.resolve("data.apk").outputStream()).use { out ->
            listOf("AndroidManifest.xml","classes.dex","lib/arm64-v8a/a.so").forEach {out.putNextEntry(ZipEntry(it));out.closeEntry()}
        }
        val data=call("archive","data.apk","limit" to 1)
        assertEquals("arm64-v8a",data.getValue("abis").jsonArray.single().jsonPrimitive.content)
        assertEquals("true",data.value("has_more"));assertEquals("3",data.value("entries"));assertEquals(1,dir.listFiles()!!.size)
    }
    @Test fun environmentUsesOneRowAndFreshInstructionsEvenForSameSizeEdits() = runBlocking {
        val id=kotlin.uuid.Uuid.random()
        row=row.copy(id=id.toString())
        val distro=manager.linuxDir("qa").resolve("etc/os-release");checkNotNull(distro.parentFile).mkdirs()
        distro.writeText("PRETTY_NAME=Sample")
        val doc=dir.resolve("AGENTS.md");doc.writeText("A-one")
        val stamp=doc.lastModified()
        val prompt=me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer(repo)
        val ctx=me.rerere.rikkahub.data.ai.transformers.TransformerContext(android.content.ContextWrapper(null),
            me.rerere.ai.provider.Model(modelId="test"),me.rerere.rikkahub.data.model.Assistant(workspaceId=id),
            me.rerere.rikkahub.data.datastore.Settings())
        suspend fun current()=prompt.transform(ctx,emptyList()).single().parts.filterIsInstance<UIMessagePart.Text>().joinToString {it.text}
        val before=current();assertTrue(before.contains("A-one"));assertTrue(before.contains("Sample"))
        assertEquals(1,lookups)
        doc.writeText("B-two");doc.setLastModified(stamp);distro.writeText("PRETTY_NAME=Second")
        val after=current();assertFalse(after.contains("A-one"));assertTrue(after.contains("B-two"));assertTrue(after.contains("Second"))
        assertEquals(2,lookups)
    }
    @Test fun outputWithTooManyNewlinesNeverBreaksTheEnvelope() = runBlocking {
        dir.resolve("empty").writeText("\n".repeat(34020))
        val output=call("read_lines","empty","line_count" to 40000)
        assertEquals("true",output.value("has_more"))
    }
    @Test fun rangePageContinuationKeepsBlankLines() = runBlocking {
        dir.resolve("blank").writeText("a\n\nb\n\nc")
        val first=call("read_lines","blank","line_count" to 2)
        assertEquals("a\n",first.value("text"))
        assertEquals("b\n\nc",call("read_lines","blank","cursor" to first.value("next_cursor")).value("text"))
    }
    @Test fun desktopPathsAndMalformedInputsCannotChooseAnotherRoot() = runBlocking {
        val tool=tools().single {it.name=="workspace_stat"}
        for (bad in listOf("relative","/workspace/../../../tmp","/sys/foo")) {
            assertTrue(runCatching {tool.execute(buildJsonObject {put("path",bad)})}.isFailure)
        }
        dir.resolve("hi").writeText("ok")
        assertTrue(runCatching {call("read_lines","hi","start_line" to -1)}.isFailure)
        assertTrue(runCatching {call("read_lines","hi","tail_lines" to 1,"start_line" to 1)}.isFailure)
        assertTrue(runCatching {call("search_text","","query" to "")}.isFailure)
    }
    @Test fun writingAndEditingUseTheOriginalShellWithExactContents() = runBlocking {
        val file="with space/a'b.txt"
        val args=buildJsonObject {put("path","/workspace/$file");put("text","first\n中文")}
        val writer=tools().single {it.name=="workspace_write_file"}
        val out=writer.execute(args).single() as UIMessagePart.Text
        assertEquals("12", Json.parseToJsonElement(out.text).jsonObject.value("sizeBytes"))
        assertEquals("first\n中文",dir.resolve(file).readText())
        assertTrue(runCatching { writer.execute(buildJsonObject {args.forEach { (k,v) -> put(k,v) };put("overwrite",false)}) }.isFailure)
        val editor=tools().single {it.name=="workspace_edit_file"}
        editor.execute(buildJsonObject {put("path","/workspace/$file");put("old_text","first");put("new_text","second")})
        assertEquals("second\n中文",dir.resolve(file).readText())
        assertEquals("second\n中文",call("read_file",file).value("text"))
        assertEquals(3,commands.size)
        assertEquals(1,Regex("stat -c").findAll(commands.first()).count())
    }
    @Test fun hugeUnbrokenLineKeepsAnEmojiAtTheSearchWindowEdge() = runBlocking {
        dir.resolve("u").writeText("a".repeat(4094)+"😁xy")
        assertEquals("1",call("search_text","u","query" to "xy").items().single().value("line"))
    }
    @Test fun neverUseAPreviousPageAfterReplacement() = runBlocking {
        val f=dir.resolve("x");f.writeText("red\nblue")
        val page=call("read_lines","x","line_count" to 1)
        f.writeText("new header\nred\nblue")
        val next=runCatching {call("read_lines","x","cursor" to page.value("next_cursor"))}
        assertTrue(next.exceptionOrNull()?.message?.contains("restart")==true)
    }
    @Test fun textSearchDoesNotMissBoundaryTermOrSymlinkOnLargeRows() = runBlocking {
        val f=dir.resolve("bench")
        f.writeText("a".repeat(1024*1024-2)+"z70end\nsecond")
        assertEquals("1",call("search_text","bench","query" to "z70end").items().single().value("line"))
        assertEquals("second",call("read_lines","bench","start_line" to 2).value("text"))
    }
    @Test fun sameSizeSameTimestampDifferentBreaksCannotReuseOldOffset() = runBlocking {
        val file=dir.resolve("x");file.writeText("abc\ndef")
        val stamp=Files.getLastModifiedTime(file.toPath())
        val page=call("read_lines","x","line_count" to 1)
        file.writeText("x\nyyyyy");Files.setLastModifiedTime(file.toPath(),stamp)
        val next=runCatching {call("read_lines","x","cursor" to page.value("next_cursor"))}
        assertTrue(next.exceptionOrNull()?.message?.contains("restart")==true || next.getOrNull()?.value("text")=="yyyyy")
    }
    @Test fun rootListingShowsMountInsteadOfHidingWorkspace() = runBlocking {
        dir.resolve("doc").writeText("hello")
        val result=tools().single {it.name=="workspace_list_files"}.execute(buildJsonObject {put("path","/")})
        assertTrue((result.single() as UIMessagePart.Text).text.contains("/workspace"))
    }
    @Test fun searchCursorInvalidatedWhenPreviousHitsShift() = runBlocking {
        val file=dir.resolve("log");file.writeText("apple 1\napple 2\napple 3")
        val page=call("search_text","log","query" to "apple","limit" to 1)
        file.writeText("apple x\napple 1\napple 2\napple 3")
        val next=runCatching {call("search_text","log","query" to "apple","cursor" to page.value("next_cursor"))}
        assertTrue(next.exceptionOrNull()?.message?.contains("restart")==true)
    }
    @Test fun searchPageOfOneLargeFileHasASeekPosition() = runBlocking {
        val file=dir.resolve("z");file.writeText("yes\r\n😀\r\n"+"x".repeat(24000)+"yes\nyes\n")
        var page=call("search_text","z","query" to "yes","limit" to 1)
        assertTrue(page.value("next_cursor").startsWith("file:"))
        val seen=mutableListOf<String>()
        while(true) {
            seen+=page.items().single().value("line")
            if(page.value("has_more")=="false") break
            check(seen.size<10)
            page=call("search_text","z","query" to "yes","limit" to 1,"cursor" to page.value("next_cursor"))
        }
        assertEquals(listOf("1","3","4"),seen)
    }
    @Test fun noDetachedCommandIsIntroducedByQuickReads() = runBlocking {
        val set=tools();assertTrue(set.none {it.name=="workspace_shell_output" || it.name=="workspace_shell_kill"})
        val params=(set.single {it.name=="workspace_shell"}.parameters() as me.rerere.ai.core.InputSchema.Obj).properties
        assertFalse(params.containsKey("run_in_background"))
    }
    @Test fun zipContinuationDoesNotRepeatItemsAndRejectsReplacement() = runBlocking {
        val f=dir.resolve("sample.zip")
        fun write(n:Int) = ZipOutputStream(f.outputStream()).use {out->
            repeat(n) {out.putNextEntry(ZipEntry("p$it"));out.closeEntry()}
        }
        write(130);val first=call("archive","sample.zip","limit" to 100)
        val rest=call("archive","sample.zip","cursor" to first.value("next_cursor"))
        assertEquals(30,rest.items().size);assertEquals("p100",rest.items().first().value("path"))
        write(140);val next=runCatching {call("archive","sample.zip","cursor" to first.value("next_cursor"))}
        assertTrue(next.exceptionOrNull()?.message?.contains("restart")==true)
    }
    @Test fun sameIdChangedRootMustNotReceiveOriginalInvocation()=runBlocking {
        val set=tools();val old=dir
        row=row.copy(root="other")
        manager.ensureWorkspace("other")
        assertTrue(runCatching {set.single {it.name=="workspace_write_file"}.execute(buildJsonObject {
            put("path","/workspace/check");put("text","wrong")
        })}.isFailure)
        assertTrue(commands.isEmpty());assertFalse(old.resolve("check").exists())
        assertFalse(manager.filesDir("other").resolve("check").exists())
    }
    @Test fun existingToolCannotSwitchToAnotherRemoteTarget()=runBlocking {
        row=row.copy(type="SSH",sshConfig="first")
        val old=tools();row=row.copy(sshConfig="second")
        val failed=runCatching {old.single {it.name=="workspace_shell"}.execute(buildJsonObject {put("command","printf ok")})}.exceptionOrNull()
        assertTrue(failed?.message?.contains("工作区已变化")==true)
    }
    @Test fun recursiveRootDoesNotCollectOtherConversationsOutput()=runBlocking {
        val folder=tmp.newFolder()
        folder.resolve("previous.txt").writeText("otherchat")
        val value=queryWorkspace(manager.linuxDir("qa"),"workspace_search_text","/",buildJsonObject {put("query","otherchat")},mapOf("/tool_outputs" to folder))
        val page=Json.parseToJsonElement(value).jsonObject
        assertTrue(page.items().isEmpty());assertTrue(page.value("skipped").toInt()>=1)
    }
    @Test fun noSpecialFileReachesAnOpeningCallback() {
        val file=File("/dev/null");var reached=false
        runCatching {file.withStablePath {reached=true}}
        assertFalse(reached)
    }
    @Test fun recursiveRootSkipsSharedPublishedAttachmentsButExplicitPathStillWorks()=runBlocking {
        val folder=tmp.newFolder()
        folder.resolve("foo.txt").writeText("otherchat")
        val args=buildJsonObject {put("query","otherchat")}
        val value=queryWorkspace(manager.linuxDir("qa"),"workspace_search_text","/",args,mapOf("/upload" to folder))
        val page=Json.parseToJsonElement(value).jsonObject
        assertTrue(page.items().isEmpty());assertTrue(page.value("skipped").toInt()>=1)
        val explicit=Json.parseToJsonElement(queryWorkspace(folder,"workspace_search_text","/upload",args)).jsonObject
        assertEquals("/upload/foo.txt",explicit.items().single().value("path"))
    }
    @Test fun unreadableChildDoesNotHideTheOtherResults()=runBlocking {
        dir.resolve("aaa").writeText("needle")
        dir.resolve("bbb").writeBytes(byteArrayOf(-1,-1))
        dir.resolve("ccc").writeText("other needle")
        val data=call("search_text","","query" to "needle")
        assertEquals("1",data.value("skipped"));assertEquals(2,data.items().size)
    }
}
