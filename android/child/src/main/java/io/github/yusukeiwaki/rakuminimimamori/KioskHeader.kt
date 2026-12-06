package io.github.yusukeiwaki.rakuminimimamori

import android.content.Context
import android.graphics.Typeface
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import io.github.yusukeiwaki.rakuminimimamori.shared.Ui.dp

internal class KioskHeader(context: Context) : LinearLayout(context) {
    private val batteryLevel = ChildUi.text(context, "", 16f, ChildUi.homeSecondary, bold = true)

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(TextClock(context).apply {
            id = R.id.kiosk_time
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextColor(ChildUi.homeText)
            setAutoSizeTextTypeUniformWithConfiguration(36, 72, 2, TypedValue.COMPLEX_UNIT_SP)
            setSingleLine()
            includeFontPadding = false
        }, LayoutParams(-1, dp(context, 94)))
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER
            val datePattern = DateFormat.getBestDateTimePattern(resources.configuration.locales[0], "EEE MMM d")
            addView(TextClock(context).apply {
                id = R.id.kiosk_date
                format12Hour = datePattern
                format24Hour = datePattern
                setTextColor(ChildUi.homeSecondary)
                textSize = 16f
            }, LayoutParams(-2, -2))
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_battery_home)
                setColorFilter(ChildUi.homeSecondary)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LayoutParams(dp(context, 22), dp(context, 22)).apply { marginStart = dp(context, 16) })
            addView(batteryLevel, LayoutParams(-2, -2).apply { marginStart = dp(context, 4) })
        }, LayoutParams(-1, -2))
    }

    fun showBattery(percent: Int) {
        batteryLevel.text = if (percent >= 0) "$percent%" else "—"
        batteryLevel.contentDescription = if (percent >= 0) "電池残量 $percent%" else "電池残量が不明です"
    }
}
