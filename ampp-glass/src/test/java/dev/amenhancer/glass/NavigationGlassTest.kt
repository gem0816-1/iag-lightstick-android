package dev.amenhancer.glass

import com.kyant.shapes.RoundedCornerStyle
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.pow

class NavigationGlassTest {
    private fun rgb(value: Long) = doubleArrayOf(
        ((value shr 16) and 255).toDouble(), ((value shr 8) and 255).toDouble(), (value and 255).toDouble())
    private fun over(foreground: DoubleArray, background: DoubleArray, alpha: Double) =
        DoubleArray(3) { foreground[it] * alpha + background[it] * (1 - alpha) }
    private fun luminance(color: DoubleArray): Double {
        val linear = color.map { component ->
            val x = component / 255.0
            if (x <= 0.04045) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
        }
        return linear[0] * 0.2126 + linear[1] * 0.7152 + linear[2] * 0.0722
    }
    private fun contrast(a: DoubleArray, b: DoubleArray): Double {
        val first = luminance(a); val second = luminance(b)
        return (maxOf(first, second) + .05) / (minOf(first, second) + .05)
    }

    @Test fun opaqueLabelsMeetFourPointFiveOverContentAndSelectedIndicator() {
        val channel = listOf(0.0, 64.0, 128.0, 192.0, 255.0)
        for (dark in listOf(false, true)) {
            val palette = NavigationGlass.palette(dark)
            for (r in channel) for (g in channel) for (b in channel) {
                val surface = over(rgb(palette.surface), doubleArrayOf(r, g, b), NavigationGlass.SurfaceAlpha.toDouble())
                // Native thumb's resting 10% wash and pressed 3% black are both covered.
                val backgrounds = listOf(surface,
                    over(if (dark) rgb(0xFFFFFFFF) else rgb(0xFF000000), surface, .10),
                    over(rgb(0xFF000000), surface, .03))
                for (foreground in listOf(palette.ink, palette.accent)) for (background in backgrounds) {
                    val ratio = contrast(rgb(foreground), background)
                    assertTrue("dark=$dark content=$r,$g,$b contrast=$ratio", ratio >= 4.5)
                }
            }
        }
    }

    @Test fun worstBlackAndWhiteEndpointsRetainMarginBeyondFourPointFive() {
        val light = NavigationGlass.Light
        val underLight = over(rgb(0xFF000000), over(rgb(light.surface), rgb(0xFF000000), .88), .1)
        assertTrue(contrast(rgb(light.accent), underLight) > 4.9)
        val dark = NavigationGlass.Dark
        val underDark = over(rgb(0xFFFFFFFF), over(rgb(dark.surface), rgb(0xFFFFFFFF), .88), .1)
        assertTrue(contrast(rgb(dark.accent), underDark) > 5.2)
    }

    @Test fun onlyApi31HardwareUsesNativeBlurAndOldOrSoftwareUsesTint() {
        for (sdk in 26..30) assertFalse(NavigationGlass.supportsBlur(sdk, true))
        for (sdk in 31..37) assertTrue(NavigationGlass.supportsBlur(sdk, true))
        for (sdk in 26..37) assertFalse(NavigationGlass.supportsBlur(sdk, false))
    }

    @Test fun disablingMotionRemovesInstantScaleAsWellAsTheSpring() {
        for (value in listOf(0f, 1f, 1.5f, 2f, Float.NaN, Float.POSITIVE_INFINITY))
            assertEquals(1f, NavigationGlass.scale(false, value), 0f)
        assertEquals(1.5f, NavigationGlass.scale(true, 1.5f), 0f)
        assertEquals(1f, NavigationGlass.scale(true, Float.NaN), 0f)
    }

    @Test fun fixedBarGeometryReservesFortyEightDpPerTab() {
        assertEquals(56, NavigationGlass.HeightDp)
        assertEquals(4, NavigationGlass.PaddingDp)
        assertEquals(48, NavigationGlass.HeightDp - 2 * NavigationGlass.PaddingDp)
        assertEquals(200, NavigationGlass.minimumWidthDp(4))
        for (width in listOf(200, 240, 320, 600, 960))
            assertTrue((width - 2 * NavigationGlass.PaddingDp) / 4f >= 48f)
    }

    @Test fun shapeIsExplicitlyContinuousAndLargeFontsUseLabelsWithoutAnIconStack() {
        assertEquals(RoundedCornerStyle.Continuous, NavigationGlass.Shape.style)
        assertFalse(NavigationGlass.labelsOnly(1f))
        assertFalse(NavigationGlass.labelsOnly(1.2f))
        assertFalse(NavigationGlass.labelsOnly(1.3f))
        assertFalse(NavigationGlass.labelsOnly(2f))
        assertTrue(NavigationGlass.labelsOnly(2.1f))
    }
    @Test fun neutralVisibleInkRetainsContrastUnderTheMaximumAdditivePressHighlight() {
        for (dark in listOf(false, true)) {
            val palette = NavigationGlass.palette(dark)
            for (content in listOf(0xFF000000, 0xFFFFFFFF)) {
                val surface = over(rgb(palette.surface), rgb(content), NavigationGlass.SurfaceAlpha.toDouble())
                val highlighted = DoubleArray(3) { (surface[it] + 255 * .25).coerceAtMost(255.0) }
                assertTrue(contrast(rgb(palette.ink), highlighted) >= 4.5)
            }
        }
    }

}
