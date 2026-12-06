package io.github.yusukeiwaki.rakuminimimamori

import io.github.yusukeiwaki.rakuminimimamori.shared.ApiClient
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianMessage
import io.github.yusukeiwaki.rakuminimimamori.shared.Identity
import io.github.yusukeiwaki.rakuminimimamori.shared.IdentityStore
import io.github.yusukeiwaki.rakuminimimamori.shared.ReplayGuard
import io.github.yusukeiwaki.rakuminimimamori.shared.SealedEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal class GuardianInbox(
    private val api: ApiClient,
    private val store: IdentityStore,
    private val identity: Identity,
    private val deviceId: String,
    private val signPubOf: (String) -> String?,
    private val permittedGuardian: (String) -> Boolean,
    private val onChanged: () -> Unit,
) {
    private val updates = Mutex()
    @Volatile private var messages = emptyMap<String, GuardianMessage>()

    fun messageFrom(parentId: String): GuardianMessage? = messages[parentId]

    suspend fun refresh() = updates.withLock {
        val remote = api.guardianMessages()
        val receipts = receipts()
        val unread = mutableMapOf<String, GuardianMessage>()
        val remainingReceipts = JSONObject()
        for (index in 0 until remote.length()) {
            val entry = remote.getJSONObject(index)
            val parentId = entry.getString("parentId")
            val id = entry.getString("id")
            if (receipts.optString(parentId) == id) {
                if (!acknowledge(parentId, id)) remainingReceipts.put(parentId, id)
                continue
            }
            if (!permittedGuardian(parentId)) continue
            val message = runCatching {
                val opened = SealedEnvelope.openSigned(identity, entry.getString("sealed"), "guardian.message",
                    signPubOf, ReplayGuard(Long.MAX_VALUE / 2))
                require(opened.fromId == parentId && opened.callId == id && opened.body.getString("deviceId") == deviceId)
                GuardianMessage.normalize(opened.body.getString("text"))?.let { GuardianMessage(id, it) }
            }.getOrNull() ?: continue
            unread[parentId] = message
        }
        saveReceipts(remainingReceipts)
        setMessages(unread)
    }

    suspend fun removeDepartedGuardians() = updates.withLock {
        val previous = receipts()
        val remaining = JSONObject()
        for (id in previous.keys()) if (permittedGuardian(id)) remaining.put(id, previous.getString(id))
        saveReceipts(remaining)
        setMessages(messages.filterKeys(permittedGuardian))
    }

    suspend fun markRead(parentId: String, id: String): Boolean = updates.withLock {
        if (messages[parentId]?.id != id) return@withLock false
        saveReceipts(receipts().put(parentId, id))
        setMessages(messages - parentId)
        true
    }

    private suspend fun acknowledge(parentId: String, id: String): Boolean = try {
        api.acknowledgeGuardianMessage(parentId, id)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun receipts() =
        store.get(RECEIPTS)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    private fun saveReceipts(receipts: JSONObject) {
        store.put(RECEIPTS, receipts.toString().takeIf { receipts.length() > 0 })
    }

    private fun setMessages(next: Map<String, GuardianMessage>) {
        if (messages == next) return
        messages = next
        onChanged()
    }

    private companion object { const val RECEIPTS = "read_guardian_message_ids" }
}
