package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.buildPhoneUseTool
import me.rerere.rikkahub.phoneuse.*
import org.junit.Assert.*
import org.junit.Test

// v1085：复现真机的读屏结果：画面上已有数字，公式控件的无障碍文字却一直为空。
class PhoneKeypadRegressionTest {
    private val rows = listOf("789×", "456-", "123+", "%0.=")
    private fun cell(i: Int, label: String, x: Int, y: Int) = PhoneElement(
        i, "", label, null, x - 35, y - 35, x + 35, y + 35, false, false, false, null, false, 7,
    )
    private val input = cell(0, "", 220, 86).copy(className = "EditText", resourceId = "expr", editable = true, focused = true)
    private val title = cell(1, "科学计算器", 64, 260).copy(className = "ImageButton", clickable = true)
    private val keys = rows.flatMapIndexed { i, row -> row.mapIndexed { j, c -> cell(2 + i*4 + j, c.toString(), 60+100*j, 410+100*i) } }
    private val pad = listOf(input, title) + keys
    private var items = pad
    private var win = 7
    private var keyboard = false
    private var partial = false
    private var ok = true
    private var rejectNative = false
    private val sent = mutableListOf<String>()
    private var change: (Int) -> Unit = {}
    private inner class Device : PhoneController, GestureGate {
        override fun visiblePackages() = setOf("app.pad")
        override suspend fun captureScreen() = PhoneScreen("app.pad", "Pad", visiblePackages(), 440, 900,
            keyboard, items.mapIndexed { i, it -> it.copy(index = i, windowId = win) }, partial, win)
        override suspend fun activate(element: PhoneElement, longPress: Boolean): PhoneActivation {
            check(items.getOrNull(element.index)?.label == element.label) { "stale key index" }
            sent += element.label
            change(sent.size)
            return if (rejectNative) PhoneActivation.UNCONFIRMED else PhoneActivation.ACCEPTED
        }
        override suspend fun withGestureSpace(x: Float, y: Float, send: suspend () -> Boolean) = send()
        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
            sent += items.last { fromX >= it.left && fromX < it.right && fromY >= it.top && fromY < it.bottom }.label
            change(sent.size)
            return ok
        }
        override suspend fun setText(elementIndex: Int?, text: String) = error("not typing")
        override suspend fun screenshot(maxSide: Int) = error("must not screenshot to detect a tap")
        override suspend fun pressKey(key: PhoneKey) = error("key event")
        override fun openApp(packageName: String) = error("unexpected open")
        override fun listApps() = emptyList<PhoneApp>()
    }
    private val manager = PhoneUseManager().also { it.attach(Device()) }
    private val tool = buildPhoneUseTool("self", manager, { error("image not requested") }, { true }, { true }, { false })
    private suspend fun runKeys(labels: String, marker: String? = null): String {
        val steps = labels.mapIndexed { i, c ->
            val extra = if (i == 0 || marker == null) "" else ""","expect":"$marker""""
            """{"action":"tap","target":"$c"$extra}"""
        }
        val request = """{"action":"batch","steps":[${steps.joinToString(",")}]}"""
        return tool.execute(Json.parseToJsonElement(request)).filterIsInstance<UIMessagePart.Text>().single().text
    }
    private suspend fun stopsAfterFirst() {
        val report = runKeys("19×23")
        assertEquals(listOf("1"), sent)
        assertTrue(report, report.startsWith("1/5"))
    }
    @Test fun calculatorInvisibleFormula() = runTest {
        val report = runKeys("19×23")
        assertEquals(listOf("1","9","×","2","3"), sent)
        assertTrue(report, report.startsWith("5/5"))
        assertTrue(testScheduler.currentTime < 3500)
    }
    @Test fun existingHeadingAndResultAddedAboveKeys() = runTest {
        change = { if (it == 2) items = listOf(input, input.copy(resourceId = "answer", focused = false, top = 148, bottom = 214)) + pad.drop(1) }
        val report = runKeys("9×23", "科学计算器")
        assertEquals(listOf("9","×","2","3"), sent)
        assertTrue(report, report.startsWith("4/4"))
    }
    @Test fun changingFormulaTextWithRepeatedButton() = runTest {
        change = { items = listOf(input.copy(label = "2".repeat(it))) + pad.drop(1) }
        assertTrue(runKeys("222").startsWith("3/3"))
        assertEquals(listOf("2","2","2"), sent)
    }
    @Test fun directKeyActionDoesNotGenerateFallbackTap() = runTest {
        items = pad.map { it.copy(clickable = !it.editable) }
        assertTrue(runKeys("52").startsWith("2/2"))
        assertEquals(listOf("5", "2"), sent)
    }
    @Test fun nativeUnconfirmedNeverFollowedByGesture() = runTest {
        items = pad.map { it.copy(clickable = !it.editable) }; rejectNative = true
        stopsAfterFirstUnconfirmed()
    }
    private suspend fun stopsAfterFirstUnconfirmed() {
        assertTrue(runKeys("19").startsWith("0/2"))
        assertEquals(listOf("1"), sent)
    }
    @Test fun cancelledGestureDoesNotReachNextKey() = runTest { ok = false; stopsAfterFirstUnconfirmed() }
    @Test fun missingExpectedTitleCannotBeSkipped() = runTest {
        assertTrue(runKeys("19", "Other page").startsWith("1/2")); assertEquals(listOf("1"), sent)
    }
    @Test fun noDoubleDispatchOnStop() = runTest {
        val batch = launch { runKeys("19×23") }
        delay(155); batch.cancelAndJoin(); assertEquals(listOf("1"), sent)
        assertFalse(manager.acting.value)
    }
    @Test fun ordinaryButtonsNearSearchBoxDoNotBecomeKeypad() = runTest {
        items = pad.filter { it.editable || it.label in listOf("1","9") }; stopsAfterFirst()
    }
    @Test fun changedFocusStopsChain() = runTest {
        change = { items = listOf(input.copy(focused = false)) + pad.drop(1) }; stopsAfterFirst()
    }
    @Test fun keyboardAppears() = runTest { change = { keyboard = true }; stopsAfterFirst() }
    @Test fun dialogWithSameButtons() = runTest { change = { win++ }; stopsAfterFirst() }
    @Test fun partialListAfterAcceptedTap() = runTest { change = { partial = true }; stopsAfterFirst() }
    @Test fun duplicateOnNextSample() = runTest { change = { items = pad + keys[2] }; stopsAfterFirst() }
    @Test fun nextCellMoves() = runTest {
        change = { items = pad.map { if (it.label == "9") it.copy(left = it.left + 16) else it } }; stopsAfterFirst()
    }
    @Test fun coveredNextKey() = runTest {
        change = { items = pad + keys[2].copy(label = "New") }; stopsAfterFirst()
    }
    @Test fun disconnectedControllerIsNotRetried() = runTest {
        change = { manager.attach(Device()) }; stopsAfterFirst()
    }
    @Test fun stalePadLostFocusJustBeforeDispatch() = runTest {
        manager.beforePhoneAction = {
            if (sent.isNotEmpty()) items = listOf(input.copy(focused = false)) + pad.drop(1)
        }
        stopsAfterFirst()
    }
    @Test fun additionalEditableOverKeyBetweenReadAndPress() = runTest {
        manager.beforePhoneAction = {
            if (sent.isNotEmpty()) items = pad + keys[2].copy(editable = true, label = "overlay")
        }
        stopsAfterFirst()
    }
    @Test fun unrelatedOldTargetAndScreenMarkerAreNotProofOfNavigation() = runTest {
        items = pad.filter { it.label in listOf("1", "9", "科学计算器") }
        assertTrue(runKeys("19", "科学计算器").startsWith("1/2"))
        assertEquals(listOf("1"), sent)
    }
    @Test fun standaloneAmbiguousLabelStillRequiresAnExplicitChoice() = runTest {
        items = listOf(input.copy(label = "1")) + pad.drop(1)
        assertTrue(runKeys("19").startsWith("0/2")); assertTrue(sent.isEmpty())
    }
    @Test fun delayedResultRowAfterStabilityBeforeTouch() = runTest {
        manager.beforePhoneAction = {
            if (sent.size == 3) items = listOf(input, input.copy(resourceId = "answer", focused = false, top = 148, bottom = 214)) + pad.drop(1)
        }
        val report = runKeys("19×23")
        assertEquals(listOf("1","9","×","2","3"), sent); assertTrue(report.startsWith("5/5"))
    }
    @Test fun numericMenuUnderSearchFieldIsNotAnInputPad() = runTest {
        items = pad.filter { it.editable || it.label.singleOrNull()?.let { c -> c in '1'..'9' } == true }
        change = { launch { delay(600); items = listOf(title) } }; stopsAfterFirst()
    }
    @Test fun letterNavigationGridIsNotPartOfNearbyKeypad() = runTest {
        items = pad.filterNot { it == title } + (0..8).map { cell(30+it, "退出发送其他功能栏"[it].toString(), 60+it%3*100, 150+it/3*80) }
        assertTrue(runKeys("退发").startsWith("1/2"));assertEquals(listOf("退"),sent)
    }
    @Test fun anotherFieldNamedNineIsNotAResult() = runTest {
        change = { items = pad + input.copy(label="9", resourceId="comment", top=750,bottom=820,focused=false) }
        stopsAfterFirst()
    }
    @Test fun changedFocusDuringLastHalfOfGestureYield() = runTest {
        change = { if (it == 1) launch { delay(220);items = listOf(input.copy(focused=false)) + pad.drop(1) } }
        stopsAfterFirst()
    }
    @Test fun keypadNavigationDigitsInAnotherGrid() = runTest {
        items = pad.map { if (it.label == "1" || it.label == "9") it.copy(top=180,bottom=218) else it }
        stopsAfterFirst()
    }
    @Test fun numericDirectoryWithZeroIsNotACalculator() = runTest {
        items = pad.filter { it.editable || it.label.singleOrNull()?.isDigit() == true }
        change = { launch { delay(610); items = listOf(title) } }; stopsAfterFirst()
    }
    @Test fun resultRowInsertedForNativeTap() = runTest {
        items = pad.map { it.copy(clickable = !it.editable) }
        manager.beforePhoneAction = {
            if (sent.size == 1) items = listOf(input, input.copy(resourceId="answer",focused=false,top=140,bottom=205)) + items.drop(1)
        }
        val report = runKeys("19×23")
        assertEquals(listOf("1","9","×","2","3"),sent);assertTrue(report.startsWith("5/5"))
    }
    @Test fun singlePlusSpanningTwoMenuRowsIsNotArithmeticKeypad() = runTest {
        items = pad.filter { it.editable || it.label.singleOrNull()?.isDigit() == true } +
            cell(90,"+",360,460).copy(top=375,bottom=545)
        change = { launch { delay(610); items = listOf(title) } }; stopsAfterFirst()
    }
    @Test fun distantZoomColumnIsNotPartOfKeypad() = runTest {
        items = pad.filter { it.editable || it.label.singleOrNull()?.isDigit() == true }.map {
            if (it.editable) it else it.copy(left=it.left/2, right=it.right/2)
        } + listOf(cell(90,"+",390,410),cell(91,"-",390,510))
        stopsAfterFirst()
    }
    @Test fun accountFieldReplacedWithSameIdDuringKeySequence() = runTest {
        val other = cell(50,"A",60,180).copy(resourceId="recipient",editable=true)
        items = pad + other
        change = { items = pad + other.copy(label="B") }
        stopsAfterFirst()
    }
    @Test fun newUnrelatedEditableBelowPadDoesNotGoUnnoticed() = runTest {
        change = { items = pad + input.copy(label="other",resourceId="unrelated",top=755,bottom=825,focused=false) }
        stopsAfterFirst()
    }
    @Test fun resultCanChangeTextWithoutMovingTheKeys() = runTest {
        val answer = input.copy(resourceId="answer",focused=false,top=145,bottom=210)
        change = { items = listOf(input, answer.copy(label="value$it")) + pad.drop(1) }
        assertTrue(runKeys("19×23").startsWith("5/5"))
    }
    private val formula = PhoneElement(0,"EditText","","formula",5,150,420,222,
        true,true,false,null,true,7)
    private val result = PhoneElement(1,"EditText","","result",6,228,400,282,
        false,true,false,null,false,7)
    @Test fun formulaAndResultDoNotNeedIdenticalBounds() = runTest {
        items = listOf(formula) + pad.drop(1)
        change = { items = listOf(formula, result) + pad.drop(1) }
        val answer = runKeys("19×23")
        assertEquals(listOf("1","9","×","2","3"),sent);assertTrue(answer.startsWith("5/5"))
    }
    @Test fun removingAResultDuringArithmeticRetainsKeys() = runTest {
        items = listOf(formula, result.copy(left=5,right=420)) + pad.drop(1)
        change = { items = listOf(formula) + pad.drop(1) }
        assertTrue(runKeys("9×23", "科学计算器").startsWith("4/4"))
        assertEquals(listOf("9","×","2","3"),sent)
    }
    @Test fun nativeRowComesAndGoesWithReindexedKeys() = runTest {
        val stable = pad.drop(1).map { it.copy(clickable=true) }
        items = listOf(formula) + stable
        manager.beforePhoneAction = {
            items = if (sent.size % 2 == 1) listOf(formula, result.copy(left=65,right=301,className="ResultView")) + stable
                else listOf(formula) + stable
        }
        assertTrue(runKeys("19×23").startsWith("5/5"))
        assertEquals(listOf("1","9","×","2","3"),sent)
    }
    @Test fun resultOverButtonRegionDoesNotProveStablePage() = runTest {
        items = listOf(formula) + pad.drop(1)
        change = { items = listOf(formula, result.copy(top=380,bottom=470)) + pad.drop(1) }
        stopsAfterFirst()
    }
}
