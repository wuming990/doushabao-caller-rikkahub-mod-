package me.rerere.rikkahub.data.codex

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class VideoDetailDeviceTest {
    private fun bitmap()=Bitmap.createBitmap(160,240,Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.BLUE)
        for (y in 0 until 120) for(x in 80 until 160) setPixel(x,y,Color.RED)
    }
    @Test fun displayedTopRightCropContainsOnlyTheRedCornerAndNoStretch() {
        val original=bitmap()
        try {
            val frame=renderVideoFrame(original,VideoSlice(0,0,listOf(0),1920,VideoView(crop=VideoRegion(.5,0.0,1.0,.5))))
            try { assertEquals(80,frame.width); assertEquals(120,frame.height);assertEquals(Color.RED,frame.getPixel(0,0));assertEquals(Color.RED,frame.getPixel(79,119)) }
            finally { if (frame!==original) frame.recycle() }
            assertFalse(original.isRecycled)
        } finally { original.recycle() }
    }
    @Test fun qualityChoiceActuallyChangesTheEncodedSizeAndReturnLabels() {
        val original=bitmap()
        try {
            val sink=VideoFrameSink(VideoSlice(0,0,listOf(100L),120));sink.add(original,100L)
            val encoded=sink.parts.filterIsInstance<UIMessagePart.Image>().single().url.substringAfter(',')
            val bytes=Base64.getDecoder().decode(encoded);val image=requireNotNull(BitmapFactory.decodeByteArray(bytes,0,bytes.size))
            try { assertEquals(80,image.width);assertEquals(120,image.height);assertTrue(sink.parts.first().toString().contains("80×120")) }
            finally { image.recycle() }
        } finally { original.recycle() }
    }
    @Test fun repeatedSamplesAreMergedButAFlickerAndLastSampleSurvive() {
        val original=bitmap()
        try {
            val sink=VideoFrameSink(VideoSlice(0,0,listOf(0,40,80,120,160),320,VideoView(merge=true)))
            sink.add(original,0);sink.add(original,40);original.setPixel(159,239,Color.WHITE);sink.add(original,80)
            original.setPixel(159,239,Color.BLUE);sink.add(original,120);sink.add(original,160)
            assertEquals(4,sink.parts.count { it is UIMessagePart.Image });assertTrue(sink.parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("40ms") && it.text.contains("合并") })
        } finally { original.recycle() }
    }
}
