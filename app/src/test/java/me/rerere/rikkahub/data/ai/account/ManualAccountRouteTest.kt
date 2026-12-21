package me.rerere.rikkahub.data.ai.account

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.gemini.*
import me.rerere.rikkahub.data.grok.*
import me.rerere.rikkahub.ui.pages.setting.components.*
import org.junit.Assert.*
import org.junit.Test

class ManualAccountRouteTest {
    private val ids = listOf("a", "b", "c")
    private var saved = CacheRouteState(enabled = true)
    private fun restore() = AccountCacheRoute(saved, { "opaque-$it" }) { saved = it }
    private val route = restore()
    private fun start(id: String) = route.selectStart(id, ids) { true }
    private fun pick(pool: AccountCacheRoute = route, blocked: String = ""): String {
        val attempt = pool.begin()!!
        return ids[attempt.pick(ids) { ids[it] != blocked }!!]
    }

    @Test fun manualStartKeepsCardOrderAndLastUsedUntilARealSelection() {
        route.reordered("opaque-c\nopaque-a\nopaque-b")
        assertEquals("c", pick()); assertTrue(start("b"))
        val pos = route.position.value
        assertEquals("opaque-c", pos.current); assertEquals("opaque-b", pos.pending)
        assertEquals("opaque-c\nopaque-a\nopaque-b", pos.order)
        repeat(3) { assertEquals("b",pick()) }; assertNull(route.position.value.pending)
        assertEquals("opaque-b",route.position.value.current)
        val fail = route.begin()!!; fail.pick(ids) { true }; fail.failed()
        assertTrue(route.position.value.advance); assertEquals("c",pick())
    }

    @Test fun oldFailuresAndReacquisitionDoNotConsumeOrAdvanceManualChoice() {
        val old = route.begin()!!; old.pick(ids) { true }
        assertTrue(start("c")); old.failed(); old.pick(ids) { it != 0 }; old.failed()
        assertEquals("opaque-c", saved.pending); assertEquals("c", pick()); old.failed()
        assertEquals("c",pick())
    }

    @Test fun canSwitchBackBeforeNextRequestAndStaleFailureCannotPushItAway() {
        val old = route.begin()!!; old.pick(ids) { true };start("b");start("a");old.failed()
        assertEquals("a", pick()); assertNull(saved.pending)
    }

    @Test fun blockedChosenAccountAdvancesOnceAndWraps() {
        start("b"); assertEquals("c", pick(blocked="b")); assertEquals("c",pick())
        val failed = route.begin()!!; failed.pick(ids){true};failed.failed()
        assertEquals("a",pick()); failed.failed();assertEquals("a",pick())
    }

    @Test fun catalogPreviewAndNoAvailableAccountsDoNotConsumeChoice() {
        start("c");val pending = saved
        val preview = route.begin(preview=true)!!;preview.pick(ids) { it==0 };preview.failed()
        assertNull(route.begin()!!.pick(ids){false});assertEquals(pending,saved)
        assertEquals("c",pick())
    }

    @Test fun manualChoiceSurvivesRestartAsOpaqueKeyOnly() {
        val raw = listOf("private-1", "private-2")
        fun boot() = AccountCacheRoute(saved, { displayKey("fixture",DisplayPool.Codex,it) }) { saved = it }
        assertTrue(boot().selectStart(raw[1],raw){true});assertFalse(saved.toString().contains("private-"))
        assertEquals(1,boot().begin()!!.pick(raw){true});assertNull(saved.pending)
        assertEquals(1,boot().begin()!!.pick(raw){true})
    }

    @Test fun noBlindWritesForDisabledRemovedOrAmbiguousRows() {
        start("b");val before=saved
        assertFalse(route.selectStart("c",ids){it!=2}); assertFalse(start("gone"))
        assertFalse(route.selectStart("x", listOf("x","x")){true})
        val broken = AccountCacheRoute(saved,{"one"}){saved=it}
        assertFalse(broken.selectStart("b",ids){true});assertEquals(before,saved)
    }

