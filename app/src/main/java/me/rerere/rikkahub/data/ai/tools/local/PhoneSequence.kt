package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneScreen

// v1081：跨页时旧的序号和坐标不再代表同一个目标。连做按当前屏幕上的名称定位。
private val sequenceActions = listOf("open_app", "tap", "long_press", "type", "scroll")
internal const val PHONE_TARGET_HELP = "Exact visible label, #resource-id, or @input for the only editable field."

internal fun phoneStepsSchema(textOnly: Boolean = false) = buildJsonObject {
    put("type", "array")
    put("description", "Only for batch. Optional open_app first, then target each step by name, not a number or coordinate.")
    put("items", buildJsonObject {
        put("type", "object")
        put("required", buildJsonArray { add("action") })
        put("properties", buildJsonObject {
            put("action", buildJsonObject {
                put("type", "string")
                put("enum", buildJsonArray { sequenceActions.forEach { add(it) } })
            })
            put("app", buildJsonObject { put("type", "string"); put("description", "Exact app name or package") })
            put("expect", buildJsonObject {
                put("type", "string")
                put("description", "Known page marker: another unique heading or #id. Use when switching windows in one app.")
            })
            if (textOnly) put("within", phoneWithinSchema())
            put("target", buildJsonObject { put("type", "string"); put("description", PHONE_TARGET_HELP) })
            put("text", buildJsonObject { put("type", "string") })
            put("submit", buildJsonObject { put("type", "boolean"); put("description", "Press enter after typing") })
            put("direction", buildJsonObject { put("type", "string") })
        })
    })
}

internal data class PhoneStep(
    val action: String,
    val target: String,
    val text: String? = null,
    val submit: Boolean = false,
    val direction: String = "down",
    val expect: String? = null,
    // v1085：仅前一步确认为同一组按键后，由本机绑定；不是模型参数，也不跨请求保存。
    val keypad: KeypadPair? = null,
    val within: String? = null,
) {
    private fun markerCount(screen: PhoneScreen): Int? {
        val marker = expect ?: return null
        if (screen.truncated) return null
        return screen.elements.count { e ->
            e.windowId == screen.windowId &&
                (if (marker.startsWith('#')) e.resourceId == marker.drop(1) else e.label == marker)
        }
    }

    // 旧画面上有多个同名标题、后来只剩一个，不等于跳到了新页面。
    fun markerWasAbsent(screen: PhoneScreen) = markerCount(screen) == 0
    fun hasMarker(screen: PhoneScreen) = markerCount(screen) == 1

    fun matching(screen: PhoneScreen): List<PhoneElement> {
        if (screen.truncated || (expect != null && !hasMarker(screen))) return emptyList()
        if (keypad != null && !keypad.stillHere(screen)) return emptyList()
        val matches = screen.elements.filter { e ->
            (keypad == null || !e.editable || !e.focused || target.startsWith('#')) &&
            e.windowId == screen.windowId && e.inGroup(within) &&
                (action != "type" || e.editable) && (action != "scroll" || e.scrollable) &&
                when {
                    target == "@input" -> e.editable
                    target.startsWith('#') -> e.resourceId == target.drop(1)
                    else -> e.label == target
                }
        }
        // v1092：只合并可点击行内同名的静态文字；两个独立按钮仍然必须区分。
        if (matches.size > 1 && action in setOf("tap", "long_press")) {
            val actions = matches.filter { it.isActionable() }.mapTo(mutableSetOf()) { it.index }
            if (actions.isNotEmpty()) {
                val distinct = matches.filterNot { item -> !item.isActionable() &&
                    screen.ancestors(item).firstOrNull { it.isActionable() }?.let {
                        it.index in actions && (it.clickable || it.longClickable)
                    } == true }
                if (distinct.size < matches.size) {
                    val first = distinct.singleOrNull()
                    return if (expect != null && first != null && (first.label == expect || "#${first.resourceId}" == expect)) emptyList() else distinct
                }
            }
        }
        // 辅助标题不能替模型在两个同名项之间做选择。只在候选唯一后检查是否与标题重叠。
        val only = matches.singleOrNull() ?: return matches
        return if (expect != null && (only.label == expect || "#${only.resourceId}" == expect)) emptyList() else matches
    }

    fun locate(screen: PhoneScreen, textOnly: Boolean = false): PhoneElement {
        check(!screen.truncated) { if (textOnly) "Partial list. Use observe." else "Partial list: use an explicit element index or screenshot." }
        val found = matching(screen)
        check(found.isNotEmpty()) { if (textOnly) "Target not found. Use observe or find." else "Target not found. Observe or use screenshot." }
        check(found.size == 1) { "Ambiguous target. Choose the intended element from the current screen." }
        return found.single()
    }
}

/** Validate the entire plan before the first action. No recursive batches or speculative index reuse. */
internal fun parsePhoneSteps(params: JsonObject, textOnly: Boolean = false): List<PhoneStep> {
    val steps = params["steps"] as? JsonArray ?: error("batch needs steps")
    require(steps.isNotEmpty()) { "batch needs at least one step" }
    return steps.mapIndexed { index, value ->
        val obj = value as? JsonObject ?: error("Step ${index + 1} must be an object")
        fun string(key: String) = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val action = string("action") ?: error("Step ${index + 1} needs action")
        require(action in sequenceActions) { "Unsupported batch action at step ${index + 1}" }
        val valid = when (action) {
            "open_app" -> setOf("action", "app")
            "type" -> setOf("action", "target", "text", "submit")
            "scroll" -> setOf("action", "target", "direction")
            else -> setOf("action", "target")
        }
        val expect = string("expect")?.trim()
        if ("expect" in obj) require(action != "open_app" && !expect.isNullOrBlank() && expect != "@input") { "Invalid page marker" }
        val scope = string("within")?.trim()
        if ("within" in obj) require(textOnly && action != "open_app" && !scope.isNullOrEmpty()) { "Invalid row or section" }
        require((valid + "expect" + "within").containsAll(obj.keys)) { "Unexpected fields at step ${index + 1}. Batch uses target, not coordinates or element." }
        val key = if (action == "open_app") "app" else "target"
        val target = string(key)?.trim().orEmpty()
        require(target.isNotBlank()) { "Missing $key at step ${index + 1}" }
        require(index == 0 || action != "open_app") { "Only the first step can open an app" }
        val input = string("text")
        require(action != "type" || input != null) { "type needs text" }
        val submit = if ("submit" in obj) (obj["submit"] as? JsonPrimitive)?.booleanOrNull
            ?: error("submit must be a boolean") else false
        val direction = if ("direction" in obj) string("direction") ?: error("Invalid direction") else "down"
        require(direction in listOf("down", "up", "left", "right")) { "Invalid scroll direction" }
        require(expect != target) { "Use a separate page marker" }
        PhoneStep(action, target, input, submit, direction, expect, within = scope)
    }
}
