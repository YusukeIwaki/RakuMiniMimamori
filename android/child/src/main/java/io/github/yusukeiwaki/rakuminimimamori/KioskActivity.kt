package io.github.yusukeiwaki.rakuminimimamori

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import io.github.yusukeiwaki.rakuminimimamori.ChildUi.centered
import io.github.yusukeiwaki.rakuminimimamori.location.batteryPercent
import io.github.yusukeiwaki.rakuminimimamori.shared.MemberKeys
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.spacer

/**
 * 見守り画面。時計・電池残量と、登録した保護者のボタンを表示する。
 * 保護者ボタンは長押しで発信し、ポケットの中での誤発信を防ぐ。
 * 子ども端末の上には見守りモードを抜ける操作がない。
 */
class KioskActivity : AppCompatActivity() {
    private lateinit var session: ChildSession
    private lateinit var header: KioskHeader
    private lateinit var warningView: TextView
    private lateinit var locatingView: TextView
    private lateinit var messageView: TextView
    private lateinit var contacts: GuardianContacts
    private lateinit var readMessageButton: MaterialButton
    private var inviteSheet: GuardianInviteSheet? = null
    private var displayedInvite: Pair<String, GuardianInviteStage>? = null
    private var inviteInteractive = false
    private var openingInvite = false
    private var inviteBusy = false
    private var invitePolling: Job? = null
    private val handler = Handler(Looper.getMainLooper())

    private val uiListener: (String) -> Unit = { event -> handler.post { if (!isDestroyed) onSessionEvent(event) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        alive = true
        session = MimamoriApp.sessionOf(this)
        setContentView(ChildUi.screen(this, ChildUi.homeBackground) {
            spacer(16)
            header = KioskHeader(context)
            addView(header, LinearLayout.LayoutParams(-1, -2))
            spacer(16)
            warningView = centered("", 15f, 0xFFFFB5A9.toInt())
            locatingView = centered("", 15f, ChildUi.homeSecondary)
            spacer(16)
            contacts = GuardianContacts(context)
            addView(contacts, LinearLayout.LayoutParams(-1, -2))
            readMessageButton = inviteButton("メッセージを読む")
            spacer(12)
            messageView = centered("", 16f, ChildUi.homeText).apply {
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
        })
        session.addUiListener(uiListener)
        rebuildParentButtons()
    }

    override fun onStart() {
        super.onStart()
        registerReceiver(statusReceiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED).apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
        })
    }

