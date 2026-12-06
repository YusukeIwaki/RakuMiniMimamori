package jp.example.mimamori

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import jp.example.mimamori.location.batteryPercent
import jp.example.mimamori.shared.Ui
import jp.example.mimamori.shared.Ui.bigButton
import jp.example.mimamori.shared.Ui.centeredLabel
import jp.example.mimamori.shared.Ui.spacer
import jp.example.mimamori.shared.Ui.status

/**
 * 見守り画面。出るのは保護者アプリで登録した親のボタンだけ (設計書 1章)。
 * 親ボタンは1秒長押しで発信し、ポケットの中での誤発信を防ぐ。
 * 子ども端末の上には見守りモードを抜ける操作がない。
 */
class KioskActivity : AppCompatActivity() {
    private lateinit var session: ChildSession
    private lateinit var statusView: TextView
    private lateinit var warningView: TextView
    private lateinit var locatingView: TextView
    private lateinit var messageView: TextView
    private lateinit var parentsColumn: LinearLayout
    private val handler = Handler(Looper.getMainLooper())

    private val uiListener: (String) -> Unit = { event -> handler.post { onSessionEvent(event) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive = true
        session = MimamoriApp.sessionOf(this)
        setContentView(Ui.scrollRoot(this) {
            centeredLabel("みまもりちゅう", 22f)
            statusView = status("")
            statusView.gravity = android.view.Gravity.CENTER
            warningView = centeredLabel("", 18f).apply { setTextColor(Color.rgb(0xb0, 0x00, 0x00)) }
            locatingView = centeredLabel("", 16f)
            messageView = centeredLabel("", 18f)
            spacer(8)
            parentsColumn = LinearLayout(this@KioskActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(parentsColumn)
        })
        rebuildParentButtons()
        session.addUiListener(uiListener)
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(powerSaveReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED))
    }

    override fun onStop() {
        runCatching { unregisterReceiver(powerSaveReceiver) }
        super.onStop()
    }

    override fun onDestroy() {
        alive = false
        session.removeUiListener(uiListener)
        super.onDestroy()
    }

    companion object {
        @Volatile var alive: Boolean = false
            private set
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // ロックタスクを外さない (設計書 9章)。Device Owner で許可済みのときだけ実際に固定される。
        val am = getSystemService(ActivityManager::class.java)
        if (session.mode() == Mode.KIOSK && am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
            runCatching { startLockTask() }
        }
        handler.post(statusTicker)
    }

    override fun onPause() {
        handler.removeCallbacks(statusTicker)
        super.onPause()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        // 何もしない (設計書 5章)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        // 音量キーで着信音を消させない
        KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> true
        else -> super.onKeyDown(keyCode, event)
    }

    private val statusTicker = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 30_000)
        }
    }

    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            PolicyManager.ensureBatterySaverSuppressed(context)
            refreshStatus()
        }
    }

    private fun rebuildParentButtons() {
        parentsColumn.removeAllViews()
        val parents = session.orderedParents()
        if (parents.isEmpty()) {
            parentsColumn.addView(TextView(this).apply {
                text = "おうちのひとがまだ登録されていません"
                textSize = 18f
            })
            return
        }
        with(Ui) {
            parents.forEach { parent ->
                val button: Button = parentsColumn.bigButton("${parent.name} に でんわ", "でんわボタン ${parent.name}") {
                    messageView.text = "${parent.name} を よんでいるよ…"
                }
                button.setOnClickListener(null)
                addLongPressCall(button, parent.id, parent.name)
            }
        }
    }

    /** 1秒長押しで発信。押し方を子どもにも分かるようメッセージで伝える。 */
    private fun addLongPressCall(button: Button, parentId: String, name: String) {
        var pressRunnable: Runnable? = null
        button.setOnTouchListener { _, event ->
            when (event.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    pressRunnable = Runnable {
                        messageView.text = "$name を よんでいるよ…"
                        session.callParent(parentId)
                    }
                    handler.postDelayed(pressRunnable!!, 1_000)
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    pressRunnable?.let { handler.removeCallbacks(it) }
                    pressRunnable = null
                }
            }
            false
        }
        button.setOnLongClickListener {
            // 長押し (500ms) 自体でも発信できるよう保険。タッチ側の1秒とも二重発信しないよう取り消す。
            pressRunnable?.let { handler.removeCallbacks(it) }
            pressRunnable = null
            messageView.text = "$name を よんでいるよ…"
            session.callParent(parentId)
            true
        }
    }

    private fun onSessionEvent(event: String) {
        // メンテナンスへ切り替わったら、この画面自身がロックタスクを止めてから案内画面を開く。
        // ロック中は別タスクの Activity 起動が弾かれるため、PolicyManager 側からの起動だけでは足りない。
        if (event == "mode:MAINTENANCE") {
            val am = getSystemService(ActivityManager::class.java)
            android.util.Log.i("MimamoriPolicy", "kiosk stopping lock task: before=${am.lockTaskModeState}")
            runCatching { stopLockTask() }
                .onFailure { android.util.Log.w("MimamoriPolicy", "stopLockTask failed: ${it.message}") }
            android.util.Log.i("MimamoriPolicy", "kiosk stopping lock task: after=${am.lockTaskModeState}")
            // 別タスクで開く。同じタスク (root が lockTaskMode=if_whitelisted) だと即座に再ロックされるため。
            startActivity(Intent(this, MaintenanceActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        when {
            event == "call-exhausted" -> messageView.text = "おうちのひとに しらせたよ"
            event.startsWith("call-ended") -> messageView.text = "おわったよ"
            event.startsWith("call-error:") -> messageView.text = "つながりません (${event.removePrefix("call-error:")})"
            event == "call-ended:ice-failed" -> messageView.text = "つながりません"
            event == "members-updated" || event == "config-updated" -> rebuildParentButtons()
            event == "locate-started" || event == "locate-stopped" -> refreshStatus()
            event == "heartbeat-ok" -> refreshStatus()
        }
    }

    private fun refreshStatus() {
        val battery = batteryPercent(this)
        val powerSave = getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false
        val connected = session.lastHeartbeatOkAt > 0 && System.currentTimeMillis() - session.lastHeartbeatOkAt < 20 * 60_000
        statusView.text = "でんち ${if (battery >= 0) battery else "?"}% ・ ${if (connected) "つながっているよ" else "つながっていません"}"
        warningView.text = if (powerSave) "せつでんモードになっています。充電してください" else ""
        locatingView.text = if (session.liveLocating && session.config.showLocationIndicator) "おうちのひとが いばしょを みているよ" else ""
        if (battery in 0..14) warningView.text = "でんちが少ないよ。充電してください"
    }
}
