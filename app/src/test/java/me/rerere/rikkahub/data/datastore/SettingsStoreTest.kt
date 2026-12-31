package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.ReasoningLevel
import me.rerere.rikkahub.data.ai.ReplyPromptPart
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class SettingsStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 这些测试靠卡住读写来排时序，出问题时表现为一直挂着
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private var opened: OpenedStore? = null

    @After
    fun tearDown() {
        runBlocking { opened?.close() }
    }

    // 同一个文件同一时间只能有一个 DataStore，重新打开前先关掉上一个
    private suspend fun open(loadGate: CompletableDeferred<Unit>? = null): OpenedStore {
        opened?.close()
        return OpenedStore(File(temp.root, "settings.preferences_pb"), loadGate).also { opened = it }
    }

    private suspend fun reopened(): Settings = open().store.awaitLoaded()

    @Test
    fun `first prompt save must not roll back an assistant switch committed while writing`() = runBlocking {
        val instance = open()
        val store = instance.store
        val old = store.awaitLoaded()
        val otherId = old.assistants.first { it.id != old.assistantId }.id
        val release = CompletableDeferred<Unit>()
        instance.disk.writeGate = release
        val save = launch { store.saveReplyPrompt(ReplyPromptPart.COMMON, "保留最新状态") }
        instance.disk.writeStarted.await()
        // A concurrent assistant switch finishes its own disk transaction before this write.
        instance.disk.writeGate = null
        try {
            store.updateAssistant(otherId)
        } finally {
            release.complete(Unit)
        }
        save.join()
        assertEquals(otherId, store.settingsFlow.value.assistantId)
        val persisted = reopened()
        assertEquals(otherId, persisted.assistantId)
        assertEquals("保留最新状态", persisted.replySummaryCommon)
    }

    @Test
    fun `a failed prompt write is not made active or saved by the next unrelated edit`() = runBlocking {
        val instance = open()
        val store = instance.store
        val part = ReplyPromptPart.COMMON
        store.saveReplyPrompt(part, "已保存规则")
        instance.disk.failOnce = true
        val failed = runCatching { store.saveReplyPrompt(part, "失败的草稿") }
        assertEquals(true, failed.exceptionOrNull() is java.io.IOException)
        assertEquals("已保存规则", part.text(store.settingsFlow.value))
        store.update { it.copy(titlePrompt = "new title") }
        assertEquals("已保存规则", part.text(reopened()))
    }

    @Test
    fun `other changes during a slow save survive and prompt is published only when written`() = runBlocking {
        val instance = open()
        val store = instance.store
        val part = ReplyPromptPart.BODY
        store.awaitLoaded()
        val before = part.text(store.settingsFlow.value)
        val gate = CompletableDeferred<Unit>()
        instance.disk.writeGate = gate
        val save = launch(start = CoroutineStart.UNDISPATCHED) { store.saveReplyPrompt(part, "新正文指令") }
        instance.disk.writeStarted.await()
        val whileWriting = part.text(store.settingsFlow.value)
        val other = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(titlePrompt="other value") } }
        gate.complete(Unit)
        save.join(); other.join()
        assertEquals(before, whileWriting)
        val written = reopened()
        assertEquals("新正文指令", part.text(written))
        assertEquals("other value", written.titlePrompt)
    }

    @Test
    fun `single reply rules survive disk restart and resetting just one part`() = runBlocking {
        val store = open().store
        val before = store.awaitLoaded()
        store.saveReplyPrompt(ReplyPromptPart.COMMON, "保留错误码\n保留版本号")
        store.saveReplyPrompt(ReplyPromptPart.TOOLS, "仅工具")
        store.saveReplyPrompt(ReplyPromptPart.BODY, "含正文")
        store.update { it.copy(titlePrompt = "独立标题") }
        val read = reopened()
        assertEquals("保留错误码\n保留版本号", read.replySummaryCommon)
        assertEquals("仅工具", read.replySummaryTools)
        assertEquals("含正文", read.replySummaryBody)
        assertEquals(before.compressPrompt, read.compressPrompt)
        checkNotNull(opened).store.saveReplyPrompt(ReplyPromptPart.TOOLS, ReplyPromptPart.TOOLS.defaultText)
        val reset = reopened()
        assertEquals("", reset.replySummaryTools)
        assertEquals(read.replySummaryCommon, reset.replySummaryCommon)
        assertEquals(read.replySummaryBody, reset.replySummaryBody)
        assertEquals("独立标题", reset.titlePrompt)
    }

    @Test
    fun `subagent reasoning is independent and survives real disk reload`() = runBlocking {
        val store = open().store
        store.update { settings ->
            settings.copy(assistants = settings.assistants.map { it.copy(reasoningLevel = ReasoningLevel.LOW) })
        }
        store.update { it.copy(agentReasoningLevel = ReasoningLevel.MAX) }

        val fromDisk = reopened()
        assertEquals(ReasoningLevel.MAX, fromDisk.agentReasoningLevel)
        assertEquals(ReasoningLevel.LOW, fromDisk.getCurrentAssistant().reasoningLevel)

        checkNotNull(opened).store.update { it.copy(agentReasoningLevel = null) }
        val cleared = reopened()
        assertEquals(null, cleared.agentReasoningLevel)
        assertEquals(ReasoningLevel.LOW, cleared.getCurrentAssistant().reasoningLevel)
    }

    @Test
    fun `typing faster than the disk can write loses no keystroke`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "") }
        opened.disk.writeDelayMillis = 20

        val typing = "hello world".map { char ->
            // 和输入框一样：在当前显示的值后面追加，不等上一次写盘
            val shown = store.settingsFlow.value.titlePrompt
            launch(start = CoroutineStart.UNDISPATCHED) {
                store.update { it.copy(titlePrompt = shown + char) }
            }.also { delay(5) }
        }
        typing.joinAll()

        assertEquals("hello world", store.settingsFlow.value.titlePrompt)
        assertEquals("hello world", reopened().titlePrompt)
    }

    @Test
    fun `concurrent updates are all applied`() = runBlocking {
        val store = open().store
        store.update { it.copy(webServerPort = 0) }

        (1..8).map {
            launch(Dispatchers.Default) {
                repeat(50) { store.update { it.copy(webServerPort = it.webServerPort + 1) } }
            }
        }.joinAll()

        assertEquals(400, store.settingsFlow.value.webServerPort)
        assertEquals(400, reopened().webServerPort)
    }

    @Test
    fun `changes made during a slow write are flushed in a single write`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        val first = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = 9001) } }
        while (opened.disk.writes.get() == 0) delay(1)
        val rest = (9002..9050).map { port ->
            launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = port) } }
        }
        gate.complete(Unit)
        (rest + first).joinAll()

        assertEquals(2, opened.disk.writes.get())
        assertEquals(9050, store.settingsFlow.value.webServerPort)
        assertEquals(9050, reopened().webServerPort)
    }

    @Test
    fun `fields that did not change are not rewritten`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "first") }
        // 绕过 store 直接改盘上的值：之后的写入如果把没变的字段也重写一遍，它就会被内存里的值盖回去
        opened.disk.edit { it[SettingsStore.OCR_PROMPT] = "on disk" }

        store.update { it.copy(titlePrompt = "second") }

        val stored = opened.disk.data.first()
        assertEquals("second", stored[SettingsStore.TITLE_PROMPT])
        assertEquals("on disk", stored[SettingsStore.OCR_PROMPT])
    }

    @Test
    fun `values repaired while loading are written back by the next update`() = runBlocking {
        // 盘上留着一个越界的下标，读盘时会被收回 0。它必须跟着下一次写入落盘，
        // 否则以后搜索服务变多、这个下标重新落在范围内时，重启后选中的服务会悄悄变掉
        open().disk.edit { it[SettingsStore.SEARCH_SELECTED] = 3 }
        val opened = open()
        val store = opened.store
        assertEquals(0, store.awaitLoaded().searchServiceSelected)

        store.update { it.copy(titlePrompt = "anything") }

        assertEquals(0, opened.disk.data.first()[SettingsStore.SEARCH_SELECTED])
    }

    @Test
    fun `objects that an update did not touch keep their identity`() = runBlocking {
        val store = open().store
        val before = store.awaitLoaded()

        store.update { it.copy(titlePrompt = "anything") }

        val after = store.settingsFlow.value
        assertSame(before.providers, after.providers)
        assertSame(before.assistants, after.assistants)
    }

    @Test
    fun `update issued before settings are loaded is applied on top of the stored settings`() = runBlocking {
        open().store.update { it.copy(titlePrompt = "custom") }

        val gate = CompletableDeferred<Unit>()
        val store = open(loadGate = gate).store
        val assistantId = DEFAULT_ASSISTANTS.last().id
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.selectAssistant(assistantId) }
        val loadedBeforeGate = !store.settingsFlow.value.init
        gate.complete(Unit)
        update.join()

        assertFalse(loadedBeforeGate)
        assertEquals("custom", store.settingsFlow.value.titlePrompt)
        assertEquals(assistantId, store.settingsFlow.value.assistantId)
        val stored = reopened()
        assertEquals("custom", stored.titlePrompt)
        assertEquals(assistantId, stored.assistantId)
    }

    @Test
    fun `first launch offers the built-in mode injection until the user removes it`() = runBlocking {
        val store = open().store
        assertEquals(DEFAULT_MODE_INJECTIONS, store.awaitLoaded().modeInjections)

        store.update { it.copy(modeInjections = emptyList()) }

        assertEquals(emptyList<Any>(), reopened().modeInjections)
    }

    @Test
    fun `settings are normalized as soon as they are updated`() = runBlocking {
        val store = open().store

        store.update {
            it.copy(providers = emptyList(), favoriteModels = listOf(Uuid.random()), searchServiceSelected = 5)
        }

        val settings = store.settingsFlow.value
        assertEquals(DEFAULT_PROVIDERS.map { it.id }, settings.providers.map { it.id })
        assertEquals(emptyList<Uuid>(), settings.favoriteModels)
        assertEquals(0, settings.searchServiceSelected)
    }

    @Test
    fun `change is still written when its caller is cancelled`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        // 页面关闭时 viewModelScope 里还没写完的修改
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(titlePrompt = "kept") } }
        update.cancel()
        gate.complete(Unit)
        update.join()

        assertEquals("kept", reopened().titlePrompt)
    }
}

