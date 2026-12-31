package me.rerere.rikkahub.data.ai.account

import java.util.UUID
import kotlinx.serialization.Serializable

// v1090: Shared card behaviour, not shared credentials. ACP only stores the official profile ID.
@Serializable
internal data class GoogleSeat(
    val id: String, val title: String, val cookie: String = "", val agent: String = "",
    val usage: GoogleUsage? = null,
    val instance: String = UUID.randomUUID().toString(),
    // v1091: old login lists had neither field. A paused login is still a saved login.
    val enabled: Boolean = true,
    val email: String = "",
) {
    fun displayLabel() = title.ifBlank { "未命名账号" }
    // Stable local distinction for otherwise identical cards. Never print a session key or path.
    fun localTag() = "#" + UUID.nameUUIDFromBytes("google-card:$instance".toByteArray())
        .toString().take(6).uppercase(java.util.Locale.ROOT)
    override fun toString() = "GoogleSeat(usage=${usage != null})"
}

internal data class GoogleStamp(val id: String?, val epoch: Long)

@Serializable
internal data class GoogleRoster(
    val rows: List<GoogleSeat> = emptyList(), val current: String? = null,
    val keep: Boolean = false, val epoch: Long = 0,
) {
    init {
        require(rows.map { it.id }.distinct().size == rows.size && rows.all { it.id.isNotBlank() })
        require(if (current == null) rows.none { it.enabled } else rows.any { it.id == current && it.enabled })
    }
    val allPaused: Boolean get() = rows.isNotEmpty() && current == null
    fun labelFor(row: GoogleSeat): String {
        val label = row.displayLabel()
        val repeated = row.email.isNotBlank() && rows.any {
            it.id != row.id && it.displayLabel() == label && it.email.equals(row.email, ignoreCase = true)
        }
        return if (repeated) "$label ${row.localTag()}" else label
    }
    fun selected() = rows.firstOrNull { it.id == current }
    fun stamp() = GoogleStamp(current, epoch)
    fun add(row: GoogleSeat): GoogleRoster {
        require(rows.none { it.id == row.id }) { "这个登录已经在列表里" }
        return copy(rows=rows+row,current=current ?: row.id.takeIf { row.enabled },epoch=epoch+1)
    }
    fun title(): String {
        var index = rows.size + 1
        while (rows.any { it.title == "账号 $index" }) index++
        return "账号 $index"
    }
    fun select(id: String) = if (rows.none { it.id == id && it.enabled }) this else copy(current=id, epoch=epoch+1)

    // v1091: one circular order for pause, removal and quota advance. No implicit reactivation.
    private fun following(id: String): String? {
        val start = rows.indexOfFirst { it.id == id }
        for (offset in 1 until rows.size) {
            val candidate = rows[(start + offset) % rows.size]
            if (candidate.enabled) return candidate.id
        }
        return null
    }

    fun setEnabled(id: String, enabled: Boolean): GoogleRoster {
        if (rows.none { it.id == id && it.enabled != enabled }) return this
        val next = when {
            current == id && !enabled -> following(id)
            current == null && enabled -> id
            else -> current
        }
        return copy(rows = rows.map { if (it.id == id) it.copy(enabled = enabled) else it },
            current = next, epoch = epoch + 1)
    }

    fun identify(id: String, email: String?): GoogleRoster {
        val address = googleAddress(email) ?: return this
        return copy(rows = rows.map { if (it.id == id) it.copy(email = address) else it })
    }
    fun cache(on: Boolean) = if (on == keep) this else copy(keep=on, epoch=epoch+1)
    fun rename(id: String, name: String) = if (name.isBlank()) this else copy(rows=rows.map {
        if (it.id == id) it.copy(title=name.trim()) else it
    })
    fun reorder(ids: List<String>): GoogleRoster {
        val byId = rows.associateBy { it.id }
        if (ids.size != rows.size || ids.toSet() != byId.keys || ids == rows.map { it.id }) return this
        return copy(rows=ids.map { byId.getValue(it) }, current=if (keep) ids.firstOrNull { byId.getValue(it).enabled } else current, epoch=epoch+1)
    }
    fun usage(id: String, snapshot: GoogleUsage) = copy(rows=rows.map {
        if (it.id == id && (it.usage?.checkedAt ?: 0L) <= snapshot.checkedAt) it.copy(usage=snapshot) else it
    })
    fun remove(id: String): GoogleRoster {
        if (rows.none { it.id == id }) return this
        val left=rows.filterNot { it.id == id }
        return copy(rows=left, current=if(id != current) current else following(id), epoch=epoch+1)
    }
    // Only confirmed usage exhaustion from THIS generation can move a sticky account. No replay here.
    fun exhausted(used: GoogleStamp): GoogleRoster {
        if (!keep || rows.size < 2 || used != stamp()) return this
        return following(current ?: return this)?.let(::select) ?: this
    }
}
