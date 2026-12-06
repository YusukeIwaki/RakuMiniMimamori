package io.github.yusukeiwaki.rakuminimimamori.call

import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.view.ViewCompat
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import io.github.yusukeiwaki.rakuminimimamori.BuildConfig
import io.github.yusukeiwaki.rakuminimimamori.CallNotifications
import io.github.yusukeiwaki.rakuminimimamori.ChildUi
import io.github.yusukeiwaki.rakuminimimamori.ChildUi.callAction
import io.github.yusukeiwaki.rakuminimimamori.ChildUi.centered
import io.github.yusukeiwaki.rakuminimimamori.MimamoriApp
import io.github.yusukeiwaki.rakuminimimamori.shared.CallAudioRoute
import io.github.yusukeiwaki.rakuminimimamori.shared.CallCameraStatus
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.spacer

/**
 * 着信時は相手のアイコンと応答・拒否を表示し、応答後は通話用の操作に切り替える。
 */
class CallActivity : AppCompatActivity() {
    private lateinit var stateView: TextView
    private lateinit var timerView: TextView
    private lateinit var cameraStateView: TextView
    private lateinit var ringingControls: LinearLayout
    private lateinit var callControls: LinearLayout
    private lateinit var speakerButton: Button
    private var speakerRequested = true
    private var audioStarted = false
    private var callId: String? = null
    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var peerId: String = ""
    private var outgoing: Boolean = false
    private var connected = false
    private var answered = false
    private var finishedOnce = false
    private val handler = Handler(Looper.getMainLooper())

    private val uiListener: (String) -> Unit = { event -> handler.post { onSessionEvent(event) } }

