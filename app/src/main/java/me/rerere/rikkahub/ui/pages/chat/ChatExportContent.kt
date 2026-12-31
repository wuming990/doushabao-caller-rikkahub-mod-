package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.replyRequestView
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

// v1086: the caller supplies exactly the selected branches, in display order. Export never
// applies a message-count window, saves a projected message, or treats the last selection as a live tool.
enum class ChatExportContent { Current, BodyOnly, Original }

internal fun List<UIMessage>.messagesForExport(content: ChatExportContent): List<UIMessage> = when (content) {
    ChatExportContent.Current -> selectedShareHistory().replyRequestView()
    ChatExportContent.Original -> this
    // Start from visible speech, NOT from a request view: summaries of calls, IDs and
    // historical question payloads in a request are also Text, but are not chat bubbles.
    ChatExportContent.BodyOnly -> mapNotNull { message ->
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return@mapNotNull null
        val body = message.parts.mapNotNull { part ->
            if (part !is UIMessagePart.Text) null
            else part.text.withoutExportImages().takeIf { it.isNotBlank() }?.let { UIMessagePart.Text(it) }
        }
        if (body.isEmpty()) null else message.copy(parts = body, replyBrief = null, annotations = emptyList(), translation = null)
    }
}

// A picture can also be written inline (including workspace <img> tags). Keep Markdown
// formatting, ordinary links, and literal examples in code. Never open the picture URL.
private val mediaScheme = Regex("""^<?data:(?:image|audio|video)/""", RegexOption.IGNORE_CASE)
// Only shorten long runs for the parser. URL removal itself is based on node boundaries,
// not an assumed set of base64 or SVG characters.
private val encodedMedia = Regex(
    """data:(?:image|audio|video)/[a-z0-9.+_-]+(?:;[a-z0-9._-]+(?:=[a-z0-9._+-]+)?)*+,[a-z0-9+/=_:.~%,;!$&*?@#-]++""",
    RegexOption.IGNORE_CASE,
)
private val imageTag = Regex("""<img(?=[\s/>])(?:[^>"']++|"[^"]*"|'[^']*')*+>""", RegexOption.IGNORE_CASE)

private val imageAnchor = Regex(
    """<a(?=\s|>)(?:[^>"']++|"[^"]*"|'[^']*')*+>\s*+(?:${imageTag.pattern}\s*+)++</a\s*>""",
    RegexOption.IGNORE_CASE,
)
private val labelSpaces = Regex("""\s+""")

