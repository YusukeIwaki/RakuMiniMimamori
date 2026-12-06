package io.github.yusukeiwaki.rakuminimimamori

import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.textview.MaterialTextView
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import com.google.android.material.R as MaterialR

internal fun ChildSession.inviteStage(invite: JSONObject?): GuardianInviteStage =
    GuardianInviteStage.from(
        invite?.optString("phase"),
        invite != null && guardianQrFor(invite.getString("id")) != null,
        invite != null && invite.optLong("expiresAt") <= System.currentTimeMillis(),
    )

internal suspend fun ChildSession.pollGuardianInvite(onRefresh: () -> Unit) {
    do {
        try {
            refreshGuardianInvite()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the current screen in place during a transient network failure.
        }
        onRefresh()
        if (inviteStage(guardianInvite) == GuardianInviteStage.NONE) return
        delay(2_000)
    } while (true)
}

internal fun LinearLayout.inviteText(value: String, style: Int, top: Int = 0): TextView =
    MaterialTextView(context).apply {
        setTextAppearance(style)
        setTextColor(ChildUi.homeText)
        text = value
        this@inviteText.addView(this, inviteLayout(top))
    }

internal fun LinearLayout.inviteHeading(value: String, top: Int = 0): TextView =
    inviteText(value, MaterialR.style.TextAppearance_Material3_HeadlineSmall, top).also {
        ViewCompat.setAccessibilityHeading(it, true)
    }

internal fun LinearLayout.inviteFeedback(): TextView =
    inviteText("", MaterialR.style.TextAppearance_Material3_BodyMedium).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }

internal fun TextView.showInviteFeedback(value: String) {
    text = value
    visibility = View.VISIBLE
}

internal fun LinearLayout.inviteButton(label: String, secondary: Boolean = false): MaterialButton {
    val style = if (secondary) R.style.ChildInviteOutlinedButton else R.style.ChildInviteFilledButton
    val themedContext = ContextThemeWrapper(context, style)
    return MaterialButton(themedContext).apply {
        text = label
        isAllCaps = false
        minHeight = dp(context, 52)
        this@inviteButton.addView(this, inviteLayout(8))
    }
}

private fun LinearLayout.inviteLayout(top: Int) = LinearLayout.LayoutParams(-1, -2).apply {
    topMargin = dp(context, top)
}
