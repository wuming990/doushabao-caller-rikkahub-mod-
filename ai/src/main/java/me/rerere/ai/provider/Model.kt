package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/**
 * 按空格分隔的关键词筛选模型：忽略大小写，每个关键词都要命中模型 ID 或显示名称的一部分，
 * 关键词之间不要求顺序。没有关键词时返回原列表。
 */
fun List<Model>.filterByKeywords(query: String): List<Model> {
    val keywords = query.split(" ").filter { it.isNotBlank() }
    if (keywords.isEmpty()) return this
    return filter { model ->
        keywords.all { keyword ->
            model.modelId.contains(keyword, ignoreCase = true) ||
                model.displayName.contains(keyword, ignoreCase = true)
        }
    }
}

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    /**
     * v301：自定义单价（**每 100 万 token** 的价格），用来在「本对话 token 明细」里估算花费。
     *
     * 为什么必须用户自己填：中转站的价目表各家不同、还会变，内置一份只会算错 ——
     * 用户口径是「只有我自己知道我的多少钱」。留空 = 不参与估算（不会用 0 冒充免费）。
     *
     * 都带默认值，旧设置 JSON 可以正常反序列化，**不需要数据库迁移**。
     */
    val inputPricePerMillion: Double? = null,
    val outputPricePerMillion: Double? = null,
    val cachedPricePerMillion: Double? = null,
    /**
     * v304：按次价格 —— 每**一次模型请求**多少钱（不是每百万 token）。
     *
     * 给「按次计费」的中转站/套餐用：与 token 单价可以同时填，两边各自算、最后相加。
     * null = 用户没填这一项，不参与估算。
     */
    val requestPrice: Double? = null,

    // 上下文窗口大小(token)
    val contextLength: Int = 1_000_000,
    // v1061: local estimates only. Blank threshold means normal rates, including older model settings.
    val longContextRates: LongContextRates? = null,
)

@Serializable
data class LongContextRates(
    val threshold: Int? = null,
    val input: Double = 2.0,
    val cached: Double = 2.0,
    val output: Double = 2.0,
) {
    val enabled: Boolean get() = (threshold ?: 0) > 0
}

@Serializable
enum class ModelType {
    CHAT,
    IMAGE,
    EMBEDDING,
}

@Serializable
enum class Modality {
    TEXT,
    IMAGE,
}

@Serializable
enum class ModelAbility {
    TOOL,
    REASONING,
}

// 模型(提供商)提供的内置工具选项
@Serializable
sealed class BuiltInTools {
    // https://ai.google.dev/gemini-api/docs/google-search?hl=zh-cn
    @Serializable
    @SerialName("search")
    data object Search : BuiltInTools()

    // https://ai.google.dev/gemini-api/docs/url-context?hl=zh-cn
    @Serializable
    @SerialName("url_context")
    data object UrlContext : BuiltInTools()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : BuiltInTools()
}