    @Test fun reorderAndSwitchOffResetManualStart() {
        start("b");route.reordered("opaque-c\nopaque-a\nopaque-b");assertNull(saved.pending)
        assertEquals("c",pick());start("a");route.setEnabled(false)
        assertFalse(start("a"));assertNull(saved.current);assertNull(saved.pending);assertNull(route.begin())
        route.setEnabled(true);assertEquals("c",pick())
    }

    @Test fun removedManualTargetStillAdvancesWithoutChangingTheUnsortedList() {
        assertTrue(start("b")); assertEquals("",saved.order)
        val restarted = restore(); restarted.loginReplaced("b")
        val remaining = listOf("a","c")
        assertEquals(1, restarted.begin()!!.pick(remaining){true})
        assertNull(saved.pending); assertNull(saved.beforePending)
    }

    @Test fun appendedOrRemovedTargetFollowsVisibleOrderNotTheOriginalLoginOrder() {
        route.reordered("opaque-c\nopaque-b"); start("b")
        assertEquals("opaque-b", saved.pending)
        assertEquals(0,restore().begin(preview=true)!!.pick(listOf("a","c")){true})
        assertEquals(0,route.begin()!!.pick(listOf("a","c")){true})
        start("a"); assertEquals(1,route.begin()!!.pick(listOf("b","c")){true})
    }

    @Test fun aNewStartOverridesPendingAdvanceWithoutRepeatingTheLastCall() {
        val attempt = route.begin()!!;attempt.pick(ids){true};attempt.failed();start("c")
        assertEquals("c",pick());assertFalse(saved.advance)
    }

    @Test fun actualGoogleSelectionSkipsDisabledAndExpiredQuotaAndKeepsNext() = runBlocking {
        val rows = ids.map { GeminiAccount(it,it,projectId=it,accessToken="x",refreshToken="x",expiresAt=Long.MAX_VALUE) }
        val quota = GeminiUsageSnapshot(groups = listOf(GeminiQuotaGroup(buckets = listOf(
            GeminiQuotaBucket(bucketId="gemini_5h",remainingFraction=0.0,resetsAt=Long.MAX_VALUE)))))
        val limited = listOf(rows[0],rows[1].copy(usage=quota),rows[2])
        start("b")
        assertEquals("c", route.begin()!!.selectGemini(limited,"gemini-flash"){it}.id)
        assertEquals("c",route.begin()!!.selectGemini(rows,"gemini-flash"){it}.id)
        start("c");assertEquals("a",route.begin()!!.selectGemini(rows.map { if(it.id=="c") it.copy(enabled=false) else it },"gemini-flash"){it}.id)
    }

    @Test fun removedAfterBeingUsedAndFailingDoesNotResetToTheFirstAccount() {
        start("b"); val call = route.begin()!!; assertEquals(1,call.pick(ids){true})
        call.failed(); route.loginReplaced("b")
        assertEquals(1,restore().begin()!!.pick(listOf("a","c")){true})
    }

    @Test fun interruptedRefreshNeverShowsAnUnissuedLoginAsActive() = runBlocking {
        val rows=ids.map {GrokAccount(it,name=it,accessToken="x",refreshToken="x",expiresAt=Long.MAX_VALUE)}
        assertEquals("a",route.begin()!!.selectGrok(rows){it}.id)
        start("b"); val stop = kotlinx.coroutines.CancellationException("stop")
        assertSame(stop,runCatching { route.begin()!!.selectGrok(rows){ throw stop } }.exceptionOrNull())
        assertEquals("opaque-a",restore().position.value.current)
        assertEquals("opaque-b",restore().position.value.pending)
        assertEquals("b", restore().begin()!!.selectGrok(rows){it}.id)
    }

    @Test fun lateRefreshDoesNotOverwriteAManualSwitch() {
        assertEquals("a",pick()); start("b")
        val late = route.begin()!!; assertEquals(1,late.prepare(ids){true})
        assertEquals("opaque-a",saved.current); start("c");late.acquired();late.failed()
        assertEquals("opaque-c",saved.pending);assertEquals("c",pick())
    }

    @Test fun replacingOnlyPreviousLoginDoesNotInvalidateThePreparingTarget() {
        pick();start("b");val b=route.begin()!!; assertEquals(1,b.prepare(ids){true})
        route.loginReplaced("a");b.acquired(); assertEquals("opaque-b",saved.current)
        b.failed();assertEquals("c",pick(restore()))
    }

