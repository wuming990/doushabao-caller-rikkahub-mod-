package me.rerere.rikkahub.data.files

import java.io.IOException
import android.content.Context
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.FileAlreadyExistsException
import java.nio.file.StandardCopyOption
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ChatDraft

private const val UNSAVED_DRAFT_TTL_MS = 7L * 24 * 60 * 60 * 1000

// v1057: user chose private, unbacked-up drafts. This store never owns the referenced attachments.
class ChatDraftStore internal constructor(private val directory: File) {
    constructor(context: Context) : this(context.noBackupFilesDir.resolve(FileFolders.CHAT_DRAFTS))
    private val io = Mutex()
    private val owners = mutableMapOf<Uuid, Writer>()
    private val liveDeletes = mutableSetOf<Uuid>()
    internal class Writer(val id: Uuid, var last: ChatDraft?) { var revision = 0L }
    internal class Edit(val by: Writer, val revision: Long, val value: ChatDraft)

    internal fun open(id: Uuid): Writer = synchronized(owners) { Writer(id, owners[id]?.last).also { owners[id] = it } }
    internal fun isCurrent(w: Writer): Boolean = synchronized(owners) { owners[w.id] === w }
    internal fun stage(w: Writer, value: ChatDraft): Edit? = synchronized(owners) {
        if (owners[w.id] !== w) return@synchronized null
        w.last = value
        Edit(w, ++w.revision, value)
    }
    internal fun inherited(w: Writer): ChatDraft? = synchronized(owners) { w.last.takeIf { owners[w.id] === w } }
    internal fun close(w: Writer) { synchronized(owners) { if (owners[w.id] === w) owners.remove(w.id) } }
    private fun fileOf(id: Uuid) = directory.resolve("$id.json")
    private fun tempOf(id: Uuid) = directory.resolve("$id.tmp")
    private fun corruptOf(id: Uuid) = directory.resolve("$id.corrupt")
    private fun deletionOf(id: Uuid) = directory.resolve("$id.deleting")

    internal suspend fun markDeleting(id: Uuid) = withContext(Dispatchers.IO) { io.withLock {
        Files.createDirectories(directory.toPath())
        // Existence is the marker. Write it before Room can commit; don't store draft text or user info here.
        if (!deletionOf(id).exists()) Files.createFile(deletionOf(id).toPath())
        liveDeletes.add(id)
        Unit
    } }

    internal suspend fun unmarkDeleting(id: Uuid) = withContext(Dispatchers.IO) {
        io.withLock { liveDeletes.remove(id); Files.deleteIfExists(deletionOf(id).toPath()) }
    }

    internal suspend fun reconcileDeletions(existsInHistory: suspend (Uuid) -> Boolean) = withContext(Dispatchers.IO) {
        for (file in directory.listFiles().orEmpty()) {
            if (!file.name.endsWith(".deleting")) continue
            val id = Uuid.parseOrNull(file.name.substringBeforeLast('.')) ?: continue
            if (file == deletionOf(id)) reconcileDeletion(id, existsInHistory)
        }
    }

    internal suspend fun reconcileDeletion(id: Uuid, existsInHistory: suspend (Uuid) -> Boolean) = withContext(Dispatchers.IO) {
        val file = deletionOf(id)
        if (!io.withLock { id !in liveDeletes && file.isFile }) return@withContext
        val stillExists = existsInHistory(id)
        io.withLock {
            if (id in liveDeletes || !file.exists()) return@withLock
            if (stillExists) Files.deleteIfExists(file.toPath()) else discardLocked(id)
        }
    }

    internal suspend fun hasSavedDraft(id: Uuid): Boolean = withContext(Dispatchers.IO) {
        io.withLock { !deletionOf(id).exists() && fileOf(id).let { it.isFile && it.length() > 0 } }
    }

    internal suspend fun load(w: Writer, findOriginal: (Uuid) -> List<UIMessagePart>?): ChatDraft? = withContext(Dispatchers.IO) {
        io.withLock {
            if (!isCurrent(w)) return@withLock null
            if (deletionOf(w.id).exists()) throw IOException("Draft deletion is pending")
            val cached = synchronized(owners) { w.last }
            // A newer VM may inherit a not-yet-written draft. Recheck its edit target just as on a cold load.
            if (cached != null) return@withLock unpackChatDraft(packChatDraft(cached), findOriginal)
            val file = fileOf(w.id)
            if (!file.isFile) return@withLock null
            val raw = file.readText() // A real I/O failure is not a malformed draft: don't replace an unreadable file.
            try { unpackChatDraft(raw, findOriginal) }
            catch (_: IllegalArgumentException) {
                // Keep a damaged record locally for diagnosis, but allow this editor to save again.
                try { Files.move(file.toPath(), corruptOf(w.id).toPath()) }
                catch (_: FileAlreadyExistsException) { Files.deleteIfExists(file.toPath()) }
                null
            }
        }
    }

    internal suspend fun persist(edit: Edit, closing: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        io.withLock {
            val w = edit.by
            fun current() = owners[w.id] === w && w.revision == edit.revision
            if (deletionOf(w.id).exists()) throw IOException("Draft deletion is pending")
            if (!synchronized(owners) { current() }) return@withLock false
            val dest = fileOf(w.id)
            if (edit.value.isEmpty()) {
                return@withLock synchronized(owners) {
                    if (!current()) return@synchronized false
                    Files.deleteIfExists(dest.toPath())
                    if (closing) owners.remove(w.id)
                    true
                }
            }
            Files.createDirectories(directory.toPath())
            val temp = tempOf(w.id).toPath()
            try {
                temp.toFile().writeText(packChatDraft(edit.value))
                synchronized(owners) {
                    if (!current()) return@synchronized false
                    try { Files.move(temp, dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING) }
                    catch (_: AtomicMoveNotSupportedException) { Files.move(temp, dest.toPath(), StandardCopyOption.REPLACE_EXISTING) }
                    if (closing) owners.remove(w.id)
                    true
                }
            } finally { Files.deleteIfExists(temp) }
        }
    }

    // Only the record for this exact conversation. In-flight writes have to recheck their ticket before replacing it.
    suspend fun discard(id: Uuid) = withContext(Dispatchers.IO) { io.withLock { discardLocked(id) } }

    private fun discardLocked(id: Uuid) {
        synchronized(owners) {
            owners.remove(id)
            // Don't remove the marker before its protected record has gone.
            for (record in listOf(fileOf(id), tempOf(id), corruptOf(id), deletionOf(id))) Files.deleteIfExists(record.toPath())
            liveDeletes.remove(id)
        }
    }

    suspend fun pruneUnsaved(reachable: suspend (Uuid) -> Boolean) = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - UNSAVED_DRAFT_TTL_MS
        for (file in directory.listFiles().orEmpty()) {
            val id = Uuid.parseOrNull(file.name.substringBeforeLast('.')) ?: continue
            if (file == tempOf(id)) {
                // The same mutex protects writes. A temp still present after taking it is not an in-flight write.
                io.withLock { Files.deleteIfExists(file.toPath()) }
                continue
            }
            if (file != fileOf(id) && file != corruptOf(id)) continue
            if (file.lastModified() >= cutoff || reachable(id)) continue
            io.withLock { synchronized(owners) {
                if (id !in owners && file.lastModified() < cutoff) Files.deleteIfExists(file.toPath())
            } }
        }
    }
}
