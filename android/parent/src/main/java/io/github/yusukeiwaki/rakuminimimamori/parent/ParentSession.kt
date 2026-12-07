package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.Context
import android.app.KeyguardManager
import android.os.PowerManager
import android.os.Build
import io.github.yusukeiwaki.rakuminimimamori.parent.call.IncomingCallAlert
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import io.github.yusukeiwaki.rakuminimimamori.parent.call.ParentCallActivity
import io.github.yusukeiwaki.rakuminimimamori.parent.call.ParentCallNotifications
import io.github.yusukeiwaki.rakuminimimamori.parent.call.TelecomHelper
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiClient
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiException
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianInvite
import io.github.yusukeiwaki.rakuminimimamori.shared.B64
import io.github.yusukeiwaki.rakuminimimamori.shared.CallEngine
import io.github.yusukeiwaki.rakuminimimamori.shared.DeviceConfig
import io.github.yusukeiwaki.rakuminimimamori.shared.Identity
import io.github.yusukeiwaki.rakuminimimamori.shared.IdentityStore
import io.github.yusukeiwaki.rakuminimimamori.shared.KeyList
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationFix
import io.github.yusukeiwaki.rakuminimimamori.shared.MemberKeys
import io.github.yusukeiwaki.rakuminimimamori.shared.PairingMac
import io.github.yusukeiwaki.rakuminimimamori.shared.ProfileAvatars
import io.github.yusukeiwaki.rakuminimimamori.shared.ReplayGuard
import io.github.yusukeiwaki.rakuminimimamori.shared.SealedEnvelope
import io.github.yusukeiwaki.rakuminimimamori.shared.SignalingClient
import io.github.yusukeiwaki.rakuminimimamori.shared.TrustedMembers
import io.github.yusukeiwaki.rakuminimimamori.shared.sha256Hex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.github.yusukeiwaki.rakuminimimamori.shared.DisplayNames
import io.github.yusukeiwaki.rakuminimimamori.shared.RingerMode
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianMessage
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationRetention
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap

data class QrPairing(val code: String, val deviceId: String, val fingerprint: String, val deviceName: String)

fun parsePairingQr(text: String): QrPairing? {
    val uri = runCatching { android.net.Uri.parse(text) }.getOrNull() ?: return null
    if (uri.scheme != "mimamori" || uri.encodedAuthority != "pair") return null
    val code = uri.getQueryParameter("code") ?: return null
    val deviceId = uri.getQueryParameter("deviceId") ?: return null
    val fp = uri.getQueryParameter("fp") ?: return null
    return QrPairing(code, deviceId, fp, uri.getQueryParameter("name") ?: "こどものたんまつ")
}

/**
 * 保護者アプリの中心。ログイン、family と鍵リスト、ペアリング、設定配信、
 * メンテナンス要求、位置共有リクエスト、通話の調停を行う。
 */
class ParentSession(context: Context) : SignalingClient.Listener {
    private val appCtx = context.applicationContext
    val store = IdentityStore(appCtx, "parent-identity")
    val identity: Identity = store.identity()
    val trusted = TrustedMembers(store)
    val api = ApiClient(BuildConfig.SERVER_BASE) { store.getSecret("jwt") }
    val signaling = SignalingClient(api)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val envelopeGuard = ReplayGuard()
    private val callNotifications = ParentCallNotifications(appCtx)
    private val incomingAlert = IncomingCallAlert(appCtx)

    val myId: String? get() = store.get("parent_id")
    val isLoggedIn: Boolean get() = store.getSecret("jwt") != null && myId != null
    val installationId: String = store.get("installation_id") ?: UUID.randomUUID().toString().also {
        store.put("installation_id", it)
    }
    @Volatile var installationPending: Boolean = store.getBoolean("installation_pending")
        private set
    @Volatile private var retired = false
    private val installationUpdates = Mutex()
    private val credentialCleanup = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val installationLabel get() = Build.MODEL
    fun familyId(): String? = store.get("family_id")
    fun myName(): String = store.get("my_name") ?: "おうちのひと"

    @Volatile var locateSessionId: String? = null; private set
    private var locateKeepaliveJob: Job? = null
    private var persistentSignalingJob: Job? = null
    private val batteryNotifiedLevels = ConcurrentHashMap<String, Int>()
    private val directory = ChildDirectory()
    private val displayNames = DisplayNames(store)
    private val avatars = ProfileAvatars(appCtx, store, identity, trusted, signaling, { myId }) {
        notifyUi("avatars-updated")
    }
    fun avatarFor(id: String) = avatars.bitmap(id)

    @Volatile internal var recoveryDevices: Map<String, String>? = null
        private set

    private val familyUpdates = Mutex()
    private val locateRequests = Mutex()
    private val guardiansByDevice = ConcurrentHashMap<String, Set<String>>()
    @Volatile var canEnrollDevice = true
        private set
    @Volatile private var locateDeviceId: String? = null