    @Test fun retiredPreparedLoginCannotOverrideItsReplacementByPickingAgain() {
        pick();start("b");val b=route.begin()!!;b.prepare(ids){true};route.loginReplaced("b")
        b.acquired();b.pick(ids){it==2};b.failed();assertEquals("opaque-b",saved.pending)
        assertEquals("b",pick())
    }

    @Test fun errorOnNowDisabledAccountDoesNotEraseAReadyDifferentAccount() {
        val a=route.begin()!!;a.pick(ids){true};val b=route.begin()!!;b.prepare(ids){it!=0}
        a.failed(); b.acquired(); assertEquals("opaque-b",saved.current);assertFalse(saved.advance)
        b.failed();assertEquals("c",pick(restore()))
    }

    @Test fun simultaneousOldFailureAndNewRefreshFailureSkipBoth() {
        val a=route.begin()!!;a.pick(ids){true};val b=route.begin()!!;b.prepare(ids){it!=0}
        a.failed();b.failed();assertEquals("c",pick(restore()))
    }

    @Test fun lateSameLoginRefreshDoesNotUndoAdvance() {
        val a=route.begin()!!;a.pick(ids){true};val other=route.begin()!!;other.prepare(ids){true}
        a.failed();other.acquired();assertTrue(saved.advance);assertEquals("b",pick())
    }

    @Test fun continuousDeletionAcrossRestartUsesFirstSurvivingFollowingCard() {
        val four=ids+"d"
        for (sent in listOf(false,true)) {
            val manual=restore();manual.selectStart("b",four){true}
            if (sent) { val b=manual.begin()!!;b.pick(four){true};b.failed() }
            manual.loginReplaced("b");manual.loginReplaced("c")
            val live=listOf("a","d")
            assertEquals(1,restore().begin()!!.pick(live){true});assertEquals("opaque-d",saved.current)
        }
    }

    @Test fun removedAtEndWrapsToFirstSurvivingCard() {
        val four=ids+"d";route.selectStart("d",four){true};route.loginReplaced("d");route.loginReplaced("a")
        assertEquals(0,restore().begin()!!.pick(listOf("b","c")){true})
    }

    @Test fun restoredSortedAccountPrecedesAnUnsortedTargetAndIsNotAnAppend() {
        for (sent in listOf(false,true)) for (append in listOf(false,true)) {
            var state = CacheRouteState(enabled = true, order = "b\na")
            fun boot() = AccountCacheRoute(state) { state=it }
            val pool=boot();val initial=listOf("b","c")
            pool.selectStart("c",initial){true}
            if (sent) { val c=pool.begin()!!;assertEquals(1,c.pick(initial){true});c.failed() }
            pool.loginReplaced("a");pool.loginReplaced("c")
            val restored=if (append) listOf("a","b","d") else listOf("a","b")
            val actual=boot().begin()!!.pick(restored){true}!!
            assertEquals(if (append) "d" else "b",restored[actual])
        }
    }

    @Test fun removingDirectSuccessorCannotInvalidateAnActiveFailure() {
        val a=route.begin()!!;a.pick(ids){true};route.loginReplaced("b")
        val live=listOf("a","c");assertEquals(0,route.begin()!!.pick(live){true})
        a.failed();assertEquals(1,restore().begin()!!.pick(live){true})
    }

    @Test fun changingNeighborMetadataDoesNotInvalidateTheSameActiveLogin() {
        val inFlight = route.begin()!!;inFlight.pick(ids){true}
        route.loginReplaced("c")
        assertEquals(0, route.begin()!!.pick(listOf("a","b")){true})
        inFlight.failed()
        assertEquals(1,restore().begin()!!.pick(listOf("a","b")){true})
    }

