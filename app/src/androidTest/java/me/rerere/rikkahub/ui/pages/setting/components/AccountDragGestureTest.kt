package me.rerere.rikkahub.ui.pages.setting.components

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class AccountDragGestureTest {
    @get:Rule
    val compose = createComposeRule()

    private val fakeStrings = listOf("A", "B", "C")
    private val scroll = ScrollState(0)
    private val prefs = DisplayOrderPreferences()
    private val bodies = mutableMapOf<String, LayoutCoordinates>()
    private var buttonClicks = 0
    private var growB by mutableStateOf(false)
    private val dragStarted = AtomicBoolean()
    private val haptics = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            if (hapticFeedbackType == HapticFeedbackType.GestureThresholdActivate) dragStarted.set(true)
        }
    }

    @Test
    fun bodyDragMovesOnlyTheSmallPreviewBeforeSavingOnRelease() {
        showAccounts()
        dragAOverB()

        assertBodyOrder("B", "A", "C")
        assertSavedOrder("B", "A", "C")
    }

    @Test
    fun releasingAboveTheMiddleOfBLeavesAFirstAndDoesNotWrite() {
        showAccounts()
        duringHeldMove(pointInViewport(bodyTag("A")), pointInViewport(bodyTag("B"))) {
            compose.onNodeWithText("1 / 3").assertIsDisplayed()
            assertUnchangedOrder()
        }
        compose.onNodeWithText("Name A").assertDoesNotExist()
        assertUnchangedOrder()
    }

    @Test
    fun draggingBackFromSecondToFirstCancelsTheReorder() {
        showAccounts()
        val start = pointInViewport(bodyTag("A"))
        duringHeldMove(start, belowMiddleOfB()) {
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
            tagged(ViewportTag).performTouchInput { updatePointerTo(0, start); move() }
            settlePreview()
            compose.onNodeWithText("1 / 3").assertIsDisplayed()
            assertUnchangedOrder()
        }
        assertUnchangedOrder()
    }

    @Test
    fun lightSideOvershootDoesNotLoseAValidTarget() {
        showAccounts()
        val start = pointInViewport(bodyTag("A"))
        val end = belowMiddleOfB().copy(x = with(compose.density) { -5.dp.toPx() })
        duringHeldMove(start, end) {
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
            assertNull(savedOrder())
        }
        assertBodyOrder("B", "A", "C")
        assertSavedOrder("B", "A", "C")
    }

    @Test
    fun heldDragAutoScrollsToAnInitiallyOffscreenAccount() {
        showAccounts(viewportHeight = 216.dp)
        tagged(bodyTag("C")).assertIsNotDisplayed()
        val start = pointInViewport(bodyTag("A"))
        val height = tagged(ViewportTag).fetchSemanticsNode().boundsInRoot.height
        val inset = with(compose.density) { 12.dp.toPx() }

        duringHeldMove(start, Offset(start.x, height - inset)) {
            // The pointer remains stationary at the edge; no swipe scrolls the page.
            compose.mainClock.advanceTimeBy(1_000L)
            assertTrue("The held drag should scroll over a viewport", compose.runOnIdle { scroll.value } > height)
            compose.onNodeWithText("3 / 3").assertIsDisplayed()
            assertNull(savedOrder())
        }

        assertBodyOrder("B", "C", "A")
        assertSavedOrder("B", "C", "A")
        tagged(bodyTag("A")).assertIsDisplayed()
    }

    @Test
    fun swipesStartingOnAccountBodiesScrollBothWaysWithoutReordering() {
        showAccounts()
        val startUp = pointInViewport(bodyTag("B"))
        val endUp = pointInViewport(bodyTag("A"))
        tagged(ViewportTag).performTouchInput { swipe(startUp, endUp, durationMillis = 200L) }
        compose.mainClock.advanceTimeBy(1_000L)
        val scrolledDown = compose.runOnIdle { scroll.value }
        assertTrue("An upward swipe should scroll the page down", scrolledDown > 0)
        assertUnchangedOrder()

        tagged(bodyTag("C")).assertIsDisplayed()
        val startDown = pointInViewport(bodyTag("C"))
        val inset = with(compose.density) { 12.dp.toPx() }
        tagged(ViewportTag).performTouchInput {
            swipe(startDown, Offset(startDown.x, bottomCenter.y - inset), durationMillis = 200L)
        }
        compose.mainClock.advanceTimeBy(1_000L)
        assertTrue("A downward swipe should scroll the page back up", compose.runOnIdle { scroll.value } < scrolledDown)
        assertUnchangedOrder()
    }

    @Test
    fun controlsRespondToTapsButLongPressAndMoveDoesNotDrag() {
        showAccounts()
        val button = buttonTag("A")
        val switch = switchTag("A")
        tagged(button).performTouchInput { click() }
        tagged(switch).performTouchInput { click() }
        settlePreview()
        assertEquals(1, compose.runOnIdle { buttonClicks })
        tagged(switch).assertIsOn()
        assertUnchangedOrder()

        val before = bodyTops()
        val betweenRows = before.getValue("B") - before.getValue("A")
        for (control in listOf(button, switch)) {
            val start = pointInViewport(control)
            duringHeldMove(start, start + Offset(0f, betweenRows), expectDrag = false) {
                val during = bodyTops()
                assertEquals(
                    "$control must not start a reorder preview",
                    betweenRows, during.getValue("B") - during.getValue("A"), 2f,
                )
            }
            assertUnchangedOrder()
        }
        assertEquals(1, compose.runOnIdle { buttonClicks })
        tagged(switch).assertIsOn()
    }

    @Test
    fun pointerCancellationRestoresPreviewWithoutSaving() {
        showAccounts()
        val before = dragAOverB(cancelOnExit = true)

        val after = bodyTops()
        before.forEach { (id, top) ->
            assertEquals("Cancelled row $id should return to its slot", top, after.getValue(id), 2f)
        }
        assertUnchangedOrder()
    }

    @Test
    fun newQuotaWithSameAccountIdsCancelsHeldDragWithoutSaving() {
        showAccounts()
        val from = pointInViewport(bodyTag("A"))
        val to = belowMiddleOfB()
        duringHeldMove(from, to) {
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
            compose.runOnIdle { latestCards = fakeStrings.map { TestAccount(it, if (it == "B") 2 else 0) } }
            settlePreview()
            assertUnchangedOrder()
        }
        assertUnchangedOrder()
    }

    @Test
    fun anotherDownDuringLandingCannotReorderTheCardBehindTheAnimation() {
        showAccounts()
        val first = pointInViewport(bodyTag("A"))
        duringHeldMove(first, belowMiddleOfB(), settleAfter = false) {
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
        }
        compose.mainClock.advanceTimeBy(32L)
        dragStarted.set(false)
        // A still appears near the top but B owns the new top slot. Don't pick B underneath A.
        tagged(ViewportTag).performTouchInput { down(0, first) }
        val hold = 1_200L
        compose.mainClock.advanceTimeBy(hold)
        tagged(ViewportTag).performTouchInput {
            move(delayMillis = hold)
            updatePointerTo(0, first + Offset(0f, with(compose.density) { 255.dp.toPx() }))
            move()
            up(0)
        }
        settlePreview()
        assertFalse(dragStarted.get())
        assertSavedOrder("B", "A", "C")
    }

    @Test
    fun resizingARowCancelsAnExistingPreviewAndDoesNotWrite() {
        showAccounts()
        duringHeldMove(pointInViewport(bodyTag("A")), belowMiddleOfB()) {
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
            compose.runOnIdle { growB = true }
            settlePreview()
            compose.onNodeWithText("Name A").assertDoesNotExist()
            assertUnchangedOrder()
        }
        assertUnchangedOrder()
    }

    private data class TestAccount(val id: String, val quota: Int = 0)
    private var latestCards = fakeStrings.map { TestAccount(it) }

    private fun belowMiddleOfB() = pointInViewport(bodyTag("B")) + Offset(0f, with(compose.density) { 90.dp.toPx() })

    private fun showAccounts(viewportHeight: Dp = 420.dp) {
        compose.setContent {
            val base = LocalContext.current
            // The list resolves applicationContext before it opens its preference file.
            val isolatedContext = remember(base) {
                object : ContextWrapper(base) {
                    override fun getApplicationContext(): Context = this

                    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                        check(name == "account_card_display_order")
                        return prefs
                    }
                }
            }
            MaterialTheme {
                Box(Modifier.fillMaxSize().systemBarsPadding()) {
                    Box(Modifier.fillMaxWidth().height(viewportHeight).testTag(ViewportTag)) {
                        Column(Modifier.fillMaxSize().verticalScroll(scroll, overscrollEffect = null)) {
                            CompositionLocalProvider(
                                LocalContext provides isolatedContext,
                                LocalAccountPageScrollState provides scroll,
                                LocalHapticFeedback provides haptics,
                            ) {
                                AccountDisplayList(
                                    pool = DisplayPool.Codex,
                                    accounts = fakeStrings.map { TestAccount(it) },
                                    id = { it.id },
                                    currentAccounts = { latestCards },
                                    label = { "Name ${it.id}" },
                                ) { account, _ -> TestAccountCard(account.id) }
                            }
                        }
                    }
                }
            }
        }
        // A live drag keeps requesting frames for edge scrolling, so drive the clock manually.
        compose.mainClock.autoAdvance = false
    }

    @Composable
    private fun TestAccountCard(id: String) {
        var checked by remember { mutableStateOf(false) }
        val height = when (id) {
            "A" -> 112.dp
            "B" -> if (growB) 202.dp else 168.dp
            else -> 232.dp
        }
        Surface(Modifier.fillMaxWidth().height(height)) {
            Column(Modifier.padding(horizontal = 12.dp)) {
                Text(
                    "Account $id",
                    Modifier.fillMaxWidth().height(32.dp).testTag(bodyTag(id))
                        .onGloballyPositioned { bodies[id] = it },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { buttonClicks++ }, modifier = Modifier.accountDragAction().testTag(buttonTag(id))) {
                        Text("Action")
                    }
                    Switch(
                        checked = checked,
                        onCheckedChange = { checked = it },
                        modifier = Modifier.accountDragAction().testTag(switchTag(id)),
                    )
                }
            }
        }
    }

    private fun dragAOverB(cancelOnExit: Boolean = false): Map<String, Float> {
        val before = bodyTops()
        val from = pointInViewport(bodyTag("A"))
        val to = belowMiddleOfB()
        duringHeldMove(from, to, cancelOnExit = cancelOnExit) {
            val during = bodyTops()
            val preview = compose.onNodeWithText("Name A").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val host = tagged(ViewportTag).fetchSemanticsNode().boundsInRoot
            assertTrue("The small preview must clear the finger", preview.bottom < host.top + to.y)
            assertTrue("The name must stay on screen", preview.left >= host.left && preview.right <= host.right)
            compose.onNodeWithText("2 / 3").assertIsDisplayed()
            assertEquals("A's slot stays in place", before.getValue("A"), during.getValue("A"), 2f)
            assertEquals("B must stay readable", before.getValue("B"), during.getValue("B"), 2f)
            assertEquals("Uncrossed C should stay put", before.getValue("C"), during.getValue("C"), 2f)
            assertEquals(0, compose.runOnIdle { scroll.value })
            assertNull(savedOrder())
        }
        compose.onNodeWithText("Name A").assertDoesNotExist()
        return before
    }

    private fun duringHeldMove(
        from: Offset,
        to: Offset,
        expectDrag: Boolean = true,
        cancelOnExit: Boolean = false,
        settleAfter: Boolean = true,
        whileDown: () -> Unit,
    ) {
        var holdMillis = 0L
        tagged(ViewportTag).performTouchInput {
            holdMillis = viewConfiguration.longPressTimeoutMillis + 100L
            down(0, from)
        }
        var release = false
        try {
            // Let the long-press timeout elapse and send a stationary timed event before the drag.
            compose.mainClock.advanceTimeBy(holdMillis)
            tagged(ViewportTag).performTouchInput { move(delayMillis = holdMillis) }
            if (expectDrag) compose.waitUntil(timeoutMillis = 3_000L) { dragStarted.get() }
            tagged(ViewportTag).performTouchInput {
                updatePointerTo(0, to)
                move()
            }
            settlePreview()
            whileDown()
            if (!expectDrag) assertFalse("The control must not activate a drag", dragStarted.get())
            release = !cancelOnExit
        } finally {
            tagged(ViewportTag).performTouchInput { if (release) up(0) else cancel() }
            if (settleAfter) settlePreview()
        }
    }

    private fun settlePreview() = compose.mainClock.advanceTimeBy(240L)

    private fun tagged(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)

    private fun pointInViewport(tag: String): Offset = tagged(tag).fetchSemanticsNode().boundsInRoot.center -
        tagged(ViewportTag).fetchSemanticsNode().boundsInRoot.topLeft

    // Read the moving layer's current, unclipped coordinates, not the fixed measuring slot.
    private fun bodyTops() = compose.runOnIdle {
        fakeStrings.associateWith { bodies.getValue(it).localToRoot(Offset.Zero).y }
    }

    private fun assertBodyOrder(vararg ids: String) {
        assertEquals(ids.toList(), bodyTops().entries.sortedBy { it.value }.map { it.key })
    }

    private fun assertUnchangedOrder() {
        assertBodyOrder("A", "B", "C")
        assertNull(savedOrder())
        assertEquals(0, compose.runOnIdle { prefs.writes })
    }

    private fun savedOrder(): String? = compose.runOnIdle { prefs.order }

    private fun assertSavedOrder(vararg ids: String) {
        assertEquals(1, compose.runOnIdle { prefs.writes })
        assertEquals(ids.joinToString("\n") { displayKey(TestSalt, DisplayPool.Codex, it) }, savedOrder())
    }

    private fun bodyTag(id: String) = "account-body-$id"
    private fun buttonTag(id: String) = "account-button-$id"
    private fun switchTag(id: String) = "account-switch-$id"

    // Per-test memory only: let the real list read/write its pool key without opening app data.
    private class DisplayOrderPreferences : SharedPreferences {
        private val poolKey = DisplayPool.Codex.name
        private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()
        var writes = 0
            private set
        var order: String? = null
            private set

        override fun getString(key: String, defValue: String?): String? = when (key) {
            "install_salt" -> TestSalt
            poolKey -> order ?: defValue
            else -> unsupported()
        }

        override fun getAll(): MutableMap<String, *> = mutableMapOf("install_salt" to TestSalt).apply {
            order?.let { put(poolKey, it) }
        }

        override fun contains(key: String): Boolean = getString(key, null) != null
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? = unsupported()
        override fun getInt(key: String, defValue: Int): Int = unsupported()
        override fun getLong(key: String, defValue: Long): Long = unsupported()
        override fun getFloat(key: String, defValue: Float): Float = unsupported()
        override fun getBoolean(key: String, defValue: Boolean): Boolean = unsupported()

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners.add(listener)
        }

        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
            listeners.remove(listener)
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var nextOrder = order

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply {
                check(key == poolKey)
                nextOrder = value
            }

            override fun apply() {
                writes++
                if (nextOrder == order) return
                order = nextOrder
                listeners.toList().forEach { it.onSharedPreferenceChanged(this@DisplayOrderPreferences, poolKey) }
            }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun remove(key: String): SharedPreferences.Editor = putString(key, null)
            override fun clear(): SharedPreferences.Editor = unsupported()
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = unsupported()
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = unsupported()
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = unsupported()
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = unsupported()
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = unsupported()
        }

        private fun unsupported(): Nothing = error("Only synthetic display-order strings are available")
    }

    private companion object {
        const val ViewportTag = "account-drag-viewport"
        const val TestSalt = "account-drag-test-salt"
    }
}
