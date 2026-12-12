package me.rerere.rikkahub.ui.pages.setting.components
import org.junit.Assert.*
import org.junit.Test

class AccountPageScrollTest {
    @Test fun heightsCanDifferAndTargetsUseOriginalCoordinates() {
        val centers = listOf(21f, 223f, 504f, 590f)
        assertEquals(3, accountPreviewDropIndex(0, 4, 550f, 0f, 48f) { centers[it] })
        assertEquals(0, accountPreviewDropIndex(3, 4, -554f, 562f, 56f) { centers[it] })
        assertEquals(2, accountPreviewDropIndex(1, 4, 315f, 110f, 155f) { centers[it] })
    }
    @Test fun stayingInsideSourceDoesNotCommitASort() { assertNull(accountPreviewDropIndex(1, 3, 12f, 82f, 36f) { 20f + it * 80f }) }
    @Test fun hiddenOrDetachedRowsAndBadIndicesAreIgnored() {
        assertNull(accountPreviewDropIndex(-1, 3, 10f, 0f, 40f) { 0f })
        assertNull(accountPreviewDropIndex(1, 3, Float.NaN, 0f, 40f) { 0f })
        assertNull(accountPreviewDropIndex(1, 3, 200f, 0f, 40f) { null })
    }
    @Test fun holdNearEitherEdgeScrollsTheParentWithoutMovingInCenter() { assertTrue(accountPageEdgeFraction(15f,10f,210f,40f)<0);assertTrue(accountPageEdgeFraction(205f,10f,210f,40f)>0); assertEquals(0f,accountPageEdgeFraction(100f,10f,210f,40f),0f) }
    @Test fun outsideOrEmptyViewportIsNotAScrollCommand() { assertEquals(0f,accountPageEdgeFraction(5f,10f,100f,20f),0f);assertEquals(0f,accountPageEdgeFraction(10f,10f,10f,20f),0f) }
}
