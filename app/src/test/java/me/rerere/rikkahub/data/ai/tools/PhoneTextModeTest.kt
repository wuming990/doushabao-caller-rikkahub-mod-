package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.*
import me.rerere.rikkahub.phoneuse.*
import org.junit.Assert.*
import org.junit.Test

class PhoneTextModeTest {
    private fun button(i: Int, name: String, group: String = "") = PhoneElement(
        i, "Button", name, "action$i", 5, 20 * i, 80, 20 * i + 18, true, false, false, null, false, 7,
        groups = listOf(group).filter(String::isNotEmpty),
    )
    private val list = button(0, "Rows").copy(scrollable = true, clickable = false, bottom = 900)
    private var rows = listOf(list, button(1, "Edit", "Alice"), button(2, "Edit", "Bob"))
    private var window = 7
    private var pkg = "demo.app"
    private var shots = 0
    private var saves = 0
    private var scans = 0
    private var sample: () -> Unit = {}
    private val sent = mutableListOf<String>()
    private var nativeScroll = PhoneActivation.ACCEPTED
    private var update: () -> Unit = {}
    private val manager = PhoneUseManager()
    private inner class Device : PhoneController {
        override fun visiblePackages() = setOf(pkg)
        override suspend fun captureScreen() = PhoneScreen(pkg, "Demo", visiblePackages(), 400, 5000, false, rows.take(150), rows.size > 150, window)
        override suspend fun captureTextScreen(): PhoneScreen {
            scans++
            sample()
            return captureScreen().copy(elements = rows, truncated = false)
        }
        override suspend fun screenshot(maxSide: Int): ByteArray { shots++; return byteArrayOf(2) }
        override suspend fun activate(element: PhoneElement, longPress: Boolean): PhoneActivation {
            sent += "${if (longPress) "hold" else "tap"}:${element.index}"
            update()
            return PhoneActivation.ACCEPTED
        }
        override suspend fun scrollNode(element: PhoneElement, direction: String): PhoneActivation {
            if (nativeScroll != PhoneActivation.UNSUPPORTED) { sent += direction; update() }
            return nativeScroll
        }
        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
            sent += "swipe"; update(); return true
        }
        override suspend fun setText(elementIndex: Int?, text: String) = true
        override suspend fun pressKey(key: PhoneKey) = true
        override fun listApps() = listOf(PhoneApp(pkg, "Demo"))
        override fun openApp(packageName: String) = true
    }
    init { manager.attach(Device()) }
    private fun session(pure: Boolean) = buildPhoneUseTool("self", manager, { saves++; "image.jpg" }, { true }, { true }, { false }, textOnly = pure)
    private val tool = session(true)
    private suspend fun Tool.call(s: String) = execute(Json.parseToJsonElement(s)).joinToString { (it as UIMessagePart.Text).text }
    private val observe = """{"action":"observe"}"""
    private val find = """{"action":"find","query":"Target"}"""
    private fun schema(t: Tool) = (t.parameters() as InputSchema.Obj).properties

    @Test fun modeRoundTripsIndependentlyOfToolPermission() {
        val enabled = listOf<LocalToolOption>(LocalToolOption.PhoneUse, LocalToolOption.PhoneTextOnly)
        val decoded = Json.decodeFromString<List<LocalToolOption>>(Json.encodeToString(enabled))
        assertTrue(decoded.phoneTextOnly())
        assertFalse((decoded - LocalToolOption.PhoneUse).phoneTextOnly())
        assertFalse((decoded - LocalToolOption.PhoneTextOnly).phoneTextOnly())
    }
    @Test fun pureDeclarationNeverTellsAgentToTakeAPicture() {
        assertFalse(tool.description.contains("screenshot", true))
        assertFalse(schema(tool).toString().contains("screenshot", true))
        assertTrue(schema(tool).keys.containsAll(listOf("start", "query", "within", "interactive", "pages")))
        assertTrue(schema(tool)["action"].toString().contains("find"))
    }
    @Test fun forgedImageRequestStopsBeforeAcquisition() = runTest {
        val result = tool.call("""{"action":"screenshot"}""")
        assertTrue(result.contains("observe")); assertEquals(0, shots); assertEquals(0, saves)
    }
    @Test fun originalModeStillProducesAnImage() = runTest {
        val normal = session(false)
        assertTrue(schema(normal)["action"].toString().contains("screenshot"))
        assertTrue(normal.execute(Json.parseToJsonElement("""{"action":"screenshot"}""")).first() is UIMessagePart.Image)
        assertEquals(1, shots); assertEquals(1, saves)
    }
    @Test fun emptyPageDoesNotSuggestOrAcquireImage() = runTest {
        rows = emptyList(); val answer = tool.call(observe)
        assertFalse(answer.contains("screenshot", true)); assertEquals(0, shots); assertEquals(0, saves)
    }
    @Test fun nestedImageStepCannotTriggerAnEarlierAction() = runTest {
        assertTrue(runCatching { tool.call("""{"action":"batch","steps":[{"action":"tap","target":"#action1"},{"action":"screenshot"}]}""") }.isFailure)
        assertTrue(sent.isEmpty()); assertEquals(0, shots)
    }
    @Test fun describesHeadingActionsAndDisabledState() = runTest {
        rows = listOf(button(0, "Title").copy(heading = true), button(1, "More", "Bob").copy(enabled = false, longClickable = true, selected = true, parentIndex = 0))
        val s = tool.call(observe)
        for (part in listOf("heading", "long_press", "disabled", "selected", "Bob", "#action1", "parent=0")) assertTrue(part, s.contains(part))
    }
    @Test fun cannotDispatchToDisabledItem() = runTest {
        rows = listOf(button(0, "Wait").copy(enabled = false)); tool.call(observe)
        assertTrue(runCatching { tool.call("""{"action":"tap","element":0}""") }.isFailure)
        assertTrue(sent.isEmpty())
    }
    @Test fun sameLabelDifferentRowSelectedWithoutCoordinates() = runTest {
        val s = tool.call("""{"action":"observe","within":"Bob","query":"Edit"}""")
        assertTrue(s.contains("[2]")); assertFalse(s.contains("Alice"))
        tool.call("""{"action":"tap","target":"Edit","within":"Bob"}""")
        assertEquals(listOf("tap:2"), sent); assertEquals(0, shots)
    }
    @Test fun ambiguousLabelsNeverGuessFirst() = runTest {
        val s = tool.call("""{"action":"batch","steps":[{"action":"tap","target":"Edit"}]}""")
        assertTrue(s.contains("Ambiguous")); assertTrue(sent.isEmpty()); assertEquals(0, shots)
    }
    @Test fun scopedBatchHoldsCorrectRow() = runTest {
        rows = rows.map { it.copy(longClickable = true) }
        tool.call("""{"action":"batch","steps":[{"action":"long_press","target":"Edit","within":"Alice"}]}""")
        assertEquals(listOf("hold:1"), sent)
    }
    @Test fun labelFromParentIdentifiesAChild() {
        val group = PhoneBranch(null, "Contacts", 0, false)
        val row = PhoneBranch(group, null, null, false)
        row.noteLabel("Alice")
        assertEquals(listOf("Contacts", "Alice"), row.names())
        assertEquals(0, row.nearest)
    }
    @Test fun firstChildIsNotANameForWholeScrollableList() {
        val group = PhoneBranch(null, null, 0, true); group.noteLabel("Alice")
        assertTrue(group.names().isEmpty())
    }
    @Test fun differentRowCannotTakeOverOldIndex() = runTest {
        tool.call(observe); rows = listOf(list, button(1, "Edit", "Bob"))
        assertTrue(runCatching { tool.call("""{"action":"tap","element":1}""") }.isFailure)
        assertTrue(sent.isEmpty())
    }
    @Test fun longListOffersMoreAndDoesNotRenumberOnNextPage() = runTest {
        rows = List(194) { button(it, "Row-$it") }
        assertTrue(tool.call(observe).contains("start="))
        val later = tool.call("""{"action":"observe","start":175}""")
        assertTrue(later.contains("[175]")); assertFalse(later.contains("[0]"))
        tool.call("""{"action":"tap","element":175}""")
        assertEquals(listOf("tap:175"), sent)
    }
    @Test fun resourceQuerySearchesPast150() = runTest {
        rows = List(179) { button(it,"Name") }
        val s = tool.call("""{"action":"observe","query":"#action167"}""")
        assertTrue(s.contains("[167]")); assertFalse(s.contains("[16]")); assertEquals(0, shots)
    }
    @Test fun showOnlyInteractiveKeepsLongPress() = runTest {
        rows = listOf(button(0,"Paragraph").copy(clickable=false),button(1,"Hold").copy(clickable=false,longClickable=true))
        val s = tool.call("""{"action":"observe","interactive":true}""")
        assertFalse(s.contains("Paragraph")); assertTrue(s.contains("Hold"))
    }
    @Test fun queryInFurtherPageStopsWithoutClicking() = runTest {
        update = { rows = listOf(list, button(1, if (sent.size < 3) "Page ${sent.size}" else "Target")) }
        val s = tool.call(find)
        assertTrue(s.contains("Target")); assertEquals(listOf("down","down","down"),sent); assertEquals(0,shots)
    }
    @Test fun findDoesNotScrollIfAlreadyFound() = runTest {
        rows = rows + button(3, "Target"); assertTrue(tool.call(find).contains("[3]"));assertTrue(sent.isEmpty())
    }
    @Test fun stopAtEndWhenContentDidNotChange() = runTest {
        tool.call(find);assertEquals(1, sent.size)
    }
    @Test fun missingQueryNeverCausesASwipe() = runTest {
        runCatching { tool.call("""{"action":"find","query":" "}""") }
        assertTrue(sent.isEmpty())
    }
    @Test fun repeatedScreensCannotLoop() = runTest {
        val original = rows; update = { rows = if (sent.size%2==0) original else listOf(list, button(1,"Page B")) }
        tool.call(find); assertEquals(2, sent.size)
    }
    @Test fun requestedPageCountIsRespected() = runTest {
        update = { rows = listOf(list, button(1,"Item ${sent.size}")) }
        tool.call("""{"action":"find","query":"Target","pages":2,"direction":"up"}""")
        assertEquals(listOf("up","up"),sent)
    }
    @Test fun unconfirmedScrollNeverFallsThroughToGesture() = runTest {
        nativeScroll = PhoneActivation.UNCONFIRMED
        runCatching { tool.call(find) }; assertEquals(listOf("down"),sent)
    }
    @Test fun unsupportedScrollUsesOneGesture() = runTest {
        nativeScroll = PhoneActivation.UNSUPPORTED; update = { rows = listOf(list, button(1,"Target")) }
        assertTrue(tool.call(find).contains("Target")); assertEquals(listOf("swipe"), sent)
    }
    @Test fun switchedWindowCannotContinueSearch() = runTest {
        update = { window = 12; rows = listOf(list.copy(windowId=12)) }
        tool.call(find); assertEquals(1,sent.size); assertEquals(0,shots)
    }
    @Test fun cancelledSearchDoesNotAdvanceAgain() = runTest {
        val task = launch { tool.call(find) }; delay(165); task.cancelAndJoin()
        assertTrue(sent.size <= 1); assertEquals(null, manager.operatorJob.value); assertFalse(manager.acting.value)
    }
    @Test fun ambiguousListsRequireAChoice() = runTest {
        rows = rows + list.copy(index=3,resourceId="other");tool.call(find);assertTrue(sent.isEmpty())
    }
    @Test fun noExtraReadWhenJustFilteringScreen() = runTest {
        tool.call("""{"action":"observe","query":"Bob"}""");assertEquals(1,scans);assertTrue(sent.isEmpty())
    }

    @Test fun compactFollowUpOmitsLargeUnchangedRows() = runTest {
        rows = List(35) { button(it, "Name $it") }
        tool.call(observe)
        update = { rows = rows.toMutableList().apply { set(21,button(21, "Changed")) } }
        val result = tool.call("""{"action":"tap","element":3}""")
        assertTrue(result.contains("Changed")); assertFalse(result.contains("Name 7"))
        assertTrue(tool.call(observe).contains("Name 7"))
    }
    @Test fun unchangedControlsAfterSearchNeedAFullBase() = runTest {
        tool.call("""{"action":"observe","query":"#action2"}""")
        assertTrue(tool.call("""{"action":"tap","element":2}""").contains("Alice"))
    }
    @Test fun backToBackDifferentLabelsMayShareHashCode() = runTest {
        rows = listOf(list, button(1,"Aa"))
        update = { rows = listOf(list, button(1, if (sent.size==1) "BB" else "Target")) }
        assertTrue(tool.call(find).contains("Found"));assertEquals(2,sent.size)
    }
    @Test fun neverSuggestPictureWhenMissingControl() = runTest {
        val error = runCatching { tool.call("""{"action":"tap","target":"Nothing"}""") }.exceptionOrNull()
        assertNotNull(error);assertFalse(error!!.message.orEmpty().contains("screenshot",true))
    }
    @Test fun noImplicitFallbackFromWrongGroup() = runTest {
        val result = tool.call("""{"action":"batch","steps":[{"action":"tap","target":"Edit","within":"Eve"}]}""")
        assertTrue(result.contains("0/1"));assertTrue(sent.isEmpty());assertEquals(0,shots)
    }
    @Test fun fastAlreadyReadyTextControlDoesNotWaitForVisualOverlay() = runTest {
        update = { rows = listOf(button(0,"Confirmed")) }
        val start = testScheduler.currentTime
        val result = tool.call("""{"action":"tap","target":"#action1"}""")
        assertTrue(result.contains("Confirmed"));assertTrue(testScheduler.currentTime-start < 300)
    }
    @Test fun labelsForCurrentAndObscuredListsAreNotConfused() = runTest {
        rows = listOf(list,button(1,"Target").copy(windowId=1),button(2,"Target"))
        val result = tool.call(find);assertTrue(result.contains("[2]"));assertFalse(result.contains("[1]"))
    }

    @Test fun filteredRefreshDoesNotTransferUnseenButtonToAnotherPerson() = runTest {
        tool.call(observe)
        rows = listOf(list,button(1,"Edit","Carol"),button(2,"Edit","Bob"))
        tool.call("""{"action":"observe","query":"#action2"}""")
        runCatching { tool.call("""{"action":"tap","element":1}""") }; assertTrue(sent.isEmpty())
    }
    @Test fun anotherPageCannotRebindOldIndex() = runTest {
        rows = List(170) { button(it,"Name-$it") };tool.call(observe)
        rows = rows.toMutableList().apply { set(1,button(1,"Bob")) }
        tool.call("""{"action":"observe","start":150}""")
        runCatching { tool.call("""{"action":"long_press","element":1}""") };assertTrue(sent.isEmpty())
    }
    @Test fun unchangedNumbersStillWorkAcrossPages() = runTest {
        rows = List(170) { button(it,"Name-$it") };tool.call(observe)
        tool.call("""{"action":"observe","start":150}""")
        tool.call("""{"action":"tap","element":1}""");assertEquals(listOf("tap:1"),sent)
    }
    @Test fun unknownIndexCannotBeGuessedInAPartialView() = runTest {
        tool.call("""{"action":"observe","query":"#action2"}""")
        runCatching { tool.call("""{"action":"tap","element":1}""") };assertTrue(sent.isEmpty())
    }
    @Test fun explicitFindCannotScrollAnUnseenReboundList() = runTest {
        tool.call(observe);rows = listOf(list.copy(label="New"),button(1,"Edit"))
        tool.call("""{"action":"observe","query":"Edit"}""")
        runCatching { tool.call("""{"action":"find","query":"Target","element":0}""") };assertTrue(sent.isEmpty())
    }
    @Test fun everyObservedWindowMustRemainOriginalDuringSearch() = runTest {
        var transient = 0
        sample = {
            if (sent.isNotEmpty()) {
                window = if (transient++==0) 12 else 7
                rows = listOf(list.copy(windowId=window),button(1,"page${sent.size}").copy(windowId=window))
            }
        }
        tool.call(find); assertEquals(1,sent.size)
    }
    @Test fun disabledButtonCoordinatesAreNotAFallback() = runTest {
        rows = listOf(button(0, "Disabled").copy(enabled=false)); tool.call(observe)
        runCatching { tool.call("""{"action":"tap","x":100,"y":2}""") };assertTrue(sent.isEmpty())
    }
    @Test fun blankCanvasDoesNotBecomeGuessedTextModeClick() = runTest {
        rows = emptyList(); tool.call(observe)
        runCatching { tool.call("""{"action":"long_press","x":100,"y":2}""") };assertTrue(sent.isEmpty())
    }
    @Test fun validControlCoordinatesRemainSupported() = runTest {
        rows = listOf(button(0,"OK"));tool.call(observe)
        tool.call("""{"action":"tap","x":100,"y":2}""");assertEquals(1,sent.size)
    }
    @Test fun unknownActionShowsOnlyRealChoices() = runTest {
        val msg = runCatching { tool.call("""{"action":"foo"}""") }.exceptionOrNull()?.message.orEmpty()
        assertTrue(msg.contains("find"));assertFalse(msg.contains("screenshot"))
    }
    @Test fun nonIntegerDoesNotSilentlyBecomeOneSwipe() = runTest {
        runCatching { tool.call("""{"action":"find","query":"none","pages":1.3}""") };assertTrue(sent.isEmpty())
    }
    @Test fun bannerOutsideRowsIsNotScrollingProgress() = runTest {
        fun page() = listOf(list,button(1,"still").copy(parentIndex=0),button(2,"time${sent.size}").copy(top=1200,bottom=1350))
        rows = page(); update = { rows=page() };tool.call(find);assertEquals(1,sent.size)
    }

    @Test fun clickableRowKeepsFirstChildIdentityWhenCombiningText() {
        val row = PhoneBranch(null,null,1,false)
        row.noteLabel("Alice"); row.noteLabel("last message")
        assertTrue(button(2,"Edit").copy(groups=row.names()).inGroup("Alice"))
        val bob = PhoneBranch(null,null,1,false); bob.noteLabel("Bob")
        assertNotEquals(row.names(), bob.names())
    }
    @Test fun sensitiveChildNeverEntersParentLabelOrGroups() {
        val row = PhoneBranch(null, null, 0, false)
        val values = listOf(Triple(false,true,"offscreen"), Triple(true,false,"sensitive"), Triple(false,false,"Alice"))
        val visible = values.mapNotNull { (secret, hidden, value) -> visiblePhoneLabel(secret,!hidden,true) { value } }
        visible.forEach(row::noteLabel)
        assertEquals(listOf("Alice"),visible); assertEquals(listOf("Alice"),row.names())
    }
    @Test fun cannotReadTextFromChildOutsideScreen() {
        assertNull(visiblePhoneLabel(false,true,false) { error("hidden value read") })
    }
    @Test fun arbitrarilyLongSearchKeepsOnlyRecentScreens() {
        val recent = ScrollHistory()
        repeat(2000) { assertTrue(recent.advance(listOf(button(it,"row $it")))) }
        assertFalse(recent.advance(listOf(button(1999,"row 1999"))))
        assertTrue(recent.advance(listOf(button(0,"row 0"))))
    }

    @Test fun stationarySwipeCannotTapEmptyView() = runTest {
        rows=emptyList();tool.call(observe)
        runCatching { tool.call("""{"action":"swipe","x":100,"y":2,"to_x":100,"to_y":2}""") }
        assertTrue(sent.isEmpty())
    }
    private fun labelledRow(disabled: Boolean) = listOf(
        button(0,"OK").copy(enabled=!disabled),button(1,"OK").copy(top=0,bottom=18,clickable=false,parentIndex=0),
    )
    @Test fun nestedCaptionCannotTapDisabledRowByPoint() = runTest {
        rows=labelledRow(true);tool.call(observe)
        runCatching { tool.call("""{"action":"tap","x":100,"y":2}""") };assertTrue(sent.isEmpty())
    }
    @Test fun nestedCaptionCannotTapDisabledRowByIndex() = runTest {
        rows=labelledRow(true);tool.call(observe)
        runCatching { tool.call("""{"action":"tap","element":1}""") };assertTrue(sent.isEmpty())
    }
    @Test fun clickableRowTextDoesNotMakeAnExtraButton() = runTest {
        rows=labelledRow(false);tool.call(observe)
        tool.call("""{"action":"batch","steps":[{"action":"tap","target":"OK"}]}""")
        assertEquals(listOf("tap:0"),sent)
    }
    @Test fun nestedIndependentButtonIsNotDeduplicated() = runTest {
        rows=labelledRow(false).map { it.copy(clickable=true) }
        tool.call("""{"action":"batch","steps":[{"action":"tap","target":"OK"}]}""")
        assertTrue(sent.isEmpty())
    }
    @Test fun commonBadgeMustNotHideChangingContact() {
        fun names(person: String): List<String> {
            val row=PhoneBranch(null,"Contacts",0,false)
            row.noteLabel("VIP");row.noteLabel(person)
            return row.names()
        }
        assertNotEquals(names("Bob"), names("Carol"))
        assertTrue("Bob" in names("Bob"))
    }

    @Test fun siblingRowCaptionsNeverBecomeSectionNames() {
        val group = PhoneBranch(null,"Contacts",0,false)
        val a = PhoneBranch(group,null,null,false);val b = PhoneBranch(group,null,null,false)
        a.noteLabel("Alice"); b.noteLabel("Bob")
        assertEquals(listOf("Contacts","Bob"),b.names());assertEquals(listOf("Contacts","Alice"),a.names())
    }
    @Test fun nestedBadgeBelongsToClickableRowButNotParentList() {
        val list = PhoneBranch(null,"List",0,true)
        val row = PhoneBranch(list,"Contact",1,false,row=true)
        val labels = PhoneBranch(row,null,null,false)
        labels.noteLabel("VIP");labels.noteLabel("Bob")
        assertEquals(listOf("List","Contact","VIP","Bob"),row.names())
        assertEquals(listOf("List"),list.names())
    }

    @Test fun numberedDecorativeContainerDoesNotEraseRowIdentity() {
        fun row(name: String): List<String> {
            val parent=PhoneBranch(null,"Contact",0,false,row=true)
            val badge=PhoneBranch(parent,"VIP",1,false)
            badge.noteLabel(name)
            return parent.names()
        }
        assertTrue("Bob" in row("Bob"));assertNotEquals(row("Bob"),row("Alice"))
    }
    @Test fun sameLabelAcrossDifferentActionOwnersNeverCollapses() = runTest {
        rows=listOf(button(0,"OK"),button(1,"Other").copy(parentIndex=0),button(2,"OK").copy(clickable=false,parentIndex=1))
        tool.call("""{"action":"batch","steps":[{"action":"tap","target":"OK"}]}""")
        assertTrue(sent.isEmpty())
    }
    @Test fun subpixelSwipeIsNotATextAction() = runTest {
        rows=emptyList();tool.call(observe)
        runCatching { tool.call("""{"action":"swipe","x":100,"y":2,"to_x":100.01,"to_y":2}""") }
        assertTrue(sent.isEmpty())
    }

    @Test fun wholeRowAndSiblingActionShareNestedIdentityWithoutBorrowingOtherRow() {
        fun owners(name: String): Pair<List<String>, List<String>> {
            val parent = PhoneBranch(null,"List",0,true)
            val row = PhoneBranch(parent,"Contact",1,false,row=true)
            val badge = PhoneBranch(row,"VIP",2,false)
            val inner = PhoneBranch(badge,"holder",3,false)
            val edit = PhoneBranch(row,"Edit",4,false,row=true)
            inner.noteLabel(name)
            assertEquals(listOf("List"),parent.names())
            return row.ownerOfItem()!!.names() to edit.ownerOfItem()!!.names()
        }
        val a = owners("Alice");val b = owners("Bob")
        assertTrue("Bob" in b.first && "Bob" in b.second);assertNotEquals(a.first,b.first);assertNotEquals(a.second,b.second)
    }
    @Test fun realScrollStillSupportedWithoutVisualModel() = runTest {
        tool.call(observe)
        tool.call("""{"action":"swipe","x":100,"y":175,"to_x":100,"to_y":10}""")
        assertEquals(listOf("swipe"),sent);assertEquals(0,shots)
    }

    @Test fun clippedListCannotTurnFindIntoATap() = runTest {
        rows=listOf(list.copy(bottom=1));nativeScroll=PhoneActivation.UNSUPPORTED
        runCatching { tool.call(find) };assertTrue(sent.isEmpty())
    }
    @Test fun clippedHorizontalListCannotTurnScrollIntoATap() = runTest {
        rows=listOf(list.copy(right=6));nativeScroll=PhoneActivation.UNSUPPORTED
        tool.call(observe)
        runCatching { tool.call("""{"action":"scroll","element":0,"direction":"right"}""") };assertTrue(sent.isEmpty())
    }
    @Test fun clippedListCanStillUseNativeNonTouchScroll() = runTest {
        rows=listOf(list.copy(bottom=1)); update = { rows=listOf(list,button(1,"Target")) }
        tool.call(find);assertEquals(listOf("down"),sent)
    }
}
