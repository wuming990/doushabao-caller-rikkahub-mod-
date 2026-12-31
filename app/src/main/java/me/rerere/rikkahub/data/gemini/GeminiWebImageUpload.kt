package me.rerere.rikkahub.data.gemini

import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.encodeBase64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale

private const val GEMINI_IMAGE_UPLOAD_URL = "https://content-push.googleapis.com/upload"
private const val GEMINI_ORIGIN = "https://gemini.google.com"
private const val GEMINI_TENANT = "bard-storage"
private const val MAX_UPLOAD_RECEIPT_BYTES = 64L * 1024L

private enum class GeminiImageFormat(
    val mimeType: String,
    val extension: String,
) {
    JPEG("image/jpeg", "jpg"),
    PNG("image/png", "png"),
    GIF("image/gif", "gif"),
    WEBP("image/webp", "webp"),
    HEIC("image/heic", "jpg"),
    AVIF("image/avif", "jpg"),
}

private data class GeminiImagePayload(
    val bytes: ByteArray,
    val format: GeminiImageFormat,
)

private data class GeminiImageUploadTag(val name: String)

// v1089: cache by the bytes that were actually encoded, not just by the local path.
internal class WebAttachmentDigest(val value: String)

/**
 * Builds the one-image request shared by the Gemini web upload paths.
 *
 * This function only validates and constructs a request. It does not choose messages,
 * perform I/O over the network, or read any account state.
 */
internal fun buildGeminiImageUpload(
    image: UIMessagePart.Image,
    ordinal: Int,
    trustedImageRoots: List<File>,
    pushId: String,
    // v1044：HEIC/AVIF 的 data: 图片需要先落成临时文件才能复用转码管线；不给目录就拒绝。
    tempDir: File? = null,
): Request {
    if (ordinal < 0 || pushId.isBlank() || pushId.any { it.isISOControl() }) {
        invalidUploadArguments()
    }

    val payload = if (image.url.startsWith("data:", ignoreCase = true)) {
        readDataImage(image.url, tempDir)
    } else {
        readLocalImage(image.url, trustedImageRoots)
    }
    val name = "image-$ordinal.${payload.format.extension}"
    val part = payload.bytes.toRequestBody(payload.format.mimeType.toMediaType())
    return buildGeminiFileUpload(name, part, pushId).newBuilder()
        .tag(WebAttachmentDigest::class.java, WebAttachmentDigest(webFingerprint(payload.bytes))).build()
}

// v1088: videos have a streaming file body. Keep the image wire shape and the isolated upload host.
internal fun buildGeminiFileUpload(name: String, part: okhttp3.RequestBody, pushId: String): Request {
    val multipart = MultipartBody.Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("file", name, part)
        .build()

    return Request.Builder()
        .url(GEMINI_IMAGE_UPLOAD_URL)
        .header("Origin", GEMINI_ORIGIN)
        .header("Referer", GEMINI_ORIGIN)
        .header("X-Tenant-Id", GEMINI_TENANT)
        .header("Push-ID", pushId)
        .tag(GeminiImageUploadTag::class.java, GeminiImageUploadTag(name))
        .post(multipart)
        .build()
}

/** Returns the neutral multipart filename attached by [buildGeminiImageUpload]. */
internal fun geminiImageUploadName(request: Request): String =
    request.tag(GeminiImageUploadTag::class.java)?.name ?: invalidUploadArguments()

/**
 * Reads the small, plain-text receipt returned by the upload endpoint.
 * Only a relative path-like Google upload reference is accepted.
 */
internal fun parseGeminiImageRef(response: Response): String {
    if (!response.isSuccessful) {
        throw IllegalStateException("图片上传失败，HTTP ${response.code}")
    }

    val body = response.body
    if (body.contentLength() > MAX_UPLOAD_RECEIPT_BYTES) {
        invalidUploadReceipt()
    }
    // v1043：只有「读到了但内容不对」才判回执无效。网络中断或用户点停止造成的
    // IOException 必须原样上抛，否则会被伪装成图片问题，还会吞掉取消语义（项目红线）。
    val source = body.source()
    if (source.request(MAX_UPLOAD_RECEIPT_BYTES + 1L)) invalidUploadReceipt()
    val bytes = source.readByteArray()
    if (bytes.size > MAX_UPLOAD_RECEIPT_BYTES) {
        invalidUploadReceipt()
    }

    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        invalidUploadReceipt()
    }
    val reference = text.trim()
    if (reference.isEmpty() || reference.any { it.isISOControl() }) {
        invalidUploadReceipt()
    }
    if (reference.startsWith("<") || reference.contains('>') ||
        reference.contains("<!doctype", ignoreCase = true) ||
        reference.contains("<html", ignoreCase = true)
    ) {
        invalidUploadReceipt()
    }

    val uri = try {
        URI(reference)
    } catch (_: URISyntaxException) {
        invalidUploadReceipt()
    }
    if (uri.isAbsolute || uri.rawAuthority != null || uri.rawQuery != null || uri.rawFragment != null) {
        invalidUploadReceipt()
    }
    if (reference.startsWith("\\") || reference.contains('\\')) {
        invalidUploadReceipt()
    }

    val path = uri.path ?: invalidUploadReceipt()
    val normalizedPath = path.removePrefix("/")
    if (normalizedPath.isEmpty() || normalizedPath.contains('\u0000') ||
        normalizedPath.any { it.isISOControl() || it == '\\' }
    ) {
        invalidUploadReceipt()
    }
    val segments = normalizedPath.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
        invalidUploadReceipt()
    }
    return reference
}

