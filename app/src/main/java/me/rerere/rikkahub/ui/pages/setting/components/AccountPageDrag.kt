package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlin.math.abs

internal val LocalAccountPageScrollState = staticCompositionLocalOf<ScrollState?> { null }

internal val LocalAccountDrag = staticCompositionLocalOf<AccountPageDrag?> { null }

@Composable
internal fun Modifier.accountDragAction(): Modifier = LocalAccountDrag.current?.let { drag ->
    this.then(drag.actionBounds())
} ?: this

internal class AccountPageDrag {
    private val actions = mutableMapOf<Any, LayoutCoordinates>()
    // Passive geometry, no pointer interception. Even a disabled button remains a non-drag target.
    @Composable fun actionBounds(): Modifier {
        val token = remember(this) { Any() }
        DisposableEffect(this, token) { onDispose { actions.remove(token) } }
        return Modifier.onGloballyPositioned { actions[token] = it }
    }


    private val rows = mutableMapOf<String, LayoutCoordinates>()
    private var column: LayoutCoordinates? = null
    private var sourceKey by mutableStateOf<String?>(null)
    private var sourceIndex by mutableIntStateOf(-1)
    private var previewIndex by mutableIntStateOf(-1)
    private var translation by mutableFloatStateOf(0f)
    private var sourceHeight by mutableFloatStateOf(0f)

    private fun attachedColumn() = column?.takeIf { it.isAttached }

    // Keep the measuring slot outside the moving layer. Reading animated window coordinates
    // as the next layout input would make tall cards jump back and forth at a boundary.
    @Composable
    fun slotModifier(key: String): Modifier {
        DisposableEffect(this, key) { onDispose { rows.remove(key) } }
        return Modifier.zIndex(if (sourceKey == key) 1f else 0f)
            .onGloballyPositioned { rows[key] = it }
    }

    @Composable
    fun cardModifier(key: String, index: Int): Modifier {
        val gap = with(LocalDensity.current) { AccountRowGap.toPx() }
        val neighborTarget = accountDragPreviewOffset(index, sourceIndex, previewIndex, sourceHeight, gap)
        val neighbor by animateFloatAsState(neighborTarget, tween(115), label = "accountDropSlot")
        return Modifier.graphicsLayer {
            val active = sourceKey
            translationY = when {
                active == null -> 0f // the real layout now owns the saved order (or was cancelled)
                active == key -> translation
                else -> neighbor
            }
            shadowElevation = if (active == key) 5.dp.toPx() else 0f
        }
    }

