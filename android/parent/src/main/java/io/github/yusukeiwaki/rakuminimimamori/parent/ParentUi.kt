package io.github.yusukeiwaki.rakuminimimamori.parent

import android.content.Context
import android.content.res.ColorStateList
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnAttach
import androidx.core.widget.doOnTextChanged
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.textview.MaterialTextView
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp
import com.google.android.material.R as MaterialR

internal object ParentUi {
    fun screenWithBack(context: Context, title: String, onBack: () -> Unit): LinearLayout = column(context).apply {
        addView(MaterialToolbar(context).apply {
            this.title = title
            id = R.id.screen_toolbar
            setBackgroundColor(MaterialColors.getColor(this, MaterialR.attr.colorSurface))
            setTitleTextAppearance(context, MaterialR.style.TextAppearance_Material3_TitleLarge)
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            setNavigationIconTint(MaterialColors.getColor(this, MaterialR.attr.colorOnSurface))
            navigationContentDescription = "戻る"
            setNavigationOnClickListener { onBack() }
        }, LinearLayout.LayoutParams(-1, dp(context, 56)))
    }

    fun scrollRoot(context: Context, init: LinearLayout.() -> Unit): ScrollView = ScrollView(context).apply {
        isFillViewport = true
        isFocusableInTouchMode = true
        addView(column(context).apply {
            val padding = dp(context, 20)
            setPadding(padding, padding, padding, padding)
            init()
        })
        requestFocus()
    }

    fun insetContent(content: View): View = FrameLayout(content.context).apply {
        addView(content, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        ViewCompat.setOnApplyWindowInsetsListener(this) { target, insets ->
            val windowInsets = ViewCompat.getRootWindowInsets(target) ?: insets
            val bars = windowInsets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            target.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard.bottom))
            insets
        }
        doOnAttach { ViewCompat.requestApplyInsets(it) }
    }

    fun LinearLayout.card(heading: String?, highlighted: Boolean = false, init: LinearLayout.() -> Unit): MaterialCardView {
        val card = MaterialCardView(context).apply {
            radius = dp(context, 24).toFloat()
            cardElevation = 0f
            strokeWidth = if (highlighted) 0 else dp(context, 1)
            setStrokeColor(ColorStateList.valueOf(MaterialColors.getColor(this, MaterialR.attr.colorOutlineVariant)))
            setCardBackgroundColor(MaterialColors.getColor(this,
                if (highlighted) MaterialR.attr.colorPrimaryContainer else MaterialR.attr.colorSurface))
            val padding = dp(context, 18)
            setContentPadding(padding, padding, padding, padding)
        }
        card.addView(column(context).apply {
            if (heading != null) text(heading, MaterialR.style.TextAppearance_Material3_TitleLarge, MaterialR.attr.colorOnSurface)
                .also { ViewCompat.setAccessibilityHeading(it, true) }
            init()
        })
        addView(card, layout(top = 16))
        return card
    }

    fun LinearLayout.title(value: String) =
        text(value, MaterialR.style.TextAppearance_Material3_HeadlineMedium, MaterialR.attr.colorOnSurface)
            .also { ViewCompat.setAccessibilityHeading(it, true) }

    fun LinearLayout.label(value: String) =
        text(value, MaterialR.style.TextAppearance_Material3_BodyLarge, MaterialR.attr.colorOnSurfaceVariant)

    fun LinearLayout.status(value: String = "") =
        text(value, MaterialR.style.TextAppearance_Material3_BodyMedium, MaterialR.attr.colorOnSurfaceVariant)
            .apply {
                visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                doOnTextChanged { value, _, _, _ -> visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE }
            }

    fun LinearLayout.button(value: String, style: Int = 0, onClick: () -> Unit): MaterialButton {
        val buttonContext = if (style == 0) context else ContextThemeWrapper(context, style)
        return MaterialButton(buttonContext).apply {
            text = value
            isAllCaps = false
            minHeight = dp(context, 48)
            setOnClickListener { onClick() }
            this@button.addView(this, layout(top = 8))
        }
    }

    fun LinearLayout.input(hint: String): EditText {
        val frame = TextInputLayout(context).apply {
            this.hint = hint
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        }
        val edit = TextInputEditText(frame.context).apply {
            contentDescription = hint
            isSingleLine = true
        }
        frame.addView(edit)
        addView(frame, layout(top = 12))
        return edit
    }

    private fun LinearLayout.text(value: String, appearance: Int, color: Int): TextView =
        MaterialTextView(context).apply {
            setTextAppearance(appearance)
            setTextColor(MaterialColors.getColor(this, color))
            text = value
            this@text.addView(this, layout(top = 4))
        }

    private fun column(context: Context) = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private fun LinearLayout.layout(top: Int) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = dp(context, top) }
}
