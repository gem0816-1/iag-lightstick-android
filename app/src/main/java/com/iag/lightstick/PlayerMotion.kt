package com.iag.lightstick

import kotlin.math.exp

/** Pure geometry for the mini-to-player surface; layout is measured only at its endpoints. */
internal object PlayerMotion {
    fun progress(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f

    /** AM++ FragmentPhoneGlassPolicy.navigationExit, independent of dock collapse. */
    fun navigationExit(value: Float, extent: Float) =
        (1f - exp(-20f * progress(value))) * extent.coerceAtLeast(0f)

    fun miniAlpha(value: Float): Float {
        return 1f - smoothStep(progress(value) / 0.16f)
    }

    fun controlsAlpha(value: Float): Float {
        // The title and transport glyph cross the fixed controls as they approach the mini.
        return smoothStep((progress(value) - 0.86f) / 0.14f)
    }

    private fun smoothStep(value: Float): Float {
        val p = value.coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)
    }

    /** Dragging and automatic transitions use a single expansion coordinate. */
    fun dragProgress(value: Float, deltaPx: Float, travelPx: Float): Float =
        if (!deltaPx.isFinite() || !travelPx.isFinite() || travelPx <= 0f) progress(value)
        else progress(progress(value) - deltaPx / travelPx)

    data class ArtworkFrame(val x: Float, val y: Float, val scaleX: Float, val scaleY: Float)
    fun artwork(value: Float, sourceX: Float, sourceY: Float, sourceWidth: Float, sourceHeight: Float,
        targetX: Float, targetY: Float, targetWidth: Float, targetHeight: Float, targetScale: Float): ArtworkFrame {
        val p = progress(value)
        val endWidth = targetWidth * targetScale
        val endHeight = targetHeight * targetScale
        val endX = targetX + (targetWidth - endWidth) / 2f
        val endY = targetY + (targetHeight - endHeight) / 2f
        return ArtworkFrame(sourceX + (endX - sourceX) * p, sourceY + (endY - sourceY) * p,
            (sourceWidth + (endWidth - sourceWidth) * p) / targetWidth.coerceAtLeast(1f),
            (sourceHeight + (endHeight - sourceHeight) * p) / targetHeight.coerceAtLeast(1f))
    }
    data class Frame(val x: Float, val y: Float, val scaleX: Float, val scaleY: Float, val corner: Float)
    fun frame(progress: Float, width: Float, height: Float,
        left: Float, top: Float, miniWidth: Float, miniHeight: Float): Frame {
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        if (width <= 0f || height <= 0f || miniWidth <= 0f || miniHeight <= 0f)
            return Frame(0f, height.coerceAtLeast(0f) * (1f - p), 1f, 1f, 0f)
        return Frame(left * (1f - p), top * (1f - p),
            miniWidth / width + (1f - miniWidth / width) * p,
            miniHeight / height + (1f - miniHeight / height) * p, miniHeight / 2f * (1f - p))
    }
    fun sheetOffset(progress: Float, miniTop: Float): Float {
        val p = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 1f
        return (if (miniTop.isFinite()) miniTop.coerceAtLeast(0f) else 0f) * (1f - p)
    }
    fun shouldDismiss(distancePx: Float, velocityPx: Float, density: Float): Boolean {
        if (distancePx <= 0f || velocityPx < -900f * density) return false
        return distancePx > 96f * density || velocityPx > 900f * density
    }
    fun cover(widthDp: Float, heightDp: Float, fontScale: Float): Float =
        minOf((widthDp - 48f).coerceAtLeast(0f), (heightDp - 390f * fontScale.coerceAtLeast(1f)).coerceAtLeast(112f), 400f)
}
