package com.example.auroratv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View

object FocusBackground {
    fun apply(view: View, radius: Float = 14f) {
        val normal = GradientDrawable().apply { setColor(Color.rgb(20, 28, 40)); cornerRadius = radius }
        val focused = GradientDrawable().apply { setColor(Color.rgb(40, 58, 84)); cornerRadius = radius; setStroke(3, Color.rgb(138, 180, 248)) }
        view.background = normal
        view.setOnFocusChangeListener { target, hasFocus -> target.background = if (hasFocus) focused else normal }
    }
}
