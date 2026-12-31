package me.rerere.rikkahub.data.datastore

import me.rerere.tts.provider.TTSProviderSetting
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ChatGPTRegistration
import me.rerere.ai.provider.ProviderSetting
import me.rerere.asr.ASRProviderSetting
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.GroupChatConfig
import me.rerere.rikkahub.data.model.GroupChatPreset
import me.rerere.rikkahub.data.model.Lorebook
import me.rerere.rikkahub.data.model.PromptInjection
import me.rerere.rikkahub.data.model.QuickMessage
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.sync.s3.S3Config
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import kotlin.uuid.Uuid

class SettingsFieldsTest {
    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `every settings property has exactly one field`() {
        val properties = Settings.serializer().descriptor.elementNames.sorted()

        assertEquals(properties, SETTINGS_FIELDS.map { it.property.name }.sorted())
    }

    @Test
    fun `settings survive a round trip through preferences`() {
        // 样本里和默认值相同的字段测不出读写是否对得上
        val defaults = emptyPreferences().toSettings()
        assertEquals(
            emptyList<String>(),
            SETTINGS_FIELDS.filterNot { it.changed(defaults, SAMPLE) }.map { it.property.name },
        )

        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }

        assertEquals(SAMPLE, preferences.toSettings())
    }

    // 这里的 key 名和取值就是用户盘上的格式，改动它们等于丢掉已有的设置
    @Test
    fun `stored format stays compatible with existing data`() {
        val stored = mutablePreferencesOf().apply { putSettings(SAMPLE) }.asMap().mapKeys { it.key.name }

        assertEquals(STORED_KEYS, stored.keys)
        assertEquals(false, stored["dynamic_color"])
        assertEquals(9090, stored["web_server_port"])
        assertEquals(1.5f, stored["default_tts_playback_speed"])
        assertEquals(0.9f, stored["auto_compress_threshold"])
        assertEquals("title", stored["title_prompt"])
        assertEquals("00000000-0000-0000-0000-000000000001", stored["chat_model"])
        assertEquals("LOW", stored["fast_model_reasoning_level"])
        assertEquals("""[{"id":"00000000-0000-0000-0000-000000000007","name":"tag"}]""", stored["assistant_tags"])
        assertEquals("""{"resultSize":3}""", stored["search_common"])
    }

    @Test
    fun `missing keys read as first launch values`() {
        val settings = emptyPreferences().toSettings()

        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.chatModelId)
        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.fastModelId)
        assertEquals(DEFAULT_AUTO_MODEL_ID, settings.translateModeId)
        assertEquals(DEFAULT_MODE_INJECTIONS, settings.modeInjections)
        assertEquals(DEFAULT_ASSISTANT_ID, settings.assistantId)
        assertEquals(DEFAULT_SYSTEM_TTS_ID, settings.selectedTTSProviderId)
        assertEquals(null, settings.selectedASRProviderId)
        assertEquals(null, settings.memoryModelId)
        assertEquals(true, settings.dynamicColor)
        assertEquals(8080, settings.webServerPort)
        assertEquals(false, settings.enableToolAutoApproval)
    }

    @Test
    fun `local reply compression defaults to off for old settings and survives a full write when enabled`() {
        val preferences = mutablePreferencesOf(SettingsStore.ENABLE_AUTO_COMPRESS to true)
        val oldSettings = preferences.toSettings()
        assertFalse(oldSettings.preferLocalReplyCompression)
        assertFalse(JsonInstant.decodeFromString(Settings.serializer(), "{}").preferLocalReplyCompression)

        preferences.putSettings(oldSettings.copy(preferLocalReplyCompression = true))

        assertEquals(true, preferences[SettingsStore.PREFER_LOCAL_REPLY_COMPRESSION])
        assertEquals(true, preferences.toSettings().preferLocalReplyCompression)
    }

    @Test
    fun `unknown reasoning level reads as auto`() {
        val preferences = mutablePreferencesOf(SettingsStore.FAST_MODEL_REASONING_LEVEL to "REMOVED_LEVEL")

        assertEquals(ReasoningLevel.AUTO, preferences.toSettings().fastModelReasoningLevel)
    }

    @Test
    fun `saved subagent reasoning reaches the backup without changing the main assistant`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }
        preferences[SettingsStore.AGENT_REASONING_LEVEL] = "MAX"
        val settings = preferences.toSettings()
        val backup = JsonInstant.encodeToJsonElement(Settings.serializer(), settings) as JsonObject

        assertEquals(SAMPLE.assistants, settings.assistants)
        assertEquals(JsonPrimitive("max"), backup["agentReasoningLevel"])
        assertEquals(ReasoningLevel.MAX, JsonInstant.decodeFromJsonElement(Settings.serializer(), backup).agentReasoningLevel)
    }

    @Test
    fun `old backups and unrecognized preferences leave subagent reasoning inherited`() {
        assertEquals(null, JsonInstant.decodeFromString(Settings.serializer(), "{}").agentReasoningLevel)
        assertEquals(null, emptyPreferences().toSettings().agentReasoningLevel)
        val preferences = mutablePreferencesOf(SettingsStore.AGENT_REASONING_LEVEL to "FUTURE_LEVEL")
        assertEquals(null, preferences.toSettings().agentReasoningLevel)
    }

    @Test
    fun `explicit subagent auto is stored and follow clears the override`() {
        val auto = SAMPLE.copy(agentReasoningLevel = ReasoningLevel.AUTO)
        val preferences = mutablePreferencesOf().apply { putSettings(auto) }
        assertEquals("AUTO", preferences[SettingsStore.AGENT_REASONING_LEVEL])
        assertEquals(ReasoningLevel.AUTO, preferences.toSettings().agentReasoningLevel)

        preferences.putSettings(auto.copy(agentReasoningLevel = null), persisted = auto)
        assertFalse(SettingsStore.AGENT_REASONING_LEVEL in preferences)
        assertEquals(null, preferences.toSettings().agentReasoningLevel)
    }

    @Test
    fun `clearing the asr provider removes its key`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }

        preferences.putSettings(SAMPLE.copy(selectedASRProviderId = null), persisted = SAMPLE)

        assertFalse(SettingsStore.SELECTED_ASR_PROVIDER in preferences)
        assertEquals(null, preferences.toSettings().selectedASRProviderId)
    }

    @Test
    fun `only changed fields are written`() {
        val preferences = mutablePreferencesOf().apply { putSettings(SAMPLE) }
        // 盘上的值故意和已落盘的那份不一致：没变的字段如果也被重写，它就会变回去
        preferences[SettingsStore.TITLE_PROMPT] = "on disk"

        preferences.putSettings(SAMPLE.copy(themeId = "changed"), persisted = SAMPLE)

        assertEquals("changed", preferences[SettingsStore.THEME_ID])
        assertEquals("on disk", preferences[SettingsStore.TITLE_PROMPT])
    }
}

