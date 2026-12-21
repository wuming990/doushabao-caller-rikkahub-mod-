package me.rerere.rikkahub.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration
import me.rerere.ai.agent.RetryPolicy
import me.rerere.rikkahub.data.ai.runCompressionAttempts
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.datastore.AutoCompressModelOverride
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.uuid.Uuid

class LiveCompressionTest {
    private val model = Model(modelId = "offline", contextLength = 1_000_000)
    private val plan = AutoPlan(enabled = true, fork = false, tokens = 372_000,
        modelSource = AutoCompressModelSource.CURRENT_CHAT)
    private val owner = Assistant(chatModelId = model.id, compression = plan)
    private val settings = Settings(assistantId = owner.id, assistants = listOf(owner),
        providers = listOf(ProviderSetting.OpenAI(models = listOf(model))))
    private val chat = Conversation(assistantId = owner.id, messageNodes = emptyList()).bindConfig(settings)
    private val window = settings.replyWindow(chat)
    private val first = UIMessage.assistant("search").copy(stepCount = 10,
        cumulativeRequestCount = 10, lastUsage = TokenUsage(469_622, 10))
    private val next = first.copy(stepCount = 11, cumulativeRequestCount = 11,
        lastUsage = TokenUsage(491_358, 10))
    private fun Settings.live() = toolPolicy(chat, owner.id, model, window)
    private fun configured(value: AutoPlan) = settings.editAutoPlan(owner.id) { value }
    private val retry = CompressionFailures()
    private val route = settings.summaryRoute(plan, model)
    private val deny = "Invalid prompt: your prompt was flagged as potentially violating our usage policy"

