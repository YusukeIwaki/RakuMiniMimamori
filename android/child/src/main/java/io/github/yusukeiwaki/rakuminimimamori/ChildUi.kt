package io.github.yusukeiwaki.rakuminimimamori

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.text.TextUtils
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.yusukeiwaki.rakuminimimamori.shared.AvatarImageView
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import java.text.BreakIterator

internal object ChildUi {
    val homeBackground = 0xFF111B20.toInt()
    val homeText = 0xFFF0F5F4.toInt()
    val homeSecondary = 0xFFB7C8CA.toInt()
    val homeCard = 0xFF233238.toInt()
    val ink = Color.rgb(19, 57, 47)
    val callBackground = Color.rgb(15, 36, 42)
    val callSecondary = Color.rgb(46, 68, 75)
    val answerGreen = Color.rgb(25, 123, 65)
    val endRed = Color.rgb(177, 43, 49)

    private val avatarColors = intArrayOf(0xFFDCEBFF.toInt(), 0xFFF8E1EC.toInt(), 0xFFFFE8C6.toInt(), 0xFFD8F1E5.toInt())

    fun screen(context: Context, color: Int, init: LinearLayout.() -> Unit): ScrollView = ScrollView(context).apply {
        isFillViewport = true
        setBackgroundColor(color)
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(context, 20)
            setPadding(padding, padding, padding, padding)
            init()
        })
    }

    fun text(context: Context, value: String, size: Float, color: Int = ink, bold: Boolean = false): TextView =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun LinearLayout.centered(value: String, size: Float, color: Int = ink, bold: Boolean = false): TextView =
        text(context, value, size, color, bold).also {
            it.gravity = Gravity.CENTER
            addView(it, LinearLayout.LayoutParams(-1, -2))
        }

    fun surface(context: Context, color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(context, radius).toFloat()
    }

    fun avatar(context: Context, name: String, personId: String, size: Int, photo: Bitmap? = null): View =
        photo?.let { AvatarImageView(context, it) } ?: FrameLayout(context).apply {
            val avatarColor = avatarColors[Math.floorMod(personId.hashCode(), avatarColors.size)]
            background = surface(context, avatarColor, size / 2)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            val trimmed = name.trim()
            val boundary = BreakIterator.getCharacterInstance().apply { setText(trimmed) }.next()
            val initial = if (boundary == BreakIterator.DONE) "" else trimmed.substring(0, boundary)
            if (initial.isEmpty()) {
                addView(ImageView(context).apply {
                    setImageResource(android.R.drawable.ic_menu_myplaces)
                    setColorFilter(ink)
                }, FrameLayout.LayoutParams(dp(context, size / 2), dp(context, size / 2), Gravity.CENTER))
            } else {
                addView(text(context, initial, size * .4f, bold = true).apply {
                    gravity = Gravity.CENTER
                }, FrameLayout.LayoutParams(-1, -1))
            }
        }

    fun contact(context: Context, name: String, personId: String, unread: Boolean, photo: Bitmap?): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val padding = dp(context, 10)
        setPadding(padding, padding, padding, padding)
        val card = surface(context, homeCard, 28)
        if (unread) card.setStroke(dp(context, 3), 0xFFFF8888.toInt())
        background = RippleDrawable(ColorStateList.valueOf(0x30FFFFFF), card, null)
        contentDescription = if (unread) "でんわボタン $name、メッセージあり" else "でんわボタン $name"
        isFocusable = true
        val avatarSize = (resources.configuration.screenWidthDp / 4).coerceIn(56, 96)
        addView(avatar(context, name, personId, avatarSize, photo), LinearLayout.LayoutParams(dp(context, avatarSize), dp(context, avatarSize)))
        addView(text(context, name, 16f, homeText, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 8) })
    }

    fun LinearLayout.callAction(title: String, icon: Int, color: Int, action: () -> Unit): Button =
        Button(context).apply {
            text = title
            contentDescription = "${title}ボタン"
            isAllCaps = false
            textSize = 19f
            setTextColor(Color.WHITE)
            minimumHeight = dp(context, 78)
            val drawable = context.getDrawable(icon)?.apply { setTint(Color.WHITE) }
            setCompoundDrawablesWithIntrinsicBounds(null, drawable, null, null)
            compoundDrawablePadding = dp(context, 4)
            val padding = dp(context, 8)
            setPadding(padding, padding, padding, padding)
            background = RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), surface(context, color, 36), null)
            setOnClickListener { action() }
            this@callAction.addView(this, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(context, 6)
                marginEnd = dp(context, 6)
            })
        }
}