private fun id(n: Int) = Uuid.parse("00000000-0000-0000-0000-%012d".format(n))

// 每个字段都取了和默认值不同的值
private val SAMPLE = Settings(
    dynamicColor = false,
    themeId = "custom",
    customThemes = listOf(CustomTheme(id = "theme", name = "Theme")),
    developerMode = true,
    displaySetting = DisplaySetting(userNickname = "me"),
    networkSetting = NetworkSetting(userAgent = "agent"),
    favoriteModels = listOf(id(30)),
    chatModelId = id(1),
    fastModelId = id(2),
    fastModelReasoningLevel = ReasoningLevel.LOW,
    memoryModelId = id(6),
    memoryModelReasoningLevel = ReasoningLevel.HIGH,
    imageGenerationModelId = id(3),
    enableAutoTitle = false,
    enableToolAutoApproval = true,
    titlePrompt = "title",
    translateModeId = id(4),
    translatePrompt = "translate",
    translateThinkingBudget = 1024,
    translateTargetLanguage = "ja",
    enableSuggestion = false,
    suggestionPrompt = "suggestion",
    ocrModelId = id(5),
    ocrPrompt = "ocr",
    enableAutoCompress = true,
    preferLocalReplyCompression = true,
    autoCompressThreshold = 0.9f,
    assistantId = id(20),
    providers = listOf(ProviderSetting.OpenAI(id = id(31), name = "Provider")),
    chatGPTRegistrations = listOf(ChatGPTRegistration(clientId = "oaiapp_1", subject = "account")),
    assistants = listOf(Assistant(id = id(20), name = "Assistant")),
    assistantTags = listOf(Tag(id = id(7), name = "tag")),
    searchServices = listOf(
        SearchServiceOptions.BingLocalOptions(id = id(21)),
        SearchServiceOptions.BingLocalOptions(id = id(22)),
    ),
    searchCommonOptions = SearchCommonOptions(resultSize = 3),
    searchServiceSelected = 1,
    mcpServers = listOf(McpServerConfig.SseTransportServer(id = id(8), url = "https://example.com/sse")),
    webDavConfig = WebDavConfig(url = "https://dav.example.com"),
    s3Config = S3Config(bucket = "backup"),
    uploadS3Config = S3Config(bucket = "upload"),
    mediaGenerationProviders = listOf(MediaGenerationProviderSetting.OpenAI(id = id(9))),
    ttsProviders = DEFAULT_TTS_PROVIDERS + TTSProviderSetting.OpenAI(id = id(23), name = "TTS"),
    selectedTTSProviderId = id(10),
    defaultTTSPlaybackSpeed = 1.5f,
    asrProviders = listOf(ASRProviderSetting.OpenAIRealtime(id = id(11))),
    selectedASRProviderId = id(11),
    modeInjections = listOf(PromptInjection.ModeInjection(id = id(14), name = "mode")),
    lorebooks = listOf(Lorebook(id = id(12), name = "lorebook")),
    quickMessages = listOf(QuickMessage(id = id(13), title = "hi")),
    webServerEnabled = true,
    webServerPort = 9090,
    webServerJwtEnabled = true,
    webServerAccessPassword = "secret",
    webServerLocalhostOnly = true,
    backupReminderConfig = BackupReminderConfig(enabled = true),
    sponsorAlertDismissedAt = 7,
    // v323：二改自建字段。必须都取和默认值不同的值，否则 round-trip 测不出读写。
    agentMaxConcurrent = 6,
    agentThreadTimeoutMinutes = 20,
    agentToolTimeoutMinutes = 15,
    toolOutputLimitKb = 128,
    agentAutoResumeMax = 4,
    truncationAutoResumeMax = 5,
    skillOrder = listOf("skill-b", "skill-a"),
    resumeStrategy = ResumeStrategy.REGENERATE,
    rememberModelPerConversation = false,
    conversationModelIds = mapOf(id(40) to id(41)),
    groupChatConfigs = mapOf(id(42) to GroupChatConfig(memberModelIds = listOf(id(45)))),
    compressUseClassicMode = true,
    // v1032：二改自建字段，必须取与默认值（false）不同的值，否则 round-trip 测不出读写。
    compressClassicProtectUserMessages = true,
    groupChatPresets = listOf(GroupChatPreset(id = id(46), name = "preset")),
    groupChatCleanContext = true,
    allowAgentConversationSearch = true,
    // v1027：子代理调用 MCP 的总开关。必须取和默认值（false）不同的值，否则 round-trip 测不出读写。
    allowAgentMcp = true,
    agentMaxSteps = 40,
    enableAgentTools = false,
    agentModelId = id(43),
    agentReasoningLevel = ReasoningLevel.XHIGH,
    agentRoleModelOverrides = mapOf("programmer" to id(44)),
    agentFallbackModelIds = listOf(id(47)),
    compressModelId = id(48),
    compressPrompt = "compress",
    replySummaryCommon = "common v1097",
    replySummaryTools = "tools v1097",
    replySummaryBody = "body v1097",
    sharedStorageTreeUris = listOf("content://tree/1"),
    launchCount = 9,
    autoCompressModelOverrides = listOf(AutoCompressModelOverride(modelId = id(49), triggerTokens = 1000)),
    roundTableSetting = RoundTableSetting(memberModelIds = listOf(id(50)), mainModelId = id(51), keepOnlySpeechBody = true),
    workspaceCommandTimeoutSeconds = 600,
)

