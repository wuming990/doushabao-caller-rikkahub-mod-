package me.rerere.rikkahub.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ConversationRepositoryLoneSurrogateTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var directory: File
    private lateinit var database: AppDatabase
    private lateinit var repository: ConversationRepository

    @Before
    fun setUp() {
        directory = Files.createTempDirectory(context.cacheDir.toPath(), "lone-surrogate-test-").toFile()
        database = AppDatabaseFactory.create(context, File(directory, "db").path)
        repository = ConversationRepository(
            conversationDAO = database.conversationDao(),
            messageNodeDAO = database.messageNodeDao(),
            favoriteDAO = database.favoriteDao(),
            database = database,
            filesManager = FilesManager(
                context,
                FilesRepository(database.managedFileDao()),
                AppScope(),
                DocumentReader(context.cacheDir),
            ),
            messageFtsManager = MessageFtsManager(database),
            appScope = AppScope(),
        )
    }

    @After
    fun tearDown() {
        database.close()
        directory.deleteRecursively()
    }

    private fun text(message: UIMessage) = (message.parts.single() as UIMessagePart.Text).text

    @Test
    fun sqliteSwallowsCharacterAfterLoneSurrogate() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        val raw = JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" [action: click]")))
        database.messageNodeDao().insertAll(
            listOf(MessageNodeEntity(Uuid.random().toString(), conversation.id.toString(), 0, raw, 0))
        )

        val stored = database.messageNodeDao().getNodesOfConversationPaged(conversation.id.toString(), 10, 0)
            .single().messages
        assertTrue(stored, stored.contains("👜\" [action: click]"))
    }

    @Test
    fun loneSurrogateSurvivesSaving() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.assistant("word \"\uD83D\" [action: click]"))),
        )
        repository.insertConversation(conversation)

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals("word \"�\" [action: click]", text(loaded.messageNodes.single().currentMessage))
    }

    @Test
    fun brokenNodesAreRepairedOrSkipped() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        val id = conversation.id.toString()
        fun node(index: Int, messages: String) =
            MessageNodeEntity(Uuid.random().toString(), id, index, messages, 0)
        database.messageNodeDao().insertAll(
            listOf(
                node(0, JsonInstant.encodeToString(listOf(UIMessage.user("hello")))),
                // 旧版本直接写入的落单代理字符，存进去后已经是坏 JSON
                node(1, JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" end")))),
                node(2, "not json"),
                node(3, JsonInstant.encodeToString(listOf(UIMessage.user("bye 👜")))),
            )
        )

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(
            listOf("hello", "word \"�\" end", "bye 👜"),
            loaded.messageNodes.map { text(it.currentMessage) },
        )
    }

    @Test
    fun chatSuggestionsWithLoneSurrogateStillLoad() = runBlocking {
        val conversation = Conversation.ofId(Uuid.random())
        repository.insertConversation(conversation)
        repository.updateChatSuggestions(conversation.id, listOf("ask \uD83D", "next"))

        val loaded = repository.getConversationById(conversation.id)!!
        assertEquals(listOf("ask \uFFFD", "next"), loaded.chatSuggestions)
    }

    @Test
    fun unchangedMessageWithLoneSurrogateIsNotReindexed() = runBlocking {
        val conversation = Conversation.ofId(
            Uuid.random(),
            messages = listOf(MessageNode.of(UIMessage.user("a\uD83Db"))),
        )
        repository.insertConversation(conversation)
        val before = indexedRowids()
        repository.updateConversation(conversation)

        assertEquals(before, indexedRowids())
    }

    @Test
    fun unreadableRowsSurviveReadingAndSavingOtherNodes() = runBlocking {
        val chat = Conversation.ofId(Uuid.random())
        val id = chat.id.toString()
        repository.insertConversation(chat)
        val brokenId = Uuid.random().toString()
        database.messageNodeDao().insertAll(
            listOf(
                MessageNodeEntity(Uuid.random().toString(), id, 0, JsonInstant.encodeToString(listOf(UIMessage.user("ok"))), 0),
                MessageNodeEntity(brokenId, id, 1, "not json", 0),
                MessageNodeEntity(Uuid.random().toString(), id, 2, JsonInstant.encodeToString(listOf(UIMessage.assistant("answer"))), 0),
            )
        )
        val loaded = repository.getConversationById(chat.id)!!
        assertEquals(listOf("ok", "answer"), loaded.messageNodes.map { text(it.currentMessage) })
        val next = loaded.copy(messageNodes = loaded.messageNodes + MessageNode.of(UIMessage.user("more")))
        repository.updateConversation(next)
        repository.updateConversation(repository.getConversationById(chat.id)!!)
        val rows = database.messageNodeDao().getNodesOfConversation(id)
        assertEquals(listOf(0, 1, 2, 3), rows.map { it.nodeIndex })
        assertEquals(brokenId, rows[1].id)
        assertEquals("not json", rows[1].messages)
        val result = repository.getConversationById(chat.id)!!
        assertEquals("more", result.preview)
        assertEquals(listOf("ok", "answer", "more"), result.messageNodes.map { text(it.currentMessage) })
    }

    @Test
    fun recoveredViewIsNotWrittenOverOriginalEmojiOnAppend() = runBlocking {
        val chat = Conversation.ofId(Uuid.random())
        repository.insertConversation(chat)
        val id = chat.id.toString()
        val node = Uuid.random().toString()
        val raw = JsonInstant.encodeToString(listOf(UIMessage.assistant("valid 👜n plus \"\uD83D\" end")))
        database.messageNodeDao().insertAll(listOf(MessageNodeEntity(node, id, 0, raw, 0)))
        val before = database.messageNodeDao().getNodesOfConversation(id).single().messages
        val loaded = repository.getConversationById(chat.id)!!
        assertEquals(1, loaded.messageNodes.size)
        repository.updateConversation(loaded.copy(messageNodes = loaded.messageNodes + MessageNode.of(UIMessage.user("more"))))
        assertEquals(before, database.messageNodeDao().getNodesOfConversation(id).first().messages)
    }

    @Test
    fun repairedAndSavedNodeIsNoLongerProtectedFromExplicitDeletion() = runBlocking {
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(UIMessage.user("indexed"))))
        repository.insertConversation(chat)
        val id = chat.id.toString()
        val original = database.messageNodeDao().getNodesOfConversation(id).single()
        val initial = indexedRowids()
        assertTrue(initial.isNotEmpty())
        database.messageNodeDao().update(original.copy(messages = "invalid"))
        repository.updateConversation(repository.getConversationById(chat.id)!!)
        assertEquals(initial, indexedRowids())
        database.messageNodeDao().update(original)
        repository.updateConversation(repository.getConversationById(chat.id)!!)
        repository.updateConversation(chat.copy(messageNodes = emptyList()))
        assertTrue(database.messageNodeDao().getNodesOfConversation(id).isEmpty())
        assertTrue(indexedRowids().isEmpty())
    }

    @Test
    fun explicitRestoreAfterHomeDeleteCanWriteAgainButStaleSaveCannot() = runBlocking {
        val chat = Conversation.ofId(Uuid.random(), messages = listOf(MessageNode.of(UIMessage.user("old"))))
        repository.insertConversation(chat)
        repository.deleteFromHome(chat)
        repository.insertConversation(chat)
        assertTrue(!repository.existsConversationById(chat.id))
        repository.importConversation(chat.copy(title = "restored"))
        assertEquals("restored", repository.getConversationById(chat.id)!!.title)
        repository.updateConversation(chat.copy(title = "edited"))
        assertEquals("edited", repository.getConversationById(chat.id)!!.title)
    }

    @Test
    fun recoveredRowPersistsNewCountersEvenWhenItsPartsAreUnchanged() = runBlocking {
        val chat = Conversation.ofId(Uuid.random())
        repository.insertConversation(chat)
        val raw = JsonInstant.encodeToString(listOf(UIMessage.assistant("word \"\uD83D\" end")))
        database.messageNodeDao().insertAll(listOf(MessageNodeEntity(Uuid.random().toString(), chat.id.toString(), 0, raw, 0)))
        val loaded = repository.getConversationById(chat.id)!!
        val items = loaded.messageNodes.map { it.copy(messages = it.messages.map { msg -> msg.copy(cumulativeRequestCount = 7) }) }
        repository.updateConversation(loaded.copy(messageNodes = items))
        assertEquals(7, repository.getConversationById(chat.id)!!.messageNodes.single().currentMessage.cumulativeRequestCount)
    }

    private fun indexedRowids(): List<Long> =
        database.openHelper.readableDatabase.query("SELECT fts_rowid FROM message_fts_rowid ORDER BY fts_rowid").use {
            buildList { while (it.moveToNext()) add(it.getLong(0)) }
        }
}
