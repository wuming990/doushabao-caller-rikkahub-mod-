package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.buildPhoneUseTool
import me.rerere.rikkahub.phoneuse.PhoneActivation
import me.rerere.rikkahub.phoneuse.PhoneApp
import me.rerere.rikkahub.phoneuse.PhoneController
import me.rerere.rikkahub.phoneuse.PhoneElement
import me.rerere.rikkahub.phoneuse.PhoneKey
import me.rerere.rikkahub.phoneuse.PhoneScreen
import me.rerere.rikkahub.phoneuse.PhoneScreenshotIntervalException
import me.rerere.rikkahub.phoneuse.PhoneUseManager
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PhoneControlSpeedTest {
    private val manager = PhoneUseManager()
    private var active = false
    private var overlay = true
    private val device = Device().also(manager::attach)
    private fun session() = buildPhoneUseTool("our.app", manager, { "local.jpg" }, { overlay }, { true }, { active })
    private val tool = session()
    private suspend fun Tool.call(json: String): String = execute(Json.parseToJsonElement(json))
        .filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    private val observe = """{"action":"observe"}"""
    private val tap = """{"action":"tap","element":0}"""
    private val open = """{"action":"open_app","app":"Demo"}"""
    private val find = """{"action":"tap","target":"Search"}"""
    private val type = """{"action":"type","target":"@input","text":"book","submit":true}"""
    private fun sequence(vararg steps: String) = """{"action":"batch","steps":[${steps.joinToString(",")}]}"""
    private fun button(i: Int, label: String, input: Boolean = false) = PhoneElement(
        i, if (input) "EditText" else "Button", label, "b$i", 0, 80*i, 300, 80*i+70,
        !input, input, false, null, input,
    )
    private inner class Device : PhoneController {
        var items = List(20) { button(it, if (it == 0) "Search" else "Row-$it") }
        var app = "demo.app"
        var extra = emptySet<String>()
        var truncated = false
        var keyboard = false
        var width = 1000
        var canSubmit = true
        var changeBanner = false
        var rejectAndChange: () -> Unit = {}
        override suspend fun submitText(element: PhoneElement) =
            canSubmit && items.getOrNull(element.index)?.label == element.label && pressKey(PhoneKey.ENTER)
        var acceptsNative = false
        var nativeCalls = 0
        var topWindow = 1
        override suspend fun activate(element: PhoneElement, longPress: Boolean): PhoneActivation {
            nativeCalls++
            if (!acceptsNative) { rejectAndChange(); return PhoneActivation.UNSUPPORTED }
            return if (record(if (longPress) "hold:${element.index}" else "click:${element.index}")) {
                PhoneActivation.ACCEPTED
            } else PhoneActivation.UNCONFIRMED
        }
        var accept = true
        var after: (String) -> Unit = {}
        val events = mutableListOf<String>()
        var reads = 0
        private fun record(action: String): Boolean {
            events.add(action)
            after(action)
            return accept
        }
        override fun visiblePackages() = setOf(app) + extra
        override suspend fun captureScreen(): PhoneScreen {
            reads++
            if (changeBanner) items = listOf(button(0,"Search"), button(1, "Time: $reads"))
            return PhoneScreen(app, "Demo", visiblePackages(), width, 2400, keyboard, items.map { if (it.windowId != null) it else it.copy(windowId = topWindow) }, truncated, topWindow)
        }
        var screenshots = 0
        var rateLimit = false
        override suspend fun screenshot(maxSide: Int): ByteArray {
            screenshots++
            if (rateLimit && screenshots == 1) throw PhoneScreenshotIntervalException()
            return byteArrayOf(1)
        }
        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long) =
            record("tap:${fromY.toInt()}")
        override suspend fun setText(elementIndex: Int?, text: String) = record("type:$elementIndex:$text")
        override suspend fun pressKey(key: PhoneKey) = record(key.name)
        override fun listApps() = listOf(PhoneApp("demo.app", "Demo"))
        override fun openApp(packageName: String) = record("open:$packageName")
    }

    @Test
    fun readyScreensDoNotPayOldFixedDelays() = runTest {
        val start = testScheduler.currentTime
        tool.call(open)
        val opened = testScheduler.currentTime
        device.after = { device.items = listOf(button(0, "Done")) }
        val answer = tool.call(tap)
        val cost = testScheduler.currentTime - opened
        println("metrics ready open=${opened-start} tap=$cost")
        assertTrue(answer.contains("Done"))
        assertTrue(opened-start < 1000)
        assertTrue(cost < 700)
    }

    @Test
    fun lateLaunchDoesNotReturnThePreviousApp() = runTest {
        device.app = "launcher"
        launch {
            delay(1660)
            device.app = "demo.app"
            device.items = listOf(button(0, "Ready"))
        }
        val result = tool.call(open)
        assertTrue(result.contains("Ready"))
        assertFalse(result.contains("launcher"))
    }

    @Test
    fun changeDuringSettlingIsNotMistakenForTheFinalPage() = runTest {
        tool.call(observe)
        device.after = {
            device.items = emptyList()
            launch { delay(430); device.items = listOf(button(0, "Page")) }
        }
        assertTrue(tool.call(tap).contains("Page"))
    }

    @Test
    fun changedRowsOnlyAndExplicitFullRead() = runTest {
        val initial = tool.call(observe)
        device.after = { device.items = device.items.toMutableList().also { it[6] = button(6, "Changed") } }
        val patch = tool.call(tap)
        println("metrics one change full=${initial.length} returned=${patch.length}")
        assertTrue(patch.contains("[6] Button \"Changed\""))
        assertFalse(patch.contains("Row-5"))
        assertTrue(patch.length < initial.length / 2)
        assertTrue(tool.call("""{"action":"tap","element":0,"full":true}""").contains("Row-5"))
        assertTrue(tool.call(observe).contains("Row-5"))
    }

    @Test
    fun changedKeyboardAndDeletedLastIndexAreReported() = runTest {
        tool.call(observe)
        device.after = { device.keyboard = true; device.items = device.items.dropLast(1) }
        val patch = tool.call(tap)
        assertTrue(patch.contains("Keyboard: visible"))
        assertTrue(patch.contains("19") && patch.contains("removed", ignoreCase = true))
        assertFalse(patch.contains("Row-5"))
    }

    @Test
    fun differentAppOrRotationNeverUsesPreviousDiff() = runTest {
        tool.call(observe)
        device.after = { device.app = "elsewhere" }
        assertTrue(tool.call(tap).contains("Row-4"))
        device.after = { device.width = 880 }
        assertTrue(tool.call(tap).contains("Row-4"))
    }

    @Test
    fun unchangedScreenIsSmallAndDoesNotWaitForever() = runTest {
        tool.call(observe)
        val answer = tool.call(tap)
        assertTrue(answer.contains("unchanged", ignoreCase = true))
        assertTrue(testScheduler.currentTime < 1000)
        assertEquals(1, device.events.size)
    }

    @Test
    fun newTaskAndScreenshotInvalidateDiff() = runTest {
        tool.call(observe)
        assertTrue(session().call(tap).contains("Row-1"))
        val shot = tool.execute(Json.parseToJsonElement("""{"action":"screenshot"}"""))
        assertTrue(shot.first() is UIMessagePart.Image)
        assertTrue(tool.call(tap).contains("Row-1"))
    }

    @Test
    fun toolsExposeBatchStepsAndSelectors() {
        val schema = (tool.parameters() as InputSchema.Obj).properties
        assertTrue(schema.getValue("action").jsonObject.getValue("enum").jsonArray.any { it.jsonPrimitive.content == "batch" })
        val props = schema.getValue("steps").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
        assertTrue(props.keys.containsAll(setOf("action", "app", "target", "text", "submit")))
        assertFalse(props.containsKey("steps"))
    }

    @Test
    fun oneCallLaunchTapTypeEnterAndOnlyTheFinalPage() = runTest {
        device.after = {
            when (it) {
                "tap:35" -> device.items = listOf(button(0,"Ignore"), button(1, "Query", true))
                "ENTER" -> device.items = listOf(button(0, "Results"))
            }
        }
        val answer = tool.call(sequence(open, find, type))
        assertEquals(listOf("open:demo.app", "tap:35", "type:1:book", "ENTER"), device.events)
        assertTrue(answer.contains("3/3") && answer.contains("Results"))
        assertFalse(answer.contains("Row-1") || answer.contains("Ignore"))
    }

    @Test
    fun waitsForActualNextTargetAndUsesItsNewPosition() = runTest {
        device.after = { if (it == "tap:35") launch {
            delay(1250)
            device.items = listOf(button(0, "Other"), button(1,"More"), button(2,"Query", true))
        } }
        tool.call(sequence(find, type))
        assertEquals(listOf("tap:35", "type:2:book", "ENTER"), device.events)
        assertTrue(testScheduler.currentTime < 3500)
    }

    @Test
    fun missingTargetStopsWithProgressAndDoesNotReplay() = runTest {
        val answer = tool.call(sequence(find, type, find))
        assertEquals(listOf("tap:35"), device.events)
        assertTrue(answer.contains("1/3") && answer.contains("Row-1"))
        assertTrue(testScheduler.currentTime < 9000)
    }

    @Test
    fun ambiguousButtonsDoNotFallBackToTheFirst() = runTest {
        device.items = listOf(button(0, "Search"), button(1, "Search"))
        val answer = tool.call(sequence(find, type))
        assertTrue(answer.contains("0/2") && answer.contains("ambiguous", ignoreCase = true))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun invalidLaterStepIsRejectedBeforeAnyAction() = runTest {
        for (wrong in listOf(tap, sequence(find), """{"action":"type","target":"@input"}""", """{"action":"tap","x":5,"y":6}""")) {
            val result = runCatching { tool.call(sequence(open, wrong)) }
            assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("0/2"))
        }
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun elementNumberIsNotReusedAfterAnUnexpectedChange() = runTest {
        tool.call(observe)
        device.items = listOf(button(0,"Another"))
        assertTrue(runCatching { tool.call(tap) }.isFailure)
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun blockedSplitScreenStopsBatchWithoutReturningItsText() = runTest {
        device.after = { device.extra = setOf("com.eg.android.AlipayGphone"); device.items = listOf(button(0,"Hidden",true)) }
        val answer = tool.call(sequence(find, type))
        assertEquals(1,device.events.size)
        assertTrue(answer.contains("blocked"))
        assertFalse(answer.contains("Hidden"))
    }

    @Test
    fun doesNotTypeIntoUnexpectedOtherApplication() = runTest {
        device.after = { device.app = "other.app"; device.items = listOf(button(0, "Different", true)) }
        val answer = tool.call(sequence(find, type))
        assertEquals(listOf("tap:35"), device.events)
        assertTrue(answer.contains("1/2"))
    }

    @Test
    fun noFollowingActionsWhenFloatingWindowTurnedOff() = runTest {
        device.after = { overlay = false; device.items = listOf(button(0, "Query", true)) }
        tool.call(sequence(find, type))
        assertEquals(1,device.events.size)
        assertFalse(manager.acting.value)
    }

    @Test
    fun cancellationWhileWaitingDoesNotExecuteOrRetryRemainingSteps() = runTest {
        val job = launch { tool.call(sequence(find, type)) }
        delay(700)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(listOf("tap:35"),device.events)
        assertFalse(manager.acting.value)
    }

    @Test
    fun nativeRejectionCannotBeTreatedAsActionSuccess() = runTest {
        device.accept = false
        val result = tool.call(sequence(find, type))
        assertTrue(result.contains("0/2"))
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun directActionsDoNotAlsoSendGestures() = runTest {
        device.acceptsNative = true
        tool.call(observe)
        tool.call(tap)
        tool.call("""{"action":"long_press","element":0}""")
        assertEquals(listOf("click:0", "hold:0"),device.events)
    }

    @Test
    fun rejectedNativeActionFallsBackToJustOneGesture() = runTest {
        tool.call(observe)
        tool.call(tap)
        assertEquals(1, device.nativeCalls)
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun doesNotClickTheWindowUnderAnUnexpectedDialog() = runTest {
        device.items = listOf(button(0,"Search").copy(windowId = 0), button(1,"Dialog"))
        device.acceptsNative = true
        val answer = tool.call(sequence(find))
        assertTrue(answer.contains("0/1"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun detectsAChangeWhileTheOverlayIsLeaving() = runTest {
        device.acceptsNative = true
        launch { delay(60); device.items = listOf(button(0,"Else")) }
        val answer = tool.call(sequence(find))
        assertTrue(answer.contains("0/1"))
        assertTrue(device.events.isEmpty())
        assertFalse(manager.acting.value)
    }
    @Test
    fun movingBannerDoesNotDelayAnAlreadyStableNamedTarget() = runTest {
        device.changeBanner = true
        val answer = tool.call(sequence(open, find))
        assertEquals(listOf("open:demo.app", "tap:35"), device.events)
        assertTrue(answer.contains("2/2"))
        assertTrue(testScheduler.currentTime < 2900)
    }

    @Test
    fun tapDoesNotFallThroughIfRefusalHasAlreadyChangedTarget() = runTest {
        device.rejectAndChange = { device.items = listOf(button(0, "Other")) }
        val answer = tool.call(sequence(find, type))
        assertTrue(answer.contains("Other"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun foregroundServiceReconnectionCannotRunPendingSteps() = runTest {
        device.after = { manager.detach(device) }
        val answer = tool.call(sequence(find, type))
        assertEquals(listOf("tap:35"), device.events)
        assertTrue(answer.contains("1/2"))
        manager.attach(Device())
        assertTrue(tool.call(tap).contains("Row-5"))
    }

    @Test
    fun afterEditFocusLossDoesNotSubmitElsewhereOrReplay() = runTest {
        device.items = listOf(button(0, "Query",true))
        device.canSubmit = false
        val answer = tool.call(sequence(type, find))
        assertEquals(listOf("type:0:book"),device.events)
        assertTrue(answer.contains("Text set"))
        assertTrue(answer.contains("Query"))
    }

    @Test
    fun staleSingleInputIsNotUsedIfAWindowOpensDuringYield() = runTest {
        device.items = listOf(button(0,"First",true))
        launch { delay(65); device.items = listOf(button(0,"Another",true)) }
        val answer = tool.call(sequence(type))
        assertTrue(answer.contains("0/1"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun delayedOpenReportsUnconfirmedInsteadOfWrongSuccess() = runTest {
        device.app = "launcher"
        val answer = tool.call(open)
        assertFalse(answer.startsWith("Opened Demo."))
        assertTrue(answer.contains("launcher"))
    }

    @Test
    fun openingFromForegroundWaitsForSelfToLeaveBeforeInput() = runTest {
        active = true
        launch { delay(660); active = false }
        val answer = tool.call(sequence(open, find))
        assertTrue(answer.contains("2/2"))
        assertTrue(testScheduler.currentTime >= 660)
    }

    @Test
    fun explicitIdAndDirectionWorkInBatch() = runTest {
        device.items = listOf(button(0, "List").copy(scrollable = true))
        val answer = tool.call(sequence("""{"action":"scroll","target":"#b0","direction":"up"}"""))
        assertTrue(answer.contains("1/1"))
        assertEquals(listOf("tap:14"),device.events)
    }

    @Test
    fun waitingForTargetAfterWrongAppDoesNotReturnToTheBatch() = runTest {
        device.after = {
            device.app = "some.other"
            launch { delay(500); device.app = "demo.app"; device.items = listOf(button(0,"Query",true)) }
        }
        val answer = tool.call(sequence(find, type))
        assertTrue(answer.contains("1/2"))
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun cancelledFirstSessionReleasesPhoneForSecondSession() = runTest {
        val next = session()
        val job = launch { tool.call(sequence(find, type)) }
        delay(200)
        val other = launch { next.call(tap) }
        delay(250)
        assertEquals(1,device.events.size)
        job.cancelAndJoin()
        other.join()
        assertEquals(listOf("tap:35", "tap:35"),device.events)
        assertFalse(manager.acting.value)
    }

    @Test
    fun longSequenceNeverLosesStepsOrIntermediateSuccess() = runTest {
        val steps = List(26) { idx -> """{"action":"tap","target":"Stage-$idx"}""" }
        device.items = listOf(button(0,"Stage-0"))
        device.acceptsNative = true
        device.after = { device.items = listOf(button(0,"Stage-${device.events.size}")) }
        val result = tool.call(sequence(*steps.toTypedArray()))
        assertTrue(result.contains("26/26") && result.contains("Stage-26"))
        assertFalse(result.contains("Stage-14"))
        assertEquals(List(26) { "click:0" }, device.events)
    }

    @Test
    fun neverGuessUniqueInputFromATruncatedList() = runTest {
        device.items = listOf(button(0,"Query",true))
        device.truncated = true
        val answer = tool.call(sequence(type))
        assertTrue(answer.contains("0/1"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun selectedTargetCanStillBeUsedIfListIsTruncated() = runTest {
        device.truncated = true
        assertTrue(tool.call(observe).contains("Row-8"))
        assertTrue(tool.call(tap).contains("Row-8"))
        assertEquals(1, device.events.size)
    }

    @Test
    fun noTypingAfterActivityReturnsToTheForeground() = runTest {
        device.after = { active = true; device.items = listOf(button(0,"Query",true)) }
        val result = tool.call(sequence(find, type))
        assertEquals(1,device.events.size)
        assertFalse(result.contains("Query"))
    }

    @Test
    fun rejectedMultiStepDoesNotTurnInvalidEmptyTargetIntoUnlabelledButton() = runTest {
        device.items = listOf(button(0,""))
        val ans = runCatching { tool.call("""{"action":"tap","target":""}""") }
        assertTrue(ans.isFailure)
        assertTrue(device.events.isEmpty())
    }
    @Test
    fun firstBatchActionCannotUseLastObservationFromAnotherApp() = runTest {
        tool.call(observe)
        device.app = "other.app"
        val result = tool.call(sequence(find))
        assertEquals(emptyList<String>(), device.events)
        assertTrue(result.contains("0/1") && result.contains("other.app"))
    }

    @Test
    fun dialogWithSingleFieldCannotStealBatchText() = runTest {
        device.after = { device.topWindow++; device.items = listOf(button(0, "Pop up",true)) }
        val answer = tool.call(sequence(find,type))
        assertEquals(listOf("tap:35"),device.events)
        assertTrue(answer.contains("Pop up"))
    }

    @Test
    fun preExistingInputIsNotTheFieldOnTheDelayedSearchPage() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Message",true))
        device.after = { if (it == "tap:35") launch {
            delay(1220)
            device.items = listOf(button(0,"Query",true))
        } }
        tool.call(sequence(find,type))
        assertEquals(listOf("tap:35","type:0:book","ENTER"),device.events)
    }

    @Test
    fun firstUnexpectedAppEndsThePlanEvenWhenTheScreenQuicklyComesBack() = runTest {
        device.after = {
            if (it == "tap:35") {
                device.app = "other.app"
                launch {
                    delay(140)
                    device.app = "demo.app"
                    device.items = listOf(button(0,"Query",true))
                }
            }
        }
        tool.call(sequence(find,type))
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun numberedTargetUnderAModalDoesNotBecomeCoordinateTap() = runTest {
        device.items = listOf(button(0,"Search").copy(windowId = 9), button(1,"Modal"))
        tool.call(observe)
        val result = runCatching { tool.call(tap) }
        assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("changed"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun oldCoordinatesAndScrollAreNotSentOnChangedWindows() = runTest {
        for (json in listOf("""{"action":"tap","x":20,"y":120}""",
            """{"action":"swipe","x":50,"y":60,"to_x":100,"to_y":300}""", """{"action":"scroll"}""")) {
            tool.call(observe)
            launch { delay(60); device.topWindow++ }
            val result = runCatching { tool.call(json) }
            assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("changed"))
            assertTrue(device.events.isEmpty())
        }
    }

    @Test
    fun focusedFieldCannotBeSwappedDuringOverlayYield() = runTest {
        device.items = listOf(button(0,"Original",true),button(1,"Other",true).copy(focused=false))
        tool.call(observe)
        launch { delay(60); device.items = device.items.map { it.copy(focused = !it.focused) } }
        val result = runCatching { tool.call("""{"action":"type","text":"quote","submit":true}""") }
        assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("changed"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun legacyEnterIsBoundToTheFieldThatWasWritten() = runTest {
        device.items = listOf(button(0,"Original",true))
        device.after = { device.items = listOf(button(0,"Other",true)) }
        val error = runCatching { tool.call("""{"action":"type","text":"quote","submit":true}""") }.exceptionOrNull()
        assertEquals(listOf("type:0:quote"),device.events)
        assertTrue(error?.message.orEmpty().contains("Text set"))
    }

    @Test
    fun truncatedListIsNotEvidenceOfUniqueLabelsOrIds() = runTest {
        device.truncated = true
        for (step in listOf(find, """{"action":"tap","target":"#b0"}""")) {
            val result = tool.call(sequence(step))
            assertTrue(result.contains("0/1"))
        }
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun noCurrentPageReturnedIfSelfTookForegroundOnLastStep() = runTest {
        device.after = { active = true; device.items = listOf(button(0,"Private")) }
        val answer = tool.call(sequence(find))
        assertFalse(answer.contains("Private"))
        assertTrue(answer.contains("1/1"))
    }

    @Test
    fun uncertainNativeActionIsNeverFollowedByAGesture() = runTest {
        device.acceptsNative = true
        device.accept = false
        val answer = tool.call(sequence(find))
        assertEquals(listOf("click:0"),device.events)
        assertTrue(answer.contains("0/1") && answer.contains("inspect", ignoreCase = true))
    }

    @Test
    fun detachedAndReattachedSameControllerAbandonsTheOldPlan() = runTest {
        device.after = {
            manager.detach(device)
            manager.attach(device)
            device.items = listOf(button(0,"Query",true))
        }
        tool.call(sequence(find,type))
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun singleActionTimeoutReportsUnconfirmedPage() = runTest {
        device.after = { device.items = emptyList() }
        val answer = tool.call(tap)
        assertFalse(answer.startsWith("tap done."))
        assertTrue(answer.contains("not confirmed"))
    }
    @Test
    fun reconnectBetweenObservationAndBatchMustNotAdoptNewApp() = runTest {
        tool.call(observe)
        val next = Device().apply { app = "other"; items = listOf(button(0,"Query",true)) }
        manager.detach(device)
        manager.attach(next)
        val result = runCatching { tool.call(sequence(type)) }
        assertTrue(next.events.isEmpty())
        assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("0/1"))
    }

    @Test
    fun oldIndexCannotTargetANewServiceAfterReconnect() = runTest {
        tool.call(observe)
        val next = Device().apply { app = "other" }
        manager.attach(next)
        val result = runCatching { tool.call(tap) }
        assertTrue(next.events.isEmpty())
        assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("changed"))
        tool.call(observe)
        tool.call(tap)
        assertEquals(listOf("tap:35"), next.events)
    }

    @Test
    fun pictureCannotSilentlyReplaceTheModelVisibleIndexTable() = runTest {
        tool.call(observe)
        device.items = listOf(button(0,"New"), button(1,"Search"))
        tool.call("""{"action":"screenshot"}""")
        val ans = runCatching { tool.call(tap) }
        assertTrue(ans.isFailure || ans.getOrNull().orEmpty().contains("changed"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun delayedPageDoesNotUseAnOldButtonJustBecauseOfAnAd() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Next"),button(2,"Ad"))
        device.after = { if (it == "tap:35") {
            device.items = device.items.take(2) + button(2,"New banner")
            launch { delay(1350); device.items = listOf(button(0,"Details"),button(1,"Data"),button(2,"Next")) }
        } }
        tool.call(sequence(find,"""{"action":"tap","target":"Next"}"""))
        assertEquals(listOf("tap:35","tap:195"),device.events)
    }

    @Test
    fun losingFocusOnAnOldFieldDoesNotProveNewPage() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Original",true))
        device.after = { if (it == "tap:35") {
            device.items = device.items.map { it.copy(focused=false) }
            launch { delay(1250); device.items = listOf(button(0,"Query",true)) }
        } }
        tool.call(sequence(find,type))
        assertEquals(listOf("tap:35","type:0:book","ENTER"),device.events)
    }

    @Test
    fun sameAppDialogWithMatchingButtonDoesNotReceiveAnUnplannedClick() = runTest {
        device.after = { device.topWindow++; device.items = listOf(button(0,"OK")) }
        tool.call(sequence(find,"""{"action":"tap","target":"OK"}"""))
        assertEquals(listOf("tap:35"), device.events)
    }

    @Test
    fun explicitPageMarkerAllowsExpectedNewWindow() = runTest {
        device.after = { if (it == "tap:35") {
            device.topWindow++
            device.items = listOf(button(0,"Products"),button(1,"Query",true))
        } }
        tool.call(sequence(find,"""{"action":"type","expect":"Products","target":"@input","text":"book"}"""))
        assertEquals(listOf("tap:35","type:1:book"),device.events)
    }

    @Test
    fun namedPageMustActuallyBePresentBeforeTyping() = runTest {
        device.after = { device.items = listOf(button(0,"Other"),button(1,"Query",true)) }
        val result = runCatching { tool.call(sequence(find,"""{"action":"type","expect":"Products","target":"@input","text":"book"}""")) }
        assertTrue(result.isSuccess)
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun pressEnterDoesNotFollowFocusToAnotherApplication() = runTest {
        device.items = listOf(button(0,"Message",true))
        tool.call(observe)
        launch { delay(60); device.app = "other.app" }
        val result = runCatching { tool.call("""{"action":"press","key":"enter"}""") }
        assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("changed"))
        assertTrue(device.events.isEmpty())
    }

    @Test
    fun rateLimitedScreenshotRechecksTheScreenBeforeRetry() = runTest {
        device.rateLimit = true
        launch { delay(500); device.app = "com.eg.android.AlipayGphone" }
        val result = runCatching { tool.call("""{"action":"screenshot"}""") }
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("blocked"))
        assertEquals(1,device.screenshots)
        assertFalse(manager.acting.value)
    }

    @Test
    fun rateLimitedScreenshotStillWorksWhenPageHasNotChanged() = runTest {
        device.rateLimit = true
        val result = tool.execute(Json.parseToJsonElement("""{"action":"screenshot"}"""))
        assertTrue(result.first() is UIMessagePart.Image)
        assertEquals(2,device.screenshots)
        assertFalse(manager.acting.value)
    }

    @Test
    fun explicitEnterWorksInTheOriginalField() = runTest {
        device.items = listOf(button(0,"Message",true))
        tool.call(observe)
        tool.call("""{"action":"press","key":"enter"}""")
        assertEquals(listOf("ENTER"),device.events)
    }

    @Test
    fun sameScreenFormCanFillThenClickAnExistingNamedButton() = runTest {
        device.items = listOf(button(0,"Query",true),button(1,"Go"))
        device.after = { if (it.startsWith("type")) device.items = listOf(button(0,"book",true),button(1,"Go")) }
        tool.call(sequence("""{"action":"type","target":"@input","text":"book"}""", """{"action":"tap","target":"Go"}"""))
        assertEquals(listOf("type:0:book","tap:115"),device.events)
    }
    @Test
    fun screenshotAloneBindsEveryTargetToThePicturedWindow() = runTest {
        val actions = listOf(type, """{"action":"type","text":"hello"}""", """{"action":"press","key":"enter"}""", find, tap, """{"action":"scroll"}""")
        for (request in actions) {
            val separate = session()
            device.items = listOf(button(0,"Search"),button(1,"Query",true))
            device.app = "demo.app"
            separate.call("""{"action":"screenshot"}""")
            device.app = "other.app"
            val result = runCatching { separate.call(request) }
            assertTrue(request, result.isFailure || result.getOrNull().orEmpty().contains("changed"))
            assertTrue(request, device.events.isEmpty())
        }
    }

    @Test
    fun expectedHeadingCannotTurnTwoInputsIntoOne() = runTest {
        device.items = listOf(button(0,"Username",true), button(1,"Second",true))
        val result = tool.call(sequence("""{"action":"type","target":"@input","expect":"Username","text":"book"}"""))
        assertTrue(device.events.isEmpty())
        assertTrue(result.contains("0/1"))
    }

    @Test
    fun anOldInputChangingHintAndFocusIsNotANewField() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Message",true))
        device.after = { if (it == "tap:35") {
            device.items = listOf(button(0,"Search"),button(1,"Message here",true).copy(focused=false))
            launch { delay(1250); device.items = listOf(button(0,"Query",true)) }
        } }
        tool.call(sequence(find,type))
        assertEquals(listOf("tap:35","type:0:book","ENTER"), device.events)
    }

    @Test
    fun sameWindowChangedCoordinateCannotBeClickedOrSwiped() = runTest {
        for (request in listOf("""{"action":"tap","x":60,"y":12}""", """{"action":"swipe","x":60,"y":12,"to_x":40,"to_y":80}""")) {
            device.items = listOf(button(0,"Search"))
            tool.call("""{"action":"screenshot"}""")
            device.items = listOf(button(0,"Delete"))
            val result = runCatching { tool.call(request) }
            assertTrue(result.isFailure || result.getOrNull().orEmpty().contains("changed"))
            assertTrue(device.events.isEmpty())
        }
    }

    @Test
    fun unrelatedTickerDoesNotBlockCoordinatesOrPlainCanvas() = runTest {
        device.items = listOf(button(0,"Play"),button(1,"First banner"))
        tool.call("""{"action":"screenshot"}""")
        device.items = listOf(button(0,"Play"),button(1,"Other banner"))
        tool.call("""{"action":"tap","x":60,"y":12}""")
        device.items = emptyList()
        tool.call("""{"action":"screenshot"}""")
        tool.call("""{"action":"tap","x":50,"y":400}""")
        assertEquals(listOf("tap:28","tap:960"),device.events)
    }
    @Test
    fun resourceIdSurvivesAChangeOfHintOnTheOldInput() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Message",true))
        device.after = { if (it == "tap:35") {
            device.items = listOf(button(0,"Search"),button(1,"Write message",true).copy(focused=false))
            launch { delay(1250); device.items = listOf(button(0,"Query",true)) }
        } }
        val answer = tool.call(sequence(find,"""{"action":"type","target":"#b1","text":"book","submit":true}"""))
        assertEquals(listOf("tap:35"),device.events)
        assertTrue(answer.contains("1/2") && answer.contains("Query"))
    }

    @Test
    fun inputWithoutResourceIdDoesNotBecomeNewAfterRenumberingAndChangingHint() = runTest {
        val old = button(1,"Message",true).copy(resourceId = null)
        device.items = listOf(button(0,"Search"),old)
        device.after = { if (it == "tap:35") {
            device.items = listOf(button(0,"Search"),button(1,"Banner"),old.copy(index=2,label="Compose",focused=false))
            launch { delay(1250); device.items = listOf(button(0,"Other page")) }
        } }
        tool.call(sequence(find,type))
        assertEquals(listOf("tap:35"),device.events)
    }

    @Test
    fun changedHintMatchingExplicitTargetIsNotEnoughToProvePageChange() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Message",true))
        device.after = { if (it == "tap:35") {
            device.items = listOf(button(0,"Search"),button(1,"Query",true))
            launch { delay(1250); device.items = listOf(button(0,"Query",true)) }
        } }
        tool.call(sequence(find,"""{"action":"type","target":"Query","text":"book"}"""))
        assertEquals(listOf("tap:35","type:0:book"),device.events)
    }

    @Test
    fun knownNewPageCanReuseAFieldIdWhenHeadingHasAppeared() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Message",true))
        device.after = { if (it == "tap:35") {
            device.items = listOf(button(0,"Search results"),button(1,"Query",true))
        } }
        tool.call(sequence(find,"""{"action":"type","target":"#b1","expect":"Search results","text":"book"}"""))
        assertEquals(listOf("tap:35","type:1:book"),device.events)
    }
    @Test
    fun duplicateHeadingBecomingUniqueIsNotANewPage() = runTest {
        device.items = listOf(button(0,"Search"),button(1,"Message",true),button(2,"Products"),button(3,"Products"))
        device.after = { if (it == "tap:35") device.items = device.items.take(3) }
        val answer = tool.call(sequence(find,"""{"action":"type","target":"@input","expect":"Products","text":"book","submit":true}"""))
        assertEquals(listOf("tap:35"),device.events)
        assertTrue(answer.contains("1/2"))
    }

    @Test
    fun focusingNamedEditorDoesNotWaitForUnrelatedUnnamedId() = runTest {
        val first = button(0,"Title",true).copy(focused=false,resourceId=null)
        val second = button(1,"Notes",true).copy(focused=false,resourceId=null)
        device.items = listOf(first,second)
        device.after = { if (it == "tap:35") device.items = listOf(first.copy(focused=true),second) }
        val start = testScheduler.currentTime
        tool.call(sequence("""{"action":"tap","target":"Title"}""", """{"action":"type","target":"Title","text":"book"}"""))
        assertEquals(listOf("tap:35","type:0:book"),device.events)
        assertTrue(testScheduler.currentTime-start < 2000)
    }

    @Test
    fun focusChangingToDifferentEditorAtOldIndexIsNotASelection() = runTest {
        val first = button(0,"Title",true).copy(focused=false,resourceId=null)
        device.items = listOf(first)
        device.after = { if (it == "tap:35") device.items = listOf(first.copy(label="Notes",focused=true)) }
        val answer = tool.call(sequence("""{"action":"tap","target":"Title"}""",type))
        assertEquals(listOf("tap:35"),device.events)
        assertTrue(answer.contains("1/2"))
    }
}
