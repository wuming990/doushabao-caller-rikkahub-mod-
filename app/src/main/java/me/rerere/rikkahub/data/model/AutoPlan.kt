package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.datastore.AutoCompressModelOverride
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import java.math.BigDecimal
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/** v1076: one setting per assistant. The send and in-place paths are mutually exclusive. */
@Serializable
data class AutoPlan(
    val enabled: Boolean = false,
    val fork: Boolean = true,
    val classic: Boolean = false,
    val afterReplyOnly: Boolean = false,
    val localFirst: Boolean = false,
    val tokens: Int = 115_200,
    val modelSource: AutoCompressModelSource = AutoCompressModelSource.FIXED,
    val protect: Boolean = false,
    @kotlinx.serialization.Transient val overrides: List<AutoCompressModelOverride> = emptyList(),
    val bothWereOn: Boolean = false,
) {
    val forSend get() = enabled && fork
    val inPlace get() = enabled && !fork
    val during get() = inPlace && !afterReplyOnly

    fun limit(model: Model?): Int {
        overrides.firstOrNull { it.modelId == model?.id && it.triggerTokens > 0 }?.let { return it.triggerTokens }
        return tokens.coerceAtLeast(0)
    }

    fun reached(count: Int?, model: Model?): Boolean {
        if (!enabled || count == null || model == null) return false
        val at = limit(model)
        return at > 0 && count >= at
    }
}

private fun Settings.legacyPlan(a: Assistant): AutoPlan {
    val fork = a.enableAutoCompress || !enableAutoCompress
    // Import only: convert General's former percent once using this assistant's selected model.
    val capacity = if (fork) null else findModelById(a.chatModelId ?: chatModelId)?.contextLength
    val oldPercent = (autoCompressThreshold.takeIf { it.isFinite() }?.coerceIn(0.5f, 0.95f) ?: 0.8f)
    val fixed = if (capacity != null && capacity > 0) {
        ((capacity.toLong() * (oldPercent * 100).roundToInt() + 99L) / 100L).toInt()
    } else a.autoCompressTriggerTokens.coerceAtLeast(1)
    return AutoPlan(
        enabled = a.enableAutoCompress || enableAutoCompress,
        fork = fork,
        classic = !a.enableAutoCompress && compressUseClassicMode,
        localFirst = preferLocalReplyCompression,
        tokens = fixed,
        modelSource = if (fork) a.autoCompressModelSource else AutoCompressModelSource.FIXED,
        protect = compressClassicProtectUserMessages,
        bothWereOn = a.enableAutoCompress && enableAutoCompress,
    )
}

internal fun Assistant.autoPlan(): AutoPlan = compression ?: AutoPlan(
    enabled = enableAutoCompress, modelSource = autoCompressModelSource, tokens = autoCompressTriggerTokens,
)

internal fun Settings.autoPlanFor(a: Assistant): AutoPlan =
    (a.compression ?: legacyPlan(a)).copy(overrides = autoCompressModelOverrides)

internal fun Settings.autoPlanFor(c: Conversation): AutoPlan = autoPlanFor(getStoredAssistantOf(c))

private fun Assistant.withAutoPlan(plan: AutoPlan) = copy(
    compression = plan.copy(overrides = emptyList()), enableAutoCompress = plan.forSend, autoCompressTriggerTokens = plan.tokens,
    autoCompressModelSource = plan.modelSource,
)

// Apply only while reading old preferences. A new assistant starts off. A disabled plan is not a missing plan.
internal fun Settings.adoptAutoPlans(): Settings {
    if (init) return this
    val updated = assistants.map { a -> a.withAutoPlan(autoPlanFor(a)) }
    return copy(assistants = updated, enableAutoCompress = false, preferLocalReplyCompression = false)
}

internal fun Settings.editAutoPlan(id: Uuid, update: (AutoPlan) -> AutoPlan): Settings = copy(
    assistants = assistants.map { a -> if (a.id != id) a else a.withAutoPlan(update(autoPlanFor(a)).copy(bothWereOn = false)) },
)

internal fun Assistant.keepingCompressionFrom(current: Assistant) = copy(
    compression=current.compression, enableAutoCompress=current.enableAutoCompress,
    autoCompressTriggerTokens=current.autoCompressTriggerTokens, autoCompressModelSource=current.autoCompressModelSource,
)

internal fun thresholdK(tokens: Int): String = BigDecimal.valueOf(tokens.toLong(), 3).stripTrailingZeros().toPlainString()
internal fun parseThresholdK(raw: String): Int? {
    if (raw.length !in 1..14 || !raw.matches(Regex("[0-9]+([.][0-9]{1,3})?"))) return null
    return try { BigDecimal(raw).movePointRight(3).intValueExact().takeIf { it > 0 } }
    catch (_: ArithmeticException) { null }
}

/** Never show 80.00% before the 80% boundary. */
internal fun precisePercent(used: Int, capacity: Int): String {
    if (capacity <= 0) return "—"
    val hundredths = used.coerceAtLeast(0).toLong() * 10000L / capacity
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
}
