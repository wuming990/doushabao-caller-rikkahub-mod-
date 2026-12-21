package me.rerere.rikkahub.data.db.migrations

import android.content.Context
import android.content.ContextWrapper
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.AppDatabaseFactory
import me.rerere.rikkahub.data.db.SQLiteConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class Migration_32_34_ProductionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = instrumentation.targetContext

    @get:Rule
    val temporaryFolder = TemporaryFolder(target.cacheDir)

    @get:Rule
    val helper = MigrationTestHelper(
        instrumentation,
        AppDatabase::class.java,
        emptyList(),
        SQLiteConfiguration.openHelperFactory(target),
    )

    @Test
    fun productionOpenUpgrades32To35WithoutLosingMessagesOrMountingOldWorkspaces() {
        val sandbox = temporaryFolder.newFolder("isolated-database")
        val name = File(sandbox, "fixture.db").absolutePath
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = sandbox
            override fun getDatabasePath(name: String): File = File(sandbox, File(name).name)
        }
        helper.createDatabase(name, 32).use { old ->
            old.execSQL(
                "INSERT INTO ConversationEntity (id, title, nodes, create_at, update_at) " +
                    "VALUES ('old-chat', '旧对话', '[]', 1, 1)"
            )
            listOf(Triple("later", 2, "[\"later\"]"), Triple("first", 0, "[\"原话\"]"), Triple("peer", 0, "[\"another\"]"))
                .forEach { (id, position, message) ->
                    old.execSQL(
                        "INSERT INTO message_node (id, conversation_id, node_index, messages, select_index) " +
                            "VALUES (?, 'old-chat', ?, ?, 0)",
                        arrayOf<Any?>(id, position, message),
                    )
                }
            old.execSQL(
                "INSERT INTO workspaces (id, name, root, shell_status, created_at, updated_at, tool_approvals) " +
                    "VALUES ('old-workspace', 'Sandbox', '/synthetic', 'DISABLED', 1, 1, '{\"file\":true}')"
            )
        }

        val database = AppDatabaseFactory.create(context, name)
        try {
            val upgraded = database.openHelper.writableDatabase
            assertEquals(35, upgraded.version)
            // v1061: legacy raw strings are not UIMessage objects. Failing to derive a preview must be harmless.
            upgraded.query("SELECT preview FROM ConversationEntity WHERE id = 'old-chat'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("", cursor.getString(0))
            }
            upgraded.query("SELECT title FROM ConversationEntity WHERE id = 'old-chat'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("旧对话", cursor.getString(0))
            }
            upgraded.query("SELECT id, messages FROM message_node WHERE conversation_id = 'old-chat' ORDER BY node_index, id").use { cursor ->
                val rows = buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1)) }
                assertEquals(listOf("first" to "[\"原话\"]", "peer" to "[\"another\"]", "later" to "[\"later\"]"), rows)
            }
            upgraded.query("SELECT root, tool_approvals, storage_mounts FROM workspaces WHERE id = 'old-workspace'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("/synthetic", cursor.getString(0))
                assertEquals("{\"file\":true}", cursor.getString(1))
                assertEquals("[]", cursor.getString(2))
            }
            upgraded.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            database.close()
        }
    }
}