    private val uiListeners = CopyOnWriteArrayList<(String) -> Unit>()
    @Volatile var locateFixListener: ((LocationFix) -> Unit)? = null
    fun memberForDisplay(id: String): MemberKeys? = trusted.get(id)?.let(displayNames::forMember)
    fun devices(): List<MemberKeys> = trusted.devices().filter { directory.allows(it.id) }.map(displayNames::forMember)
    internal fun deviceStatus(deviceId: String): ChildStatus? = directory.status(deviceId)
    fun guardians(deviceId: String): List<MemberKeys> =
        trusted.parents().filter { guardiansByDevice[deviceId]?.contains(it.id) != false }.map(displayNames::forMember)

    val engine: CallEngine = CallEngine(
        appCtx, identity, { myId }, api, signaling, trusted,
        object : CallEngine.Listener {
            override fun onIncomingCall(fromId: String, callId: String) = this@ParentSession.onIncomingCall(fromId, callId)
            override fun onOutgoingRinging(toId: String, callId: String) {
                if (engine.currentCallId != callId) return
                callNotifications.ongoing(callPeerName(toId), callId, "呼び出し中")
                showCallScreen(callId)
            }
            override fun onConnected(callId: String) {
                if (engine.currentCallId != callId) return
                TelecomHelper.onCallConnected(callId)
                callNotifications.ongoing(callPeerName(engine.peerId), callId, "通話中")
                notifyUi("call-connected:$callId")
            }
            override fun onEnded(callId: String?, reason: String) {
                incomingAlert.stop(callId)
                callNotifications.clear(callId)
                TelecomHelper.onCallEnded(callId)
                notifyUi("call-ended:$callId:$reason")
            }
            override fun onControl(message: JSONObject) = notifyUi("call-control")
            override fun onRemoteVideo(visible: Boolean) = notifyUi("call-video:$visible")
            override fun onIncomingPreview(callId: String) = notifyUi("call-preview:$callId")
            override fun onError(message: String) = notifyUi("call-error:$message")
        },
        installGate = (context.applicationContext as ParentApp).ota.callGate,
        closeWsOnConnect = false,
    )

    init {
        signaling.listener = this
        store.get("device_config_mirror")?.let { legacy ->
            trusted.devices().firstOrNull()?.let { device ->
                val key = ChildConfigKeys.mirror(device.id)
                if (store.get(key) == null) store.put(key, legacy)
                store.put("device_config_mirror", null)
            }
        }
        store.get("managed_devices")?.let { saved ->
            runCatching { directory.updateAccess(JSONArray(saved).stringSet()) }
        }
        canEnrollDevice = store.getBoolean("can_enroll_device", true)
    }

    fun addUiListener(listener: (String) -> Unit) { uiListeners.add(listener) }
    fun removeUiListener(listener: (String) -> Unit) { uiListeners.remove(listener) }
    fun notifyUi(event: String) { uiListeners.forEach { it(event) } }

    // ---------- ログイン / family / 鍵リスト ----------

    suspend fun devLogin(name: String) {
        val res = api.devLogin(name, identity, installationId, installationLabel)
        storeLogin(res, name)
        refreshDeviceSession()
        if (familyId() != null) syncFamily()
    }

    suspend fun googleLogin(idToken: String, name: String?) {
        val res = api.googleLogin(idToken, name, identity, installationId, installationLabel)
        storeLogin(res, name ?: "おうちのひと")
        refreshDeviceSession()
        if (familyId() != null) syncFamily()
    }

    private fun storeLogin(res: JSONObject, name: String) {
        val savedName = res.optString("name", name)
        store.putSecret("jwt", res.getString("token"))
        store.put("parent_id", res.getString("parentId"))
        store.put("my_name", savedName)
        res.optString("familyId").takeIf { it.isNotEmpty() && it != "null" }?.let { store.put("family_id", it) }
        trusted.put(MemberKeys(res.getString("parentId"), "parent", savedName, identity.signPubB64, identity.encPubB64, myCallOrder()))
    }

    private fun myCallOrder(): Int = trusted.get(myId ?: "")?.callOrder ?: 0

    suspend fun refreshDeviceSession() = installationUpdates.withLock {
        if (retired || !isLoggedIn) return@withLock
        try {
            var state = api.guardianDeviceSession()
            if (state.isNull("installationId")) {
                val token = api.migrateGuardianDevice(installationId, installationLabel, identity)
                store.putSecret("jwt", token)
                signaling.close()
                state = api.guardianDeviceSession()
            }
            installationPending = !state.getBoolean("active")
            store.putBoolean("installation_pending", installationPending)
        } catch (error: ApiException) {
            if (error.status != 401 && error.status != 403) throw error
            if (error.message?.contains("\"session_expired\"") == true) {
                store.putSecret("jwt", null)
                persistentSignalingJob?.cancel()
                persistentSignalingJob = null
                signaling.close()
                notifyUi("family-synced")
            } else resetUnlinkedDevice()
        }
    }

    internal suspend fun removeInstallation(id: String) {
        api.unlinkGuardianDevice(id)
        if (id == installationId) resetUnlinkedDevice()
    }

