package me.rerere.rikkahub.data.ai.account

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// v1091: display metadata only. Never use this to pick, merge or authorize a login.
private val address = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9\-]+(?:\.[A-Za-z0-9\-]+)+""")
internal fun googleAddress(value: String?): String? = value?.takeIf {
    it.length in 3..254 && address.matches(it) && ".." !in it
}

private val acpIdentity = Regex(
    """^(?:Signed in as:?|Logged in as:?)\s+([^\s()]+?)(?:\s+\(Google OAuth\))?\.?$""",
    RegexOption.IGNORE_CASE,
)
private val terminalColor = Regex("\u001B\\[[0-9;]*m")
internal fun acpAccountEmail(status: String): String? = status.lineSequence().mapNotNull { line ->
    val value = acpIdentity.matchEntire(terminalColor.replace(line, "").trim()) ?: return@mapNotNull null
    googleAddress(value.groupValues[1])
}.distinct().singleOrNull()

// Only the app's own bootstrap, not arbitrary addresses from conversations, errors or account choosers.
private val bootstrap = Regex("""<script\b[^>]*>\s*(?:var\s+|window\.)?WIZ_global_data\s*=\s*(?=\{)""",
    RegexOption.IGNORE_CASE)
private val ownerKey = Regex(""""oPEP7c"\s*:""")
internal fun webAccountEmail(html: String): String? {
    val match = bootstrap.findAll(html).singleOrNull() ?: return null
    val start = match.range.last + 1
    val end = html.indexOf("</script", start, ignoreCase = true)
    if (end < 0) return null
    // The bootstrap can be followed by more script. Read exactly the first JSON object.
    var quoted = false
    var escaped = false
    var depth = 0
    for (i in start until end) {
        val ch = html[i]
        if (escaped) { escaped = false; continue }
        if (quoted && ch == '\\') { escaped = true; continue }
        if (ch == '"') { quoted = !quoted; continue }
        if (quoted) continue
        if (ch == '{') depth++
        if (ch == '}' && --depth == 0) {
            val json = html.substring(start, i + 1)
            if (ownerKey.findAll(json).singleOrNull() == null) return null
            val obj = try { Json.parseToJsonElement(json) as? JsonObject } catch (_: Exception) { null }
            val email = obj?.get("oPEP7c") as? JsonPrimitive ?: return null
            return googleAddress(email.content.takeIf { email.isString })
        }
    }
    return null
}

internal fun QuotaLine.periodRank(): Int = when (window.trim().lowercase()) {
    "5h", "5小时", "5 小时", "5_hour", "five_hour" -> 0
    "week", "weekly", "7d", "1w", "每周", "周", "seven_day" -> 1
    "balance", "余额", "ai 点数" -> 3
    else -> 2
}

// Sort complete rows at display time, including cached rows from older versions.
internal fun GoogleUsage.displayGroups(): Map<String, List<QuotaLine>> =
    lines.groupBy { it.group }.mapValues { (_, rows) -> rows.sortedBy { it.periodRank() } }
