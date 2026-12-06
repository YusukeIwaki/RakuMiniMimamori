package io.github.yusukeiwaki.rakuminimimamori

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import io.github.yusukeiwaki.rakuminimimamori.shared.sha256Hex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.google.android.material.R as MaterialR

class GuardianInviteActivity : AppCompatActivity() {
    private lateinit var session: ChildSession
    private lateinit var requestId: String
    private lateinit var frame: LinearLayout
    private lateinit var feedback: TextView
    private lateinit var cancelButton: MaterialButton
    private var approveButton: MaterialButton? = null
    private var polling: Job? = null
    private var renderedStage = GuardianInviteStage.NONE
    private var busy = false
    private val listener: (String) -> Unit = { event ->
        when (event) {
            "guardian-invite" -> runOnUiThread { if (!isFinishing) render() }
            "mode:MAINTENANCE" -> runOnUiThread { finish() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = MimamoriApp.sessionOf(this)
        requestId = intent.getStringExtra(INVITE_ID).orEmpty()
        if (!BuildConfig.LOCAL_DEV) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        frame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(MaterialToolbar(context).apply {
                title = "保護者の招待"
                setTitleTextAppearance(context, MaterialR.style.TextAppearance_Material3_TitleLarge)
                setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                setNavigationIconTint(ChildUi.homeText)
                navigationContentDescription = "戻る"
                setNavigationOnClickListener { cancelInvite() }
            }, LinearLayout.LayoutParams(-1, dp(context, 56)))
        }
        setContentView(frame)
        onBackPressedDispatcher.addCallback(this) { cancelInvite() }
        render()
    }

    override fun onResume() {
        super.onResume()
        if (isFinishing) return
        session.addUiListener(listener)
        render()
        if (!isFinishing) polling = lifecycleScope.launch { session.pollGuardianInvite(::render) }
    }

    override fun onPause() {
        session.removeUiListener(listener)
        polling?.cancel()
        super.onPause()
    }

    private fun render() {
        val invite = session.guardianInvite?.takeIf { it.optString("id") == requestId }
        val stage = session.inviteStage(invite)
        val qr = session.guardianQrFor(requestId)
        if (invite == null || qr == null || stage !in listOf(GuardianInviteStage.QR, GuardianInviteStage.REVIEW)) {
            finish()
            return
        }
        if (renderedStage == stage) return
        renderedStage = stage
        approveButton = null
        val reinstall = invite.optBoolean("isRecovery")
        val screen = ChildUi.screen(this, ChildUi.homeBackground) {
            if (stage == GuardianInviteStage.QR) {
                inviteHeading("QR をみせてね")
                inviteText(if (reinstall) "入れなおした ほごしゃのアプリで、この QR を よみとってもらってね。"
                    else "あたらしい ほごしゃのアプリで、この QR を よみとってもらってね。",
                    MaterialR.style.TextAppearance_Material3_BodyLarge, 12)
                val payload = qr.toQr()
                val size = dp(context, (resources.configuration.screenWidthDp - 72).coerceIn(160, 260))
                addView(ImageView(context).apply {
                    setImageBitmap(qrBitmap(payload))
                    background = ChildUi.surface(context, Color.WHITE, 24)
                    val inset = dp(context, 12)
                    setPadding(inset, inset, inset, inset)
                    contentDescription = if (BuildConfig.LOCAL_DEV) payload else "追加招待用 QR"
                }, LinearLayout.LayoutParams(size, size).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    topMargin = dp(context, 22)
                    bottomMargin = dp(context, 22)
                })
                inviteText("よみとった あいてを、つぎの画面で かくにんするよ。",
                    MaterialR.style.TextAppearance_Material3_BodyMedium)
            } else {
                val claim = invite.getJSONObject("claim")
                val name = claim.getString("name")
                val fingerprint = sha256Hex("${claim.getString("signPub")}.${claim.getString("encPub")}").take(16)
                inviteHeading(if (reinstall) "このひとの アプリを つなぎなおす？" else "このひとを くわえる？")
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = ChildUi.surface(context, ChildUi.homeCard, 24)
                    val inset = dp(context, 16)
                    setPadding(inset, inset, inset, inset)
                    addView(ChildUi.avatar(context, name, claim.getString("id"), 52),
                        LinearLayout.LayoutParams(dp(context, 52), dp(context, 52)))
                    addView(ChildUi.text(context, name, 21f, ChildUi.homeText, bold = true),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(context, 12) })
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 18) })
                inviteText("相手のアプリと照合: $fingerprint", MaterialR.style.TextAppearance_Material3_BodyMedium, 14)
                approveButton = inviteButton(if (reinstall) "このひとの 復帰を みとめる" else "このひとを くわえる").apply {
                    setOnClickListener { act { session.approveGuardianInvite(requestId) } }
                }
            }
            feedback = inviteFeedback()
            cancelButton = inviteButton("この招待を取り消す", secondary = true).apply {
                setOnClickListener { cancelInvite() }
            }
        }
        if (frame.childCount > 1) frame.removeViewAt(1)
        frame.addView(screen, LinearLayout.LayoutParams(-1, 0, 1f))
        if (busy) updateControls(true)
    }

    private fun cancelInvite() = act { session.cancelGuardianInvite(requestId) }

    private fun updateControls(waiting: Boolean) {
        cancelButton.isEnabled = !waiting
        approveButton?.isEnabled = !waiting
    }

    private fun act(operation: suspend () -> Unit) {
        if (busy || isFinishing) return
        busy = true
        updateControls(true)
        feedback.showInviteFeedback("確認中…")
        lifecycleScope.launch {
            try {
                operation()
                finish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                feedback.showInviteFeedback("確認できませんでした。もういちど 試してね。")
            } finally {
                busy = false
                updateControls(false)
            }
        }
    }

    companion object { internal const val INVITE_ID = "invite_id" }
}
