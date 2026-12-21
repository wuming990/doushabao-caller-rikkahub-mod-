package me.rerere.rikkahub.data.codex

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

// v1067: trim by presentation timestamps, not by the decoder's (earlier) sync point.
internal class VideoSound(private val startMs: Long, endMs: Long) {
    private val rate = 24_000
    private val samples = ShortArray((endMs - startMs).also { require(it in 1..24_000L) }.toInt() * 24)
    private var used = 0
    private var earliest = -1
    private val missing = mutableListOf<Pair<Long,Long>>()
    fun gaps(): List<Pair<Long,Long>> = missing.toList()

    fun coverage(): Pair<Long,Long>? = if (earliest < 0) null else
        (startMs + earliest / 24) to (startMs + (used + 23) / 24)

    fun append(data: ByteBuffer, ptsUs: Long, hz: Int, channels: Int, floating: Boolean) {
        require(hz in 1..768000 && channels in 1..64)
        val input = data.slice().order(ByteOrder.LITTLE_ENDIAN)
        val step = channels * if (floating) 4 else 2
        val count = input.remaining() / step
        if (count == 0) return
        val first = (ptsUs - startMs * 1000L) * (rate / 1_000_000.0)
        val from = maxOf(0,first.roundToInt(),used)
        val until = minOf(samples.size,(first + count * rate.toDouble() / hz).roundToInt())
        if (used > 0 && from > used && from < until) {
            val gapStart = startMs + (used + 23) / 24
            val gapEnd = startMs + from / 24
            if (gapEnd > gapStart) missing.add(gapStart to gapEnd)
        }
        for (target in from until until) {
            val offset = (((target - first) * hz / rate).roundToInt().coerceIn(0,count - 1)) * step
            var sum = 0L
            for (c in 0 until channels) {
                sum += if (floating) (input.getFloat(offset + 4*c).coerceIn(-1f,1f)*32767).roundToInt()
                    else input.getShort(offset + 2*c).toInt()
            }
            samples[target] = (sum / channels).toShort()
            if (earliest < 0) earliest = target
            used = target + 1
        }
    }

    fun wave(): ByteArray {
        check(used > 0)
        val size = used * 2
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray());putInt(size+36);put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(rate);putInt(rate*2);putShort(2);putShort(16)
            put("data".toByteArray());putInt(size);asShortBuffer().put(samples,0,used)
        }.array()
    }
}
