package me.rerere.rikkahub.data.codex

import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.ui.UIMessagePart
import kotlin.math.roundToInt

internal fun videoSize(w: Int, h: Int, rotation: Int, edge: Int): Pair<Int, Int> {
    require(w > 0 && h > 0 && edge > 0)
    val ratio = minOf(1.0, edge.toDouble() / maxOf(w,h))
    val width = maxOf(1,(w*ratio).roundToInt()); val height = maxOf(1,(h*ratio).roundToInt())
    return if (rotation == 90 || rotation == 270) height to width else width to height
}

// API 26 cannot ask the platform for a scaled frame. Check before allocating a full-size bitmap.
internal fun canDecodeVideoFrame(sdk: Int, width: Int, height: Int, heap: Long) =
    sdk >= 27 || (width > 0 && height > 0 && width.toLong() * height <= heap / 16L)

// v1069: crop from the actual displayed bitmap. The platform has already applied video rotation.
// Caller owns `image`; only recycle new, distinct bitmaps here and in the encoder.
internal fun renderVideoFrame(image: Bitmap, slice: VideoSlice): Bitmap {
    val box = slice.view.crop?.box(image.width, image.height)
    val cropped = if (box == null) image else Bitmap.createBitmap(image, box.x, box.y, box.width, box.height)
    val (w, h) = videoSize(cropped.width, cropped.height, 0, slice.edge)
    if (w == cropped.width && h == cropped.height) return cropped
    var output: Bitmap? = null
    try {
        return Bitmap.createScaledBitmap(cropped, w, h, true).also { output = it }
    } finally {
        if (cropped !== image && cropped !== output) cropped.recycle()
    }
}

internal class VideoFrameSink(private val slice: VideoSlice) {
    val parts = mutableListOf<UIMessagePart>()
    private val filter = if (slice.view.merge && slice.frames.size > 2) SimilarFrameFilter() else null
    private var used = 0L

    fun add(image: Bitmap?, time: Long) {
        if (image == null) {
            filter?.reset()
            parts += UIMessagePart.Text("≈${time}ms 未取得画面")
            return
        }
        val frame = renderVideoFrame(image, slice)
        try {
            val match = filter?.mergedWith(time, frame.width, frame.height, time == slice.frames.last()) { y, rows, pixels ->
                frame.getPixels(pixels, 0, frame.width, 0, y, frame.width, rows)
            }
            if (match != null) {
                parts += mergedVideoSample(time, match)
                return
            }
            val buffer = ByteArrayOutputStream()
            check(frame.compress(Bitmap.CompressFormat.JPEG, slice.view.quality, buffer))
            val prefix = "data:image/jpeg;base64,"
            used += prefix.length + (buffer.size().toLong() + 2) / 3 * 4
            if (used > videoReadBudget()) throw VideoReadTooLarge()
            val which = if (slice.view.crop == null) "画面" else "局部画面"
            parts += UIMessagePart.Text("$which ≈ ${time}ms · ${frame.width}×${frame.height}")
            parts += UIMessagePart.Image(prefix + Base64.getEncoder().encodeToString(buffer.toByteArray()))
        } finally { if (frame !== image) frame.recycle() }
    }
}

// v1067: local, user-selected files only. No shared decoder, media database, temporary export or URL fetch.
internal class AndroidVideoReader(private val upload: File) : VideoReader {
    private fun source(url: String) = videoFile(upload,url).also { require(it.isFile && it.length() > 0) }

    override fun describe(url: String): VideoInfo {
        val file = source(url)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            check(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes")
            val duration = requireNotNull(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull())
            val audio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
            return VideoInfo(duration, audio)
        } finally { retriever.release() }
    }

