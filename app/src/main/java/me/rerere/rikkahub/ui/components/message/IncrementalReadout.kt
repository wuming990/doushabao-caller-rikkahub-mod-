package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.core.IncrementalUsage
import java.util.Locale

internal class IncrementalReadout private constructor(private val usage: IncrementalUsage) {
    val frequency: String
        get() {
            val percent = (usage.hits * 100.0 / usage.requests).compact()
            return "${usage.hits}/${usage.requests} 次（$percent%）"
        }

    // 只估算增量传输前后的请求正文差，不含网络压缩，不代表实际流量。
    val estimatedSavings: String
        get() = when {
            usage.savedBytes <= 0L -> "0 KB"
            usage.savedBytes < 1024L -> "<1 KB"
            usage.savedBytes >= 1024L * 1024 * 1024 -> "${(usage.savedBytes / (1024.0 * 1024 * 1024)).compact()} GB"
            usage.savedBytes >= 1024L * 1024 -> "${(usage.savedBytes / (1024.0 * 1024)).compact()} MB"
            else -> "${(usage.savedBytes / 1024.0).compact()} KB"
        }

    private fun Double.compact() = String.format(Locale.ROOT, "%.1f", this).removeSuffix(".0")

    companion object {
        fun of(usage: IncrementalUsage?): IncrementalReadout? =
            usage?.takeIf { it.requests > 0 }?.let { IncrementalReadout(it) }
    }
}
