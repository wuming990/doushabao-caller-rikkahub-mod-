package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneScreen

internal fun PhoneScreen.sameSurface(other: PhoneScreen) =
    packageName == other.packageName && packages == other.packages && windowId == other.windowId &&
        width == other.width && height == other.height

internal data class PhoneObservation(val screen: PhoneScreen, val settled: Boolean)

/**
 * v1081：仅在执行手机工具时短暂采样，不在后台监听屏幕。先等一帧以上，再要求相邻两次
 * 读到相同结果。下一步已知时直接等它的目标；加载慢时逐渐减少采样，超时不猜下一次点击。
 */
internal suspend fun awaitPhoneScreen(
    before: PhoneScreen?,
    opening: String? = null,
    next: PhoneStep? = null,
    performed: PhoneStep? = null,
    leavingSelf: suspend () -> Boolean = { false },
    stayOn: PhoneScreen? = null,
    read: suspend () -> PhoneScreen,
): PhoneObservation {
    var latest: PhoneScreen? = null
    val timeout = when {
        next != null -> 4500L
        opening != null -> 3000L
        else -> 1500L
    }
    val ready = withTimeoutOrNull(timeout) {
        var pause = 80L
        var waited = 0L
        while (true) {
            delay(pause)
            waited += pause
            val previous = latest
            val current = read()
            latest = current
            if (stayOn != null && !stayOn.sameSurface(current)) return@withTimeoutOrNull false
            if (current.packages.any { it in PHONE_USE_BLOCKED_APPS }) break
            val expectedApp = opening ?: if (next != null) before?.packageName else null
            val appReady = expectedApp == null || current.packageName == expectedApp
            if (next != null && opening == null && before != null && current.packageName != null) {
                // 切出应用、出现遮挡或弹窗：不能等它消失再按原计划追点。
                if (!appReady || before.width != current.width || before.height != current.height ||
                    current.packages != before.packages || current.windowId != before.windowId &&
                    (!next.markerWasAbsent(before) || current.elements.any { it.windowId == before.windowId })
                ) return@withTimeoutOrNull false
            }
            val loaded = appReady && current.elements.isNotEmpty() && !leavingSelf()
            val found = loaded && (next == null || next.matching(current).isNotEmpty())
            // v1085：成组按键是在原地输入，不是等着翻页。两次采样均要核对同一焦点与整组按键。
            if (next?.keypad != null) {
                if (!found || next.matching(current).size != 1) return@withTimeoutOrNull false
                if (current == previous) break
                pause = 110L
                continue
            }
            // 倒计时、横幅或焦点变化不证明换了页面。原地填表、滚动及点选该输入框后填写除外。
            val inPlace = performed?.action == "scroll" || performed?.action == "type" && !performed.submit
            val stillOldTarget = opening == null && !inPlace && next != null && before != null &&
                next.isPriorTarget(before, current, performed)
            // 没有变化时给异步跳转一点时间，不能把点击前的旧画面当成操作成功的证据。
            val stable = current == previous || (next != null && found && previous != null &&
                current.sameSurface(previous) && next.matching(current) == next.matching(previous))
            if (found && stable && !stillOldTarget && (opening != null || current != before || next == null && waited >= 480L)) break
            pause = if (found && !stillOldTarget) 110L else (pause + 65L).coerceAtMost(320L)
        }
        true
    }
    return PhoneObservation(latest ?: read(), ready == true)
}

/**
 * 名称、序号和焦点都可能在同一个控件上变化。对输入框要跨选择器比较旧控件；
 * 没有可靠 ID 时不能靠重新编号证明换页。出现明确的新标题、主动聚焦本框则不必等待。
 */
private fun PhoneStep.isPriorTarget(before: PhoneScreen, current: PhoneScreen, performed: PhoneStep?): Boolean {
    val targetNow = matching(current).singleOrNull() ?: return false
    if (hasMarker(current) && markerWasAbsent(before)) return false
    if (action == "type" && performed?.action == "tap" && targetNow.focused) {
        // 只比较刚刚点中的那一个框；另一个缺少资源 ID 的框不能否决这次明确聚焦。
        val tapped = performed.matching(before).singleOrNull()
        if (tapped != null && tapped.editable && !tapped.focused && tapped.windowId == targetNow.windowId &&
            tapped.index == targetNow.index && tapped.resourceId == targetNow.resourceId &&
            tapped.label == targetNow.label && tapped.className == targetNow.className
        ) return false
    }
    val candidates = if (action == "type") {
        before.elements.filter { it.editable && it.windowId == before.windowId }
    } else copy(expect = null).matching(before)
    return candidates.any { old ->
        old.windowId == targetNow.windowId &&
            (old.resourceId == targetNow.resourceId || old.resourceId == null || targetNow.resourceId == null)
    }
}

