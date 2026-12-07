package io.github.yusukeiwaki.rakuminimimamori.shared

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Serializes call setup and installation for the lifetime of the app process. */
class CallInstallGate {
    internal val callMutex = Mutex()
    @Volatile private var sessionId: Int? = null

    val isInstalling get() = sessionId != null

    internal suspend fun commitWhenIdle(id: Int, hasCall: () -> Boolean, commit: () -> Unit): Boolean =
        callMutex.withLock {
            if (!reserve(id, hasCall())) return@withLock false
            try {
                commit()
                true
            } catch (error: Exception) {
                release(id)
                throw error
            }
        }

    @Synchronized
    fun reserve(id: Int, hasCall: Boolean): Boolean {
        if (hasCall || sessionId != null) return false
        sessionId = id
        return true
    }

    @Synchronized
    fun release(id: Int) {
        if (sessionId == id) sessionId = null
    }
}