    @Test fun appendedRowsAfterRemovedTargetComeBeforeWrappingWithAndWithoutSavedOrder() {
        var checked = 0
        for (sorted in listOf(false,true)) for (sent in listOf(false,true)) for (size in 2..9) {
            val live = List(size) { "row-$it" }
            val shown = if (sorted) listOf(live.last()) + live.dropLast(1) else live
            for (at in live.indices) for (drop in 1..(size-at)) for (add in listOf(false,true)) {
                if (drop==size && !add) continue
                var persisted = CacheRouteState(enabled = true)
                fun boot() = AccountCacheRoute(persisted) { persisted=it }
                val pool = boot()
                if (sorted) pool.reordered(shown.joinToString("\n"))
                assertTrue(pool.selectStart(shown[at], live){true})
                if (sent) {
                    val call = pool.begin()!!
                    assertEquals(shown[at],live[call.pick(live){true}!!]);call.failed()
                }
                val survivors = live.toMutableList(); val expected = shown.toMutableList()
                if (add) { survivors.add("new"); expected.add("new") }
                repeat(drop) { val removed = expected.removeAt(at);survivors.remove(removed);pool.loginReplaced(removed) }
                val actual = boot().begin()!!.pick(survivors){true}!!
                assertEquals("$shown drop $at / $drop append=$add sent=$sent",expected[at%expected.size],survivors[actual])
                checked++
            }
        }
        assertEquals(1280, checked)
    }

    @Test fun removedAppendedLastAndPreviousRowsWrapOrChooseNewAfterRestart() {
        for (sent in listOf(false, true)) for (add in listOf(false, true)) {
            var state = CacheRouteState(enabled = true, order = "b\na")
            fun boot() = AccountCacheRoute(state) { state = it }
            val pool = boot(); val five = listOf("a", "b", "c", "d", "e")
            pool.selectStart("e",five){true}
            if (sent) { val e = pool.begin()!!;e.pick(five){true};e.failed() }
            pool.loginReplaced("e");pool.loginReplaced("d")
            val live = if (add) ids + "f" else ids
            assertEquals(if (add) "f" else "b", live[boot().begin()!!.pick(live){true}!!])
        }
    }

    @Test fun legacyCurrentWithoutNeighborHintsUsesItsOriginalSlotOrWraps() {
        for ((gone, expected) in listOf("a" to "c", "outside" to "b")) {
            val old = CacheRouteState(enabled=true, order="b\na", current=gone, advance=true)
            val live = listOf("c","b")
            assertEquals(expected, live[AccountCacheRoute(old).begin()!!.pick(live){true}!!])
        }
    }

    @Test fun unsortedBoundaryCannotRestoreTheOrderOrStoreAccountNames() {
        val accounts = listOf("private-z","private-b","private-d","private-e","private-last")
        val keys = mapOf("private-z" to "03", "private-b" to "02", "private-d" to "01", "private-e" to "04", "private-last" to "05")
        val pool = AccountCacheRoute(CacheRouteState(enabled=true,order="03"), { keys.getValue(it) }) {saved=it}
        pool.selectStart("private-e",accounts){true}
        assertEquals("03",saved.order); assertFalse(saved.toString().contains("private-"))
        assertEquals("01\n02",saved.beforePending)
        assertEquals(3,pool.begin()!!.pick(accounts){true});assertNull(saved.beforePending)
        pool.setEnabled(false);assertNull(saved.beforeCurrent);assertNull(saved.beforePending)
    }

    @Test fun simultaneousRemovalBeforeAndAfterTargetOnMixedCardsKeepsTheBoundary() {
        val original = listOf("a","b","c","d","e","f","g")
        var state = CacheRouteState(enabled=true,order="b\na")
        val pool=AccountCacheRoute(state){state=it};pool.selectStart("e",original){true}
        listOf("f","e","a","d").forEach(pool::loginReplaced)
        val live=listOf("b","c","g","new")
        assertEquals(2,AccountCacheRoute(state).begin()!!.pick(live){true})
    }

    @Test fun reLoginAppendedToTheEndUsesActualVisibleBoundaryBeforeAndAfterSending() {
        for (sent in listOf(false,true)) {
            val pool=restore();pool.selectStart("c",ids){true}
            if (sent) {val job=pool.begin()!!;job.pick(ids){true};job.failed()}
            val moved=listOf("b","c","a");pool.loginReplaced("a");pool.rowsChanged(ids,moved)
            val now=listOf("b","a");pool.loginReplaced("c");pool.rowsChanged(moved,now)
            assertEquals(1,restore().begin()!!.pick(now){true})
            saved=CacheRouteState(enabled=true)
        }
    }

