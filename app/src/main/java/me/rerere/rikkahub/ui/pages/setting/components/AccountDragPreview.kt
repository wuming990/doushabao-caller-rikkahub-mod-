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
