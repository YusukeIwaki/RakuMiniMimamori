package io.github.yusukeiwaki.rakuminimimamori.parent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import androidx.appcompat.widget.PopupMenu
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import io.github.yusukeiwaki.rakuminimimamori.parent.push.ParentWakeup
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.button
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.input
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.label
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.status
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.title
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel

/** ログインと子どもごとのホームカードを表示する。 */
class MainActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var session: ParentSession
    private var home: ScrollView? = null
    private var googleLoginInProgress = false
    private var sessionChecked = false

    private val uiListener: (String) -> Unit = { event ->
        handler.post {
            when {
                event == "paired" || event == "family-synced" ||
                    event == "members-updated" || event == "avatars-updated" || event == "config-pushed" -> render()
                // 端末状態の定期更新で再描画すると入力途中の文字が消えるため、編集中は描画を止める
                event == "device-state" -> if (currentFocus !is android.widget.EditText) render()
                event.startsWith("call-error:") -> toast("通話エラー: ${event.removePrefix("call-error:")}")
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        session = ParentApp.sessionOf(this)
        requestPermissionsIfNeeded()
        io.github.yusukeiwaki.rakuminimimamori.parent.call.TelecomHelper.registerAccount(this)
        session.addUiListener(uiListener)
        render()
    }

    override fun onResume() {
        super.onResume()
        val current = ParentApp.sessionOf(this)
        if (current !== session) {
            session.removeUiListener(uiListener)
            session = current
            session.addUiListener(uiListener)
            sessionChecked = false
        }
        if (!googleLoginInProgress) render()
        if (!googleLoginInProgress && session.isLoggedIn) checkSession()
    }

    private fun checkSession() {
        scope.launch {
            val checked = session
            runCatching { checked.refreshDeviceSession() }.onSuccess {
                if (checked !== ParentApp.sessionOf(this@MainActivity) || !checked.isLoggedIn) return@onSuccess
                sessionChecked = true
                if (checked.familyId() != null) runCatching { checked.syncFamily() }
                if (!checked.installationPending) {
                    ParentWakeup.start(this@MainActivity)
                    checked.startPersistentSignaling()
                    checked.devices().forEach { device ->
                        launch { runCatching { checked.refreshDeviceState(device.id) } }
                    }
                }
                render()
            }.onFailure {
                if (it is CancellationException) throw it
                if (!sessionChecked && checked === session) renderSessionCheck(failed = true)
            }
        }
    }

    override fun onDestroy() {
        session.removeUiListener(uiListener)
        scope.cancel()
        super.onDestroy()
    }

    private fun render() {
        val recovery = session.recoveryDevices
        when {
            !session.isLoggedIn -> renderLogin()
            !sessionChecked -> renderSessionCheck()
            session.installationPending -> renderDeviceSetup(recovery.orEmpty())
            recovery != null -> renderRecovery(recovery)
            else -> renderHome()
        }
    }

    private fun renderSessionCheck(failed: Boolean = false) {
        setContentView(ParentUi.insetContent(ParentUi.scrollRoot(this) {
            title("みまもり保護者")
            if (failed) {
                label("端末の登録を確認できませんでした。通信状況を確認してください。")
                button("再試行") {
                    renderSessionCheck()
                    checkSession()
                }
            } else label("端末の登録を確認しています…")
        }))
    }

    private fun renderDeviceSetup(devices: Map<String, String>) {
        setContentView(ParentUi.insetContent(ParentUi.scrollRoot(this) {
            title("この保護者端末を追加")
            label("登録済みの保護者端末で「保護者プロフィール編集」を開いて承認してください。")
            button("追加用の QR を表示") {
                startActivity(Intent(this@MainActivity, GuardianDeviceLinkActivity::class.java))
            }
            if (devices.isNotEmpty()) {
                card("登録済みの端末が使えない場合") {
                    label("子ども端末で復帰を承認すると、このアカウントの以前の保護者端末は解除されます。")
                    devices.forEach { (id, name) ->
                        button("$name で復帰を承認", R.style.ParentTextButton) {
                            startActivity(Intent(this@MainActivity, PairingActivity::class.java)
                                .putExtra(PairingActivity.RECOVERY_DEVICE, id))
                        }
                    }
                }
            }
        }))
    }

    private fun renderRecovery(devices: Map<String, String>) {
        setContentView(ParentUi.insetContent(ParentUi.scrollRoot(this) {
            title("保護者の復帰")
            label("子ども端末で復帰を承認してください。すでに登録した子どもとのペアリングを引き継げます。")
            devices.forEach { (id, name) ->
                button(name) {
                    startActivity(Intent(this@MainActivity, PairingActivity::class.java)
                        .putExtra(PairingActivity.RECOVERY_DEVICE, id))
                }
            }
        }))
    }

    private fun renderLogin() {
        val screen = ParentUi.scrollRoot(this) {
            title("みまもり保護者")
            val statusView = status()
            card("ログイン", highlighted = true) {
                if (BuildConfig.LOCAL_DEV) {
                    label("サーバー: ${BuildConfig.SERVER_BASE}")
                    val nameInput = input("あなたの名前 (開発用ログイン)").apply { setText(session.myName()) }
                    button("開発用ログイン") {
                        scope.launch {
                            statusView.text = "ログイン中…"
                            runCatching {
                                withContext(Dispatchers.Default) { session.devLogin(nameInput.text.toString().ifBlank { "おうちのひと" }) }
                            }.onSuccess {
                                sessionChecked = true
                                ParentWakeup.start(this@MainActivity)
                                session.startPersistentSignaling()
                                render()
                            }.onFailure { statusView.text = "ログインできません: ${it.message}" }
                        }
                    }
                } else {
                    val clientId = BuildConfig.GOOGLE_WEB_CLIENT_ID
                    button("Google でログイン", R.style.ParentGoogleSignInButton) {
                        if (googleLoginInProgress) return@button
                        googleLoginInProgress = true
                        scope.launch {
                            statusView.text = "ログイン中…"
                            try {
                                val token = requestGoogleIdToken(clientId)
                                withContext(Dispatchers.Default) { session.googleLogin(token, null) }
                                sessionChecked = true
                                ParentWakeup.start(this@MainActivity)
                                session.startPersistentSignaling()
                                render()
                            } catch (_: GetCredentialCancellationException) {
                                statusView.text = ""
                            } catch (_: NoCredentialException) {
                                statusView.text = "Google アカウントを選択できませんでした。端末の Google アカウントと Play 開発者サービスを確認してください。"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                statusView.text = "Google でログインできませんでした。通信状況を確認して、もう一度お試しください。"
                            } finally {
                                googleLoginInProgress = false
                            }
                        }
                    }.isEnabled = clientId.isNotBlank()
                    if (clientId.isBlank()) {
                        statusView.text = "このビルドでは Google ログインが設定されていません。"
                    }
                    button("登録済みの端末から追加", R.style.ParentTextButton) {
                        startActivity(Intent(this@MainActivity, GuardianDeviceLinkActivity::class.java))
                    }
                }
            }
        }
        setContentView(ParentUi.insetContent(screen))
    }

    private suspend fun requestGoogleIdToken(clientId: String): String {
        val request = GetCredentialRequest.Builder()
            .addCredentialOption(GetSignInWithGoogleOption.Builder(clientId).build())
            .build()
        val credential = CredentialManager.create(this).getCredential(this, request).credential
        check(
            credential is CustomCredential &&
            credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
        ) { "Unexpected Google credential type" }
        return GoogleIdTokenCredential.createFrom(credential.data).idToken
    }

    private fun renderHome() {
        val scrollY = home?.scrollY ?: 0
        val screen = ParentUi.scrollRoot(this) {
            val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            with(header) {
                title("みまもり保護者").layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                val menu = button("⋮", R.style.ParentTextButton) {}
                menu.contentDescription = "その他の操作"
                menu.textSize = 26f
                menu.setPadding(0, 0, 0, 0)
                menu.layoutParams = LinearLayout.LayoutParams(dp(context, 48), dp(context, 48))
                menu.setOnClickListener {
                    PopupMenu(this@MainActivity, menu, Gravity.END).apply {
                        if (session.canEnrollDevice) this.menu.add(0, MENU_ADD_CHILD, 0, "子どもの追加")
                        this.menu.add(0, MENU_GUARDIAN_INVITE, 1, "保護者の招待を読み取る")
                        this.menu.add(0, MENU_EDIT_PROFILE, 2, "保護者プロフィール編集")
                        setOnMenuItemClickListener { item ->
                            if (item.itemId == MENU_EDIT_PROFILE) {
                                startActivity(Intent(this@MainActivity, GuardianProfileActivity::class.java))
                            } else {
                                startActivity(Intent(this@MainActivity, PairingActivity::class.java)
                                    .putExtra(PairingActivity.ADD_CHILD, item.itemId == MENU_ADD_CHILD))
                            }
                            true
                        }
                    }.show()
                }
            }
            addView(header, LinearLayout.LayoutParams(-1, -2))
            val children = session.devices()
            if (children.isEmpty()) label("管理している子ども端末はありません")
            children.forEach { child ->
                childCard(child, session.deviceStatus(child.id), session.avatarFor(child.id), openDetails = {
                    startActivity(Intent(this@MainActivity, ChildDetailActivity::class.java)
                        .putExtra(ChildDetailActivity.DEVICE_ID, child.id))
                }, openMap = {
                    startActivity(Intent(this@MainActivity, MapActivity::class.java).putExtra(MapActivity.EXTRA_DEVICE_ID, child.id))
                }, call = { session.callDevice(child.id) })
            }
        }
        home = screen
        setContentView(ParentUi.insetContent(screen))
        if (scrollY > 0) screen.post { screen.scrollTo(0, scrollY) }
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

    private companion object {
        const val MENU_ADD_CHILD = 1
        const val MENU_GUARDIAN_INVITE = 2
        const val MENU_EDIT_PROFILE = 3
    }
}
