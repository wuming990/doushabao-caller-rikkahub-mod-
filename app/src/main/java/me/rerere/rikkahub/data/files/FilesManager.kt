package me.rerere.rikkahub.data.files

import me.rerere.workspace.deleteRecursivelyNoFollow
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

// v1098: distinguish an absent local source from failure to create the destination.
internal class MissingForkSource : java.io.IOException("原附件已缺失")
internal fun openForkSource(path: java.nio.file.Path): java.io.InputStream = try {
    java.nio.file.Files.newInputStream(path)
} catch (_: java.nio.file.NoSuchFileException) {
    throw MissingForkSource()
}

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
    private val documentReader: DocumentReader,
) {
    companion object {
        private const val TAG = "FilesManager"

        /** v255：附件限制（对齐主流 AI 应用） */
        const val MAX_ATTACH_COUNT = 20
        const val MAX_ATTACH_IMAGE_BYTES = 20L * 1024 * 1024
        const val MAX_ATTACH_DOC_BYTES = 50L * 1024 * 1024
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeBytes(bytes)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    /**
     * 流式写入托管文件: 内容由 [writer] 直接写进目标文件, 不需要先在内存里拼出完整 ByteArray.
     * 用于发布 APK 等几十兆的大文件, 避免一次性占用两倍文件大小的堆内存.
     */
    suspend fun saveManagedFromStream(
        folder: String,
        displayName: String,
        mimeType: String = "application/octet-stream",
        writer: suspend (java.io.OutputStream) -> Unit,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        try {
            target.outputStream().buffered().use { output ->
                writer(output)
                output.flush()
            }
        } catch (e: Throwable) {
            // 失败时不要留下半个文件, 否则用户会看到一个装不上的残缺附件
            target.delete()
            throw e
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeText(text)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    // v1094: only a file created by this fork is ever eligible for cleanup. Read the source
    // first so a stale attachment link cannot create even a temporary destination file.
    internal suspend fun copyForFork(uri: Uri): String {
        val name = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
        val mime = getFileMimeType(uri)
        val file = createTargetFile(FileFolders.UPLOAD, name, mime)
        var created = false
        try {
            require(uri.scheme == "file")
            val input = openForkSource(uri.toFile().toPath())
            input.use {
                check(file.createNewFile())
                created = true
                file.outputStream().use { output -> it.copyTo(output) }
            }
            createManagedFileEntity(FileFolders.UPLOAD, file, name, mime ?: guessMimeType(file,name))
            return file.toUri().toString()
        } catch (failure: Throwable) {
            if (created) discardForkCopies(listOf(file.toUri().toString()))
            throw failure
        }
    }

    internal suspend fun discardForkCopies(copies: Collection<String>) = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
        for (copy in copies) {
            val file = copy.toUri().toFile()
            if (file.parentFile != File(context.filesDir,FileFolders.UPLOAD)) continue
            if (!file.exists() || file.delete()) runCatching { repository.deleteByPath(buildRelativePath(FileFolders.UPLOAD,file)) }
        }
    }

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        uris.forEach { uri ->
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                val file = dir.resolve(fileName)
                if (!file.exists()) {
                    file.createNewFile()
                }
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                inputStream.use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                val guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                newUris.add(file.toUri())
            }.onFailure {
                it.printStackTrace()
                Log.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        return newUris
    }

    fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        byteArrays.forEach { byteArray ->
            val fileName = buildUuidFileName(displayName = displayName, mimeType = mimeType)
            val file = dir.resolve(fileName)
            if (!file.exists()) {
                file.createNewFile()
            }
            val newUri = file.toUri()
            file.outputStream().use { outputStream ->
                outputStream.write(byteArray)
            }
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = displayName,
                mimeType = mimeType
            )
            newUris.add(newUri)
        }
        return newUris
    }

    /**
     * v255：单个附件异步复制到本地上传目录（IO 线程），返回本地 file:// Uri。
     * 用于聊天输入区的附件：先标记「处理中」，复制完成再进输入框；失败抛异常由调用方提示。
     */
    suspend fun copyChatFile(uri: Uri): Uri = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
        val sourceMime = getFileMimeType(uri)
        val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
        val file = dir.resolve(fileName)
        if (!file.exists()) {
            file.createNewFile()
        }
        val inputStream = context.contentResolver.openInputStream(uri)
            ?: error("无法读取该文件：$sourceName")
        inputStream.use { input ->
            file.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        val guessedMime = sourceMime ?: guessMimeType(file, sourceName)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = sourceName,
            mimeType = guessedMime
        )
        file.toUri()
    }

    // v1067: stage only this pick. Nothing is registered or assigned to the chat after removal.
    internal suspend fun importPickedVideo(uri: Uri, name: String, limit: Long, stillWanted: () -> Boolean, web: Boolean = false, accept: (Uri, String?) -> Unit) {
        withContext(Dispatchers.IO) {
            val temp = File.createTempFile("selected-video-", ".partial", context.cacheDir)
            try {
                val task = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
                val hash = if (web) java.security.MessageDigest.getInstance("SHA-256") else null
                val copied = context.contentResolver.openInputStream(uri)?.use { source ->
                    val input = if (hash == null) source else java.security.DigestInputStream(source, hash)
                    temp.outputStream().use { output ->
                        me.rerere.rikkahub.data.codex.copyPickedVideo(input,output,
                            limit) { task?.isActive != false && stillWanted() }
                    }
                } ?: error("无法读取视频")
                if (!copied || !stillWanted()) return@withContext
                // A source may report null/octet-stream even when selected via video/*.
                val info = android.media.MediaMetadataRetriever()
                val mime = try {
                    info.setDataSource(temp.path)
                    require(info.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") {
                        "文件未包含可读取的画面，请选择其他视频"
                    }
                    info.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                        ?.takeIf { it.startsWith("video/") } ?: "video/mp4"
                } finally { info.release() }
                val digest = hash?.digest()?.joinToString("") { "%02x".format(it) }
                val target = createTargetFile(FileFolders.UPLOAD,"video",mime)
                withContext(Dispatchers.Main.immediate) {
                    if (stillWanted()) {
                        // Both directories are on the same app-private volume. Do not copy a large file on Main.
                        check(!target.exists() && temp.renameTo(target)) { "视频保存失败，请检查存储空间" }
                        accept(target.toUri(), digest)
                        trackManagedFile(FileFolders.UPLOAD,target,name,mime)
                    }
                }
            } finally {
                // Only the uncommitted scratch file allocated above, never an input or saved attachment.
                if (temp.exists()) temp.delete()
            }
        }
    }

    /** v255：读取 content:// 或 file:// Uri 的字节大小；读取失败返回 null */
    fun getUriSizeBytes(uri: Uri): Long? = runCatching {
        when (uri.scheme) {
            "file" -> uri.toFile().length()
            else -> context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
        }
    }.getOrNull()

    /** v255：附件类型分类（按 MIME 前缀；其余一律当文档收，不强拒） */
    fun classifyAttachment(mime: String?): AttachmentKind = when {
        mime.isNullOrBlank() -> AttachmentKind.DOCUMENT
        mime.startsWith("image/") -> AttachmentKind.IMAGE
        mime.startsWith("video/") -> AttachmentKind.VIDEO
        mime.startsWith("audio/") -> AttachmentKind.AUDIO
        else -> AttachmentKind.DOCUMENT
    }

    /**
     * v255：附件类型分类结果（聊天输入区用）。
     * 刻意放在类体内 —— 调用方一律写 `FilesManager.AttachmentKind.X`，与限制常量同一处取用。
     */
    enum class AttachmentKind {
        IMAGE,
        VIDEO,
        AUDIO,
        DOCUMENT,
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:image")) {
                                val sourceByteArray = Base64.decode(part.url.substringAfter("base64,").toByteArray())
                                val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
                                val byteArray = FileUtils.compressBitmapToPng(bitmap)
                                val urls = createChatFilesByByteArrays(listOf(byteArray))
                                Log.i(
                                    TAG,
                                    "convertBase64ImagePartToLocalFile: convert base64 img to " +
                                        urls.joinToString(", ")
                                )
                                part.copy(
                                    url = urls.first().toString(),
                                )
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    fun deleteChatFiles(uris: List<Uri>) {
        val relativePaths = mutableSetOf<String>()
        val files = uris.filter { it.toString().startsWith("file:") }.map { it.toFile() }
        files.forEach { file ->
            getRelativePathInFilesDir(file)?.let { relativePaths.add(it) }
            if (file.exists()) {
                file.delete()
            }
        }
        documentReader.forget(files)
        if (relativePaths.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                relativePaths.forEach { path ->
                    repository.deleteByPath(path)
                }
            }
        }
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val files = dir.listFiles() ?: return@withContext Pair(0, 0)
        val count = files.size
        val size = files.sumOf { it.length() }
        Pair(count, size)
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        file.writeText(text)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve("images")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        when {
            image.startsWith("data:image") -> {
                val byteArray = Base64.decode(image.substringAfter("base64,").toByteArray())
                val bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                activityContext.exportImage(activity, bitmap)
            }

            image.startsWith("file:") -> {
                val file = image.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            image.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(image))
            }

            image.startsWith("http") -> {
                runCatching {
                    val url = URL(image)
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connect()

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        val bitmap = BitmapFactory.decodeStream(connection.inputStream)
                        activityContext.exportImage(activity, bitmap)
                    } else {
                        Log.e(
                            TAG,
                            "saveMessageImage: Failed to download image from $image, response code: ${connection.responseCode}"
                        )
                    }
                }.getOrNull()
            }

            else -> error("Invalid image format")
        }
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val diskFiles = if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }
                ?: return@withContext SyncResult(inserted = 0, removed = 0)
        } else {
            emptyList()
        }

        // 磁盘 -> 数据库：补录尚未登记的文件
        var inserted = 0
        val diskRelativePaths = HashSet<String>()
        diskFiles.forEach { file ->
            val relativePath = "$folder/${file.name}"
            diskRelativePaths.add(relativePath)
            val existing = repository.getByPath(relativePath)
            if (existing == null) {
                val now = System.currentTimeMillis()
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
                inserted += 1
            }
        }

        // 数据库 -> 磁盘：清理文件已不存在的孤儿记录
        var removed = 0
        repository.listByFolder(folder).first().forEach { entity ->
            if (entity.relativePath !in diskRelativePaths && !getFile(entity).isFile) {
                removed += repository.deleteByPath(entity.relativePath)
            }
        }

        SyncResult(inserted = inserted, removed = removed)
    }

    // Never enumerate or delete through a linked parent of a managed file.
    private fun managedRemovalTarget(entity: ManagedFileEntity): File? {
        val file = getFile(entity)
        val folder = File(context.filesDir, entity.folder)
        if (folder.parentFile != context.filesDir || folder.name in setOf(".", "..") ||
            file.parentFile != folder || file.name in setOf(".", "..") ||
            java.nio.file.Files.isSymbolicLink(folder.toPath())) return null
        return file
    }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (deleteFromDisk) {
            val file = managedRemovalTarget(entity) ?: return@withContext false
            runCatching { file.delete() }
            documentReader.forget(listOf(file))
        }
        repository.deleteById(id) > 0
    }

    /**
     * v289：按一组 id 批量删除（存储管理多选）。
     *
     * 逐项先删磁盘、再删数据库记录：
     * - 磁盘文件本来就不存在 → 算删除成功；
     * - 磁盘删除失败 → **保留数据库记录**并在结果里报告失败（不复用 delete() 吞错的写法）；
     * - 数据库记录不存在 → 算删除成功（没有残留可删）。
     * 返回逐项结果汇总，调用方按 deleted/failed 提示用户。
     */
    suspend fun deleteBatch(ids: Set<Long>): FileBatchDeleteResult = withContext(Dispatchers.IO) {
        val outcomes = ids.map { id ->
            val entity = repository.getById(id)
            if (entity == null) {
                FileDeleteOutcome(id = id, deleted = true)
            } else {
                val file = managedRemovalTarget(entity) ?: return@map FileDeleteOutcome(id = id, deleted = false)
                val deletedFromDisk = runCatching { file.deleteRecursivelyNoFollow() }.getOrDefault(false)
                if (deletedFromDisk) {
                    FileDeleteOutcome(id = id, deleted = repository.deleteById(id) > 0)
                } else {
                    FileDeleteOutcome(id = id, deleted = false)
                }
            }
        }
        summarizeBatchDelete(outcomes)
    }

    suspend fun deleteAll(folder: String = FileFolders.UPLOAD): Boolean = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        if (dir.parentFile != context.filesDir || dir.name in setOf(".", "..") || java.nio.file.Files.isSymbolicLink(dir.toPath())) return@withContext false
        val entries = dir.listFiles()
        if (dir.exists() && entries == null) {
            return@withContext false
        }

        var allDeletedFromDisk = true
        entries.orEmpty().forEach { entry ->
            if (!runCatching { entry.deleteRecursivelyNoFollow() }.getOrDefault(false)) {
                allDeletedFromDisk = false
            }
        }
        documentReader.forget(entries.orEmpty().toList())

        if (allDeletedFromDisk) {
            repository.deleteByFolder(folder)
            return@withContext true
        }

        repository.listByFolder(folder).first().forEach { entity ->
            if (!getFile(entity).exists()) {
                repository.deleteById(entity.id)
            }
        }
        false
    }

    suspend fun deleteOlderThan(
        folder: String = FileFolders.UPLOAD,
        cutoffMillis: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        var allDeleted = true
        val expired = repository.listByFolder(folder).first().filter { it.createdAt < cutoffMillis }
        expired.forEach { entity ->
            val file = managedRemovalTarget(entity)
            val deletedFromDisk = file != null && runCatching {
                file.deleteRecursivelyNoFollow()
            }.getOrDefault(false)

            if (deletedFromDisk) {
                if (repository.deleteById(entity.id) == 0) {
                    allDeleted = false
                }
            } else {
                allDeleted = false
            }
        }
        documentReader.forget(expired.map { getFile(it) })
        allDeleted
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    private fun getRelativePathInFilesDir(file: File): String? =
        FileUtils.getRelativePathInFilesDir(context.filesDir, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    /** 内容是不是文本；打不开时返回 true，让后面复制文件时报读取失败，而不是说类型不支持 */
    fun isTextContent(uri: Uri): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)!!.use { detectTextCharset(it) != null }
    }.getOrDefault(true)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

/** v289：批量删除中单个文件的结果（逐项） */
data class FileDeleteOutcome(
    val id: Long,
    val deleted: Boolean,
)

/** v289：批量删除的汇总结果 */
data class FileBatchDeleteResult(
    val deletedIds: List<Long>,
    val failedIds: List<Long>,
) {
    val deletedCount: Int get() = deletedIds.size
    val failedCount: Int get() = failedIds.size
    val allSucceeded: Boolean get() = failedIds.isEmpty()
}

/** v289：纯汇总函数，把逐项结果聚合成批量结果（可独立单测，不碰磁盘/Room） */
fun summarizeBatchDelete(outcomes: List<FileDeleteOutcome>): FileBatchDeleteResult {
    val deletedIds = outcomes.filter { it.deleted }.map { it.id }
    val failedIds = outcomes.filterNot { it.deleted }.map { it.id }
    return FileBatchDeleteResult(deletedIds = deletedIds, failedIds = failedIds)
}

object FileFolders {
    const val UPLOAD = "upload"
    const val SKILLS = "skills"
    const val BUILTIN_SKILLS = "builtin_skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    const val MEDIA_CREATION = "media_creation"
    const val CHAT_DRAFTS = "chat_drafts"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
