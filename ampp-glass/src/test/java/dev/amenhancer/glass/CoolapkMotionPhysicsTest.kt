package dev.amenhancer.glass

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class CoolapkMotionPhysicsTest {
    @Test fun undampedSpringMatchesItsHarmonicSolution() {
        val step = CoolapkMotionPhysics.step(1f, 0f, 0f, .05f, 0f, 4f)
        assertEquals(cos(.1).toFloat(), step.value, .000001f)
        assertEquals((-2 * sin(.1)).toFloat(), step.velocity, .000001f)
    }

    @Test fun criticalSpringMatchesKnownClosedForm() {
        val step = CoolapkMotionPhysics.step(1f, 0f, 0f, .05f, 1f, 4f)
        assertEquals((1.1 * exp(-.1)).toFloat(), step.value, .000001f)
        assertEquals((-.2 * exp(-.1)).toFloat(), step.velocity, .000001f)
    }

    @Test fun overdampedSpringMatchesItsTwoRealRoots() {
        val first = -3.0 + sqrt(5.0)
        val second = -3.0 - sqrt(5.0)
        val coefficient = -second / (first - second)
        val expected = coefficient * exp(first * .05) + (1 - coefficient) * exp(second * .05)
        val expectedRate = coefficient * first * exp(first * .05) + (1 - coefficient) * second * exp(second * .05)
        val step = CoolapkMotionPhysics.step(1f, 0f, 0f, .05f, 1.5f, 4f)
        assertEquals(expected.toFloat(), step.value, .000001f)
        assertEquals(expectedRate.toFloat(), step.velocity, .000001f)
    }

    @Test fun analyticSpringDoesNotDependOnFramePartitionBelowTheClamp() {
        for (damping in listOf(.5f, 1f, 2f)) {
            val whole = CoolapkMotionPhysics.step(2f, -.7f, 1.3f, .064f, damping, 300f)
            var split = CoolapkMotionPhysics.State(2f, -.7f)
            repeat(4) { split = CoolapkMotionPhysics.step(split.value, split.velocity, 1.3f, .016f, damping, 300f) }
            assertEquals("value damping=$damping", whole.value, split.value, .00001f)
            assertEquals("rate damping=$damping", whole.velocity, split.velocity, .0001f)
        }
    }

    @Test fun droppedFrameIsLimitedToSixtyFourMilliseconds() {
        val bounded = CoolapkMotionPhysics.step(2f, -.7f, 1.3f, .064f)
        assertEquals(bounded, CoolapkMotionPhysics.step(2f, -.7f, 1.3f, 1f))
        assertEquals(CoolapkMotionPhysics.State(2f, -.7f), CoolapkMotionPhysics.step(2f, -.7f, 1.3f, -.01f))
        assertEquals(CoolapkMotionPhysics.State(2f, -.7f), CoolapkMotionPhysics.step(2f, -.7f, 1.3f, 0f))
    }

    @Test fun zeroTargetConvergesInBothValueAndRate() {
        var state = CoolapkMotionPhysics.State(30f, -10f)
        repeat(200) { state = CoolapkMotionPhysics.step(state.value, state.velocity, 0f, 1f / 60f) }
        assertTrue(kotlin.math.abs(state.value) < CoolapkMotionPhysics.IdleThreshold)
        assertTrue(kotlin.math.abs(state.velocity) < CoolapkMotionPhysics.IdleThreshold)
    }
}
