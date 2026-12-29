package com.raad.mangatranslator.engine

/** Caller serializes access. Same-position requests use the normal OCR path;
 * the capture service already caches exact full frames. A shifted identical
 * crop can reuse the recognizer output, but never the previous screen geometry.
 */
internal class ShiftedOcrReuse<T> {
    private data class Entry<T>(
        val key: UniformOcrCrop.Fingerprint, val x: Int, val y: Int, val value: T
    )
    private var entry: Entry<T>? = null

    fun find(key: UniformOcrCrop.Fingerprint, x: Int, y: Int): T? {
        val prior = entry ?: return null
        return prior.value.takeIf { prior.key == key && (prior.x != x || prior.y != y) }
    }

    fun put(key: UniformOcrCrop.Fingerprint, x: Int, y: Int, value: T) {
        entry = Entry(key, x, y, value)
    }

    fun clear() { entry = null }
}