    @Test fun movingAnotherLoginDuringRefreshCannotRestoreItsOldSlot() {
        val check=route.begin()!!;check.prepare(ids){it==2}
        val moved=listOf("b","c","a");route.loginReplaced("a");route.rowsChanged(ids,moved)
        check.acquired();check.failed();val live=listOf("b","a")
        assertEquals(1,restore().begin()!!.pick(live){true})
    }

    @Test fun loginOrderChangesNeverReplaceDragOrConsumeTheManualChoice() {
        route.reordered("opaque-c\nopaque-b\nopaque-a");start("b")
        route.rowsChanged(ids,listOf("b","c","a"))
        assertEquals("opaque-c\nopaque-b\nopaque-a", saved.order);assertEquals("opaque-b",saved.pending)
        assertNull(saved.current);assertEquals("b",pick());route.setEnabled(false)
        val off=saved;route.rowsChanged(ids,listOf("a"));assertEquals(off,saved)
    }

    @Test fun oldCursorWithoutHintsCanLearnPositionOnFirstRemoval() {
        saved=CacheRouteState(enabled=true,current="opaque-b",advance=true)
        val pool=restore();pool.rowsChanged(ids,listOf("a","c"))
        assertEquals(1,restore().begin()!!.pick(listOf("a","c")){true})
    }

    @Test fun removingTheStartBeforeSuccessorMovesDoesNotPinTheMovedSuccessor() {
        for(sent in listOf(false,true)) for(removeFirst in listOf(false,true)) {
            var state=CacheRouteState(enabled=true)
            fun boot()=AccountCacheRoute(state) { state=it }
            val pool=boot(); val four=ids+"d";val target=if(removeFirst) "a" else "b"
            pool.selectStart(target,four){true}
            if(sent){val request=pool.begin()!!;request.prepare(four){true};request.acquired();request.failed()}
            val before=if(removeFirst) listOf("a","c","d") else four
            if(removeFirst){pool.loginReplaced("b");pool.rowsChanged(four,before)}
            val without=before-target;pool.loginReplaced(target);pool.rowsChanged(before,without)
            val latest=without-"c"+"c"
            pool.loginReplaced("c");pool.rowsChanged(without,latest)
            assertEquals("d",latest[boot().begin()!!.pick(latest){true}!!])
        }
    }

    @Test fun movingPreviouslyPassedRowAfterRemovalMakesItEligibleAtTheTail() {
        for (beforeUpdate in listOf(true,false)) {
            saved=CacheRouteState(enabled=true);val pool=restore();pool.selectStart("c",ids){true}
            val remaining=listOf("a","b");pool.loginReplaced("c");pool.rowsChanged(ids,remaining)
            val next=remaining.reversed()
            if (beforeUpdate) pool.loginReplaced("a")
            pool.rowsChanged(remaining,next)
            if (!beforeUpdate) pool.loginReplaced("a")
            assertEquals(1,restore().begin()!!.pick(next){true})
        }
    }

    @Test fun replacingCredentialsInPlaceDoesNotTurnAPreviousRowIntoANewTail() {
        for (issued in listOf(false,true)) for (after in listOf(false,true)) {
            saved=CacheRouteState(enabled=true);val pool=restore()
            val four=ids+"d"; val remaining=listOf("a","b","d")
            pool.selectStart("c",four){true}
            if(issued){ val attempt=pool.begin()!!;attempt.prepare(four){true};attempt.acquired();attempt.failed() }
            pool.loginReplaced("c");pool.rowsChanged(four,remaining)
            if (!after) pool.credentialsReplacedInPlace("a")
            pool.rowsChanged(remaining,remaining)
            if (after) pool.credentialsReplacedInPlace("a")
            assertEquals(2,restore().begin()!!.pick(remaining){true})
        }
    }

