package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneScreen

// v1092：这是 Phone Use 的一种显示/执行方式，不授予任何额外工具。
internal fun List<LocalToolOption>.phoneTextOnly() =
    LocalToolOption.PhoneUse in this && LocalToolOption.PhoneTextOnly in this

/** Retain structure locally; learn the name of a row even if its label follows its action. */
internal class PhoneBranch(
    private val parent: PhoneBranch?,
    private val name: String?,
    index: Int?,
    private val container: Boolean,
    private val id: String? = null,
    private val row: Boolean = false,
) {
    val nearest: Int? = index ?: parent?.nearest
    private val labels = linkedSetOf<String>()
    fun noteLabel(label: String) {
        if (container || label.isBlank()) return
        labels += label
        // 文字也可能在可点击行内的装饰容器中；不传播到兄弟行或普通分区。
        if (row) return
        var outer = parent
        while (outer != null && !outer.container) {
            if (outer.row) { outer.labels += label; break }
            outer = outer.parent
        }
    }

    // 点击整行时也须校验行内身份，而不仅是它的子按钮。列表本身不吸收不同项的姓名。
    fun ownerOfItem(): PhoneBranch? = if (row && !container) this else parent

    fun names(): List<String> = buildList {
        var branch: PhoneBranch? = this@PhoneBranch
        while (branch != null) {
            val item = branch
            addAll(item.labels.toList().asReversed())
            item.id?.takeIf { it.isNotBlank() }?.let { add("#$it") }
            item.name?.let { add(it) }
            branch = item.parent
        }
        reverse()
    }.distinct()
}

internal fun PhoneScreen.ancestors(item: PhoneElement) = sequence {
    var index = item.index
    var parent = item.parentIndex
    // Accessibility traversal emits parents before their children. Never follow a cyclic reference.
    while (parent != null && parent in 0 until index) {
        val node = elements.getOrNull(parent) ?: break
        if (node.windowId != item.windowId) break
        yield(node)
        index = node.index
        parent = node.parentIndex
    }
}

internal fun PhoneScreen.availableForInput(item: PhoneElement): Boolean =
    item.enabled && (item.parentIndex == null || ancestors(item).all { it.enabled })

internal fun PhoneElement.isActionable() = clickable || longClickable || editable || scrollable || checked != null

internal fun phoneWithinSchema() = buildJsonObject {
    put("type", "string")
    put("description", "Optional exact row/section name or #id from group, e.g. Bob for the Edit button in Bob's row.")
}

internal fun PhoneElement.inGroup(within: String?) = within == null || within in groups

internal data class PhoneQuery(
    val query: String? = null,
    val within: String? = null,
    val interactive: Boolean = false,
    val start: Int = 0,
) {
    fun matches(element: PhoneElement): Boolean {
        if (!element.inGroup(within)) return false
        if (interactive && !element.isActionable()) return false
        val term = query ?: return true
        return if (term.startsWith('#')) element.resourceId == term.drop(1)
        else element.label.contains(term, ignoreCase = true) || element.state?.contains(term, ignoreCase = true) == true
    }

    companion object {
        fun from(params: JsonObject): PhoneQuery {
            fun word(key: String) = params[key]?.let { value ->
                require(value is JsonPrimitive && value.isString && value.content.isNotBlank()) { "Invalid $key" }
                value.content.trim()
            }
            val start = params["start"]?.let { (it as? JsonPrimitive)?.intOrNull ?: error("Invalid start") } ?: 0
            require(start >= 0) { "start must not be negative" }
            return PhoneQuery(word("query"), word("within"), (params["interactive"] as? JsonPrimitive)?.booleanOrNull == true, start)
        }
    }
}

// Small replies for crowded screens. The offset pages through matches, never through a re-numbered tree.
internal fun PhoneScreen.textPage(
    filter: PhoneQuery = PhoneQuery(),
    deliver: (PhoneElement) -> Unit = {},
): String = buildString {
    appendLine("App: ${appName()}")
    if (keyboardVisible) appendLine("Keyboard: visible")
    if (elements.isEmpty()) {
        append("No readable controls. Wait or use observe again; this page may not expose text.")
        return@buildString
    }
    var match = 0
    var shown = 0
    for (e in elements) {
        if (e.windowId != windowId || !filter.matches(e)) continue
        if (match++ < filter.start) continue
        if (shown > 0 && (length >= 10500 || shown >= 100)) {
            append("More: observe with start=${filter.start + shown} and the same filters.")
            return@buildString
        }
        shown++
        deliver(e)
        append("[${e.index}] ${e.className}")
        if (e.label.isNotBlank()) append(" ${JsonPrimitive(e.label)}")
        if (e.resourceId != null) append(" #${e.resourceId}")
        if (e.heading) append(" heading")
        if (e.clickable) append(" tap")
        if (e.longClickable) append(" long_press")
        if (e.editable) append(" type")
        if (e.scrollable) append(" scroll")
        if (!e.enabled) append(" disabled")
        if (e.selected) append(" selected")
        if (e.focused) append(" focused")
        e.checked?.let { append(if (it) " checked" else " unchecked") }
        if (!e.state.isNullOrBlank()) append(" state=${JsonPrimitive(e.state)}")
        if (e.parentIndex != null) append(" parent=${e.parentIndex}")
        if (e.groups.isNotEmpty()) append(" group=" + e.groups.takeLast(6).joinToString("/") { JsonPrimitive(it).toString() })
        appendLine(" @(${(e.left + e.right) / 2 * 1000 / width.coerceAtLeast(1)},${(e.top + e.bottom) / 2 * 1000 / height.coerceAtLeast(1)})")
    }
    if (shown == 0) append("No matching items. Use observe without filters for the page.")
    if (truncated) append(" Partial tree; try scrolling or observe again.")
}

// 只保留最近数页以检测原地踏步和循环，不随模型要求的查找页数累积整棵树。
internal class ScrollHistory {
    private val recent = ArrayDeque<List<PhoneElement>>()
    fun advance(visible: List<PhoneElement>): Boolean {
        if (visible in recent) return false
        if (recent.size >= 4) recent.removeFirst()
        recent.addLast(visible)
        return true
    }
}

internal inline fun visiblePhoneLabel(password: Boolean, visible: Boolean, inBounds: Boolean, read: () -> String): String? =
    if (password || !visible || !inBounds) null else read().takeIf(String::isNotBlank)
