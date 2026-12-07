package io.github.yusukeiwaki.rakuminimimamori.parent.call

import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import io.github.yusukeiwaki.rakuminimimamori.shared.CallAudioRoute
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSink
import java.util.concurrent.atomic.AtomicBoolean
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentApp
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentSession
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi

class ParentCallActivity : AppCompatActivity() {
    private lateinit var screen: ParentCallView
    private lateinit var session: ParentSession
    private var callId = ""
    private var phase = ParentCallPhase.DIALING
    private val blockIncomingBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = Unit
    }
    private var muted = false
    private var callAudioActive = false
    private lateinit var videoRenderer: SurfaceViewRenderer
    private lateinit var previewImage: ImageView
    private val hasFrame = AtomicBoolean()
    @Volatile private var showVideo = false
    private val videoSink = VideoSink { frame ->
        if (showVideo) {
            videoRenderer.onFrame(frame)
            if (hasFrame.compareAndSet(false, true)) handler.post {
                if (!isDestroyed && showVideo) {
                    screen.showVideo(active = true)
                    android.util.Log.i("MimamoriVideo", "Showing the child's remote video")
                }
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val uiListener: (String) -> Unit = { event -> handler.post { if (!isDestroyed) onSessionEvent(event) } }

    private val tick = object : Runnable {
        override fun run() {
            val started = ParentApp.sessionOf(this@ParentCallActivity).engine.connectedAtMs
            if (started > 0) screen.showSeconds((System.currentTimeMillis() - started).coerceAtLeast(0) / 1_000)
            if (previewImage.visibility == View.VISIBLE && session.engine.incomingPreview(callId) == null) refreshPreview()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setBackgroundDrawable(ColorDrawable(ParentCallView.BACKGROUND))
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        session = ParentApp.sessionOf(this)
        callId = intent.getStringExtra(EXTRA_CALL_ID).orEmpty()
        if (callId.isEmpty() || session.engine.currentCallId != callId) {
            finish()
            return
        }
        onBackPressedDispatcher.addCallback(this, blockIncomingBack)
        val outgoing = session.engine.isDialing
        val peerId = session.engine.incomingFromId ?: session.engine.peerId.orEmpty()
        val peerName = session.memberForDisplay(peerId)?.name?.takeIf(String::isNotBlank) ?: "子ども端末"
        muted = savedInstanceState?.getBoolean(STATE_MUTED) ?: false
        screen = ParentCallView(this, peerName, session.avatarFor(peerId),
            onAnswer = ::answer,
            onReject = {
                session.engine.rejectIncoming(callId)
                finish()
            },
            onHangUp = {
                session.engine.hangup(callId)
                finish()
            },
            onSpeaker = {
                toggleSpeaker()
                updateAudioControls()
            },
            onMute = {
                muted = !muted
                session.engine.setMicEnabled(!muted)
                updateAudioControls()
            },
        )
        val root = FrameLayout(this).apply { setBackgroundColor(ParentCallView.BACKGROUND) }
        videoRenderer = SurfaceViewRenderer(this).apply {
            init(session.engine.videoContext(), null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(videoRenderer, FrameLayout.LayoutParams(-1, -1))
        previewImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = View.GONE
        }
        root.addView(previewImage, FrameLayout.LayoutParams(-1, -1))
        val statusBarBackdrop = View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0xB0121925.toInt(), 0x80121925.toInt()))
        }
        root.addView(statusBarBackdrop, FrameLayout.LayoutParams(-1, 0))
        ViewCompat.setOnApplyWindowInsetsListener(statusBarBackdrop) { view, insets ->
            val height = insets.getInsets(WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()).top
            if (view.layoutParams.height != height) view.updateLayoutParams { this.height = height }
            insets
        }
        root.addView(ParentUi.insetContent(screen), FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        showVideo = session.engine.remoteVideoAvailable()
        session.engine.setVideoSink(videoSink)
        session.addUiListener(uiListener)
        when {
            session.engine.connectedAtMs > 0 -> onSessionEvent("call-connected:$callId")
            outgoing -> showPhase(ParentCallPhase.DIALING, "呼び出し中…")
            session.engine.incomingCallId == callId -> showPhase(ParentCallPhase.INCOMING, "着信中")
            else -> showPhase(ParentCallPhase.CONNECTING, "接続中…")
        }
        if (intent.getBooleanExtra(EXTRA_ANSWER, false)) answer()
        if (outgoing) handler.postDelayed({
            if (phase == ParentCallPhase.DIALING) {
                val state = session.deviceStatus(peerId)
                val ago = state?.lastSeen?.takeIf { it > 0 }
                    ?.let { "${(System.currentTimeMillis() - it) / 60_000}分前" } ?: "不明"
                val battery = state?.battery?.let { "$it%" } ?: "不明"
                screen.showStatus("端末が応答しません\n最終確認 $ago・電池 $battery")
            }
        }, 15_000)
        handler.post(tick)
    }

    private fun onSessionEvent(event: String) {
        if (phase == ParentCallPhase.ENDED) return
        when {
            event.startsWith("call-video:") -> setVideoVisible(event.endsWith(":true"))
            event == "call-preview:$callId" -> refreshPreview()
            event == "call-audio-route" -> updateAudioControls()
            event == "call-answering:$callId" -> showPhase(ParentCallPhase.CONNECTING, "接続中…")
            event == "call-connected:$callId" -> {
                enterCallAudioMode()
                showPhase(ParentCallPhase.CONNECTED, "通話中")
                updateAudioControls()
            }
            event == "call-ended:$callId:missed" -> finishCall("応答がありませんでした")
            event.startsWith("call-ended:$callId:") -> finishCall("通話が終了しました")
            event.startsWith("call-error:") -> screen.showStatus("接続できません (${event.removePrefix("call-error:")})")
        }
    }

    private fun answer() {
        if (phase != ParentCallPhase.INCOMING || session.engine.incomingCallId != callId) return
        showPhase(ParentCallPhase.CONNECTING, "接続中…")
        enterCallAudioMode()
        session.answerCall(callId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getStringExtra(EXTRA_CALL_ID) != callId) {
            setIntent(intent)
            recreate()
        } else if (intent.getBooleanExtra(EXTRA_ANSWER, false)) {
            answer()
        }
    }

    private fun finishCall(message: String) {
        leaveCallAudioMode()
        setVideoVisible(false)
        showPhase(ParentCallPhase.ENDED, message)
        handler.postDelayed({ finish() }, 1_200)
    }

    private fun showPhase(next: ParentCallPhase, label: String) {
        phase = next
        blockIncomingBack.isEnabled = next == ParentCallPhase.INCOMING
        screen.showPhase(next, label)
        refreshPreview()
    }

    private fun refreshPreview() {
        val bitmap = if (phase == ParentCallPhase.INCOMING) session.engine.incomingPreview(callId) else null
        val visible = bitmap != null
        val wasVisible = previewImage.visibility == View.VISIBLE
        if (!visible && !wasVisible) return
        previewImage.setImageBitmap(bitmap)
        if (visible != wasVisible) {
            previewImage.visibility = if (visible) View.VISIBLE else View.GONE
            screen.showVideo(active = visible || hasFrame.get())
        }
    }

    private fun enterCallAudioMode() {
        if (TelecomHelper.activeConnection?.callId != callId) {
            getSystemService(AudioManager::class.java)?.mode = AudioManager.MODE_IN_COMMUNICATION
        }
        callAudioActive = true
    }

    private fun leaveCallAudioMode() {
        if (!callAudioActive) return
        callAudioActive = false
        getSystemService(AudioManager::class.java)?.let { audio ->
            CallAudioRoute.clear(audio)
            if (TelecomHelper.activeConnection?.callId != callId) audio.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun updateAudioControls() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        val speaker = TelecomHelper.activeConnection?.takeIf { it.callId == callId }?.speakerOn()
            ?: CallAudioRoute.isSpeaker(audio)
        screen.showAudioControls(speaker, muted)
    }

    private fun toggleSpeaker() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        val connection = TelecomHelper.activeConnection?.takeIf { it.callId == callId }
        val enable = !(connection?.speakerOn() ?: CallAudioRoute.isSpeaker(audio))
        if (connection?.changeSpeaker(enable) != true) CallAudioRoute.setSpeaker(audio, enable)
        handler.postDelayed({ if (!isDestroyed) updateAudioControls() }, 250)
    }

    private fun setVideoVisible(visible: Boolean) {
        showVideo = visible
        if (!visible) {
            hasFrame.set(false)
            videoRenderer.clearImage()
            screen.showVideo(active = previewImage.visibility == View.VISIBLE)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::session.isInitialized) session.incomingScreenVisible(callId)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (phase == ParentCallPhase.INCOMING && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE)) {
            session.silenceIncoming(callId)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_MUTED, muted)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::videoRenderer.isInitialized) {
            showVideo = false
            session.engine.removeVideoSink(videoSink)
            videoRenderer.release()
        }
        if (isFinishing) leaveCallAudioMode()
        ParentApp.sessionOf(this).removeUiListener(uiListener)
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_CALL_ID = "call_id"
        internal const val EXTRA_ANSWER = "answer"
        private const val STATE_MUTED = "muted"

        internal fun open(context: Context, callId: String): Intent =
            Intent(context, ParentCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(EXTRA_CALL_ID, callId)
    }
}
