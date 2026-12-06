package io.github.yusukeiwaki.rakuminimimamori.shared

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.ImageView

class AvatarImageView(context: Context, photo: Bitmap) : ImageView(context) {
    init {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.BLACK)
        }
        clipToOutline = true
        scaleType = ScaleType.CENTER_CROP
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setImageBitmap(photo)
    }
}
