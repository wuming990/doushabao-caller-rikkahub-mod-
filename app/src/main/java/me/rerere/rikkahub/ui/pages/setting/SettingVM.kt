package me.rerere.rikkahub.ui.pages.setting

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.ai.ReplyPromptPart
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.gemini.mergeVerifiedGeminiWebLogin

class SettingVM(
    private val settingsStore: SettingsStore,
    private val mcpManager: McpManager
) :
    ViewModel() {
    // 设置在应用启动时就读进了内存，初始值直接取当前值；
    // 用占位值的话，每次进设置页第一帧都是默认设置，随后才跳成真实数据
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Lazily,
            initialValue = settingsStore.settingsFlow.value.takeUnless { it.init }
                ?: Settings(init = true, providers = emptyList()),
        )

    val launchCount: StateFlow<Int> = settingsStore.launchCountFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, 0)

    /** v1051：只有完成首页验证的登录结果能走这里；等持久化返回后界面才提示已保存。 */
    suspend fun saveGeminiWebLogin(candidate: ProviderSetting.GeminiWeb) {
        settingsStore.update { latest ->
            latest.copy(providers = mergeVerifiedGeminiWebLogin(latest.providers, candidate))
        }
    }

    internal suspend fun saveReplyPrompt(part: ReplyPromptPart, text: String) {
        settingsStore.saveReplyPrompt(part, text)
    }

    fun updateSettings(fn: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.update(fn)
        }
    }
}
