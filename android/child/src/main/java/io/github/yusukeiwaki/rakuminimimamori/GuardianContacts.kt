package io.github.yusukeiwaki.rakuminimimamori

import android.content.Context
import android.graphics.Bitmap
import android.view.Gravity
import android.widget.LinearLayout
import io.github.yusukeiwaki.rakuminimimamori.shared.MemberKeys
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp

internal fun <T> guardianRows(ordered: List<T>): List<List<T>> = ordered.take(4).chunked(2)

internal class GuardianContacts(context: Context) : LinearLayout(context) {
    init { orientation = VERTICAL }

    fun render(
        guardians: List<MemberKeys>,
        unreadIds: Set<String>,
        avatarFor: (String) -> Bitmap?,
        onTap: (MemberKeys) -> Unit,
        onCall: (MemberKeys) -> Unit,
    ) {
        removeAllViews()
        val tileWidth = ((resources.configuration.screenWidthDp - 64) / 2).coerceIn(80, 140)
        val displayed = guardians.filter { it.id in unreadIds } + guardians.filterNot { it.id in unreadIds }
        for (group in guardianRows(displayed)) {
            val row = LinearLayout(context).apply {
                gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
                addViewContacts(group, tileWidth, unreadIds, avatarFor, onTap, onCall)
            }
            addView(row, LayoutParams(-1, -2).apply { topMargin = dp(context, 12) })
        }
    }

    private fun LinearLayout.addViewContacts(
        group: List<MemberKeys>,
        tileWidth: Int,
        unreadIds: Set<String>,
        avatarFor: (String) -> Bitmap?,
        onTap: (MemberKeys) -> Unit,
        onCall: (MemberKeys) -> Unit,
    ) {
        for (guardian in group) {
            addView(ChildUi.contact(context, guardian.name, guardian.id, guardian.id in unreadIds, avatarFor(guardian.id)).apply {
                setOnClickListener { onTap(guardian) }
                setOnLongClickListener { onCall(guardian); true }
            }, LayoutParams(dp(context, tileWidth), -2).apply {
                marginStart = dp(context, 6)
                marginEnd = dp(context, 6)
            })
        }
    }
}