    @Synchronized private fun resetUnlinkedDevice() {
        if (retired) return
        retired = true
        incomingAlert.stop()
        val callId = engine.currentCallId
        callNotifications.clear(callId)
        TelecomHelper.onCallEnded(callId)
        engine.shutdown()
        clearFamily()
        avatars.pendingOwnDigest = null
        store.clear()
        scope.cancel()
        credentialCleanup.launch {
            runCatching { CredentialManager.create(appCtx).clearCredentialState(ClearCredentialStateRequest()) }
            credentialCleanup.cancel()
        }
        (appCtx as ParentApp).replaceSession(this, openLogin = true)
    }

    internal suspend fun approveInstallationLink(code: String, recipientKey: String,
        id: String?, signPub: String?, label: String?) {
        val me = myId ?: error("ログインが必要です")
        val contents = JSONObject().put("parentId", me)
            .put("signPub", identity.signPubB64).put("encPub", identity.encPubB64)
            .put("signPriv", B64.encode(identity.signPrivatePkcs8()))
            .put("encPriv", B64.encode(identity.encPrivatePkcs8()))
            .put("trusted", KeyList.canonicalBody(0, trusted.all()))
        val sealed = identity.sealTo(recipientKey, "guardian-device:$code", contents.toString().toByteArray())
        api.approveGuardianDeviceLink(code, recipientKey, sealed, id, signPub, label)
    }

    internal suspend fun completeInstallationLink(code: String, sealed: String, enrollment: Boolean) {
        val contents = JSONObject(identity.open("guardian-device:$code", sealed).decodeToString())
        val shared = Identity.fromPkcs8(B64.decode(contents.getString("signPriv")), contents.getString("signPub"),
            B64.decode(contents.getString("encPriv")), contents.getString("encPub"))
        val members = KeyList.parseBody(contents.getString("trusted")).second
        val token = if (enrollment) {
            val result = api.guardianDeviceEnrollment(installationId, code, identity, shared)
            check(result.getString("parentId") == contents.getString("parentId")) { "Google アカウントが一致しません" }
            store.put("parent_id", result.getString("parentId"))
            store.put("family_id", result.optString("familyId").takeUnless { it.isBlank() || it == "null" })
            store.put("my_name", result.getString("name"))
            result.getString("token")
        } else {
            check(contents.getString("parentId") == myId) { "Google アカウントが一致しません" }
            api.activateGuardianDevice(installationId, code, shared)
        }
        trusted.reset()
        trusted.replaceAll(members)
        store.adoptGuardianIdentity(shared, token)
        signaling.close()
        engine.shutdown()
        scope.cancel()
        (appCtx as ParentApp).replaceSession(this, openLogin = true)
    }

    suspend fun ensureFamily(): String {
        familyId()?.let { return it }
        val res = api.createFamily()
        val familyId = res.getString("familyId")
        store.put("family_id", familyId)
        publishKeyList()
        if (avatars.pendingOwnDigest != null) syncFamily()
        return familyId
    }

    suspend fun joinWithInvite(invite: GuardianInvite, onClaimed: () -> Unit) {
        val me = myId ?: error("ログインが必要です")
        val mac = PairingMac.compute(invite.code, me, identity.signPubB64, identity.encPubB64)
        val rawDevice = api.claimGuardianInvite(invite, mac).getJSONObject("device")
        val signer = MemberKeys(rawDevice.getString("id"), rawDevice.getString("kind"), rawDevice.getString("name"),
            rawDevice.getString("signPub"), rawDevice.getString("encPub"))
        require(signer.kind == "device" && signer.id == invite.deviceId &&
            sha256Hex("${signer.signPub}.${signer.encPub}") == invite.fingerprint) { "QR の端末が一致しません" }
        if (recoveryDevices?.containsKey(signer.id) == true) {
            // The scanned fingerprint authenticates this child. Preserve it if the app restarts while waiting for approval.
            trusted.put(signer)
        }
        onClaimed()
        repeat(330) {
            val result = api.finishGuardianInvite(invite)
            val list = result.optJSONObject("keyList")
            if (list != null) {
                val signatures = JSONArray(list.getString("signatures"))
                val byDevice = (0 until signatures.length()).map { signatures.getJSONObject(it) }
                    .firstOrNull { it.optString("by") == signer.id } ?: error("子ども端末の署名がありません")
                val members = KeyList.verify(list.getString("body"),
                    mapOf(signer.id to byDevice.getString("sig")), mapOf(signer.id to signer.signPub), 0)
                require(members.any { it.id == me && it.kind == "parent" &&
                    it.signPub == identity.signPubB64 && it.encPub == identity.encPubB64 }) { "承認された保護者が一致しません" }
                trusted.put(signer)
                if (list.getInt("version") > trusted.keyListVersion()) {
                    trusted.applyKeyList(list.getString("body"), list.getString("signatures"), me, identity.signPubB64)
                }
                store.put("family_id", result.getString("familyId"))
                if (installationPending) refreshDeviceSession()
                syncFamily()
                signaling.close()
                startPersistentSignaling()
                return
            }
            delay(2_000)
        }
        error("招待の有効期限が切れました")
    }