    @Test fun switchOnBeforeNextSearch() {
        val off = configured(plan.copy(enabled = false))
        assertNull(off.live())
        assertTrue(off.editAutoPlan(owner.id) { it.copy(enabled = true) }.live()!!.plan.reached(469632, model))
    }
    @Test fun switchOffOrDeferOrForkDoesNotInterruptReply() {
        for (value in listOf(plan.copy(enabled = false), plan.copy(fork = true), plan.copy(afterReplyOnly = true))) {
            assertNull(configured(value).live())
        }
    }
    @Test fun lowerAndRaiseLimitWhileWorking() {
        val raised = configured(plan.copy(tokens = 510000)).live()!!
        assertFalse(raised.plan.reached(491368, model))
        assertTrue(raised.plan.reached(513692, model))
        assertTrue(settings.live()!!.plan.reached(491368, model))
        assertNotEquals(raised, settings.live())
    }
    @Test fun currentModelOverrideBeatsNewAssistantLimit() {
        val live = settings.copy(autoCompressModelOverrides = listOf(AutoCompressModelOverride(model.id, 500001))).live()!!
        assertFalse(live.plan.reached(500000, model)); assertTrue(live.plan.reached(500001, model))
    }
    @Test fun unrelatedModelOverrideDoesNotCancelCurrentWork() {
        val elsewhere = settings.copy(autoCompressModelOverrides = listOf(AutoCompressModelOverride(Uuid.random(), 1)))
        assertEquals(settings.live(), elsewhere.live())
    }
    @Test fun differentAssistantModelOrHistoryWindowCannotAuthorizeSending() {
        assertNull(settings.toolPolicy(chat, Uuid.random(), model, window))
        assertNull(settings.toolPolicy(chat, owner.id, model.copy(id = Uuid.random()), window))
        assertNull(settings.toolPolicy(chat, owner.id, model, window.copy(limit = 3)))
        assertNull(settings.copy(assistants = emptyList()).toolPolicy(chat, owner.id, model, window))
    }
    @Test fun deletingTheOwnerMustNotBorrowTheVisibleAssistant() {
        val other = owner.copy(id = Uuid.random())
        val live = settings.copy(assistantId = other.id, assistants = listOf(other))
        assertNull(live.live())
        assertNotNull(live.copy(assistants = listOf(other, owner)).live())
    }
    @Test fun localFirstAndClassicAreLiveChoices() {
        val changed = configured(plan.copy(localFirst = true, classic = true)).live()!!
        assertTrue(changed.plan.localFirst && changed.plan.classic); assertNotEquals(settings.live(), changed)
    }
    @Test fun ignoreStaleZeroAndMissingUsage() {
        assertEquals(469632, first.freshToolTokens())
        assertNull(first.copy(lastUsage = TokenUsage(0, 999999)).freshToolTokens())
        assertNull(first.copy(lastUsage = null, usage = null).freshToolTokens())
    }
    @Test fun waitForProgressAfterInterruptedRequest() {
        retry.record(first, route, SocketTimeoutException(), 0L)
        assertFalse(retry.permits(first, route, true, 1L))
        assertFalse(retry.permits(first.copy(translation = "other"), route, true, 2L))
        assertTrue(retry.permits(next, route, true, 3L))
    }
    @Test fun repeatedOutageDoesNotLoopAndEventuallyRechecks() {
        retry.record(first, route, IOException("reset"), 0L)
        retry.record(next, route, HttpException("busy", 503), 100L)
        val third = next.copy(stepCount = 12, cumulativeRequestCount = 12)
        assertFalse(retry.permits(third, route, true, 110L))
        assertTrue(retry.permits(third, route, true, 60000L))
        assertFalse(retry.permits(next, route, true, 60000L))
    }
    @Test fun retryPreferenceOffDoesNotRepeat() {
        retry.record(first, route, IOException("reset"))
        assertFalse(retry.permits(next, route, false))
        assertTrue(retry.permits(next.copy(id = Uuid.random()), route, false))
    }
    @Test fun expiryOrServerOutageCanRecover() {
        for (e in listOf(HttpException("gateway", 504), HttpException("throttled", 429),
            HttpException("slow", 408), IOException("connection reset"), Exception("Service temporarily unavailable"),
            IllegalStateException("simulated transient service failure"), IllegalStateException("服务暂不可用"),
            Exception("outer", SocketTimeoutException()))) {
            assertTrue(e.toString(), e.isTemporarySummaryFailure())
        }
    }
    @Test fun refusalIsNotANetworkRetryEvenWhenWrapped() {
        for (e in listOf(Exception(deny), IOException(deny), HttpException("policy violation", 503),
            HttpException("insufficient_quota", 429), HttpException("no access", 403),
            Exception("HTTP 401"), IOException("canceled"), CancellationException(), Exception("unknown"))) {
            assertFalse(e.toString(), e.isTemporarySummaryFailure())
        }
    }
    @Test fun noTransportRetryOnLocalSaveError() {
        retry.record(first, route, null)
        assertFalse(retry.permits(next, route, true))
    }
    @Test fun refusedRouteDoesNotRepeatWhenOnlyLimitChanged() {
        retry.record(first, route, Exception(deny))
        assertFalse(retry.permits(next, settings.summaryRoute(plan.copy(tokens = 400000), model), true))
        assertTrue(retry.permits(next, settings.summaryRoute(plan.copy(classic = true), model), true))
        assertTrue(retry.permits(next, settings.copy(compressPrompt = "edited").summaryRoute(plan, model), true))
        assertTrue(retry.permits(next, settings.summaryRoute(plan.copy(modelSource = AutoCompressModelSource.FIXED), model), true))
    }
    @Test fun unrelatedSettingCannotChangeTargetWhileCompressing() {
        assertEquals(settings.live(), settings.copy(compressModelId = Uuid.random()).live())
        assertNotEquals(settings.live(), settings.copy(compressPrompt = "edited").live())
    }
    @Test fun compressionErrorsBelongToOneConversationAndDoNotExpire() {
        val problem = ChatError(conversationId = chat.id, error = IOException("offline"), isCompression = true)
        val ordinary = ChatError(conversationId = chat.id, error = IOException("ordinary"))
        assertNull(problem.dismissAfterMillis()); assertEquals(5000L, ordinary.dismissAfterMillis())
        assertTrue(problem.visibleIn(chat.id)); assertFalse(problem.visibleIn(Uuid.random()))
        assertTrue(ordinary.visibleIn(Uuid.random()))
    }
    @Test fun sameChatFailuresDontStackAndOtherChatsSurviveClearing() {
        val a = ChatError(conversationId = chat.id, error = IOException("one"), isCompression = true)
        val b = a.copy(id = Uuid.random(), conversationId = Uuid.random())
        val more = a.copy(id = Uuid.random(), error = IOException("two"))
        val plain = ChatError(error = IOException("other"))
        val updated = listOf(a, b, plain).addingCompressionError(more)
        assertEquals(listOf(b, plain, more), updated)
        assertEquals(listOf(b), updated.filterNot { it.visibleIn(chat.id) })
    }

