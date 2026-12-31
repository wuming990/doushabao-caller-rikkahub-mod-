package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.provider.ProviderSetting

/** v1051：验证与真正提交必须是同一条可等待的操作，不能把更新表单草稿当成落盘。 */
internal suspend fun verifyAndCommitGeminiWebLogin(
    candidate: ProviderSetting.GeminiWeb,
    verify: suspend (ProviderSetting.GeminiWeb) -> Unit,
    commit: suspend (ProviderSetting.GeminiWeb) -> Unit,
) {
    verify(candidate)
    currentCoroutineContext().ensureActive()
    commit(candidate)
}

/** v1051：登录成功只替换同一供应商的登录字段，保留并发更新的模型与其他配置。 */
internal fun mergeVerifiedGeminiWebLogin(
    providers: List<ProviderSetting>,
    candidate: ProviderSetting.GeminiWeb,
): List<ProviderSetting> {
    val current = providers.firstOrNull { it.id == candidate.id }
    check(current is ProviderSetting.GeminiWeb) { "供应商已删除或类型已改变，登录信息未保存" }
    return providers.map {
        if (it.id == candidate.id) current.copy(cookie = candidate.cookie, userAgent = candidate.userAgent)
        else it
    }
}

// v1090: A model save, refresh or delayed edit can race an account switch. Treat both login
// fields as one pair on change; use the new archive exclusively from the live settings.
internal fun mergeGeminiForm(draft: ProviderSetting.GeminiWeb, previous: ProviderSetting.GeminiWeb,
    latest: ProviderSetting.GeminiWeb): ProviderSetting.GeminiWeb {
    val rebased=rebaseGeminiWebLoginDraft(draft,previous,latest)
    // Only WebAccounts may commit authentication, not a generic settings or model save.
    return rebased.copy(cookie=latest.cookie,userAgent=latest.userAgent,localLogins=latest.localLogins)
}

/** v1051：合并登录回写时保留配置页未提交的编辑，干净字段跟随最新持久设置。 */
internal fun rebaseGeminiWebLoginDraft(
    draft: ProviderSetting.GeminiWeb,
    previous: ProviderSetting.GeminiWeb,
    latest: ProviderSetting.GeminiWeb,
): ProviderSetting.GeminiWeb {
    if (draft.id != latest.id || previous.id != latest.id) return latest
    val switched = previous.localLogins!=latest.localLogins &&
        (previous.cookie!=latest.cookie || previous.userAgent!=latest.userAgent)
    return latest.copy(
        enabled = if (draft.enabled != previous.enabled) draft.enabled else latest.enabled,
        name = if (draft.name != previous.name) draft.name else latest.name,
        models = if (draft.models != previous.models) draft.models else latest.models,
        customHeaders = if (draft.customHeaders != previous.customHeaders) draft.customHeaders else latest.customHeaders,
        cookie = if (!switched && draft.cookie != previous.cookie) draft.cookie else latest.cookie,
        buildLabel = if (draft.buildLabel != previous.buildLabel) draft.buildLabel else latest.buildLabel,
        userAgent = if (!switched && draft.userAgent != previous.userAgent) draft.userAgent else latest.userAgent,
        useNewWebRequest = if (draft.useNewWebRequest != previous.useNewWebRequest) {
            draft.useNewWebRequest
        } else latest.useNewWebRequest,
        enableWebTools = if (draft.enableWebTools != previous.enableWebTools) draft.enableWebTools else latest.enableWebTools,
    )
}
