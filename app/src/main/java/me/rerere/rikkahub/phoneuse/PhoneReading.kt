package me.rerere.rikkahub.phoneuse

// v1092：只保存位置和跟随状态。正文仍由本次实际回复提供，不另外存储聊天。
internal data class WatchOffset(val x: Int, val y: Int) {
    fun moved(dx: Int, dy: Int, screenWidth: Int, screenHeight: Int, width: Int, height: Int) = WatchOffset(
        (x + dx).coerceIn(0, (screenWidth - width).coerceAtLeast(0)),
        (y + dy).coerceIn(0, (screenHeight - height).coerceAtLeast(0)),
    )
}

internal class PhoneReading {
    private var touching = false
    private var offset = 0
    var following = true
        private set

    fun begin(y: Int) {
        touching = true
        following = false
        offset = y
    }

    fun scrolled(y: Int, max: Int) {
        offset = y
        following = !touching && y >= max
    }

    fun end(y: Int, max: Int) {
        touching = false
        scrolled(y, max)
    }

    fun latest() {
        touching = false
        following = true
    }

    fun position(max: Int): Int = if (following) max else offset.coerceIn(0, max)
}

internal fun gestureNeedsSpace(bounds: TouchRect?, ready: Boolean, x: Float, y: Float): Boolean =
    bounds != null && (!ready || bounds.covers(x, y))
