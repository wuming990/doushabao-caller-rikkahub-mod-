package me.rerere.rikkahub.utils

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.*
import org.junit.Test

class AddedProviderLogoTest {
    @Test fun existingAndRenamedCodexUseTheSameIconAsChatGPT() {
        val chat = computeAIIconByName(ProviderSetting.ChatGPT().providerIconName())
        assertEquals("openai.svg", chat)
        listOf(ProviderSetting.Codex(), ProviderSetting.Codex(name = "工作账号")).forEach {
            assertEquals(chat, computeAIIconByName(it.providerIconName()))
        }
    }

    @Test fun selectingCodexDoesNotRebrandOtherModelsOrOrdinaryCustomProviders() {
        assertEquals("claude-color.svg", computeAIIconByName("claude", ProviderSetting.Codex()))
        assertNull(computeAIIconByName(ProviderSetting.OpenAI(name = "工作账号").providerIconName()))
    }
}
