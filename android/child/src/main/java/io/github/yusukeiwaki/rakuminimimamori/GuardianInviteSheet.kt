package io.github.yusukeiwaki.rakuminimimamori

import android.content.Context
import android.view.Gravity
import android.widget.LinearLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import com.google.android.material.R as MaterialR

internal class GuardianInviteSheet(
    context: Context,
    requester: String,
    recovery: Boolean,
    reinstall: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) : BottomSheetDialog(context) {
    private val content = LinearLayout(this.context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(context, 24), dp(context, 24), dp(context, 24), dp(context, 24))
        if (recovery) {
            inviteHeading("招待をひらけません")
            inviteText("この招待を取り消して、おうちのひとに もういちど おねがいしてね。",
                MaterialR.style.TextAppearance_Material3_BodyLarge, 12)
        } else {
            inviteHeading(if (reinstall) "保護者の復帰" else "保護者の招待")
            inviteText("${requester.ifBlank { "おうちのひと" }} からの おねがい", MaterialR.style.TextAppearance_Material3_TitleMedium, 12)
            inviteText(if (reinstall) "おうちのひとが アプリを入れなおしたよ。本人といっしょなら つづけてね。" else "この端末に ほごしゃを ふやしてもいい？",
                MaterialR.style.TextAppearance_Material3_BodyLarge, 8)
        }
    }
    private val feedback = content.inviteFeedback()
    private val accept = if (recovery) null else content.inviteButton(if (reinstall) "復帰のQRを出す" else "招待を受ける").apply {
        setOnClickListener { onAccept() }
    }
    private val decline = content.inviteButton(if (recovery) "この招待を取り消す" else "ことわる", secondary = !recovery).apply {
        setOnClickListener { onDecline() }
    }

    init {
        setContentView(android.widget.ScrollView(this.context).apply { addView(content) })
        setCancelable(false)
        behavior.isDraggable = false
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    fun setBusy(busy: Boolean) {
        accept?.isEnabled = !busy
        decline.isEnabled = !busy
        if (busy) feedback.showInviteFeedback("確認中…")
    }

    fun showError() {
        setBusy(false)
        feedback.showInviteFeedback("確認できませんでした。もういちど 試してね。")
    }
}
