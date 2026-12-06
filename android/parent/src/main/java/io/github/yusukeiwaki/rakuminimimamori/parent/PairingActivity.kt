package io.github.yusukeiwaki.rakuminimimamori.parent

import android.os.Bundle
import android.text.InputType
import android.widget.TextView
import android.widget.Toast
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.button
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.input
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.label
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.status
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianInvite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class PairingActivity : AppCompatActivity() {
    private lateinit var session: ParentSession
    private lateinit var response: TextView
    private val recoveryDevice get() = intent.getStringExtra(RECOVERY_DEVICE)
    private val addingChild get() = intent.getBooleanExtra(ADD_CHILD, false)
    private val codeInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    private var busy = false

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        result.contents?.let(::readQr)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        session = ParentApp.sessionOf(this)
        if (!session.isLoggedIn || (addingChild && !session.canEnrollDevice)) {
            finish()
            return
        }
        val recovery = recoveryDevice
        val title = when {
            recovery != null -> "保護者の復帰"
            addingChild -> "子どもの追加"
            else -> "保護者の招待を読み取る"
        }
        val frame = ParentUi.screenWithBack(this, title) { finish() }
        val screen = ParentUi.scrollRoot(this) {
            label(when {
                recovery != null -> "子ども端末に復帰をリクエストし、承認後に表示される QR を読み取ります。"
                addingChild -> "子ども端末に表示したペアリング用の QR を読み取ります。"
                else -> "子ども端末に表示した追加招待用の QR を読み取ります。"
            })
            response = status()
            if (recovery != null) button("端末に復帰をリクエスト", R.style.ParentTonalButton) {
                if (!busy) lifecycleScope.launch {
                    busy = true
                    response.text = "確認中…"
                    try {
                        session.api.requestGuardianRecovery(recovery)
                        response.text = "子ども端末で復帰のリクエストを確認してください"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        response.text = "復帰をリクエストできません。子ども端末で処理中の招待を確認してください。"
                    } finally {
                        busy = false
                    }
                }
            }
            button("QR をスキャン") {
                if (!busy) scanner.launch(ScanOptions()
                    .setCaptureActivity(QrScannerActivity::class.java)
                    .setOrientationLocked(false)
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("子ども端末の QR を映してください")
                    .setBeepEnabled(false))
            }
            if (addingChild) {
                card("手入力でペアリング") {
                    val code = input("ペアリングコード (手入力)").apply { inputType = codeInputType }
                    val fingerprint = input("指紋の先頭 (端末画面と照合)").apply { inputType = codeInputType }
                    button("コードでペアリング", R.style.ParentTonalButton) {
                        complete("ペアリング中…", "ペアリングできました") {
                            session.pair(code.text.toString().trim().uppercase(), fingerprint.text.toString().trim(), null)
                        }
                    }
                }
            } else if (BuildConfig.LOCAL_DEV) {
                val invite = input("追加招待QRの内容 (開発用)").apply { inputType = codeInputType }
                button("開発用の招待読み取り", R.style.ParentTextButton) { readQr(invite.text.toString()) }
            }
        }
        frame.addView(screen, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(ParentUi.insetContent(frame))
    }

    private fun readQr(text: String) {
        if (addingChild) {
            val parsed = parsePairingQr(text) ?: run { response.text = "子ども端末の QR を読み取ってください"; return }
            complete("ペアリング中…", "ペアリングできました") {
                session.pair(parsed.code, parsed.fingerprint, parsed.deviceId)
            }
        } else {
            val invite = GuardianInvite.parse(text) ?: run { response.text = "追加招待用の QR を読み取ってください"; return }
            val recovery = recoveryDevice
            if (recovery != null && recovery != invite.deviceId) {
                response.text = "選んだ子ども端末の QR を読み取ってください"
                return
            }
            complete("QR を確認中…", if (recovery != null) "保護者として復帰しました" else "保護者に追加されました") {
                session.joinWithInvite(invite) {
                    val action = if (recovery != null) "復帰" else "保護者の追加"
                    response.text = "子ども端末で${action}を確認してください…\n照合用の指紋: ${session.identity.fingerprint().take(16)}"
                }
                io.github.yusukeiwaki.rakuminimimamori.parent.push.ParentWakeup.start(this@PairingActivity)
            }
        }
    }

    private fun complete(progress: String, success: String, operation: suspend () -> Unit) {
        if (busy) return
        busy = true
        response.text = progress
        lifecycleScope.launch {
            try {
                operation()
                Toast.makeText(this@PairingActivity, success, Toast.LENGTH_SHORT).show()
                finish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                response.text = "確認できませんでした: ${error.message.orEmpty()}"
            } finally {
                busy = false
            }
        }
    }

    companion object {
        const val ADD_CHILD = "add_child"
        const val RECOVERY_DEVICE = "recovery_device"
    }
}
