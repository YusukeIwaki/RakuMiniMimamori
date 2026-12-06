package io.github.yusukeiwaki.rakuminimimamori

import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import io.github.yusukeiwaki.rakuminimimamori.shared.GuardianMessage
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.google.android.material.R as MaterialR

class GuardianMessageActivity : AppCompatActivity() {
    private lateinit var session: ChildSession
    private lateinit var content: LinearLayout
    private val listener: (String) -> Unit = { event ->
        if (event == "mode:MAINTENANCE") runOnUiThread { finish() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        session = MimamoriApp.sessionOf(this)
        val parentId = intent.getStringExtra(PARENT_ID)
        val messageId = intent.getStringExtra(MESSAGE_ID)
        if (parentId == null || messageId == null || session.mode() != Mode.KIOSK) {
            finish()
            return
        }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(MaterialToolbar(context).apply {
                title = "メッセージ"
                setTitleTextAppearance(context, MaterialR.style.TextAppearance_Material3_TitleLarge)
                setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
                setNavigationIconTint(ChildUi.homeText)
                navigationContentDescription = "戻る"
                setNavigationOnClickListener { finish() }
            }, LinearLayout.LayoutParams(-1, dp(context, 56)))
        }
        setContentView(content)
        session.addUiListener(listener)

        val cached = session.guardianInbox.messageFrom(parentId)
        if (cached?.id == messageId) {
            showMessage(parentId, cached)
        } else {
            showStatus("メッセージを ひらいているよ…")
            lifecycleScope.launch {
                try {
                    session.guardianInbox.refresh()
                    val restored = session.guardianInbox.messageFrom(parentId)
                    if (restored?.id == messageId) showMessage(parentId, restored)
                    else showStatus("このメッセージは もうひらけません")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    showStatus("メッセージを ひらけませんでした")
                }
            }
        }
    }

    private fun showMessage(parentId: String, message: GuardianMessage) {
        val name = session.memberForDisplay(parentId)?.name?.takeIf(String::isNotBlank) ?: "おうちのひと"
        val scroll = ChildUi.screen(this, ChildUi.homeBackground) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = ChildUi.surface(context, ChildUi.homeCard, 24)
                val inset = dp(context, 20)
                setPadding(inset, inset, inset, inset)
                addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    val avatarSize = dp(context, 40)
                    addView(ChildUi.avatar(context, name, parentId, 40, session.avatarFor(parentId)), LinearLayout.LayoutParams(avatarSize, avatarSize))
                    addView(ChildUi.text(context, name, 18f, ChildUi.homeText, bold = true),
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(context, 12) })
                }, LinearLayout.LayoutParams(-1, -2))
                addView(ChildUi.text(context, message.text, 24f, ChildUi.homeText).apply {
                    setLineSpacing(dp(context, 5).toFloat(), 1f)
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 20) })
            }
            addView(card, LinearLayout.LayoutParams(-1, -2))
        }
        replaceBody(scroll)
        content.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = dp(context, 20)
            setPadding(inset, 0, inset, inset)
            inviteButton("わかった！").apply {
                textSize = 19f
                setOnClickListener {
                    isEnabled = false
                    lifecycleScope.launch {
                        session.confirmGuardianMessage(parentId, message.id)
                        finish()
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun showStatus(text: String) {
        replaceBody(ChildUi.screen(this, ChildUi.homeBackground) {
            inviteText(text, MaterialR.style.TextAppearance_Material3_BodyLarge)
        })
    }

    private fun replaceBody(body: android.view.View) {
        if (content.childCount > 1) content.removeViews(1, content.childCount - 1)
        content.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    override fun onDestroy() {
        if (::session.isInitialized) session.removeUiListener(listener)
        super.onDestroy()
    }

    companion object {
        internal const val PARENT_ID = "parent_id"
        internal const val MESSAGE_ID = "message_id"
    }
}
