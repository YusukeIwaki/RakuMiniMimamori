package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.color.MaterialColors
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.button
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.card
import io.github.yusukeiwaki.rakuminimimamori.parent.ParentUi.label
import io.github.yusukeiwaki.rakuminimimamori.shared.AvatarImageView
import io.github.yusukeiwaki.rakuminimimamori.shared.MemberKeys
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import java.text.BreakIterator
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.google.android.material.R as MaterialR

internal fun LinearLayout.childCard(
    child: MemberKeys,
    status: ChildStatus?,
    photo: Bitmap?,
    openDetails: (() -> Unit)? = null,
    openMap: () -> Unit,
    call: () -> Unit,
    editAvatar: (() -> Unit)? = null,
    editName: (() -> Unit)? = null,
) {
    val container = card(null, highlighted = true) {
        gravity = Gravity.CENTER_HORIZONTAL
        val size = dp(context, 54)
        val accent = MaterialColors.getColor(this, MaterialR.attr.colorPrimary)
        val ink = MaterialColors.getColor(this, MaterialR.attr.colorOnPrimary)
        val name = child.name.ifBlank { "子ども端末" }
        val boundary = BreakIterator.getCharacterInstance().apply { setText(name) }.next()
        val avatar = (photo?.let { AvatarImageView(context, it) } ?: TextView(context).apply {
            text = name.substring(0, boundary)
            gravity = Gravity.CENTER
            textSize = 24f
            setTextColor(ink)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                color = ColorStateList.valueOf(accent)
            }
        }).apply {
            if (editAvatar != null) {
                contentDescription = "子どものアイコンを変更"
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                isFocusable = true
                setOnClickListener { editAvatar() }
            }
        }
        addView(avatar, LinearLayout.LayoutParams(size, size))
        label(name).apply {
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            textSize = 20f
            if (editName != null) {
                contentDescription = "$name の名前を変更"
                minHeight = dp(context, 48)
                isFocusable = true
                setOnClickListener { editName() }
            }
        }
        val seen = if (status?.lastSeen != null && status.lastSeen > 0) {
            SimpleDateFormat("MM/dd HH:mm", Locale.JAPAN).format(Date(status.lastSeen))
        } else "未確認"
        val battery = status?.battery
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            val color = MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant)
            addView(BatteryIcon(context, battery, color), LinearLayout.LayoutParams(dp(context, 20), dp(context, 14)))
            addView(TextView(context).apply {
                text = battery?.let { "− $it%" } ?: "− —"
                contentDescription = battery?.let { "電池残量 $it%" } ?: "電池残量 不明"
                textSize = 16f
                setTextColor(color)
            }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(context, 6) })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 4) })
        label("最終更新 $seen").gravity = Gravity.CENTER
        val schoolLocked = status?.schoolLocked
        val (lockLabel, lockIcon) = when (schoolLocked) {
            true -> "学校用ロック中" to R.drawable.ic_school_lock_closed
            false -> "学校用ロック解除中" to R.drawable.ic_school_lock_open
            null -> "学校用ロック状態 未確認" to 0
        }
        label(lockLabel).apply {
            layoutParams.width = LinearLayout.LayoutParams.WRAP_CONTENT
            gravity = Gravity.CENTER
            if (schoolLocked == false) setTypeface(typeface, Typeface.BOLD)
            setCompoundDrawablesRelativeWithIntrinsicBounds(lockIcon, 0, 0, 0)
            compoundDrawablePadding = dp(context, 6)
            compoundDrawableTintList = ColorStateList.valueOf(if (schoolLocked == true) accent else currentTextColor)
        }
        val actions = LinearLayout(context)
        with(actions) {
            button("位置情報", R.style.ParentTonalButton, openMap).apply {
                contentDescription = "$name の位置情報"
                setIconResource(android.R.drawable.ic_menu_mylocation)
                iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(context, 4) }
            }
            button("電話", onClick = call).apply {
                contentDescription = "$name に電話"
                setIconResource(android.R.drawable.ic_menu_call)
                iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(context, 4) }
            }
        }
        addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) })
    }
    if (openDetails != null) {
        container.contentDescription = "${child.name} の詳細"
        container.isFocusable = true
        container.setOnClickListener { openDetails() }
    }
}

private class BatteryIcon(context: Context, private val percent: Int?, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.scale(width / 20f, height / 14f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f
        canvas.drawRoundRect(1f, 2f, 17f, 12f, 2f, 2f, paint)
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(17.3f, 5.1f, 19.6f, 8.9f, 1f, 1f, paint)
        (percent ?: 0).coerceIn(0, 100).takeIf { it > 0 }?.let { charge ->
            canvas.drawRect(3f, 4f, 3f + 12f * charge / 100f, 10f, paint)
        }
        canvas.restore()
    }
}
