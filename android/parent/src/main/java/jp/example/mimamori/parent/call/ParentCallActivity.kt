package jp.example.mimamori.parent.call

import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import jp.example.mimamori.parent.ParentApp
import jp.example.mimamori.shared.Ui
import jp.example.mimamori.shared.Ui.button
import jp.example.mimamori.shared.Ui.centeredLabel

/** 保護者側の通話画面。着信時は応答/拒否、通話中は時間表示とスピーカー/ミュート/切断。 */
class ParentCallActivity : AppCompatActivity() {
    private lateinit var stateView: TextView
    private lateinit var timerView: TextView
    private var outgoing = false
    private var finishedOnce = false
    private var muted = false
    private val handler = Handler(Looper.getMainLooper())

    private val uiListener: (String) -> Unit = { event -> handler.post { onSessionEvent(event) } }

    private val tick = object : Runnable {
        override fun run() {
            val started = ParentApp.sessionOf(this@ParentCallActivity).engine.connectedAtMs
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
        val session = ParentApp.sessionOf(this)
        outgoing = intent.getBooleanExtra(EXTRA_OUTGOING, false)
        val peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: session.engine.incomingFromId ?: session.engine.peerId ?: ""
        val peerName = session.trusted.get(peerId)?.name ?: "子ども端末"

        setContentView(Ui.scrollRoot(this) {
            centeredLabel(peerName, 26f)
            stateView = centeredLabel(if (outgoing) "呼び出し中…" else "着信中", 18f)
            timerView = centeredLabel("", 20f)
            if (!outgoing) {
                button("応答") {
                    stateView.text = "接続中…"
                    enterCallAudioMode()
                    session.answerCall()
                }
                button("拒否") {
                    session.engine.rejectIncoming()
                    finish()
                }
            }
            button("スピーカー切替") { toggleSpeaker() }
            button("ミュート切替") {
                muted = !muted
                session.engine.setMicEnabled(!muted)
                stateView.text = if (muted) "ミュート中" else "通話中"
            }
            button("電話を切る") {
                session.engine.hangup()
                finish()
            }
        })
        session.addUiListener(uiListener)
        if (outgoing) {
            // 端末が応答しない場合の表示 (最終確認つき) は MainActivity の状態表示でも確認できる
            handler.postDelayed({
                if (!finishedOnce && session.engine.connectedAtMs == 0L) {
                    val state = session.deviceState
                    val lastSeen = state?.optLong("lastSeen") ?: 0
                    val ago = if (lastSeen > 0) "${(System.currentTimeMillis() - lastSeen) / 60_000}分前" else "不明"
                    val battery = state?.optInt("battery", -1) ?: -1
                    stateView.text = "端末が応答しません (最終確認: $ago、電池 ${if (battery >= 0) battery else "?"}%)"
                }
            }, 15_000)
        }
        handler.post(tick)
    }

    private fun onSessionEvent(event: String) {
        when {
            event == "call-connected" -> {
                enterCallAudioMode()
                stateView.text = "通話中"
            }
            event.startsWith("call-ended") -> finishCall("通話が終了しました")
            event == "call-missed" -> finishCall("応答がありませんでした")
            event.startsWith("call-error:") -> stateView.text = "接続できません (${event.removePrefix("call-error:")})"
        }
    }

    private fun finishCall(message: String) {
        if (finishedOnce) return
        finishedOnce = true
        leaveCallAudioMode()
        stateView.text = message
        handler.postDelayed({ finish() }, 1_200)
    }

    private fun enterCallAudioMode() {
        getSystemService(AudioManager::class.java)?.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    private fun leaveCallAudioMode() {
        getSystemService(AudioManager::class.java)?.let {
            it.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= 31) it.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            it.isSpeakerphoneOn = false
        }
    }

    private fun toggleSpeaker() {
        val audio = getSystemService(AudioManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 31) {
            val current = audio.communicationDevice?.type
            val wantSpeaker = current != android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            val target = audio.availableCommunicationDevices.firstOrNull {
                it.type == if (wantSpeaker) android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else android.media.AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            if (target != null) audio.setCommunicationDevice(target)
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = !audio.isSpeakerphoneOn
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        ParentApp.sessionOf(this).removeUiListener(uiListener)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PEER_ID = "peer_id"
        const val EXTRA_OUTGOING = "outgoing"
    }
}
