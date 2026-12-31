package me.rerere.rikkahub.data.acp

import java.io.IOException
import java.net.URI
import kotlinx.coroutines.*

internal enum class AcpAuthStep(val label: String) {
    STATUS("检查登录状态"), LOGOUT("退出账号"), LOGIN("申请登录"), SUBMIT("确认登录"),
}

// Deliberately not a data class: never put a login URL or a pasted code in toString or logs.
internal class AcpPrompt(val link: String) {
    val answer = CompletableDeferred<String>()
    fun submit(value: String): Boolean {
        val clean = value.trim()
        return clean.isNotEmpty() && clean.none { it == '\n' || it == '\r' } && answer.complete(clean)
    }
}

internal class AcpAuthFailure(message: String, val verification: String? = null) : IllegalStateException(message)

private val officialLink = Regex("""https://[^\s<>"'\\\u001b]+""")
private val sensitiveQuery = Regex("""(?i)(?:^|[?&;])(?:code|id_token|access_token|refresh_token|client_secret|authorization|code_verifier|state)=""")

// Verification is a separate action. Never treat the original OAuth URL, an arbitrary
// link in an error, or a localhost callback with a code as the verification destination.
internal fun acpVerificationLink(text: String): String? {
    val clean = text.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
    return officialLink.findAll(clean).map { it.value.trimEnd('.',',',')',']','}') }.firstOrNull { link ->
        val url = runCatching { URI(link) }.getOrNull() ?: return@firstOrNull false
        val host = url.host ?: return@firstOrNull false
        if (url.scheme != "https" || url.rawAuthority != host || url.fragment != null ||
            url.rawPath != url.path || sensitiveQuery.containsMatchIn(url.query.orEmpty())) return@firstOrNull false
        when (host) {
            "accounts.google.com" -> url.path in setOf("/signin/continue", "/v3/signin/confirm", "/signin/verify")
            "myaccount.google.com" -> url.path in setOf("/age-verification", "/identity-verification")
            "antigravity.google" -> url.path in setOf("/verify", "/verify/", "/account/verify")
            else -> false
        }
    }
}

internal fun acpAuthFailure(
    step: AcpAuthStep, exit: Int?, text: String, fallback: String = "官方组件未提供可识别的原因",
): AcpAuthFailure {
    val low = officialLink.replace(text, "").lowercase()
    fun http(status: Int) = Regex("""(?m)(?:^\s*|\b(?:http(?:/[\d.]+)?|status(?: code)?|error|code)[\s"=:]+)$status\b""").containsMatchIn(low)
    fun has(vararg words: String) = words.any { it in low }
    val verify = has("validation_required", "verification_required", "verify your account", "verification required",
        "account verification", "validation_url", "validationurl", "verify your identity", "verify your age")
    val reason = when {
        has("state mismatch", "state does not match", "invalid state parameter") -> "登录页面与本次请求不匹配，请用本次新打开的网页重新授权"
        has("invalid_grant", "invalid authorization code", "code expired", "code has expired", "code was already redeemed", "missing authorization code") -> "授权码无效、过期或已使用，请重新获取一次"
        verify -> "Google 要求额外验证，请在官方网页完成验证后重新登录"
        has("not eligible", "ineligible", "eligibility", "unsupported region", "not available in your country") -> "Google 未确认此账号的使用资格，请在官方页面检查账号和地区"
        has("no space left", "disk quota exceeded") -> "可用空间不足，无法保存登录"
        low.lineSequence().any { line ->
            "permission denied" in line && Regex("""\b(open|mkdir|write|rename)\s+[^\n]+:\s*permission denied""").containsMatchIn(line)
        } ||
            has("keyring", "secret service", "failed to store", "failed to save", "permission denied: open", "read-only file system") -> "组件无法读取或保存登录信息"
        has("invalid_client", "unauthorized_client", "invalid_scope", "unsupported version", "no longer supported", "outdated version", "update required") -> "Google 未接受当前组件或授权范围，请检查组件更新"
        http(403) || has("access_denied", "permission_denied", "permission denied", "forbidden", "access denied") -> "Google 拒绝了本次授权，请检查账号权限"
        http(401) || has("unauthenticated", "unauthorized") -> "Google 未接受本次登录，请重新授权"
        http(429) || has("too many requests", "resource_exhausted") -> "请求过于频繁或已达限额，请稍后再试"
        http(500) || http(502) || http(503) || http(504) || has("service unavailable") -> "Google 服务暂时不可用，请稍后再试"
        has("x509:", "certificate", "tls handshake failure") -> "连接证书校验失败，请检查设备时间和网络"
        has("no such host", "dial tcp: lookup", "temporary failure in name resolution", "dns lookup") -> "无法解析 Google 的域名，请检查当前网络的 DNS 设置"
        has("timeout", "timed out", "deadline exceeded") -> "连接 Google 超时，请稍后再试"
        has("network is unreachable", "connection refused", "connection reset", "network error", "dial tcp", "unexpected eof") -> "连接 Google 失败，请检查当前网络"
        has("token exchange", "exchanging token", "exchange authorization code") -> "授权码未能换成登录凭据"
        has("loadcodeassist", "load code assist", "onboarduser", "onboarding") -> "Google 未能完成账号开通或资格检查"
        else -> fallback
    }
    // Only explicitly classified, local wording leaves here. No raw output, email, link or code.
    val target = if (verify && reason.startsWith("Google 要求额外验证")) acpVerificationLink(text) else null
    val suffix = exit?.let { "（$it）" }.orEmpty()
    return AcpAuthFailure("${step.label}失败：$reason$suffix", target)
}