    /** 家族の鍵リストを署名して配る。子ども端末は信頼済み親の署名と版の前進を検証する。 */
    suspend fun publishKeyList(extraMembers: List<MemberKeys> = emptyList()) {
        val me = myId ?: return
        val byId = (trusted.all() + extraMembers).associateBy { it.id }.toMutableMap()
        byId.putIfAbsent(me, MemberKeys(me, "parent", myName(), identity.signPubB64, identity.encPubB64, myCallOrder()))
        val members = byId.values.sortedBy { it.id }
        val family = api.family()
        val serverVersion = family.optInt("keyListVersion", family.optJSONObject("keyList")?.optInt("version") ?: 0)
        val version = serverVersion + 1
        val body = KeyList.canonicalBody(version, members)
        val signatures = JSONArray().put(JSONObject().put("by", me).put("sig", B64.encode(identity.sign(body.toByteArray()))))
        val res = api.putKeyList(version, body, signatures)
        check(res.optBoolean("ok")) { "家族の鍵リストを更新できません。もう一度お試しください" }
        trusted.applyKeyList(body, signatures.toString(), me, identity.signPubB64)
        notifyUi("members-updated")
    }

    /** サーバーのメンバー一覧と鍵リストを取り込む。信頼は鍵リストの検証を通ったものだけ。 */
    suspend fun syncFamily() = familyUpdates.withLock {
        if (!isLoggedIn) return@withLock
        val res = try {
            api.family()
        } catch (error: ApiException) {
            if (error.status != 409) throw error
            if (installationPending) return@withLock
            clearFamily()
            notifyUi("family-synced")
            return@withLock
        }
        res.optString("familyId").takeIf { it.isNotEmpty() && it != "null" }?.let { store.put("family_id", it) }
        val recovery = res.optJSONArray("recoveryDevices")
        if (recovery != null) {
            recoveryDevices = (0 until recovery.length()).associate {
                val device = recovery.getJSONObject(it)
                device.getString("id") to device.getString("name")
            }
            directory.updateAccess(emptySet())
            store.put("managed_devices", "[]")
            signaling.close()
            notifyUi("family-synced")
            return@withLock
        }
        recoveryDevices = null
        val keyList = res.optJSONObject("keyList")
        if (keyList != null && keyList.getInt("version") > trusted.keyListVersion()) {
            runCatching {
                trusted.applyKeyList(keyList.getString("body"), keyList.getString("signatures"), myId ?: "", identity.signPubB64)
            }.onFailure { Log.w(TAG, "keylist apply failed: ${it.message}") }
        }
        res.optJSONArray("deviceIds")?.let { ids ->
            val current = ids.stringSet()
            devices().filter { it.id !in current }.forEach { cleanupDevice(it.id) }
            directory.updateAccess(current)
            store.put("managed_devices", ids.toString())
        }
        res.optJSONObject("guardiansByDevice")?.let { byDevice ->
            guardiansByDevice.keys.retainAll(byDevice.keys().asSequence().toSet())
            for (id in byDevice.keys()) guardiansByDevice[id] = byDevice.getJSONArray(id).stringSet()
        }
        if (!res.optBoolean("keyListRestricted")) {
            // A scoped response is not the full roster used to sign a guardian departure.
            res.optJSONArray("members")?.let { members ->
                trusted.retainMembers((0 until members.length()).map { members.getJSONObject(it).getString("id") }.toSet())
            }
        }
        canEnrollDevice = res.optBoolean("canEnrollDevice", true)
        store.putBoolean("can_enroll_device", canEnrollDevice)
        res.optJSONObject("displayNames")?.let { latest ->
            displayNames.replace(latest)
            myId?.let { id -> latest.optString(id).takeIf(String::isNotBlank)?.let { store.put("my_name", it) } }
        }
        res.optJSONObject("avatars")?.let { latest ->
            val own = myId
            val pending = avatars.pendingOwnDigest
            if (own != null && pending != null && familyId() != null) {
                api.changeAvatar(own, pending)
                avatars.pendingOwnDigest = null
                avatars.replace(latest, own to pending)
            } else {
                avatars.replace(latest)
            }
            avatars.requestMissing()
        }
        notifyUi("family-synced")
    }

    suspend fun changeAvatar(profileId: String, photo: ByteArray) = familyUpdates.withLock {
        val own = myId ?: error("ログインが必要です")
        if (profileId != own) requireDevice(profileId)
        val digest = avatars.savePhoto(photo)
        if (profileId == own && familyId() == null) {
            val old = avatars.pendingOwnDigest
            avatars.pendingOwnDigest = digest
            old?.let(avatars::discardUnpublished)
        } else {
            val previousAttempt = avatars.stagedDigest
            avatars.stagedDigest = digest
            previousAttempt?.let(avatars::discardUnpublished)
            api.changeAvatar(profileId, digest)
            if (profileId == own) avatars.pendingOwnDigest = null
            avatars.markPublished(profileId, digest)
            startPersistentSignaling()
        }
        notifyUi("avatars-updated")
    }

