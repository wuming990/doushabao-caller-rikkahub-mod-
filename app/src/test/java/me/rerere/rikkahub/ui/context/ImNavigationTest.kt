package me.rerere.rikkahub.ui.context

import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import org.junit.Assert.*
import org.junit.Test

class ImNavigationTest {
    @Test fun `deletion only dismisses the matching chat even if selection moved on`() {
        val stack = mutableListOf<NavKey>(Screen.Home, Screen.Chat("a"))
        val navigator = Navigator(stack)
        navigator.navigateToChat(Screen.Chat("b"))
        navigator.dismissDeletedChat("a")
        assertEquals("b", navigator.currentChat?.id)
        navigator.dismissDeletedChat("b")
        assertEquals(listOf(Screen.Home), stack)
    }

    @Test fun `classic mode keeps the existing single chat behaviour`() {
        val stack = mutableListOf<NavKey>(Screen.Chat("old"), Screen.Setting)
        val navigator = Navigator(stack)
        val target = Screen.Chat("next", submittedAfter = "anchor")
        navigator.navigateToChat(target)
        assertEquals(listOf(target), stack)
        assertFalse(navigator.isImMode)
    }

    @Test fun `IM switch preserves the current chat then opens the selected assistant`() {
        val chat = Screen.Chat("old")
        val stack = mutableListOf<NavKey>(chat, Screen.Setting)
        val navigator = Navigator(stack)
        navigator.applyImMode(true)
        navigator.applyImMode(true)
        assertEquals(listOf(Screen.Home, chat, Screen.Setting), stack)
        val target = Screen.Chat("new", assistantId = "chosen")
        navigator.navigateToChat(target)
        assertEquals(listOf(Screen.Home, target), stack)
        assertEquals("chosen", navigator.currentChat?.assistantId)
        navigator.popBackStack()
        navigator.popBackStack()
        assertEquals(listOf(Screen.Home), stack)
    }

    @Test fun `leaving IM does not lose the pinned chat or a roundtable return path`() {
        val origin = Screen.Chat("chat", submittedAfter = "message")
        val stack = mutableListOf<NavKey>(Screen.Home, origin)
        val navigator = Navigator(stack)
        navigator.navigate(Screen.Chat("seat", showBack = true))
        navigator.popBackStack()
        navigator.applyImMode(false)
        assertEquals(listOf(origin), stack)
        assertEquals("message", navigator.currentChat?.submittedAfter)
    }
}
