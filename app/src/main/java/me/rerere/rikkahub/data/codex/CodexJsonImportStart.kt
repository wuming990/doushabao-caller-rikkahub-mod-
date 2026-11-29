package me.rerere.rikkahub.data.codex

// v1052: claim on the UI thread before launching work, so two queued clicks cannot rotate the same RT twice.
internal inline fun claimCodexJsonImportInput(
    input: String,
    busy: Boolean,
    onClaim: () -> Unit,
): String? {
    if (busy || input.isBlank()) return null
    onClaim()
    return input
}
