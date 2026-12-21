package me.rerere.rikkahub.ui.pages.setting.components

import org.junit.Assert.*
import org.junit.Test

class AccountDropHintTest {
    // Same three body heights as the gesture fixture; B's center is 212 and C's is 428.
    private val slots = listOf(AccountDropSlot(0f,112f), AccountDropSlot(128f,168f), AccountDropSlot(312f,232f))
    private fun hint(y: Float, previous: Int = 0, from: Int = 0) = accountDropHint(slots, from, previous, y, 8f)

    @Test fun upperHalfOfBDoesNotSendAToTheFarSideOfB() {
        assertEquals(0, hint(150f)?.index)
        assertEquals(1, hint(225f)?.index)
    }

    @Test fun middleJitterDoesNotReverseTheLastCrossing() {
        assertEquals(1, hint(211f, 1)?.index)
        assertEquals(0, hint(213f, 0)?.index)
        assertEquals(0, hint(203f, 1)?.index)
        assertEquals(1, hint(220f, 0)?.index)
    }

    @Test fun draggingUpwardsAlsoUsesTheFingerNotTheTallCardEdge() {
        assertEquals(2, hint(265f, 2, 2)?.index)
        assertEquals(1, hint(190f, 2, 2)?.index)
        assertEquals(1, hint(214f, 1, 2)?.index)
        assertEquals(2, hint(228f, 1, 2)?.index)
    }

    @Test fun firstLastAndReverseMatchExactlyOneInsertion() {
        val order = listOf("A", "B", "C")
        val final = hint(535f)!!
        assertEquals(2, final.index)
        assertEquals(544f, final.line, 0.01f)
        assertEquals("B\nC\nA", droppedOrder(order, 0, final.index))
        assertEquals(1, hint(310f, 2)?.index)
        assertNull(droppedOrder(order, 0, hint(50f, 1)!!.index))
        val first = hint(0f, 2, 2)!!
        assertEquals(0f, first.line, 0.01f)
        assertEquals("C\nA\nB", droppedOrder(order, 2, first.index))
    }

    @Test fun lineIsBetweenTheSameTwoCardsFromEitherDirection() {
        assertEquals(304f, hint(264f)!!.line, 0.01f)
        assertEquals(120f, hint(148f, 2, 2)!!.line, 0.01f)
    }

    @Test fun sideGutterAndLightBottomOvershootRetainLastSlot() {
        val p = accountDropPointer(334f,546f,0f,0f,320f,544f,32f)
        assertNotNull(p)
        assertEquals(320f, p!!.x, 0.01f)
        assertEquals(544f, p.y, 0.01f)
        assertEquals(2, hint(p.y)?.index)
        assertEquals(1f, accountHintEdge(p.y,100f,0f,544f,56f,8f),0.01f)
    }

    @Test fun invalidOrDistantPointersDoNotCommit() {
        for ((x,y) in listOf(-40f to 220f, 100f to 610f, 10f to Float.NaN)) {
            assertNull(accountDropPointer(x,y,0f,0f,320f,544f,32f))
        }
        assertNull(accountDropPointer(0f,0f,0f,0f,0f,0f,32f))
        assertNull(hint(Float.POSITIVE_INFINITY))
    }

    @Test fun atTheEdgeReturningToOriginalFingerPositionStopsScrolling() {
        assertEquals(0f, accountHintEdge(27f,28f,0f,500f,56f,8f), 0.001f)
        assertEquals(0f, accountHintEdge(40f,28f,0f,500f,56f,8f), 0.001f)
        assertTrue(accountHintEdge(10f,28f,0f,500f,56f,8f) < 0f)
    }

    @Test fun slowEntryAndOppositeEdgesAreSymmetric() {
        val near = accountHintEdge(42f,250f,0f,500f,56f,8f)
        assertTrue(near < 0f && near > -0.2f)
        assertEquals(-near,accountHintEdge(458f,250f,0f,500f,56f,8f),0.001f)
        assertEquals(0f,accountHintEdge(250f,28f,0f,500f,56f,8f),0.001f)
    }

    @Test fun ghostSitsAboveTheFingerAwayFromTheSides() {
        val point = accountGhostPoint(300f, 310f, 0f, 125f, 330f, 600f, 180f, 44f, 18f)
        assertEquals(150f, point.x, 0.01f)
        assertEquals(248f, point.y, 0.01f)
    }