    @Composable
    fun listModifier(
        scrollState: ScrollState?,
        order: List<String>,
        rawIds: List<String>,
        preference: String,
        currentPreference: () -> String,
        currentIds: () -> List<String>,
        currentCardData: () -> List<*>,
        cardData: List<*>,
        onSave: (String) -> Unit,
    ): Modifier {
        val scope = rememberCoroutineScope()
        val haptic = LocalHapticFeedback.current
        val readPreference by rememberUpdatedState(currentPreference)
        val readIds by rememberUpdatedState(currentIds)
        val readCardData by rememberUpdatedState(currentCardData)
        val save by rememberUpdatedState(onSave)
        return Modifier
            .onGloballyPositioned { column = it }
            .pointerInput(this, scrollState, order, rawIds, preference, cardData, haptic) {
                val edgeSize = 56.dp.toPx()
                val maxSpeed = 900.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                    // Descendant buttons/switches consume their own down in Main before this parent.
                    if (down.isConsumed) return@awaitEachGesture
                    val start = attachedColumn()?.localToWindow(down.position) ?: return@awaitEachGesture
                    if (actions.values.any { it.isAttached && it.boundsInWindow().contains(start) }) return@awaitEachGesture
                    val from = order.indexOfFirst { key ->
                        rows[key]?.takeIf { it.isAttached }?.boundsInWindow()?.contains(start) == true
                    }
                    if (from < 0) return@awaitEachGesture
                    val original = rows[order[from]]?.takeIf { it.isAttached } ?: return@awaitEachGesture
                    val grabbedAt = start.y - original.localToWindow(Offset.Zero).y
                    val snapshot = CardDrag(order[from], preference, rawIds, order)
                    val sizes = order.map { key -> rows[key]?.takeIf { it.isAttached }?.size }
                    var invalidated = false
                    fun consistent() = !invalidated && readCardData() == cardData && readPreference() == snapshot.base && readIds() == snapshot.raw &&
                        order.indices.all { rows[order[it]]?.takeIf { row -> row.isAttached }?.size == sizes[it] }
                    val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    if (held.id != down.id || currentEvent.changes.any { it.id != down.id && it.pressed } ||
                        !consistent()
                    ) return@awaitEachGesture

                    var pointer = start
                    var moved = false
                    fun updateTarget(visible: Rect?): String? {
                        if (!consistent()) return null
                        val layout = attachedColumn() ?: return null
                        val slot = rows[snapshot.owner]?.takeIf { it.isAttached } ?: return null
                        val top = slot.localToWindow(Offset.Zero).y
                        val height = slot.size.height.toFloat()
                        val listTop = layout.localToWindow(Offset.Zero).y
                        sourceHeight = height
                        translation = if (moved) accountDragTranslation(pointer.y, grabbedAt, top, height, listTop, listTop + layout.size.height) else 0f
                        val to = if (moved && visible?.contains(pointer) == true) {
                            accountPreviewDropIndex(from, order.size, translation, top, height) { index ->
                                rows[order[index]]?.takeIf { it.isAttached }?.let { row ->
                                    row.localToWindow(Offset(0f, row.size.height / 2f)).y
                                }
                            }
                        } else null
                        previewIndex = to ?: from
                        return to?.let(order::get)
                    }

                    sourceIndex = from
                    previewIndex = from
                    sourceHeight = original.size.height.toFloat()
                    translation = 0f
                    sourceKey = snapshot.owner
                    val autoScroll = scrollState?.let { scroll ->
                        scope.launch {
                            var previous = withFrameNanos { it }
                            while (true) {
                                val now = withFrameNanos { it }
                                val seconds = ((now - previous) / 1_000_000_000f).coerceIn(0f, 0.05f)
                                previous = now
                                if (!consistent()) {
                                    invalidated = true
                                    sourceKey = null // cancel the on-screen preview without waiting for the next pointer event
                                    break
                                }
                                if (!moved) continue // A stationary long press alone must not reorder.
                                val layout = attachedColumn()
                                // The clipped bounds already include the host's verticalScroll viewport.
                                val visible = layout?.boundsInWindow()
                                updateTarget(visible)
                                if (layout == null || visible == null || !visible.contains(pointer)) continue
                                val fraction = accountPageEdgeFraction(pointer.y, visible.top, visible.bottom, edgeSize)
                                if (fraction == 0f) continue
                                val full = layout.boundsInWindow(clipBounds = false)
                                val delta = (fraction * maxSpeed * seconds).coerceIn(
                                    minOf(0f, full.top - visible.top), maxOf(0f, full.bottom - visible.bottom),
                                )
                                if ((delta < 0f && scroll.canScrollBackward) || (delta > 0f && scroll.canScrollForward)) {
                                    scroll.scrollBy(delta)
                                }
                            }
                        }
                    }
                    try {
                        haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            // Compose marks the synthesized up on pointer cancellation as consumed.
                            if (change.isConsumed || !consistent() || event.changes.any { it.id != down.id && it.pressed }) break
                            val layout = attachedColumn() ?: break
                            pointer = layout.localToWindow(change.position)
                            moved = moved || abs(pointer.y - start.y) >= viewConfiguration.touchSlop
                            val to = updateTarget(layout.boundsInWindow())
                            val released = change.changedToUp()
                            change.consume() // Take over moves and up only after long press.
                            if (released) {
                                if (to != null) {
                                    snapshot.over(snapshot.owner, to).finish(readPreference(), readIds(), consistent())?.let(save)
                                }
                                break
                            }
                        }
                    } finally {
                        autoScroll?.cancel()
                        sourceKey = null
                        sourceIndex = -1
                        previewIndex = -1
                        sourceHeight = 0f
                        translation = 0f
                        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                    }
                }
            }
    }
}

internal fun accountPageEdgeFraction(pointerY: Float, top: Float, bottom: Float, edgeSize: Float): Float {
    val band = minOf(edgeSize, (bottom - top) / 2f)
    if (band <= 0f || pointerY !in top..bottom) return 0f
    return when {
        pointerY - top < band -> (pointerY - top) / band - 1f
        bottom - pointerY < band -> 1f - (bottom - pointerY) / band
        else -> 0f
    }
}
