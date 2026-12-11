package com.iag.lightstick

import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Rect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PlayerTransitionTest {
    @Test fun reversingDuringOpeningKeepsTheSameMorphAndSharedBounds() {
        val frames = Channel<Long>(Channel.UNLIMITED)
        val frameClock = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(frames.receive())
        }
        val normalMotion = object : MotionDurationScale { override val scaleFactor = 1f }
        runBlocking(frameClock + normalMotion) {
            val motion = newMotion()
            motion.setExpanded(true)
            yield()
            repeat(4) { frames.send(it * 16_666_667L); yield() }
            assertTrue(motion.progress > 0f && motion.progress < 1f)
            val intermediate = motion.progress
            motion.setExpanded(false)
            assertEquals(intermediate, motion.progress, 0f)
            repeat(90) { frames.send((it + 4) * 16_666_667L); yield() }
            assertEquals(0f, motion.progress, 0f)
            assertEquals(elements, motion.sourceElements)
        }
    }

    @Test fun missingMiniLayoutUsesScreenTravelAndStillAllowsDismiss() = runBlocking(clock + noMotion) {
        val motion = AmPlayerMotionState(this, 1f, fallbackTravel = 800f)
        motion.setExpanded(true)
        yield()
        motion.beginDrag()
        motion.dragBy(120f)
        assertEquals(120f, motion.offset, 0.001f)
        var dismissed = false
        motion.endDrag(0f, fromMini = false) { dismissed = true }
        assertTrue(dismissed)
    }

    private val clock = object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0L)
    }
    private val noMotion = object : MotionDurationScale { override val scaleFactor = 0f }
    private val mini = Rect(16f, 750f, 384f, 793f)
    private val elements = PlayerElements(
        artwork = Rect(32f, 756f, 62f, 786f),
        title = Rect(70f, 758f, 290f, 775f),
        toggle = Rect(313f, 760f, 338f, 785f),
    )

    private fun kotlinx.coroutines.CoroutineScope.newMotion() =
        AmPlayerMotionState(this, 1f, fallbackTravel = 800f).also {
            it.miniBounds = mini
            it.miniElements = elements
        }

    @Test fun zeroAnimationAndRepeatedOpenCloseReachExactEndpoints() = runBlocking(clock + noMotion) {
        val motion = newMotion()
        repeat(3) {
            motion.setExpanded(true)
            yield()
            assertEquals(1f, motion.progress, 0f)
            motion.beginDrag()
            motion.dragBy(120f)
            val beforeDismiss = motion.offset
            assertEquals(120f, beforeDismiss, 0.001f)
            var dismissed = false
            motion.endDrag(0f, fromMini = false) { dismissed = true }
            assertTrue(dismissed)
            motion.setExpanded(false)
            assertEquals(beforeDismiss, motion.offset, 0.001f)
            yield()
            assertEquals(0f, motion.progress, 0f)
            assertEquals(750f, motion.offset, 0f)
        }
    }

    @Test fun aShortDragReturnsToThePlayerAndClosingUsesTheCurrentDockPlacement() = runBlocking(clock + noMotion) {
        val motion = newMotion()
        motion.setExpanded(true)
        yield()
        motion.beginDrag()
        motion.dragBy(20f)
        motion.endDrag(0f, fromMini = false) { fail("Small drags should return to the player") }
        yield()
        assertEquals(1f, motion.progress, 0f)
        val compactMini = Rect(66f, 800f, 384f, 843f)
        motion.miniBounds = compactMini
        motion.setExpanded(false)
        assertEquals(compactMini, motion.source)
        yield()
        assertEquals(0f, motion.progress, 0f)
    }

    @Test fun draggingUpFromTheMiniFollowsTheFingerAndReleasesToFullScreen() = runBlocking(clock + noMotion) {
        val motion = newMotion()
        motion.beginDrag()
        motion.setExpanded(true)
        motion.dragBy(-180f)
        assertEquals(180f / mini.top, motion.progress, 0.001f)
        motion.endDrag(0f, fromMini = true) { fail("Deliberate upward drags expand the player") }
        yield()
        assertEquals(1f, motion.progress, 0f)
    }
}