    override suspend fun read(url: String, slice: VideoSlice): List<UIMessagePart> {
        val file = source(url)
        val parts = mutableListOf<UIMessagePart>()
        if (slice.frames.isNotEmpty()) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.path)
                fun meta(key: Int) = retriever.extractMetadata(key)?.toIntOrNull() ?: 0
                check(canDecodeVideoFrame(Build.VERSION.SDK_INT, meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                    meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), Runtime.getRuntime().maxMemory()))
                val (w,h) = videoDecodeTarget(meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                    meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION),
                    slice, Runtime.getRuntime().maxMemory())
                val sink = VideoFrameSink(slice)
                for (time in slice.frames) {
                    currentCoroutineContext().ensureActive()
                    val image = if (Build.VERSION.SDK_INT >= 27) {
                        retriever.getScaledFrameAtTime(time * 1000L, MediaMetadataRetriever.OPTION_CLOSEST,w,h)
                    } else retriever.getFrameAtTime(time * 1000L,MediaMetadataRetriever.OPTION_CLOSEST)
                    try {
                        currentCoroutineContext().ensureActive()
                        sink.add(image, time)
                    } finally { image?.recycle() }
                }
                parts.addAll(sink.parts)
            } finally { retriever.release() }
        }
        if (slice.audioEnd > slice.start) {
            currentCoroutineContext().ensureActive()
            val pcm = sound(file,slice.start,slice.audioEnd)
            val coverage = pcm.coverage()
            if (coverage == null) parts += UIMessagePart.Text("此段无音频样本")
            else {
                parts += UIMessagePart.Text("声音样本 ${coverage.first}–${coverage.second}ms（按片段起点对齐）")
                val gaps = pcm.gaps()
                if (gaps.isNotEmpty()) {
                    val ranges = gaps.take(8).joinToString { "${it.first}–${it.second}ms" }
                    parts += UIMessagePart.Text("其中有 ${gaps.size} 处缺少声音样本：$ranges。缺样处补零对时，不能据此判断原视频静音。")
                }
                parts += videoAudio(pcm.wave())
            }
        }
        return parts
    }

    private suspend fun sound(file: File, start: Long, end: Long): VideoSound {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).first { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            extractor.seekTo(start * 1000L,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val decoder = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
            try {
                decoder.configure(format,null,null,0)
                decoder.start()
                return decode(extractor,decoder,start,end)
            } finally {
                try { decoder.stop() } catch (_: IllegalStateException) { /* not started */ } finally { decoder.release() }
            }
        } finally { extractor.release() }
    }

    private suspend fun decode(extractor: MediaExtractor, codec: MediaCodec, start: Long, end: Long): VideoSound {
        val sound = VideoSound(start,end)
        val info = MediaCodec.BufferInfo()
        var eof = false
        var submittedInRange = false
        var decoded = false
        var progress = System.nanoTime()
        while (true) {
            currentCoroutineContext().ensureActive()
            check(System.nanoTime() - progress < 10_000_000_000L) { "Video audio decoder made no progress" }
            if (!eof) {
                val index = codec.dequeueInputBuffer(5_000L)
                if (index >= 0) {
                    val pts = extractor.sampleTime
                    val count = if (extractor.sampleTrackIndex < 0 || pts >= end * 1000L) -1 else extractor.readSampleData(requireNotNull(codec.getInputBuffer(index)),0)
                    if (count < 0) {
                        codec.queueInputBuffer(index,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eof = true
                    } else {
                        // A codec priming sample can precede time zero. The PCM sink trims it.
                        if (pts >= start * 1000L && count > 0) submittedInRange = true
                        codec.queueInputBuffer(index,0,count,pts,0)
                        extractor.advance()
                    }
                    progress = System.nanoTime()
                }
            }
            val index = codec.dequeueOutputBuffer(info,5_000L)
            if (index < 0) continue
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val fmt = codec.getOutputFormat(index)
                    val encoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    check(encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT)
                    val data = requireNotNull(codec.getOutputBuffer(index))
                    data.limit(info.offset + info.size);data.position(info.offset)
                    decoded = true
                    sound.append(data,info.presentationTimeUs,fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT),encoding == AudioFormat.ENCODING_PCM_FLOAT)
                    progress = System.nanoTime()
                }
            } finally { codec.releaseOutputBuffer(index,false) }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        check(!submittedInRange || decoded) { "Audio packets could not be decoded" }
        return sound
    }
}
