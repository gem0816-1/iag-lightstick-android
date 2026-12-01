package dev.amenhancer.glass

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/** Independently expressed rules verified against the 16.7.0 carrier and original code bytes. */
object CoolapkNavigationPolicy {
    const val MaxWidthDp = 480f
    const val LabelSp = 10
    const val LabelLineSp = 12
    const val IconDp = 24
    const val PressedScale = 1.3928572f
    const val AccentPressedScale = 1.2f
    const val ReferenceBlurDp = 8f
    const val BackgroundLensDp = 24f
    const val ThumbLensHeightDp = 10f
    const val ThumbLensAmountDp = 14f

    enum class Axis { Horizontal, Vertical }
    data class Claim(val axis: Axis, val anchorX: Float)
    data class Finish(val settle: Int, val commit: Int?)

    // TabPanelKt m9665/m9649: vertical claims are valid; their first X sample is anchored in place.
    fun claim(startX: Float, startY: Float, x: Float, y: Float, slop: Float): Claim? {
        if (!startX.isFinite() || !startY.isFinite() || !x.isFinite() || !y.isFinite()) return null
        val threshold = if (slop.isFinite()) slop.coerceAtLeast(0f) else 0f
        val dx = x - startX
        val dy = y - startY
        if (max(abs(dx), abs(dy)) <= threshold) return null
        return if (abs(dx) >= abs(dy)) Claim(Axis.Horizontal, startX + sign(dx) * min(abs(dx), threshold))
        else Claim(Axis.Vertical, x)
    }

    // n19.m25173: hit-cell centre plus displacement from the claimed anchor, in logical slots.
    fun dragValue(hit: Int, anchorX: Float, x: Float, cellWidth: Float, ltr: Boolean, selectable: List<Int>): Float {
        if (selectable.isEmpty() || !cellWidth.isFinite() || cellWidth <= 0f || !anchorX.isFinite() || !x.isFinite()) return hit.toFloat()
        val value = hit + (x - anchorX) / cellWidth * if (ltr) 1f else -1f
        return value.coerceIn(selectable.first().toFloat(), selectable.last().toFloat())
    }

    // m9663/m9655: a tap can reselect; a drag back to the original selection does not commit.
    fun finish(initial: Int, hit: Int, value: Float, claimed: Boolean, valid: Boolean, selectable: List<Int>): Finish {
        if (!valid || selectable.isEmpty()) return Finish(initial, null)
        if (!claimed) return Finish(hit, hit)
        val requested = if (value.isFinite()) value.roundToInt() else initial
        val target = selectable.minByOrNull { abs(it.toLong() - requested.toLong()) } ?: initial
        return Finish(target, target.takeUnless { it == initial })
    }
}
