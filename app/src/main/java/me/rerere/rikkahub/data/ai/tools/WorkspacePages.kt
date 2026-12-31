package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

// Pin the exact descriptor before reading on Android. A racing rename to a symlink must never
// redirect the read to a different file. On the host, verify identity on both sides of a read.
internal inline fun <T> File.withStablePath(block: (File) -> T): T {
    val before = Files.readAttributes(toPath(), BasicFileAttributes::class.java,java.nio.file.LinkOption.NOFOLLOW_LINKS)
    if (!before.isRegularFile && !before.isDirectory) throw IOException("Not a regular file or directory")
    if (canonicalFile != absoluteFile) throw IOException("Path changed while reading")
    if (System.getProperty("java.vm.name") == "Dalvik") {
        // Non-blocking open: a writer can replace a file with a FIFO after the initial stat.
        try {
            val handle = android.system.Os.open(path, android.system.OsConstants.O_RDONLY or
                android.system.OsConstants.O_NONBLOCK or android.system.OsConstants.O_NOFOLLOW or
                android.system.OsConstants.O_CLOEXEC, 0)
            try {
                val status = android.system.Os.fstat(handle)
                if (!android.system.OsConstants.S_ISREG(status.st_mode) &&
                    !android.system.OsConstants.S_ISDIR(status.st_mode)) throw IOException("File type changed")
                return android.os.ParcelFileDescriptor.dup(handle).use { fd ->
                    val proc = File("/proc/self/fd/${fd.fd}")
                    if (android.system.Os.readlink(proc.path) != absolutePath) throw IOException("File moved while reading")
                    block(proc)
                }
            } finally { android.system.Os.close(handle) }
        } catch (error: android.system.ErrnoException) {
            throw IOException("File changed or unreadable",error)
        }
    }
    val result = block(this)
    if (canonicalFile != absoluteFile || before.fileKey() != Files.readAttributes(toPath(),BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS).fileKey()) throw IOException("File replaced during read")
    return result
}

internal fun File.readStamp(): String {
    val a = Files.readAttributes(toPath(),BasicFileAttributes::class.java)
    // ctime changes even when a writer preserves both size and modification time.
    val change = if (System.getProperty("java.vm.name") == "Dalvik") {
        if (android.os.Build.VERSION.SDK_INT >= 27) {
            val timespec = android.system.Os.stat(path).st_ctim
            "${timespec.tv_sec}-${timespec.tv_nsec}"
        } else {
            // API 26 exposes only whole seconds. Do not trust same-second, same-size rewrites.
            val check = java.util.zip.CRC32()
            inputStream().use { stream ->
                val bytes = ByteArray(65536)
                while (true) {
                    checkReading()
                    val n = stream.read(bytes)
                    if (n < 0) break
                    check.update(bytes,0,n)
                }
            }
            check.value.toString()
        }
    } else {
        (Files.getAttribute(toPath(), "unix:ctime") as java.nio.file.attribute.FileTime).to(TimeUnit.NANOSECONDS).toString()
    }
    return "${a.size()}-${a.lastModifiedTime().to(TimeUnit.NANOSECONDS)}-${a.fileKey()?.hashCode()}-$change"
}

/** v1082: use bounded chunks even for minified files. CRLF is one break, including across reads. */
private inline fun File.fragments(
    from: Long = 0,
    visit: (number: Long, text: String, endOfLine: Boolean, offset: Long) -> Boolean,
): Boolean = inputStream().use { input ->
    if (from > 0) input.channel.position(from)
    val reader = InputStreamReader(input, StandardCharsets.UTF_8.newDecoder())
    val data = CharArray(8192)
    val part = StringBuilder(4096)
    var cr = false
    var position = from
    var offset = from
    var line = 1L
    while (true) {
        checkReading()
        val n = reader.read(data)
        if (n < 0) break
        for (i in 0 until n) {
            val ch = data[i]
            if (cr && ch == '\n') { cr = false; position++; offset=position; continue }
            cr = ch == '\r'
            when {
                ch == '\u0000' -> throw IOException("Binary content, use shell or workspace_archive")
                cr || ch == '\n' -> {
                    if (!visit(line++, part.toString(), true, offset)) return false
                    offset = ++position
                    part.setLength(0)
                }
                else -> {
                    if (part.length >= 4096 && !ch.isLowSurrogate()) {
                        if (!visit(line, part.toString(), false,offset)) return false
                        offset = position
                        part.setLength(0)
                    }
                    position += when { ch.code < 128 -> 1L; ch.code < 2048 -> 2L; ch.isSurrogate() -> 2L; else -> 3L }
                    part.append(ch)
                }
            }
        }
    }
    part.isEmpty() || visit(line,part.toString(),true,offset)
}