internal fun parseGeminiVideoRef(response: Response): String {
    if (!response.isSuccessful) {
        val detail = "Gemini 网页版视频上传失败，HTTP ${response.code}"
        if (response.code in setOf(400, 413, 415, 422)) throw VideoUploadRefused(detail)
        error(detail)
    }
    return try {
        parseGeminiImageRef(response).also { ref ->
            // A plain error word such as ERROR or null is not a Google attachment path.
            require('/' in ref.removePrefix("/"))
        }
    } catch (stop: java.util.concurrent.CancellationException) {
        throw stop
    } catch (_: IllegalArgumentException) {
        throw VideoUploadRefused("Gemini 网页版视频上传回执无效，请稍后重试。")
    }
}

private fun readDataImage(value: String, tempDir: File?): GeminiImagePayload {
    val comma = value.indexOf(',')
    if (comma <= "data:".length) {
        invalidImage()
    }
    val header = value.substring("data:".length, comma)
    val headerParts = header.split(';')
    if (headerParts.size != 2 || !headerParts[1].equals("base64", ignoreCase = true)) {
        invalidImage()
    }

    val declaredMime = headerParts[0].lowercase(Locale.ROOT)
    // v1044：HEIC/AVIF 不能原样交给网页通道（FileEncoder 的 data: 分支只透传不转码，
    // 见 FileEncoder.kt:70-73），但这条路真的可达——ChatboxImporter.kt:447-454 与
    // DeepSeekImporter.kt:126 会把备份里的 url 原样变成用户图片。所以先落盘成临时文件，
    // 再复用 file:// 那条已经验证过的转码管线（含 EXIF 转正），而不是另写一套解码。
    val declaredFormat = when (declaredMime) {
        "image/jpeg", "image/jpg" -> GeminiImageFormat.JPEG
        "image/png" -> GeminiImageFormat.PNG
        "image/gif" -> GeminiImageFormat.GIF
        "image/webp" -> GeminiImageFormat.WEBP
        "image/heic", "image/heif" -> GeminiImageFormat.HEIC
        "image/avif" -> GeminiImageFormat.AVIF
        else -> invalidImage()
    }
    val bytes = decodeBase64(value.substring(comma + 1))
    val actualFormat = detectImageFormat(bytes) ?: invalidImage()
    if (actualFormat != declaredFormat) {
        invalidImage()
    }
    if (actualFormat == GeminiImageFormat.HEIC || actualFormat == GeminiImageFormat.AVIF) {
        return convertInMemoryImage(bytes, actualFormat, tempDir)
    }
    return GeminiImagePayload(bytes, actualFormat)
}

/** 把内存里的 HEIC/AVIF 交给 file:// 那条转码管线；临时文件必须在本函数内清掉，不留垃圾。 */
private fun convertInMemoryImage(bytes: ByteArray, format: GeminiImageFormat, tempDir: File?): GeminiImagePayload {
    if (tempDir == null) invalidImage()
    if (!tempDir.isDirectory && !tempDir.mkdirs()) invalidImage()
    val suffix = if (format == GeminiImageFormat.HEIC) "heic" else "avif"
    val tmp = try {
        java.io.File.createTempFile("gemini-web-", ".$suffix", tempDir)
    } catch (_: Exception) {
        invalidImage()
    }
    try {
        try {
            tmp.writeBytes(bytes)
        } catch (_: Exception) {
            invalidImage()
        }
        return try {
            convertWithFileEncoder(tmp)
        } catch (_: GeminiImageUnavailable) {
            // 已经落盘并交给转码管线了，失败原因不是「读不到」，要能区分出来。
            throw GeminiImageConvertFailed()
        }
    } finally {
        // v1044：删除失败不能静默当成已清理；退一步让 JVM 退出时再删一次。
        if (!tmp.delete()) tmp.deleteOnExit()
    }
}

private fun readLocalImage(value: String, trustedImageRoots: List<File>): GeminiImagePayload {
    val file = resolveTrustedFile(value, trustedImageRoots)
    val header = readHeader(file)
    return when (detectImageFormat(header)) {
        GeminiImageFormat.JPEG,
        GeminiImageFormat.PNG,
        GeminiImageFormat.GIF,
        GeminiImageFormat.WEBP,
        -> {
            val bytes = try {
                file.readBytes()
            } catch (_: Exception) {
                invalidImage()
            }
            val format = detectImageFormat(bytes) ?: invalidImage()
            if (format == GeminiImageFormat.HEIC || format == GeminiImageFormat.AVIF) {
                convertWithFileEncoder(file)
            } else {
                GeminiImagePayload(bytes, format)
            }
        }

        GeminiImageFormat.HEIC,
        GeminiImageFormat.AVIF,
        -> convertWithFileEncoder(file)

        null -> invalidImage()
    }
}

