package me.rerere.rikkahub.ui.pages.setting.components

import org.junit.Assert.*
import org.junit.Test

class AccountDisplayOrderTest {
    private val live = listOf("A", "B", "C")
    @Test fun noPreferenceUsesCurrentPoolOrder() = assertEquals(live, displayedIds(live, ""))
    @Test fun dropLastToFirstPersistsOnlyTheView() {
        val routing = live.toMutableList()
        val stored = droppedOrder(routing, 2, 0)!!
        assertEquals(listOf("C", "A", "B"), displayedIds(routing, stored))
        assertEquals(listOf("A", "B", "C"), routing)
    }
    @Test fun downwardMoveIsAnInsertionNotASwap() = assertEquals(listOf("B", "C", "A"), displayedIds(live, droppedOrder(live, 0, 2)!!))
    @Test fun vanishedAccountStaysGoneAndNewAccountsAppend() = assertEquals(listOf("C", "B", "D", "E"), displayedIds(listOf("B","C","D","E"), "C\nA\nB"))
    @Test fun repeatedDragStartsFromVisibleOrder() {
        val shown = displayedIds(live, "C\nA\nB")
        assertEquals(listOf("B","C","A"), displayedIds(live, droppedOrder(shown, 2, 0)!!))
    }
    @Test fun staleOrRepeatedStoredIdsCannotCreateCards() = assertEquals(listOf("B","A","C"), displayedIds(live, "X\nB\nB\n\nQ"))
    @Test fun emptyOrInvalidOrNoopDragDoesNotWrite() {
        assertNull(droppedOrder(emptyList(),0,0)); assertNull(droppedOrder(live,2,3)); assertNull(droppedOrder(live,-1,1)); assertNull(droppedOrder(live,1,1)); assertTrue(displayedIds(emptyList(),"A\nB").isEmpty())
    }
    @Test fun storedIdentifiersNeverContainRawAccountDataAndDifferByPool() {
        val id="fake@example.test\n:sample"; val keys=DisplayPool.entries.map { displayKey("local1",it,id) }
        assertEquals(3,keys.distinct().size); keys.forEach { assertTrue(it.matches(Regex("[a-f0-9]{64}"))) }; assertEquals(keys.first(),displayKey("local1",DisplayPool.entries.first(),id)); assertNotEquals(keys.first(),displayKey("local1",DisplayPool.entries.first(),id+"2"))
    }
    @Test fun aMoreRecentPreferenceWinsEvenBeforeTheViewUpdates() {
        val d = CardDrag("A", "", live, live).over("A", "B")
        assertNull(d.finish("C\nA\nB", live)); assertEquals("B\nA\nC", d.finish("", live))
    }
    @Test fun addingOrRemovingAnAccountInvalidatesOldDrag() {
        val d = CardDrag("C", "", live, live).over("C", "A")
        assertNull(d.finish("", listOf("A","C"))); assertNull(d.finish("", live+"D"))
    }
    @Test fun draggingAcrossSeveralTargetsUsesStableIds() {
        val d = CardDrag("A", "", live, live).over("A","B").over("A","C")
        assertEquals("B\nC\nA",d.finish("", live)); assertEquals(d,d.over("B","C")); assertEquals(d,d.over("A","missing"))
    }
    @Test fun movingBackOrNotMovingDoesNotPersistAnOrder() {
        val d=CardDrag("A", "", live, live)
        assertNull(d.finish("",live)); assertNull(d.over("A","C").over("A","B").finish("",live))
    }

    @Test fun identicalLegacyIdsNeverGetPositionalPersistentIdentity() {
        assertNull(accountRowKeys("local1", DisplayPool.Grok, listOf("same","same","other")))
        val remaining = accountRowKeys("local1", DisplayPool.Grok, listOf("same","other"))!!
        assertEquals(2,remaining.distinct().size)
    }
    @Test fun twoInstallsDoNotWriteMatchingAccountMarkers() = assertNotEquals(displayKey("local1", DisplayPool.Codex,"hello"),displayKey("local2", DisplayPool.Codex,"hello"))

    @Test fun differentTruncatedCodeUnitsCannotLoseAnAccount() {
        val keys = accountRowKeys("salt", DisplayPool.Grok, listOf("fake-" + 0xd83d.toChar(), "fake-" + 0xd840.toChar()))!!
        assertEquals(2, displayedIds(keys, "").size)
    }
    @Test fun bulkRefreshDoesNotMergeSameIdRows() = kotlinx.coroutines.runBlocking {
        val seen=mutableListOf<String>();refreshDisplayedAccounts({listOf("x","x","y")},{fail("ambiguous batch")}) {seen+=it}
        assertEquals(listOf("y"),seen);refreshDisplayedAccounts({listOf("x","y")},{ seen+="all" }){fail("healthy pool must keep original bulk path")};assertEquals(listOf("y","all"),seen)
    }

}
