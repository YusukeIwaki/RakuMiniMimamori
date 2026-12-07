package io.github.yusukeiwaki.rakuminimimamori.shared

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiException(val status: Int, message: String) : Exception("HTTP $status: $message")

/** サーバー (Worker) の REST。封緘済みデータの中身には触れない。 */
class ApiClient(val baseUrl: String, private val tokenProvider: () -> String?) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    val wsUrl: String = baseUrl.replace("https://", "wss://").replace("http://", "ws://") + "/ws"

    fun newWebSocket(listener: okhttp3.WebSocketListener): okhttp3.WebSocket {
        val req = Request.Builder().url(wsUrl).apply {
            tokenProvider()?.let { header("Authorization", "Bearer $it") }
        }.build()
        return http.newWebSocket(req, listener)
    }

    private suspend fun request(method: String, path: String, body: JSONObject? = null, auth: Boolean = true): JSONObject {
        return withContext(Dispatchers.IO) {
            val req = Request.Builder().url(baseUrl + path).apply {
                if (auth) tokenProvider()?.let { header("Authorization", "Bearer $it") }
                when (method) {
                    "GET" -> get()
                    "PUT" -> put((body ?: JSONObject()).toString().toRequestBody(JSON))
                    "DELETE" -> delete((body ?: JSONObject()).toString().toRequestBody(JSON))
                    else -> post((body ?: JSONObject()).toString().toRequestBody(JSON))
                }
            }.build()
            http.newCall(req).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw ApiException(res.code, text.take(300))
                if (text.isEmpty()) JSONObject() else JSONObject(text)
            }
        }
    }

    suspend fun health(): JSONObject = request("GET", "/health", auth = false)

    suspend fun devLogin(name: String, identity: Identity, installationId: String, label: String): JSONObject =
        request("POST", "/auth/dev", guardianLogin(identity, installationId, label).put("name", name), auth = false)

    suspend fun googleLogin(idToken: String, name: String?, identity: Identity, installationId: String, label: String): JSONObject =
        request("POST", "/auth/google", guardianLogin(identity, installationId, label).put("idToken", idToken)
            .put("name", name).put("proof", B64.encode(identity.sign("guardian-login:$installationId:$idToken".toByteArray()))),
            auth = false)

    private fun guardianLogin(identity: Identity, installationId: String, label: String): JSONObject =
        JSONObject().put("installationId", installationId).put("label", label)
            .put("signPub", identity.signPubB64).put("encPub", identity.encPubB64)

    suspend fun guardianDeviceSession(): JSONObject = request("GET", "/guardian-devices/session")
    suspend fun guardianDevices(): JSONArray = request("GET", "/guardian-devices").getJSONArray("devices")
    suspend fun unlinkGuardianDevice(id: String) { request("DELETE", "/guardian-devices/$id") }
    suspend fun migrateGuardianDevice(installationId: String, label: String, identity: Identity): String =
        request("POST", "/guardian-devices/migrate", guardianLogin(identity, installationId, label)
            .put("proof", B64.encode(identity.sign("guardian-migrate:$installationId".toByteArray())))).getString("token")

    suspend fun startGuardianDeviceLink(): String = request("POST", "/guardian-devices/link").getString("code")
    suspend fun pendingGuardianDeviceLink(): String? = request("GET", "/guardian-devices/link").let {
        if (it.isNull("sealed")) null else it.getString("sealed")
    }
    suspend fun approveGuardianDeviceLink(code: String, encPub: String, sealed: String,
        id: String?, signPub: String?, label: String?) {
        request("POST", "/guardian-devices/approve", JSONObject().put("code", code).put("encPub", encPub).put("sealed", sealed)
            .put("installationId", id).put("signPub", signPub).put("label", label))
    }
    suspend fun activateGuardianDevice(installationId: String, code: String, identity: Identity): String =
        request("POST", "/guardian-devices/activate", guardianActivation(installationId, code, identity)).getString("token")

    suspend fun guardianDeviceEnrollment(installationId: String, code: String, identity: Identity,
        shared: Identity? = null): JSONObject =
        request("POST", "/guardian-device-enrollment", JSONObject().put("installationId", installationId).put("code", code)
            .put("proof", B64.encode(identity.sign("guardian-enrollment:$installationId:$code".toByteArray())))
            .put("activation", shared?.let { guardianActivation(installationId, code, it) }), auth = false)

    private fun guardianActivation(installationId: String, code: String, identity: Identity): JSONObject =
        JSONObject().put("code", code).put("signPub", identity.signPubB64).put("encPub", identity.encPubB64)
            .put("proof", B64.encode(identity.sign("guardian-link:$installationId:$code".toByteArray())))

    suspend fun createFamily(): JSONObject = request("POST", "/families", JSONObject())
    suspend fun requestGuardianRecovery(deviceId: String): JSONObject =
        request("POST", "/guardian-invites/recover", JSONObject().put("deviceId", deviceId))

    suspend fun requestGuardianInvite(deviceId: String): JSONObject =
        request("POST", "/guardian-invites/request", JSONObject().put("deviceId", deviceId))

    suspend fun pendingGuardianInvite(): JSONObject = request("GET", "/guardian-invites/pending")

    suspend fun issueGuardianInvite(id: String): JSONObject =
        request("POST", "/guardian-invites/issue", JSONObject().put("id", id))

    suspend fun cancelGuardianInvite(id: String): JSONObject =
        request("POST", "/guardian-invites/cancel", JSONObject().put("id", id))

    suspend fun approveGuardianInvite(
        id: String, version: Int, roster: String, signature: String, mirrorVersion: Int, mirror: String,
    ): JSONObject =
        request("POST", "/guardian-invites/approve",
            JSONObject().put("id", id).put("version", version).put("roster", roster).put("signature", signature)
                .put("mirrorVersion", mirrorVersion).put("mirror", mirror))

    suspend fun claimGuardianInvite(invite: GuardianInvite, mac: String): JSONObject =
        request("POST", "/guardian-invites/claim", guardianInviteBody(invite).put("mac", mac))

    suspend fun finishGuardianInvite(invite: GuardianInvite): JSONObject =
        request("POST", "/guardian-invites/finish", guardianInviteBody(invite))

    private fun guardianInviteBody(invite: GuardianInvite) = JSONObject()
        .put("familyId", invite.familyId).put("deviceId", invite.deviceId)
        .put("code", invite.code).put("fingerprint", invite.fingerprint)

    suspend fun family(): JSONObject = request("GET", "/family")

    suspend fun deleteGuardianAccount() {
        request("DELETE", "/profile/account")
    }

    suspend fun renameGuardian(name: String): String =
        request("PUT", "/profile/name", JSONObject().put("name", name)).getString("name")

    suspend fun renameDevice(deviceId: String, name: String): String =
        request("PUT", "/device-name", JSONObject().put("deviceId", deviceId).put("name", name)).getString("name")

    suspend fun previewLeave(deviceId: String): JSONObject =
        request("GET", "/device-guardian?deviceId=$deviceId")

    suspend fun leaveDevice(deviceId: String, version: Int, roster: String, signature: String): JSONObject =
        request("DELETE", "/device-guardian", JSONObject().put("deviceId", deviceId).put("version", version)
            .put("roster", roster).put("signature", signature))

    suspend fun changeAvatar(profileId: String, digest: String) {
        request("PUT", "/profile/avatar", JSONObject().put("profileId", profileId).put("digest", digest))
    }

    suspend fun leaveGuardianMessage(deviceId: String, id: String, sealed: String): JSONObject =
        request("POST", "/guardian-messages", JSONObject().put("deviceId", deviceId).put("id", id).put("sealed", sealed))

    suspend fun guardianMessages(): JSONArray = request("GET", "/guardian-messages").getJSONArray("messages")

    suspend fun acknowledgeGuardianMessage(parentId: String, id: String): JSONObject =
        request("POST", "/guardian-messages/ack", JSONObject().put("parentId", parentId).put("id", id))

    suspend fun putKeyList(version: Int, body: String, signatures: JSONArray): JSONObject =
        request("PUT", "/key-list", JSONObject().put("version", version).put("body", body).put("signatures", signatures.toString()))

    suspend fun pairingStart(deviceId: String, deviceName: String, identity: Identity): JSONObject =
        request("POST", "/pairing", JSONObject().put("deviceId", deviceId).put("deviceName", deviceName).put("signPub", identity.signPubB64).put("encPub", identity.encPubB64), auth = false)

    suspend fun pairingStatus(code: String, deviceId: String): JSONObject =
        request("GET", "/pairing/status?code=$code&deviceId=$deviceId", auth = false)

    suspend fun pairingClaim(code: String): JSONObject = request("POST", "/pairing/claim", JSONObject().put("code", code))
    suspend fun pairingConfirm(code: String, parentPubsJson: String): JSONObject =
        request("POST", "/pairing/confirm", JSONObject().put("code", code).put("parentPubsJson", parentPubsJson))

    suspend fun registerPushToken(platform: String, token: String): JSONObject =
        request("POST", "/push-token", JSONObject().put("platform", platform).put("token", token))

    data class CreatedCall(val id: String, val parallel: Boolean)

    suspend fun createCall(to: String, sealedOffer: String): CreatedCall {
        val response = request("POST", "/calls", JSONObject().put("to", to).put("sealedOffer", sealedOffer))
        return CreatedCall(response.getString("callId"), response.optBoolean("parallel"))
    }

    suspend fun callState(callId: String): String = request("GET", "/calls/$callId").getString("state")

    suspend fun endCall(callId: String, reject: Boolean, busy: Boolean = false) {
        request("POST", "/calls/$callId/end", JSONObject().put("reject", reject).put("busy", busy))
    }

    suspend fun heartbeat(body: JSONObject): JSONObject = request("POST", "/heartbeat", body)
    suspend fun deviceState(deviceId: String): JSONObject = request("GET", "/device-state?deviceId=$deviceId")

    suspend fun putConfig(deviceId: String, sealedConfig: String, version: Int, mirrors: JSONObject, expectedVersion: Int): JSONObject =
        request("PUT", "/config", JSONObject().put("deviceId", deviceId).put("sealedConfig", sealedConfig)
            .put("version", version).put("mirrors", mirrors).put("expectedVersion", expectedVersion))

    suspend fun getConfig(deviceId: String? = null): JSONObject =
        request("GET", if (deviceId == null) "/config" else "/config?deviceId=$deviceId")

    suspend fun putMaintenance(deviceId: String, sealedRequest: String): JSONObject =
        request("POST", "/maintenance", JSONObject().put("deviceId", deviceId).put("sealedRequest", sealedRequest))

    suspend fun getMaintenance(): JSONObject = request("GET", "/maintenance")
    suspend fun ackMaintenance(accepted: Boolean, mode: String): JSONObject =
        request("POST", "/maintenance/ack", JSONObject().put("accepted", accepted).put("mode", mode))

    suspend fun startLocate(deviceId: String, signedRequest: String): JSONObject =
        request("POST", "/locate", JSONObject().put("deviceId", deviceId).put("signedRequest", signedRequest))

    suspend fun activeLocate(): JSONObject = request("GET", "/locate/active")

    suspend fun locateFix(sessionId: String, sealedByParent: JSONObject, measuredAt: Long): JSONObject =
        request("POST", "/locate/$sessionId/fix", JSONObject().put("sealedByParent", sealedByParent).put("measuredAt", measuredAt))

    suspend fun locateEnd(sessionId: String): JSONObject = request("POST", "/locate/$sessionId/end", JSONObject())

    suspend fun postLocation(kind: String, measuredAt: Long, sealedByParent: JSONObject): JSONObject =
        request("POST", "/locations", JSONObject().put("kind", kind).put("measuredAt", measuredAt).put("sealedByParent", sealedByParent))

    suspend fun listLocations(deviceId: String, kinds: String = "hourly,screen_on,last,live"): JSONObject =
        request("GET", "/locations?deviceId=$deviceId&kinds=$kinds")

    suspend fun iceServers(): JSONArray = request("GET", "/ice-servers").getJSONArray("iceServers")

    private companion object {
        val JSON = "application/json".toMediaType()
        const val TAG = "MimamoriApi"
    }

    fun logError(where: String, e: Throwable) = Log.w(TAG, "$where failed: ${e.message}")
}
