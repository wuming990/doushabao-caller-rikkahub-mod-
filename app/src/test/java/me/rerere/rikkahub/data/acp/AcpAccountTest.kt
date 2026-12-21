package me.rerere.rikkahub.data.acp

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.nio.file.Files

class AcpAccountTest {
    @Test fun browserAcceptsOnlyTheOfficialHttpsUrl() {
        assertEquals("https://accounts.google.com/o/oauth2/v2/auth?state=abc&scope=1", acpLoginLink("open https://accounts.google.com/o/oauth2/v2/auth?state=abc&scope=1\nCode:"))
        listOf("http://accounts.google.com/test", "https://accounts.google.com.evil.example/", "https://accounts.google.com@evil.example/", "https://evil.example/", "https://accounts.google.com:8787/o/", "https://evil.example@accounts.google.com/a").forEach { assertNull(acpLoginLink(it)) }
    }
    @Test fun errorsNeverReturnRawCredentials() {
        assertTrue(acpError(-32000, "abc").contains("登录"))
        assertFalse(acpError(3, "token=doNotExpose").contains("doNotExpose"))
        assertTrue(acpError(-32002, "").contains("会话"))
    }
    @Test fun hashMismatchDoesNotPromoteBytesAndNeverOverwrites() {
        val tmp = Files.createTempDirectory("acp-install").toFile()
        val input = byteArrayOf(1,2,3)
        val dst = File(tmp,"new")
        val hash = "039058c6f2c0cb492c533b0a4d14ef77cc0f78abccced5287d84a1a2011cfb81"
        assertTrue(runCatching { acpCopyVerified(ByteArrayInputStream(input), dst, "0".repeat(64), 3) }.isFailure)
        assertFalse(dst.exists())
        acpCopyVerified(ByteArrayInputStream(input), dst, hash, 3)
        assertArrayEquals(input,dst.readBytes())
        assertTrue(runCatching { acpCopyVerified(ByteArrayInputStream(byteArrayOf(4)), dst, hash, 3) }.isFailure)
        assertArrayEquals(input,dst.readBytes())
    }
    @Test fun nonMatchingLengthRejectsPartialDownloads() {
        val tmp = Files.createTempDirectory("acp-short").toFile()
        val dst = File(tmp, "test")
        val h = MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1)).joinToString("") { "%02x".format(it) }
        assertTrue(runCatching { acpCopyVerified(ByteArrayInputStream(byteArrayOf(1)), dst, h, 2) }.isFailure)
        assertFalse(dst.exists())
    }
}
