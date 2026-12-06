package io.github.yusukeiwaki.rakuminimimamori.parent.call

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import io.github.yusukeiwaki.rakuminimimamori.parent.R
import io.github.yusukeiwaki.rakuminimimamori.shared.AvatarImageView
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import java.text.BreakIterator
import java.util.Locale

internal enum class ParentCallPhase { INCOMING, DIALING, CONNECTING, CONNECTED, ENDED }

internal class ParentCallView(
    context: Context,
    name: String,
    photo: Bitmap?,
    onAnswer: () -> Unit,
    onReject: () -> Unit,
    onHangUp: () -> Unit,
    onSpeaker: () -> Unit,
    onMute: () -> Unit,
) : ScrollView(context) {
    private val videoLabels = mutableListOf<TextView>()
    private val state = videoLabel("", 18f, SECONDARY)
    private val title = videoLabel(name, 32f, TEXT, bold = true)
    private val timer = videoLabel("", 23f, TEXT).apply { typeface = Typeface.MONOSPACE }
    private val avatar = photo?.let { AvatarImageView(context, it) } ?: callText(initial(name), 46f, AVATAR_TEXT, bold = true).apply {
        background = circle(AVATAR)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val incomingControls = actionRow()
    private val mediaControls = actionRow()
    private val endControls = actionRow()
    private val speaker = mediaControls.action("スピーカー", R.drawable.ic_call_speaker, CONTROL, onSpeaker)
    private val microphone = mediaControls.action("ミュート", R.drawable.ic_call_microphone, CONTROL, onMute)

    init {
        isFillViewport = true
        setBackgroundColor(BACKGROUND)
        state.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val inset = dp(context, 24)
            setPadding(inset, dp(context, 24), inset, dp(context, 28))
            addView(View(context), LinearLayout.LayoutParams(1, 0, 1f))
            addView(state, labelMargin(0))
            val avatarSize = dp(context, 104)
            addView(avatar, LinearLayout.LayoutParams(avatarSize, avatarSize).apply { topMargin = dp(context, 24) })
            ViewCompat.setAccessibilityHeading(title, true)
            addView(title, labelMargin(18))
            addView(timer, labelMargin(10))
            addView(View(context), LinearLayout.LayoutParams(1, dp(context, 44), 2f))
            addView(incomingControls, margin(0))
            addView(mediaControls, margin(0))
            addView(endControls, margin(16))
        }
        incomingControls.action("拒否", R.drawable.ic_phone_end, END, onReject, 70)
        incomingControls.action("応答", R.drawable.ic_phone_answer, ANSWER, onAnswer, 70)
        endControls.action("電話を切る", R.drawable.ic_phone_end, END, onHangUp, 70)
        addView(column, LayoutParams(-1, -2))
    }

    fun showPhase(phase: ParentCallPhase, label: String) {
        showStatus(label)
        incomingControls.isVisible = phase == ParentCallPhase.INCOMING
        mediaControls.isVisible = phase == ParentCallPhase.CONNECTED
        endControls.isVisible = phase in setOf(ParentCallPhase.DIALING, ParentCallPhase.CONNECTING, ParentCallPhase.CONNECTED)
        timer.isVisible = phase == ParentCallPhase.CONNECTED
    }

    fun showVideo(active: Boolean) {
        setBackgroundColor(if (active) Color.TRANSPARENT else BACKGROUND)
        avatar.visibility = if (active) View.INVISIBLE else View.VISIBLE
        for (label in videoLabels) {
            label.background = if (active) GradientDrawable().apply {
                cornerRadius = dp(context, 16).toFloat()
                setColor(VIDEO_LABEL_BACKGROUND)
            } else null
            val horizontal = if (active) dp(context, 12) else 0
            val vertical = if (active) dp(context, 4) else 0
            label.setPadding(horizontal, vertical, horizontal, vertical)
        }
    }

    fun showStatus(label: String) {
        state.text = label
    }

    fun showSeconds(seconds: Long) {
        timer.text = String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
    }

    fun showAudioControls(speakerOn: Boolean, muted: Boolean) {
        displayToggle(speaker, speakerOn)
        displayToggle(microphone, muted)
        microphone.setImageResource(if (muted) R.drawable.ic_call_microphone_off else R.drawable.ic_call_microphone)
        microphone.imageTintList = ColorStateList.valueOf(if (muted) AVATAR_TEXT else TEXT)
    }

    private fun displayToggle(button: ImageButton, active: Boolean) {
        button.isSelected = active
        button.background = ripple(if (active) AVATAR else CONTROL)
        button.imageTintList = ColorStateList.valueOf(if (active) AVATAR_TEXT else TEXT)
        ViewCompat.setStateDescription(button, if (active) "オン" else "オフ")
    }

    private fun actionRow() = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
    }

    private fun LinearLayout.action(label: String, icon: Int, color: Int, onClick: () -> Unit, size: Int = 56): ImageButton {
        val button = ImageButton(context).apply {
            setImageResource(icon)
            imageTintList = ColorStateList.valueOf(TEXT)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            val inset = dp(context, (size - 26) / 2)
            setPadding(inset, inset, inset, inset)
            background = ripple(color)
            contentDescription = label
            setOnClickListener { onClick() }
        }
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(button, LinearLayout.LayoutParams(dp(context, size), dp(context, size)))
            addView(videoLabel(label, 13f, SECONDARY).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, labelMargin(8))
        }
        addView(cell, LinearLayout.LayoutParams(dp(context, 104), -2))
        return button
    }

    private fun videoLabel(value: String, size: Float, color: Int, bold: Boolean = false) =
        callText(value, size, color, bold).also(videoLabels::add)

    private fun labelMargin(top: Int) = LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(context, top) }

    private fun callText(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun margin(top: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, top) }

    private fun initial(name: String): String {
        val boundary = BreakIterator.getCharacterInstance().apply { setText(name) }.next()
        return if (boundary == BreakIterator.DONE) "" else name.substring(0, boundary)
    }

    private fun circle(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun ripple(color: Int) = RippleDrawable(ColorStateList.valueOf(0x50FFFFFF), circle(color), null)

    companion object {
        val BACKGROUND = 0xFF121925.toInt()
        private val TEXT = 0xFFF5F7FE.toInt()
        private val SECONDARY = 0xFFC2CDDF.toInt()
        private val AVATAR = 0xFFC9DCFF.toInt()
        private val AVATAR_TEXT = 0xFF162E52.toInt()
        private val VIDEO_LABEL_BACKGROUND = 0xD0121925.toInt()
        private val CONTROL = 0xFF29374E.toInt()
        private val ANSWER = 0xFF237A52.toInt()
        private val END = 0xFFB93243.toInt()
    }
}
