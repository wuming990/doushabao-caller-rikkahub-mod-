package me.rerere.rikkahub.phoneuse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.tools.local.buildPhoneUseTool
import org.junit.Assert.*
import org.junit.Test

class PhoneWatchTest {
    private val full = WindowCandidate(101, 1080, 2400, 0, 0, 1080, 2400)

    @Test fun `android 14 single full size window keeps grid`() {
        assertTrue(full.canCapture(34, 101, true))
    }
    @Test fun `old phone needs hidden full screen capture`() {
        assertFalse(full.canCapture(33, 101, true))
    }
    @Test fun `if no caption leave original full screen route`() {
        assertFalse(full.canCapture(36, 101, false))
    }
    @Test fun `never use another targets window`() {
        assertFalse(full.canCapture(35, 102, true))
    }
    @Test fun `missing active window cannot be guessed`() {
        assertFalse(full.canCapture(35, null, true))
    }
    @Test fun `missing window id cannot be sent to system`() {
        assertFalse(full.copy(id = -1).canCapture(34, -1, true))
    }
    @Test fun `keyboard needs whole display`() {
        assertFalse(full.copy(obstructed = true).canCapture(34, 101, true))
    }
    @Test fun `split screen is not stretched`() {
        assertFalse(full.copy(bottom = 1100).canCapture(34, 101, true))
    }
    @Test fun `offset from status bar cannot be ignored`() {
        assertFalse(full.copy(top = 80).canCapture(34, 101, true))
    }
    @Test fun `shifted landscape window is not centered by guesswork`() {
        assertFalse(full.copy(left = -100, right = 980).canCapture(34, 101, true))
    }
    @Test fun `placeholder size never passes for a screenshot`() {
        assertFalse(full.copy(width = 0, right = 0).canCapture(34, 101, true))
    }
    @Test fun `bitmap with inset triggers fallback not a rescaled tap`() {
        assertFalse(full.accepts(1080, 2330, full))
    }
    @Test fun `changed window not even when same size`() {
        assertFalse(full.accepts(1080, 2400, full.copy(id = 102)))
    }
    @Test fun `rotation discards old bitmap`() {
        assertFalse(full.accepts(2400, 1080, full))
    }
    @Test fun `popup appearing after capture rejects incomplete picture`() {
        assertFalse(full.accepts(1080, 2400, null))
    }
    @Test fun `same stable bitmap is accepted`() {
        assertTrue(full.accepts(1080, 2400, full))
    }
    @Test fun `hidden when there is no active turn`() {
        assertEquals(WatchLayer.HIDDEN, WatchBarrier().layer(false))
    }
    @Test fun `read only layer persists while controls yield`() = runTest {
        val b = WatchBarrier()
        val history = mutableListOf<WatchLayer>()
        b.yielding(false, { history.add(b.layer(true)) }) {
            assertEquals(WatchLayer.CAPTION, b.layer(true))
        }
        assertEquals(listOf(WatchLayer.CAPTION, WatchLayer.WITH_BUTTONS), history)
    }
    @Test fun `full screenshot masks new text until frame is returned`() = runTest {
        val b = WatchBarrier()
        b.yielding(true, {}) {
            assertEquals(WatchLayer.HIDDEN, b.layer(false))
            assertEquals(WatchLayer.HIDDEN, b.layer(true))
        }
        assertEquals(WatchLayer.WITH_BUTTONS, b.layer(true))
    }
    @Test fun `cancellation is rethrown and caption is restored`() = runTest {
        val b = WatchBarrier()
        val result = runCatching { b.yielding(true, {}) { throw CancellationException("stop") } }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertEquals(WatchLayer.WITH_BUTTONS, b.layer(true))
    }
    @Test fun `screenshot failure does not bring back dismissed window`() = runTest {
        val b = WatchBarrier()
        var active = true
        var shown = b.layer(true)
        val result = runCatching {
            b.yielding(true, { shown = b.layer(active) }) { active = false; error("camera") }
        }
        assertEquals("camera", result.exceptionOrNull()?.message)
        assertEquals(WatchLayer.HIDDEN, shown)
    }
    @Test fun `overlapping yields cannot prematurely restore buttons`() = runTest {
        val b = WatchBarrier()
        b.yielding(false, {}) {
            b.yielding(true, {}) { assertEquals(WatchLayer.HIDDEN, b.layer(true)) }
            assertEquals(WatchLayer.CAPTION, b.layer(true))
        }
    }
    @Test fun `updates during hidden state do not reattach old content`() = runTest {
        val b = WatchBarrier()
        var text = "old"
        var shown = "old"
        b.yielding(true, { shown = if (b.layer(true) == WatchLayer.HIDDEN) "" else text }) {
            text = "new"
            assertEquals("", shown)
        }
        assertEquals("new", shown)
    }
    @Test fun `control collision includes top left corner`() {
        assertTrue(TouchRect(12, 20, 90, 150).covers(12f,20f))
    }
    @Test fun `control collision includes edge rounding margin`() {
        assertTrue(TouchRect(12, 20, 90, 150).covers(89.9f,149.7f))
    }
    @Test fun `actions away from controls do not blink them`() {
        assertFalse(TouchRect(12, 20, 90, 150).covers(110f,125f))
    }