private fun convertWithFileEncoder(file: File): GeminiImagePayload {
    val fileUrl = try {
        val uri = file.toURI().toString()
        if (uri.startsWith("file://")) uri else "file://${uri.removePrefix("file:")}"
    } catch (_: Exception) {
        invalidImage()
    }
    val encoded = try {
        UIMessagePart.Image(fileUrl).encodeBase64().getOrThrow()
    } catch (_: Exception) {
        invalidImage()
    }
    if (!encoded.mimeType.equals("image/jpeg", ignoreCase = true)) {
        invalidImage()
    }
    val comma = encoded.base64.indexOf(',')
    if (comma <= 5 || !encoded.base64.substring(0, comma).equals("data:image/jpeg;base64", ignoreCase = true)) {
        invalidImage()
    }
    val bytes = decodeBase64(encoded.base64.substring(comma + 1))
    if (detectImageFormat(bytes) != GeminiImageFormat.JPEG) {
        invalidImage()
    }
    return GeminiImagePayload(bytes, GeminiImageFormat.JPEG)
}

internal fun resolveTrustedFile(value: String, trustedImageRoots: List<File>): File {
    val uri = try {
        URI(value)
    } catch (_: Exception) {
        invalidImage()
    }
    if (uri.scheme?.equals("file", ignoreCase = true) != true || uri.isOpaque ||
        !uri.rawAuthority.isNullOrEmpty() || uri.rawQuery != null || uri.rawFragment != null
    ) {
        invalidImage()
    }
    val path = uri.path ?: invalidImage()
    val candidate = File(path)
    val canonical = try {
        candidate.canonicalFile
    } catch (_: Exception) {
        invalidImage()
    }
    if (!canonical.isFile || !canonical.canRead()) {
        invalidImage()
    }

    val authorized = trustedImageRoots.any { root ->
        val canonicalRoot = try {
            root.canonicalFile
        } catch (_: Exception) {
            return@any false
        }
        if (!canonicalRoot.isDirectory) return@any false
        val rootPath = canonicalRoot.path
        val filePath = canonical.path
        filePath == rootPath || filePath.startsWith(rootPath + File.separator)
    }
    if (!authorized) {
        invalidImage()
    }
    return canonical
}

private fun readHeader(file: File): ByteArray {
    return try {
        file.inputStream().use { input ->
            val bytes = ByteArray(16)
            var count = 0
            while (count < bytes.size) {
                val read = input.read(bytes, count, bytes.size - count)
                if (read <= 0) break
                count += read
            }
            bytes.copyOf(count)
        }
    } catch (_: Exception) {
        invalidImage()
    }
}

private fun decodeBase64(value: String): ByteArray {
    if (value.isEmpty() || !value.matches(Regex("[A-Za-z0-9+/]*={0,2}"))) {
        invalidImage()
    }
    val padding = value.indexOf('=')
    if (padding >= 0 && value.length - padding > 2) {
        invalidImage()
    }
    if (value.length % 4 == 1) {
        invalidImage()
    }
    return try {
        Base64.getDecoder().decode(value)
    } catch (_: Exception) {
        invalidImage()
    }
}

private fun detectImageFormat(bytes: ByteArray): GeminiImageFormat? {
    if (bytes.size >= 3 &&
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
    ) {
        return GeminiImageFormat.JPEG
    }
    if (bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        )
    ) {
        return GeminiImageFormat.PNG
    }
    if (bytes.size >= 6) {
        val gifHeader = bytes.copyOfRange(0, 6).toString(Charsets.US_ASCII)
        if (gifHeader == "GIF87a" || gifHeader == "GIF89a") {
            return GeminiImageFormat.GIF
        }
    }
    if (bytes.size >= 12 &&
        bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
        bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
    ) {
        return GeminiImageFormat.WEBP
    }
    if (bytes.size >= 12 && bytes.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp") {
        return when (bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII)) {
            "heic", "heix", "heim", "heis",
            "hevc", "hevx", "hevm", "hevs",
            "mif1", "msf1", "heif",
            -> GeminiImageFormat.HEIC

            "avif", "avis" -> GeminiImageFormat.AVIF
            else -> null
        }
    }
    return null
}

internal open class GeminiImageUnavailable(
    message: String = "图片无法读取或格式不受支持",
) : IllegalArgumentException(message)

// v1044：区分「读不到/格式不认识」与「已落盘并交给转码管线之后才失败」。
// 不只是提示更准：没有这个子类型，测试就无法证明 HEIC/AVIF 真的进了转码分支
// （两种情况都抛同一个类型时，断言等于永远为真）。
internal class GeminiImageConvertFailed :
    GeminiImageUnavailable("这张图片无法转成网页通道支持的格式，请改用相册选图，或先转成 JPG/PNG")

private fun invalidImage(): Nothing = throw GeminiImageUnavailable()

private fun invalidUploadArguments(): Nothing = throw IllegalArgumentException("图片上传参数无效")

private fun invalidUploadReceipt(): Nothing = throw IllegalArgumentException("图片上传回执无效")
