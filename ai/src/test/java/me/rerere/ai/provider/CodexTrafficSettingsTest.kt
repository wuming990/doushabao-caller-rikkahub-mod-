package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexTrafficSettingsTest {
    private val codec = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val serializer = ProviderSetting.serializer()

    @Test
    fun legacyCodexDefaultsToOffAndOmitsBothKeys() {
        val legacy = codec.decodeFromString(serializer, """{"type":"codex","enabled":true}""") as ProviderSetting.Codex
        assertTrue(legacy.enabled)
        assertFalse(legacy.uploadCompression)
        assertFalse(legacy.incrementalTransfer)
        val encoded = codec.encodeToJsonElement(serializer, legacy).jsonObject
        assertFalse("uploadCompression" in encoded)
        assertFalse("incrementalTransfer" in encoded)
    }

    @Test
    fun allFourCombinationsRoundTripIndependently() {
        for (compression in listOf(false, true)) {
            for (incremental in listOf(false, true)) {
                val provider = ProviderSetting.Codex(
                    uploadCompression = compression,
                    incrementalTransfer = incremental,
                )
                val encoded = codec.encodeToJsonElement(serializer, provider).jsonObject
                assertEquals(if (compression) JsonPrimitive(true) else null, encoded["uploadCompression"])
                assertEquals(if (incremental) JsonPrimitive(true) else null, encoded["incrementalTransfer"])
                val decoded = codec.decodeFromJsonElement(serializer, encoded) as ProviderSetting.Codex
                assertEquals(compression, decoded.uploadCompression)
                assertEquals(incremental, decoded.incrementalTransfer)
            }
        }
    }

    @Test
    fun copyProviderPreservesTrafficSettingsWhenEditingOtherFields() {
        val provider = ProviderSetting.Codex(uploadCompression = true, incrementalTransfer = true)
        val edited = provider.copyProvider(name = "second", enabled = true) as ProviderSetting.Codex
        assertEquals("second", edited.name)
        assertTrue(edited.enabled)
        assertTrue(edited.uploadCompression)
        assertTrue(edited.incrementalTransfer)
    }

    @Test
    fun otherProvidersDoNotStoreCodexTrafficSettings() {
        val others = listOf(
            ProviderSetting.OpenAI(), ProviderSetting.Google(), ProviderSetting.Claude(),
            ProviderSetting.ChatGPT(), ProviderSetting.Grok(), ProviderSetting.GeminiOAuth(),
            ProviderSetting.GeminiWeb(), ProviderSetting.AntigravityAcp(),
        )
        val options = mapOf("uploadCompression" to JsonPrimitive(true), "incrementalTransfer" to JsonPrimitive(true))
        for (provider in others) {
            val encoded = codec.encodeToJsonElement(serializer, provider).jsonObject
            val decoded = codec.decodeFromJsonElement(serializer, JsonObject(encoded + options))
            val restored = codec.encodeToJsonElement(serializer, decoded).jsonObject
            for (key in options.keys) {
                assertFalse("${provider.name}: $key", key in encoded || key in restored)
            }
        }
    }
}
