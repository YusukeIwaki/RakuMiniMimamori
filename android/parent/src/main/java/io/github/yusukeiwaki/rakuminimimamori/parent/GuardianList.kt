package io.github.yusukeiwaki.rakuminimimamori.parent

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import io.github.yusukeiwaki.rakuminimimamori.shared.AvatarImageView
import io.github.yusukeiwaki.rakuminimimamori.shared.MemberKeys
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import java.text.BreakIterator
import com.google.android.material.R as MaterialR

internal fun LinearLayout.showGuardians(guardians: List<MemberKeys>, avatarFor: (String) -> Bitmap?) {
    removeAllViews()
    for ((index, guardian) in guardians.withIndex()) {
        if (index > 0) addView(View(context).apply {
            setBackgroundColor(MaterialColors.getColor(this, MaterialR.attr.colorOutlineVariant))
        }, LinearLayout.LayoutParams(-1, dp(context, 1)).apply { marginStart = dp(context, 46) })
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 56)
            val size = dp(context, 34)
            val name = guardian.name
            addView(avatarFor(guardian.id)?.let { AvatarImageView(context, it) } ?: MaterialTextView(context).apply {
                val boundary = BreakIterator.getCharacterInstance().apply { setText(name) }.next()
                text = if (boundary == BreakIterator.DONE) "" else name.substring(0, boundary)
                setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleMedium)
                setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnPrimaryContainer))
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(MaterialColors.getColor(this@showGuardians, MaterialR.attr.colorPrimaryContainer))
                }
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(size, size))
            addView(MaterialTextView(context).apply {
                text = name
                setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyLarge)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(context, 12) })
        }
        addView(row, LinearLayout.LayoutParams(-1, -2))
    }
}
