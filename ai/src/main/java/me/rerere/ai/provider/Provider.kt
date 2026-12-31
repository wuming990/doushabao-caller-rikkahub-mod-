package me.rerere.ai.provider

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.ImageGenSize
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

// 提供商实现
// 采用无状态设计，使用时除了需要传入需要的参数外，还需要传入provider setting作为参数
interface Provider<T : ProviderSetting> {
    suspend fun listModels(providerSetting: T): List<Model>

    /** 查询额度，见 [ProviderQuota]。不支持或没有开启时返回 null */
    suspend fun getQuota(providerSetting: T): ProviderQuota? = null

    suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult

    suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk>

    suspend fun generateEmbedding(
        providerSetting: T,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult {
        error("Embedding generation is not supported")
    }

    suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported")
    }

    suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams,
    ): Flow<ImageGenerationItem> {
        error("Image edit is not supported")
    }
}

@Serializable
data class TextGenerationResult(
    val id: String,
    val model: String,
    val message: UIMessage,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
)

@Serializable
data class TextGenerationParams(
    val model: Model,
    val temperature: Float? = null,
    val topP: Float? = null,
    val maxTokens: Int? = null,
    val tools: List<Tool> = emptyList(),
    val reasoningLevel: ReasoningLevel = ReasoningLevel.OFF,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
    // v306 合并上游 2.5.3：官方把默认值从 null 改成随机 id。实际影响面已核清 ——
    // sessionId 只在两处生效（opencode.ai 的请求头、OpenRouter 请求体的 session_id），
    // 不会给商汤这类「表外字段拒收」的网关多加字段。
    // v312 更正：util/Request.kt 的 configureSessionHeaders 在 v306 时确实零调用，
    // 但官方 2.5.6 起 InteractionsAPI 会调用它 —— 不要当死函数删掉。
    // 我方 GoogleProvider 的两处生成请求仍不带它（v255 起自有一套换 key 请求构建），
    // 只有官方 InteractionsAPI 这条路在用。
    val sessionId: String? = Uuid.random().toString(),
    // v1054: internal observer, never serialized in the request or a backup.
    @kotlinx.serialization.Transient val agentCodexCache: CodexAgentCache? = null,
) {
    // v1098: allocated only on the ordinary Codex request copy, never shared across attempts.
    @kotlinx.serialization.Transient var codexInputTrace: me.rerere.ai.core.CodexInputTrace? = null
}

@Serializable
data class ImageGenerationParams(
    val model: Model,
    val prompt: String,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class ImageEditParams(
    val model: Model,
    val prompt: String,
    val images: List<String>,
    val numOfImages: Int = 1,
    val size: String = ImageGenSize.AUTO.value,
    val partialImages: Int = 2,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationParams(
    val model: Model,
    val input: List<String>,
    val dimensions: Int? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBody: List<CustomBody> = emptyList(),
)

@Serializable
data class EmbeddingGenerationResult(
    val model: String,
    val embeddings: List<List<Float>>,
)

@Serializable
data class CustomHeader(
    val name: String,
    val value: String
)

@Serializable
data class CustomBody(
    val key: String,
    val value: JsonElement,
    /**
     * Legacy whitelist from the first mod2 build. Settings migration converts it
     * into [excludedProviderIds]; new code paths must not write this field.
     */
    val providerIds: Set<Uuid>? = null,
    /**
     * Exclusion list (current semantics):
     * null / empty = send to every provider;
     * non-empty = do NOT send to the listed providers.
     */
    val excludedProviderIds: Set<Uuid>? = null,
)
