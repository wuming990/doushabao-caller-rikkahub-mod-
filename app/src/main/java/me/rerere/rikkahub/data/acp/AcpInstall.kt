package me.rerere.rikkahub.data.acp

import me.rerere.workspace.deleteRecursivelyNoFollow
import java.io.*
import java.net.URI
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.net.ssl.HttpsURLConnection
import me.rerere.workspace.unpackAcpUbuntu

// v1071: pin exactly the artifacts from the two publisher manifests. Never execute a shell installer.
private const val GOOGLE = "https://storage.googleapis.com/antigravity-public/antigravity-cli/1.6.4-4620199824064512/linux-arm/cli_linux_arm64.tar.gz"
private const val UBUNTU = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"
private const val GOOGLE_HASH = "4ccca64dd7eb8aafcc0513350f4d7f3b46c71c2a71751eca329a0c492b4c59fe627d9e741786dcba0fb02c70143747392eb1380573ce0629690868afee409265"
private const val UBUNTU_HASH = "7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048"
// v1083: keep the existing layout and independently pin both binaries. The new file
// only appears after download + unpack + verification, never by replacing a working CLI.
internal const val ACP_CLI_VERSION = "1.6.4"
internal const val ACP_CLI_FILE = "agy-$ACP_CLI_VERSION"
private const val ARCHIVE_BYTES = 122308845L
private const val AGY_HASH = "b7af02535434b311c945e491d821934880ccb498b888685854239e801c0f9650"
private const val AGY_SIZE = 354898920L
private const val PREVIOUS_HASH = "12ee72800aa6af34334db51f37603a50f4b04c009bb62b1933115978938695ae"
private const val PREVIOUS_SIZE = 344937448L

internal fun acpLoginLink(text: String): String? = Regex("https://[^\\s<>\"'\\u001B]+")
    .findAll(text).map { it.value }.firstOrNull { link ->
        val u = runCatching { URI(link) }.getOrNull() ?: return@firstOrNull false
        // Both supported CLI releases emit /o/oauth2/auth. Keep v2 for existing clients.
        val query = u.query.orEmpty()
        u.scheme == "https" && u.rawAuthority == "accounts.google.com" && u.fragment == null &&
            u.rawPath in setOf("/o/oauth2/auth", "/o/oauth2/v2/auth") &&
            Regex("""(?:^|&)state=[^&]+""").containsMatchIn(query) &&
            !Regex("""(?i)(?:^|[?&;])(?:code|id_token|access_token|refresh_token|client_secret|authorization|code_verifier)=""").containsMatchIn(query)
    }

internal fun acpError(code: Int, msg: String): String = when {
    code == -32000 || "authentication required" in msg.lowercase() -> "请在供应商 → 反重力 ACP 登录 Google 账号"
    code == -32002 -> "官方会话已找不到，请重新连接"
    code == -32601 -> "官方组件不支持该操作，请检查版本"
    code == -32602 -> "反重力无法识别本次请求的选项或附件"
    msg.contains("quota", true) || msg.contains("resource_exhausted", true) -> "反重力额度或请求频率受限（$code）"
    else -> "反重力 ACP 请求失败（$code）"
}

private fun digest(hash: String) = MessageDigest.getInstance(if (hash.length == 128) "SHA-512" else "SHA-256")
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
internal fun acpCopyVerified(input: InputStream, dest: File, hash: String, size: Long, progress: (Long) -> Unit = {}) {
    require(!dest.exists() && size > 0)
    val temp = File.createTempFile("acp-", ".part", dest.parentFile)
    try {
        val md = digest(hash)
        var total = 0L
        val buf = ByteArray(128 * 1024)
        temp.outputStream().use { out ->
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                val count = input.read(buf)
                if (count < 0) break
                total += count
                check(total <= size) { "组件长度不符" }
                out.write(buf,0,count)
                md.update(buf,0,count)
                progress(total)
            }
        }
        check(total == size && md.digest().hex() == hash) { "组件下载不完整或校验不符" }
        check(!dest.exists() && temp.renameTo(dest)) { "组件保存失败" }
    } finally { temp.delete() }
}

// v1072: Android may expose its private data root through a system alias. Resolve ONLY
// that trusted root, never a downloaded file or a child directory controlled by the runtime.
internal fun acpRuntimeBase(noBackup: File): File {
    val folder = noBackup.absoluteFile
    val systemAppRoot = checkNotNull(folder.parentFile).canonicalFile
    // no_backup itself must still be checked, just like the runtime and every child inside it.
    return File(File(systemAppRoot, folder.name), "antigravity-acp/runtime-1.6.0")
}

internal fun checkAcpLocation(file: File) {
    check(file.canonicalFile == file.absoluteFile) { "反重力组件位置异常" }
}

internal fun acpProgram(root: File): File {
    val update = File(root, ACP_CLI_FILE)
    return if (update.exists() || java.nio.file.Files.isSymbolicLink(update.toPath())) update else File(root,"agy")
}

internal fun verifyAgy(file: File) = when (file.name) {
    "agy" -> checkAcpProgram(file, PREVIOUS_SIZE, PREVIOUS_HASH)
    ACP_CLI_FILE -> checkAcpProgram(file, AGY_SIZE, AGY_HASH)
    else -> error("未知的反重力组件")
}

