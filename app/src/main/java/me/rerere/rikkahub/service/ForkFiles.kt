package me.rerere.rikkahub.service

import java.nio.file.AccessDeniedException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.rikkahub.data.ai.CodexCompaction
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.web.NotFoundException

// v1098: stageForkCopies omits only confirmed missing sources. A dangling attachment
// must not become an empty tool output (which would make the call pending again).
internal fun UIMessage.copyForBranch(copies: Map<String, String>): UIMessage {
    val urls = parts.localFileUrls()
    if (urls.isEmpty()) return this
    if (urls.all(copies::containsKey)) return copy(parts = parts.map { it.copyForkAttachment(copies::get) })
    fun replace(part: UIMessagePart): UIMessagePart {
        if (part is UIMessagePart.Tool) return part.copy(output = part.output.map(::replace))
        val local = listOf(part).localFileUrls().singleOrNull() ?: return part
        if (local in copies) return part.copyForkAttachment(copies::get)
        return UIMessagePart.Text(CodexCompaction.MISSING_LABEL, buildJsonObject {
            put(CodexCompaction.MISSING_FORK_FILE, JsonPrimitive(true))
        })
    }
    val result = copy(parts = parts.map(::replace), briefReceiptKey = null)
    return result.rebindForkBrief(this)
}

internal class ForkSaveFailure(error: Exception) : IllegalStateException("分支保存未确认", error)

internal fun forkFailureText(error: Exception): String {
    val chain = generateSequence<Throwable>(error) { it.cause }.take(10).toList()
    val reason = when {
        chain.any { it is NotFoundException } -> "找不到选中的消息，请重新选择"
        chain.any { it is android.database.sqlite.SQLiteFullException ||
            it.message?.contains("ENOSPC") == true || it.message?.contains("no space left", true) == true } -> "手机剩余空间不足"
        chain.any { it is AccessDeniedException || it is SecurityException || it.message?.contains("EACCES") == true } ->
            "没有读写附件的权限"
        chain.any { it is ForkSaveFailure || it is android.database.sqlite.SQLiteException } -> "无法确认分支保存结果"
        chain.any { it is java.io.IOException } -> "附件读取或复制失败"
        else -> "读取或复制消息失败"
    }
    return if (error is ForkSaveFailure) "分支保存未确认：$reason。请先查看对话列表，原对话已保留。"
    else "分支创建失败：$reason。原对话已保留。"
}