    suspend fun leaveDevice(id: String) {
        syncFamily()
        familyUpdates.withLock {
            requireDevice(id)
            val plan = api.previewLeave(id)
            val version = plan.getInt("version")
            val remaining = plan.getJSONArray("memberIds").stringSet()
            val roster = trusted.all().filter { it.id in remaining }
            check(roster.map { it.id }.toSet() == remaining) { "家族の鍵リストを更新してからもう一度お試しください" }
            val body = KeyList.canonicalBody(version, roster).trimEnd('\n')
            val signature = B64.encode(identity.sign(body.toByteArray()))
            val result = api.leaveDevice(id, version, body, signature)
            cleanupDevice(id)
            if (result.isNull("familyId")) {
                clearFamily()
            } else {
                val remainingDevices = devices().map { it.id }.filter { it != id }
                directory.updateAccess(remainingDevices.toSet())
                store.put("managed_devices", JSONArray(remainingDevices).toString())
            }
            notifyUi("family-synced")
        }
        if (familyId() != null) scope.launch { runCatching { syncFamily() } }
    }

    private fun cleanupDevice(id: String) {
        if (engine.peerId == id || engine.incomingFromId == id) engine.hangup()
        if (locateDeviceId == id) {
            locateSessionId?.let(::endLocate)
            locateDeviceId = null
        }
        guardiansByDevice.remove(id)
        batteryNotifiedLevels.remove(id)
        store.put(ChildConfigKeys.mirror(id), null)
        avatars.forget(id)
    }

    private fun clearFamily() {
        devices().forEach { cleanupDevice(it.id) }
        persistentSignalingJob?.cancel()
        persistentSignalingJob = null
        signaling.close()
        store.put("family_id", null)
        recoveryDevices = null
        store.put("managed_devices", null)
        store.putBoolean("can_enroll_device", true)
        canEnrollDevice = true
        directory.updateAccess(emptySet())
        guardiansByDevice.clear()
        trusted.reset()
        displayNames.replace(JSONObject())
        avatars.keepOwnPhoto()
        avatars.clear()
    }

    internal fun canDeleteAccount(): Boolean {
        if (!isLoggedIn) return false
        recoveryDevices?.let { return it.isEmpty() }
        if (familyId() == null) return true
        return store.get("managed_devices")?.let { JSONArray(it).length() == 0 } == true
    }

    internal suspend fun deleteAccount() = familyUpdates.withLock {
        api.deleteGuardianAccount()
        clearFamily()
        avatars.pendingOwnDigest = null
        avatars.clear()
        store.clear()
        scope.cancel()
        (appCtx as ParentApp).replaceSession(this)
    }

    suspend fun renameSelf(name: String) = familyUpdates.withLock {
        val id = myId ?: error("ログインが必要です")
        val saved = api.renameGuardian(name)
        store.put("my_name", saved)
        displayNames.set(id, saved)
        notifyUi("family-synced")
    }

    suspend fun renameChild(deviceId: String, name: String) = familyUpdates.withLock {
        requireDevice(deviceId)
        displayNames.set(deviceId, api.renameDevice(deviceId, name))
        notifyUi("family-synced")
    }

    suspend fun leaveMessage(deviceId: String, input: String) {
        val me = myId ?: error("ログインが必要です")
        val device = requireDevice(deviceId)
        val text = GuardianMessage.normalize(input) ?: error("メッセージの長さを確認してください")
        val id = UUID.randomUUID().toString()
        val body = JSONObject().put("deviceId", deviceId).put("text", text)
        val sealed = SealedEnvelope.sealSigned(identity, me, device.encPub, "guardian.message", id, nextSeq("message"), body)
        api.leaveGuardianMessage(deviceId, id, sealed)
    }

    fun serverMembersCache(): List<MemberKeys> = trusted.all()

    // ---------- ペアリング ----------

    /**
     * QR の指紋とサーバーから受け取った公開鍵が一致するか確かめてから確定する。
     * 手入力時は expectedFingerprint に端末画面の指紋 (先頭一致でも可) を渡す。
     */
    suspend fun pair(code: String, expectedFingerprint: String?, expectedDeviceId: String?): MemberKeys {
        val me = myId ?: throw IllegalStateException("ログインが必要です")
        ensureFamily()
        syncFamily()
        val claim = api.pairingClaim(code)
        val deviceId = claim.getString("deviceId")
        val signPub = claim.getString("signPub")
        val encPub = claim.getString("encPub")
        val computed = sha256Hex("$signPub.$encPub")
        require(computed == claim.getString("fingerprint")) { "サーバーの指紋が一致しません" }
        if (expectedDeviceId != null) require(deviceId == expectedDeviceId) { "端末IDが QR と一致しません" }
        require(expectedFingerprint != null && expectedFingerprint.length >= 16 &&
            computed.startsWith(expectedFingerprint.lowercase())) { "公開鍵の指紋が端末画面と一致しません" }
        val parentPubs = JSONObject()
            .put("parentId", me)
            .put("name", myName())
            .put("signPub", identity.signPubB64)
            .put("encPub", identity.encPubB64)
            .put("mac", PairingMac.compute(code, me, identity.signPubB64, identity.encPubB64))
            .toString()
        api.pairingConfirm(code, parentPubs)
        val device = MemberKeys(deviceId, "device", claim.optString("deviceName", "こどものたんまつ"), signPub, encPub, 0)
        trusted.put(device)
        publishKeyList()
        syncFamily()
        startPersistentSignaling()
        runCatching { pushConfig(device.id, refreshConfig(device.id)) }
        notifyUi("paired")
        return device
    }

