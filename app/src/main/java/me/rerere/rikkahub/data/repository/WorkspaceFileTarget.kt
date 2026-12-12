package me.rerere.rikkahub.data.repository

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import java.security.MessageDigest

// File authority only: never hash passwords, private keys or their ciphertext. Length-prefix each field.
private fun targetDigest(vararg parts: String?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (value in parts) {
        val bytes = value?.toByteArray(Charsets.UTF_8)
        val n = bytes?.size ?: -1
        for (shift in listOf(24,16,8,0)) digest.update((n ushr shift).toByte())
        if (bytes != null) digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it) }
}

internal fun canonicalLocalFileTarget(id: String): String = "L" + targetDigest(id,id)
internal fun WorkspaceEntity.fileTargetIdentity(): String? {
    if (type == "LOCAL") return "L" + targetDigest(id, root)
    if (!isSsh()) return null
    val c = sshSettings() ?: return null
    val jump = c.jumpHost
    return "S" + targetDigest(id, root, c.host, c.port.toString(), c.username, me.rerere.workspace.ssh.SshWorkspaceBackend.layoutOf(c.remoteDir).workspaceDir,
        c.hostKey?.type, c.hostKey?.key, jump?.host, jump?.port?.toString(), jump?.username,
        jump?.hostKey?.type, jump?.hostKey?.key)
}

/** Opt-in for an explicit agent follow-up only. Every read/write of an edit checks its own
 * immutable row and hands that very row to backendOf; never re-resolve the ID after checking. */
internal class BoundFileOperation(val id: String, val target: String, val onTargetMismatch: suspend () -> Unit = {}, val stillBound: suspend () -> Boolean) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BoundFileOperation>
}
// The SSH library performs connection setup, channel opening and its one permitted retry
// synchronously on an I/O worker. Re-read the live permit before each new attempt/file operation.
internal suspend fun WorkspaceEntity.sshAttemptGuard(): (() -> Unit)? {
    if (!isSsh()) return null
    val context = currentCoroutineContext()
    val permit = context[BoundFileOperation] ?: return null
    val parent = context[kotlinx.coroutines.Job] ?: return { error("文件操作已结束") }
    return { kotlinx.coroutines.runBlocking(parent) {
        check(permit.stillBound()) { "工作区已变化，未在原服务器重新发起文件操作。" }
    } }
}
internal suspend fun WorkspaceEntity.checkFileOperation(): WorkspaceEntity {
    val permit = currentCoroutineContext()[BoundFileOperation] ?: return this
    val sameTarget = id == permit.id && fileTargetIdentity() == permit.target
    if (!sameTarget) permit.onTargetMismatch()
    check(sameTarget && permit.stillBound()) { "工作区绑定或实际文件位置已变化，未进行本次文件操作。" }
    return this
}

/** Observing a missing row is observing a change, even if the same ID reappears later. */
internal suspend fun WorkspaceEntity?.checkedAgentFileRow(): WorkspaceEntity? {
    if (this != null) return checkFileOperation()
    kotlinx.coroutines.currentCoroutineContext()[BoundFileOperation]?.onTargetMismatch?.invoke()
    return null
}