// v1085：部分数字键盘只重绘算式，读屏文字一直为空；也可能插入一个结果框，改变后续编号。
// 不依赖包名、控件类型、clickable 或旧编号。普通菜单/延迟跳转仍走原来的旧目标判断。
internal class KeypadPair private constructor(
    private val original: PhoneScreen,
    private val first: PhoneElement,
    private val second: PhoneElement,
    private val field: PhoneElement,
    private val buttons: List<PhoneElement>,
    private val displayEnd: Int,
) {
    fun stillHere(screen: PhoneScreen): Boolean = original.sameSurface(screen) &&
        original.keyboardVisible == screen.keyboardVisible && !screen.truncated &&
        screen.field() == field && screen.buttons() == buttons && sameOtherFields(screen) &&
        screen.clear(first) && screen.clear(second)

    private fun sameOtherFields(screen: PhoneScreen): Boolean {
        fun others(s: PhoneScreen) = s.elements.filter { it.editable && !it.focused }.map { it.copy(index = 0) }
        val before = others(original)
        val after = others(screen)
        if (before == after) return true
        // 保留已有其他输入框的身份与文字，只容许单个独立算式结果在焦点框下方出现或刷新。
        fun result(e: PhoneElement) = e.windowId == field.windowId && e.top >= field.bottom &&
            e.bottom <= displayEnd && e.left < field.right && e.right > field.left &&
            !e.scrollable && e.checked == null && when (e.resourceId) {
                "result", "answer" -> true
                null -> e.label.isEmpty() && e.className == field.className && !e.clickable &&
                    e.left == field.left && e.right == field.right
                else -> false
            }
        if (after.count(::result) > 1 || before.count(::result) > 1 ||
            before.filterNot(::result) != after.filterNot(::result)) return false
        val old = before.singleOrNull(::result)
        val latest = after.singleOrNull(::result)
        // 明确的结果行可增减、变宽或变窄，不能把前后两个不同的输入框当成一次重新编号。
        return old == null || latest == null || old.resourceId == latest.resourceId && old.className == latest.className
    }

    companion object {
        private fun PhoneScreen.field() = elements.singleOrNull { it.focused && it.editable && it.windowId == windowId }
            ?.copy(index = 0, label = "")

        private fun PhoneScreen.buttons() = elements.filterNot { it.editable }.map { it.copy(index = 0) }

        private fun PhoneScreen.clear(key: PhoneElement): Boolean {
            val x = (key.left + key.right) / 2
            val y = (key.top + key.bottom) / 2
            return elements.none { other -> x in other.left until other.right && y in other.top until other.bottom &&
                other.copy(index = 0) != key.copy(index = 0) }
        }

        private fun PhoneElement.isKey() = !editable && !scrollable && checked == null &&
            label.length == 1 && label.isNotBlank() && left < right && top < bottom

        fun from(screen: PhoneScreen, performed: PhoneStep, next: PhoneStep): KeypadPair? {
            if (performed.action != "tap" || next.action != "tap" || screen.truncated) return null
            val field = screen.field() ?: return null
            val a = performed.matching(screen).singleOrNull() ?: return null
            val b = next.matching(screen).singleOrNull {
                !it.editable || !it.focused || next.target.startsWith('#')
            } ?: return null
            if (!screen.clear(a) || !screen.clear(b)) return null
            // 数字菜单和导航按钮不等于输入键盘。验证同一个计算键区的数字行列和相邻运算列。
            val cells = screen.elements.filter { it.windowId == screen.windowId && it.isKey() && it.top >= field.bottom }
            fun cell(c: Char) = cells.singleOrNull { it.label[0] == c }
            fun PhoneElement.cx() = (left + right) / 2
            fun PhoneElement.cy() = (top + bottom) / 2
            fun aligned(row: PhoneElement, col: PhoneElement, key: PhoneElement) =
                row.cy() in key.top until key.bottom && col.cx() in key.left until key.right
            val digits = ('1'..'9').map { cell(it) ?: return null }
            val rows = listOf(digits[0], digits[3], digits[6])
            val columns = digits.take(3)
            if (rows.sortedBy { it.cy() }.zipWithNext().any { (u, v) -> u.bottom > v.top } ||
                columns.sortedBy { it.cx() }.zipWithNext().any { (u, v) -> u.right > v.left } ||
                digits.indices.any { !aligned(rows[it / 3], columns[it % 3], digits[it]) }
            ) return null
            val zero = cell('0') ?: return null
            if (zero.top < rows.maxOf { it.bottom } || columns.none { aligned(zero, it, zero) }) return null
            val step = (columns.maxOf { it.cx() } - columns.minOf { it.cx() }) / 2
            // 一个跨行的“＋”或远处的缩放栏都不是运算列。每行各有独立键，几何与数字键相邻。
            val ops = cells.filter { op ->
                val row = rows.singleOrNull { aligned(it, op, op) }
                row != null && op.label[0] in "+-−×*/÷" && op.cy() in row.top until row.bottom &&
                    (op.left >= columns.maxOf { it.right } || op.right <= columns.minOf { it.left }) &&
                    columns.minOf { kotlin.math.abs(it.cx() - op.cx()) } in step*2/3..step*4/3
            }
            val column = ops.firstOrNull { op ->
                val sameColumn = ops.filter { op.cx() in it.left until it.right }.sortedBy { it.top }
                sameColumn.map { it.label }.distinct().size >= 2 &&
                    sameColumn.zipWithNext().all { (u,v) -> u.bottom <= v.top } &&
                    rows.all { row -> sameColumn.count { aligned(row, op, it) } == 1 }
            } ?: return null
            fun inPad(key: PhoneElement) = key in digits || key == zero ||
                (key in ops && aligned(key, column, key)) || (key in cells && key.label[0] in "=.,%" &&
                    (columns + column).any { aligned(zero, it, key) })
            if (!inPad(a) || !inPad(b)) return null
            return KeypadPair(screen, a, b, field, screen.buttons(), digits.minOf { it.top })
        }
    }
}

