package jp.example.mimamori.shared

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 自前 VoIP (設計書 6章)。offer/answer/ICE は SealedEnvelope で署名+HPKE封緘し、
 * FamilyHub の WebSocket で交換する。音声は WebRTC (DTLS-SRTP) のみ、音声専用。
 * SDP 内の DTLS フィンガープリントが署名で守られるため、サーバーや TURN は中間者になれない。
 */
class CallEngine(
    private val context: Context,
    private val identity: Identity,
    private val myId: () -> String?,
    private val api: ApiClient,
    private val signaling: SignalingClient,
    private val trusted: TrustedMembers,
    private val listener: Listener,
    private val closeWsOnConnect: Boolean = false,
) {
    interface Listener {
        fun onIncomingCall(fromId: String, callId: String)
        fun onOutgoingRinging(toId: String, callId: String)
        fun onConnected(callId: String)
        fun onEnded(callId: String?, reason: String)
        fun onMissed(callId: String)
        fun onControl(message: JSONObject)
        fun onError(message: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())
    // プロセス再起動をまたいでも単調になるよう時刻を起点にする
    private val seq = AtomicLong(System.currentTimeMillis())
    private val replayGuard = ReplayGuard()
    private val iceMutex = Mutex()
    private val signalChannel = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)

    init {
        scope.launch {
            for (msg in signalChannel) {
                val callId = msg.optString("callId")
                when (msg.optString("type")) {
                    "call.offer" -> handleOffer(msg.optString("from"), callId, msg.optString("sealed"))
                    "call.answer" -> handleSealedSdp(KIND_ANSWER, callId, msg.optString("sealed"))
                    "call.ice" -> handleSealedIce(callId, msg.optString("sealed"))
                }
            }
        }
    }

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var audioTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null

    @Volatile var activeCallId: String? = null; private set
    @Volatile var peerId: String? = null; private set
    @Volatile var connectedAtMs: Long = 0; private set

    private data class PendingIncoming(val callId: String, val fromId: String, val sdp: String)
    private var pendingIncoming: PendingIncoming? = null
    private var remoteDescriptionSet = false
    private var canSendLocalIce = false
    private val bufferedLocalIce = mutableListOf<IceCandidate>()
    private val bufferedRemoteIce = mutableListOf<IceCandidate>()

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val admBuilder = JavaAudioDeviceModule.builder(context)
        if (Build.VERSION.SDK_INT >= 29) {
            admBuilder.setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true)
        }
        val created = PeerConnectionFactory.builder()
            .setAudioDeviceModule(admBuilder.createAudioDeviceModule())
            .createPeerConnectionFactory()
        factory = created
        return created
    }

    private suspend fun rtcConfig(): PeerConnection.RTCConfiguration {
        val servers = mutableListOf<PeerConnection.IceServer>()
        try {
            val arr = api.iceServers()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val urls = mutableListOf<String>()
                val urlArr = o.optJSONArray("urls")
                if (urlArr != null) for (j in 0 until urlArr.length()) urls.add(urlArr.getString(j))
                o.optString("url").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
                val builder = PeerConnection.IceServer.builder(urls)
                o.optString("username").takeIf { it.isNotEmpty() }?.let { builder.setUsername(it) }
                o.optString("credential").takeIf { it.isNotEmpty() }?.let { builder.setPassword(it) }
                servers.add(builder.createIceServer())
            }
        } catch (e: Exception) {
            Log.w(TAG, "ice-servers fetch failed, falling back to STUN: ${e.message}")
        }
        if (servers.isEmpty()) {
            servers.add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
        }
        return PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
    }

    private fun createPeerConnection(config: PeerConnection.RTCConfiguration): PeerConnection {
        val f = ensureFactory()
        val created = f.createPeerConnection(config, observer) ?: throw IllegalStateException("PeerConnection creation failed")
        val source = f.createAudioSource(MediaConstraints())
        audioTrack = f.createAudioTrack("mimamori-mic", source).apply { setEnabled(true) }
        created.addTrack(audioTrack)
        pc = created
        remoteDescriptionSet = false
        canSendLocalIce = false
        synchronized(bufferedLocalIce) { bufferedLocalIce.clear() }
        synchronized(bufferedRemoteIce) { bufferedRemoteIce.clear() }
        return created
    }

    /** 発信。offer を封緘して POST /calls、応答は WebSocket で待つ。 */
    suspend fun startCall(to: MemberKeys) {
        check(activeCallId == null && pendingIncoming == null) { "already in a call" }
        val me = myId() ?: throw IllegalStateException("not paired / not logged in")
        signaling.connect()
        val connection = createPeerConnection(rtcConfig())
        dataChannel = connection.createDataChannel("control", DataChannel.Init()).apply { registerObserver(dcObserver) }
        val offer = connection.createOffer()
        connection.setLocalDescription(offer)
        val sealed = SealedEnvelope.sealSigned(
            identity, me, to.encPub, KIND_OFFER, callId = null, seq.next(),
            JSONObject().put("sdp", offer.description),
        )
        val callId = api.createCall(to.id, sealed)
        activeCallId = callId
        peerId = to.id
        flushLocalIce()
        onMain { listener.onOutgoingRinging(to.id, callId) }
        Log.i(TAG, "outgoing call $callId -> ${to.id}")
    }

    /** WebSocket の call.* を処理する。処理したら true。 */
    fun handleSignaling(msg: JSONObject): Boolean {
        val type = msg.optString("type")
        if (!type.startsWith("call.")) return false
        val callId = msg.optString("callId")
        when (type) {
            // 到着順に1本で処理する (連番が前後すると再送チェックで正規の候補を捨ててしまうため)
            "call.offer", "call.answer", "call.ice" -> signalChannel.trySend(msg)
            "call.end", "call.reject" -> {
                Log.i(TAG, "remote ended call $callId")
                cleanup()
                onMain { listener.onEnded(callId, if (type == "call.reject") "rejected" else "remote-ended") }
            }
            "call.missed" -> {
                val wasActive = activeCallId == callId || pendingIncoming?.callId == callId
                if (wasActive) cleanup()
                onMain { listener.onMissed(callId) }
            }
            else -> return false
        }
        return true
    }

    private fun handleOffer(fromId: String, callId: String, sealed: String) {
        try {
            if (trusted.get(fromId) == null) {
                Log.w(TAG, "offer from untrusted member $fromId ignored")
                return
            }
            val opened = SealedEnvelope.openSigned(identity, sealed, KIND_OFFER, trusted::signPubOf, replayGuard)
            if (opened.fromId != fromId) throw SecurityException("from mismatch")
            if (activeCallId != null || pendingIncoming != null) {
                sendEnd(callId, fromId, reject = true)
                return
            }
            pendingIncoming = PendingIncoming(callId, fromId, opened.body.getString("sdp"))
            Log.i(TAG, "incoming call $callId from $fromId (signature ok)")
            onMain { listener.onIncomingCall(fromId, callId) }
        } catch (e: Exception) {
            // 署名のない呼び出しは鳴らさない (設計書 6章)
            Log.w(TAG, "offer rejected: ${e.message}")
        }
    }

    suspend fun answerIncoming() {
        val incoming = pendingIncoming ?: throw IllegalStateException("no incoming call")
        val me = myId() ?: throw IllegalStateException("not paired / not logged in")
        val peer = trusted.get(incoming.fromId) ?: throw SecurityException("unknown caller")
        pendingIncoming = null
        signaling.connect()
        val connection = createPeerConnection(rtcConfig())
        activeCallId = incoming.callId
        peerId = incoming.fromId
        connection.setRemoteDescription(SessionDescription(SessionDescription.Type.OFFER, incoming.sdp))
        remoteDescriptionSet = true
        flushRemoteIce()
        val answer = connection.createAnswer()
        connection.setLocalDescription(answer)
        val sealed = SealedEnvelope.sealSigned(
            identity, me, peer.encPub, KIND_ANSWER, incoming.callId, seq.next(),
            JSONObject().put("sdp", answer.description),
        )
        signaling.send(JSONObject().put("type", "call.answer").put("callId", incoming.callId).put("sealed", sealed))
        flushLocalIce()
        Log.i(TAG, "answered call ${incoming.callId}")
    }

    fun rejectIncoming() {
        val incoming = pendingIncoming ?: return
        pendingIncoming = null
        sendEnd(incoming.callId, incoming.fromId, reject = true)
        onMain { listener.onEnded(incoming.callId, "rejected-locally") }
    }

    fun hangup() {
        val callId = activeCallId
        val peer = peerId
        if (callId != null && peer != null) {
            sendControl(JSONObject().put("type", "end"))
            sendEnd(callId, peer, reject = false)
        }
        val incoming = pendingIncoming
        cleanup()
        pendingIncoming = null
        onMain { listener.onEnded(callId ?: incoming?.callId, "local-ended") }
    }

    fun sendControl(message: JSONObject) {
        val dc = dataChannel
        if (dc != null && dc.state() == DataChannel.State.OPEN) {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(message.toString().toByteArray()), false))
        }
    }

    fun setMicEnabled(enabled: Boolean) {
        audioTrack?.setEnabled(enabled)
    }

    val hasIncoming: Boolean get() = pendingIncoming != null
    val incomingFromId: String? get() = pendingIncoming?.fromId

    private suspend fun handleSealedSdp(kind: String, callId: String, sealed: String) {
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, kind, trusted::signPubOf, replayGuard)
            val connection = pc ?: return
            if (callId != activeCallId) return
            connection.setRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, opened.body.getString("sdp")))
            remoteDescriptionSet = true
            flushRemoteIce()
            Log.i(TAG, "remote answer applied for $callId")
        } catch (e: Exception) {
            Log.w(TAG, "answer rejected: ${e.message}")
        }
    }

    private fun handleSealedIce(callId: String, sealed: String) {
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, KIND_ICE, trusted::signPubOf, replayGuard)
            val candidate = IceCandidate(
                opened.body.optString("sdpMid"),
                opened.body.optInt("sdpMLineIndex"),
                opened.body.getString("candidate"),
            )
            val connection = pc
            if (connection == null || !remoteDescriptionSet) {
                synchronized(bufferedRemoteIce) { bufferedRemoteIce.add(candidate) }
            } else {
                connection.addIceCandidate(candidate)
            }
        } catch (e: Exception) {
            Log.w(TAG, "ice rejected: ${e.message}")
        }
    }

    private fun flushRemoteIce() {
        val connection = pc ?: return
        synchronized(bufferedRemoteIce) {
            bufferedRemoteIce.forEach { connection.addIceCandidate(it) }
            bufferedRemoteIce.clear()
        }
    }

    private fun flushLocalIce() {
        canSendLocalIce = true
        synchronized(bufferedLocalIce) {
            val copy = bufferedLocalIce.toList()
            bufferedLocalIce.clear()
            copy.forEach { sendLocalIce(it) }
        }
    }

    private fun sendLocalIce(candidate: IceCandidate) {
        val callId = activeCallId ?: return
        val peer = peerId?.let { trusted.get(it) } ?: return
        val me = myId() ?: return
        scope.launch {
            try {
                // 連番の採番と送信を直列化する (並び替わると相手の再送チェックで捨てられる)
                iceMutex.withLock {
                val sealed = SealedEnvelope.sealSigned(
                    identity, me, peer.encPub, KIND_ICE, callId, seq.next(),
                    JSONObject().put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex).put("candidate", candidate.sdp),
                )
                signaling.send(JSONObject().put("type", "call.ice").put("callId", callId).put("sealed", sealed))
                }
            } catch (e: Exception) {
                Log.w(TAG, "send ice failed: ${e.message}")
            }
        }
    }

    private fun sendEnd(callId: String, toId: String, reject: Boolean) {
        scope.launch {
            try {
                val me = myId() ?: return@launch
                val peer = trusted.get(toId) ?: return@launch
                val sealed = SealedEnvelope.sealSigned(
                    identity, me, peer.encPub, KIND_END, callId, seq.next(), JSONObject(),
                )
                signaling.connect()
                signaling.send(
                    JSONObject().put("type", if (reject) "call.reject" else "call.end")
                        .put("callId", callId).put("sealed", sealed),
                )
            } catch (e: Exception) {
                Log.w(TAG, "send end failed: ${e.message}")
            }
        }
    }

    private fun cleanup() {
        try { dataChannel?.close() } catch (_: Exception) {}
        dataChannel = null
        try { pc?.close() } catch (_: Exception) {}
        pc = null
        audioTrack = null
        activeCallId = null
        peerId = null
        connectedAtMs = 0
        remoteDescriptionSet = false
        canSendLocalIce = false
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private val dcObserver = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() {}
        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining()).apply { buffer.data.get(this) }
            try {
                val msg = JSONObject(String(bytes))
                if (msg.optString("type") == "end") {
                    val callId = activeCallId
                    cleanup()
                    onMain { listener.onEnded(callId, "remote-ended") }
                } else {
                    onMain { listener.onControl(msg) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "bad datachannel message: ${e.message}")
            }
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "ICE state: $state")
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                    if (connectedAtMs == 0L) {
                        connectedAtMs = System.currentTimeMillis()
                        activeCallId?.let { id -> onMain { listener.onConnected(id) } }
                        if (closeWsOnConnect) signaling.close()
                    }
                }
                PeerConnection.IceConnectionState.FAILED -> {
                    val callId = activeCallId
                    cleanup()
                    onMain { listener.onEnded(callId, "ice-failed") }
                }
                PeerConnection.IceConnectionState.DISCONNECTED -> {
                    // 一時的な切断は WebRTC 側の再接続に任せる (ICE restart は今後の課題)
                    Log.w(TAG, "ICE disconnected")
                }
                else -> {}
            }
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onIceCandidate(candidate: IceCandidate) {
            if (canSendLocalIce && activeCallId != null) sendLocalIce(candidate)
            else synchronized(bufferedLocalIce) { bufferedLocalIce.add(candidate) }
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {
            dataChannel = channel.apply { registerObserver(dcObserver) }
        }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {}
    }

    private fun AtomicLong.next(): Long = incrementAndGet()

    // --- SdpObserver を suspend に包む ---
    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String) {}
        override fun onSetFailure(error: String) {}
    }

    private suspend fun PeerConnection.createOffer(): SessionDescription =
        suspendCancellableCoroutine { cont ->
            createOffer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription) { if (cont.isActive) cont.resume(desc) }
                override fun onCreateFailure(error: String) { if (cont.isActive) cont.resumeWithException(IllegalStateException(error)) }
            }, MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            })
        }

    private suspend fun PeerConnection.createAnswer(): SessionDescription =
        suspendCancellableCoroutine { cont ->
            createAnswer(object : SimpleSdpObserver() {
                override fun onCreateSuccess(desc: SessionDescription) { if (cont.isActive) cont.resume(desc) }
                override fun onCreateFailure(error: String) { if (cont.isActive) cont.resumeWithException(IllegalStateException(error)) }
            }, MediaConstraints())
        }

    private suspend fun PeerConnection.setLocalDescription(desc: SessionDescription) =
        suspendCancellableCoroutine { cont ->
            setLocalDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
                override fun onSetFailure(error: String) { if (cont.isActive) cont.resumeWithException(IllegalStateException(error)) }
            }, desc)
        }

    private suspend fun PeerConnection.setRemoteDescription(desc: SessionDescription) =
        suspendCancellableCoroutine { cont ->
            setRemoteDescription(object : SimpleSdpObserver() {
                override fun onSetSuccess() { if (cont.isActive) cont.resume(Unit) }
                override fun onSetFailure(error: String) { if (cont.isActive) cont.resumeWithException(IllegalStateException(error)) }
            }, desc)
        }

    companion object {
        private const val TAG = "MimamoriCall"
        const val KIND_OFFER = "call.offer"
        const val KIND_ANSWER = "call.answer"
        const val KIND_ICE = "call.ice"
        const val KIND_END = "call.end"
    }
}