internal fun acpStatus(exit: Int, text: String): Boolean {
    if (exit == 0) return true
    if (exit == 1 && text.lineSequence().any {
            it.substringBefore(';').trim().equals("Error: not signed in", ignoreCase = true)
        }) return false
    throw acpAuthFailure(AcpAuthStep.STATUS, exit, text)
}

/** One reader, one short-lived buffer. Keep draining AFTER submission, including the
 * last line right before EOF. Bounded even when the program emits large diagnostics. */
internal class AcpAuthOutput {
    private val tail = StringBuilder()
    @Volatile var link: String? = null
        private set
    @Synchronized fun feed(chunk: String) {
        tail.append(chunk)
        if (tail.length > 65536) tail.delete(0,tail.length-32768)
        if (link != null) return
        val found = acpLoginLink(tail.toString()) ?: return
        if (!tail.endsWith(found)) link = found
    }
    fun failure(step: AcpAuthStep, exit: Int?, complete: Boolean = true): AcpAuthFailure {
        val text = diagnostic()
        // Never offer a half-read verification address, even if an incomplete URL parses.
        val lines = if (complete) text else text.substringBeforeLast('\n', "")
        val fallback = when {
            exit == null && step == AcpAuthStep.LOGIN -> "等待 Google 登录地址超时，请重试"
            !complete -> "读取官方组件结果时连接中断"
            exit == null -> "官方组件等待超时，请重新检查登录状态"
            else -> "官方组件未提供可识别的原因"
        }
        return acpAuthFailure(step, exit, lines, fallback)
    }
    fun status(exit: Int) = acpStatus(exit, diagnostic())
    fun email() = me.rerere.rikkahub.data.ai.account.acpAccountEmail(diagnostic())
    @Synchronized private fun diagnostic(): String {
        val text = tail.toString()
        return link?.let { text.replace(it, "") } ?: text
    }
}

// v1083: read to EOF before reporting failure. This coroutine owns one subprocess and
// one prompt; tapping an old form can never feed a subsequent login.
internal suspend fun acpRunAccount(
    child: AcpChild, step: AcpAuthStep, addressTimeoutMillis: Long = 90_000,
    onPrompt: (AcpPrompt?) -> Unit = {},
): Boolean = acpRunAccountReporting(child, step, addressTimeoutMillis, {}, onPrompt)

internal suspend fun acpRunAccountReporting(
    child: AcpChild, step: AcpAuthStep, addressTimeoutMillis: Long = 90_000,
    onEmail: (String) -> Unit,
    onPrompt: (AcpPrompt?) -> Unit = {},
): Boolean =
    child.use {
        withContext(Dispatchers.IO) {
            val process = child.process
            val output = AcpAuthOutput()
            val drain = async {
                try {
                    process.inputStream.reader().use { reader ->
                        val buffer = CharArray(2048)
                        while (isActive) {
                            val n = reader.read(buffer)
                            if (n < 0) break
                            output.feed(String(buffer, 0, n))
                        }
                    }
                    true
                } catch (_: IOException) {
                    ensureActive()
                    false
                }
            }
            var prompt: AcpPrompt? = null
            var phase = step
            var writer: Deferred<Boolean>? = null
            try {
                var reply: String? = null
                if (step == AcpAuthStep.LOGIN) {
                    val deadline = System.nanoTime() + addressTimeoutMillis * 1_000_000L
                    while (process.isAlive && !drain.isCompleted) {
                        ensureActive()
                        val link = output.link
                        if (link == null) {
                            if (System.nanoTime() >= deadline) {
                                throw output.failure(phase, null, complete = false)
                            }
                        } else {
                            val form = prompt ?: AcpPrompt(link).also { prompt = it; onPrompt(it) }
                            if (form.answer.isCompleted) {
                                reply = form.answer.await()
                                phase = AcpAuthStep.SUBMIT
                                onPrompt(null)
                                break
                            }
                        }
                        delay(80)
                    }
                }
                ensureActive()
                // An OS pipe may block. Keep the owning coroutine free to destroy the child
                // on stop, even while a separate IO worker is waiting for the pipe.
                val answer = reply
                writer = async {
                    try {
                        if (answer == null) process.outputStream.close()
                        else process.outputStream.bufferedWriter().use { it.write(answer); it.newLine(); it.flush() }
                        true
                    } catch (_: IOException) {
                        ensureActive()
                        false
                    }
                }
                val sent = withTimeoutOrNull(5_000) { writer.await() } == true
                // A program may close stdin BEFORE reporting its actual refusal. Drain that
                // refusal, instead of hiding the actionable reason behind a broken pipe.
                // Use the normal exit budget. EOF can precede process shutdown by seconds;
                // even at the deadline, retain safe diagnostics that arrived before it.
                val exit = process.awaitExit(if (step == AcpAuthStep.LOGIN) 90 else 45)
                val complete = withTimeoutOrNull(3_000) { drain.await() } == true
                if (exit == null || !complete) throw output.failure(phase,exit,complete)
                if (step == AcpAuthStep.STATUS) {
                    val signedIn = output.status(exit)
                    if (signedIn) output.email()?.let(onEmail)
                    return@withContext signedIn
                }
                if (exit != 0) throw output.failure(phase,exit)
                if (step == AcpAuthStep.LOGIN && (!sent || reply == null)) {
                    throw AcpAuthFailure("未能确认本次授权码已提交，请重新登录")
                }
                true
            } finally {
                writer?.cancel()
                prompt?.answer?.cancel()
                child.close()
                drain.cancel()
            }
        }
    }
