package com.example.lectorsimple

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.widget.Button

/** Shared button appearance, including touch feedback and disabled states. */
internal object ReaderButtonStyle {
    fun apply(button: Button, foreground: Int, surface: Int, outlined: Boolean = true, radiusDp: Int = 16, heightDp: Int = 48, textSp: Float = 14f) {
        val density = button.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()
        fun shape(disabled: Boolean = false) = GradientDrawable().apply {
            cornerRadius = radiusDp * density
            setColor(surface)
            if (outlined) setStroke(dp(1).coerceAtLeast(1), withAlpha(foreground, if (disabled) 18 else 35))
        }
        val states = StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), shape(true))
            addState(intArrayOf(), shape())
        }
        button.apply {
            backgroundTintList = null
            background = RippleDrawable(ColorStateList.valueOf(withAlpha(foreground, 30)), states, GradientDrawable().apply {
                cornerRadius = radiusDp * density
                setColor(Color.WHITE)
            })
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(withAlpha(foreground, 95), foreground)
            ))
            isAllCaps = false
            textSize = textSp
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(heightDp)
            minimumHeight = dp(heightDp)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            elevation = 0f
            stateListAnimator = null
        }
    }

    private fun withAlpha(color: Int, alpha: Int) = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}
