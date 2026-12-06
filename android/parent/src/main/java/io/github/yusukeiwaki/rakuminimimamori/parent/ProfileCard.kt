package io.github.yusukeiwaki.rakuminimimamori.parent

import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.shared.AvatarImageView
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import java.text.BreakIterator
import com.google.android.material.R as MaterialR

internal fun LinearLayout.profileCard(
    name: String,
    photo: Bitmap?,
    iconDescription: String,
    onIcon: () -> Unit,
    onName: () -> Unit,
) = card(null, highlighted = true) {
    gravity = Gravity.CENTER_HORIZONTAL
    val avatar = FrameLayout(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(MaterialColors.getColor(context, MaterialR.attr.colorPrimary, 0))
        }
        clipToOutline = true
        if (photo != null) {
            addView(AvatarImageView(context, photo), FrameLayout.LayoutParams(-1, -1))
        } else {
            val end = BreakIterator.getCharacterInstance().apply { setText(name) }.next()
            addView(MaterialTextView(context).apply {
                text = if (end == BreakIterator.DONE) "" else name.substring(0, end)
                gravity = Gravity.CENTER
                setTextAppearance(MaterialR.style.TextAppearance_Material3_DisplaySmall)
                setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnPrimary))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(-1, -1))
        }
        contentDescription = iconDescription
        isFocusable = true
        setOnClickListener { onIcon() }
    }
    val size = dp(context, 112)
    addView(avatar, LinearLayout.LayoutParams(size, size))
    addView(MaterialTextView(context).apply {
        text = name
        gravity = Gravity.CENTER
        minHeight = dp(context, 56)
        setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleLarge)
        setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnPrimaryContainer))
        isFocusable = true
        setOnClickListener { onName() }
    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) })
}
