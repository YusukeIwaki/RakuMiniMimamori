package io.github.yusukeiwaki.rakuminimimamori.parent

import android.os.Bundle
import android.content.Intent
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.ScrollView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.button
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.status
import io.github.yusukeiwaki.rakuminimimamori.shared.RingerMode
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.google.android.material.R as MaterialR

class ChildDetailActivity : AppCompatActivity() {
    private lateinit var session: ParentSession
    private lateinit var deviceId: String
    private val pickAvatar = avatarPicker { session.changeAvatar(deviceId, it) }
    private lateinit var toolbar: MaterialToolbar
    private var childName = ""
    private lateinit var profileHost: LinearLayout
    private lateinit var detailsScroll: ScrollView
    private lateinit var guardianList: LinearLayout
    private var maintenanceStatus: TextView? = null
    private val listener: (String) -> Unit = { event ->
        val parts = event.split(":")
        if (parts.size == 4 && parts[0] == "maintenance-result" && parts[1] == deviceId) {
            runOnUiThread {
                maintenanceStatus?.text = when {
                    parts[2] != "true" -> "端末が要求を拒否しました"
                    parts[3] == "maintenance" -> "メンテナンスモードに切り替わりました"
                    else -> "みまもりに戻りました"
                }
            }
        }
        if (event == "family-synced" || event == "avatars-updated") runOnUiThread {
            if (!isDestroyed) updateChild()
        }
        if (event == "device-state") runOnUiThread {
            if (!isDestroyed) updateChild(refreshGuardians = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        session = ParentApp.sessionOf(this)
        deviceId = intent.getStringExtra(DEVICE_ID).orEmpty()
        val device = session.devices().firstOrNull { it.id == deviceId }
        if (device == null) {
            finish()
            return
        }
        val content = ParentUi.screenWithBack(this, "") { finish() }
        toolbar = content.findViewById(R.id.screen_toolbar)
        val screen = ParentUi.scrollRoot(this) {
            profileHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            addView(profileHost, LinearLayout.LayoutParams(-1, -2))
            button("テキストメッセージを送る", R.style.ParentTonalButton) {
                showGuardianMessageDialog(childName) { session.leaveMessage(deviceId, it) }
            }
            card("学校用ロック") {
                val response = status()
                button("学校用ロックにする", R.style.ParentTonalButton) { setSchoolLock(response, locked = true) }
                button("学校用ロックを解除する", R.style.ParentTonalButton) { setSchoolLock(response, locked = false) }
            }
            card("音量設定") {
                val response = status()
                button("マナーモードを解除", R.style.ParentTonalButton) { setRingerMode(response, RingerMode.NORMAL) }
                button("マナーモードにする", R.style.ParentTonalButton) { setRingerMode(response, RingerMode.VIBRATE) }
            }
            card("遠隔操作") {
                val response = status().also { maintenanceStatus = it }
                button("メンテナンスモードにする", R.style.ParentTonalButton) {
                    showMaintenanceDialog(this@ChildDetailActivity) { minutes ->
                        operation(response, "端末の切り替えを待っています…") {
                            session.requestMaintenance(deviceId, true, minutes)
                        }
                    }
                }
                button("みまもりに戻す", R.style.ParentTonalButton) {
                    operation(response, "端末の切り替えを待っています…") {
                        session.requestMaintenance(deviceId, false, 0)
                    }
                }
            }
            card("この子どもの保護者") {
                guardianList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                addView(guardianList, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) })
                val response = status()
                button("+ 保護者を追加", R.style.ParentTextButton) {
                    operation(response, "子ども端末で招待を受け、QR を読み取った相手を確認してください") {
                        session.requestGuardianInvite(deviceId)
                    }
                }
            }
            card("DANGER ZONE") {
                val response = status()
                button("子どもの管理を離れる", R.style.ParentTextButton) {
                    MaterialAlertDialogBuilder(this@ChildDetailActivity)
                        .setTitle("子どもの管理を離れますか？")
                        .setMessage("この子どもへの通話、位置確認、遠隔操作ができなくなります。最後の保護者が離れると、子ども端末はセットアップ画面に戻ります。")
                        .setNegativeButton("キャンセル", null)
                        .setPositiveButton("管理を離れる") { _, _ ->
                            operation(response, "管理を離れました") { session.leaveDevice(deviceId) }
                        }
                        .show()
                }.setTextColor(com.google.android.material.color.MaterialColors.getColor(this, MaterialR.attr.colorError))
            }
        }
        detailsScroll = screen
        screen.setOnScrollChangeListener { _, _, _, _, _ -> updateToolbarTitle() }
        profileHost.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateToolbarTitle() }
        content.addView(screen, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(ParentUi.insetContent(content))
        session.addUiListener(listener)
        updateChild()
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) lifecycleScope.launch {
            runCatching { session.refreshDeviceState(deviceId) }
        }
    }

    private fun updateChild(refreshGuardians: Boolean = true) {
        val child = session.devices().firstOrNull { it.id == deviceId }
        if (child == null) {
            finish()
            return
        }
        profileHost.removeAllViews()
        childName = child.name
        profileHost.childCard(child, session.deviceStatus(child.id), session.avatarFor(child.id),
            openMap = {
                startActivity(Intent(this, MapActivity::class.java).putExtra(MapActivity.EXTRA_DEVICE_ID, child.id))
            },
            call = { session.callDevice(child.id) },
            editAvatar = { pickAvatar.launch(arrayOf("image/*")) },
            editName = { editChildName(child.name) },
        )
        updateToolbarTitle()
        if (!refreshGuardians) return
        guardianList.showGuardians(session.guardians(deviceId), session::avatarFor)
        lifecycleScope.launch {
            try {
                session.refreshConfig(deviceId)
                guardianList.showGuardians(session.guardians(deviceId), session::avatarFor)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Last known contacts stay visible until the next successful refresh.
            }
        }
    }

    private fun editChildName(name: String) {
        editDisplayName("子どもの名前を変更", name) { session.renameChild(deviceId, it) }
    }

    private fun updateToolbarTitle() {
        val title = if (profileHost.height > 0 && detailsScroll.scrollY >= profileHost.bottom) childName else ""
        if (toolbar.title != title) toolbar.title = title
    }

    private fun setRingerMode(response: TextView, mode: RingerMode) {
        operation(response, "要求を送信しました") {
            val current = session.refreshConfig(deviceId)
            val saved = session.pushConfig(deviceId, current.copy(ringerMode = mode))
            response.text = session.awaitRingerMode(deviceId, saved.version, mode)
        }
    }

    private fun setSchoolLock(response: TextView, locked: Boolean) {
        operation(response, "要求を送信しました") {
            response.text = session.setSchoolLock(deviceId, locked)
        }
    }

    private fun operation(message: TextView, success: String, block: suspend () -> Unit) {
        if (message.text.toString() == "送信中…") return
        message.text = "送信中…"
        lifecycleScope.launch {
            try {
                block()
                if (message.text.toString() == "送信中…") message.text = success
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                message.text = error.message ?: "操作に失敗しました"
            }
        }
    }

    override fun onDestroy() {
        if (::session.isInitialized) session.removeUiListener(listener)
        super.onDestroy()
    }

    companion object { const val DEVICE_ID = "device_id" }
}