    @Test fun reinsertedLastLoginAndInPlaceRefreshHaveDifferentEffectsAfterRemovingTheTarget() {
        for (reinserted in listOf(false,true)) {
            saved=CacheRouteState(enabled=true);val pool=restore();pool.selectStart("c",ids){true}
            val remaining=listOf("a","b");pool.loginReplaced("c");pool.rowsChanged(ids,remaining)
            if (reinserted) pool.loginReplaced("b") else pool.credentialsReplacedInPlace("b")
            pool.rowsChanged(remaining,remaining)
            assertEquals(if (reinserted) 1 else 0,restore().begin()!!.pick(remaining){true})
        }
    }

    @Test fun removalsAndRenewsAroundMissingChoiceKeepRealBoundaryWithoutLoginSignals() {
        for (add in listOf(false,true)) {
            saved=CacheRouteState(enabled=true);val pool=restore();val four=ids+"d"
            pool.selectStart("c",four){true};val first=listOf("a","b","d");pool.rowsChanged(four,first)
            val reordered=listOf("b","d","a");pool.rowsChanged(first,reordered)
            val live=if(add) listOf("b","a","e") else listOf("b","a")
            pool.rowsChanged(reordered,live)
            assertEquals(1,restore().begin()!!.pick(live){true})
        }
    }

    @Test fun issuedOldAccountCannotRebindButUnissuedLivePreflightCan() {
        val first=route.begin()!!;first.prepareLive(ids){true};first.acquired()
        val second=route.begin()!!;second.prepareLive(ids){true}
        route.credentialsReplacedInPlace("a");first.failed()
        assertFalse(saved.advance)
        second.prepareLive(ids){true};second.acquired();second.failed()
        assertEquals("b",pick());first.failed();assertEquals("b",pick())
    }

    @Test fun confirmedReacquisitionCannotTakeOverANewerManualChoice() {
        start("b");val old=route.begin()!!;old.prepareLive(ids){true}
        route.credentialsReplacedInPlace("b");start("c")
        old.prepareLive(ids){true};old.acquired();old.failed()
        assertEquals("opaque-c",saved.pending);assertEquals("c",pick())
    }

    @Test fun concurrentSameChoiceFailureStillAdvancesExactlyOnce() {
        start("b");val first = route.begin()!!;val second = route.begin()!!
        first.prepare(ids){true};second.prepare(ids){true};first.acquired();second.acquired()
        second.failed();assertEquals("c",pick());first.failed();assertEquals("c",pick())
    }

    @Test fun disabledManualTargetAndRemovedTargetUseTheSameStatusForHeadingAndCard() {
        pick();start("b")
        val keys=ids.map { "opaque-$it" }
        val at = saved.marks(keys) { true }
        assertEquals(0,at.current); assertEquals(1,at.pending); assertTrue(at.switching)
        val off = saved.marks(keys) { it != 1 }
        assertEquals(0,off.current);assertNull(off.pending);assertTrue(off.switching)
        assertEquals(off,saved.marks(listOf(keys[0], keys[2])){true})
        assertEquals("c",pick(blocked="b"));assertEquals(2,saved.marks(keys){true}.current)
        assertFalse(saved.marks(keys){true}.switching)
    }

    @Test fun grokUsesSelectedAndFailedRefreshDoesNotConsumeTwoPositions() = runBlocking {
        val rows=ids.map {GrokAccount(it,name=it,accessToken="x",refreshToken="x",expiresAt=Long.MAX_VALUE)}
        start("b");val visited=mutableListOf<String>()
        val live=route.begin()!!.selectGrok(rows){ visited+=it.id; if (it.id=="b") error("fixture") else it }
        assertEquals(listOf("b","c"),visited);assertEquals("c",live.id);assertEquals("opaque-c",saved.current)
    }

    @Test fun disabledOrDisappearedCurrentIsNotDisplayedAndEqualNamesAreDistinct() {
        pick();val pos=route.position.value
        assertEquals(0, pos.currentRow(listOf("opaque-a","opaque-b")){true})
        assertNull(pos.currentRow(listOf("opaque-a","opaque-b")){it!=0})
        assertNull(pos.currentRow(listOf("opaque-b")){true});assertNull(pos.currentRow(listOf("opaque-a","opaque-a")){true})
        assertNull(pos.copy(advance=true).currentRow(listOf("opaque-a")){true})
        assertNull(pos.copy(enabled=false).currentRow(listOf("opaque-a")){true})
    }
}