    @Test fun atTopTheGhostMovesBelowTheFingerInsteadOfBeingClipped() {
        val point = accountGhostPoint(5f, 130f, 0f, 125f, 330f, 600f, 180f, 44f, 18f)
        assertEquals(0f, point.x, 0.01f)
        assertEquals(148f, point.y, 0.01f)
    }

    @Test fun slotHeightsDoNotChangeTheResultOfTheSamePointerCrossing() {
        for (h in listOf(80f,250f,750f)) {
            val rows = listOf(AccountDropSlot(0f,h), AccountDropSlot(h + 16f,120f))
            assertEquals(0, accountDropHint(rows,0,0,h+40f,8f)?.index)
            assertEquals(1, accountDropHint(rows,0,0,h+90f,8f)?.index)
        }
    }

    @Test fun droppedShortCardMustBeRevealedBeyondATallNeighbour() {
        // A: [0,112] B: [128,928]. Inserting A after B puts A at [816,928].
        // When the viewport ends at 650, reveal its first 64 units, not a whole screen.
        assertEquals(230f, accountLandingScroll(816f,112f,150f,650f,64f),0.01f)
        assertEquals(-126f, accountLandingScroll(0f,112f,174f,674f,64f),0.01f)
    }

    @Test fun normalOrAlreadyReadableDropNeverPullsThePage() {
        assertEquals(0f,accountLandingScroll(184f,112f,0f,350f,64f),0f)
        assertEquals(0f,accountLandingScroll(0f,990f,300f,600f,64f),0f)
        assertEquals(0f,accountLandingScroll(200f,112f,200f,230f,64f),0f)
    }

    @Test fun originalPositionLineDoesNotOscillateAcrossSourceMiddle() {
        assertEquals(120f, hint(211f,1,1)!!.line,0f)
        assertEquals(120f, hint(213f,1,1)!!.line,0f)
    }

    @Test fun smallMotionAroundTopCutoffNeverFlipsBackAndForth() {
        val side = AccountGhostSide()
        fun point(y: Float) = side.position(100f,y,0f,0f,320f,500f,180f,44f,22f,12f)
        assertEquals(87f, point(65f).y, 0.01f)
        assertEquals(88f, point(66f).y, 0.01f)
        assertEquals(87f, point(65f).y, 0.01f)
        assertEquals(14f, point(80f).y, 0.01f)
    }

    @Test fun previewHasRoomWhenOnlyAnEndOfTheListIsVisible() {
        // The list spans 0..544. The page is 320 high, with only 20 units of the list on it.
        val first = accountGhostWindow(0f,20f,544f,320f)
        val last = accountGhostWindow(524f,544f,544f,320f)
        assertEquals(-300f,first.first,0.01f)
        assertEquals(20f,first.second,0.01f)
        assertEquals(524f,last.first,0.01f)
        assertEquals(844f,last.second,0.01f)
        assertEquals(100f to 420f,accountGhostWindow(100f,420f,544f,320f))
        assertEquals(0f to 544f,accountGhostWindow(0f,544f,544f,800f))
    }

    @Test fun releasingAnOrderFeedsTheEnabledPoolOnlyOnce() {
        val ids = listOf("A","B","C")
        val saved = mutableListOf<String>()
        val route = me.rerere.rikkahub.data.ai.account.AccountCacheRoute(
            initial = me.rerere.rikkahub.data.ai.account.CacheRouteState(enabled = true),
        ) { state -> saved.add(state.order) }
        val drag = CardDrag("C","",ids,ids)
        val target = hint(20f,2,2)!!.index
        val preview = drag.over("C",ids[target])
        assertNull(preview.finish("", ids, false))
        assertTrue(saved.isEmpty())
        route.reordered(preview.finish("", ids)!!)
        assertEquals(listOf("C\nA\nB"),saved)
        assertEquals(2,route.begin(preview = true)!!.pick(ids) { true })
        assertEquals(1,saved.size)
    }

    @Test fun crampedSplitViewDoesNotFlipOnOneUnitOfMotion() {
        for (h in listOf(131f, 88f, 80f)) {
            val side = AccountGhostSide()
            fun point(y: Float) = side.position(100f,y,0f,0f,320f,h,180f,44f,22f,12f).y
            val start = h / 2f - 0.5f
            val first = point(start)
            val second = point(start + 1f)
            val third = point(start)
            assertTrue("height $h: $first / $second / $third", kotlin.math.abs(second - first) <= 1.01f)
            assertEquals(first,third,0.01f)
            assertTrue(first >= 0f && first + 44f <= h)
        }
    }
}