    // ---------- 設定 / メンテナンス ----------

    fun currentConfig(deviceId: String): DeviceConfig =
        store.get(ChildConfigKeys.mirror(deviceId))?.let { runCatching { DeviceConfig.fromJson(JSONObject(it)) }.getOrNull() }
            ?: DeviceConfig()

    suspend fun refreshConfig(deviceId: String): DeviceConfig {
        requireDevice(deviceId)
        val state = api.getConfig(deviceId)
        state.optJSONArray("guardianIds")?.let { guardiansByDevice[deviceId] = it.stringSet() }
        val remote = state.optJSONObject("config") ?: return currentConfig(deviceId)
        val sealed = remote.optString("sealedForParent")
        val local = currentConfig(deviceId)
        if (sealed.isEmpty()) {
            val version = remote.getInt("version")
            // 他の保護者の更新でミラーを取得できない場合は、端末上の状態を引き継ぐ。
            return local.copy(version = version, schoolLocked = local.schoolLocked.takeIf { local.version == version })
        }
        val opened = SealedEnvelope.openSigned(identity, sealed, "config.mirror", trusted::signPubOf, ReplayGuard(Long.MAX_VALUE / 2))
        require(opened.body.getString("deviceId") == deviceId) { "設定の端末が一致しません" }
        val config = DeviceConfig.fromJson(opened.body)
        require(config.version == remote.getInt("version")) { "設定の版が一致しません" }
        store.put(ChildConfigKeys.mirror(deviceId), config.toJson().toString())
        return config
    }

    suspend fun pushConfig(deviceId: String, configIn: DeviceConfig): DeviceConfig {
        val me = myId ?: error("ログインが必要です")
        val device = requireDevice(deviceId)
        val config = configIn.copy(version = configIn.version + 1)
        val sealed = SealedEnvelope.sealSigned(identity, me, device.encPub, "config", deviceId, nextSeq("config"), config.toJson())
        val mirrors = JSONObject()
        guardians(deviceId).forEach { guardian ->
            mirrors.put(guardian.id, SealedEnvelope.sealSigned(identity, me, guardian.encPub, "config.mirror", deviceId,
                nextSeq("config"), config.toJson().put("deviceId", deviceId)))
        }
        val result = api.putConfig(deviceId, sealed, config.version, mirrors, configIn.version)
        check(result.optBoolean("ok")) { "設定が更新されています。画面を開き直してください" }
        store.put(ChildConfigKeys.mirror(deviceId), config.toJson().toString())
        return config
    }

    suspend fun awaitRingerMode(deviceId: String, version: Int, mode: RingerMode): String {
        val applied = awaitDeviceConfig(deviceId, version, "appliedConfigVersion")?.let {
            it.optString("ringerMode") == mode.wireValue
        }
        return when (applied) {
            true -> if (mode == RingerMode.VIBRATE) "マナーモードになりました" else "通常モードに戻りました"
            false -> "端末で着信モードを切り替えられませんでした"
            null -> "要求を送信しました。端末の応答を確認できませんでした"
        }
    }

    suspend fun setSchoolLock(deviceId: String, locked: Boolean): String {
        val saved = pushConfig(deviceId, refreshConfig(deviceId).copy(schoolLocked = locked))
        val state = awaitDeviceConfig(deviceId, saved.version, "schoolLockConfigVersion")
        return when {
            state == null -> "要求を送信しました。端末の反映を確認できませんでした"
            state.opt("schoolLocked") != locked -> "端末で学校用ロックを切り替えられませんでした"
            locked -> "学校用ロックに切り替わりました"
            else -> "学校用ロックを解除しました"
        }
    }

    private suspend fun awaitDeviceConfig(deviceId: String, version: Int, versionField: String): JSONObject? =
        withTimeoutOrNull(18_000) {
            var state = api.deviceState(deviceId).optJSONObject("state")
            while ((state?.optInt(versionField, -1) ?: -1) < version) {
                delay(1_500)
                state = api.deviceState(deviceId).optJSONObject("state")
            }
            state?.also { updateDeviceState(deviceId, it) }
        }

    suspend fun requestMaintenance(deviceId: String, start: Boolean, minutes: Int) {
        val me = myId ?: error("ログインが必要です")
        val device = requireDevice(deviceId)
        val body = JSONObject().put("action", if (start) "start" else "stop").put("deviceId", device.id).put("minutes", minutes)
        val sealed = SealedEnvelope.sealSigned(identity, me, device.encPub, "maintenance", null, nextSeq("maintenance"), body)
        api.putMaintenance(device.id, sealed)
    }