    @Test fun twoRefusedRoutesCannotEraseEachOther() {
        val classic = settings.summaryRoute(plan.copy(classic = true), model)
        retry.record(first, route, HttpException(deny, 400))
        retry.record(next, classic, HttpException("forbidden", 403))
        assertFalse(retry.permits(next, route, true))
        assertFalse(retry.permits(next.copy(stepCount = 12), classic, true))
        retry.clear()
        assertTrue(retry.permits(next, route, true))
    }
    @Test fun policyInsideNetworkWrapperIsNotTemporary() {
        assertFalse(IOException("request blocked by policy").isTemporarySummaryFailure())
        assertFalse(HttpException("content_policy_violation", 503).isTemporarySummaryFailure())
        assertFalse(IOException("blocked by safety system").isTemporarySummaryFailure())
    }
    @Test fun saveFailureDoesNotBecomeRetryableWhenThresholdChanges() {
        val observation = SummaryObservation()
        observation.returned(null)
        observation.finish(retry, first, route)
        assertFalse(retry.permits(next, settings.summaryRoute(plan.copy(tokens = 250000), model), true))
    }
    @Test fun noAttemptWhenSettingsChangedBeforeRequestIsNotAPermanentFailure() {
        SummaryObservation().finish(retry, first, route)
        assertTrue(retry.permits(next, route, true))
    }
    @Test fun resumeTheExecutingBranchNotTheOneSelectedDuringSave() {
        val initial = UIMessage.user("original")
        val other = UIMessage.assistant("other answer")
        val tail = first.toMessageNode().copy(messages = listOf(first, other), selectIndex = 1)
        val turn = chat.copy(messageNodes = listOf(initial.toMessageNode(), tail))
        assertFalse(turn.ownsToolBranch(listOf(initial), first.id))
        assertEquals(listOf(initial, first), turn.resumeToolHistory(listOf(initial), first.id, false))
        assertEquals(other, turn.currentMessages.last())
        assertNull(turn.resumeToolHistory(listOf(initial), Uuid.random(), false))
    }
    @Test fun resumeAfterLocalTrimUsesLatestSurvivingVersions() {
        val before = UIMessage.user("original")
        val other = UIMessage.user("another version")
        val selected = before.toMessageNode().copy(messages = listOf(before, other), selectIndex = 1)
        val turn = chat.copy(messageNodes = listOf(selected, next.toMessageNode()))
        assertFalse(turn.ownsToolBranch(listOf(before, first), first.id))
        assertEquals(listOf(before, next), turn.resumeToolHistory(listOf(before, first), first.id, false))
        val removed = turn.copy(messageNodes = listOf(other.toMessageNode(), next.toMessageNode()))
        assertNull(removed.resumeToolHistory(listOf(before, first), first.id, false))
        assertNull(removed.resumeToolHistory(listOf(other, first), first.id, true))
        val saved = removed.withSmartCard(UIMessage.user("saved summary"))
        assertEquals(saved.currentMessages, saved.resumeToolHistory(listOf(other, first), first.id, true))
    }

