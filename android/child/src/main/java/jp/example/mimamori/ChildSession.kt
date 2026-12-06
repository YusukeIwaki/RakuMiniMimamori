package jp.example.mimamori

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import jp.example.mimamori.call.CallActivity
import jp.example.mimamori.location.LiveLocationSession
import jp.example.mimamori.location.LocationFixer
import jp.example.mimamori.location.batteryPercent
import jp.example.mimamori.shared.ApiClient
import jp.example.mimamori.shared.CallEngine
import jp.example.mimamori.shared.DeviceConfig
import jp.example.mimamori.shared.Identity
import jp.example.mimamori.shared.IdentityStore
import jp.example.mimamori.shared.LocationFix
import jp.example.mimamori.shared.MemberKeys
import jp.example.mimamori.shared.PairingMac
import jp.example.mimamori.shared.ReplayGuard
import jp.example.mimamori.shared.SealedEnvelope
import jp.example.mimamori.shared.SignalingClient
import jp.example.mimamori.shared.TrustedMembers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 子ども端末の中心。ペアリング、生存報告、設定反映、メンテナンス、位置共有、通話の調停を行う。
 * 平常時はサーバーにつながない (設計書 6章)。local flavor だけ FCM の代わりに WebSocket を常時張る。
 */
class ChildSession(private val context: Context) : SignalingClient.Listener {
    private val appCtx = context.applicationContext
    val store = IdentityStore(appCtx, "child-identity")
    val identity: Identity = store.identity()
    val deviceId: String = store.get("device_id") ?: UUID.randomUUID().toString().also { store.put("device_id", it) }
    val trusted = TrustedMembers(store)
    val api = ApiClient(BuildConfig.SERVER_BASE) { store.getSecret("device_token") }
    val signaling = SignalingClient(api)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val envelopeGuard = ReplayGuard()

    var config: DeviceConfig = loadConfig()
        private set
    val isPaired: Boolean get() = store.getSecret("device_token") != null
    fun familyId(): String? = store.get("family_id")

    @Volatile var liveLocating: Boolean = false; private set
    @Volatile var lastHeartbeatOkAt: Long = 0; private set
    private var liveSession: LiveLocationSession? = null
    private var persistentSignalingWanted = false
    private var callChain: List<MemberKeys> = emptyList()
    private var callChainIndex = 0
    private var callConnectedOnce = false

    private val uiListeners = CopyOnWriteArrayList<(String) -> Unit>()

    val engine: CallEngine = CallEngine(
        appCtx, identity, { if (isPaired) deviceId else null }, api, signaling, trusted,
        object : CallEngine.Listener {
            override fun onIncomingCall(fromId: String, callId: String) = this@ChildSession.onIncomingCall(fromId, callId)
            override fun onOutgoingRinging(toId: String, callId: String) = showCallScreen(toId, outgoing = true)
            override fun onConnected(callId: String) {
                callConnectedOnce = true
                notifyUi("call-connected")
            }
            override fun onEnded(callId: String?, reason: String) {
                notifyUi("call-ended:$reason")
                maybeCallNextParent(reason)
            }
            override fun onMissed(callId: String) {
                notifyUi("call-missed")
                maybeCallNextParent("missed")
            }
            override fun onControl(message: JSONObject) = notifyUi("call-control")
            override fun onError(message: String) = notifyUi("call-error:$message")
        },
        closeWsOnConnect = !BuildConfig.LOCAL_DEV,
    )

    init {
        signaling.listener = this
    }

    // ---------- UI 通知 ----------
    fun addUiListener(listener: (String) -> Unit) { uiListeners.add(listener) }
    fun removeUiListener(listener: (String) -> Unit) { uiListeners.remove(listener) }
    private fun notifyUi(event: String) { uiListeners.forEach { it(event) } }

    // ---------- モード ----------
    fun mode(): Mode = when (store.get("mode")) {
        Mode.KIOSK.name -> Mode.KIOSK
        Mode.MAINTENANCE.name -> Mode.MAINTENANCE
        else -> Mode.NONE
    }

    fun setMode(mode: Mode) {
        store.put("mode", mode.name)
        notifyUi("mode:$mode")
    }

