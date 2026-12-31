package me.rerere.rikkahub.phoneuse

// v1084：只有屏幕和单个目标窗口逐像素对齐时，才可让小窗留在屏幕上截图。
internal data class WindowCandidate(
    val id: Int,
    val width: Int,
    val height: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val obstructed: Boolean = false,
) {
    fun canCapture(sdk: Int, target: Int?, watching: Boolean): Boolean =
        sdk >= 34 && watching && !obstructed && id >= 0 && id == target &&
            width > 0 && height > 0 && left == 0 && top == 0 && right == width && bottom == height

    fun accepts(bitmapWidth: Int, bitmapHeight: Int, current: WindowCandidate?): Boolean =
        this == current && width == bitmapWidth && height == bitmapHeight
}

internal data class TouchRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun covers(x: Float, y: Float): Boolean = x >= left - 1 && x <= right + 1 && y >= top - 1 && y <= bottom + 1
}

internal enum class WatchLayer { HIDDEN, CAPTION, WITH_BUTTONS }

// Only accessed on Main. A later stream update, or even a different chat, cannot undo a pending yield.
internal class WatchBarrier {
    private var hidden = 0
    private var buttonsAway = 0

    fun layer(active: Boolean): WatchLayer = when {
        !active || hidden > 0 -> WatchLayer.HIDDEN
        buttonsAway > 0 -> WatchLayer.CAPTION
        else -> WatchLayer.WITH_BUTTONS
    }

    suspend fun <T> yielding(full: Boolean, refresh: () -> Unit, action: suspend () -> T): T {
        if (full) hidden++ else buttonsAway++
        return try {
            refresh()
            action()
        } finally {
            if (full) hidden-- else buttonsAway--
            refresh()
        }
    }
}

// v1084：按下和抬手之间内容可以刷新，控件不能易主。
internal data class WatchOwner(val chat: kotlin.uuid.Uuid, val reply: kotlin.uuid.Uuid, val job: kotlinx.coroutines.Job?) {
    fun invokeIfCurrent(current: WatchOwner?, action: () -> Unit) {
        if (this == current && job?.isActive == true) action()
    }
}

// v1085：截图在缩放、JPEG 编码和写入聊天之前，只核对本机小窗状态栏原来所在的区域。
// 使用小窗本身的半透明底色和浅蓝状态字，不加水印、不保存原图或正文。
internal const val CAPTION_BG = 0xed202328.toInt()
internal const val CAPTION_INK = 0xffabd5ff.toInt()

internal data class CaptionBand(val x: Int, val y: Int, val width: Int, val height: Int) {
    fun fits(w: Int, h: Int) = x >= 0 && y >= 0 && width > 0 && height > 0 && width <= w - x && height <= h - y

    // 对照本次小窗真实状态字的笔画和留白；正常深色页面上的蓝色图标不是本应用的小窗。
    fun mask(render: IntArray): CaptionMask? {
        if (render.isEmpty() || render.size != width * height) return null
        val glyph = render.indices.filter { render[it] ushr 24 >= 190 }.toIntArray()
        if (glyph.size < 8) return null
        val left = glyph.minOf { it % width }
        val right = glyph.maxOf { it % width }
        val gaps = (glyph.first() / width..glyph.last() / width).flatMap { row ->
            (left..right).map { row * width + it }.filter { render[it] ushr 24 == 0 }
        }.toIntArray()
        return if (gaps.size < 8) null else CaptionMask(this, glyph, gaps)
    }
}

internal class CaptionMask(val band: CaptionBand, private val glyph: IntArray, private val gaps: IntArray) {
    fun sameAs(other: CaptionMask?) = other != null && band == other.band && glyph.contentEquals(other.glyph)

    fun containsCaption(pixels: IntArray): Boolean {
        if (pixels.size != band.width * band.height) return false
        // 底色的 237/255 与任意底图混合后，三个分量各自最多再增加 18。给合成取整留余量。
        fun background(c: Int) = (c ushr 16 and 255) in 26..52 && (c ushr 8 and 255) in 29..55 && (c and 255) in 33..60
        fun ink(c: Int) = (c ushr 16 and 255) in 128..183 && (c ushr 8 and 255) in 157..228 && (c and 255) in 188..255
        if (pixels.count(::background) < pixels.size * 2 / 3) return false
        for (dy in -1..1) for (dx in -1..1) {
            val offset = dy * band.width + dx
            // 软件画笔和设备显示可能错开一个像素。不能只凭几颗蓝点判定遮挡。
            if (glyph.count { ink(pixels.getOrElse(it + offset) { 0 }) } * 2 >= glyph.size &&
                gaps.count { background(pixels.getOrElse(it + offset) { 0 }) } * 2 >= gaps.size
            ) return true
        }
        return false
    }
}

// 仅在状态栏换位、更新或撤窗后短暂比对上一帧；不永久用旧位置去判断其它应用。
internal class RecentCaption {
    private var expires = 0L
    private var previous: CaptionMask? = null
    fun record(mask: CaptionMask?, now: Long) {
        if (mask != null || now >= expires) previous = mask
        expires = now + 600L
    }
    fun pending(now: Long): Boolean = now < expires
    fun mask(now: Long): CaptionMask? {
        if (!pending(now)) previous = null
        return previous
    }
}

// 仅残影或撤窗后首帧无法核实时重取。服务切换、取消、权限、系统限频仍向原调用方报告。
internal suspend fun <T> cleanDisplayFrame(take: suspend () -> T, validate: (T) -> Boolean, discard: (T) -> Unit): T {
    repeat(2) { attempt ->
        if (attempt > 0) kotlinx.coroutines.delay(400L)
        val image = take()
        var accepted = false
        try {
            accepted = validate(image)
            if (accepted) return image
        } finally {
            if (!accepted) discard(image)
        }
    }
    error("截图仍被实时小窗遮挡，请重新截图。")
}

internal interface GestureGate {
    suspend fun withGestureSpace(x: Float, y: Float, send: suspend () -> Boolean): Boolean
}