private val STORED_KEYS = setOf(
    "dynamic_color",
    "theme_id",
    "custom_themes",
    "display_setting",
    "network_setting",
    "developer_mode",
    "favorite_models",
    "chat_model",
    "fast_model",
    "fast_model_reasoning_level",
    "memory_model",
    "memory_model_reasoning_level",
    "translate_model",
    "enable_suggestion",
    "enable_auto_title",
    "enable_tool_auto_approval",
    "image_generation_model",
    "title_prompt",
    "translation_prompt",
    "translate_thinking_budget",
    "translate_target_language",
    "suggestion_prompt",
    "ocr_model",
    "ocr_prompt",
    "enable_auto_compress",
    "prefer_local_reply_compression",
    "auto_compress_threshold",
    "providers",
    "chatgpt_registrations",
    "select_assistant",
    "assistants",
    "assistant_tags",
    "search_services",
    "search_common",
    "search_selected",
    "mcp_servers",
    "webdav_config",
    "s3_config",
    "upload_s3_config",
    "media_generation_providers",
    "tts_providers",
    "selected_tts_provider",
    "default_tts_playback_speed",
    "asr_providers",
    "selected_asr_provider",
    "web_server_enabled",
    "web_server_port",
    "web_server_jwt_enabled",
    "web_server_access_password",
    "web_server_localhost_only",
    "mode_injections",
    "lorebooks",
    "quick_messages",
    "backup_reminder_config",
    "sponsor_alert_dismissed_at",
    // v323：二改字段的落盘 key（改动它们等于让老用户升级后丢设置）
    "agent_max_concurrent",
    "agent_thread_timeout_minutes",
    "agent_tool_timeout_minutes",
    "tool_output_limit_kb",
    "agent_auto_resume_max",
    "truncation_auto_resume_max",
    "skill_order",
    "resume_strategy_v288",
    "remember_model_per_conversation",
    "conversation_model_ids",
    "group_chat_configs",
    "compress_use_classic_mode",
    "compress_classic_protect_user_messages",
    "group_chat_presets",
    "group_chat_clean_context",
    "agent_conversation_search",
    "agent_mcp",
    "agent_max_steps_readonly",
    "agent_tools_enabled",
    "agent_reasoning_level",
    "agent_model",
    "agent_role_models",
    "agent_fallback_models",
    "compress_model",
    "compress_prompt",
    "reply_summary_common",
    "reply_summary_tools",
    "reply_summary_body",
    "shared_storage_tree_uris",
    "launch_count",
    "auto_compress_model_overrides",
    "round_table_setting",
    "workspace_command_timeout_seconds",
)
