package io.github.yusukeiwaki.rakuminimimamori.shared

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaStreamTrack
import org.webrtc.RtpTransceiver
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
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
 * FamilyHub の WebSocket で交換する。音声と子ども側の映像は WebRTC (DTLS-SRTP) で直接やりとりする。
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
    private val childCamera: Boolean = false,
    private val installGate: CallInstallGate? = null,
) {
    interface Listener {
        fun onIncomingCall(fromId: String, callId: String)
        fun onOutgoingRinging(toId: String, callId: String)
        fun onConnected(callId: String)
        fun onEnded(callId: String?, reason: String)
        fun onControl(message: JSONObject)
        fun onError(message: String)
        fun onRemoteVideo(visible: Boolean) {}
        fun onIncomingPreview(callId: String) {}
        fun onLocalCameraChanged() {}
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val main = Handler(Looper.getMainLooper())
    // プロセス再起動をまたいでも単調になるよう時刻を起点にする
    private val seq = AtomicLong(System.currentTimeMillis())
    private val replayGuard = ReplayGuard()
    private val iceMutex = Mutex()
    private val callMutex = installGate?.callMutex ?: Mutex()
    private val signalChannel = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)

    init {
        scope.launch {
            for (msg in signalChannel) {
                val callId = msg.optString("callId")
                callMutex.withLock {
                    when (val type = msg.optString("type")) {
                        "call.offer" -> handleOffer(msg.optString("from"), callId, msg.optString("sealed"), msg.optBoolean("parallel"))
                        "call.answer" -> handleSealedSdp(KIND_ANSWER, callId, msg.optString("sealed"))
                        "call.preview-answer" -> handleSealedSdp(KIND_PREVIEW, callId, msg.optString("sealed"))
                        KIND_PREVIEW_FRAME -> handlePreviewFrame(callId, msg.optString("sealed"))
                        "call.ice" -> handleSealedIce(callId, msg.optString("sealed"))
                        "call.end", "call.reject" -> endMatchingCall(callId, if (type == "call.reject") "rejected" else "remote-ended")
                        "call.missed" -> endMatchingCall(callId, "missed")
                        "call.answered_elsewhere" -> endMatchingCall(callId, "answered-elsewhere")
                    }
                }
            }
        }
    }

    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var audioTrack: AudioTrack? = null
    private var audioSource: AudioSource? = null
    private var camera: CallCamera? = null
    private var previewFrameSink: VideoSink? = null
    @Volatile var cameraStatus = CallCameraStatus.OFF
        private set
    private val egl by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { EglBase.create() }
    fun videoContext(): EglBase.Context = egl.eglBaseContext

    private val videoLock = Any()
    private var remoteVideo: VideoTrack? = null
    private var videoSink: VideoSink? = null
    private var remoteCameraEnabled: Boolean? = null
    @Volatile private var consented = false
    private var transportConnected = false
    @Volatile private var micEnabled = true

    fun setVideoSink(sink: VideoSink) = synchronized(videoLock) {
        videoSink?.let { remoteVideo?.removeSink(it) }
        videoSink = sink
        remoteVideo?.addSink(sink)
    }

    fun removeVideoSink(sink: VideoSink) = synchronized(videoLock) {
        if (videoSink === sink) {
            remoteVideo?.removeSink(sink)
            videoSink = null
        }
    }

    fun remoteVideoAvailable(): Boolean = synchronized(videoLock) {
        remoteVideo != null && remoteCameraEnabled != false
    }
    private var dataChannel: DataChannel? = null

    @Volatile var activeCallId: String? = null; private set
    @Volatile var peerId: String? = null; private set
    @Volatile var connectedAtMs: Long = 0; private set
    @Volatile var isDialing: Boolean = false; private set

    private data class PendingIncoming(val callId: String, val fromId: String, val sdp: String, val snapshotPreview: Boolean)
    private data class IncomingPreview(val callId: String, val bitmap: Bitmap, val expiresAt: Long)
    @Volatile private var pendingIncoming: PendingIncoming? = null
    @Volatile private var incomingPreview: IncomingPreview? = null
    @Volatile private var peerGeneration = 0L
    private var callWatcher: Job? = null
    private var phaseTimeout: Job? = null
    private var remoteDescriptionSet = false
    private var canSendLocalIce = false
    private val bufferedLocalIce = mutableListOf<IceCandidate>()
    private val bufferedRemoteIce = mutableListOf<IceCandidate>()
    private val sentLocalIce = mutableListOf<IceCandidate>()

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        val admBuilder = JavaAudioDeviceModule.builder(context)
        if (Build.VERSION.SDK_INT >= 29) {
            admBuilder.setUseHardwareAcousticEchoCanceler(true).setUseHardwareNoiseSuppressor(true)
        }
        val adm = admBuilder.createAudioDeviceModule()
        val created = try {
            PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(videoContext(), true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(videoContext()))
                .createPeerConnectionFactory()
        } finally {
            adm.release()
        }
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
        val generation = ++peerGeneration
        val created = f.createPeerConnection(config, observer(generation)) ?: throw IllegalStateException("PeerConnection creation failed")
        created.setAudioRecording(false)
        created.setAudioPlayout(false)
        audioSource = f.createAudioSource(MediaConstraints()).also { source ->
            audioTrack = f.createAudioTrack("mimamori-mic", source).apply { setEnabled(false) }
        }
        created.addTrack(audioTrack)
        pc = created
        remoteDescriptionSet = false
        canSendLocalIce = false
        synchronized(bufferedLocalIce) { bufferedLocalIce.clear() }
        synchronized(sentLocalIce) { sentLocalIce.clear() }
        return created
    }

    suspend fun commitUpdateWhenIdle(sessionId: Int, commit: () -> Unit): Boolean =
        checkNotNull(installGate).commitWhenIdle(sessionId, { currentCallId != null }, commit)

    suspend fun reconnectForIncomingCall() = callMutex.withLock {
        if (currentCallId == null) {
            // A socket left over from before device sleep may still appear connected.
            Log.i(TAG, "opening a fresh signaling connection for incoming call")
            signaling.reconnect()
        } else {
            signaling.connect()
        }
    }

    /** 発信。offer を封緘して POST /calls、応答は WebSocket で待つ。 */
    suspend fun startCall(to: MemberKeys) = callMutex.withLock {
        if (currentCallId != null || installGate?.isInstalling == true) return@withLock
        val me = myId() ?: throw IllegalStateException("not paired / not logged in")
        signaling.connect()
        try {
            val connection = createPeerConnection(rtcConfig())
            val preview = if (childCamera) {
                val localCamera = prepareCamera()
                if (localCamera != null) {
                    connection.addTransceiver(localCamera.track, direction(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
                    updateCameraCapture(enabled = true)
                    true
                } else false
            } else {
                connection.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                    direction(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
                false
            }
            val generation = peerGeneration
            dataChannel = connection.createDataChannel("control", DataChannel.Init()).apply { registerObserver(dataObserver(generation)) }
            val offer = connection.createOffer()
            Log.i(TAG, "Offer video: ${CallPreview.videoDirection(offer.description)}")
            connection.setLocalDescription(offer)
            val sealed = SealedEnvelope.sealSigned(
                identity, me, to.encPub, KIND_OFFER, callId = null, seq.next(),
                JSONObject().put("sdp", offer.description).put("preview", preview),
            )
            val call = api.createCall(to.id, sealed)
            val callId = call.id
            activeCallId = callId
            peerId = to.id
            isDialing = true
            if (call.parallel && preview) startPreviewFrames(callId, me, to)
            watchCall(callId)
            scheduleTimeout(callId, RING_LIMIT_MS, "missed")
            flushLocalIce()
            onMain { listener.onOutgoingRinging(to.id, callId) }
            Log.i(TAG, "outgoing call $callId -> ${to.id}")
        } catch (error: Exception) {
            cleanup()
            throw error
        }
    }

    /** WebSocket の call.* を処理する。処理したら true。 */
    fun handleSignaling(msg: JSONObject): Boolean {
        val type = msg.optString("type")
        if (type !in CALL_SIGNALS) return false
        signalChannel.trySend(msg)
        return true
    }

    private suspend fun handleOffer(fromId: String, callId: String, sealed: String, parallel: Boolean) {
        if (callId.isBlank() || currentCallId == callId || installGate?.isInstalling == true) return
        try {
            if (trusted.get(fromId) == null) {
                Log.w(TAG, "offer from untrusted member $fromId ignored")
                return
            }
            val opened = SealedEnvelope.openSigned(identity, sealed, KIND_OFFER, trusted::signPubOf, replayGuard)
            if (opened.fromId != fromId) throw SecurityException("from mismatch")
            if (activeCallId != null || pendingIncoming != null) {
                sendEnd(callId, fromId, reject = true, busy = true)
                return
            }
            val sdp = opened.body.getString("sdp")
            val preview = !childCamera && trusted.get(fromId)?.kind == "device" &&
                CallPreview.isOffered(opened.body.optBoolean("preview"), sdp)
            val incoming = PendingIncoming(callId, fromId, sdp, snapshotPreview = parallel && preview)
            pendingIncoming = incoming
            watchCall(callId)
            scheduleTimeout(callId, RING_LIMIT_MS, "missed")
            Log.i(TAG, "incoming call $callId from $fromId (signature ok)")
            onMain { listener.onIncomingCall(fromId, callId) }
            if (!parallel && preview) {
                // Establish the video transport while the call is still ringing.
                // Audio stays disabled until the guardian explicitly accepts.
                runCatching { preparePreview(incoming) }
                    .onFailure { Log.w(TAG, "Could not prepare incoming preview", it) }
            }
        } catch (e: Exception) {
            // 署名のない呼び出しは鳴らさない (設計書 6章)
            Log.w(TAG, "offer rejected: ${e.message}")
        }
    }

    suspend fun answerIncoming(expectedId: String? = null, startCamera: Boolean = true) = callMutex.withLock {
        val incoming = pendingIncoming?.takeIf { expectedId == null || it.callId == expectedId } ?: return@withLock
        val me = myId() ?: throw IllegalStateException("not paired / not logged in")
        val peer = trusted.get(incoming.fromId) ?: throw SecurityException("unknown caller")
        val prepared = pc?.localDescription
        val preparedTransport = prepared?.type == SessionDescription.Type.ANSWER
        if (!preparedTransport && pc != null) releaseMedia()
        pendingIncoming = null
        incomingPreview = null
        activeCallId = incoming.callId
        peerId = incoming.fromId
        scheduleTimeout(incoming.callId, CONNECT_LIMIT_MS, "ice-failed")
        signaling.connect()
        try {
            val answer = if (preparedTransport && prepared != null) prepared else createAnswerFor(incoming, startCamera)
            val sealed = SealedEnvelope.sealSigned(
                identity, me, peer.encPub, KIND_ANSWER, incoming.callId, seq.next(),
                JSONObject().put("sdp", answer.description),
            )
            check(signaling.send(JSONObject().put("type", "call.answer").put("callId", incoming.callId).put("sealed", sealed)))
            flushLocalIce()
            acceptMedia(incoming.callId)
            Log.i(TAG, "answered call ${incoming.callId}")
        } catch (error: Exception) {
            sendEnd(incoming.callId, incoming.fromId, reject = false)
            endMatchingCall(incoming.callId, "answer-failed")
            throw error
        }
    }

    private suspend fun preparePreview(incoming: PendingIncoming) {
        val me = myId() ?: return
        val peer = trusted.get(incoming.fromId) ?: return
        val answer = createAnswerFor(incoming)
        val sealed = SealedEnvelope.sealSigned(
            identity, me, peer.encPub, KIND_PREVIEW, incoming.callId, seq.next(),
            JSONObject().put("sdp", answer.description),
        )
        check(signaling.send(JSONObject().put("type", KIND_PREVIEW).put("callId", incoming.callId).put("sealed", sealed)))
        flushLocalIce()
    }

    private fun startPreviewFrames(callId: String, fromId: String, to: MemberKeys) {
        val track = camera?.track ?: return
        var nextFrameAt = 0L
        val sink = VideoSink { frame ->
            val capturedAt = SystemClock.elapsedRealtime()
            if (capturedAt < nextFrameAt || cameraStatus == CallCameraStatus.OFF ||
                cameraStatus == CallCameraStatus.UNAVAILABLE) return@VideoSink
            nextFrameAt = capturedAt + CallPreviewFrame.INTERVAL_MS
            val body = runCatching { CallPreviewFrame.encode(frame) }
                .onFailure { Log.w(TAG, "Could not encode incoming preview", it) }
                .getOrNull() ?: return@VideoSink
            scope.launch {
                callMutex.withLock {
                    if (activeCallId != callId || !isDialing || camera?.capturing != true ||
                        cameraStatus == CallCameraStatus.UNAVAILABLE ||
                        SystemClock.elapsedRealtime() - capturedAt >= CallPreviewFrame.INTERVAL_MS) return@withLock
                    runCatching {
                        val sealed = SealedEnvelope.sealSigned(
                            identity, fromId, to.encPub, KIND_PREVIEW_FRAME, callId, seq.next(), body,
                        )
                        signaling.send(JSONObject().put("type", KIND_PREVIEW_FRAME).put("callId", callId).put("sealed", sealed))
                    }.onFailure { Log.w(TAG, "Could not send incoming preview", it) }
                }
            }
        }
        previewFrameSink = sink
        track.addSink(sink)
    }

    private fun stopPreviewFrames() {
        previewFrameSink?.let { camera?.track?.removeSink(it) }
        previewFrameSink = null
    }

    private fun handlePreviewFrame(callId: String, sealed: String) {
        val incoming = pendingIncoming ?: return
        if (incoming.callId != callId || !incoming.snapshotPreview || sealed.length > CallPreviewFrame.MAX_SEALED_LENGTH) return
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, KIND_PREVIEW_FRAME, trusted::signPubOf, replayGuard)
            if (opened.callId != callId || opened.fromId != incoming.fromId) return
            val bitmap = CallPreviewFrame.decode(opened.body) ?: return
            incomingPreview = IncomingPreview(callId, bitmap, SystemClock.elapsedRealtime() + CallPreviewFrame.LIFETIME_MS)
            onMain { if (incomingCallId == callId) listener.onIncomingPreview(callId) }
        } catch (error: Exception) {
            Log.w(TAG, "Incoming preview rejected: ${error.message}")
        }
    }

    fun incomingPreview(callId: String): Bitmap? = incomingPreview
        ?.takeIf { it.callId == callId && SystemClock.elapsedRealtime() < it.expiresAt }
        ?.bitmap

    private suspend fun createAnswerFor(incoming: PendingIncoming, startCamera: Boolean = false): SessionDescription {
        val connection = createPeerConnection(rtcConfig())
        connection.setRemoteDescription(SessionDescription(SessionDescription.Type.OFFER, incoming.sdp))
        remoteDescriptionSet = true
        val video = connection.transceivers.firstOrNull {
            it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO && it.mid != null
        }
        if (childCamera) {
            val localCamera = if (video != null && CallPreview.canReceiveVideo(incoming.sdp)) prepareCamera() else null
            if (video != null && localCamera != null) {
                check(video.sender.setTrack(localCamera.track, false)) { "The child video track could not be attached" }
                video.sender.setStreams(listOf("mimamori"))
                check(video.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY))
                updateCameraCapture(startCamera)
                Log.i(TAG, "Child video attached to the offered video section (${video.direction})")
            } else {
                updateCameraStatus(if (startCamera) CallCameraStatus.UNAVAILABLE else CallCameraStatus.OFF)
            }
        } else if (video != null) {
            check(video.setDirection(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY))
        }
        flushRemoteIce()
        return connection.createAnswer().also {
            connection.setLocalDescription(it)
            Log.i(TAG, "Answer video: ${CallPreview.videoDirection(it.description)}")
        }
    }

    private fun direction(value: RtpTransceiver.RtpTransceiverDirection) = RtpTransceiver.RtpTransceiverInit(value)

    private fun prepareCamera(): CallCamera? {
        val generation = peerGeneration
        camera = runCatching {
            CallCamera.create(context, ensureFactory(), videoContext()) { hasFrames ->
                scope.launch {
                    callMutex.withLock {
                        if (generation != peerGeneration || camera?.capturing != true) return@withLock
                        updateCameraStatus(if (hasFrames) CallCameraStatus.ON else CallCameraStatus.UNAVAILABLE)
                    }
                }
            }
        }.onFailure { Log.w(TAG, "Call camera unavailable", it) }.getOrNull()
        if (camera == null) updateCameraStatus(CallCameraStatus.UNAVAILABLE)
        return camera
    }

    fun setCameraEnabled(callId: String, enabled: Boolean) {
        if (!childCamera) return
        scope.launch {
            callMutex.withLock {
                if (currentCallId == callId) updateCameraCapture(enabled)
            }
        }
    }

    private fun updateCameraCapture(enabled: Boolean) {
        val localCamera = camera
        if (localCamera == null) {
            updateCameraStatus(if (enabled) CallCameraStatus.UNAVAILABLE else CallCameraStatus.OFF)
            return
        }
        if (enabled && localCamera.capturing) return
        updateCameraStatus(if (enabled) CallCameraStatus.STARTING else CallCameraStatus.OFF)
        runCatching { localCamera.setEnabled(enabled) }.onFailure {
            Log.w(TAG, "Camera toggle failed", it)
            updateCameraStatus(CallCameraStatus.UNAVAILABLE)
        }
    }

    private fun updateCameraStatus(status: CallCameraStatus) {
        if (status == cameraStatus) return
        cameraStatus = status
        sendCameraState()
        onMain { listener.onLocalCameraChanged() }
    }

    private fun sendCameraState() {
        val status = cameraStatus
        if (childCamera && status != CallCameraStatus.STARTING) {
            sendControl(JSONObject().put("type", "camera").put("enabled", status == CallCameraStatus.ON))
        }
    }

    private fun acceptMedia(id: String) {
        consented = true
        pc?.setAudioPlayout(true)
        pc?.setAudioRecording(true)
        audioTrack?.setEnabled(micEnabled)
        if (transportConnected) becomeConnected(id)
    }

    private fun becomeConnected(id: String) {
        phaseTimeout?.cancel()
        if (connectedAtMs != 0L) return
        connectedAtMs = System.currentTimeMillis()
        onMain { listener.onConnected(id) }
        if (closeWsOnConnect) signaling.close()
    }

    fun rejectIncoming(expectedId: String? = incomingCallId) {
        if (expectedId == null) return
        scope.launch {
            callMutex.withLock {
                val incoming = pendingIncoming?.takeIf { it.callId == expectedId } ?: return@withLock
                sendEnd(incoming.callId, incoming.fromId, reject = true)
                endMatchingCall(incoming.callId, "rejected-locally")
            }
        }
    }

    fun hangup(expectedId: String? = currentCallId) {
        if (expectedId == null) return
        scope.launch {
            callMutex.withLock {
                if (currentCallId != expectedId) return@withLock
                val peer = peerId ?: incomingFromId ?: return@withLock
                sendControl(JSONObject().put("type", "end"))
                sendEnd(expectedId, peer, reject = false)
                endMatchingCall(expectedId, "local-ended")
            }
        }
    }

    fun shutdown() {
        scope.launch {
            callMutex.withLock { cleanup() }
            factory?.dispose()
            factory = null
            scope.cancel()
        }
    }

    fun sendControl(message: JSONObject) {
        val dc = dataChannel
        if (dc != null && dc.state() == DataChannel.State.OPEN) {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(message.toString().toByteArray()), false))
        }
    }

    fun setMicEnabled(enabled: Boolean) {
        micEnabled = enabled
        audioTrack?.setEnabled(enabled && consented)
    }

    val hasIncoming: Boolean get() = pendingIncoming != null
    val incomingFromId: String? get() = pendingIncoming?.fromId
    val incomingCallId: String? get() = pendingIncoming?.callId
    val currentCallId: String? get() = activeCallId ?: incomingCallId

    private fun watchCall(id: String) {
        callWatcher?.cancel()
        callWatcher = scope.launch {
            while (currentCallId == id) {
                delay(4_000)
                reconcileCall(id)
            }
        }
    }

    suspend fun reconcileCall(id: String? = currentCallId) {
        if (id == null) return
        val state = try {
            api.callState(id)
        } catch (error: ApiException) {
            if (error.status == 404) "ended" else return
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return
        }
        if (state != "ringing" && state != "accepted") {
            callMutex.withLock { endMatchingCall(id, if (pendingIncoming?.callId == id) "missed" else "remote-ended") }
        }
    }

    private fun scheduleTimeout(id: String, milliseconds: Long, reason: String) {
        phaseTimeout?.cancel()
        phaseTimeout = scope.launch {
            delay(milliseconds)
            callMutex.withLock {
                if (currentCallId != id) return@withLock
                (peerId ?: incomingFromId)?.let { sendEnd(id, it, reject = false) }
                endMatchingCall(id, reason)
            }
        }
    }

    private fun endMatchingCall(id: String, reason: String) {
        if (id != currentCallId) return
        cleanup()
        Log.i(TAG, "call $id ended: $reason")
        onMain { listener.onEnded(id, reason) }
    }

    private suspend fun handleSealedSdp(kind: String, callId: String, sealed: String) {
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, kind, trusted::signPubOf, replayGuard)
            val connection = pc ?: return
            if (callId != activeCallId || opened.fromId != peerId || opened.callId != callId) return
            if (kind == KIND_PREVIEW && (!childCamera || camera == null || !isDialing)) return
            if (!remoteDescriptionSet) {
                connection.setRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, opened.body.getString("sdp")))
                remoteDescriptionSet = true
                flushRemoteIce()
            }
            // A guardian may open in the background after the first ICE candidates were sent.
            synchronized(sentLocalIce) { sentLocalIce.toList() }.forEach { sendLocalIce(it, remember = false) }
            if (kind == KIND_ANSWER) {
                isDialing = false
                stopPreviewFrames()
                if (connectedAtMs == 0L) scheduleTimeout(callId, CONNECT_LIMIT_MS, "ice-failed")
                acceptMedia(callId)
            }
            Log.i(TAG, "remote ${if (kind == KIND_PREVIEW) "preview" else "answer"} applied for $callId")
        } catch (e: Exception) {
            Log.w(TAG, "answer rejected: ${e.message}")
        }
    }

    private fun handleSealedIce(callId: String, sealed: String) {
        try {
            val opened = SealedEnvelope.openSigned(identity, sealed, KIND_ICE, trusted::signPubOf, replayGuard)
            if (callId != currentCallId || opened.callId != callId || opened.fromId != (peerId ?: incomingFromId)) return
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

    private fun sendLocalIce(candidate: IceCandidate, remember: Boolean = true) {
        val callId = currentCallId ?: return
        val peer = (peerId ?: incomingFromId)?.let { trusted.get(it) } ?: return
        if (remember) synchronized(sentLocalIce) {
            if (sentLocalIce.size < 64) sentLocalIce.add(candidate)
        }
        val me = myId() ?: return
        scope.launch {
            try {
                // 連番の採番と送信を直列化する (並び替わると相手の再送チェックで捨てられる)
                iceMutex.withLock {
                if (currentCallId != callId) return@withLock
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

    private fun sendEnd(callId: String, toId: String, reject: Boolean, busy: Boolean = false) {
        scope.launch {
            try {
                api.endCall(callId, reject, busy)
                return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An existing WebSocket may still be usable when the HTTP request fails.
            }
            try {
                val me = myId() ?: return@launch
                val peer = trusted.get(toId) ?: return@launch
                val sealed = SealedEnvelope.sealSigned(
                    identity, me, peer.encPub, KIND_END, callId, seq.next(), JSONObject(),
                )
                signaling.connect()
                signaling.send(
                    JSONObject().put("type", if (reject) "call.reject" else "call.end")
                        .put("callId", callId).put("sealed", sealed).put("busy", busy),
                )
            } catch (e: Exception) {
                Log.w(TAG, "send end failed: ${e.message}")
            }
        }
    }

    private fun cleanup() {
        ++peerGeneration
        phaseTimeout?.cancel()
        phaseTimeout = null
        callWatcher?.cancel()
        callWatcher = null
        pendingIncoming = null
        incomingPreview = null
        releaseMedia()
        synchronized(bufferedLocalIce) { bufferedLocalIce.clear() }
        synchronized(bufferedRemoteIce) { bufferedRemoteIce.clear() }
        synchronized(sentLocalIce) { sentLocalIce.clear() }
        consented = false
        transportConnected = false
        micEnabled = true
        activeCallId = null
        peerId = null
        connectedAtMs = 0
        isDialing = false
        remoteDescriptionSet = false
        canSendLocalIce = false
    }

    private fun releaseMedia() {
        stopPreviewFrames()
        synchronized(videoLock) {
            videoSink?.let { remoteVideo?.removeSink(it) }
            remoteVideo = null
            remoteCameraEnabled = null
        }
        runCatching { dataChannel?.close() }
        dataChannel = null
        runCatching { camera?.setEnabled(false) }
        runCatching { pc?.dispose() }
        pc = null
        camera?.close()
        camera = null
        updateCameraStatus(CallCameraStatus.OFF)
        audioTrack?.dispose()
        audioTrack = null
        audioSource?.dispose()
        audioSource = null
        remoteDescriptionSet = false
        transportConnected = false
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun dataObserver(generation: Long) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {}
        override fun onStateChange() { if (generation == peerGeneration) sendCameraState() }
        override fun onMessage(buffer: DataChannel.Buffer) {
            val bytes = ByteArray(buffer.data.remaining()).apply { buffer.data.get(this) }
            try {
                val msg = JSONObject(String(bytes))
                if (msg.optString("type") == "end") {
                    scope.launch {
                        callMutex.withLock {
                            if (generation == peerGeneration) activeCallId?.let { endMatchingCall(it, "remote-ended") }
                        }
                    }
                } else if (generation == peerGeneration) {
                    if (!childCamera && msg.optString("type") == "camera") {
                        synchronized(videoLock) { remoteCameraEnabled = msg.optBoolean("enabled") }
                        onMain { if (generation == peerGeneration) listener.onRemoteVideo(remoteVideoAvailable()) }
                    } else {
                        onMain { listener.onControl(msg) }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "bad datachannel message: ${e.message}")
            }
        }
    }

    private fun observer(generation: Long) = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            Log.i(TAG, "ICE state: $state")
            scope.launch {
                callMutex.withLock {
                    if (generation != peerGeneration) return@withLock
                    val id = currentCallId ?: return@withLock
                    when (state) {
                        PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> {
                            transportConnected = true
                            if (consented) becomeConnected(id)
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            transportConnected = false
                            if (consented) {
                                peerId?.let { sendEnd(id, it, reject = false) }
                                endMatchingCall(id, "ice-failed")
                            }
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            transportConnected = false
                            if (connectedAtMs > 0L) scheduleTimeout(id, CONNECT_LIMIT_MS, "ice-failed")
                        }
                        else -> {}
                    }
                }
            }
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onIceCandidate(candidate: IceCandidate) {
            if (generation != peerGeneration) return
            if (canSendLocalIce && currentCallId != null) sendLocalIce(candidate)
            else synchronized(bufferedLocalIce) { bufferedLocalIce.add(candidate) }
        }
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(channel: DataChannel) {
            if (generation == peerGeneration) {
                dataChannel = channel
                channel.registerObserver(dataObserver(generation))
                sendCameraState()
            }
        }
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = receiveVideo(receiver)

        override fun onTrack(transceiver: RtpTransceiver) = receiveVideo(transceiver.receiver)

        private fun receiveVideo(receiver: RtpReceiver) {
            if (childCamera || generation != peerGeneration) return
            val track = receiver.track() as? VideoTrack ?: return
            synchronized(videoLock) {
                if (generation != peerGeneration || remoteVideo?.id() == track.id()) return
                videoSink?.let { sink ->
                    remoteVideo?.removeSink(sink)
                    track.addSink(sink)
                }
                remoteVideo = track
            }
            onMain { if (generation == peerGeneration) listener.onRemoteVideo(remoteVideoAvailable()) }
        }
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
            }, MediaConstraints())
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
        private const val RING_LIMIT_MS = 32_000L
        private const val CONNECT_LIMIT_MS = 20_000L
        private val CALL_SIGNALS = setOf("call.offer", "call.answer", "call.preview-answer", "call.ice",
            "call.end", "call.reject", "call.missed", "call.answered_elsewhere", KIND_PREVIEW_FRAME)
        const val KIND_OFFER = "call.offer"
        const val KIND_ANSWER = "call.answer"
        private const val KIND_PREVIEW = "call.preview-answer"
        private const val KIND_PREVIEW_FRAME = "call.preview-frame"
        const val KIND_ICE = "call.ice"
        const val KIND_END = "call.end"
    }
}
