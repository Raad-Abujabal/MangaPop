package com.raad.mangatranslator.view

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateInterpolator
import com.raad.mangatranslator.engine.GeometricReadingOrder
import com.raad.mangatranslator.engine.LineRect
import com.raad.mangatranslator.model.TranslatedBubble
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class GhostTranslationOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class RenderableBubble(
        val maskRectF: RectF,           // 100% covers original source text to prevent bleed-through
        val staticLayout: StaticLayout,  // Formatted Arabic text layout
        val strokeLayout: StaticLayout?, // Outline stroke layout (Manga mode only)
        val textPaint: TextPaint,        // Dedicated TextPaint for this bubble
        val bgColor: Int,
        val textColor: Int,
        val borderColor: Int,
        val cornerRadius: Float,
        val textLeft: Float,
        val textTop: Float,
        val isNovel: Boolean,
        val drawBorder: Boolean = true,
        val overflowText: String? = null
    )

    companion object {
        /**
         * Finds the nearest vertical Y boundary below `currentBounds` that shares horizontal column overlap.
         * Uses `LineRect` (pure Kotlin fields) so it works identically on device and in JVM unit tests
         * where `android.graphics.Rect` constructor/methods are stubs.
         */
        fun findNextVerticalObstacleLimit(
            currentBounds: LineRect,
            allBounds: List<LineRect>,
            currentIndex: Int,
            viewScreenY: Int,
            padV: Float,
            minClearancePx: Float
        ): Float? {
            var closestTop: Float? = null
            for (j in allBounds.indices) {
                if (j == currentIndex) continue
                val other = allBounds[j]
                if (other.top <= currentBounds.top) continue
                val hOverlap = min(currentBounds.right, other.right) - max(currentBounds.left, other.left)
                val minW = max(1, min(currentBounds.width, other.width))
                if (hOverlap > minW * 0.25f) {
                    val otherRelTop = other.top - viewScreenY
                    val limit = otherRelTop.toFloat() - padV - minClearancePx
                    if (closestTop == null || limit < closestTop) {
                        closestTop = limit
                    }
                }
            }
            return closestTop
        }

        /**
         * Hikari-style Arabic Comic Diamond/Oval Line Shaper:
         * Shapes multi-word Arabic dialogue into a balanced diamond/oval silhouette (shorter first/last
         * lines, wider middle lines) so text fits naturally inside round/oval speech balloons instead of
         * hitting the curved corners of the balloon.
         */
        fun shapeArabicComicLines(text: String, targetLineCount: Int = 0): String {
            val cleaned = text.replace(Regex("""\s+"""), " ").trim()
            if (cleaned.isEmpty()) return ""
            val words = cleaned.split(" ")
            if (words.size <= 3 || cleaned.length <= 16) return cleaned

            val totalChars = cleaned.length
            val linesCount = if (targetLineCount >= 2) {
                targetLineCount.coerceIn(2, 6)
            } else {
                when {
                    totalChars <= 28 -> 2
                    totalChars <= 52 -> 3
                    totalChars <= 85 -> 4
                    else -> 5
                }.coerceAtMost(words.size)
            }
            if (linesCount <= 1) return cleaned

            // Relative line width weights forming a convex oval/diamond profile:
            // e.g. for 3 lines: [0.78, 1.0, 0.78], for 4 lines: [0.75, 1.0, 1.0, 0.75]
            val weights = FloatArray(linesCount) { idx ->
                if (linesCount == 2) {
                    if (idx == 0) 0.92f else 0.88f
                } else if (idx == 0 || idx == linesCount - 1) {
                    0.76f
                } else {
                    1.0f
                }
            }
            val weightSum = weights.sum()
            val targetCharsPerLine = FloatArray(linesCount) { idx ->
                (totalChars * (weights[idx] / weightSum)).coerceAtLeast(4f)
            }

            val resultLines = mutableListOf<String>()
            var wordIdx = 0
            for (lineIdx in 0 until linesCount) {
                if (wordIdx >= words.size) break
                if (lineIdx == linesCount - 1) {
                    resultLines.add(words.subList(wordIdx, words.size).joinToString(" "))
                    wordIdx = words.size
                    break
                }
                val sb = StringBuilder()
                val targetLen = targetCharsPerLine[lineIdx]
                val remainingLines = linesCount - lineIdx
                while (wordIdx < words.size - (remainingLines - 1)) {
                    val nextWord = words[wordIdx]
                    val candidateLen = if (sb.isEmpty()) nextWord.length else sb.length + 1 + nextWord.length
                    if (sb.isNotEmpty() && candidateLen > targetLen * 1.18f) {
                        break
                    }
                    if (sb.isNotEmpty()) sb.append(" ")
                    sb.append(nextWord)
                    wordIdx++
                    if (sb.length >= targetLen * 0.92f) break
                }
                if (sb.isNotEmpty()) {
                    resultLines.add(sb.toString())
                }
            }
            if (wordIdx < words.size) {
                val tail = words.subList(wordIdx, words.size).joinToString(" ")
                if (resultLines.isNotEmpty()) {
                    resultLines[resultLines.lastIndex] = resultLines.last() + " " + tail
                } else {
                    resultLines.add(tail)
                }
            }
            return resultLines.joinToString("\n")
        }
    }

    private data class LayoutKey(
        val bubble: TranslatedBubble, val y: Int, val obstacle: Float?, val fontSp: Float,
        val novel: Boolean, val density: Float, val screenWidth: Int, val fontScale: Float,
        val mangaEnvelope: RectF? = null
    )
    // View-local, main thread only. No bitmaps or persistent capture data.
    private val layouts = object : LinkedHashMap<LayoutKey, RenderableBubble>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<LayoutKey, RenderableBubble>) =
            size > 48
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        layouts.clear()
        rebuildLayouts()
        invalidate()
    }

    private val bubbles = mutableListOf<TranslatedBubble>()
    private val renderableBubbles = mutableListOf<RenderableBubble>()
    private var currentAlpha = 1f
    private var fadeAnimator: ValueAnimator? = null
    private var userFontSizeSp = 15f
    private var readingMode = "novel" // "novel" or "manga"

    // Background solid mask paint
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    // Border paint (for non-uniform manga speech balloons / narration boxes)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun setUserFontSize(sizeSp: Float) {
        if (userFontSizeSp != sizeSp) {
            userFontSizeSp = sizeSp
            rebuildLayouts()
            invalidate()
        }
    }

    fun getUserFontSize(): Float = userFontSizeSp

    fun setReadingMode(mode: String) {
        if (readingMode != mode) {
            readingMode = mode
            rebuildLayouts()
            invalidate()
        }
    }

    fun getReadingMode(): String = readingMode

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    private var afterDraw: ((Int) -> Unit)? = null

    fun updateMeasured(value: List<TranslatedBubble>, callback: (Int) -> Unit) {
        afterDraw = callback
        updateBubbles(value)
        invalidate()
    }

    fun updateBubbles(newBubbles: List<TranslatedBubble>) {
        fadeAnimator?.cancel()
        if (newBubbles.isEmpty()) {
            afterDraw = null
            bubbles.clear()
            renderableBubbles.clear()
            currentAlpha = 1f
            invalidate()
            return
        }

        if (bubbles == newBubbles && renderableBubbles.isNotEmpty()) {
            // Content identical, do not re-layout or trigger visual jitter
            return
        }

        bubbles.clear()
        // Preserve incoming order for the identical-update fast path and own
        // mutable Rects so a later caller mutation cannot invalidate the comparison.
        bubbles.addAll(newBubbles.map { it.copy(bounds = Rect(it.bounds)) })
        rebuildLayouts()
        currentAlpha = 1f
        invalidate()
    }

    fun clearWithFade(onEnd: (() -> Unit)? = null) {
        if (bubbles.isEmpty() || currentAlpha == 0f) {
            bubbles.clear()
            renderableBubbles.clear()
            invalidate()
            onEnd?.invoke()
            return
        }

        fadeAnimator?.cancel()
        fadeAnimator = ValueAnimator.ofFloat(currentAlpha, 0f).apply {
            duration = 100
            interpolator = AccelerateInterpolator()
            addUpdateListener {
                currentAlpha = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    bubbles.clear()
                    renderableBubbles.clear()
                    currentAlpha = 1f
                    invalidate()
                    onEnd?.invoke()
                }
            })
            start()
        }
    }

    fun clearImmediately() {
        afterDraw = null
        fadeAnimator?.cancel()
        fadeAnimator = null
        bubbles.clear()
        renderableBubbles.clear()
        currentAlpha = 1f
        visibility = View.VISIBLE
        invalidate()
    }

    fun hasVisibleBubbles(): Boolean = renderableBubbles.isNotEmpty()

    private val windowScreenLoc = IntArray(2)

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val oldY = windowScreenLoc[1]
        getLocationOnScreen(windowScreenLoc)
        if (windowScreenLoc[1] != oldY) {
            rebuildLayouts()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) {
            rebuildLayouts()
        }
    }

    /**
     * Converts SP directly taking user's system font scale into account.
     */
    private fun spToPx(sp: Float): Float {
        val dm = resources.displayMetrics
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, dm)
    }

    /**
     * Pre-calculates and measures all StaticLayouts ahead of time.
     * In Manga mode, uses detected speech balloon cavity bounds (`hasValidCavity`) + borderless
     * inpainting when inside a uniform speech balloon (`isUniformBalloon`), plus diamond/oval
     * Arabic comic line shaping for a clean native scanlation appearance.
     */
    // Only use a cavity whose sampled uniform background contains the source
    // box. Cap expansion even if a detector supplies a very large cavity.
    // A collision between candidate envelopes disables expansion for both.
    private fun mangaEnvelopes(items: List<TranslatedBubble>, screenY: Int, w: Int, h: Int): List<RectF> {
        fun clipped(r: RectF): RectF {
            if (!r.intersect(0f, 0f, w.toFloat(), h.toFloat())) r.setEmpty()
            return r
        }
        val source = items.map { b ->
            RectF(b.bounds.left.toFloat(), (b.bounds.top - screenY).toFloat(),
                b.bounds.right.toFloat(), (b.bounds.bottom - screenY).toFloat())
        }
        val expanded = items.mapIndexed { i, b ->
            val r = source[i]
            if (!b.isUniformBalloon || !b.hasValidCavity || r.isEmpty) return@mapIndexed RectF(r)
            val c = RectF(b.cavityLeft.toFloat(), (b.cavityTop - screenY).toFloat(),
                b.cavityRight.toFloat(), (b.cavityBottom - screenY).toFloat())
            if (!c.contains(r)) return@mapIndexed RectF(r)
            RectF(max(c.left, r.left - r.width() * 0.35f),
                max(c.top, r.top - r.height() * 0.28f),
                min(c.right, r.right + r.width() * 0.35f),
                min(c.bottom, r.bottom + r.height() * 0.28f))
        }
        return expanded.mapIndexed { i, r ->
            val collision = expanded.indices.any { j -> j != i && RectF.intersects(r, expanded[j]) }
            clipped(RectF(if (collision) source[i] else r))
        }
    }

    fun rebuildLayouts() {
        renderableBubbles.clear()
        if (bubbles.isEmpty()) return

        getLocationOnScreen(windowScreenLoc)
        val viewScreenY = windowScreenLoc[1]

        val dm = resources.displayMetrics
        val density = dm.density
        val isNovel = readingMode == "novel"

        // Sort bubbles in column-aware reading order (RTL columns for Manga, LTR columns for Novels)
        val boxes = bubbles.map {
            GeometricReadingOrder.Box(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom, it.translatedText, it)
        }
        val sorted = GeometricReadingOrder.sortBoxes(boxes, isRtl = !isNovel)
        val orderedBubbles = sorted.map { it.tag as TranslatedBubble }

        val allBounds = if (!isNovel) emptyList() else orderedBubbles.map {
            LineRect(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom, "")
        }

        val mangaLimits = if (isNovel) emptyList() else mangaEnvelopes(
            orderedBubbles, viewScreenY, width.takeIf { it > 0 } ?: dm.widthPixels,
            height.takeIf { it > 0 } ?: dm.heightPixels)

        for (i in orderedBubbles.indices) {
            val bubble = orderedBubbles[i]
            val origBounds = bubble.bounds
            val origW = origBounds.right - origBounds.left
            val origH = origBounds.bottom - origBounds.top
            if (origW <= 0 || origH <= 0) continue
            val safe = if (isNovel) null else mangaLimits[i]
            if (safe?.isEmpty == true) continue

            val padV = if (isNovel) 3f * density else min(3.5f * density, checkNotNull(safe).height() * 0.08f)
            // Only novels can grow downwards. Manga already uses the bounded
            // envelope above, including collisions. A new distant bubble must
            // not evict an unchanged layout as every stream chunk arrives.
            val nextTopLimit = if (!isNovel) null else findNextVerticalObstacleLimit(
                currentBounds = allBounds[i],
                allBounds = allBounds,
                currentIndex = i,
                viewScreenY = viewScreenY,
                padV = padV,
                minClearancePx = 2f * density
            )

            // Geometry can change when a lower bubble arrives. Reuse the layout
            // only if the collision limit and all per-bubble inputs still match.
            val key = LayoutKey(bubble.copy(bounds = Rect(origBounds), originalText = ""),
                viewScreenY, nextTopLimit, userFontSizeSp, isNovel,
                density, dm.widthPixels, resources.configuration.fontScale, safe?.let { RectF(it) })
            val prior = layouts[key]
            if (prior != null) {
                renderableBubbles.add(prior)
                continue
            }
            val isHeadline = isNovel && (bubble.originalLineHeight >= spToPx(22f) || (origH >= spToPx(28f) && bubble.lineCount <= 1))
            val isButtonOrShort = isNovel && (origW < dm.widthPixels * 0.45f && bubble.lineCount <= 1)
            val alignment = if (isNovel) {
                if (isButtonOrShort) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
            } else {
                Layout.Alignment.ALIGN_CENTER
            }

            val bubbleTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                isSubpixelText = true
                typeface = if (isNovel) {
                    if (isHeadline) Typeface.create("sans-serif", Typeface.BOLD) else Typeface.create("sans-serif", Typeface.NORMAL)
                } else {
                    Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
            }

            // Outline stroke paint for Manga mode only
            val strokePaint = if (!isNovel) {
                TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 1.5f * density
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                    isSubpixelText = true
                    typeface = bubbleTextPaint.typeface
                }
            } else null

            // Padding calculation: clean inpainting padding covering original text without bleeding
            val padH = if (isNovel) 5f * density else min(5f * density, checkNotNull(safe).width() * 0.08f)
            // Use expanded balloon cavity when available in Manga mode so Arabic text can utilize
            // the full interior of the speech balloon while the mask stays strictly over the source text
            val relTop = origBounds.top - viewScreenY
            val relBottom = origBounds.bottom - viewScreenY

            val maskLeft = safe?.left ?: (origBounds.left.toFloat() - padH)
            val maskTop = safe?.top ?: (relTop.toFloat() - padV)
            val maskRight = safe?.right ?: (origBounds.right.toFloat() + padH)
            var maskBottom = safe?.bottom ?: (relBottom.toFloat() + padV)

            val layoutLeft = maskLeft
            val layoutRight = maskRight

            val availableWidth = max(if (isNovel) 16 else 1, (layoutRight - layoutLeft - padH * 2).toInt())
            val availableHeight = max(if (isNovel) 12 else 1, (maskBottom - maskTop - padV * 2).toInt())

            // Shape Arabic comic text into a balanced diamond/oval silhouette for tall/round Manga balloons
            val aspectRatio = availableHeight.toFloat() / max(1, availableWidth).toFloat()
            var formattedText = if (!isNovel && aspectRatio >= 0.55f && bubble.translatedText.length >= 18) {
                shapeArabicComicLines(bubble.translatedText)
            } else {
                bubble.translatedText
            }

            // 2. Best-fit StaticLayout with adaptive font scaling and line limits
            val userScale = userFontSizeSp / 15f
            var textPx = if (isNovel && bubble.originalLineHeight > 0f) {
                (bubble.originalLineHeight * 0.77f * userScale).coerceIn(spToPx(11f), spToPx(55f))
            } else if (!isNovel) {
                // Area-aware initial font sizing for Manga bubbles scaled by userFontSizeSp
                val area = (availableWidth * availableHeight).toFloat()
                val charCount = max(1, formattedText.length)
                val idealPx = sqrt(area / (charCount * 1.15f)) * userScale
                idealPx.coerceIn(spToPx(11f), spToPx(max(18f, userFontSizeSp + 4f)))
            } else {
                spToPx(userFontSizeSp)
            }
            bubbleTextPaint.textSize = textPx

            val lineSpacingMul = if (isNovel) 1.22f else 1.04f
            val maxSafeBottom = if (isNovel) {
                nextTopLimit ?: (maskBottom + spToPx(36f))
            } else {
                // Never enlarge a manga overlay to accommodate a long translation.
                maskBottom
            }
            val maxAllowedHeight = max(availableHeight, (maxSafeBottom - maskTop - padV * 2).toInt())

            fun measureAt(px: Float): StaticLayout {
                bubbleTextPaint.textSize = px
                return buildStaticLayout(formattedText, bubbleTextPaint, availableWidth, isNovel,
                    Int.MAX_VALUE, alignment)
            }
            var staticLayout = measureAt(textPx)
            val minReadablePx = if (isNovel) spToPx(10f) else spToPx(9f)
            val stepPx = spToPx(0.5f)
            if (isNovel) {
                while (textPx > minReadablePx && staticLayout.height > maxAllowedHeight) {
                    textPx = max(minReadablePx, textPx - stepPx)
                    staticLayout = measureAt(textPx)
                }
            } else if (staticLayout.height > maxAllowedHeight) {
                // Test the floor once. If it fits, bisect the same 0.5sp ladder.
                // StaticLayout holds the paint by reference. Restore the winning size.
                val initialPx = textPx
                textPx = minReadablePx
                staticLayout = measureAt(textPx)
                if (staticLayout.height <= maxAllowedHeight) {
                    var tooLarge = 0
                    var fits = kotlin.math.ceil((initialPx - minReadablePx) / stepPx).toInt()
                    while (fits - tooLarge > 1) {
                        val mid = (fits + tooLarge) / 2
                        val px = max(minReadablePx, initialPx - mid * stepPx)
                        val candidate = measureAt(px)
                        if (candidate.height <= maxAllowedHeight) {
                            fits = mid
                            textPx = px
                            staticLayout = candidate
                        } else tooLarge = mid
                    }
                    bubbleTextPaint.textSize = textPx
                }
            }

            // Decorative line breaks must never cost a complete translation.
            if (!isNovel && staticLayout.height > maxAllowedHeight) {
                val natural = bubble.translatedText.replace('\n', ' ').replace('\r', ' ')
                if (natural != formattedText) {
                    formattedText = natural
                    staticLayout = buildStaticLayout(natural, bubbleTextPaint, availableWidth, false,
                        Int.MAX_VALUE, alignment)
                }
            }

            var finalMaxLines = Int.MAX_VALUE
            var overflowText: String? = null
            if (!isNovel && staticLayout.height > maxAllowedHeight) {
                overflowText = bubble.translatedText
                // Keep as many *whole* Arabic lines as fit. Android handles RTL,
                // combining marks and truncation. The reader retains the original.
                var lines = 0
                while (lines < staticLayout.lineCount &&
                    staticLayout.getLineBottom(lines) <= maxAllowedHeight) lines++
                if (lines == 0 && staticLayout.getLineBottom(0) > maskBottom - maskTop) {
                    // Even one line would be vertically clipped at the 9sp floor.
                    formattedText = "…"
                }
                finalMaxLines = max(1, lines)
                staticLayout = buildStaticLayout(formattedText, bubbleTextPaint, availableWidth, false,
                    finalMaxLines, alignment)
            } else if (staticLayout.height > maxAllowedHeight) {
                finalMaxLines = max(1, (maxAllowedHeight / (bubbleTextPaint.textSize * lineSpacingMul)).toInt())
                staticLayout = buildStaticLayout(
                    text = formattedText,
                    paint = bubbleTextPaint,
                    width = availableWidth,
                    isNovel = isNovel,
                    maxLines = finalMaxLines,
                    alignment = alignment
                )
            }

            // Adjust mask bounds: cover both original text AND the newly rendered Arabic layout
            val requiredHeight = staticLayout.height + padV * 2
            if (isNovel && requiredHeight > (maskBottom - maskTop)) {
                val expandedBottom = maskTop + requiredHeight
                maskBottom = min(expandedBottom, maxSafeBottom)
            } else if (isNovel && nextTopLimit != null && maskBottom > nextTopLimit && nextTopLimit > relBottom.toFloat()) {
                maskBottom = nextTopLimit
            }

            val finalLeft = maskLeft
            val finalRight = maskRight
            val finalMaskRectF = RectF(finalLeft, maskTop, finalRight, maskBottom)

            // Determine background & text luminance
            val bgR = Color.red(bubble.backgroundColor)
            val bgG = Color.green(bubble.backgroundColor)
            val bgB = Color.blue(bubble.backgroundColor)
            val bgLum = (0.299f * bgR + 0.587f * bgG + 0.114f * bgB) / 255f
            val isDark = bgLum < 0.5f

            val txtR = Color.red(bubble.textColor)
            val txtG = Color.green(bubble.textColor)
            val txtB = Color.blue(bubble.textColor)
            val txtLum = (0.299f * txtR + 0.587f * txtG + 0.114f * txtB) / 255f
            val contrast = abs(bgLum - txtLum)

            // Seamless Hikari-style inpainting: suppress artificial border when inside a uniform speech balloon!
            val drawBorder = !isNovel && !bubble.isUniformBalloon
            val borderColor = if (isDark) Color.parseColor("#424756") else Color.parseColor("#D4D8E0")
            val preferredRadius = if (isNovel) {
                3f * density
            } else if (bubble.isUniformBalloon) {
                (min(finalMaskRectF.width(), finalMaskRectF.height()) * 0.42f).coerceIn(10f, 36f)
            } else {
                (min(finalMaskRectF.width(), finalMaskRectF.height()) * 0.25f).coerceIn(8f, 20f)
            }

            // Round only the verified spare area. With a tight OCR box the old
            // rounded corners left the first and last glyphs of the source visible.
            val cornerRadius = if (isNovel) preferredRadius else {
                val insetX = min(origBounds.left - maskLeft, maskRight - origBounds.right)
                val insetY = min(relTop - maskTop, maskBottom - relBottom)
                min(preferredRadius, max(insetX, insetY).coerceAtLeast(0f))
            }

            val textColor = if (isNovel && contrast > 0.28f) {
                bubble.textColor
            } else {
                if (isDark) Color.parseColor("#F5F6F8") else Color.parseColor("#141619")
            }
            val strokeColor = if (isDark) Color.parseColor("#101216") else Color.parseColor("#FFFFFF")

            val strokeLayout = if (!isNovel && strokePaint != null) {
                strokePaint.textSize = bubbleTextPaint.textSize
                strokePaint.color = strokeColor
                buildStaticLayout(formattedText, strokePaint, availableWidth, false, finalMaxLines, alignment)
            } else null

            val textLeft = if (isNovel) {
                finalMaskRectF.left + padH
            } else {
                finalMaskRectF.left + (finalMaskRectF.width() - staticLayout.width) / 2f
            }
            val innerH = finalMaskRectF.height() - padV * 2
            val textTop = if (!isNovel || (isButtonOrShort && staticLayout.height < innerH)) {
                finalMaskRectF.top + padV + (innerH - staticLayout.height) / 2f
            } else {
                finalMaskRectF.top + padV
            }

            renderableBubbles.add(
                RenderableBubble(
                    maskRectF = finalMaskRectF,
                    staticLayout = staticLayout,
                    strokeLayout = strokeLayout,
                    textPaint = bubbleTextPaint,
                    bgColor = bubble.backgroundColor,
                    textColor = textColor,
                    borderColor = borderColor,
                    cornerRadius = cornerRadius,
                    textLeft = textLeft,
                    textTop = textTop,
                    isNovel = isNovel,
                    drawBorder = drawBorder,
                    overflowText = overflowText
                ).also { layouts[key] = it }
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (renderableBubbles.isEmpty() || currentAlpha <= 0f) return

        val needsLayer = currentAlpha < 0.999f
        val saveCount = if (needsLayer) {
            canvas.saveLayerAlpha(0f, 0f, width.toFloat(), height.toFloat(), (currentAlpha * 255).toInt())
        } else {
            0
        }

        for (item in renderableBubbles) {
            // 1. Draw solid background mask (erasing original foreign text completely)
            bgPaint.color = item.bgColor
            canvas.drawRoundRect(item.maskRectF, item.cornerRadius, item.cornerRadius, bgPaint)

            // The outline is centered on the edge, so clip it as well as the text.
            canvas.save()
            canvas.clipRect(item.maskRectF)
            // 2. Draw border only for non-uniform Manga boxes (suppress for uniform balloons for seamless inpainting)
            if (!item.isNovel && item.drawBorder) {
                borderPaint.color = item.borderColor
                canvas.drawRoundRect(item.maskRectF, item.cornerRadius, item.cornerRadius, borderPaint)
            }

            canvas.translate(item.textLeft, item.textTop)

            // Draw outline stroke in Manga mode
            item.strokeLayout?.draw(canvas)

            // Draw primary text
            item.textPaint.color = item.textColor
            item.staticLayout.draw(canvas)
            canvas.restore()
        }

        if (needsLayer) {
            canvas.restoreToCount(saveCount)
        }
        val done = afterDraw
        afterDraw = null
        done?.invoke(renderableBubbles.size)
    }

    private fun buildStaticLayout(
        text: CharSequence,
        paint: TextPaint,
        width: Int,
        isNovel: Boolean,
        maxLines: Int = Int.MAX_VALUE,
        alignment: Layout.Alignment = if (isNovel) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_CENTER
    ): StaticLayout {
        val lineSpacingMultiplier = if (isNovel) 1.22f else 1.04f

        // Use ANYRTL_LTR so Arabic paragraphs that begin with a Latin proper noun, number,
        // or bracket still layout right-to-left with right alignment in Novel mode.
        val builder = StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width))
            .setAlignment(alignment)
            .setTextDirection(TextDirectionHeuristics.ANYRTL_LTR)
            .setLineSpacing(0f, lineSpacingMultiplier)
            .setIncludePad(false)
        if (maxLines < Int.MAX_VALUE) {
            builder.setMaxLines(maxLines)
            builder.setEllipsize(TextUtils.TruncateAt.END)
        }
        return builder.build()
    }

    override fun onDetachedFromWindow() {
        afterDraw = null
        layouts.clear()
        super.onDetachedFromWindow()
        fadeAnimator?.cancel()
        fadeAnimator = null
        bubbles.clear()
        renderableBubbles.clear()
    }

    // Accessor for unit testing
    fun getRenderableBubbles(): List<RenderableBubble> = renderableBubbles

    /** Only the currently rendered page; no history or persistent text. */
    fun overflowCount(): Int = renderableBubbles.count { it.overflowText != null }

    fun getOverflowTranslations(): List<String> = renderableBubbles.mapNotNull { it.overflowText }
}
