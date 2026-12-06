package io.github.yusukeiwaki.rakuminimimamori.shared

import org.json.JSONObject

/** Presentation data from the authenticated family API. Member identities and keys stay in TrustedMembers. */
class DisplayNames(private val store: IdentityStore) {
    @Volatile private var names = store.get(STORE_KEY)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()

    fun forMember(member: MemberKeys): MemberKeys =
        names.optString(member.id).takeIf(String::isNotBlank)?.let { member.copy(name = it) } ?: member

    fun replace(latest: JSONObject) {
        names = latest
        store.put(STORE_KEY, latest.toString())
    }

    fun set(id: String, name: String) = replace(JSONObject(names.toString()).put(id, name))

    private companion object { const val STORE_KEY = "family_display_names" }
}
