package io.github.yusukeiwaki.rakuminimimamori

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import io.github.yusukeiwaki.rakuminimimamori.call.CallActivity
import io.github.yusukeiwaki.rakuminimimamori.location.LiveLocationSession
import io.github.yusukeiwaki.rakuminimimamori.location.LocationFixer
import io.github.yusukeiwaki.rakuminimimamori.location.batteryPercent
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiException
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiClient
import io.github.yusukeiwaki.rakuminimimamori.shared.B64
import io.github.yusukeiwaki.rakuminimimamori.shared.CallEngine
import io.github.yusukeiwaki.rakuminimimamori.shared.DeviceConfig
import io.github.yusukeiwaki.rakuminimimamori.shared.DisplayNames
import io.github.yusukeiwaki.rakuminimimamori.shared.Identity
import io.github.yusukeiwaki.rakuminimimamori.shared.KeyList
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianInvite
import io.github.yusukeiwaki.rakuminimimamori.shared.IdentityStore
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationFix
import io.github.yusukeiwaki.rakuminimimamori.shared.LocationRetention
import io.github.yusukeiwaki.rakuminimimamori.shared.MaintenanceDuration
import io.github.yusukeiwaki.rakuminimimamori.shared.MemberKeys
import io.github.yusukeiwaki.rakuminimimamori.shared.PairingMac
import io.github.yusukeiwaki.rakuminimimamori.shared.ProfileAvatars
import io.github.yusukeiwaki.rakuminimimamori.shared.ReplayGuard
import io.github.yusukeiwaki.rakuminimimamori.shared.RingerMode
import io.github.yusukeiwaki.rakuminimimamori.shared.SealedEnvelope
import io.github.yusukeiwaki.rakuminimimamori.shared.SignalingClient
import io.github.yusukeiwaki.rakuminimimamori.shared.TrustedMembers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    @Volatile var guardianInvite: JSONObject? = null
        private set
    @Volatile private var guardianQr: Pair<String, GuardianInvite>? = null
    @Volatile private var guardianIds: Set<String>? = store.get("guardian_ids")?.let { text ->
        runCatching { JSONArray(text).let { ids -> (0 until ids.length()).map { ids.getString(it) }.toSet() } }.getOrNull()
    }
    private val pushRegistration = Mutex()
    private val inviteUpdates = Mutex()
    private val familyUpdates = Mutex()
    private val configUpdates = Mutex()
    private val pendingLocations = Mutex()
    private val locateUpdates = Mutex()
    private val displayNames = DisplayNames(store)

    private val avatars = ProfileAvatars(appCtx, store, identity, trusted, signaling, { deviceId }) {
        notifyUi("avatars-updated")
    }
    private var avatarRetry: Job? = null
    fun avatarFor(id: String) = avatars.bitmap(id)

    @Synchronized private fun refreshAvatars() {
        if (!avatars.hasMissing() || avatarRetry?.isActive == true) return
        avatarRetry = scope.launch {
            repeat(4) {
                if (!avatars.hasMissing()) return@launch
                signaling.connect()
                avatars.requestMissing()
                delay(5_000)
            }
        }
    }

    @Volatile var config: DeviceConfig = loadConfig()
        private set
    @Volatile private var retired = false
    val isPaired: Boolean get() = !retired && store.getSecret("device_token") != null
    fun familyId(): String? = store.get("family_id")

    @Volatile var liveLocating: Boolean = false; private set
    @Volatile var lastHeartbeatOkAt: Long = 0; private set
    @Volatile private var liveSession: LiveLocationSession? = null
    private var persistentSignalingWanted = false
    private var callChain: List<MemberKeys> = emptyList()
    private var callChainIndex = 0
    private var callConnectedOnce = false

    private val uiListeners = CopyOnWriteArrayList<(String) -> Unit>()
    internal val guardianInbox = GuardianInbox(api, store, identity, deviceId, trusted::signPubOf, ::permittedGuardian) {
        notifyUi("guardian-messages")
    }

    internal suspend fun confirmGuardianMessage(parentId: String, id: String) {
        if (guardianInbox.markRead(parentId, id)) scope.launch { runCatching { guardianInbox.refresh() } }
    }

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
            override fun onControl(message: JSONObject) = notifyUi("call-control")
            override fun onLocalCameraChanged() = notifyUi("call-camera")
            override fun onError(message: String) = notifyUi("call-error:$message")
        },
        installGate = (context.applicationContext as MimamoriApp).ota.callGate,
        closeWsOnConnect = !BuildConfig.LOCAL_DEV,
        childCamera = true,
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

    internal fun guardianQrFor(id: String): GuardianInvite? = guardianQr?.takeIf { it.first == id }?.second

    suspend fun refreshGuardianInvite() = inviteUpdates.withLock {
        if (!isPaired) return@withLock
        val next = api.pendingGuardianInvite().optJSONObject("invite")
        val requester = next?.optString("requestedBy")
        val pending = next?.takeIf { requester != null && permittedGuardian(requester) }
        if (pending?.optString("id") != guardianQr?.first) guardianQr = null
        updateGuardianInvite(pending)
    }

    private fun updateGuardianInvite(pending: JSONObject?) {
        val previous = guardianInvite
        guardianInvite = pending
        if (previous?.toString() != pending?.toString()) notifyUi("guardian-invite")
    }

    suspend fun issueGuardianInvite(id: String) = inviteUpdates.withLock {
        val family = familyId() ?: error("まだペアリングされていません")
        val pending = guardianInvite?.takeIf { it.optString("id") == id } ?: error("招待が見つかりません")
        val reply = api.issueGuardianInvite(id)
        guardianQr = id to GuardianInvite(family, deviceId, reply.getString("code"), identity.fingerprint())
        updateGuardianInvite(JSONObject(pending.toString()).put("phase", "issued").put("expiresAt", reply.getLong("expiresAt")))
    }

    suspend fun cancelGuardianInvite(id: String) = inviteUpdates.withLock {
        api.cancelGuardianInvite(id)
        if (guardianQr?.first == id) guardianQr = null
        if (guardianInvite?.optString("id") == id) updateGuardianInvite(null)
    }

    suspend fun approveGuardianInvite(id: String) = inviteUpdates.withLock {
        val pending = guardianInvite?.takeIf { it.optString("id") == id } ?: error("招待が見つかりません")
        val qr = guardianQrFor(id) ?: error("QR を発行し直してください")
        val claim = pending.getJSONObject("claim")
        val candidate = MemberKeys(claim.getString("id"), "parent", claim.getString("name"),
            claim.getString("signPub"), claim.getString("encPub"), trusted.get(claim.getString("id"))?.callOrder ?: 99)
        require(PairingMac.verify(qr.code, candidate.id, candidate.signPub, candidate.encPub, claim.getString("mac"))) {
            "保護者の鍵を確認できません"
        }
        fetchKeyList()
        val roster = (trusted.all() + candidate).associateBy { it.id }
        val version = (api.family().optJSONObject("keyList")?.optInt("version") ?: trusted.keyListVersion()) + 1
        val body = KeyList.canonicalBody(version, roster.values.toList())
        runCatching { refreshConfig() }
        val current = config
        val mirror = SealedEnvelope.sealSigned(identity, deviceId, candidate.encPub, "config.mirror", deviceId,
            nextSeq("config.mirror"), current.toJson().put("deviceId", deviceId))
        val approved = api.approveGuardianInvite(id, version, body, B64.encode(identity.sign(body.toByteArray())), current.version, mirror)
        trusted.applyKeyList(approved.getString("body"), approved.getString("signatures"), deviceId, identity.signPubB64)
        guardianQr = null
        updateGuardianInvite(null)
        fetchKeyList()
        notifyUi("members-updated")
    }

    private fun permittedGuardian(id: String): Boolean =
        trusted.get(id)?.kind == "parent" && guardianIds?.contains(id) != false

    fun deviceName(): String = store.get("device_name") ?: "こどものたんまつ"
    fun setDeviceName(name: String) = store.put("device_name", name)

    /** ペアリング後と起動時に鍵リスト・設定を取り込む。 */
    fun syncAfterPairingOrBoot() {
        if (!isPaired) return
        scope.launch {
            runCatching { fetchKeyList() }.onFailure { Log.w(TAG, "keylist: ${it.message}") }
            runCatching { guardianInbox.refresh() }
            runCatching { refreshConfig() }.onFailure { Log.w(TAG, "config: ${it.message}") }
            runCatching { heartbeat() }.onFailure { Log.w(TAG, "heartbeat: ${it.message}") }
        }
    }

    suspend fun fetchKeyList() = familyUpdates.withLock {
        if (!isPaired) return@withLock
        val res = try {
            api.family()
        } catch (error: ApiException) {
            if (error.status != 401) throw error
            retirePairing()
            return@withLock
        }
        var guardianRemoved = false
        res.optJSONArray("guardianIds")?.let { ids ->
            val next = (0 until ids.length()).map { ids.getString(it) }.toSet()
            if (next.isEmpty()) {
                retirePairing()
                return@withLock
            }
            guardianRemoved = guardianIds?.any { it !in next } == true
            guardianIds = next
            store.put("guardian_ids", ids.toString())
        }
        val keyList = res.optJSONObject("keyList")
        if (keyList != null && keyList.getInt("version") > trusted.keyListVersion()) {
            runCatching {
                trusted.applyKeyList(keyList.getString("body"), keyList.getString("signatures"), deviceId, identity.signPubB64)
            }.onFailure { Log.w(TAG, "keylist apply failed: ${it.message}") }
        }
        res.optJSONObject("displayNames")?.let(displayNames::replace)
        res.optJSONObject("avatars")?.let { avatars.replace(it) }
        res.optJSONArray("members")?.let { members ->
            trusted.retainMembers((0 until members.length()).map { members.getJSONObject(it).getString("id") }.toSet())
        }
        if (guardianRemoved) {
            if (engine.peerId?.let { !permittedGuardian(it) } == true ||
                engine.incomingFromId?.let { !permittedGuardian(it) } == true) engine.hangup()
            pendingLocations.withLock { store.put("pending_locations", null) }
            liveSession?.let { live -> withContext(Dispatchers.Main.immediate) { live.stop() } }
            guardianInbox.removeDepartedGuardians()
            runCatching { guardianInbox.refresh() }
            runCatching { refreshGuardianInvite() }
            runCatching { refreshConfig() }
        }
        refreshAvatars()
        notifyUi("members-updated")
    }

    @Synchronized private fun retirePairing() {
        if (!isPaired) return
        retired = true
        persistentSignalingWanted = false
        engine.hangup()
        signaling.close()
        val live = liveSession
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            live?.stop()
            scope.cancel()
            appCtx.stopService(Intent(appCtx, GuardianService::class.java))
            Workers.cancelAll(appCtx)
            CallNotifications.clear(appCtx)
            avatars.clear()
            store.clear()
            (appCtx as MimamoriApp).replaceSession(this)
            PolicyManager.exitToSetup(appCtx)
        }
    }

    // ---------- 生存報告 / 設定 / メンテナンス ----------

    fun onPushToken(token: String) {
        store.put("push_token", token)
        scope.launch { registerPushTokenIfNeeded() }
    }

    private suspend fun registerPushTokenIfNeeded() = pushRegistration.withLock {
        if (!isPaired) return@withLock
        val token = store.get("push_token") ?: return@withLock
        if (store.get("push_token_registered") == token) return@withLock
        runCatching { api.registerPushToken("android", token) }
            .onSuccess { store.put("push_token_registered", token) }
            .onFailure { Log.w(TAG, "push token registration failed") }
    }

    suspend fun heartbeat() {
        if (!isPaired) return
        pendingLocations.withLock { retainRecentPendingLocations() }
        val appliedVersion = config.version
        val body = JSONObject()
            .put("battery", batteryPercent(appCtx))
            .put("powerSave", appCtx.getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false)
            .put("mode", mode().name.lowercase())
            .put("appliedConfigVersion", appliedVersion)
            .put("ringerMode", currentRingerMode())
        lastFix()?.let { fix ->
            sealForParents("location.fix", "last", fix.toJson())?.let { sealed ->
                body.put("lastFixSealedByParent", sealed).put("lastFixMeasuredAt", fix.measuredAt)
            }
        }
        registerPushTokenIfNeeded()
        val res = try {
            api.heartbeat(body)
        } catch (error: ApiException) {
            if (error.status != 401) throw error
            retirePairing()
            return
        }
        lastHeartbeatOkAt = System.currentTimeMillis()
        val latestAvatars = res.optJSONObject("avatars")
        val latestGuardians = res.optJSONArray("guardianIds")?.let { ids ->
            (0 until ids.length()).map { ids.getString(it) }.toSet()
        }
        if (res.optInt("keyListVersion") > trusted.keyListVersion() ||
            (latestGuardians != null && latestGuardians != guardianIds) ||
            (latestAvatars != null && !avatars.matches(latestAvatars))) runCatching { fetchKeyList() }
        if (!isPaired) return
        refreshAvatars()
        flushPendingLocations()
        runCatching { guardianInbox.refresh() }
        val pending = res.optJSONObject("pending") ?: return
        if (pending.optInt("configVersion") > config.version) runCatching { refreshConfig() }
        if (pending.optBoolean("maintenance")) runCatching { checkMaintenance() }
        pending.optString("locateSessionId").takeIf { it.isNotEmpty() && it != "null" }?.let { runCatching { handleLocateWake() } }
        notifyUi("heartbeat-ok")
    }

    suspend fun refreshConfig() = configUpdates.withLock {
        val remote = api.getConfig().optJSONObject("config") ?: return@withLock
        val sealed = remote.getString("sealedConfig")
        if (sealed.isEmpty()) {
            config = DeviceConfig(remote.getInt("version"))
            store.put("device_config", config.toJson().toString())
            return@withLock
        }
        // 設定は版番号の前進で再送を防ぐため、ここでは署名検証のみ (再取得で同じ封緘を開くため)
        val opened = SealedEnvelope.openSigned(identity, sealed, "config", trusted::signPubOf, ReplayGuard(Long.MAX_VALUE / 2))
        require(permittedGuardian(opened.fromId)) { "この端末の保護者ではありません" }
        val fresh = DeviceConfig.fromJson(opened.body)
        if (fresh.version <= config.version) return@withLock
        fresh.ringerMode?.let(::applyRingerMode)
        config = fresh
        store.put("device_config", fresh.toJson().toString())
        Log.i(TAG, "config v${fresh.version} applied")
        notifyUi("config-updated")
        if (fresh.ringerMode != null) scope.launch { runCatching { heartbeat() } }
    }

    private fun currentRingerMode(): String? = when (appCtx.getSystemService(AudioManager::class.java)?.ringerMode) {
        AudioManager.RINGER_MODE_NORMAL -> "normal"
        AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
        AudioManager.RINGER_MODE_SILENT -> "silent"
        else -> null
    }

    private fun applyRingerMode(mode: RingerMode) {
        val audio = appCtx.getSystemService(AudioManager::class.java) ?: return
        try {
            audio.ringerMode = when (mode) {
                RingerMode.NORMAL -> AudioManager.RINGER_MODE_NORMAL
                RingerMode.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
            }
            if (mode == RingerMode.NORMAL && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
                val volume = halfRingerVolume(audio.getStreamMaxVolume(AudioManager.STREAM_RING))
                if (volume > 0) audio.setStreamVolume(AudioManager.STREAM_RING, volume, 0)
            }
        } catch (error: SecurityException) {
            Log.w(TAG, "Android blocked the ringer mode change", error)
        }
    }

    suspend fun checkMaintenance() {
        val sealed = api.getMaintenance().optJSONObject("maintenance")?.getString("sealedRequest") ?: return
        var accepted = false
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, "maintenance", trusted::signPubOf, envelopeGuard)
            val sender = trusted.get(opened.fromId)
            require(sender != null && permittedGuardian(sender.id)) { "sender is not a trusted parent of this device" }
            require(opened.body.optString("deviceId") == deviceId) { "device mismatch" }
            when (opened.body.getString("action")) {
                "start" -> {
                    val minutes = opened.body.optInt("minutes", MaintenanceDuration.DEFAULT_MINUTES)
                        .coerceIn(MaintenanceDuration.allowedMinutes)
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
            notifyUi("call-exhausted")
        } else {
            Log.i(TAG, "trying next parent: ${next.name}")
            startCallTo(next)
        }
    }

    fun orderedParents(): List<MemberKeys> {
        return trusted.parents().filter { permittedGuardian(it.id) }.map(displayNames::forMember)
    }

    fun memberForDisplay(id: String): MemberKeys? = trusted.get(id)?.let(displayNames::forMember)

    private fun onIncomingCall(fromId: String, callId: String) {
        val parent = memberForDisplay(fromId)
        if (parent == null || !permittedGuardian(fromId)) {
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

    fun answerCall(callId: String, speakerEnabled: Boolean) {
        scope.launch {
            try { engine.answerIncoming(callId, startCamera = speakerEnabled) } catch (e: Exception) { notifyUi("call-error:${e.message}") }
        }
    }

    // ---------- 位置 ----------

    @Synchronized
    fun lastFix(): LocationFix? {
        val stored = store.get("last_fix") ?: return null
        val recent = runCatching { LocationFix.fromJson(JSONObject(stored)) }.getOrNull()
            ?.takeIf { LocationRetention.isRecent(it.measuredAt) }
        if (recent == null) store.put("last_fix", null)
        return recent
    }

    @Synchronized
    fun rememberFix(fix: LocationFix) {
        if (!LocationRetention.isRecent(fix.measuredAt)) return
        val prev = lastFix()
        if (prev == null || fix.measuredAt >= prev.measuredAt) store.put("last_fix", fix.toJson().toString())
    }

    /** 位置を親ごとに封緘する。信頼済みの親がいなければ null。 */
    fun sealForParents(kind: String, groupId: String, body: JSONObject): JSONObject? {
        val parents = trusted.parents().filter { permittedGuardian(it.id) }
        if (parents.isEmpty()) return null
        val out = JSONObject()
        parents.forEach { parent ->
            out.put(parent.id, SealedEnvelope.sealSigned(identity, deviceId, parent.encPub, kind, groupId, nextSeq("loc"), body))
        }
        return out
    }

    suspend fun reportLocation(kind: String) {
        val fix = LocationFixer.measureOnce(appCtx, kind) ?: return
        if (!LocationRetention.isRecent(fix.measuredAt)) return
        rememberFix(fix)
        val sealed = sealForParents("location.fix", kind, fix.toJson()) ?: return
        try {
            api.postLocation(kind, fix.measuredAt, sealed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 送れなければ端末に保存し、次に通信できたときまとめて送る
            enqueuePendingLocation(kind, fix.measuredAt, sealed)
        }
    }

    private suspend fun enqueuePendingLocation(kind: String, measuredAt: Long, sealed: JSONObject) = pendingLocations.withLock {
        val queue = retainRecentPendingLocations()
        if (!LocationRetention.isRecent(measuredAt)) return@withLock
        queue.put(JSONObject().put("kind", kind).put("measuredAt", measuredAt).put("sealedByParent", sealed))
        while (queue.length() > 48) queue.remove(0)
        store.put("pending_locations", queue.toString())
    }

    private fun retainRecentPendingLocations(): JSONArray {
        val saved = store.get("pending_locations") ?: return JSONArray()
        val queue = runCatching { JSONArray(saved) }.getOrNull() ?: JSONArray()
        val recent = JSONArray()
        val now = System.currentTimeMillis()
        for (i in 0 until queue.length()) {
            val item = queue.optJSONObject(i) ?: continue
            if (LocationRetention.isRecent(item.optLong("measuredAt"), now)) recent.put(item)
        }
        val clean = recent.toString().takeIf { recent.length() > 0 }
        if (saved != clean) store.put("pending_locations", clean)
        return recent
    }

    private suspend fun flushPendingLocations() = pendingLocations.withLock {
        val queue = retainRecentPendingLocations()
        if (queue.length() == 0) return@withLock
        val remaining = JSONArray()
        for (i in 0 until queue.length()) {
            val item = queue.getJSONObject(i)
            if (!LocationRetention.isRecent(item.optLong("measuredAt"))) continue
            try {
                api.postLocation(item.getString("kind"), item.getLong("measuredAt"), item.getJSONObject("sealedByParent"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (LocationRetention.isRecent(item.optLong("measuredAt"))) remaining.put(item)
            }
        }
        store.put("pending_locations", remaining.toString().takeIf { remaining.length() > 0 })
    }

    /** 署名付きの位置共有要求を検証してから高頻度測位を始める。署名がなければ測らない。 */
    suspend fun handleLocateWake() = locateUpdates.withLock {
        val active = api.activeLocate().optJSONObject("locate") ?: return@withLock
        val sessionId = active.getString("sessionId")
        if (liveSession?.sessionId == sessionId) return@withLock
        try {
            val opened = SealedEnvelope.openSigned(
                identity, active.getString("signedRequest"), "locate.request", trusted::signPubOf, envelopeGuard,
            )
            require(permittedGuardian(opened.fromId)) { "not a parent of this device" }
            require(opened.body.optString("deviceId") == deviceId) { "device mismatch" }
        } catch (e: Exception) {
            Log.w(TAG, "locate request rejected: ${e.message}")
            return@withLock
        }
        val leaseSec = active.optInt("leaseRemainingSec", 45).coerceIn(5, 45)
        val session = LiveLocationSession(
            appCtx, sessionId,
            sendFix = send@{ fix ->
                if (!LocationRetention.isRecent(fix.measuredAt)) return@send null
                rememberFix(fix)
                sealForParents("location.fix", sessionId, fix.toJson())?.let { sealed ->
                    try { api.locateFix(sessionId, sealed, fix.measuredAt) } catch (e: Exception) { null }
                }
            },
            scope = scope,
            onStopped = {
                scope.launch(Dispatchers.Main.immediate) {
                    if (liveSession?.sessionId == sessionId) {
                        liveLocating = false
                        liveSession = null
                        notifyUi("locate-stopped")
                    }
                }
            },
        )
        withContext(Dispatchers.Main.immediate) {
            val previous = liveSession
            liveSession = session
            previous?.stop()
            liveLocating = true
            notifyUi("locate-started")
            session.start(leaseSec)
        }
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
                "incoming_call" -> {
                    runCatching { fetchKeyList() }
                    signaling.connect()
                }
                "guardian_invite" -> runCatching { refreshGuardianInvite() }
                "guardian_message" -> runCatching { guardianInbox.refresh() }
                "members_updated" -> runCatching { fetchKeyList() }
                "config_updated" -> runCatching { refreshConfig() }
                "locate" -> runCatching { handleLocateWake() }
                "maintenance" -> runCatching { checkMaintenance() }
            }
        }
    }

    override fun onOpen() {
        avatars.requestMissing()
        notifyUi("ws-open")
    }

    override fun onMessage(msg: JSONObject) {
        if (avatars.handles(msg)) {
            scope.launch { runCatching { avatars.handle(msg) } }
            return
        }
        if (engine.handleSignaling(msg)) return
        when (msg.optString("type")) {
            "guardian.invite" -> scope.launch { runCatching { refreshGuardianInvite() } }
            "guardian.message" -> scope.launch { runCatching { guardianInbox.refresh() } }
            "members.updated" -> scope.launch { runCatching { fetchKeyList() } }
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
