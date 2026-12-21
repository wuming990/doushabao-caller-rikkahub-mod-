package me.rerere.rikkahub.data.codex

import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.abs
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.sqrt

// v1069: axes refer to the displayed image, not the unrotated codec stream.
internal data class VideoBox(val x: Int, val y: Int, val width: Int, val height: Int)

internal data class VideoRegion(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    init {
        require(left >= 0 && top >= 0 && right <= 1 && bottom <= 1 && left < right && top < bottom)
    }
    fun box(width: Int, height: Int): VideoBox {
        require(width > 0 && height > 0)
        // v1069: use the decimal coordinates, not the binary product (0.29*100 < 29).
        // Round outward only when the requested edge actually crosses a pixel.
        fun bound(dimension: Int, fraction: Double, rounding: RoundingMode) =
            BigDecimal.valueOf(fraction).multiply(BigDecimal.valueOf(dimension.toLong())).setScale(0, rounding).toInt()
        val x = bound(width, left, RoundingMode.FLOOR).coerceIn(0, width - 1)
        val y = bound(height, top, RoundingMode.FLOOR).coerceIn(0, height - 1)
        val endX = bound(width, right, RoundingMode.CEILING).coerceIn(x + 1, width)
        val endY = bound(height, bottom, RoundingMode.CEILING).coerceIn(y + 1, height)
        return VideoBox(x, y, endX - x, endY - y)
    }
}

internal enum class VideoDetail(val code: String, val edge: Int, val quality: Int, val label: String) {
    AUTO("auto", 0, 80, "自动"), LOW("low", 480, 72, "概览"),
    STANDARD("standard", 960, 84, "标准"), HIGH("high", 1920, 92, "高清"),
}

internal data class VideoView(
    val detail: VideoDetail = VideoDetail.AUTO,
    val crop: VideoRegion? = null,
    val merge: Boolean = false,
) {
    val quality get() = detail.quality
    fun edge(count: Int): Int = when {
        detail != VideoDetail.AUTO -> detail.edge
        count <= 3 -> 1280
        else -> 768
    }
}

internal fun videoView(fields: JsonObject, frames: Int): VideoView {
    if (frames == 0) return VideoView()
    val quality = fields["detail"]?.let { field ->
        val name = field.jsonPrimitive
        require(name.isString)
        VideoDetail.entries.first { it.code == name.content }
    } ?: VideoDetail.AUTO
    val crop = fields["crop"]?.let { raw ->
        val data = raw.jsonArray
        require(data.size == 4)
        val v = data.map {
            val n = it.jsonPrimitive
            require(!n.isString)
            n.double.also { value -> require(value.isFinite() && value in 0.0..1.0) }
        }
        VideoRegion(v[0], v[1], v[2], v[3])
    }
    val merge = fields["merge_similar"]?.let { require(!it.jsonPrimitive.isString); it.jsonPrimitive.boolean } ?: false
    return VideoView(quality, crop, merge)
}

// Decode enough source pixels for the requested region BEFORE cropping. No artificial upscaling.
// The source is transient, distinct from the much smaller image eventually returned to the model.
internal fun videoDecodeTarget(w: Int, h: Int, rotation: Int, slice: VideoSlice, heap: Long): Pair<Int, Int> {
    val region = slice.view.crop ?: return videoSize(w, h, rotation, slice.edge)
    val (width,height) = videoSize(w, h, rotation, Int.MAX_VALUE)
    val box = region.box(width, height)
    val scale = minOf(1.0, slice.edge.toDouble() / maxOf(box.width, box.height),
        sqrt((heap / 32L).toDouble() / width / height), 8192.0 / maxOf(width, height))
    return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
}

internal fun videoReadBudget() = (Runtime.getRuntime().maxMemory() / 32).coerceIn(6L shl 20, 16L shl 20)
internal class VideoReadTooLarge : IllegalStateException()
internal fun mergedVideoSample(time: Long, reference: Long) = UIMessagePart.Text(
    "≈${time}ms 的采样画面与 ≈${reference}ms 相近，已合并（不代表期间没有变化）",
    buildJsonObject { put("codexMergedSample", true) },
)
internal fun List<UIMessagePart>.sampleNote(requested: Int): String {
    val merged = count { it is UIMessagePart.Text && it.metadata?.get("codexMergedSample") == JsonPrimitive(true) }
    val missing = requested - merged - count { it is UIMessagePart.Image }
    return buildString {
        if (merged > 0) append("，合并 $merged 个相似采样点")
        if (missing > 0) append("，另有 $missing 个采样点未能取图")
    }
}

/** Per read, never per file or per conversation. Compare every output pixel in short strips to the
 * last KEPT image. A global thumbnail hash could miss a tiny subtitle, clock, cursor or flash. */
internal class SimilarFrameFilter {
    private var previous: IntArray? = null
    private var previousWidth = 0
    private var reference = 0L
    private var strip = IntArray(0)
    fun reset() { previous = null }

    fun mergedWith(time: Long, width: Int, height: Int, last: Boolean,
                   fetch: (y: Int, rows: Int, destination: IntArray) -> Unit): Long? {
        if (last) { reset(); return null }
        require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE)
        val size = width * height
        val old = previous
        if (old != null && width == previousWidth && size == old.size) {
            if (strip.size < width * minOf(16, height)) strip = IntArray(width * minOf(16, height))
            var difference = 0L
            var similar = true
            compare@ for (y in 0 until height step 16) {
                val rows = minOf(16, height - y)
                fetch(y,rows,strip)
                for (i in 0 until rows * width) {
                    val p = old[y * width + i]; val q = strip[i]
                    if (p == q) continue
                    val delta = maxOf(abs((p and 255) - (q and 255)),
                        abs((p ushr 8 and 255) - (q ushr 8 and 255)),
                        abs((p ushr 16 and 255) - (q ushr 16 and 255)))
                    difference += delta
                    if (delta > 3 || difference > size || (p ushr 24) != (q ushr 24)) {
                        similar = false
                        break@compare
                    }
                }
            }
            if (similar) return reference
        }
        val kept = old?.takeIf { it.size == size } ?: IntArray(size)
        fetch(0, height, kept)
        previous = kept
        previousWidth = width
        reference = time
        return null
    }
}