    suspend fun requestGuardianInvite(deviceId: String) {
        requireDevice(deviceId)
        api.requestGuardianInvite(deviceId)
    }

    private fun requireDevice(deviceId: String): MemberKeys =
        devices().firstOrNull { it.id == deviceId } ?: error("子ども端末を管理できません")

    private fun JSONArray.stringSet(): Set<String> = (0 until length()).map { getString(it) }.toSet()

    // ---------- 位置 ----------

    /** 署名付きの位置共有要求を出し、リース延長 (keepalive) を始める (設計書 7章)。 */
    suspend fun startLocate(deviceId: String, isViewing: () -> Boolean) = locateRequests.withLock {
        if (!isViewing()) return@withLock
        val me = myId ?: throw IllegalStateException("ログインが必要です")
        val device = requireDevice(deviceId)
        val nonce = UUID.randomUUID().toString()
        val body = JSONObject().put("deviceId", deviceId).put("nonce", nonce)
        val signed = SealedEnvelope.sealSigned(identity, me, device.encPub, "locate.request", nonce, nextSeq("locate"), body)
        signaling.connect()
        withContext(NonCancellable) {
            val sessionId = api.startLocate(deviceId, signed).getString("sessionId")
            if (!isViewing()) {
                endLocate(sessionId)
                return@withContext
            }
            locateDeviceId = deviceId
            locateSessionId = sessionId
            locateKeepaliveJob?.cancel()
            locateKeepaliveJob = scope.launch {
                while (locateSessionId == sessionId) {
                    delay(20_000)
                    if (locateSessionId == sessionId) {
                        signaling.send(JSONObject().put("type", "locate.keepalive").put("sessionId", sessionId))
                    }
                }
            }
        }
    }

    fun stopLocate(deviceId: String) {
        if (locateDeviceId != deviceId) return
        locateDeviceId = null
        val sessionId = locateSessionId ?: return
        locateSessionId = null
        locateKeepaliveJob?.cancel()
        endLocate(sessionId)
    }

    private fun endLocate(sessionId: String) {
        signaling.send(JSONObject().put("type", "locate.end").put("sessionId", sessionId))
        scope.launch { runCatching { api.locateEnd(sessionId) } }
    }

