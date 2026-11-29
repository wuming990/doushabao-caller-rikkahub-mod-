package me.rerere.ai.provider

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetiredCodexBpsSettingTest {
    @Test
    fun `old Codex backup with BPS flag remains readable`() {
        val setting = Json.decodeFromString<ProviderSetting.Codex>(
            """{"name":"Existing Codex","enabled":true,"basisPointsEnabled":true}""",
        )

        assertEquals("Existing Codex", setting.name)
        assertTrue(setting.enabled)
        assertTrue(setting.basisPointsEnabled)
    }

    @Test
    fun `editing old Codex setting retires BPS without changing provider identity`() {
        val setting = Json.decodeFromString<ProviderSetting.Codex>(
            """{"name":"Existing Codex","enabled":true,"basisPointsEnabled":true}""",
        )

        val edited = setting.copyProvider(name = "Renamed Codex") as ProviderSetting.Codex

        assertFalse("The retired BPS flag must not be carried forward when editing a provider", edited.basisPointsEnabled)
        assertEquals(setting.id, edited.id)
        assertEquals("Renamed Codex", edited.name)
        assertTrue(edited.enabled)
        assertEquals(setting.models, edited.models)
        assertEquals(setting.customHeaders, edited.customHeaders)
    }
}