    fun scheduleMaintenanceReturn(minutes: Int) {
        val until = System.currentTimeMillis() + minutes * 60_000L
        store.putLong("maintenance_until", until)
        val alarm = appCtx.getSystemService(AlarmManager::class.java) ?: return
        val intent = PendingIntent.getBroadcast(
            appCtx, 0, Intent(appCtx, MaintenanceTimeoutReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            alarm.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + minutes * 60_000L, intent)
        }.onFailure {
            alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + minutes * 60_000L, intent)
        }
    }

    fun maintenanceExpired(): Boolean {
        val until = store.getLong("maintenance_until", 0)
        return until > 0 && System.currentTimeMillis() >= until
    }

    fun maintenanceRemainingMinutes(): Long {
        val until = store.getLong("maintenance_until", 0)
        val remainingMs = until - System.currentTimeMillis()
        return if (remainingMs <= 0) 0 else (remainingMs + 59_999) / 60_000
    }

    fun returnToKiosk() {
        PolicyManager.enterKiosk(appCtx)
        notifyUi("mode:KIOSK")
    }

    // ---------- ペアリング完了処理 ----------
    /**
     * /pairing/status の claimed を取り込む。親の公開鍵は一時コード由来 MAC で検証できたものだけ信頼する。
     * @return 信頼できた親 (失敗なら null)
     */
    fun completePairing(code: String, status: JSONObject): MemberKeys? {
        val parent = JSONObject(status.getString("parentPubsJson"))
        val parentId = parent.getString("parentId")
        val signPub = parent.getString("signPub")
        val encPub = parent.getString("encPub")
        val name = parent.optString("name", "おうちのひと")
        if (!PairingMac.verify(code, parentId, signPub, encPub, parent.getString("mac"))) {
            Log.w(TAG, "pairing MAC verification failed; refusing parent keys")
            return null
        }
        val member = MemberKeys(parentId, "parent", name, signPub, encPub, 0)
        store.putSecret("device_token", status.getString("deviceToken"))
        store.put("family_id", status.getString("familyId"))
        trusted.put(member)
        trusted.put(MemberKeys(deviceId, "device", deviceName(), identity.signPubB64, identity.encPubB64, 0))
        return member
    }

    fun deviceName(): String = store.get("device_name") ?: "こどものたんまつ"
    fun setDeviceName(name: String) = store.put("device_name", name)

    /** ペアリング後と起動時に鍵リスト・設定を取り込む。 */
    fun syncAfterPairingOrBoot() {
        if (!isPaired) return
        scope.launch {
            runCatching { fetchKeyList() }.onFailure { Log.w(TAG, "keylist: ${it.message}") }
            runCatching { refreshConfig() }.onFailure { Log.w(TAG, "config: ${it.message}") }
            runCatching { heartbeat() }.onFailure { Log.w(TAG, "heartbeat: ${it.message}") }
        }
    }

    suspend fun fetchKeyList() {
        val res = api.family()
        val keyList = res.optJSONObject("keyList") ?: return
        val body = keyList.getString("body")
        val signatures = keyList.getString("signatures")
        trusted.applyKeyList(body, signatures, deviceId, identity.signPubB64)
        notifyUi("members-updated")
    }

    // ---------- 生存報告 / 設定 / メンテナンス ----------

    suspend fun heartbeat() {
        if (!isPaired) return
        val body = JSONObject()
            .put("battery", batteryPercent(appCtx))
            .put("powerSave", appCtx.getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false)
            .put("mode", mode().name.lowercase())
        lastFix()?.let { fix ->
            sealForParents("location.fix", "last", fix.toJson())?.let { sealed ->
                body.put("lastFixSealedByParent", sealed).put("lastFixMeasuredAt", fix.measuredAt)
            }
        }
        store.get("push_token")?.let { token ->
            if (store.get("push_token_registered") != token) {
                runCatching { api.registerPushToken("android", token) }
                store.put("push_token_registered", token)
            }
        }
        val res = api.heartbeat(body)
        lastHeartbeatOkAt = System.currentTimeMillis()
        flushPendingLocations()
        val pending = res.optJSONObject("pending") ?: return
        if (pending.optInt("configVersion") > config.version) runCatching { refreshConfig() }
        if (pending.optBoolean("maintenance")) runCatching { checkMaintenance() }
        pending.optString("locateSessionId").takeIf { it.isNotEmpty() && it != "null" }?.let { runCatching { handleLocateWake() } }
        notifyUi("heartbeat-ok")
    }

    suspend fun refreshConfig() {
        val sealed = api.getConfig().optJSONObject("config")?.getString("sealedConfig") ?: return
        // 設定は版番号の前進で再送を防ぐため、ここでは署名検証のみ (再取得で同じ封緘を開くため)
        val opened = SealedEnvelope.openSigned(identity, sealed, "config", trusted::signPubOf, ReplayGuard(Long.MAX_VALUE / 2))
        val fresh = DeviceConfig.fromJson(opened.body)
        if (fresh.version <= config.version) return
        config = fresh
        store.put("device_config", fresh.toJson().toString())
        // 設定にある親の並び順・名前だけを信頼リストに反映する。鍵は鍵リスト由来のものを変えない。
        fresh.parents.forEach { entry ->
            trusted.get(entry.id)?.let { m -> trusted.put(m.copy(name = entry.name, callOrder = entry.callOrder)) }
        }
        Log.i(TAG, "config v${fresh.version} applied")
        notifyUi("config-updated")
    }

    suspend fun checkMaintenance() {
        val sealed = api.getMaintenance().optJSONObject("maintenance")?.getString("sealedRequest") ?: return
        var accepted = false
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, "maintenance", trusted::signPubOf, envelopeGuard)
            val sender = trusted.get(opened.fromId)
            require(sender?.kind == "parent") { "sender is not a trusted parent" }
            require(opened.body.optString("deviceId") == deviceId) { "device mismatch" }
            when (opened.body.getString("action")) {
                "start" -> {
                    val minutes = opened.body.optInt("minutes", config.maintenanceMinutes).coerceIn(1, 240)
                    PolicyManager.enterMaintenance(appCtx, minutes)
                    accepted = true
                }
                "stop" -> {
                    PolicyManager.enterKiosk(appCtx)
                    accepted = true
                }
                else -> throw IllegalArgumentException("unknown action")
            }
        } catch (e: Exception) {
            // 署名なし・古い要求の再送はここで落ちる。いずれも無視して拒否を返す。
            Log.w(TAG, "maintenance request rejected: ${e.message}")
        }
        runCatching { api.ackMaintenance(accepted, mode().name.lowercase()) }
        notifyUi("maintenance-checked")
    }

    // ---------- 通話 ----------

    /** 親ボタンの発信。設定の並び順に、全員出なければ次の親へ自動で掛ける (設計書 6章)。 */
    fun callParentsInOrder() {
        val ordered = orderedParents()
        if (ordered.isEmpty()) { notifyUi("call-error:親が登録されていません"); return }
        callChain = ordered
        callChainIndex = 0
        callConnectedOnce = false
        startCallTo(ordered[0])
    }

    fun callParent(parentId: String) {
        val member = trusted.get(parentId) ?: return
        callChain = orderedParents().dropWhile { it.id != parentId }.ifEmpty { listOf(member) }
        callChainIndex = 0
        callConnectedOnce = false
        startCallTo(member)
    }

    private fun startCallTo(member: MemberKeys) {
        scope.launch {
            try {
                engine.startCall(member)
            } catch (e: Exception) {
                Log.w(TAG, "call failed: ${e.message}")
                notifyUi("call-error:${e.message}")
                maybeCallNextParent("failed")
            }
        }
    }

    private fun maybeCallNextParent(reason: String) {
        if (callConnectedOnce || callChain.isEmpty()) return
        if (reason in setOf("local-ended", "rejected-locally")) { callChain = emptyList(); return }
        val next = callChain.getOrNull(++callChainIndex)
        if (next == null) {
            callChain = emptyList()
            notifyUi("call-exhausted") // 画面には「おうちのひとに しらせたよ」
        } else {
            Log.i(TAG, "trying next parent: ${next.name}")
            startCallTo(next)
        }
    }

    fun orderedParents(): List<MemberKeys> {
        val order = config.parents.associate { it.id to it.callOrder }
        return trusted.parents().sortedBy { order[it.id] ?: it.callOrder }
    }

    private fun onIncomingCall(fromId: String, callId: String) {
        val parent = trusted.get(fromId)
        if (parent?.kind != "parent") {
            engine.rejectIncoming()
            return
        }
        showCallScreen(fromId, outgoing = false)
        CallNotifications.showIncoming(appCtx, parent.name, fromId)
        notifyUi("call-incoming")
    }

    private fun showCallScreen(peerMemberId: String, outgoing: Boolean) {
        appCtx.startActivity(
            Intent(appCtx, CallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(CallActivity.EXTRA_PEER_ID, peerMemberId)
                .putExtra(CallActivity.EXTRA_OUTGOING, outgoing),
        )
    }

    fun answerCall() {
        scope.launch {
            try { engine.answerIncoming() } catch (e: Exception) { notifyUi("call-error:${e.message}") }
        }
    }

    // ---------- 位置 ----------

    fun lastFix(): LocationFix? =
        store.get("last_fix")?.let { runCatching { LocationFix.fromJson(JSONObject(it)) }.getOrNull() }

    fun rememberFix(fix: LocationFix) {
        val prev = lastFix()
        if (prev == null || fix.measuredAt >= prev.measuredAt) store.put("last_fix", fix.toJson().toString())
    }

    /** 位置を親ごとに封緘する。信頼済みの親がいなければ null。 */
    fun sealForParents(kind: String, groupId: String, body: JSONObject): JSONObject? {
        val parents = trusted.parents()
        if (parents.isEmpty()) return null
        val out = JSONObject()
        parents.forEach { parent ->
            out.put(parent.id, SealedEnvelope.sealSigned(identity, deviceId, parent.encPub, kind, groupId, nextSeq("loc"), body))
        }
        return out
    }

    suspend fun reportLocation(kind: String) {
        val fix = LocationFixer.measureOnce(appCtx, kind) ?: return
        rememberFix(fix)
        val sealed = sealForParents("location.fix", kind, fix.toJson()) ?: return
        try {
            api.postLocation(kind, fix.measuredAt, sealed)
        } catch (e: Exception) {
            // 送れなければ端末に保存し、次に通信できたときまとめて送る
            enqueuePendingLocation(kind, fix.measuredAt, sealed)
        }
    }

    private fun enqueuePendingLocation(kind: String, measuredAt: Long, sealed: JSONObject) {
        val queue = JSONArray(store.get("pending_locations") ?: "[]")
        queue.put(JSONObject().put("kind", kind).put("measuredAt", measuredAt).put("sealedByParent", sealed))
        while (queue.length() > 48) queue.remove(0)
        store.put("pending_locations", queue.toString())
    }

    private suspend fun flushPendingLocations() {
        val queue = JSONArray(store.get("pending_locations") ?: "[]")
        if (queue.length() == 0) return
        val remaining = JSONArray()
        for (i in 0 until queue.length()) {
            val item = queue.getJSONObject(i)
            try {
                api.postLocation(item.getString("kind"), item.getLong("measuredAt"), item.getJSONObject("sealedByParent"))
            } catch (e: Exception) {
                remaining.put(item)
            }
        }
        store.put("pending_locations", remaining.toString())
    }

    /** 署名付きの位置共有要求を検証してから高頻度測位を始める。署名がなければ測らない。 */
    suspend fun handleLocateWake() {
        val active = api.activeLocate().optJSONObject("locate") ?: return
        val sessionId = active.getString("sessionId")
        if (liveSession != null) return
        try {
            val opened = SealedEnvelope.openSigned(
                identity, active.getString("signedRequest"), "locate.request", trusted::signPubOf, envelopeGuard,
            )
            require(trusted.get(opened.fromId)?.kind == "parent") { "not a parent" }
            require(opened.body.optString("deviceId") == deviceId) { "device mismatch" }
        } catch (e: Exception) {
            Log.w(TAG, "locate request rejected: ${e.message}")
            return
        }
        val leaseSec = active.optInt("leaseRemainingSec", 45).coerceIn(5, 45)
        val session = LiveLocationSession(
            appCtx, sessionId,
            sendFix = { fix ->
                rememberFix(fix)
                sealForParents("location.fix", sessionId, fix.toJson())?.let { sealed ->
                    try { api.locateFix(sessionId, sealed, fix.measuredAt) } catch (e: Exception) { null }
                }
            },
            scope = scope,
            onStopped = {
                liveLocating = false
                liveSession = null
                notifyUi("locate-stopped")
            },
        )
        liveSession = session
        liveLocating = true
        notifyUi("locate-started")
        session.start(leaseSec)
    }

    // ---------- WebSocket ----------

    /** local flavor 用: FCM の代わりに WebSocket を常時つないで起床イベントを受ける。 */
    fun startPersistentSignaling() {
        if (persistentSignalingWanted || !isPaired) return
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
        scope.launch {
            when (kind) {
                "incoming_call" -> signaling.connect()
                "config_updated" -> runCatching { refreshConfig() }
                "locate" -> runCatching { handleLocateWake() }
                "maintenance" -> runCatching { checkMaintenance() }
            }
        }
    }

    override fun onOpen() = notifyUi("ws-open")

    override fun onMessage(msg: JSONObject) {
        if (engine.handleSignaling(msg)) return
        when (msg.optString("type")) {
            "config.updated" -> scope.launch { runCatching { refreshConfig() } }
            "maintenance.request" -> scope.launch { runCatching { checkMaintenance() } }
            "locate.request" -> scope.launch { runCatching { handleLocateWake() } }
            else -> Log.d(TAG, "ws message: ${msg.optString("type")}")
        }
    }

    override fun onClosed(reason: String) {
        notifyUi("ws-closed")
    }

    private fun nextSeq(domain: String): Long {
        val key = "seq:$domain"
        val next = maxOf(store.getLong(key, 0) + 1, System.currentTimeMillis())
        store.putLong(key, next)
        return next
    }

    private fun loadConfig(): DeviceConfig =
        store.get("device_config")?.let { runCatching { DeviceConfig.fromJson(JSONObject(it)) }.getOrNull() } ?: DeviceConfig()

    companion object { const val TAG = "MimamoriChild" }
}
