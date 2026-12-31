package me.rerere.rikkahub.phoneuse

import org.junit.Assert.*
import org.junit.Test

class PhoneReadingTest {
    @Test fun canMoveInBothDirections() { assertEquals(WatchOffset(30,55),WatchOffset(15,65).moved(15,-10,300,600,140,180)) }
    @Test fun cannotLoseHeaderAtTopLeft() { assertEquals(WatchOffset(0,0),WatchOffset(4,5).moved(-80,-40,300,600,140,180)) }
    @Test fun cannotLoseStopAtBottomRight() { assertEquals(WatchOffset(160,420),WatchOffset(4,5).moved(900,910,300,600,140,180)) }
    @Test fun rotationKeepsPositionInView() { assertEquals(WatchOffset(0,90),WatchOffset(155,500).moved(0,0,120,270,140,180)) }
    @Test fun growthKeepsPanelInsideAvailableArea() { assertEquals(WatchOffset(12,300),WatchOffset(12,450).moved(0,0,500,500,300,200)) }
    @Test fun initialViewFollowsBottom() { assertEquals(600,PhoneReading().position(600)) }
    @Test fun newOutputNeverYanksReaderToBottom() {
        val v = PhoneReading();v.begin(500);v.scrolled(210,500);v.end(210,500)
        assertEquals(210,v.position(700));assertEquals(210,v.position(1000))
    }
    @Test fun newTextWhileTouchingDoesNotMoveFinger() {
        val v = PhoneReading();v.begin(350);assertEquals(350,v.position(650));v.end(350,650);assertEquals(350,v.position(900))
    }
    @Test fun movingBackToBottomResumesLiveMode() {
        val v = PhoneReading();v.begin(400);v.end(230,400);v.begin(230);v.end(530,530);assertEquals(700,v.position(700))
    }
    @Test fun jumpToLatestResumesLiveMode() {
        val v = PhoneReading();v.begin(400);v.end(230,400);v.latest();assertEquals(600,v.position(600))
    }
    @Test fun shortenedTextClampsOldOffset() { val v = PhoneReading();v.begin(800);v.end(600,800);assertEquals(10,v.position(10)) }
    @Test fun flingAwayDoesNotStickAtFingerRelease() { val v=PhoneReading();v.begin(600);v.end(460,600);v.scrolled(10,600);assertEquals(10,v.position(900)) }
    @Test fun flingToEndFollowsFurtherOutput() { val v=PhoneReading();v.begin(600);v.end(400,600);v.scrolled(600,600);assertEquals(900,v.position(900)) }

    @Test fun distantGestureKeepsStopUsable() {
        assertFalse(gestureNeedsSpace(TouchRect(10,10,220,120),true,80f,150f))
    }
    @Test fun captionAndHeaderBothYieldAtRealLocation() {
        assertTrue(gestureNeedsSpace(TouchRect(10,10,220,120),true,28f,14f))
        assertTrue(gestureNeedsSpace(TouchRect(10,10,220,120),true,28f,117f))
    }
    @Test fun layoutInFlightCannotTrustOldBounds() {
        assertTrue(gestureNeedsSpace(TouchRect(10,10,220,120),false,100f,220f))
    }
    @Test fun noWatchDoesNotDelayGesture() { assertFalse(gestureNeedsSpace(null,false,25f,0f)) }
}
