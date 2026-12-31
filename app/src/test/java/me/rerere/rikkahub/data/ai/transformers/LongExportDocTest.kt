package me.rerere.rikkahub.data.ai.transformers

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.tools.MAX_INLINE_DOCUMENT_CHARS
import me.rerere.rikkahub.data.ai.tools.READ_DOCUMENT_TOOL
import me.rerere.rikkahub.data.ai.tools.createDocumentTools
import me.rerere.rikkahub.data.files.DocumentContent
import me.rerere.rikkahub.data.files.DocumentReader
import me.rerere.rikkahub.data.files.shortId
import org.junit.Assert.*
import org.junit.Test

class LongExportDocTest {
    private val doc = UIMessagePart.Document("file:///upload/chat.md", "chat.md", "text/markdown")
    private val user = UIMessage.user("看看").copy(parts = listOf(doc))
    private val header = "# Chat\n\n*Exported on Monday*\n\n**User** · *then*:\n\n"
    private val gif = "data:image/gif;base64,R0lGODlhAQABAIAAAAUEBAAAACwAAAAAAQABAAACAkQBADs="
    private val source = header + "![Image]($gif)\n" + "a".repeat(MAX_INLINE_DOCUMENT_CHARS) +
        "\n![Tool Image]($gif)\nKEEP-TAIL\n\n---\n"

    @Test fun longExportUsesOneSafeViewForPreviewPagesAndSearch() = runBlocking {
        val tool = createDocumentTools(listOf(doc)) { DocumentContent.Text(source) }.single()
        suspend fun read(offset: Int = 0, query: String = ""): String {
            val input = buildJsonObject {
                put("file_id", doc.shortId)
                put("offset", offset)
                put("query", query)
            }
            return (tool.execute(input).single() as UIMessagePart.Text).text
        }
        val preview = buildDocumentPrompt(doc, DocumentContent.Text(source), null, true)
        assertTrue("id=\"${doc.shortId}\"" in preview && READ_DOCUMENT_TOOL in preview)
        assertFalse("KEEP-TAIL" in preview || "base64" in preview)
        val first = read()
        val offset = Regex("next offset: (\\d+)").find(first)!!.groupValues[1].toInt()
        val second = read(offset)
        val text = first.substringAfter("]\n") + second.substringAfter("]\n")
        assertTrue("chars=\"${text.length}\"" in preview)
        assertTrue("图片1" in text && "图片2" in text && "KEEP-TAIL" in text)
        assertFalse("base64" in text || "R0lGODlh" in text)
        assertEquals("[no matches]", read(query = "R0lGODlh"))
        val search = read(query = "KEEP-TAIL")
        assertTrue("offset ${text.indexOf("KEEP-TAIL")}" in search)
        assertFalse("R0lGODlh" in search)
    }

    @Test fun previewIncludesUsableOriginalIdsEvenForPhotosAfterTheCut() = runBlocking {
        val images = ChatExportImages()
        val reader = DocumentReader(File("."))
        assertSame(images, DocumentAsPromptTransformer.withReader(reader, images))
        assertSame(reader, images.documentReader)
        assertNull(ChatExportImages().documentReader)
        assertFalse(DocumentAsPromptTransformer.withReader(reader) is ChatExportImages)
        suspend fun expand(preview: Boolean, messages: List<UIMessage> = listOf(user)) =
            DocumentAsPromptTransformer.expand(messages, images, canReadMore = preview) { source }
        val full = expand(false).single().toText()
        assertTrue("KEEP-TAIL" in full && READ_DOCUMENT_TOOL !in full && "base64" !in full)
        val preview = expand(true).single().toText()
        assertTrue(READ_DOCUMENT_TOOL in preview && "KEEP-TAIL" !in preview && "base64" !in preview)
        fun ids(text: String) = Regex("image_id=([a-z0-9_]+)").findAll(text).map { it.groupValues[1] }.toList()
        val previewIds = ids(preview)
        assertEquals(2, previewIds.size)
        assertEquals(ids(full), previewIds)
        val input = buildJsonObject { put("image_id", previewIds.last()) }
        val call = UIMessagePart.Tool("pick", images.tool.name, input.toString(), images.tool.execute(input))
        val answer = UIMessage.assistant("").copy(parts = listOf(call))
        val output = expand(true, listOf(user, answer)).last().getTools().single().output
        assertEquals(gif, output.filterIsInstance<UIMessagePart.Image>().single().url)
    }

    @Test fun taggedPhotoSpanningBothCutoffsIsRemovedBeforeTakingOffsets() = runBlocking {
        val marked = header.replace("Monday*", "Monday*<!--doushabao:chat-->")
        val raw = marked + "```html\n![Image](data:image/png;base64," + "Z".repeat(30_000) +
            ")<!--doushabao:photo-->\n" + "b".repeat(MAX_INLINE_DOCUMENT_CHARS) + "END"
        val content = DocumentContent.Text(raw)
        val preview = buildDocumentPrompt(doc, content, null, true)
        assertTrue("图片1" in preview && "ZZZZ" !in preview && "base64" !in preview)
        val tool = createDocumentTools(listOf(doc)) { content }.single()
        val page = tool.execute(buildJsonObject {
            put("file_id", doc.shortId)
            put("offset", 15_000)
        }).single() as UIMessagePart.Text
        assertTrue("ZZZZ" !in page.text && page.text.endsWith("END"))
    }

    @Test fun largePictureAloneDoesNotTriggerPreviewOrLeakThroughAnotherFilesTool() = runBlocking {
        val raw = header + "![Image](data:image/png;base64," + "Z".repeat(30_000) + ")\nAFTER"
        val other = doc.copy(url = "file:///upload/other.txt")
        fun read(file: UIMessagePart.Document) = DocumentContent.Text(if (file == doc) raw else source)
        assertTrue(createDocumentTools(listOf(doc), ::read).isEmpty())
        val prompt = buildDocumentPrompt(doc, read(doc), null, true)
        assertTrue("AFTER" in prompt && READ_DOCUMENT_TOOL !in prompt && "base64" !in prompt)
        val tool = createDocumentTools(listOf(doc, other), ::read).single()
        val result = tool.execute(buildJsonObject { put("file_id", doc.shortId) }).single() as UIMessagePart.Text
        assertTrue("AFTER" in result.text && "ZZZZ" !in result.text)
    }
}