    override fun onStop() {
        unregisterReceiver(statusReceiver)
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
        if (!session.isPaired) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }
        refreshStatus()
        // ロックタスクを外さない (設計書 9章)。Device Owner で許可済みのときだけ実際に固定される。
        val am = getSystemService(ActivityManager::class.java)
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm.isDeviceOwnerApp(packageName) && dpm.isLockTaskPermitted(packageName) && session.mode() == Mode.KIOSK &&
            am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
            runCatching { startLockTask() }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (!session.isPaired) return
        inviteInteractive = true
        openingInvite = false
        showGuardianInvite()
        runInvitePolling()
        lifecycleScope.launch { runCatching { session.guardianInbox.refresh() } }
    }

    private fun runInvitePolling() {
        if (!inviteInteractive || openingInvite || invitePolling?.isActive == true) return
        invitePolling = lifecycleScope.launch { session.pollGuardianInvite(::showGuardianInvite) }
    }

    private fun showGuardianInvite() {
        if (!inviteInteractive || session.mode() != Mode.KIOSK) return
        val invite = session.guardianInvite
        val stage = session.inviteStage(invite)
        if (invite == null || stage == GuardianInviteStage.NONE) {
            dismissInviteSheet()
            return
        }
        val id = invite.getString("id")
        if (stage == GuardianInviteStage.QR || stage == GuardianInviteStage.REVIEW) {
            dismissInviteSheet()
            if (!openingInvite) {
                openingInvite = true
                startActivity(Intent(this, GuardianInviteActivity::class.java).putExtra(GuardianInviteActivity.INVITE_ID, id))
            }
            return
        }
        if (displayedInvite == id to stage) return
        dismissInviteSheet()
        displayedInvite = id to stage
        inviteSheet = GuardianInviteSheet(this, invite.optString("requesterName"),
            recovery = stage == GuardianInviteStage.UNAVAILABLE,
            reinstall = invite.optBoolean("isRecovery"),
            onAccept = { respondToInvite { session.issueGuardianInvite(id) } },
            onDecline = { respondToInvite { session.cancelGuardianInvite(id) } },
        ).apply {
            setBusy(inviteBusy)
            show()
        }
    }

    private fun respondToInvite(operation: suspend () -> Unit) {
        if (inviteBusy) return
        inviteBusy = true
        inviteSheet?.setBusy(true)
        lifecycleScope.launch {
            try {
                operation()
                showGuardianInvite()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                inviteSheet?.showError()
            } finally {
                inviteBusy = false
                inviteSheet?.setBusy(false)
            }
        }
    }

    private fun dismissInviteSheet() {
        inviteSheet?.dismiss()
        inviteSheet = null
        displayedInvite = null
    }

    override fun onPause() {
        inviteInteractive = false
        dismissInviteSheet()
        invitePolling?.cancel()
        invitePolling = null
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

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) PolicyManager.ensureBatterySaverSuppressed(context)
            refreshStatus()
        }
    }

    private fun rebuildParentButtons() {
        val guardians = session.orderedParents()
        val unreadIds = guardians.mapNotNull { it.id.takeIf { id -> session.guardianInbox.messageFrom(id) != null } }.toSet()
        val schoolLocked = session.config.schoolLocked == true
        val unreadParentId = unreadIds.firstOrNull()
        readMessageButton.visibility = if (schoolLocked && unreadParentId != null) View.VISIBLE else View.GONE
        readMessageButton.setOnClickListener { unreadParentId?.let(::openGuardianMessage) }
        contacts.visibility = if (schoolLocked) View.GONE else View.VISIBLE
        if (schoolLocked) {
            contacts.removeAllViews()
            messageView.text = ""
            return
        }
        val call: (MemberKeys) -> Unit = { parent ->
            messageView.text = "${parent.name} を よんでいるよ…"
            session.callParent(parent.id)
        }
        contacts.render(guardians, unreadIds, session::avatarFor, onReadMessage = { parent ->
            openGuardianMessage(parent.id)
        }, onCall = call)
    }

    private fun openGuardianMessage(parentId: String) {
        val message = session.guardianInbox.messageFrom(parentId) ?: return
        startActivity(Intent(this, GuardianMessageActivity::class.java)
            .putExtra(GuardianMessageActivity.PARENT_ID, parentId)
            .putExtra(GuardianMessageActivity.MESSAGE_ID, message.id))
    }

    private fun onSessionEvent(event: String) {
        // メンテナンスへ切り替わったら、この画面自身がロックタスクを止めてから案内画面を開く。
        // ロック中は別タスクの Activity 起動が弾かれるため、PolicyManager 側からの起動だけでは足りない。
        if (event == "mode:MAINTENANCE") {
            dismissInviteSheet()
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
            event == "guardian-invite" -> {
                showGuardianInvite()
                runInvitePolling()
            }
            event.startsWith("call-ended") -> messageView.text = ""
            event.startsWith("call-error:") -> messageView.text = "つながりません (${event.removePrefix("call-error:")})"
            event == "call-ended:ice-failed" -> messageView.text = "つながりません"
            event == "members-updated" || event == "avatars-updated" || event == "config-updated" || event == "guardian-messages" -> rebuildParentButtons()
            event == "locate-started" || event == "locate-stopped" -> refreshStatus()
            event == "heartbeat-ok" -> refreshStatus()
        }
    }

    private fun refreshStatus() {
        val battery = batteryPercent(this)
        val powerSave = getSystemService(PowerManager::class.java)?.isPowerSaveMode ?: false
        header.showBattery(battery)
        warningView.text = when {
            battery in 0..14 -> "でんちが少ないよ。充電してください"
            powerSave -> "せつでんモードになっています。充電してください"
            else -> ""
        }
        locatingView.text = if (session.liveLocating) "おうちのひとが いばしょを みているよ" else ""
        warningView.visibility = if (warningView.text.isEmpty()) View.GONE else View.VISIBLE
        locatingView.visibility = if (locatingView.text.isEmpty()) View.GONE else View.VISIBLE
    }
}
