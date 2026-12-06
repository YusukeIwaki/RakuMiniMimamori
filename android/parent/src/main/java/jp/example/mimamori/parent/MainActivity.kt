package jp.example.mimamori.parent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanIntentResult
import com.journeyapps.barcodescanner.ScanOptions
import jp.example.mimamori.parent.push.ParentWakeup
import jp.example.mimamori.shared.DeviceConfig
import jp.example.mimamori.shared.Ui
import jp.example.mimamori.shared.Ui.button
import jp.example.mimamori.shared.Ui.input
import jp.example.mimamori.shared.Ui.label
import jp.example.mimamori.shared.Ui.spacer
import jp.example.mimamori.shared.Ui.status
import jp.example.mimamori.shared.Ui.title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 保護者アプリのホーム。ログイン、ペアリング、端末状態、設定、遠隔操作をまとめる。 */
class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var session: ParentSession

    private val uiListener: (String) -> Unit = { event ->
        handler.post {
            when {
                event.startsWith("maintenance-result:") -> {
                    val (_, accepted, mode) = event.split(":")
                    toast(if (accepted == "true") "端末が $mode に切り替えました" else "端末が要求を拒否しました")
                    render()
                }
                event == "paired" || event == "family-synced" ||
                    event == "members-updated" || event == "config-pushed" -> render()
                // 端末状態の定期更新で再描画すると入力途中の文字が消えるため、編集中は描画を止める
                event == "device-state" -> if (currentFocus !is android.widget.EditText) render()
                event.startsWith("call-error:") -> toast("通話エラー: ${event.removePrefix("call-error:")}")
            }
        }
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result: ScanIntentResult ->
        val parsed = result.contents?.let { parsePairingQr(it) }
        if (parsed == null) {
            toast("QR を読み取れませんでした")
            return@registerForActivityResult
        }
        scope.launch {
            runBusy("ペアリング中…") {
                withContext(Dispatchers.Default) {
                    session.pair(parsed.code, parsed.fingerprint, parsed.deviceId)
                }
                toast("ペアリングできました")
            }
            render()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = ParentApp.sessionOf(this)
        requestPermissionsIfNeeded()
        jp.example.mimamori.parent.call.TelecomHelper.registerAccount(this)
        ParentWakeup.start(this)
        session.addUiListener(uiListener)
        if (session.isLoggedIn) {
            session.startPersistentSignaling()
            scope.launch { runCatching { withContext(Dispatchers.Default) { session.syncFamily() } } }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
        session.trusted.devices().firstOrNull()?.let { device ->
            scope.launch { runCatching { withContext(Dispatchers.Default) { session.refreshDeviceState(device.id) } } }
        }
    }

    override fun onDestroy() {
        session.removeUiListener(uiListener)
        super.onDestroy()
    }

    private fun render() {
        if (!session.isLoggedIn) renderLogin() else renderHome()
    }

    private fun renderLogin() {
        setContentView(Ui.scrollRoot(this) {
            title("みまもり保護者")
            label("サーバー: ${BuildConfig.SERVER_BASE}")
            val statusView = status()
            if (BuildConfig.LOCAL_DEV) {
                val nameInput = input("あなたの名前 (開発用ログイン)").apply { setText(session.myName()) }
                button("開発用ログイン") {
                    scope.launch {
                        statusView.text = "ログイン中…"
                        runCatching {
                            withContext(Dispatchers.Default) { session.devLogin(nameInput.text.toString().ifBlank { "おうちのひと" }) }
                        }.onSuccess {
                            ParentWakeup.start(this@MainActivity)
                            session.startPersistentSignaling()
                            render()
                        }.onFailure { statusView.text = "ログインできません: ${it.message}" }
                    }
                }
                spacer(8)
            }
            val tokenInput = input("Google ID トークン (本番用)")
            val googleName = input("あなたの名前").apply { setText(session.myName()) }
            button("Google ID トークンでログイン") {
                scope.launch {
                    statusView.text = "ログイン中…"
                    runCatching {
                        withContext(Dispatchers.Default) {
                            session.googleLogin(tokenInput.text.toString().trim(), googleName.text.toString())
                        }
                    }.onSuccess {
                        ParentWakeup.start(this@MainActivity)
                        render()
                    }.onFailure { statusView.text = "ログインできません: ${it.message}" }
                }
            }
            label("本番の Google サインイン画面は Credential Manager で実装し、取得した ID トークンをここへ渡します。ローカル検証では開発用ログインを使ってください。")
        })
    }

    private fun renderHome() {
        val devices = session.trusted.devices()
        val device = devices.firstOrNull()
        val state = session.deviceState
        val config = session.currentConfig()
        setContentView(Ui.scrollRoot(this) {
            title("みまもり保護者")
            label("${session.myName()} さん / family: ${session.familyId()?.take(8) ?: "未作成"}")
            val statusView = status()

            spacer(8)
            label("■ 子ども端末", 18f)
            if (device == null) {
                label("まだペアリングされていません。子ども端末の QR を読み取ってください。")
                button("QR をスキャンしてペアリング") {
                    scanLauncher.launch(ScanOptions().setPrompt("子ども端末の QR を映してください").setBeepEnabled(false))
                }
                val codeInput = input("ペアリングコード (手入力)")
                val fpInput = input("指紋の先頭 (端末画面と照合)")
                button("コードでペアリング") {
                    scope.launch {
                        runBusyIn(statusView, "ペアリング中…") {
                            withContext(Dispatchers.Default) {
                                session.pair(codeInput.text.toString().trim().uppercase(), fpInput.text.toString().trim(), null)
                            }
                        }
                        render()
                    }
                }
            } else {
                val lastSeen = state?.optLong("lastSeen") ?: 0
                val lastSeenText = if (lastSeen > 0) {
                    "${SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date(lastSeen))} (${(System.currentTimeMillis() - lastSeen) / 60_000}分前)"
                } else "まだ報告なし"
                label("端末: ${device.name}")
                label("電池 ${state?.optInt("battery", -1)?.takeIf { it >= 0 } ?: "?"}% / 省電力 ${if (state?.optBoolean("powerSave") == true) "ON" else "OFF"} / モード ${state?.optString("mode") ?: "不明"}")
                label("最終確認: $lastSeenText")
                button("${device.name} に電話") { session.callDevice(device.id) }
                button("現在地の地図を開く") {
                    startActivity(Intent(this@MainActivity, MapActivity::class.java).putExtra(MapActivity.EXTRA_DEVICE_ID, device.id))
                }
                button("状態を更新") {
                    scope.launch {
                        runBusyIn(statusView, "更新中…") {
                            withContext(Dispatchers.Default) { session.refreshDeviceState(device.id) }
                        }
                        render()
                    }
                }
            }

            spacer(8)
            label("■ 端末の設定", 18f)
            val autoToggle = button("自動応答: ${if (config.autoAnswerEnabled) "ON (${config.autoAnswerSeconds}秒)" else "OFF"}") {}
            val secondsInput = input("自動応答までの秒数").apply { setText(config.autoAnswerSeconds.toString()) }
            var autoAnswer = config.autoAnswerEnabled
            autoToggle.setOnClickListener {
                autoAnswer = !autoAnswer
                autoToggle.text = "自動応答: ${if (autoAnswer) "ON" else "OFF"}"
            }
            var showIndicator = config.showLocationIndicator
            val indicatorToggle = button("位置を見ている表示: ${if (showIndicator) "ON" else "OFF"}") {}
            indicatorToggle.setOnClickListener {
                showIndicator = !showIndicator
                indicatorToggle.text = "位置を見ている表示: ${if (showIndicator) "ON" else "OFF"}"
            }
            label("呼び出す順番 (タップで先頭へ):")
            val order = session.trusted.parents().sortedBy { it.callOrder }.toMutableList()
            val orderColumn = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(orderColumn)
            fun renderOrder() {
                orderColumn.removeAllViews()
                with(Ui) {
                    order.forEachIndexed { index, parent ->
                        val row: TextView = orderColumn.label("${index + 1}. ${parent.name}")
                        row.setOnClickListener {
                            order.remove(parent)
                            order.add(0, parent)
                            renderOrder()
                        }
                    }
                }
            }
            renderOrder()
            button("設定を端末へ送る") {
                val parents = order.mapIndexed { index, p -> DeviceConfig.ParentEntry(p.id, p.name, index) }
                val next = config.copy(
                    parents = parents,
                    autoAnswerEnabled = autoAnswer,
                    autoAnswerSeconds = secondsInput.text.toString().toIntOrNull()?.coerceIn(0, 120) ?: 10,
                    showLocationIndicator = showIndicator,
                )
                scope.launch {
                    runBusyIn(statusView, "送信中…") {
                        withContext(Dispatchers.Default) { session.pushConfig(next) }
                    }
                    render()
                }
            }

            spacer(8)
            label("■ 遠隔操作", 18f)
            val minutesInput = input("メンテナンスの長さ (分)").apply { setText(config.maintenanceMinutes.toString()) }
            button("メンテナンスモードにする") {
                val minutes = minutesInput.text.toString().toIntOrNull()?.coerceIn(1, 240) ?: 15
                scope.launch {
                    runBusyIn(statusView, "要求を送信中…") {
                        withContext(Dispatchers.Default) { session.requestMaintenance(start = true, minutes = minutes) }
                    }
                }
            }
            button("見守りに戻す") {
                scope.launch {
                    runBusyIn(statusView, "要求を送信中…") {
                        withContext(Dispatchers.Default) { session.requestMaintenance(start = false, minutes = 0) }
                    }
                }
            }

            spacer(8)
            label("■ 家族", 18f)
            button("招待コードを作る") {
                scope.launch {
                    val code = runCatching { withContext(Dispatchers.Default) { session.createInviteCode() } }
                    statusView.text = code.fold({ "招待コード: $it (24時間有効)" }, { "失敗: ${it.message}" })
                }
            }
            val inviteInput = input("招待コードで参加")
            button("招待で参加する") {
                scope.launch {
                    runBusyIn(statusView, "参加中…") {
                        withContext(Dispatchers.Default) { session.joinWithInvite(inviteInput.text.toString().trim().uppercase()) }
                    }
                    render()
                }
            }
            button("家族の鍵リストを更新") {
                scope.launch {
                    runBusyIn(statusView, "鍵リスト更新中…") {
                        withContext(Dispatchers.Default) { session.approveServerMembers() }
                    }
                    render()
                }
            }
            label("信頼済み: ${session.trusted.all().joinToString(", ") { "${it.name}(${it.kind})" }}")
        })
    }

    private suspend fun runBusyIn(statusView: TextView, label: String, block: suspend () -> Unit) {
        statusView.text = label
        runCatching { block() }
            .onSuccess { statusView.text = "完了しました" }
            .onFailure { statusView.text = "失敗: ${it.message}" }
    }

    private suspend fun runBusy(label: String, block: suspend () -> Unit) {
        runCatching { block() }.onFailure { toast("失敗: ${it.message}") }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun requestPermissionsIfNeeded() {
        val needed = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.POST_NOTIFICATIONS,
        ).filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
    }
}