private class OpenedStore(file: File, loadGate: CompletableDeferred<Unit>?) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val disk = GatedDataStore(PreferenceDataStoreFactory.create(scope = scope) { file }, loadGate)
    val store = SettingsStore(disk, scope)

    suspend fun close() = scope.coroutineContext.job.cancelAndJoin()
}

// 可以卡住或拖慢读写的磁盘，用来确定地制造「内存已经改了、盘还没写完」的时刻
private class GatedDataStore(
    private val delegate: DataStore<Preferences>,
    private val loadGate: CompletableDeferred<Unit>?,
) : DataStore<Preferences> {
    val writes = AtomicInteger()
    val writeStarted = CompletableDeferred<Unit>()
    @Volatile var failOnce: Boolean = false

    @Volatile
    var writeGate: CompletableDeferred<Unit>? = null

    @Volatile
    var writeDelayMillis = 0L

    override val data: Flow<Preferences> = flow {
        loadGate?.await()
        emitAll(delegate.data)
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        writes.incrementAndGet()
        val gate = writeGate
        writeStarted.complete(Unit)
        if (failOnce) {
            failOnce = false
            throw java.io.IOException("simulated storage failure")
        }
        gate?.await()
        delay(writeDelayMillis)
        return delegate.updateData(transform)
    }
}
