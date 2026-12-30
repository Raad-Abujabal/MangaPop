package com.raad.mangatranslator.service

/** OS grant and process connection can disagree after the user stops the app. */
internal enum class ScrollMode { OFF, DISCONNECTED, PAUSED, FOLLOWING }

internal object ReadingSession {
    const val PREFS = "raad_translator_prefs"
    const val FOLLOW = "pref_follow_scroll"

    fun mode(configured: Boolean, connected: Boolean, follow: Boolean): ScrollMode = when {
        !follow -> ScrollMode.PAUSED
        connected -> ScrollMode.FOLLOWING
        configured -> ScrollMode.DISCONNECTED
        else -> ScrollMode.OFF
    }

    // All listeners and Android lifecycle callbacks use the main looper.
    private val listeners = mutableSetOf<() -> Unit>()
    fun observe(callback: () -> Unit) { listeners.add(callback) }
    fun remove(callback: () -> Unit) { listeners.remove(callback) }
    fun update() { listeners.toList().forEach { it() } }
}