    suspend fun fetchLocations(deviceId: String): List<LocationFix> {
        val res = api.listLocations(deviceId)
        val arr = res.optJSONArray("locations") ?: return emptyList()
        val out = mutableListOf<LocationFix>()
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (!LocationRetention.isRecent(item.optLong("measuredAt"))) continue
            // 保管済み位置は再取得のたびに同じ封緘を開くため、再送チェックではなく署名検証のみ行う
            val opened = runCatching {
                SealedEnvelope.openSigned(identity, item.getString("sealed"), "location.fix", trusted::signPubOf, ReplayGuard(Long.MAX_VALUE / 2))
            }.getOrNull() ?: continue
            if (opened.fromId == deviceId) {
                val fix = LocationFix.fromJson(opened.body)
                if (LocationRetention.isRecent(fix.measuredAt)) out.add(fix)
            }
        }
        return out.sortedByDescending { it.measuredAt }
    }

    suspend fun refreshDeviceState(deviceId: String) {
        requireDevice(deviceId)
        api.deviceState(deviceId).optJSONObject("state")?.let { updateDeviceState(deviceId, it) }
    }

    private fun updateDeviceState(deviceId: String, state: JSONObject) {
        if (deviceId.isBlank() || devices().none { it.id == deviceId }) return
        val status = ChildStatus(
            state.optInt("battery", -1).takeIf { it >= 0 }, state.optBoolean("powerSave"),
            state.optString("mode").takeIf { it.isNotEmpty() }, state.optLong("lastSeen"),
            schoolLocked = state.opt("schoolLocked") as? Boolean,
        )
        if (!directory.update(deviceId, status)) return
        val battery = status.battery
        if (battery != null) {
            val level = when {
                battery <= 10 -> 10
                battery <= 20 -> 20
                else -> 100
            }
            val previous = batteryNotifiedLevels.put(deviceId, level) ?: 100
            if (level < previous) showNotice("電池残量低下", "${memberForDisplay(deviceId)?.name.orEmpty()}の電池が ${battery}% です")
        }
        notifyUi("device-state")
    }

    // ---------- 通話 ----------

    fun callDevice(deviceId: String) {
        val device = devices().firstOrNull { it.id == deviceId } ?: return
        scope.launch {
            try {
                engine.reconcileCall()
                val existing = engine.currentCallId
                if (existing == null) engine.startCall(device)
                else withContext(Dispatchers.Main) { showCallScreen(existing) }
            } catch (e: Exception) { notifyUi("call-error:${e.message}") }
        }
    }

    fun answerCall(callId: String) {
        if (engine.incomingCallId != callId) return
        incomingAlert.stop(callId)
        callNotifications.ongoing(callPeerName(engine.incomingFromId), callId, "接続中")
        notifyUi("call-answering:$callId")
        scope.launch {
            try { engine.answerIncoming(callId) } catch (e: Exception) { notifyUi("call-error:${e.message}") }
        }
    }

    private fun onIncomingCall(fromId: String, callId: String) {
        if (engine.incomingCallId != callId) return
        val peerName = callPeerName(fromId)
        TelecomHelper.reportIncoming(appCtx, peerName, fromId, callId)
        incomingAlert.start(callId)
        val interactive = appCtx.getSystemService(PowerManager::class.java)?.isInteractive == true
        val locked = appCtx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        if ((appCtx as ParentApp).isForeground && interactive && !locked) showCallScreen(callId)
        else callNotifications.incoming(peerName, callId, fullScreen = true)
        notifyUi("call-incoming")
    }

    internal fun silenceIncoming(callId: String) = incomingAlert.stop(callId)

    internal fun incomingScreenVisible(callId: String) {
        if (engine.incomingCallId == callId) callNotifications.clear(callId)
    }

    internal fun showBackgroundIncoming() {
        val id = engine.incomingCallId ?: return
        callNotifications.incoming(callPeerName(engine.incomingFromId), id, fullScreen = false)
    }

    private fun callPeerName(peerId: String?): String =
        peerId?.let(::memberForDisplay)?.name ?: "子ども端末"

    private fun showCallScreen(callId: String) {
        if ((appCtx as ParentApp).isForeground && engine.currentCallId == callId) {
            appCtx.startActivity(ParentCallActivity.open(appCtx, callId))
        }
    }

    // ---------- WebSocket ----------

    /** local flavor 用: 着信と端末状態を WebSocket で受ける。本番は FCM で起こされてから繋ぐ。 */
    @Synchronized fun startPersistentSignaling() {
        if (!isLoggedIn || installationPending || familyId() == null || recoveryDevices != null) return
        signaling.connect()
        if (persistentSignalingJob?.isActive == true) return
        persistentSignalingJob = scope.launch {
            while (isActive) {
                delay(20_000)
                runCatching { refreshDeviceSession() }
                if (retired) break
                if (!signaling.isConnected) signaling.connect() else signaling.ping()
                avatars.requestMissing()
            }
        }
    }

    fun onPushWake(kind: String) {
        when (kind) {
            "incoming_call" -> scope.launch {
                runCatching { syncFamily() }
                signaling.connect()
            }
            "members_updated" -> scope.launch { runCatching { syncFamily() } }
            "guardian_device_unlinked" -> scope.launch { runCatching { refreshDeviceSession() } }
            "call_state_changed" -> scope.launch { engine.reconcileCall() }
            "device_silent" -> showNotice("端末から応答がありません", "生存報告が1時間以上途絶えています")
        }
    }

    override fun onOpen() {
        notifyUi("ws-open")
        avatars.requestMissing()
        scope.launch { engine.reconcileCall() }
    }

    override fun onMessage(msg: JSONObject) {
        if (avatars.handles(msg)) {
            scope.launch { runCatching { avatars.handle(msg) } }
            return
        }
        if (engine.handleSignaling(msg)) return
        when (msg.optString("type")) {
            "locate.fix" -> {
                if (msg.optString("sessionId") != locateSessionId) return
                val opened = runCatching {
                    SealedEnvelope.openSigned(identity, msg.getString("sealed"), "location.fix", trusted::signPubOf, envelopeGuard)
                }.getOrNull() ?: return
                if (opened.fromId != locateDeviceId) return
                val fix = LocationFix.fromJson(opened.body)
                if (!LocationRetention.isRecent(fix.measuredAt)) return
                locateFixListener?.invoke(fix)
                notifyUi("locate-fix")
            }
            "device.state" -> msg.optJSONObject("state")?.let { updateDeviceState(it.optString("deviceId"), it) }
            "members.updated" -> scope.launch { runCatching { syncFamily() } }
            "guardian.device_unlinked" -> scope.launch { runCatching { refreshDeviceSession() } }
            "device.silent" -> showNotice("端末から応答がありません", "生存報告が1時間以上途絶えています")
            "maintenance.result" -> notifyUi("maintenance-result:${msg.optString("deviceId")}:${msg.optBoolean("accepted")}:${msg.optString("mode")}")
            else -> Log.d(TAG, "ws message: ${msg.optString("type")}")
        }
    }

    override fun onClosed(reason: String) {
        if (reason == "device unlinked" || reason == "guardian keys changed") {
            scope.launch { runCatching { refreshDeviceSession() } }
        }
        notifyUi("ws-closed")
    }

    fun showNotice(title: String, text: String) {
        val notification = NotificationCompat.Builder(appCtx, ParentApp.CHANNEL_NOTICE)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(appCtx).notify(title.hashCode(), notification) }
    }

    private fun nextSeq(domain: String): Long {
        val key = "seq:$domain"
        val next = maxOf(store.getLong(key, 0) + 1, System.currentTimeMillis())
        store.putLong(key, next)
        return next
    }

    companion object { const val TAG = "MimamoriParent" }
}