private fun String.withoutExportImages(): String {
    if (!contains("![") && !contains("<img", true) && !contains("data:", true)) return this
    // Large data URLs can exceed the Markdown parser's link length. Parse a short stand-in
    // instead, remembering offsets so that a literal code sample comes back byte-for-byte.
    val deltas = java.util.TreeMap<Int, Int>()
    val source = if (contains("data:", true)) buildString {
        var offset = 0
        for (match in encodedMedia.findAll(this@withoutExportImages)) {
            append(this@withoutExportImages, offset, match.range.first)
            append("data:image/png,x")
            offset = match.range.last + 1
            deltas[length] = offset - length
        }
        append(this@withoutExportImages, offset, this@withoutExportImages.length)
    } else this
    fun originalOffset(index: Int) = index + (deltas.floorEntry(index)?.value ?: 0)
    val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(source)
    val imageLabels = mutableSetOf<String>()
    val linkLabels = mutableSetOf<String>()
    val spans = mutableListOf<ASTNode>()
    val mediaLabels = mutableSetOf<String>()
    val links = mutableListOf<ASTNode>()
    fun ASTNode.value() = source.substring(startOffset, endOffset)
    fun ASTNode.hasMediaTarget(): Boolean = children.any {
        it.type == MarkdownElementTypes.LINK_DESTINATION && mediaScheme.containsMatchIn(it.value())
    }
    fun ASTNode.label(): String? {
        val key = children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL } ?: return null
        return key.value().lowercase().replace(labelSpaces, " ")
    }
    // Collect references before emitting anything: a definition may precede its image and
    // the same label may also be used by an ordinary link. Don't descend into literal code.
    val stack = ArrayDeque<ASTNode>()
    stack.add(tree)
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        when (node.type) {
            MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.CODE_SPAN,
            MarkdownElementTypes.HTML_BLOCK, MarkdownTokenTypes.HTML_TAG -> spans.add(node)
            MarkdownElementTypes.LINK_DEFINITION -> {
                if (node.hasMediaTarget()) node.label()?.let(mediaLabels::add)
                spans.add(node)
            }
            MarkdownElementTypes.IMAGE -> {
                node.children.firstNotNullOfOrNull { it.label() }?.let(imageLabels::add)
                spans.add(node)
            }
            else -> {
                if (node.type == MarkdownElementTypes.FULL_REFERENCE_LINK ||
                    node.type == MarkdownElementTypes.SHORT_REFERENCE_LINK || node.type == MarkdownElementTypes.INLINE_LINK) {
                    links.add(node)
                }
                for (i in node.children.indices.reversed()) stack.add(node.children[i])
            }
        }
    }
    fun ASTNode.isThumbnail() = type == MarkdownElementTypes.IMAGE ||
        (type == MarkdownTokenTypes.HTML_TAG && imageTag.matches(value()))
    // Suppress the wrapper when a thumbnail is the only clickable content. For a link
    // to embedded media, keep its visible caption (including code) but never its target.
    val omitted = mutableListOf<IntRange>()
    for (link in links) {
        val label = link.label()
        val caption = link.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
        val imageOnly = caption != null && caption.children.any { it.isThumbnail() } &&
            caption.children.drop(1).dropLast(1).all { it.isThumbnail() || it.value().isBlank() }
        if (imageOnly) {
            label?.let(imageLabels::add)
            omitted.add(link.startOffset until link.endOffset)
        } else if (link.hasMediaTarget() || label in mediaLabels) {
            val visible = caption ?: link.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL }
            if (visible != null) {
                omitted.add(link.startOffset..visible.startOffset)
                omitted.add(visible.endOffset - 1 until link.endOffset)
            }
        } else label?.let(linkLabels::add)
    }
    // Edits are in parser coordinates. Emit only non-overlapping ranges, so an inner
    // picture cannot leak through an already removed link, even when shared by reference.
    // HTML anchors and images can be one block or separate inline tags. Only treat an
    // anchor as a thumbnail when the entire caption consists of pictures and whitespace.
    val htmlStarts = spans.filter { it.type == MarkdownTokenTypes.HTML_TAG }.mapTo(hashSetOf()) { it.startOffset }
    if (htmlStarts.isNotEmpty() && source.contains("<a", ignoreCase = true)) {
        imageAnchor.findAll(source).filter { it.range.first in htmlStarts }.forEach { omitted.add(it.range) }
    }
    val replacements = mutableMapOf<IntRange, String>()
    for (node in spans) {
        val range = node.startOffset until node.endOffset
        when (node.type) {
            MarkdownElementTypes.IMAGE -> omitted.add(range)
            MarkdownElementTypes.LINK_DEFINITION -> {
                val label = node.label()
                if (label in mediaLabels || node.hasMediaTarget() || (label in imageLabels && label !in linkLabels)) {
                    omitted.add(range)
                }
            }
            MarkdownElementTypes.HTML_BLOCK, MarkdownTokenTypes.HTML_TAG ->
                replacements[range] = node.value().replace(imageAnchor, "").replace(imageTag, "").replace(encodedMedia, "")
            else -> replacements[range] = substring(originalOffset(node.startOffset), originalOffset(node.endOffset))
        }
    }
    val edits = (omitted + replacements.keys).sortedWith(compareBy<IntRange> { it.first }.thenByDescending { it.last })
    return buildString {
        var offset = 0
        for (range in edits) {
            if (range.isEmpty() || range.last < offset) continue
            if (range.first >= offset) {
                append(source.substring(offset, range.first).replace(encodedMedia, ""))
                replacements[range]?.let { append(it) }
            }
            offset = range.last + 1
        }
        append(source.substring(offset).replace(encodedMedia, ""))
    }
}
