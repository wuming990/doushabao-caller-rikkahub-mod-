package me.rerere.rikkahub.data.acp

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.supportsBuiltInSearch
import org.junit.Assert.*
import org.junit.Test

class AcpChannelTest {
    private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private fun decode(kind: String) = codec.decodeFromString<ProviderSetting>("""{"type":"$kind"}""")

    @Test fun oldProfilesStillHaveTheirOwnIdentity() {
        assertTrue(decode("gemini_oauth") is ProviderSetting.GeminiOAuth)
        assertTrue(decode("gemini_web") is ProviderSetting.GeminiWeb)
    }

    @Test fun freshAcpIsNotOldLoginAndIsOptIn() {
        val provider = decode("antigravity_acp")
        assertFalse(provider is ProviderSetting.GeminiOAuth)
        assertFalse(provider is ProviderSetting.GeminiWeb)
        assertFalse(provider.enabled)
        assertFalse(provider.supportsBuiltInSearch)
    }

    @Test fun providerCopyAndBackupNeverSaveOfficialCredentials() {
        val provider = decode("antigravity_acp").copyProvider(name = "个人账户", enabled = true)
        val saved = codec.encodeToString(ProviderSetting.serializer(), provider)
        listOf("accessToken", "refreshToken", "cookie", "apiKey", "authCode", "credential").forEach { assertFalse(saved.contains(it)) }
        val restored = codec.decodeFromString<ProviderSetting>(saved)
        assertEquals(provider::class, restored::class)
        assertEquals(provider.id, restored.id)
        assertEquals("个人账户", restored.name)
        assertTrue(restored.enabled)
    }
}