internal fun checkAcpProgram(file: File, expectedSize: Long, expectedHash: String) {
    checkAcpLocation(file)
    check(file.isFile) { "未找到反重力组件" }
    check(file.length() == expectedSize) { "反重力组件不完整" }
    val md = digest(expectedHash)
    file.inputStream().use { source ->
        val buf = ByteArray(256 * 1024)
        while (true) {
            val n = source.read(buf)
            if (n < 0) break
            md.update(buf,0,n)
        }
    }
    check(md.digest().hex() == expectedHash) { "反重力组件内容校验失败" }
}

internal fun unpackGoogle(archive: File, dest: File) {
    // This exact signed-off archive contains just one regular ELF named antigravity.
    DataInputStream(GZIPInputStream(archive.inputStream().buffered())).use { stream ->
        val h = ByteArray(512); stream.readFully(h)
        check(String(h,0,100,Charsets.US_ASCII).trimEnd('\u0000') == "antigravity" && h[156].toInt() == 48)
        val size = String(h,124,12,Charsets.US_ASCII).trim('\u0000', ' ').toLong(8)
        check(size == AGY_SIZE)
        acpCopyVerified(object : FilterInputStream(stream) {
            private var left = size
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left == 0L) return -1
                val n = super.read(b,off,minOf(left,len.toLong()).toInt())
                if (n > 0) left -= n
                return n
            }
        }, dest, AGY_HASH, size)
    }
    check(dest.setExecutable(true,true)) { "无法设置组件的私有执行权限" }
}

private fun download(url: String, hash: String, size: Long, target: File, progress: (Long) -> Unit) {
    val c = URL(url).openConnection() as HttpsURLConnection
    c.connectTimeout = 20000; c.readTimeout = 60000; c.instanceFollowRedirects = false
    c.setRequestProperty("Accept-Encoding", "identity")
    try {
        check(c.responseCode == 200) { "官方下载失败：HTTP ${c.responseCode}" }
        c.inputStream.use { acpCopyVerified(it,target,hash,size,progress) }
    } finally { c.disconnect() }
}

internal fun writeSystemTrust(dest: File) {
    val store = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
    val enc = Base64.getMimeEncoder(64, byteArrayOf(10))
    var count = 0
    dest.bufferedWriter().use { out ->
        for (key in store.aliases()) {
            if (!key.startsWith("system:")) continue
            val cert = store.getCertificate(key) ?: continue
            out.appendLine("-----BEGIN CERTIFICATE-----").appendLine(enc.encodeToString(cert.encoded)).appendLine("-----END CERTIFICATE-----")
            count++
        }
    }
    check(count > 0) { "无法读取安卓系统公开证书" }
}

private fun downloadCli(target: File, progress: (String) -> Unit) {
    download(GOOGLE, GOOGLE_HASH, ARCHIVE_BYTES, target) {
        progress("下载 Google 组件 ${it / 1000000} / ${ARCHIVE_BYTES / 1000000} MB")
    }
}

// Keep the old executable, Ubuntu, profiles, active account and project files in place.
internal fun updateAcp(base: File, progress: (String) -> Unit) {
    val root = File(base, "linux")
    checkAcpLocation(root)
    check(acpProgram(root).name == "agy" && File(root,"agy").isFile) { "请重新检查组件状态" }
    check(root.usableSpace > 530_000_000L) { "请先留出至少 530 MB 可用空间" }
    val stage = File(checkNotNull(base.parentFile), "update-" + java.util.UUID.randomUUID())
    check(stage.mkdir())
    try {
        val archive = File(stage, "google.tar.gz")
        downloadCli(archive, progress)
        progress("校验 Google 组件…")
        val candidate = File(stage, ACP_CLI_FILE)
        unpackGoogle(archive, candidate)
        activateAcpUpdate(root, candidate)
    } finally {
        // Only the scratch space created by this update. Not the old program or account.
        if (stage.isDirectory) stage.deleteRecursivelyNoFollow()
    }
}

internal fun activateAcpUpdate(root: File, candidate: File) {
    checkAcpLocation(root)
    check(candidate.name == ACP_CLI_FILE)
    verifyAgy(candidate)
    check(acpProgram(root).name == "agy" && File(root, "agy").isFile) { "组件状态已经变化" }
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    check(candidate.renameTo(File(root, ACP_CLI_FILE))) { "无法启用新版组件，原版仍在" }
}

internal fun installAcp(base: File, progress: (String) -> Unit) {
    checkAcpLocation(base)
    check(!base.exists()) { "组件已经安装" }
    val parent = checkNotNull(base.parentFile); parent.mkdirs()
    check(parent.usableSpace > 850_000_000L) { "请先留出至少 850 MB 可用空间" }
    val stage = File(parent,"install-" + java.util.UUID.randomUUID()); check(stage.mkdir())
    try {
        val ubuntu = File(stage,"ubuntu.tar.gz"); val agy = File(stage,"google.tar.gz")
        download(UBUNTU, UBUNTU_HASH, 29865086, ubuntu) { progress("准备独立环境 ${it / 1000000} / 30 MB") }
        downloadCli(agy, progress)
        progress("校验并安装到独立目录…")
        val root = File(stage,"linux")
        unpackAcpUbuntu(ubuntu, root)
        unpackGoogle(agy, File(root, ACP_CLI_FILE))
        writeSystemTrust(File(root,"system-ca.pem"))
        check(File(root,"projects").mkdir())
        check(ubuntu.delete() && agy.delete())
        check(!base.exists() && stage.renameTo(base)) { "组件无法启用" }
    } finally {
        // Only this invocation's uninstalled scratch directory; never the active runtime or a user workspace.
        if (stage.isDirectory) stage.deleteRecursivelyNoFollow()
    }
}
