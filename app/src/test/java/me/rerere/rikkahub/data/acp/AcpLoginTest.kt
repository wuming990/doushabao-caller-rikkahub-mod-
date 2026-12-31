package me.rerere.rikkahub.data.acp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class AcpLoginTest {
    private val link = "https://accounts.google.com/o/oauth2/v2/auth?state=example"
    private val verify = "https://accounts.google.com/signin/continue?sarp=example"
    private fun failure(msg: String) = acpAuthFailure(AcpAuthStep.SUBMIT, 1, msg)
    private fun detail(msg: String) = failure(msg).message.orEmpty()

    @Test fun callbackFromDifferentBrowserRound() {
        assertTrue(detail("Error: oauth callback state mismatch").contains("不匹配"))
    }
    @Test fun networkLookupInTokenExchange() {
        val text = detail("Error: token exchange failed: Post https://oauth2.googleapis.com/token: dial tcp: lookup oauth2.googleapis.com: network is unreachable")
        assertTrue(text.contains("域名")); assertFalse(text.contains("https:"))
    }
    @Test fun invalidGrantIsNotReportedAsOffline() {
        val msg = detail("token exchange failed: invalid_grant")
        assertTrue(msg.contains("授权码")); assertFalse(msg.contains("网络"))
    }
    @Test fun policyIsNotCalledIncorrectCode() {
        val msg = detail("INVALID_ARGUMENT: 403 PERMISSION_DENIED scope not allowed")
        assertTrue("拒绝" in msg); assertFalse("授权码错误" in msg)
    }
    @Test fun ineligiblePlanOffersAccountChange() {
        assertTrue("资格" in detail("403: account is not eligible for Antigravity"))
    }
    @Test fun tlsIsDifferentFromTimeout() {
        assertTrue("证书" in detail("token exchange failed: x509: certificate signed by unknown authority"))
        assertTrue("超时" in detail("context deadline exceeded"))
    }
    @Test fun congestionIsNotAnAccountSuspension() {
        assertTrue("频繁" in detail("HTTP 429 Too Many Requests"))
        assertTrue("服务" in detail("HTTP 503 Service Unavailable"))
    }
    @Test fun localCredentialStoreIsDistinct() {
        assertTrue("保存" in detail("failed to store credentials in keyring"))
        assertTrue("空间" in detail("failed to store credentials: no space left on device"))
    }
    @Test fun upgradeMessageOnlyForObsoleteProgram() {
        assertTrue("更新" in detail("client version is no longer supported"))
        assertFalse("更新" in detail("http status 400"))
    }
    @Test fun safeFallbackIncludesStepAndActualExitWithoutEcho() {
        val msg=acpAuthFailure(AcpAuthStep.SUBMIT, 17, "user@example.invalid PRIVATE_TOKEN value /private/me $link").message!!
        assertTrue("确认登录" in msg && "17" in msg)
        assertTrue(listOf("@", "PRIVATE", "value", "https", "private", "网络").none(msg::contains))
    }
    @Test fun userVerificationIsNotOrdinaryDenial() {
        val e = failure("403 PERMISSION_DENIED: VALIDATION_REQUIRED please verify your account. $verify")
        assertTrue("验证" in e.message!!); assertEquals(verify,e.verification)
        assertFalse(e.toString().contains("sarp"))
    }
    @Test fun googleJsonEscapesInValidationLink() {
        val e=failure("""{"reason":"VALIDATION_REQUIRED","validation_url":"https:\/\/accounts.google.com\/signin\/continue?sarp=a\u0026lang=zh"}""")
        assertEquals("https://accounts.google.com/signin/continue?sarp=a&lang=zh", e.verification)
    }
    @Test fun refusesWrongHostAndUnsafeLinks() {
        for(link in listOf("https://accounts.google.com.evil.example/signin/continue", "https://evil.example@accounts.google.com/signin/continue",
            "https://accounts.google.com:8888/signin/continue", "http://accounts.google.com/signin/continue", "https://accounts.google.com/signin/continue#access_token=test",
            "https://accounts.google.com/o/oauth2/v2/auth?state=only", "https://accounts.google.com/signin/continue?code=sample",
            "https://accounts.google.com/signin/continue?access_token=example", "https://accounts.google.com/signin/continue?%63ode=sample",
            "https://accounts.google.com/redirect?url=https://evil.example")) {
            assertNull(link,failure("VALIDATION_REQUIRED $link").verification)
        }
    }
    @Test fun noInventedVerificationLink() {
        assertNull(failure("403 VALIDATION_REQUIRED").verification)
        assertNull(failure("403 signed out. $verify").verification)
    }
    @Test fun notSignedInRequiresRealStatusResult() {
        assertTrue(acpStatus(0,""));assertFalse(acpStatus(1,"Error: not signed in; run 'agy-1.6.4 login' to sign in"))
        for (code in listOf(1,2,137)) assertThrows(AcpAuthFailure::class.java) {acpStatus(code,"Error: broken keyring")}
    }
    @Test fun splitLoginUrlRequiresEndAndDoesNotReappearAfterReply() {
        val out=AcpAuthOutput()
        out.feed("Browser: "+link.dropLast(3)); assertNull(out.link)
        out.feed(link.takeLast(3)+"\nPaste the authorization code"); assertEquals(link,out.link)
        out.feed("\n$verify\n");assertEquals(link,out.link)
    }
    @Test fun newerTailDoesNotLoseFinalErrorOrExposeSecrets() {
        val out=AcpAuthOutput(); out.feed("PLACEHOLDER".repeat(12000));out.feed("\nerror: invalid_grant")
        assertTrue("授权码" in out.failure(AcpAuthStep.SUBMIT,1).message!!)
        assertFalse(out.toString().contains("PLACEHOLDER"))
    }
    @Test fun oldPromptCannotSubmitIntoNextLoginOrLeakInText() {
        val old=AcpPrompt(link);val current=AcpPrompt(link)
        assertFalse(old.submit("   "));assertFalse(old.submit("a\nb"));assertTrue(old.submit(" x "))
        assertFalse(old.submit("y")); assertFalse(current.answer.isCompleted)
        assertFalse(old.toString().contains("state="))
    }

    @Test fun unrelatedNumericTextCannotTurnALoginErrorIntoWrongStatus() {
        assertTrue("证书" in detail("E1225 12:23:44.401403 token exchange failed: x509: certificate expired"))
        assertTrue("域名" in detail("dial tcp: lookup example.invalid: local port 42901: no such host"))
    }
    @Test fun preLoginVerificationIsNotTheOAuthLink() {
        val out=AcpAuthOutput();out.feed("Error: 403 VALIDATION_REQUIRED $verify\n")
        assertNull(out.link);assertEquals(verify, out.failure(AcpAuthStep.LOGIN,1).verification)
    }
    @Test fun preservesValidationWhenNoLinkIsSafe() {
        val e=failure("403 VALIDATION_REQUIRED https://example.invalid/verify")
        assertNull(e.verification); assertTrue("验证" in e.message!!)
    }
    @Test fun detectsTheRealStatusEvenWhenAnErrorMentionsALoginUrl() {
        val out=AcpAuthOutput();out.feed("Error: oauth callback state mismatch $link\n")
        assertTrue("不匹配" in out.failure(AcpAuthStep.LOGIN,1).message!!)
    }
    @Test fun unknownRuntimeStateIsNotSignedOutByGuessing() {
        assertThrows(AcpAuthFailure::class.java){acpStatus(1,"Error: not signed incorrectly: malformed output")}
    }
    @Test fun repeatedSignInFailuresNeverReopenAnotherAccountsCredentials()=test {
        val a=profiles.prepare();profiles.activate(a)
        val ac=account("logout" to Cli(0,"ok"),off(), login(1,"invalid_grant"), login(0,"success"),on())
        ac.signOut();assertNull(profiles.active())
        assertTrue(runCatching { ac.signIn { it?.submit("sample") } }.exceptionOrNull() is AcpAuthFailure)
        assertNull(profiles.active()); assertFalse(ac.status())
        ac.signIn { it?.submit("sample") }; assertNotNull(profiles.active()); assertNotEquals(a, profiles.active())
    }

    // The only fake is the external process. It emits errors AFTER receiving input,
    // just like agy; the real reader, child lifetime, profile switch and status run here.
    private open class Cli(val rc:Int, val tail:String, val initial:String=""): Process() {
        val stopped=AtomicBoolean(false)
        private val pipe=PipedInputStream(8192)
        private val stdout=PipedOutputStream(pipe)
        private val stdin=object:ByteArrayOutputStream(){
            override fun close(){
                if(!stopped.get()) finish(if (toString("UTF-8")=="sample\n") tail else "wrong stdin")
            }
        }
        init { if(initial.isEmpty()) finish(tail) else {stdout.write(initial.toByteArray());stdout.flush()} }
        fun endOutput(s:String){stdout.write(s.toByteArray());stdout.close()}
        fun finish(s:String){endOutput(s);stopped.set(true)}
        override fun getInputStream():java.io.InputStream=pipe
        override fun getOutputStream():java.io.OutputStream=stdin
        override fun getErrorStream()=ByteArrayInputStream(byteArrayOf())
        override fun waitFor()=rc
        override fun waitFor(timeout:Long,unit:TimeUnit)=stopped.get()
        override fun exitValue()=if(stopped.get()) rc else throw IllegalThreadStateException()
        override fun destroy(){if(stopped.compareAndSet(false,true)) stdout.close()}
        override fun isAlive()=!stopped.get()
    }
    private val base=createTempDirectory().toFile().canonicalFile
    private val profiles=AcpProfiles(base)
    private fun account(vararg steps:Pair<String,Cli>):AcpAccounts {
        val queue=java.util.ArrayDeque(steps.toList())
        return AcpAccounts(profiles,{folder, args ->
            assertTrue(folder.resolve("home").isDirectory)
            val (expected,proc)=queue.removeFirst();assertEquals(expected,args.joinToString(" "));AcpChild(proc)
        },{})
    }
    private fun login(rc:Int, msg:String) = "login --no-browser" to Cli(rc,msg, "$link\nPaste the authorization code:")
    private fun off() = "login --status" to Cli(1,"Error: not signed in; run 'agy login' to sign in")
    private fun on() = "login --status" to Cli(0,"logged in")
    private fun test(block:suspend CoroutineScope.()->Unit) = runBlocking { withTimeout(7000, block) }
    @Test fun freshLoginActivatesOnlyAfterSuccessfulRecheck()=test {
        val ac=account(login(0,"welcome"),on()); assertFalse(ac.status())
        ac.signIn { if(it!=null){ assertNull(profiles.active());it.submit("sample") } }
        assertNotNull(profiles.active());assertEquals(1,base.resolve("profiles").list()!!.size)
    }
    @Test fun checkFailureDoesNotSwitchProfile()=test {
        val e=runCatching {account(login(0,"ok"),off()).signIn { it?.submit("sample") }}.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("保存"));assertNull(profiles.active())
    }
    @Test fun lateOfficialErrorSurvivesInputAndProcessExit()=test {
        val e=runCatching { account(login(1,"Error: state mismatch")).signIn { it?.submit("sample") } }.exceptionOrNull()
        assertTrue(e is AcpAuthFailure && "不匹配" in e.message!!); assertNull(profiles.active())
    }
    @Test fun lateVerificationKeepsActionButDoesNotExposeText()=test {
        val e=runCatching {account(login(1,"403 VALIDATION_REQUIRED $verify")).signIn { it?.submit("sample") }}.exceptionOrNull()
        assertEquals(verify,(e as AcpAuthFailure).verification);assertFalse(e.message!!.contains("sarp"))
    }
    @Test fun failedBeforeFirstLinkIsNotFailedCode()=test {
        val e=runCatching {account("login --no-browser" to Cli(19,"unrecognized")).signIn {fail()} }.exceptionOrNull()
        assertTrue(e is AcpAuthFailure && "申请登录" in e.message!! && "19" in e.message!!)
    }
    @Test fun logoutAndSignInAvoidInterimAccountAndKeepOldFolders()=test {
        val old=profiles.prepare();profiles.activate(old)
        val ac=account("logout" to Cli(0,"ok"),off(),login(0,"welcome"),on());ac.signOut()
        assertNull(profiles.active());assertEquals(1,base.resolve("profiles").list()!!.size)
        ac.signIn { it?.submit("sample") };assertNotEquals(old,profiles.active());assertTrue(old.isDirectory)
        assertEquals(2,base.resolve("profiles").list()!!.size)
    }
    @Test fun logoutFailureKeepsOriginalSelection()=test {
        val old=profiles.prepare();profiles.activate(old)
        val e=runCatching {account("logout" to Cli(1,"network is unreachable")).signOut()}.exceptionOrNull()
        assertTrue(e is AcpAuthFailure); assertEquals(old,profiles.active())
    }
    @Test fun logoutCommandSuccessButStillLoggedInIsNotSuccess()=test {
        val old=profiles.prepare(); profiles.activate(old)
        assertTrue(runCatching {account("logout" to Cli(0,"ok"),on()).signOut()}.isFailure)
        assertEquals(old,profiles.active())
    }
    @Test fun unchangedSignedInAccountNotSwitchedOnLoginClick()=test {
        val old=profiles.prepare();profiles.activate(old)
        val e=runCatching {account(on()).signIn {fail()} }.exceptionOrNull()
        assertTrue(e is IllegalStateException);assertEquals(old,profiles.active());assertEquals(1,base.resolve("profiles").list()!!.size)
    }
    @Test fun failedAttemptDoesNotDisplaceActiveProfile()=test {
        val old=profiles.prepare(); profiles.activate(old)
        val e=runCatching {account(off(),login(1,"invalid_grant")).signIn {it?.submit("sample")}}.exceptionOrNull()
        assertTrue(e is AcpAuthFailure);assertEquals(old,profiles.active())
    }
    @Test fun cancellationPreservesSelectionAndClosesWaitingChild()=test {
        val cli=login(1,"cancelled");val ac=account(cli);val ready=CompletableDeferred<Unit>()
        val job=launch { ac.signIn { if(it!=null) ready.complete(Unit) } }; ready.await();job.cancelAndJoin()
        assertTrue(job.isCancelled); assertTrue(cli.second.stopped.get());assertNull(profiles.active())
    }

    @Test fun verificationOrDiagnosticAddressNeverBecomesALogin() {
        val invalid=listOf("$verify&code=sample", "https://antigravity.google/verify", "https://accounts.google.com/redirect?state=a", "$link&access_token=abc")
        invalid.forEach { wrong -> assertNull(acpLoginLink(wrong)); val o=AcpAuthOutput();o.feed("$wrong\n");assertNull(o.link) }
    }
    @Test fun firstVerificationCannotMaskActualLoginThatFollows() {
        val o=AcpAuthOutput();o.feed("$verify\n");o.feed(link.dropLast(2));assertNull(o.link)
        o.feed(link.takeLast(2)+"\n");assertEquals(link,o.link)
    }
    @Test fun officialLegacyAndUpdatedLoginPath() {
        val auth="https://accounts.google.com/o/oauth2/auth?client_id=example&state=x&response_type=code"
        assertEquals(auth,acpLoginLink("https://antigravity.google/learn\n$auth\n"))
    }
    @Test fun goLogLocationDoesNotMeanPolicyRefusal() {
        assertTrue("域名" in detail("oauth.go:403] token exchange failed: lookup oauth2.googleapis.com: no such host"))
        assertTrue("保存" in detail("open /root/.local/config: permission denied"))
    }
    @Test fun lostOutputWithZeroExitCannotGrantStatus()=test {
        profiles.activate(profiles.prepare())
        val pipe=object:Cli(0,"") { override fun getInputStream()=object:java.io.InputStream(){
            override fun read():Int=throw java.io.IOException("example")
        } }
        val e=runCatching {account("login --status" to pipe).status()}.exceptionOrNull()
        assertTrue(e is AcpAuthFailure && "读取" in e.message!!)
    }
    @Test fun outputBreakDoesNotLeakOrSilentlyReturnLoggedOut()=test {
        profiles.activate(profiles.prepare())
        val pipe=object:Cli(1,"") { override fun getInputStream()=object:java.io.InputStream(){
            override fun read():Int=throw java.io.IOException("private-value")
        } }
        val e=runCatching {account("login --status" to pipe).status()}.exceptionOrNull()
        assertTrue(e is AcpAuthFailure && "读取" in e.message!! && "private-value" !in e.message!!)
    }
    @Test fun writePipeBreakWaitsForActualValidationResult()=test {
        val failed=CompletableDeferred<Unit>()
        val pipe=object:Cli(1,"", "$link\n") { override fun getOutputStream()=object:java.io.OutputStream(){
            override fun write(value:Int){failed.complete(Unit); throw java.io.IOException("already closed")}
        } }
        launch { failed.await(); delay(150);if(pipe.isAlive) pipe.finish("VALIDATION_REQUIRED $verify") }
        val e=runCatching {account("login --no-browser" to pipe).signIn{it?.submit("sample")}}.exceptionOrNull()
        assertTrue(e is AcpAuthFailure);assertEquals(verify,(e as AcpAuthFailure).verification);assertNull(profiles.active())
    }
    @Test fun stoppingDuringStalledWriteUnblocksChildBeforeJoin()=test {
        val writing=CompletableDeferred<Unit>();val released=java.util.concurrent.CountDownLatch(1)
        val pipe=object:Cli(1,"", "$link\n") {
            override fun getOutputStream()=object:java.io.OutputStream(){
                override fun write(value:Int){writing.complete(Unit); released.await(2,TimeUnit.SECONDS);throw java.io.IOException("closed")}
            }
            override fun destroy(){released.countDown();super.destroy()}
        }
        val job=launch {account("login --no-browser" to pipe).signIn{it?.submit("sample")}}
        try {writing.await();job.cancel();assertTrue(withTimeoutOrNull(1000L){job.join();true}==true);assertTrue(pipe.stopped.get())}
        finally { released.countDown(); job.cancelAndJoin() }
        assertNull(profiles.active())
    }

    @Test fun browserInstructionIsNotAFileAccessFailure() {
        val out=AcpAuthOutput();out.feed("Open $link\nPaste the authorization code: ")
        out.feed("\nError: HTTP 403 Permission denied")
        val msg=out.failure(AcpAuthStep.SUBMIT,1).message!!
        assertTrue(msg, "拒绝" in msg && "保存" !in msg)
    }
    @Test fun timeoutRetainsCompleteErrorButNeverOffersHalfALink() {
        val output=AcpAuthOutput();output.feed("VALIDATION_REQUIRED\n$verify")
        assertEquals(verify,output.failure(AcpAuthStep.SUBMIT,null,true).verification)
        assertNull(output.failure(AcpAuthStep.SUBMIT,null,false).verification)
        assertTrue("验证" in output.failure(AcpAuthStep.SUBMIT,null,false).message!!)
    }
    @Test fun completeVerificationSurvivesDelayedChildExitAfterBrokenPipe()=test {
        val failed=CompletableDeferred<Unit>()
        val pipe=object:Cli(1,"", "$link\n") {
            override fun getOutputStream()=object:java.io.OutputStream(){
                override fun write(value:Int){failed.complete(Unit);throw java.io.IOException("already closed")}
            }
        }
        val finish=launch {
            failed.await(); delay(60); if(pipe.isAlive) pipe.endOutput("VALIDATION_REQUIRED $verify\n")
            delay(3600); pipe.stopped.set(true)
        }
        val e=runCatching { account("login --no-browser" to pipe).signIn {it?.submit("sample")} }.exceptionOrNull()
        finish.join(); assertTrue(e is AcpAuthFailure);assertEquals(verify,(e as AcpAuthFailure).verification)
        assertNull(profiles.active())
    }

    private suspend fun preLoginTimeout(lines:String): Throwable? {
        val process=Cli(1,"",lines)
        return runCatching {
            acpRunAccount(AcpChild(process),AcpAuthStep.LOGIN, addressTimeoutMillis=800) { fail("No sign-in URL was offered") }
        }.exceptionOrNull().also { assertTrue(process.stopped.get()) }
    }
    @Test fun firstAddressTimeoutPreservesCompleteVerification()=test {
        val e=preLoginTimeout("403 VALIDATION_REQUIRED $verify\n")
        assertTrue(e is AcpAuthFailure);assertEquals(verify,(e as AcpAuthFailure).verification)
    }
    @Test fun firstAddressTimeoutCannotOpenIncompleteVerification()=test {
        val e=preLoginTimeout("403 VALIDATION_REQUIRED\n$verify")
        assertTrue(e is AcpAuthFailure);assertNull((e as AcpAuthFailure).verification)
        assertTrue("验证" in e.message!!)
    }
    @Test fun firstAddressTimeoutWithoutDiagnosticSaysWhichStepTimedOut()=test {
        val e=preLoginTimeout("waiting\n")
        assertTrue(e is AcpAuthFailure && "超时" in e.message!! && "登录" in e.message!!)
    }

    @Test fun verifiedProfileSavesOnlySuccessfulStatusEmail()=test {
        val ac=account(login(0,"welcome other@test.example"),"login --status" to Cli(0,"Signed in as me@test.example (Google OAuth).\n"))
        ac.signIn { it?.submit("sample") }
        assertEquals("me@test.example",AcpProfiles(base).roster().selected()?.email)
    }
}