    @Test fun blockedClassicResponseNeverRestartsAsNetworkDrop() = runBlocking {
        var count = 0
        val result = runCatching {
            runCompressionAttempts<Unit>(RetryPolicy(3, Duration.ZERO), null, {}) {
                count++
                throw IOException("request blocked by policy")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(1, count)
    }
    @Test fun classicChangeDuringAssemblyDoesNotPoisonFurtherSteps() = runBlocking {
        val classic = plan.copy(classic = true)
        val key = settings.summaryRoute(classic, model)
        val stale = configured(classic).live()
        val current = configured(classic.copy(tokens = 350000)).live()
        var calls = 0
        val captured = SummaryObservation()
        val aborted = runCatching {
            runCompressionAttempts(RetryPolicy.NONE, { check(current == stale) }, {}, captured::returned) { calls++; "never" }
        }
        assertTrue(aborted.isFailure); assertEquals(0, calls)
        captured.finish(retry, first, key)
        assertTrue(retry.permits(next, key, true))
        assertTrue(current!!.plan.reached(491368, model))
        val ok = runCompressionAttempts(RetryPolicy.NONE, { check(current == configured(current.plan).live()) }, {}, captured::returned) { calls++; "new" }
        assertEquals("new", ok); assertEquals(1, calls)
    }
    @Test fun classicSentThenSaveFailsEvenWhenSettingsChanged() = runBlocking {
        val key = settings.summaryRoute(plan.copy(classic = true), model)
        val captured = SummaryObservation()
        runCompressionAttempts(RetryPolicy.NONE, {}, {}, captured::returned) { "paid" }
        captured.finish(retry, first, key)
        assertFalse(retry.permits(next, key, true))
    }
    @Test fun ordinaryClassicTransportRetainsItsExistingRetry() = runBlocking {
        var sends = 0
        val answer = runCompressionAttempts(RetryPolicy(1, Duration.ZERO), null, {}) {
            if (++sends == 1) throw IOException("reset")
            "ok"
        }
        assertEquals(2, sends); assertEquals("ok", answer)
    }

    @Test fun changedBranchBeforeSendWithUnchangedSettingsIsNotAFailure() = runBlocking {
        val captured = SummaryObservation()
        val chatRoute = settings.summaryRoute(plan.copy(classic = true), model)
        var sends = 0
        val selected = UIMessage.user("original")
        val other = UIMessage.user("alternate")
        val changed = chat.copy(messageNodes = listOf(other.toMessageNode(), first.toMessageNode()))
        val result = runCatching {
            runCompressionAttempts(RetryPolicy.NONE, { check(changed.ownsToolBranch(listOf(selected), first.id)) }, {},
                captured::returned) { sends++; "unreachable" }
        }
        assertTrue(result.isFailure); assertEquals(0, sends)
        captured.finish(retry, first, chatRoute)
        assertTrue(retry.permits(next, chatRoute, true))
    }

    @Test fun fullHistoryKeepsEveryOriginalPartAndAppendsOnlyTheActualCheckpoint() {
        val intro = UIMessage.user("first").copy(parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Text("first"), me.rerere.ai.ui.UIMessagePart.Image("file:///original.png")))
        val discussion = UIMessage.assistant("discussion").copy(fromRoundTable = true, parts = listOf(
            me.rerere.ai.ui.UIMessagePart.Text("discussion"), me.rerere.ai.ui.UIMessagePart.Reasoning("prior"),
            me.rerere.ai.ui.UIMessagePart.Tool("search-one", "search", "{}", listOf(me.rerere.ai.ui.UIMessagePart.Text("evidence")))))
        val input = listOf(intro, discussion) + List(99) { UIMessage.user("turn $it") }
        val working = first.copy(parts = listOf(me.rerere.ai.ui.UIMessagePart.Tool("search-last", "search", "{}",
            listOf(me.rerere.ai.ui.UIMessagePart.Text("tool result"), me.rerere.ai.ui.UIMessagePart.Image("file:///result.png")))))
        val raw = input + working
        val current = chat.copy(messageNodes = raw.map { it.toMessageNode() })
        val resumed = current.resumeToolHistory(input, working.id, false)!!
        assertEquals(raw.size, resumed.size)
        for (i in raw.indices) assertSame(raw[i], resumed[i])
        val saved = current.withSmartCard(UIMessage.user("summary"))
        val after = saved.resumeToolHistory(raw, working.id, true)!!
        assertEquals(raw.size + 1, after.size)
        for (i in raw.indices) assertSame(raw[i], after[i])
        assertSame(saved.messageNodes.last().currentMessage, after.last())
        assertTrue(after.last().isSmartCard())
    }
}
