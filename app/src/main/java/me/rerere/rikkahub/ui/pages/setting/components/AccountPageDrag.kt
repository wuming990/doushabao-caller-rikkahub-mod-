package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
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
    var ghost by mutableStateOf<AccountGhostFrame?>(null)
        private set
    private var sourceKey by mutableStateOf<String?>(null)

    // After saving, the real list already has its final order. Animate each displaced row
    // from its former position, revealing the dropped card from the indicated seam.
    private class Landing(
        val owner: String, val order: List<String>, val from: Int, val to: Int,
        val height: Float, val gap: Float, val reveal: Float,
    ) {
        val remaining = Animatable(1f)
        fun startOffset(index: Int): Float {
            val oldIndex = when {
                from < to && index >= from && index < to -> index + 1
                from > to && index > to && index <= from -> index - 1
                else -> return 0f
            }
            return -accountDragPreviewOffset(oldIndex, from, to, height, gap)
        }
    }
    private var landing by mutableStateOf<Landing?>(null)

    private fun attachedColumn() = column?.takeIf { it.isAttached }

    // Keep the measuring slot outside the moving layer. Reading animated window coordinates
    // as the next layout input would make tall cards jump back and forth at a boundary.
    @Composable
    fun slotModifier(key: String): Modifier {
        DisposableEffect(this, key) { onDispose { rows.remove(key) } }
        return Modifier.onGloballyPositioned { rows[key] = it }
    }

    fun cardModifier(key: String, index: Int): Modifier = Modifier.graphicsLayer {
        val motion = landing?.takeIf { it.order.getOrNull(index) == key }
        val remaining = motion?.remaining?.value ?: 0f
        val placed = motion?.owner == key
        alpha = when {
            sourceKey == key -> 0.22f
            placed -> 1f - remaining
            else -> 1f
        }
        translationY = (motion?.startOffset(index) ?: 0f) * remaining
        transformOrigin = if (placed) {
            TransformOrigin(0.5f, if (motion.to > motion.from) 1f else 0f)
        } else TransformOrigin.Center
        scaleY = if (placed) 1f - remaining else 1f
        scaleX = if (placed) 1f - remaining * 0.12f else 1f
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
        val motion = landing
        LaunchedEffect(motion, order) {
            if (motion != null) {
                try {
                    if (motion.order == order) coroutineScope {
                        if (motion.reveal != 0f && scrollState != null) {
                            launch { scrollState.animateScrollBy(motion.reveal, tween(170)) }
                        }
                        motion.remaining.animateTo(0f, tween(170))
                    }
                } finally {
                    if (landing === motion) landing = null
                }
            }
        }
        return Modifier
            .onGloballyPositioned { column = it }
            .pointerInput(this, scrollState, order, rawIds, preference, cardData, haptic) {
                val edgeSize = 56.dp.toPx()
                val maxSpeed = 680.dp.toPx()
                val tolerance = 36.dp.toPx()
                val band = 8.dp.toPx()
                val gap = AccountRowGap.roundToPx().toFloat()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
                    // Descendant buttons/switches consume their own down in Main before this parent.
                    // During the landing tween a visible card may still cover a different slot.
                    // Never bind this down to the account underneath it. Do not consume the event.
                    if (down.isConsumed || landing != null) return@awaitEachGesture
                    val start = attachedColumn()?.localToWindow(down.position) ?: return@awaitEachGesture
                    if (actions.values.any { it.isAttached && it.boundsInWindow().contains(start) }) return@awaitEachGesture
                    val from = order.indexOfFirst { key ->
                        rows[key]?.takeIf { it.isAttached }?.boundsInWindow()?.contains(start) == true
                    }
                    if (from < 0) return@awaitEachGesture
                    val base = attachedColumn() ?: return@awaitEachGesture
                    val snapshot = CardDrag(order[from], preference, rawIds, order)
                    val sizes = order.map { key -> rows[key]?.takeIf { it.isAttached }?.size }
                    var invalidated = false
                    fun consistent() = !invalidated && readCardData() == cardData && readPreference() == snapshot.base && readIds() == snapshot.raw &&
                        order.indices.all { rows[order[it]]?.takeIf { row -> row.isAttached }?.size == sizes[it] }
                    val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    if (held.id != down.id || currentEvent.changes.any { it.id != down.id && it.pressed } ||
                        !consistent()
                    ) return@awaitEachGesture

                    val slots = order.map { key ->
                        val row = rows[key]?.takeIf { it.isAttached } ?: return@awaitEachGesture
                        AccountDropSlot(base.localPositionOf(row, Offset.Zero).y, row.size.height.toFloat())
                    }
                    var pointer = base.localToWindow(held.position)
                    var moved = false
                    var previousIndex = from
                    fun contact(view: Rect) = accountDropPointer(
                        pointer.x, pointer.y, view.left, view.top, view.right, view.bottom, tolerance,
                    )
                    fun updateTarget(layout: LayoutCoordinates) {
                        val view = layout.boundsInWindow()
                        val hit = contact(view)
                        if (hit == null) {
                            ghost = null
                            sourceKey = null
                            return
                        }
                        val tip = layout.windowToLocal(Offset(hit.x, hit.y))
                        val hint = accountDropHint(slots, from, previousIndex, tip.y, band) ?: return
                        previousIndex = hint.index
                        sourceKey = snapshot.owner
                        val bounds = Rect(layout.windowToLocal(view.topLeft), layout.windowToLocal(view.bottomRight))
                        val (upper, lower) = accountGhostWindow(
                            bounds.top, bounds.bottom, layout.size.height.toFloat(), scrollState?.viewportSize?.toFloat() ?: 0f,
                        )
                        ghost = AccountGhostFrame(snapshot.owner, tip, bounds, bounds.copy(top = upper, bottom = lower), hint)
                    }
                    landing = null
                    updateTarget(base)
                    val autoScroll = scrollState?.let { scroll ->
                        scope.launch {
                            var previous = withFrameNanos { it }
                            var ramp = 0f
                            var direction = 0f
                            while (true) {
                                val now = withFrameNanos { it }
                                val seconds = ((now - previous) / 1_000_000_000f).coerceIn(0f, 0.05f)
                                previous = now
                                if (!consistent()) {
                                    invalidated = true
                                    ghost = null
                                    sourceKey = null // cancel the on-screen preview without waiting for the next pointer event
                                    break
                                }
                                if (!moved) continue // A stationary long press alone must not reorder.
                                val layout = attachedColumn() ?: break
                                updateTarget(layout)
                                val visible = layout.boundsInWindow()
                                val hit = contact(visible)
                                val fraction = if (hit == null) 0f else accountHintEdge(
                                    hit.y, start.y, visible.top, visible.bottom, edgeSize, band,
                                )
                                if (fraction * direction <= 0f) ramp = 0f
                                direction = fraction
                                if (fraction == 0f) continue
                                ramp = (ramp + seconds / 0.18f).coerceAtMost(1f)
                                val full = layout.boundsInWindow(clipBounds = false)
                                val delta = (fraction * ramp * maxSpeed * seconds).coerceIn(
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
                            val released = change.changedToUp()
                            change.consume() // Take over moves and up only after long press.
                            if (!released) {
                                moved = moved || abs(pointer.y - start.y) >= viewConfiguration.touchSlop
                                updateTarget(layout)
                                continue
                            }
                            // Never compute a second, different target on UP after a scroll frame.
                            val shown = ghost
                            if (moved && shown != null && contact(layout.boundsInWindow()) != null) {
                                val target = shown.hint.index
                                val next = snapshot.over(snapshot.owner, order[target])
                                next.finish(readPreference(), readIds(), consistent())?.let { encoded ->
                                    val height = slots[from].height
                                    val top = if (target > from) slots[target].bottom - height else slots[target].top
                                    val reveal = accountLandingScroll(
                                        top, height, shown.visible.top, shown.visible.bottom, 64.dp.toPx(),
                                    )
                                    save(encoded)
                                    landing = Landing(snapshot.owner, next.shown, from, target, height, gap, reveal)
                                }
                            }
                            break
                        }
                    } finally {
                        autoScroll?.cancel()
                        ghost = null
                        sourceKey = null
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