/** Only compare against a screen reported by this tool instance. observe always returns a new full base. */
internal fun phoneScreenFeedback(base: PhoneScreen?, current: PhoneScreen): String {
    if (base == null || !base.sameSurface(current) || current.elements.isEmpty() ||
        current.truncated || base.truncated || base.appLabel != current.appLabel
    ) return describe(current)
    val changed = current.elements.filterIndexed { i, e -> base.elements.getOrNull(i) != e }
    val removed = current.elements.size until base.elements.size
    val patch = buildString {
        appendLine("App: ${current.appName()}")
        if (current.keyboardVisible != base.keyboardVisible) {
            appendLine(if (current.keyboardVisible) "Keyboard: visible" else "Keyboard: hidden")
        }
        if (changed.isEmpty() && removed.isEmpty()) {
            append("Elements unchanged. Use observe for the full list.")
        } else {
            appendLine("Elements changed (others unchanged; observe for full list):")
            if (!removed.isEmpty()) appendLine("Removed: [${removed.first}]..[${removed.last}]")
            for (element in changed) appendElement(current, element)
        }
    }.trimEnd()
    return if (changed.size * 2 >= current.elements.size || current.elements.size <= 3) {
        val full = describe(current)
        if (patch.length < full.length) patch else full
    } else patch
}

// v1092：筛选、分页和换窗后的第一份回复必须能独立阅读；不能让隐藏的编号混进差分基准。
internal data class TextFeedback(val text: String, val complete: Boolean)

internal fun phoneTextFeedback(base: PhoneScreen?, current: PhoneScreen, filter: PhoneQuery, deliver: (PhoneElement) -> Unit): TextFeedback {
    val full = filter == PhoneQuery() && !current.truncated && current.elements.size <= 100 &&
        current.elements.all { it.windowId == current.windowId }
    if (full && base != null && current.sameSurface(base) && current.appLabel == base.appLabel &&
        current.elements.isNotEmpty() && current.elements.size == base.elements.size &&
        current.keyboardVisible == base.keyboardVisible) {
        val changed = current.elements.filterIndexed { i, e -> e != base.elements[i] }
        if (changed.isEmpty()) return TextFeedback("Controls unchanged. Use observe for the page.", true)
        if (changed.size * 2 < current.elements.size) {
            val partial = current.copy(elements = changed).textPage()
            if (partial.length < 10500) {
                changed.forEach(deliver)
                return TextFeedback("Changes (other indexes unchanged):\n$partial", true)
            }
        }
    }
    val page = current.textPage(filter, deliver)
    return TextFeedback(page, full && page.length < 10500)
}
