package me.rerere.rikkahub.data.repository

import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.replaceLoneSurrogates
import me.rerere.rikkahub.utils.splitSqliteMergedSurrogates

/** v1061: the recovered JSON is only a view. When the text is unchanged keep its original
 * byte range, even if an unrelated price, translation, annotation or branch changed.
 * The repair substitution turns a pair of UTF-16 code units into exactly two code units. */
internal fun mergeRecoveredContent(original: String, updated: List<UIMessage>): String {
    val view = original.splitSqliteMergedSurrogates()
    require(view.length == original.length)
    val prior = JsonInstant.decodeFromString<List<UIMessage>>(view)
    val ranges = view.bodyRanges()
    require(ranges.size == prior.size)
    val oldById = prior.indices.associateBy { prior[it].id }
    val saved = JsonInstant.encodeToString(updated).replaceLoneSurrogates().quoteAmbiguousEmoji()
    val targets = saved.bodyRanges()
    require(targets.size == updated.size)
    val result = buildString {
        var offset = 0
        updated.forEachIndexed { index, message ->
            val source = oldById[message.id] ?: return@forEachIndexed
            if (message.parts != prior[source].parts) return@forEachIndexed
            val from = ranges[source]
            val to = targets[index]
            append(saved, offset, to.first)
            append(original, from.first, from.last + 1)
            offset = to.last + 1
        }
        append(saved, offset, saved.length)
    }
    // A malformed historical row must never cause a silent loss: fail before the transaction commits.
    val decoded = try {
        JsonInstant.decodeFromString<List<UIMessage>>(result)
    } catch (_: IllegalArgumentException) {
        JsonInstant.decodeFromString<List<UIMessage>>(result.splitSqliteMergedSurrogates())
    }
    require(decoded == JsonInstant.decodeFromString<List<UIMessage>>(saved))
    return result
}

/** Scan only already validated JSON. Strings can contain brackets, escaped quotes and nested parts. */
private fun String.bodyRanges(): List<IntRange> = buildList {
    val text = this@bodyRanges
    var depth = 0
    var start = -1
    var i = 0
    while (i < text.length) {
        when (text[i]) {
            '"' -> {
                val quote = i++
                while (i < text.length && text[i] != '"') {
                    if (text[i] == '\\') i++
                    i++
                }
                if (depth == 2 && text.substring(quote + 1, i) == "parts") {
                    var pos = i + 1
                    while (pos < text.length && text[pos].isWhitespace()) pos++
                    if (text.getOrNull(pos) == ':') {
                        pos++
                        while (pos < text.length && text[pos].isWhitespace()) pos++
                        require(text.getOrNull(pos) == '[')
                        start = pos
                    }
                }
            }
            '[', '{' -> depth++
            ']', '}' -> {
                depth--
                if (depth == 2 && start >= 0) {
                    add(start..i)
                    start = -1
                }
            }
        }
        i++
    }
    check(start == -1 && depth == 0)
}


// v1061: before putting back untouched, potentially malformed source fragments, encode
// ambiguous pairs in new fields as standard JSON escapes. Their decoded text stays identical.
private fun String.quoteAmbiguousEmoji(): String {
    val source = this
    return buildString(source.length) {
        var i = 0
        while (i < source.length) {
            val high = source[i++]
            val low = source.getOrNull(i)
            if (high.isHighSurrogate() && low != null && (low == '\uDC22' || low == '\uDC5C')) {
                append("\\u").append(high.code.toString(16))
                append("\\u").append(low.code.toString(16))
                i++
            } else {
                append(high)
            }
        }
    }
}
