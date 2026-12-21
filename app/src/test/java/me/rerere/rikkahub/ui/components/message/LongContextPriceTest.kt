package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.*
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.ai.modelPriceLookup
import org.junit.Assert.assertEquals
import org.junit.Test

class LongContextPriceTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private fun quote(vararg bills: Triple<Int, Int, Int>, rules: String = """{"threshold":272000}"""): String? {
        val model = json.decodeFromString<Model>("""{"inputPricePerMillion":10.0,"cachedPricePerMillion":1.0,"outputPricePerMillion":20.0,"requestPrice":0.25,"longContextRates":$rules}""")
        val prices = modelPriceLookup(Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(model)))))
        val total = TokenUsage(promptTokens = bills.sumOf { it.first }, cachedTokens = bills.sumOf { it.second }, completionTokens = bills.sumOf { it.third })
        val msg = UIMessage.assistant("reply").copy(modelId = model.id, cumulativeRequestCount = bills.size, cumulativeUsage = total)
        val old = json.encodeToJsonElement(msg).jsonObject
        val withReceipts = JsonObject(old + ("billingRequests" to buildJsonArray {
            bills.forEach { (input, hit, output) -> addJsonObject { put("i", input); put("c", hit); put("o", output) } }
        }))
        return replyUsageReadout(json.decodeFromJsonElement<UIMessage>(withReceipts), total, prices).cost
    }

    @Test fun `separate small calls do not cross when added`() = assertEquals("3.5", quote(Triple(150000, 0, 0), Triple(150000, 0, 0)))
    @Test fun `at the threshold even a large output does not trigger a premium`() = assertEquals("4.97", quote(Triple(272000, 0, 100000)))
    @Test fun `one above doubles the whole request not the flat fee`() = assertEquals("5.69", quote(Triple(272001, 0, 0)))
    @Test fun `cached input counts once and the three rates are independent`() = assertEquals("3.55", quote(Triple(300000, 200000, 10000), rules = """{"threshold":272000,"input":2,"cached":5,"output":1.5}"""))
    @Test fun `only middle request exceeds before compression`() = assertEquals("9.35", quote(Triple(150000, 0, 0), Triple(300000, 0, 10000), Triple(70000, 0, 0)))
    @Test fun `disabled tier preserves all original prices`() = assertEquals("3.25", quote(Triple(300000, 0, 0), rules = "null"))
}
