package me.rerere.workspace

import java.io.File
import java.security.MessageDigest

/** v1071: the caller owns a NEW private directory; never install over the user's workspace. */
fun unpackAcpUbuntu(archive: File, newRoot: File) {
    val hash = MessageDigest.getInstance("SHA-256")
    archive.inputStream().buffered().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val size = input.read(buf)
            if (size < 0) break
            hash.update(buf, 0, size)
        }
    }
    check(hash.digest().joinToString("") { "%02x".format(it) } ==
        "7b2dced6dd56ad5e4a813fa25c8de307b655fdabc6ea9213175a92c48dabb048") { "Ubuntu 校验失败" }
    check(newRoot.mkdir()) { "新运行目录不可用" }
    RootfsInstaller(WorkspaceManager(newRoot)).extractTar(archive, newRoot, RootfsInstaller.ArchiveFormat.TAR_GZ) { }
    check(WorkspaceManager.isUsableRootfs(newRoot)) { "独立运行环境不完整" }
    RootfsPatcher().patch(newRoot)
}
