package jp.example.mimamori.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import jp.example.mimamori.CallNotifications
import jp.example.mimamori.MimamoriApp
import jp.example.mimamori.shared.Ui
import jp.example.mimamori.shared.Ui.bigButton
import jp.example.mimamori.shared.Ui.centeredLabel

/**
 * 子ども端末の通話画面。相手の名前、通話時間、「きる」と「スピーカー」の2ボタンだけ。
 * 着信中は「でる」も出す (設計書 6章)。着信音は最大音量で鳴らす。
 */
class CallActivity : AppCompatActivity() {
    private lateinit var stateView: TextView
    private lateinit var timerView: TextView
    private var ringtone: Ringtone? = null
    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var peerId: String = ""
    private var outgoing: Boolean = false
    private var connected = false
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
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        val session = MimamoriApp.sessionOf(this)
        outgoing = intent.getBooleanExtra(EXTRA_OUTGOING, false)
        peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: session.engine.incomingFromId ?: ""
        val peerName = session.trusted.get(peerId)?.name ?: "おうちのひと"

        setContentView(Ui.scrollRoot(this) {
            centeredLabel(peerName, 30f)
            stateView = centeredLabel(if (outgoing) "よんでいるよ…" else "でんわだよ！", 20f)
            timerView = centeredLabel("", 22f)
            if (!outgoing) {
                bigButton("でる", "でるボタン") { answer() }
            }
            bigButton("スピーカー", "スピーカーボタン") { toggleSpeaker() }
            bigButton("きる", "きるボタン") { hangupAndFinish() }
        })

        session.addUiListener(uiListener)
        if (!outgoing) {
            startRinging()
            // 自動応答 (保護者アプリで設定): 指定秒数後に応答してスピーカーへ
            val config = session.config
            if (config.autoAnswerEnabled) {
                handler.postDelayed({
                    if (!connected && !finishedOnce) {
                        setSpeaker(true)
                        answer()
                    }
                }, config.autoAnswerSeconds * 1_000L)
            }
            // ICE が15秒で成立しなければ打ち切り。応答前は30秒でサーバーが missed にする。
            handler.postDelayed({
                if (!connected && !finishedOnce) {
                    stateView.text = "つながりません"
                }
            }, 15_000)
        }
        handler.post(tick)
    }

    private fun answer() {
        stopRinging()
        enterCallAudioMode()
        stateView.text = "つなげているよ…"
        MimamoriApp.sessionOf(this).answerCall()
        CallNotifications.clear(this)
    }

    private fun onSessionEvent(event: String) {
        when {
            event == "call-connected" -> {
                connected = true
                stopRinging()
                enterCallAudioMode()
                stateView.text = "おはなしできるよ"
                acquireProximityLock()
            }
            event.startsWith("call-ended") || event == "call-missed" ->
                finishCall("おわったよ")
            event == "call-exhausted" -> finishCall("おうちのひとに しらせたよ")
            event.startsWith("call-error:") -> stateView.text = "つながりません"
        }
    }

    private fun finishCall(message: String) {
        if (finishedOnce) return
        finishedOnce = true
        stopRinging()
        leaveCallAudioMode()
        stateView.text = message
        handler.postDelayed({ finish() }, 1_200)
    }

    private fun hangupAndFinish() {
        MimamoriApp.sessionOf(this).engine.hangup()
        finishCall("おわったよ")
    }

    private fun startRinging() {
        val audio = getSystemService(AudioManager::class.java)
        runCatching {
            audio?.setStreamVolume(AudioManager.STREAM_RING, audio.getStreamMaxVolume(AudioManager.STREAM_RING), 0)
        }
        ringtone = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))?.apply {
            audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
            if (Build.VERSION.SDK_INT >= 28) isLooping = true
            play()
        }
    }

    private fun stopRinging() {
        runCatching { ringtone?.stop() }
        ringtone = null
        CallNotifications.clear(this)
    }

    private fun enterCallAudioMode() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    private fun leaveCallAudioMode() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        audio.mode = AudioManager.MODE_NORMAL
        @Suppress("DEPRECATION")
        audio.isSpeakerphoneOn = false
        proximityWakeLock?.let { if (it.isHeld) it.release() }
        proximityWakeLock = null
    }

    private fun toggleSpeaker() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        @Suppress("DEPRECATION")
        setSpeaker(!audio.isSpeakerphoneOn)
    }

    private fun setSpeaker(on: Boolean) {
        val audio = getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 31) {
            val target = audio.availableCommunicationDevices.firstOrNull {
                it.type == if (on) android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (target != null) audio.setCommunicationDevice(target)
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = on
        }
    }

    private fun acquireProximityLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (!pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) return
        proximityWakeLock = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "mimamori:call").apply {
            if (!isHeld) acquire(60 * 60_000L)
        }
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
        handler.removeCallbacks(tick)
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
