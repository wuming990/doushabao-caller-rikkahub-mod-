package me.rerere.rikkahub.data.ai.account

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AccountCacheRouteTest {
    private val ids = listOf("a", "b", "c")
    private val route = AccountCacheRoute()
    private fun select(list: List<String> = ids, blocked: Set<String> = emptySet()): Pair<String, CacheAttempt> {
        val attempt = requireNotNull(route.begin())
        val index = requireNotNull(attempt.pick(list) { list[it] !in blocked })
        return list[index] to attempt
    }

    @Test fun offByDefaultAndRestoredOffDoesNotTakeOverOrdinaryRotation() {
        assertNull(route.begin()); route.setEnabled(true); val old = select().second
        route.setEnabled(false); assertNull(route.begin()); route.setEnabled(true)
        old.failed(); assertEquals("a", select().first)
    }

    @Test fun dragOverridesPreviousWinnerEvenWhenTheOldLoginIsHealthy() {
        route.setEnabled(true); val old = select().second
        route.reordered("c\na\nb"); old.failed()
        repeat(4) { assertEquals("c", select().first) }
        route.reordered("b\nc\na"); assertEquals("b", select().first)
    }

    @Test fun sourceLoginOrderCannotReplaceTheSavedListAndUnknownIdsAppend() {
        route.reordered("c\nold\nb\nb\na"); route.setEnabled(true)
        val live = listOf("b", "new", "a", "c")
        for (wanted in listOf("c", "b", "a", "new", "c")) {
            val (actual, call) = select(live); assertEquals(wanted, actual); call.failed()
        }
    }

    @Test fun recoveredEarlierAccountDoesNotStealWorkingAccount() {
        route.setEnabled(true); assertEquals("a", select().first)
        assertEquals("b", select(blocked = setOf("a")).first)
        assertEquals("b", select().first); select().second.failed()
        assertEquals("c", select().first); select().second.failed()
        assertEquals("a", select().first)
    }

    @Test fun twoOldFailuresCannotDoubleAdvanceOrPoisonTheNextLap() {
        route.setEnabled(true); val first = select().second; val other = select().second
        first.failed(); first.failed(); assertEquals("b", select().first)
        select().second.failed(); assertEquals("c", select().first)
        select().second.failed(); assertEquals("a", select().first)
        other.failed(); assertEquals("a", select().first)
    }

    @Test fun comingBackToIdenticalOrderStillInvalidatesTheOldFailure() {
        route.reordered("b\na\nc");route.setEnabled(true); val old = select().second
        route.reordered("c\nb\na"); route.reordered("b\na\nc")
        assertEquals("b", select().first); old.failed(); assertEquals("b", select().first)
    }

    @Test fun reLoginInvalidatesOnlyReportsFromThatLoginAndKeepsManualOrder() {
        route.reordered("b\nc\na");route.setEnabled(true)
        val old = select().second;route.loginReplaced("b");old.failed()
        assertEquals("b",select().first)
        val live = select().second;route.loginReplaced("c");live.failed()
        assertEquals("c",select().first)
    }

    @Test fun oldPreflightCannotReclaimThePointerAfterItsLoginWasReplaced() {
        route.setEnabled(true)
        val old = select().second
        route.loginReplaced("a")
        assertEquals(1, old.pick(ids) { it != 0 })
        old.failed()
        assertEquals("a", select().first)
    }

    @Test fun aSingleRemainingAccountIsNotPermanentlyBlocked() {
        route.setEnabled(true); select().second.failed()
        assertEquals("a", select(blocked = setOf("b", "c")).first)
        assertNull(route.begin()!!.pick(ids) { false }); assertEquals("a", select().first)
    }

    @Test fun orderIsIndependentPerPoolAndSavedMarkersAreOpaque() {
        var persisted = CacheRouteState()
        fun pool() = AccountCacheRoute(persisted, { "opaque-${it.length}" }) { persisted = it }
        val names = listOf("alpha", "beta", "gamma3")
        val own = pool(); own.reordered("opaque-4\nopaque-6\nopaque-5"); own.setEnabled(true)
        val call = own.begin()!!; assertEquals(1, call.pick(names) { true }); call.failed()
        assertEquals(2, pool().begin()!!.pick(names) { true })
        assertFalse(names.any { it in persisted.toString() }); assertNull(route.begin())
    }

    @Test fun dragAndNewActiveAccountSurviveAProcessRestartWithoutLoginOrder() {
        var saved = CacheRouteState()
        fun start() = AccountCacheRoute(saved, { "row-$it" }) { saved = it }
        val first = start();first.setEnabled(true); val call = first.begin()!!
        assertEquals(0,call.pick(ids){true});call.failed()
        assertEquals(1, first.begin()!!.pick(ids){true})
        first.reordered("row-c\nrow-a\nrow-b")
        val afterDrag = start()
        val live = listOf("b","c","a")
        val attempt = afterDrag.begin()!!;assertEquals(1,attempt.pick(live){true})
        attempt.failed();assertEquals(2,start().begin()!!.pick(live){true})
        assertEquals(0,start().begin()!!.pick(ids){true})
    }

    @Test fun noAccountIsInventedForEmptyOrAmbiguousInput() {
        route.setEnabled(true);assertNull(route.begin()!!.pick(emptyList()) { true })
        assertEquals(2, route.begin()!!.pick(listOf("x", "x", "z")) { true })
    }

    @Test fun upstreamFailureAfterPartialOutputMovesOnceWithoutReplay() = runBlocking {
        route.setEnabled(true);val sent = mutableListOf<Int>();val got = mutableListOf<String>()
        val cause = IOException("fixture")
        val error = runCatching { select().second.stream<String> { sent += 1; flow { emit("half"); throw cause } }.collect { got += it } }.exceptionOrNull()
        assertSame(cause, error);assertEquals(listOf(1),sent);assertEquals(listOf("half"),got)
        assertEquals("b", select().first)
    }

    @Test fun stoppingOrAnOutputConsumerFailureIsNotAnAccountFailure() = runBlocking {
        route.setEnabled(true)
        val stopped = CancellationException("stop")
        assertSame(stopped, runCatching { select().second.stream<String> { flow { throw stopped } }.collect() }.exceptionOrNull())
        val local = IOException("local view")
        assertSame(local, runCatching { select().second.stream { flowOf(1) }.collect { throw local } }.exceptionOrNull())
        assertEquals("a", select().first)
    }

    @Test fun failedWholeReplyAdvancesAndCancellationDoesNot() = runBlocking {
        route.setEnabled(true);val stopped = CancellationException("stop")
        assertSame(stopped, runCatching { select().second.execute<Unit> { throw stopped } }.exceptionOrNull())
        assertEquals("a",select().first)
        val failure = IOException("service")
        assertSame(failure, runCatching { select().second.execute<Unit> { throw failure } }.exceptionOrNull())
        assertEquals("b",select().first)
    }
}
