package me.rerere.rikkahub.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import me.rerere.rikkahub.data.ai.tools.DOCUMENT_PREVIEW_CHARS
import me.rerere.rikkahub.data.ai.tools.MAX_INLINE_DOCUMENT_CHARS
import me.rerere.rikkahub.data.ai.tools.READ_DOCUMENT_TOOL
import me.rerere.rikkahub.data.ai.tools.documentPageCount
import me.rerere.rikkahub.data.ai.tools.takeWholeChars
import me.rerere.rikkahub.data.files.DocumentContent
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.shortId
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = expand(messages, null, ctx.canReadDocuments)

    fun withReader(reader: DocumentReader): InputMessageTransformer = object : InputMessageTransformer {
        override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) =
            expand(messages, null, ctx.canReadDocuments) { reader.read(it).promptText() }
    }

    // GenerationLoop locates this exact per-generation transformer to handle pending image requests.
    internal fun withReader(reader: DocumentReader, images: ChatExportImages?): InputMessageTransformer =
        images?.apply { documentReader = reader } ?: withReader(reader)

    // v1087: extract image references before templating; never turn picture bytes into prompt text.
    internal suspend fun expand(
        messages: List<UIMessage>,
        images: ChatExportImages?,
        read: (UIMessagePart.Document) -> String = ::readDocumentContent,
    ): List<UIMessage> = expand(messages, images, false, read)

    internal suspend fun expand(
        messages: List<UIMessage>,
        images: ChatExportImages?,
        canReadMore: Boolean,
        read: (UIMessagePart.Document) -> String = ::readDocumentContent,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            val window = images?.let { ChatExportImages.Window() }
            val expanded = messages.map { message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = filterIsInstance<UIMessagePart.Document>()
                        if (documents.isNotEmpty()) {
                            documents.forEach { document ->
                                val prompt = buildDocumentPrompt(
                                    document = document,
                                    raw = read(document),
                                    path = resolveWorkspacePath(document),
                                    canReadMore = canReadMore,
                                    context = currentCoroutineContext(),
                                    register = window?.registerFor(message, document),
                                )
                                add(0, UIMessagePart.Text(prompt))
                            }
                        }
                    }
                )
            }
            if (images != null && window != null) window.finish(images, expanded, read) else expanded
        }
    }

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(document: UIMessagePart.Document): String? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    internal fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return runCatching {
            when (document.mime) {
                "application/pdf" -> parsePdfAsText(file)
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                "application/epub+zip" -> parseEpubAsText(file)
                else -> file.readText()
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }
}

internal fun DocumentContent.promptText(): String = when (this) {
    is DocumentContent.Text -> text
    is DocumentContent.Unreadable -> reason
}

internal fun buildDocumentPrompt(
    document: UIMessagePart.Document,
    content: DocumentContent,
    path: String?,
    canReadMore: Boolean,
): String = buildDocumentPrompt(document, content.promptText(), path, canReadMore, EmptyCoroutineContext, null)

private fun buildDocumentPrompt(
    document: UIMessagePart.Document,
    raw: String,
    path: String?,
    canReadMore: Boolean,
    context: CoroutineContext,
    register: ((Int, String) -> String)?,
): String {
    // Count and cut only after removing whole attachment rows, never in the middle of encoded data.
    val view = if (canReadMore && raw.length > MAX_INLINE_DOCUMENT_CHARS) raw.exportDocumentView(context) else raw
    val previewOnly = canReadMore && view.length > MAX_INLINE_DOCUMENT_CHARS
    return buildString {
        append("<UploadFile")
        if (previewOnly) append(" id=\"${document.shortId}\"")
        append(" name=\"${document.fileName}\"")
        if (path != null) append(" path=\"$path\"")
        if (previewOnly) {
            append(" chars=\"${view.length}\"")
            documentPageCount(view)?.let { append(" pages=\"$it\"") }
        }
        appendLine(">")
        appendLine("```")
        appendLine(if (previewOnly) view.takeWholeChars(DOCUMENT_PREVIEW_CHARS) else raw.exportImageView(context, register))
        appendLine("```")
        if (previewOnly) {
            appendLine("[Preview only. Use $READ_DOCUMENT_TOOL with this id to read or search the rest.]")
            if (register != null && view !== raw) append(raw.exportImageIndex(context, register))
        }
        append("</UploadFile>")
    }
}