    private class Device : PhoneController, GestureGate {
        var window = 7
        var label = "button"
        var pkg = "com.example"
        var afterYield: () -> Unit = {}
        var overlay = false
        var beyondList = false
        var extraLeft = 0
        var secondWindow = false
        var sent = 0
        override fun visiblePackages() = setOf(pkg)
        override suspend fun captureScreen() = PhoneScreen(pkg, "Demo", setOf(pkg), 100, 200, false,
            listOf(PhoneElement(0, "Button", label, "btn", 0, 0, 100, 200, true, false, true, null, false, window)) +
                if (!overlay) emptyList() else listOf(PhoneElement(1, "Button", "alert", "new", 0, 0, 100, 200,
                    true, false, false, null, false, window)), beyondList, window).also {
            if (beyondList) it.extraTouches = listOf(ExtraTouch(if (secondWindow) 12 else window, 42, extraLeft, 0, 100, 200, true))
        }
        override suspend fun screenshot(maxSide: Int) = byteArrayOf(1)
        override suspend fun setText(elementIndex: Int?, text: String) = true
        override suspend fun pressKey(key: PhoneKey) = true
        override fun listApps() = emptyList<PhoneApp>()
        override fun openApp(packageName: String) = false
        override suspend fun gesture(fromX: Float, fromY: Float, toX: Float, toY: Float, durationMs: Long): Boolean {
            sent++
            return true
        }
        override suspend fun withGestureSpace(x: Float, y: Float, send: suspend () -> Boolean): Boolean {
            afterYield()
            return send()
        }
    }
    private val manager = PhoneUseManager()
    private val device = Device().also(manager::attach)
    private var allowed = true
    private val tool = buildPhoneUseTool("self", manager, { "picture" }, { allowed }, { true }, { false })
    private suspend fun send(json: String) = tool.execute(Json.parseToJsonElement(json))
    private val tap = """{"action":"tap","x":500,"y":500}"""
    private suspend fun verifyMoved(command: String, change: () -> Unit) {
        device.afterYield = change
        assertTrue(runCatching { send(command) }.isFailure)
        assertEquals(0, device.sent)
        assertFalse(manager.acting.value)
    }
    @Test fun `button wait followed by window replacement cannot tap`() = runTest {
        verifyMoved(tap) { device.window++ }
    }
    @Test fun `cannot press on old coordinates after a new target appears`() = runTest {
        verifyMoved(tap) { device.label = "different" }
    }
    @Test fun `button wait followed by app replacement cannot scroll`() = runTest {
        verifyMoved("""{"action":"scroll","direction":"down"}""") { device.pkg = "new.app" }
    }
    @Test fun `button wait followed by revoked ability cannot swipe`() = runTest {
        verifyMoved("""{"action":"swipe","x":500,"y":550,"to_x":500,"to_y":50}""") { allowed = false }
    }
    @Test fun `native fallback must not touch renamed button after yield`() = runTest {
        verifyMoved("""{"action":"tap","target":"button"}""") { device.label = "new" }
    }
    @Test fun `batch cannot touch after service replacement`() = runTest {
        device.afterYield = { manager.attach(device) }
        send("""{"action":"batch","steps":[{"action":"tap","target":"button"}]}""")
        assertEquals(0, device.sent)
    }
    @Test fun `stable gesture sends exactly one action after window yields`() = runTest {
        send(tap)
        assertEquals(1, device.sent)
        assertFalse(manager.acting.value)
    }
    @Test fun `buttons still belong to original pressed turn across stream updates`() {
        val job = kotlinx.coroutines.Job()
        val owner = WatchOwner(kotlin.uuid.Uuid.random(), kotlin.uuid.Uuid.random(), job)
        var stopped = ""
        owner.invokeIfCurrent(owner.copy()) { stopped = "first" }
        owner.invokeIfCurrent(owner.copy(job = kotlinx.coroutines.Job())) { stopped = "next" }
        assertEquals("first", stopped)
    }
    @Test fun `removed buttons do not expand a different chat`() {
        val owner = WatchOwner(kotlin.uuid.Uuid.random(), kotlin.uuid.Uuid.random(), kotlinx.coroutines.Job())
        owner.invokeIfCurrent(null) { fail("button no longer attached") }
        owner.invokeIfCurrent(owner.copy(chat = kotlin.uuid.Uuid.random())) { fail("different chat") }
        owner.invokeIfCurrent(owner.copy(reply = kotlin.uuid.Uuid.random())) { fail("different reply") }
    }

