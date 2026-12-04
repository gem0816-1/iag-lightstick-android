package dev.amenhancer.glass

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpticalGlassTest {
    private val size = Size(300f, 72f)
    private val density = Density(1f)

    @Test
    fun backendSeparatesSystemBlurFromRuntimeShaderAndSoftware() {
        assertEquals(OpticalGlassBackend.Tint, opticalGlassBackend(26, true))
        assertEquals(OpticalGlassBackend.Tint, opticalGlassBackend(30, true))
        assertEquals(OpticalGlassBackend.Blur, opticalGlassBackend(31, true))
        assertEquals(OpticalGlassBackend.Blur, opticalGlassBackend(32, true))
        assertEquals(OpticalGlassBackend.Shader, opticalGlassBackend(33, true))
        assertEquals(OpticalGlassBackend.Tint, opticalGlassBackend(37, false))
    }

    @Test
    fun trackMirrorsCentersAndKeepsCompanionOutOfHitTargets() {
        val ltr = SelectorTrack(size.width, density, 3, ltr = true, showCompanion = true)
        val rtl = SelectorTrack(size.width, density, 3, ltr = false, showCompanion = true)
        val end = ltr.frame(size, 2f, 0f, 0f, Offset.Zero)
        val mirrored = rtl.frame(size, 2f, 0f, 0f, Offset.Zero)
        assertEquals(size.width, end.capsule.center.x + mirrored.capsule.center.x, 0.001f)
        assertEquals(2f, rtl.index(mirrored.capsule.center.x), 0.001f)
        assertEquals(1.5f, ltr.index(end.capsule.center.x - ltr.cell / 2f), 0.001f)
        assertFalse(ltr.contains(requireNotNull(end.companion).center.x))
    }

    @Test
    fun positiveAndNegativeVelocityStretchAndShiftTheLeadingSide() {
        val track = SelectorTrack(size.width, density, 3, ltr = true, showCompanion = false)
        val rest = track.frame(size, 1f, 0f, 0f, Offset.Zero).capsule
        val press = track.frame(size, 1f, 1f, 0f, Offset.Zero).capsule
        val right = track.frame(size, 1f, 1f, 1f, Offset.Zero).capsule
        val left = track.frame(size, 1f, 1f, -1f, Offset.Zero).capsule
        assertTrue(press.height > rest.height)
        assertTrue(right.height < press.height)
        assertTrue(right.width > press.width)
        assertTrue(right.center.x > press.center.x)
        assertTrue(left.center.x < press.center.x)
        assertEquals(right.width, left.width, 0.001f)
    }
}
