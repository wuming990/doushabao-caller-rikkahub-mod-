package me.rerere.rikkahub.data.codex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v1052: clicking twice before recomposition must not start two credential exchanges. */
class CodexJsonImportStartTest {
    @Test fun `blank content does not claim an import operation`() {
        var claimed = false
        assertEquals(null, claimCodexJsonImportInput(" \n", false) { claimed = true })
        assertFalse(claimed)
    }

    @Test fun `busy dialog cannot claim another operation`() {
        var claimed = false
        assertEquals(null, claimCodexJsonImportInput("fake-login-json", true) { claimed = true })
        assertFalse(claimed)
    }

    @Test fun `operation is marked busy synchronously before asynchronous work can start`() {
        var busy = false
        val content = claimCodexJsonImportInput("  fake-json  ", busy) { busy = true }
        assertTrue(busy)
        assertEquals("  fake-json  ", content)
    }

    @Test fun `two clicks before redraw claim only the first import`() {
        var busy = false
        var claims = 0
        val first = claimCodexJsonImportInput("fake-json", busy) { busy = true; claims++ }
        val second = claimCodexJsonImportInput("fake-json", busy) { busy = true; claims++ }
        assertEquals("fake-json", first)
        assertEquals(null, second)
        assertEquals(1, claims)
    }
}
