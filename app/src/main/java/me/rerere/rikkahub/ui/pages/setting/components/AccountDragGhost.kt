package me.rerere.rikkahub.ui.pages.setting.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.R
import kotlin.math.roundToInt

internal data class AccountGhostFrame(
    val owner: String,
    val point: Offset,
    val visible: Rect,
    val window: Rect,
    val hint: AccountDropHint,
)

// v1063: a visual-only overlay. No copy of the account card, action targets or login data.
// A matchParentSize child never changes the height of the scrolling account list.
@Composable
internal fun BoxScope.AccountDragGhost(drag: AccountPageDrag, count: Int, label: (String) -> String?) {
    val frame = drag.ghost ?: return
    val name = label(frame.owner)?.trim() ?: return
    val side = remember(frame.owner) { AccountGhostSide() }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    Layout(
        modifier = Modifier.matchParentSize().drawBehind {
            val view = frame.visible
            val inset = minOf(5.dp.toPx(), view.width / 2f, view.height / 2f)
            val y = frame.hint.line.coerceIn(view.top + inset, view.bottom - inset)
            val left = Offset(view.left + inset, y)
            val right = Offset(view.right - inset, y)
            drawLine(colors.primary, left, right, 3.dp.toPx(), StrokeCap.Round)
            drawCircle(colors.primary, inset, left)
            drawCircle(colors.primary, inset, right)
        },
        content = {
            Row(
                modifier = Modifier.widthIn(max = 232.dp)
                    .shadow(6.dp, shape, clip = false)
                    .background(colors.primary.copy(alpha = 0.88f), shape)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Canvas(Modifier.size(10.dp, 16.dp)) {
                    for (column in 0..1) for (row in 0..2) {
                        drawCircle(colors.onPrimary, 1.4.dp.toPx(), Offset((2 + 6 * column).dp.toPx(), (2 + 6 * row).dp.toPx()))
                    }
                }
                Text(
                    text = name.ifEmpty { stringResource(R.string.account_display_order_unnamed) },
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${frame.hint.index + 1} / $count",
                    style = MaterialTheme.typography.labelLarge,
                    color = colors.onPrimary,
                    maxLines = 1,
                )
            }
        },
    ) { children, limits ->
        val view = frame.window
        val chip = children.single().measure(limits.copy(
            minWidth = 0, minHeight = 0,
            maxWidth = view.width.toInt().coerceIn(0, limits.maxWidth),
            maxHeight = view.height.toInt().coerceIn(0, limits.maxHeight),
        ))
        layout(limits.maxWidth, limits.maxHeight) {
            val point = side.position(
                frame.point.x, frame.point.y, view.left, view.top, view.right, view.bottom,
                chip.width.toFloat(), chip.height.toFloat(), 22.dp.toPx(), 12.dp.toPx(),
            )
            chip.place(point.x.roundToInt(), point.y.roundToInt())
        }
    }
}
