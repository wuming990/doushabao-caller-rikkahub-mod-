package me.rerere.rikkahub.utils

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.*
import org.junit.Test

class AcpProviderLogoTest {
    @Test fun builtinAndRenamedAcpShareTheInstalledGeminiAsset() {
        val p = ProviderSetting.AntigravityAcp()
        for (row in listOf(p, p.copy(name = "个人账号"), p.copy(name = "Claude"))) {
            assertEquals("gemini-color.svg", computeAIIconByName(row.providerIconName()))
        }
    }
    @Test fun providerLogoDoesNotOverrideOtherBrandsOrItsClaudeModels() {
        val acp = ProviderSetting.AntigravityAcp()
        assertEquals("claude-color.svg", computeAIIconByName("claude-opus", acp))
        assertNull(computeAIIconByName(ProviderSetting.OpenAI(name = acp.name).providerIconName()))
        assertEquals("openai.svg",computeAIIconByName(ProviderSetting.OpenAI(name = "OpenAI").providerIconName()))
    }
}
