package io.github.yusukeiwaki.rakuminimimamori.shared

import org.json.JSONArray
import org.json.JSONObject

/**
 * 信頼済みメンバーの鍵一覧。ペアリング (QR指紋 / MAC) と署名済み鍵リストでだけ更新される。
 * サーバーの /family 応答は表示用には使うが、鍵の信頼には使わない。
 */
class TrustedMembers(private val store: IdentityStore) {
    private val lock = Any()
    private var members: MutableMap<String, MemberKeys> = load()

    fun all(): List<MemberKeys> = synchronized(lock) { members.values.sortedWith(compareBy({ it.kind }, { it.callOrder }, { it.name })) }
    fun parents(): List<MemberKeys> = all().filter { it.kind == "parent" }
    fun devices(): List<MemberKeys> = all().filter { it.kind == "device" }
    fun get(id: String): MemberKeys? = synchronized(lock) { members[id] }
    fun signPubOf(id: String): String? = get(id)?.signPub
    fun encPubOf(id: String): String? = get(id)?.encPub

    fun put(member: MemberKeys) {
        synchronized(lock) {
            members[member.id] = member
            saveLocked()
        }
    }

    fun replaceAll(list: List<MemberKeys>) {
        synchronized(lock) {
            members = list.associateBy { it.id }.toMutableMap()
            saveLocked()
        }
    }

    fun reset() = synchronized(lock) {
        replaceAll(emptyList())
        store.putInt(KEY_VERSION, 0)
    }

    fun retainMembers(ids: Set<String>) = synchronized(lock) {
        if (members.keys.retainAll(ids)) saveLocked()
    }

    /** 署名済み鍵リストを検証して取り込む。検証できなければ例外を投げて現状を守る。 */
    fun applyKeyList(body: String, signaturesJson: String, selfId: String, selfSignPub: String): List<MemberKeys> = synchronized(lock) {
        val signatures = mutableMapOf<String, String>()
        val arr = JSONArray(signaturesJson)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            signatures[o.getString("by")] = o.getString("sig")
        }
        val trustedPubs = members.mapValues { it.value.signPub } + (selfId to selfSignPub)
        val currentVersion = store.getInt(KEY_VERSION, 0)
        val verified = KeyList.verify(body, signatures, trustedPubs, currentVersion)
        val (version, _) = KeyList.parseBody(body)
        replaceAll(verified)
        store.putInt(KEY_VERSION, version)
        verified
    }

    fun keyListVersion(): Int = store.getInt(KEY_VERSION, 0)

    private fun load(): MutableMap<String, MemberKeys> {
        val text = store.get(KEY_MEMBERS) ?: return mutableMapOf()
        val arr = try { JSONArray(text) } catch (e: Exception) { return mutableMapOf() }
        val out = mutableMapOf<String, MemberKeys>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val m = MemberKeys(o.getString("id"), o.getString("kind"), o.optString("name"), o.getString("signPub"), o.getString("encPub"), o.optInt("callOrder"))
            out[m.id] = m
        }
        return out
    }

    private fun saveLocked() {
        val arr = JSONArray()
        members.values.forEach { m ->
            arr.put(JSONObject().put("id", m.id).put("kind", m.kind).put("name", m.name).put("signPub", m.signPub).put("encPub", m.encPub).put("callOrder", m.callOrder))
        }
        store.put(KEY_MEMBERS, arr.toString())
    }

    private companion object {
        const val KEY_MEMBERS = "trusted_members"
        const val KEY_VERSION = "keylist_version"
    }
}

/** 子ども端末の設定 (親が署名し端末宛てに暗号化して配る。設計書 9章)。 */
data class DeviceConfig(
    val version: Int = 0,
    val ringerMode: RingerMode? = null,
    val schoolLocked: Boolean? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("version", version)
        .put("ringerMode", ringerMode?.wireValue)
        .put("schoolLocked", schoolLocked)

    companion object {
        fun fromJson(json: JSONObject): DeviceConfig {
            return DeviceConfig(
                version = json.optInt("version"),
                ringerMode = RingerMode.fromWire(json.optString("ringerMode")),
                schoolLocked = json.opt("schoolLocked") as? Boolean,
            )
        }
    }
}

enum class RingerMode(val wireValue: String) {
    NORMAL("normal"), VIBRATE("vibrate");

    companion object {
        fun fromWire(value: String): RingerMode? = entries.firstOrNull { it.wireValue == value }
    }
}

data class LocationFix(val lat: Double, val lng: Double, val accuracy: Float, val measuredAt: Long, val kind: String) {
    fun toJson(): JSONObject = JSONObject()
        .put("lat", lat).put("lng", lng).put("acc", accuracy.toDouble()).put("measuredAt", measuredAt).put("kind", kind)

    companion object {
        fun fromJson(json: JSONObject): LocationFix = LocationFix(
            lat = json.getDouble("lat"), lng = json.getDouble("lng"),
            accuracy = json.optDouble("acc", 0.0).toFloat(),
            measuredAt = json.optLong("measuredAt"), kind = json.optString("kind"),
        )
    }
}