    @Test fun `overlapping new button prevents native fallback from hitting it`() = runTest {
        verifyMoved("""{"action":"tap","target":"button"}""") { device.overlay = true }
    }
    @Test fun `new button over the original scroll region cancels the swipe`() = runTest {
        verifyMoved("""{"action":"scroll","element":0,"direction":"down"}""") { device.overlay = true }
    }
    @Test fun `same index cannot authorize a swipe over a new overlay`() = runTest {
        verifyMoved("""{"action":"swipe","element":0,"to_x":500,"to_y":0}""") { device.overlay = true }
    }

    @Test fun `actual phone lock records current coroutine only while in flight`() = runTest {
        val me = coroutineContext[kotlinx.coroutines.Job]
        var captured: kotlinx.coroutines.Job? = null
        device.afterYield = { captured = manager.operatorJob.value }
        send(tap)
        assertSame(me, captured)
        assertNull(manager.operatorJob.value)
    }
    @Test fun `lock owner clears after cancellation`() = runTest {
        device.afterYield = { throw CancellationException("stop") }
        assertTrue(runCatching { send(tap) }.exceptionOrNull() is CancellationException)
        assertNull(manager.operatorJob.value)
        assertEquals(0, device.sent)
    }

    @Test fun `new covering view beyond model list cannot receive the previous tap`() = runTest {
        device.beyondList = true
        device.extraLeft = 78
        verifyMoved(tap) { device.extraLeft = 0 }
    }
    @Test fun `element fallback detects extra covering control when both snapshots are partial`() = runTest {
        device.beyondList = true
        device.extraLeft = 78
        verifyMoved("""{"action":"tap","element":0}""") { device.extraLeft = 0 }
    }
    @Test fun `incomplete page still supports coordinates on stable visual targets`() = runTest {
        device.beyondList = true
        send(tap)
        assertEquals(1, device.sent)
    }
    @Test fun `unrelated changes beyond model list do not block a tap`() = runTest {
        device.beyondList = true
        device.extraLeft = 75
        device.afterYield = { device.extraLeft = 80 }
        send(tap)
        assertEquals(1, device.sent)
    }
    @Test fun `extra hit information stays local and out of tool results`() = runTest {
        device.beyondList = true
        val normal = send("""{"action":"observe"}""").toString()
        device.extraLeft = 78
        assertEquals(normal, send("""{"action":"observe"}""").toString())
        assertFalse(normal.contains("ExtraTouch"))
    }

    @Test fun `split screen second window added overlay beyond available list blocks gesture`() = runTest {
        device.beyondList = true
        device.secondWindow = true
        device.extraLeft = 76
        verifyMoved(tap) { device.extraLeft = 0 }
    }
}
