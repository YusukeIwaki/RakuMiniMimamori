package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.button
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.label
import io.github.yusukeiwaki.rakuminimimamori.shared.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.google.android.material.R as MaterialR
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class GuardianProfileActivity : AppCompatActivity() {
    private val session by lazy { ParentApp.sessionOf(this) }
    private var deleting = false
    private var devices = listOf<Pair<String, String>>()
    private var deviceListFailed = false
    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val uri = runCatching { Uri.parse(result.contents ?: return@registerForActivityResult) }.getOrNull()
        val code = uri?.takeIf { it.scheme == "mimamori" && it.authority == "guardian-device" }?.getQueryParameter("code")
        val key = uri?.takeIf { code != null }?.getQueryParameter("encPub")
        if (code == null || key == null) {
            Toast.makeText(this, "保護者端末の追加用 QR を読み取ってください", Toast.LENGTH_LONG).show()
        } else {
            MaterialAlertDialogBuilder(this)
                .setTitle("この端末を追加しますか？")
                .setMessage("このGoogleアカウントに端末を追加し、見守りと通話を許可します。")
                .setNegativeButton("キャンセル", null)
                .setPositiveButton("追加する") { _, _ ->
                    lifecycleScope.launch {
                        try {
                            session.approveInstallationLink(code, key, uri?.getQueryParameter("installationId"),
                                uri?.getQueryParameter("signPub"), uri?.getQueryParameter("label"))
                            Toast.makeText(this@GuardianProfileActivity, "追加先の端末で完了を確認してください", Toast.LENGTH_LONG).show()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            Toast.makeText(this@GuardianProfileActivity, "端末を追加できませんでした", Toast.LENGTH_LONG).show()
                        }
                    }
                }.show()
        }
    }
    private val pickAvatar = avatarPicker { photo -> session.myId?.let { session.changeAvatar(it, photo) } }
    private val listener: (String) -> Unit = { event ->
        if (event == "family-synced" || event == "avatars-updated") runOnUiThread {
            if (!isDestroyed) render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        render()
    }

    override fun onStart() {
        super.onStart()
        session.addUiListener(listener)
        render()
    }

    override fun onResume() {
        super.onResume()
        refreshDevices()
    }

    override fun onStop() {
        session.removeUiListener(listener)
        super.onStop()
    }

    private fun render() {
        val id = session.myId ?: run { finish(); return }
        val name = session.myName()
        val root = ParentUi.screenWithBack(this, "保護者プロフィール編集") { finish() }
        val content = ParentUi.scrollRoot(this) {
            profileCard(name, session.avatarFor(id), "保護者のアイコンを変更",
                onIcon = { pickAvatar.launch(arrayOf("image/*")) },
                onName = { editDisplayName("保護者の名前を変更", name, save = session::renameSelf) },
            )
            card("保護者端末") {
                val currentId = session.installationId
                val hasAnotherDevice = devices.any { (deviceId, _) -> deviceId != currentId }
                devices.forEach { (deviceId, label) ->
                    val isCurrentDevice = deviceId == currentId
                    val here = if (isCurrentDevice) "（この端末）" else ""
                    button("$label$here を解除", R.style.ParentTextButton) { confirmUnlink(deviceId, label) }
                        .isEnabled = !isCurrentDevice || (hasAnotherDevice && !deviceListFailed)
                    if (isCurrentDevice && !hasAnotherDevice && !deviceListFailed) {
                        label("最後の1台のため、この端末のリンクは解除できません。")
                    }
                }
                if (deviceListFailed) button("端末一覧を再読み込み", R.style.ParentTextButton, ::refreshDevices)
                if (devices.isEmpty() && !deviceListFailed) label("端末一覧を確認しています")
                button("端末を追加", R.style.ParentTonalButton) {
                    scanner.launch(ScanOptions().setCaptureActivity(QrScannerActivity::class.java)
                        .setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("追加用の QR を映してください")
                        .setBeepEnabled(false))
                }
            }
            if (session.canDeleteAccount()) card("DANGER ZONE") {
                button("アカウントを削除", R.style.ParentTextButton, ::confirmAccountDeletion).apply {
                    setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorError))
                    isEnabled = !deleting
                }
            }
        }
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(ParentUi.insetContent(root))
    }

    private fun refreshDevices() {
        lifecycleScope.launch {
            try {
                session.refreshDeviceSession()
                if (!session.isLoggedIn) return@launch
                val rows = session.api.guardianDevices()
                devices = (0 until rows.length()).map { index ->
                    rows.getJSONObject(index).let { it.getString("id") to it.getString("label") }
                }
                deviceListFailed = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                deviceListFailed = true
            }
            if (!isDestroyed) render()
        }
    }

    private fun confirmUnlink(deviceId: String, label: String) {
        val isCurrentDevice = deviceId == session.installationId
        val title = if (isCurrentDevice) "この端末を解除しますか？" else "$label を解除しますか？"
        val message = if (isCurrentDevice) {
            "この端末を解除すると、すぐにログアウトします。"
        } else {
            "解除した端末は、解除通知を受け取ったときか、次にサーバーへ接続したときにログアウトします。"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("キャンセル", null)
            .setPositiveButton(if (isCurrentDevice) "解除してログアウト" else "解除する") { _, _ ->
                lifecycleScope.launch {
                    try {
                        session.removeInstallation(deviceId)
                        if (!isCurrentDevice) refreshDevices()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        val lastDevice = error is ApiException && error.status == 409 &&
                            error.message?.contains("\"last_guardian_device\"") == true
                        if (lastDevice) refreshDevices()
                        val message = if (lastDevice) "最後の1台のため、この端末のリンクは解除できません。"
                            else "端末を解除できませんでした"
                        Toast.makeText(this@GuardianProfileActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }.show()
    }
    private fun confirmAccountDeletion() {
        if (deleting) return
        MaterialAlertDialogBuilder(this)
            .setTitle("アカウントを削除しますか？")
            .setMessage("保護者アカウントとプロフィールを削除します。この操作は取り消せません。")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("アカウントを削除") { _, _ ->
                deleting = true
                render()
                lifecycleScope.launch {
                    try {
                        session.deleteAccount()
                        startActivity(Intent(this@GuardianProfileActivity, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                        finish()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        deleting = false
                        render()
                        val message = if (error is ApiException && error.status == 409)
                            "管理中の子どもがいるため削除できません" else "アカウントを削除できませんでした"
                        Toast.makeText(this@GuardianProfileActivity, message, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .show()
    }

}
