package com.municipal.routing.util

import android.graphics.Color

/** Predefined palette matching the backend colors. */
object TractorColors {
    val palette = listOf(
        "#1E88E5",
        "#E53935",
        "#8E24AA",
        "#43A047",
        "#FB8C00",
        "#00ACC1",
        "#FDD835",
        "#6D4C41"
    )

    fun parse(color: String): Int = Color.parseColor(color)
}
