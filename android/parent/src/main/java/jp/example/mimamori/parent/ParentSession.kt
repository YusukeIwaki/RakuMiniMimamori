package jp.example.mimamori.parent

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import jp.example.mimamori.parent.call.ParentCallActivity
import jp.example.mimamori.parent.call.TelecomHelper
import jp.example.mimamori.shared.ApiClient
import jp.example.mimamori.shared.B64
import jp.example.mimamori.shared.CallEngine
import jp.example.mimamori.shared.DeviceConfig
import jp.example.mimamori.shared.Identity
import jp.example.mimamori.shared.IdentityStore
import jp.example.mimamori.shared.KeyList
import jp.example.mimamori.shared.LocationFix
import jp.example.mimamori.shared.MemberKeys
import jp.example.mimamori.shared.PairingMac
import jp.example.mimamori.shared.ReplayGuard
import jp.example.mimamori.shared.SealedEnvelope
import jp.example.mimamori.shared.SignalingClient
import jp.example.mimamori.shared.TrustedMembers
import jp.example.mimamori.shared.sha256Hex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

data class QrPairing(val code: String, val deviceId: String, val fingerprint: String, val deviceName: String)

fun parsePairingQr(text: String): QrPairing? {
    val uri = runCatching { android.net.Uri.parse(text) }.getOrNull() ?: return null
    if (uri.scheme != "mimamori") return null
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

    val myId: String? get() = store.get("parent_id")
    val isLoggedIn: Boolean get() = store.getSecret("jwt") != null && myId != null
    fun familyId(): String? = store.get("family_id")
    fun myName(): String = store.get("my_name") ?: "おうちのひと"

    @Volatile var locateSessionId: String? = null; private set
    private var locateKeepaliveJob: Job? = null
    private var persistentSignalingWanted = false
    private var batteryNotifiedLevel = 100

    private val uiListeners = CopyOnWriteArrayList<(String) -> Unit>()
    @Volatile var locateFixListener: ((LocationFix) -> Unit)? = null
    @Volatile var deviceState: JSONObject? = null; private set

    val engine: CallEngine = CallEngine(
        appCtx, identity, { myId }, api, signaling, trusted,
        object : CallEngine.Listener {
            override fun onIncomingCall(fromId: String, callId: String) = this@ParentSession.onIncomingCall(fromId, callId)
            override fun onOutgoingRinging(toId: String, callId: String) = showCallScreen(toId, outgoing = true)
            override fun onConnected(callId: String) = notifyUi("call-connected")
            override fun onEnded(callId: String?, reason: String) {
                TelecomHelper.onCallEnded()
                notifyUi("call-ended:$reason")
            }
            override fun onMissed(callId: String) {
                showNotice("不在着信", "子どもからの呼び出しに応答しませんでした")
                notifyUi("call-missed")
            }
            override fun onControl(message: JSONObject) = notifyUi("call-control")
            override fun onError(message: String) = notifyUi("call-error:$message")
        },
        closeWsOnConnect = false,
    )

    init {
        signaling.listener = this
    }

    fun addUiListener(listener: (String) -> Unit) { uiListeners.add(listener) }
    fun removeUiListener(listener: (String) -> Unit) { uiListeners.remove(listener) }
    fun notifyUi(event: String) { uiListeners.forEach { it(event) } }

    // ---------- ログイン / family / 鍵リスト ----------

    suspend fun devLogin(name: String): String {
        val res = api.devLogin(name, identity)
        storeLogin(res, name)
        return ensureFamily()
    }

    suspend fun googleLogin(idToken: String, name: String?): String {
        val res = api.googleLogin(idToken, name, identity)
        storeLogin(res, name ?: "おうちのひと")
        return ensureFamily()
    }

    private fun storeLogin(res: JSONObject, name: String) {
        store.putSecret("jwt", res.getString("token"))
        store.put("parent_id", res.getString("parentId"))
        store.put("my_name", name)
        res.optString("familyId").takeIf { it.isNotEmpty() && it != "null" }?.let { store.put("family_id", it) }
        trusted.put(MemberKeys(res.getString("parentId"), "parent", name, identity.signPubB64, identity.encPubB64, myCallOrder()))
    }

    private fun myCallOrder(): Int = trusted.get(myId ?: "")?.callOrder ?: 0

    suspend fun ensureFamily(): String {
        familyId()?.let { return it }
        val res = api.createFamily()
        val familyId = res.getString("familyId")
        store.put("family_id", familyId)
        publishKeyList()
        return familyId
    }

    suspend fun joinWithInvite(code: String): String {
        val res = api.joinFamily(code)
        val familyId = res.getString("familyId")
        store.put("family_id", familyId)
        syncFamily()
        return familyId
    }

    /** 家族の鍵リストを署名して配る。子ども端末は信頼済み親の署名と版の前進を検証する。 */
    suspend fun publishKeyList(extraMembers: List<MemberKeys> = emptyList()) {
        val me = myId ?: return
        val byId = (trusted.all() + extraMembers).associateBy { it.id }.toMutableMap()
        byId.putIfAbsent(me, MemberKeys(me, "parent", myName(), identity.signPubB64, identity.encPubB64, myCallOrder()))
        val members = byId.values.sortedBy { it.id }
        val version = trusted.keyListVersion() + 1
        val body = KeyList.canonicalBody(version, members)
        val signatures = JSONArray().put(JSONObject().put("by", me).put("sig", B64.encode(identity.sign(body.toByteArray()))))
        val res = api.putKeyList(version, body, signatures)
        if (!res.optBoolean("ok", true)) return
        trusted.applyKeyList(body, signatures.toString(), me, identity.signPubB64)
        notifyUi("members-updated")
    }

    /** サーバーのメンバー一覧と鍵リストを取り込む。信頼は鍵リストの検証を通ったものだけ。 */
    suspend fun syncFamily() {
        if (!isLoggedIn) return
        val res = api.family()
        res.optString("familyId").takeIf { it.isNotEmpty() && it != "null" }?.let { store.put("family_id", it) }
        val keyList = res.optJSONObject("keyList")
        if (keyList != null) {
            runCatching {
                trusted.applyKeyList(keyList.getString("body"), keyList.getString("signatures"), myId ?: "", identity.signPubB64)
            }.onFailure { Log.w(TAG, "keylist apply failed: ${it.message}") }
        }
        notifyUi("family-synced")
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
        val claim = api.pairingClaim(code)
        val deviceId = claim.getString("deviceId")
        val signPub = claim.getString("signPub")
        val encPub = claim.getString("encPub")
        val computed = sha256Hex("$signPub.$encPub")
        require(computed == claim.getString("fingerprint")) { "サーバーの指紋が一致しません" }
        if (expectedDeviceId != null) require(deviceId == expectedDeviceId) { "端末IDが QR と一致しません" }
        if (!expectedFingerprint.isNullOrBlank()) {
            require(computed.startsWith(expectedFingerprint.lowercase())) {
                "公開鍵の指紋が端末画面と一致しません (サーバーすり替えの可能性)"
            }
        }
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
        // 初回の設定も届けておく
        runCatching { pushConfig(currentConfig()) }
        notifyUi("paired")
        return device
    }

    // ---------- 設定 / メンテナンス ----------

    fun currentConfig(): DeviceConfig =
        store.get("device_config_mirror")?.let { runCatching { DeviceConfig.fromJson(JSONObject(it)) }.getOrNull() }
            ?: DeviceConfig(parents = trusted.parents().map { DeviceConfig.ParentEntry(it.id, it.name, it.callOrder) })

    /** 設定を署名し、端末宛てに暗号化して配る。サーバーは読めず書き換えもできない。 */
    suspend fun pushConfig(configIn: DeviceConfig) {
        val me = myId ?: return
        val device = trusted.devices().firstOrNull() ?: return
        val version = maxOf(configIn.version, store.getInt("config_version", 0)) + 1
        val config = configIn.copy(version = version)
        val sealed = SealedEnvelope.sealSigned(identity, me, device.encPub, "config", null, nextSeq("config"), config.toJson())
        val res = api.putConfig(device.id, sealed, version)
        if (res.optBoolean("ok", true)) {
            store.putInt("config_version", version)
            store.put("device_config_mirror", config.toJson().toString())
            // 並び順は鍵リストにも反映する (端末は鍵リストの order も参照するため)
            config.parents.forEach { e -> trusted.get(e.id)?.let { trusted.put(it.copy(name = e.name, callOrder = e.callOrder)) } }
            runCatching { publishKeyList() }
        }
        notifyUi("config-pushed")
    }

    suspend fun requestMaintenance(start: Boolean, minutes: Int) {
        val me = myId ?: return
        val device = trusted.devices().firstOrNull() ?: return
        val body = JSONObject()
            .put("action", if (start) "start" else "stop")
            .put("deviceId", device.id)
            .put("minutes", minutes)
        val sealed = SealedEnvelope.sealSigned(identity, me, device.encPub, "maintenance", null, nextSeq("maintenance"), body)
        api.putMaintenance(device.id, sealed)
        notifyUi("maintenance-sent")
    }

    suspend fun createInviteCode(): String = api.createInvite().getString("code")

    /** サーバー上のメンバーを鍵リストに含めて再配布する (招待した親を端末に信頼させる)。 */
    suspend fun approveServerMembers() {
        val res = api.family()
        val arr = res.optJSONArray("members") ?: return
        val members = (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            MemberKeys(o.getString("id"), o.getString("kind"), o.optString("name"), o.getString("signPub"), o.getString("encPub"), o.optInt("callOrder", 99))
        }
        publishKeyList(members)
    }

    // ---------- 位置 ----------

    /** 署名付きの位置共有要求を出し、リース延長 (keepalive) を始める (設計書 7章)。 */
    suspend fun startLocate(deviceId: String): String {
        val me = myId ?: throw IllegalStateException("ログインが必要です")
        val device = trusted.get(deviceId) ?: throw IllegalStateException("端末が信頼されていません")
        val nonce = UUID.randomUUID().toString()
        val body = JSONObject().put("deviceId", deviceId).put("nonce", nonce)
        val signed = SealedEnvelope.sealSigned(identity, me, device.encPub, "locate.request", nonce, nextSeq("locate"), body)
        signaling.connect()
        val res = api.startLocate(deviceId, signed)
        val sessionId = res.getString("sessionId")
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
        return sessionId
    }

    fun stopLocate() {
        val sessionId = locateSessionId ?: return
        locateSessionId = null
        locateKeepaliveJob?.cancel()
        signaling.send(JSONObject().put("type", "locate.end").put("sessionId", sessionId))
        scope.launch { runCatching { api.locateEnd(sessionId) } }
    }

    suspend fun fetchLocations(deviceId: String): List<LocationFix> {
        val res = api.listLocations(deviceId)
        val arr = res.optJSONArray("locations") ?: return emptyList()
        val out = mutableListOf<LocationFix>()
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            // 保管済み位置は再取得のたびに同じ封緘を開くため、再送チェックではなく署名検証のみ行う
            val opened = runCatching {
                SealedEnvelope.openSigned(identity, item.getString("sealed"), "location.fix", trusted::signPubOf, ReplayGuard(Long.MAX_VALUE / 2))
            }.getOrNull() ?: continue
            out.add(LocationFix.fromJson(opened.body))
        }
        return out.sortedByDescending { it.measuredAt }
    }

    suspend fun refreshDeviceState(deviceId: String): JSONObject? {
        val res = api.deviceState(deviceId)
        val state = res.optJSONObject("state")
        deviceState = state
        state?.let { maybeBatteryNotice(it) }
        notifyUi("device-state")
        return state
    }

    private fun maybeBatteryNotice(state: JSONObject) {
        val battery = state.optInt("battery", 100)
        if (battery <= 10 && batteryNotifiedLevel > 10) {
            showNotice("電池残量低下", "子ども端末の電池が ${battery}% です")
            batteryNotifiedLevel = 10
        } else if (battery <= 20 && batteryNotifiedLevel > 20) {
            showNotice("電池残量低下", "子ども端末の電池が ${battery}% です")
            batteryNotifiedLevel = 20
        } else if (battery > 25) {
            batteryNotifiedLevel = 100
        }
    }

    // ---------- 通話 ----------

    fun callDevice(deviceId: String) {
        val device = trusted.get(deviceId) ?: return
        scope.launch {
            try { engine.startCall(device) } catch (e: Exception) { notifyUi("call-error:${e.message}") }
        }
    }

    fun answerCall() {
        scope.launch {
            try { engine.answerIncoming() } catch (e: Exception) { notifyUi("call-error:${e.message}") }
        }
    }

    private fun onIncomingCall(fromId: String, callId: String) {
        val peerName = trusted.get(fromId)?.name ?: "子ども"
        val reported = TelecomHelper.reportIncoming(appCtx, peerName, fromId)
        if (!reported) showCallScreen(fromId, outgoing = false)
        notifyUi("call-incoming")
    }

    fun showCallScreen(peerId: String, outgoing: Boolean) {
        appCtx.startActivity(
            Intent(appCtx, ParentCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(ParentCallActivity.EXTRA_PEER_ID, peerId)
                .putExtra(ParentCallActivity.EXTRA_OUTGOING, outgoing),
        )
    }

    // ---------- WebSocket ----------

    /** local flavor 用: 着信と端末状態を WebSocket で受ける。本番は FCM で起こされてから繋ぐ。 */
    fun startPersistentSignaling() {
        if (persistentSignalingWanted || !isLoggedIn) return
        persistentSignalingWanted = true
        signaling.connect()
        scope.launch {
            while (persistentSignalingWanted) {
                delay(20_000)
                if (!signaling.isConnected) signaling.connect() else signaling.ping()
            }
        }
    }

    fun onPushWake(kind: String) {
        when (kind) {
            "incoming_call" -> signaling.connect()
            "missed_call" -> showNotice("不在着信", "子どもからの呼び出しがありました")
            "device_silent" -> showNotice("端末から応答がありません", "生存報告が1時間以上途絶えています")
        }
    }

    override fun onOpen() = notifyUi("ws-open")

    override fun onMessage(msg: JSONObject) {
        if (engine.handleSignaling(msg)) return
        when (msg.optString("type")) {
            "locate.fix" -> {
                val opened = runCatching {
                    SealedEnvelope.openSigned(identity, msg.getString("sealed"), "location.fix", trusted::signPubOf, envelopeGuard)
                }.getOrNull() ?: return
                locateFixListener?.invoke(LocationFix.fromJson(opened.body))
                notifyUi("locate-fix")
            }
            "device.state" -> {
                deviceState = msg.optJSONObject("state")
                deviceState?.let { maybeBatteryNotice(it) }
                // 掛けて15秒たっても端末が接続してこなければ、その旨の表示に使う (MainActivity 側で最終確認を表示)
                notifyUi("device-state")
            }
            "device.silent" -> showNotice("端末から応答がありません", "生存報告が1時間以上途絶えています")
            "maintenance.result" -> notifyUi("maintenance-result:${msg.optBoolean("accepted")}:${msg.optString("mode")}")
            else -> Log.d(TAG, "ws message: ${msg.optString("type")}")
        }
    }

    override fun onClosed(reason: String) = notifyUi("ws-closed")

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
