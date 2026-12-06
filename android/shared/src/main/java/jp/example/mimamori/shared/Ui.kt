package jp.example.mimamori.shared

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 画面をコードで組むための最小ヘルパー。レイアウトXMLなしで両アプリ共通に使う。 */
object Ui {
    fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    fun scrollRoot(context: Context, init: LinearLayout.() -> Unit): ScrollView {
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(context, 20)
            setPadding(pad, pad, pad, pad)
        }
        column.init()
        return ScrollView(context).apply { addView(column) }
    }

    fun LinearLayout.title(text: String): TextView = add(
        TextView(context).apply {
            this.text = text
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(0x1a, 0x1a, 0x1a))
            contentDescription = text
        },
    )

    fun LinearLayout.label(text: String, sizeSp: Float = 16f): TextView = add(
        TextView(context).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(Color.rgb(0x33, 0x33, 0x33))
            contentDescription = text
        },
    )

    fun LinearLayout.status(text: String = ""): TextView = add(
        TextView(context).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.rgb(0x55, 0x55, 0x55))
        },
    )

    fun LinearLayout.button(text: String, onClick: () -> Unit): Button {
        val button = Button(context).apply {
            this.text = text
            contentDescription = text
            textSize = 18f
            setOnClickListener { onClick() }
        }
        addView(button, matchWrap(top = 10))
        return button
    }

    fun LinearLayout.bigButton(text: String, description: String = text, onClick: () -> Unit): Button {
        val button = Button(context).apply {
            this.text = text
            contentDescription = description
            textSize = 28f
            minHeight = dp(context, 110)
            setOnClickListener { onClick() }
        }
        addView(button, matchWrap(top = 12))
        return button
    }

    fun LinearLayout.input(hint: String, singleLine: Boolean = true): EditText {
        val edit = EditText(context).apply {
            this.hint = hint
            contentDescription = hint
            isSingleLine = singleLine
            textSize = 17f
        }
        addView(edit, matchWrap(top = 8))
        return edit
    }

    fun LinearLayout.spacer(heightDp: Int = 12) {
        addView(View(context), LinearLayout.LayoutParams(1, dp(context, heightDp)))
    }

    fun LinearLayout.centeredLabel(text: String, sizeSp: Float = 20f): TextView {
        val view = TextView(context).apply {
            this.text = text
            textSize = sizeSp
            gravity = Gravity.CENTER
            contentDescription = text
        }
        addView(view, matchWrap(top = 8))
        return view
    }

    private fun LinearLayout.add(view: TextView): TextView {
        addView(view, matchWrap(top = 6))
        return view
    }

    private fun LinearLayout.matchWrap(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(context, top) }
}
