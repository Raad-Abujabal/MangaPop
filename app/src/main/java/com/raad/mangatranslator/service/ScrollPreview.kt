package com.raad.mangatranslator.service

import android.graphics.Bitmap
import android.graphics.Rect
import com.raad.mangatranslator.model.TranslatedBubble
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** One completed manga viewport. No screenshot or raw color samples are retained. */
internal class ScrollPreview private constructor(
    val frame: FrameSignature,
    private val top: Int,
    private val regions: List<Region>
) {
    private class Region(val box: Rect, val digest: ByteArray, val bubble: TranslatedBubble)

    companion object {
        // Keep extra pixel work bounded even for hundreds of returned boxes.
        private const val MAX_REGIONS = 8

        suspend fun build(bitmap: Bitmap, frame: FrameSignature, top: Int,
                          bubbles: List<TranslatedBubble>): ScrollPreview? {
            if (frame.readingMode != "manga" || frame.exactDigest == null || bubbles.isEmpty()) return null
            val w = bitmap.width
            val h = bitmap.height
            if (w != frame.width || h != frame.height) return null
            val hasher = Hasher(w)
            val regions = ArrayList<Region>()
            var available = w.toLong() * h / 2
            // Prefer central bubbles. Their context is more likely to stay in view.
            for (b in bubbles.sortedBy { kotlin.math.abs(it.bounds.centerY() - top - h / 2) }) {
                coroutineContext.ensureActive()
                if (regions.size == MAX_REGIONS) break
                val box = Rect(b.bounds)
                if (box.isEmpty || b.translatedText.isBlank()) continue
                if (b.hasValidCavity) box.union(b.cavityLeft, b.cavityTop, b.cavityRight, b.cavityBottom)
                box.offset(0, -top)
                box.inset(-maxOf(32, w / 12), -maxOf(32, h / 20))
                if (box.left < 0 || box.top < 0 || box.right > w || box.bottom > h) continue
                val area = box.width().toLong() * box.height()
                if (area > available) continue
                available -= area
                val digest = hasher.hash(bitmap, box) ?: continue
                regions.add(Region(box, digest, b.copy(bounds = Rect(b.bounds))))
            }
            return if (regions.isEmpty()) null else ScrollPreview(frame, top, regions)
        }

        /** Progressive provider boxes take precedence. Never merge into the final result. */
        fun combine(fresh: List<TranslatedBubble>, prior: List<TranslatedBubble>): List<TranslatedBubble> {
            if (prior.isEmpty()) return fresh
            return fresh + prior.filter { old -> fresh.none { Rect.intersects(it.bounds, old.bounds) } }
        }
    }

    suspend fun match(bitmap: Bitmap, current: FrameSignature, cropTop: Int, dy: Int): List<TranslatedBubble> {
        if (dy == 0 || dy !in -frame.height..frame.height || top != cropTop ||
            !frame.sameViewport(current) || current.exactDigest == null ||
            frame.isVisuallyIdentical(current) || bitmap.width != frame.width ||
            bitmap.height != frame.height) return emptyList()
        val hasher = Hasher(frame.width)
        val hits = ArrayList<TranslatedBubble>()
        for (region in regions) {
            val moved = Rect(region.box).apply { offset(0, dy) }
            if (moved.top < 0 || moved.bottom > frame.height) continue
            val hash = hasher.hash(bitmap, moved) ?: continue
            if (!region.digest.contentEquals(hash)) continue
            val b = region.bubble
            val bounds = Rect(b.bounds).apply { offset(0, dy) }
            hits.add(if (b.hasValidCavity) b.copy(bounds = bounds,
                cavityTop = b.cavityTop + dy, cavityBottom = b.cavityBottom + dy)
                else b.copy(bounds = bounds))
        }
        return hits
    }

    private class Hasher(width: Int) {
        private val sha = MessageDigest.getInstance("SHA-256")
        private val stripe = IntArray(width * 16)
        private val packed = ByteBuffer.allocate(stripe.size * 4).order(ByteOrder.nativeOrder())
        private val words = packed.asIntBuffer()

        suspend fun hash(image: Bitmap, area: Rect): ByteArray? {
            val w = area.width()
            sha.reset()
            var dark = 255
            var light = 0
            for (y in area.top until area.bottom step 16) {
                coroutineContext.ensureActive()
                val rows = minOf(16, area.bottom - y)
                image.getPixels(stripe, 0, w, area.left, y, w, rows)
                // Contrast only rejects flat patches. Every pixel enters SHA-256.
                if (light - dark < 40) for (i in 0 until w * rows step 11) {
                    val green = (stripe[i] ushr 8) and 255
                    dark = minOf(dark, green)
                    light = maxOf(light, green)
                }
                words.position(0)
                words.put(stripe, 0, w * rows)
                sha.update(packed.array(), 0, 4 * w * rows)
            }
            return if (light - dark >= 40) sha.digest() else null
        }
    }
}