// From the end find a UTF-8 line boundary without loading all previous lines.
private fun File.tailStart(count: Long): Long = java.io.RandomAccessFile(this,"r").use { input ->
    val size = input.length()
    val data = ByteArray(16 * 1024)
    var pos = size
    var breaks = 0L
    var lf = false
    while (pos > 0) {
        checkReading()
        val n = minOf(pos,data.size.toLong()).toInt()
        pos -= n
        input.seek(pos); input.readFully(data,0,n)
        for (i in n-1 downTo 0) {
            val ch = data[i].toInt()
            val stop = ch == 10 || ch == 13 && !lf
            lf = ch == 10
            if (stop && pos+i+1 < size && ++breaks == count) return pos+i+1
        }
    }
    0L
}

internal fun lineWindow(file: File, params: JsonObject): JsonObject {
    require(file.isFile) { "Expected text file" }
    val tail = params.positive("tail_lines",0)
    require(tail == 0L || "start_line" !in params) { "Use tail_lines or start_line, not both" }
    val count = params.positive("line_count", if (tail > 0L) tail else 200L)
    val version = file.readStamp()
    val cursor = params["cursor"]?.jsonPrimitive?.content?.split(':',limit = 3)
    if (cursor != null) require(cursor.size == 3 && cursor.last() == version) { "File changed; restart the read" }
    val start = cursor?.first()?.toLong() ?: params.positive("start_line",1)
    val from = cursor?.get(1)?.toLong() ?: if (tail > 0) file.tailStart(tail) else 0L
    require(start >= 1 && from in 0..file.length()) { "Invalid read cursor" }
    val out = StringBuilder()
    var next: String? = null
    var completeLines = 0L
    var escaped = 0
    var partial = false
    var previous = 0L
    file.fragments(from) { number, text, end, offset ->
        // The cursor starts directly at a UTF-8 boundary, not at the beginning of the file.
        val line = if (cursor != null) Math.addExact(start, number - 1) else number
        if (line < start) return@fragments true
        if (completeLines >= count) { next = "$line:$offset:$version"; return@fragments false }
        if (previous != 0L && previous != line) {
            if (escaped + 2 > 26000) { next = "$line:$offset:$version"; return@fragments false }
            out.append('\n'); escaped += 2
        }
        previous = line
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val width = if (ch.isHighSurrogate()) 2 else 1
            val cost = when { ch < ' ' -> 6; ch == '"' || ch == '\\' -> 2; else -> width }
            if (escaped + cost > 26000) {
                val pos = offset + text.substring(0,i).toByteArray().size
                next = "$line:$pos:$version"; partial = true; return@fragments false
            }
            out.append(text, i, i + width); escaped += cost; i += width
        }
        if (end) completeLines++
        true
    }
    require(file.readStamp() == version) { "File changed; restart the read" }
    return buildJsonObject {
        put("text",out.toString());put("has_more",next != null);put("partial_line",partial)
        if (tail == 0L) put("start_line",start) else put("tail_lines",tail)
        next?.let { put("next_cursor",it) }
    }
}

/** Return one excerpt per matching line. Keep only the overlap needed for a cross-buffer match. */
internal fun searchLines(file: File, words: List<String>, startOffset: Long = 0L, startLine: Long = 1L,
                         accept: (Long,Long,String) -> Boolean): Boolean {
    val overlap = words.maxOf { it.length } - 1
    var retained = ""
    var matched = false
    var lineStart = startOffset
    var previous = 0L
    return file.fragments(startOffset) { number, fragment, end, offset ->
        if (number != previous) { previous = number; lineStart = offset }
        if (!matched) {
            val text = if (retained.isEmpty()) fragment else retained + fragment
            val at = words.asSequence().map { text.indexOf(it) }.filter { it >= 0 }.minOrNull()
            if (at != null) {
                var left = (at - 100).coerceAtLeast(0)
                var right = minOf(text.length, at + 380)
                if (text[left].isLowSurrogate()) left += if (left == 0) 1 else -1
                if (text[right - 1].isHighSurrogate()) right--
                if (!accept(Math.addExact(startLine,number-1), lineStart, text.substring(left,right))) return@fragments false
                matched = true
            } else if (!end) {
                var cut = (text.length - overlap).coerceAtLeast(0)
                if (cut in 1 until text.length && text[cut].isLowSurrogate()) cut--
                retained = text.substring(cut)
            }
        }
        if (end) { retained = ""; matched = false }
        true
    }
}

// One lookup and a single bounded read even if a writer extends the file after the size check.
internal fun File.readWorkspaceText(max: Long): String {
    require(isFile) { "Not a regular file" }
    val size = length()
    require(size <= max) { "File too large for a whole read; use workspace_read_lines or shell" }
    return inputStream().use { stream ->
        val data = ByteArray(size.toInt())
        var offset = 0
        while (offset < data.size) {
            checkReading()
            val n = stream.read(data,offset,minOf(65536, data.size - offset))
            if (n < 0) break
            offset += n
        }
        require(stream.read() == -1 && offset == size.toInt()) { "File changed while reading; read again" }
        String(data, Charsets.UTF_8)
    }
}
