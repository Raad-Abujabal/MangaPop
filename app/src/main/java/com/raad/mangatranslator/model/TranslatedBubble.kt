package com.raad.mangatranslator.model

import android.graphics.Rect

data class TranslatedBubble(
    val bounds: Rect,
    val originalText: String,
    val translatedText: String,
    val originalLineHeight: Float = 0f,
    val lineCount: Int = 1,
    val backgroundColor: Int = 0xFFFAFAFA.toInt(),
    val textColor: Int = 0xFF111111.toInt(),
    val cavityLeft: Int = 0,
    val cavityTop: Int = 0,
    val cavityRight: Int = 0,
    val cavityBottom: Int = 0,
    val isUniformBalloon: Boolean = false
) {
    val hasValidCavity: Boolean
        get() = cavityRight > cavityLeft && cavityBottom > cavityTop
}
