package me.rerere.rikkahub.phoneuse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PhoneCaptureRegressionTest {
    // 只使用合成像素。不保存用户屏幕，也不需要在手机上录屏。
    private val header = CaptionBand(31, 83, 651, 86)
    private val white = 0xfffafafa.toInt()
    private val light = 0xff303337.toInt()
    private val dark = 0xff1e2126.toInt()
    private val blue = 0xffabd5ff.toInt()
    private val red = 0xffffaaaa.toInt()
    private fun draw(bg: Int, ink: Int, rtl: Boolean = false) = IntArray(header.width * header.height) { n ->
        val x = if (rtl) header.width - n % header.width else n % header.width
        val y = n / header.width
        when {
            x in 33..230 && y in 35..55 && x % 10 < 4 && y % 7 < 4 -> ink
            x < 18 || x > header.width - 18 -> white
            else -> bg
        }
    }
    private fun fixture(rtl: Boolean = false): CaptionMask {
        val mask = draw(0, blue, rtl).also { pixels ->
            for (i in pixels.indices) if (pixels[i] != blue) pixels[i] = 0
        }
        return checkNotNull(header.mask(mask))
    }
    @Test fun lightAppAndCaptionWithNoControls() = assertTrue(fixture().containsCaption(draw(light, blue)))
    @Test fun darkAppWithCaption() = assertTrue(fixture().containsCaption(draw(dark, blue)))
    @Test fun rightAlignedStatus() = assertTrue(fixture(true).containsCaption(draw(light, blue, true)))
    @Test fun slightColorShiftFromComposition() = assertTrue(fixture().containsCaption(draw(light, 0xffa9d2fc.toInt())))
    @Test fun normalWhiteCalculatorWithBlueText() = assertFalse(fixture().containsCaption(draw(white, blue)))
    @Test fun darkCalculatorWithoutStatus() = assertFalse(fixture().containsCaption(draw(dark, white)))
    @Test fun oneBlueSpeckDoesNotInvalidateScreenshot() = assertFalse(fixture().containsCaption(draw(dark, red).also { it[it.size / 2] = blue }))
    @Test fun normalBlueToolbarDoesNotProveCaption() = assertFalse(fixture().containsCaption(draw(blue, white)))
    @Test fun unknownHeaderNotEligibleAsAReference() = assertNull(header.mask(IntArray(0)))
    @Test fun beforeFirstDrawNoGlyphsAreNotAReference() = assertNull(header.mask(IntArray(header.width*header.height)))
    @Test fun samplingAtAnotherLocationCannotMatch() = assertFalse(fixture().containsCaption(draw(light,blue,true)))
    @Test fun shiftedGlyphsAfterRenderingAreStillDetected() {
        val image = draw(light,blue)
        assertTrue(fixture().containsCaption(IntArray(image.size) { image[(it+1)%image.size] }))
    }
    @Test fun solidBlueRectangleOverEntireTextIsNotTheText() {
        val image = draw(light,white)
        for(y in 34..56) for(x in 30..237) image[y*header.width+x]=blue
        assertFalse(fixture().containsCaption(image))
    }
    @Test fun neverReadOutsideCroppedBitmap() = assertFalse(header.fits(680, 1536))
    @Test fun neverReadOutsideRotatedBitmap() = assertFalse(header.fits(1600, 152))
    @Test fun offscreenLeftIsNotAddressed() = assertFalse(header.copy(x = -1).fits(1080, 2100))
    @Test fun zeroHeightIsNotAddressed() = assertFalse(header.copy(height = 0).fits(1080, 2100))
    @Test fun bottomRightInclusiveSize() = assertTrue(header.fits(682, 169))
    @Test fun emptyPixelsNeverMatch() = assertFalse(fixture().containsCaption(IntArray(0)))
    @Test fun hiddenThroughFallbackAndRetry() = runTest {
        val b = WatchBarrier()
        var calls = 0
        val dropped = mutableListOf<Int>()
        val accepted = b.yielding(true, {}) {
            cleanDisplayFrame(take = { ++calls }, validate = {
                assertEquals(WatchLayer.HIDDEN,b.layer(true)); it == 2
            }, discard = { dropped += it })
        }
        assertEquals(2, accepted); assertEquals(listOf(1), dropped)
        assertEquals(WatchLayer.WITH_BUTTONS,b.layer(true))
    }
    @Test fun cleanFrameDeliveredOnce() = runTest {
        var calls = 0
        assertEquals(1, cleanDisplayFrame(take = { ++calls }, validate = { true }, discard = { fail() }))
        assertEquals(1,calls)
    }
    @Test fun persistentOverlayDoesNotEscapeOrLoop() = runTest {
        var count = 0
        val dropped = mutableListOf<Int>()
        val error = runCatching {
            cleanDisplayFrame(take = { ++count }, validate = { false }, discard = { dropped += it })
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException);assertEquals(listOf(1,2),dropped)
    }
    @Test fun noRetryOnChangedOwner() = runTest {
        var count = 0
        val dropped = mutableListOf<Int>()
        val error = runCatching {
            cleanDisplayFrame(take = { ++count }, validate = { error("owner") }, discard = { dropped += it })
        }.exceptionOrNull()
        assertEquals("owner",error?.message); assertEquals(listOf(1),dropped)
    }
    @Test fun noRetryOnPermissionError() = runTest {
        var count = 0
        val result = runCatching {
            cleanDisplayFrame<Int>(take = { count++; throw SecurityException() }, validate = { true }, discard = { fail() })
        }
        assertTrue(result.exceptionOrNull() is SecurityException); assertEquals(1,count)
    }
    @Test fun rateLimitGoesBackToExistingPhoneTool() = runTest {
        var count = 0
        val result = runCatching {
            cleanDisplayFrame<Int>(take = { count++; throw PhoneScreenshotIntervalException() }, validate = { true }, discard = { fail() })
        }
        assertTrue(result.exceptionOrNull() is PhoneScreenshotIntervalException); assertEquals(1,count)
    }
    @Test fun rejectedFrameRecycledEvenWhenCancelled() = runTest {
        var released = 0
        val result = runCatching {
            cleanDisplayFrame(take = { 42 }, validate = { throw CancellationException() }, discard = { released++ })
        }
        assertTrue(result.exceptionOrNull() is CancellationException);assertEquals(1,released)
    }
    @Test fun ordinaryNightModeIconInFormerCaptionArea() {
        val pixels = IntArray(header.width * header.height) { 0xff202328.toInt() }
        for (row in 20..30) for (col in 200..210) pixels[row*header.width + col] = blue
        assertFalse(fixture().containsCaption(pixels))
    }
    @Test fun blueTextAtAnotherPositionOnDarkApp() {
        val pixels = IntArray(header.width * header.height) { 0xff202328.toInt() }
        for (row in 25..50) for (col in 330..510 step 2) pixels[row*header.width+col] = blue
        assertFalse(fixture().containsCaption(pixels))
    }
    @Test fun formerLocationOnlyDuringCompositorHandoff() {
        val trail = RecentCaption()
        val old = fixture()
        trail.record(old, 600L)
        assertSame(old,trail.mask(625L))
        assertNull(trail.mask(1400L))
        assertFalse(trail.pending(1400L))
    }
    @Test fun closingUnmeasuredCaptionDoesNotEraseLastKnownArea() {
        val trail = RecentCaption()
        val old = fixture()
        trail.record(old, 200L); trail.record(null, 220L)
        assertSame(old, trail.mask(280L))
    }
    @Test fun unmeasuredWindowIsNotSameAsNoPreviousWindow() {
        val trail = RecentCaption()
        assertFalse(trail.pending(1L))
        trail.record(null, 200L)
        assertTrue(trail.pending(300L)); assertNull(trail.mask(300L))
    }
}
