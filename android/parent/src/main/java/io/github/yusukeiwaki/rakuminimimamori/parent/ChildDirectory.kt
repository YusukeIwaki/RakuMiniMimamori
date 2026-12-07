package io.github.yusukeiwaki.rakuminimimamori.parent

import java.util.concurrent.ConcurrentHashMap

internal data class ChildStatus(
    val battery: Int?,
    val powerSave: Boolean,
    val mode: String?,
    val lastSeen: Long,
    val schoolLocked: Boolean? = null,
)

internal class ChildDirectory {
    private val statuses = ConcurrentHashMap<String, ChildStatus>()
    @Volatile private var allowed: Set<String>? = null

    fun updateAccess(ids: Set<String>) {
        allowed = ids.toSet()
        statuses.keys.retainAll(ids)
    }

    fun allows(id: String): Boolean = allowed?.contains(id) != false

    fun update(id: String, status: ChildStatus): Boolean {
        if (!allows(id)) return false
        var replaced = false
        statuses.compute(id) { _, current ->
            if (!allows(id) || (current != null && current.lastSeen > status.lastSeen)) current
            else status.also { replaced = current != status }
        }
        return replaced
    }

    fun status(id: String): ChildStatus? = statuses[id]?.takeIf { allows(id) }
}

internal object ChildConfigKeys {
    fun mirror(deviceId: String): String = "device_config_mirror:$deviceId"
}
