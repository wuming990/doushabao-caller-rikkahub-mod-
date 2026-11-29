package me.rerere.rikkahub.data.codex

// v1052: preserve the existing encrypted account format while making commit-before-publish explicit.
internal interface CodexAccountPersistence {
    fun read(): CodexAccountState
    fun write(state: CodexAccountState)
}
