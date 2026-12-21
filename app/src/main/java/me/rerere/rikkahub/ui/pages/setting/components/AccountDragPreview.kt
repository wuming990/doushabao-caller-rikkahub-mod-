package me.rerere.rikkahub.ui.pages.setting.components

// v1057: all coordinates below describe the original layout, never an already animated row.
// Projecting from the same layout lets the finger reverse direction without reordering twice.
internal fun accountDragPreviewOffset(index: Int, from: Int, to: Int, draggedHeight: Float, gap: Float): Float {
    if (index < 0 || from < 0 || to < 0 || draggedHeight <= 0f || !draggedHeight.isFinite() || !gap.isFinite()) return 0f
    val space = draggedHeight + gap
    return when {
        from < index && index <= to -> -space
        to <= index && index < from -> space
        else -> 0f
    }
}

internal fun accountDragTranslation(
    pointerY: Float, grabbedAt: Float, rowTop: Float, rowHeight: Float, listTop: Float, listBottom: Float,
): Float {
    if (!pointerY.isFinite() || !grabbedAt.isFinite() || !rowTop.isFinite() || !rowHeight.isFinite() ||
        !listTop.isFinite() || !listBottom.isFinite() || rowHeight <= 0f || listBottom <= listTop) return 0f
    val top = (pointerY - grabbedAt).coerceIn(listTop, maxOf(listTop, listBottom - rowHeight))
    return top - rowTop
}

internal fun accountPreviewDropIndex(
    from: Int, rowCount: Int, translation: Float, rowTop: Float, rowHeight: Float, centerY: (Int) -> Float?,
): Int? {
    if (from !in 0 until rowCount || !rowTop.isFinite() || !rowHeight.isFinite() || rowHeight <= 0f ||
        !translation.isFinite() || translation == 0f) return null
    val edge = rowTop + translation + if (translation > 0f) rowHeight else 0f
    if (!edge.isFinite()) return null
    val candidates = if (translation > 0f) rowCount - 1 downTo from + 1 else 0 until from
    return candidates.firstOrNull { index ->
        val center = centerY(index)
        center != null && center.isFinite() && (if (translation > 0f) edge >= center else edge <= center)
    }
}

// v1063: use the fingertip for insertion, not the edge of an account's quota panel.
// Slots and the indicator stay in unscrolled list coordinates throughout the gesture.
internal data class AccountDropSlot(val top: Float, val height: Float) {
    val bottom get() = top + height
}
internal data class AccountDropHint(val index: Int, val line: Float)
internal data class AccountDropPoint(val x: Float, val y: Float)

internal fun accountDropHint(
    slots: List<AccountDropSlot>, from: Int, previous: Int, y: Float, margin: Float,
): AccountDropHint? {
    if (!y.isFinite() || from !in slots.indices || previous !in slots.indices) return null
    val origin = slots[from]
    val distance = y - y.coerceIn(origin.top, origin.bottom)
    // The probe's leading edge is exactly y. Retain the last side inside a small dead band,
    // including during edge scroll. Even a short row remains reachable from both directions.
    val to = accountPreviewDropIndex(from, slots.size, distance, origin.top, origin.height) { i ->
        val slot = slots[i]
        val band = minOf(margin, slot.height / 4f)
        val passed = if (i > from) i <= previous else i < previous
        slot.top + slot.height / 2f + if (passed) -band else band
    } ?: from
    // A single stable marker while still over the original row, even on very tall cards.
    val next = if (to > from) to + 1 else to
    val line = when (next) {
        0 -> slots.first().top
        slots.size -> slots.last().bottom
        else -> (slots[next - 1].bottom + slots[next].top) / 2f
    }
    return AccountDropHint(to, line)
}

internal fun accountDropPointer(
    x: Float, y: Float, left: Float, top: Float, right: Float, bottom: Float, tolerance: Float,
): AccountDropPoint? {
    if (right <= left || bottom <= top || !x.isFinite() || !y.isFinite() ||
        x < left - tolerance || x > right + tolerance || y < top - tolerance || y > bottom + tolerance
    ) return null
    return AccountDropPoint(x.coerceIn(left, right), y.coerceIn(top, bottom))
}

internal fun accountHintEdge(
    y: Float, startY: Float, top: Float, bottom: Float, edge: Float, slop: Float,
): Float {
    val fraction = accountPageEdgeFraction(y, top, bottom, edge)
    // Don't scroll just because the long press started near this edge.
    if (fraction < 0f && startY - y < minOf(slop, (startY - top) / 2f)) return 0f
    if (fraction > 0f && y - startY < minOf(slop, (bottom - startY) / 2f)) return 0f
    return fraction * kotlin.math.abs(fraction)
}

internal fun accountGhostPoint(
    x: Float, y: Float, left: Float, top: Float, right: Float, bottom: Float,
    width: Float, height: Float, lift: Float,
    below: Boolean = y - lift - height < top && y + lift + height <= bottom,
): AccountDropPoint {
    val target = if (below) y + lift else y - lift - height
    return AccountDropPoint(
        (x - width / 2f).coerceIn(left, maxOf(left, right - width)),
        top + accountDragTranslation(target, 0f, top, height, top, bottom),
    )
}

// Only reveal an unreadable drop. Don't pull a tall, already-visible card back to its header.
internal fun accountLandingScroll(top: Float, height: Float, start: Float, end: Float, margin: Float): Float {
    val part = minOf(margin, height, end - start)
    if (part <= 0f) return 0f
    return when {
        top + height < start + part -> top + height - start - part
        top > end - part -> top - end + part
        else -> 0f
    }
}

// Keep flip history for one gesture, not in saved account preferences.
internal class AccountGhostSide {
    private var below = false
    fun position(
        x: Float, y: Float, left: Float, top: Float, right: Float, bottom: Float,
        width: Float, height: Float, lift: Float, margin: Float,
    ): AccountDropPoint {
        // On a short split screen the old two flip thresholds could cross each other.
        // Preserve a dead band even when the chip can't fully clear the finger on either side.
        val gap = minOf(lift, ((bottom - top - 2f * height - margin) / 2f).coerceAtLeast(0f))
        val aboveSpace = y - top
        val belowSpace = bottom - y
        below = if (below) {
            aboveSpace < height + gap + margin &&
                (belowSpace >= height + gap || aboveSpace < belowSpace + margin)
        } else {
            aboveSpace < height + gap && belowSpace > aboveSpace + margin
        }
        return accountGhostPoint(x, y, left, top, right, bottom, width, height, gap, below)
    }
}

// The list may only peek into the scroll viewport. Let the chip use the rest of the page,
// without making any of that extra area a valid drop target.
internal fun accountGhostWindow(top: Float, bottom: Float, listHeight: Float, viewport: Float): Pair<Float, Float> {
    if (bottom - top >= viewport || viewport <= 0f) return top to bottom
    return when {
        top <= 0.5f && bottom < listHeight - 0.5f -> bottom - viewport to bottom
        bottom >= listHeight - 0.5f && top > 0.5f -> top to top + viewport
        else -> top to bottom
    }
}