    private val tick = object : Runnable {
        override fun run() {
            val session = MimamoriApp.sessionOf(this@CallActivity)
            val started = session.engine.connectedAtMs
            if (started > 0) {
                val sec = (System.currentTimeMillis() - started) / 1000
                timerView.text = "%02d:%02d".format(sec / 60, sec % 60)
            }
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = ChildUi.callBackground
        window.navigationBarColor = ChildUi.callBackground
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        val session = MimamoriApp.sessionOf(this)
        outgoing = intent.getBooleanExtra(EXTRA_OUTGOING, false)
        callId = session.engine.currentCallId
        connected = session.engine.connectedAtMs > 0L
        answered = connected || (!outgoing && !session.engine.hasIncoming)
        speakerRequested = savedInstanceState?.getBoolean("speaker", true) ?: true
        peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: session.engine.incomingFromId ?: ""
        val peerName = session.memberForDisplay(peerId)?.name ?: "おうちのひと"

        setContentView(ChildUi.screen(this, ChildUi.callBackground) {
            spacer(16)
            stateView = centered(if (outgoing) "よんでいるよ…" else "でんわだよ！", 20f, Color.WHITE)
            spacer(20)
            addView(ChildUi.avatar(context, peerName, peerId, 100, session.avatarFor(peerId)), LinearLayout.LayoutParams(dp(context, 100), dp(context, 100)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
            spacer(12)
            centered(peerName, 28f, Color.WHITE, bold = true)
            timerView = centered("", 20f, Color.WHITE)
            cameraStateView = centered("", 15f, ChildUi.homeText).apply {
                visibility = View.GONE
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
            spacer(12)
            ringingControls = LinearLayout(context).apply {
                visibility = if (outgoing || answered) View.GONE else View.VISIBLE
                callAction("でない", android.R.drawable.sym_call_missed, ChildUi.endRed) {
                    session.engine.rejectIncoming()
                    finishCall()
                }
                callAction("でる", android.R.drawable.ic_menu_call, ChildUi.answerGreen) { answer() }
            }
            addView(ringingControls, LinearLayout.LayoutParams(-1, -2))
            callControls = LinearLayout(context).apply {
                visibility = if (outgoing || answered) View.VISIBLE else View.GONE
                speakerButton = callAction("スピーカー", android.R.drawable.ic_lock_silent_mode_off, ChildUi.callSecondary) { toggleSpeaker() }
                callAction("きる", android.R.drawable.sym_call_missed, ChildUi.endRed) { hangupAndFinish() }
            }
            addView(callControls, LinearLayout.LayoutParams(-1, -2))
        })

        session.addUiListener(uiListener)
        updateSpeakerButton(speakerRequested)
        updateCameraState()
        if (outgoing || answered) enterCallAudioMode()
        if (connected) stateView.text = "おはなしできるよ"
        if (!outgoing && !answered) startRinging()
        handler.post(tick)
    }

    private fun answer() {
        if (answered || finishedOnce) return
        val id = callId ?: return
        answered = true
        ringingControls.visibility = View.GONE
        callControls.visibility = View.VISIBLE
        stopRinging()
        enterCallAudioMode()
        stateView.text = "つなげているよ…"
        updateCameraState()
        MimamoriApp.sessionOf(this).answerCall(id, speakerRequested)
        CallNotifications.clear(this)
        handler.postDelayed({
            if (!connected && !finishedOnce) stateView.text = "つながりません"
        }, 15_000)
    }

    private fun onSessionEvent(event: String) {
        when {
            event == "call-camera" -> updateCameraState()
            event == "call-connected" -> {
                connected = true
                stopRinging()
                enterCallAudioMode()
                updateCameraState()
                stateView.text = "おはなしできるよ"
                syncProximity()
            }
            event.startsWith("call-ended") || event == "call-missed" || event == "call-exhausted" -> finishCall()
            event.startsWith("call-error:") -> stateView.text = "つながりません"
        }
    }

    private fun finishCall() {
        if (finishedOnce) return
        finishedOnce = true
        ringingControls.visibility = View.GONE
        callControls.visibility = View.GONE
        stopRinging()
        leaveCallAudioMode()
        finish()
    }

    private fun hangupAndFinish() {
        MimamoriApp.sessionOf(this).engine.hangup()
        finishCall()
    }

    private fun startRinging() {
        if (BuildConfig.QUIET_TEST) return
        val audio = getSystemService(AudioManager::class.java) ?: return
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
        when (audio.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> {
                if (audio.getStreamVolume(AudioManager.STREAM_RING) == 0) return
                ringtone = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
                    audioAttributes = attributes
                    isLooping = true
                    play()
                }
            }
            AudioManager.RINGER_MODE_VIBRATE -> {
                @Suppress("DEPRECATION")
                vibrator = getSystemService(Vibrator::class.java)?.apply {
                    vibrate(VibrationEffect.createWaveform(longArrayOf(0, 450, 1_000), 0), attributes)
                }
            }
        }
    }

    private fun stopRinging() {
        runCatching { ringtone?.stop() }
        ringtone = null
        vibrator?.cancel()
        vibrator = null
        CallNotifications.clear(this)
    }

    private fun enterCallAudioMode() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        if (!audioStarted) {
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            audioStarted = true
        }
        CallAudioRoute.setSpeaker(audio, speakerRequested)
        updateSpeakerButton(speakerRequested)
        syncProximity()
    }

    private fun leaveCallAudioMode() {
        if (!audioStarted) return
        audioStarted = false
        getSystemService(AudioManager::class.java)?.let { audio ->
            CallAudioRoute.clear(audio)
            audio.mode = AudioManager.MODE_NORMAL
        }
        releaseProximityLock()
    }

    private fun toggleSpeaker() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        speakerRequested = !speakerRequested
        CallAudioRoute.setSpeaker(audio, speakerRequested)
        updateSpeakerButton(speakerRequested)
        callId?.let { MimamoriApp.sessionOf(this).engine.setCameraEnabled(it, speakerRequested) }
        syncProximity()
    }

    private fun updateSpeakerButton(enabled: Boolean) {
        speakerButton.isSelected = enabled
        speakerButton.text = if (enabled) "スピーカー オン" else "スピーカー オフ"
        ViewCompat.setStateDescription(speakerButton, if (enabled) "オン" else "オフ")
    }

    private fun updateCameraState() {
        val session = MimamoriApp.sessionOf(this)
        val isCurrent = callId != null && session.engine.currentCallId == callId
        val visible = !finishedOnce && isCurrent && (outgoing || answered)
        cameraStateView.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        cameraStateView.text = when (session.engine.cameraStatus) {
            CallCameraStatus.ON -> "カメラ オン"
            CallCameraStatus.STARTING -> "カメラを準備中"
            CallCameraStatus.OFF -> if (speakerRequested && !connected) "カメラを準備中" else "カメラ オフ"
            CallCameraStatus.UNAVAILABLE -> "カメラを利用できません"
        }
    }

    private fun syncProximity() {
        if (connected && !speakerButton.isSelected) acquireProximityLock() else releaseProximityLock()
    }

    private fun releaseProximityLock() {
        proximityWakeLock?.let { if (it.isHeld) it.release() }
        proximityWakeLock = null
    }

    private fun acquireProximityLock() {
        if (proximityWakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
        proximityWakeLock = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "mimamori:call").apply {
            if (!isHeld) acquire(60 * 60_000L)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (MimamoriApp.sessionOf(this).engine.currentCallId != callId) {
            setIntent(intent)
            recreate()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("speaker", speakerRequested)
        super.onSaveInstanceState(outState)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> true
        else -> super.onKeyDown(keyCode, event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 通話画面からは戻るボタンで抜けさせない
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        MimamoriApp.sessionOf(this).removeUiListener(uiListener)
        stopRinging()
        if (!finishedOnce) leaveCallAudioMode()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PEER_ID = "peer_id"
        const val EXTRA_OUTGOING = "outgoing"

        fun intent(ctx: Context, peerId: String, outgoing: Boolean) =
            android.content.Intent(ctx, CallActivity::class.java)
                .putExtra(EXTRA_PEER_ID, peerId)
                .putExtra(EXTRA_OUTGOING, outgoing)
    }
}
