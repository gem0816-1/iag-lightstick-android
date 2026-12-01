package dev.amenhancer.glass

import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.MotionDurationScale
import com.kyant.backdrop.catalog.utils.DampedDragAnimation
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CoolapkMotionInteractionTest {
    private class DurationScale(override var scaleFactor: Float) : MotionDurationScale
    private val immediateClock = object : MonotonicFrameClock {
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0L)
    }
    private fun motion(scope: CoroutineScope) = DampedDragAnimation(scope, 0f, 0f..3f, .001f,
        1f, 1.5f, {}, {}, { _, _ -> }, pressedScaleY = 1.45f, coolapkMotion = true)
    private suspend fun drain() { repeat(40) { yield() } }
    private fun assertIdle(m: DampedDragAnimation, target: Float) {
        assertEquals(target, m.value, 0f)
        assertEquals(target, m.targetValue, 0f)
        assertEquals(0f, m.velocity, 0f)
        assertEquals(0f, m.pressProgress, 0f)
        assertEquals(1f, m.scaleX, 0f)
        assertEquals(1f, m.scaleY, 0f)
        assertEquals(DampedDragAnimation.Phase.Idle, m.phase)
    }

    @Test fun zeroDurationScaleCannotLeaveAFrameLoopOrObsoleteSelectionAlive() =
        runBlocking(immediateClock + DurationScale(0f)) {
            withTimeout(5000) {
                val m = motion(this)
                repeat(40) { m.animateToValue((it % 4).toFloat()) }
                drain()
                assertIdle(m, 3f)
                m.press()
                repeat(1000) { m.updateValue(it / 500f) }
                m.release()
                m.updateValue(0f)
                drain()
                assertIdle(m, 1.998f)
                assertFalse(coroutineContext[Job]!!.children.any { it.isActive })
            }
        }

    @Test fun selectionMovesWithoutInventingAPointerPress() {
        val clock = BroadcastFrameClock()
        runBlocking(clock + DurationScale(1f)) {
            withTimeout(5000) {
                val m = motion(this)
                m.animateToValue(3f)
                repeat(8) { yield(); clock.sendFrame(it * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                assertTrue(m.value > 0f && m.value < 3f)
                assertEquals(0f, m.pressProgress, 0f)
                assertEquals(1f, m.scaleX, 0f)
                assertEquals(0f, m.velocity, 0f)
                repeat(240) { yield(); clock.sendFrame((it + 8) * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                assertIdle(m, 3f)
            }
        }
    }

    @Test fun aNewPointerInteractionCannotBeResetByTheOldFlight() {
        val clock = BroadcastFrameClock()
        runBlocking(clock + DurationScale(1f)) {
            withTimeout(5000) {
                val m = motion(this)
                var frame = 0L
                suspend fun advance(count: Int) {
                    repeat(count) { yield(); clock.sendFrame(frame++ * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                }
                m.press(); m.updateValue(3f); advance(6)
                assertEquals(DampedDragAnimation.Phase.Dragging, m.phase)
                m.settleToValue(3f, trackDeformationVelocity = true); advance(3)
                assertTrue(m.pressProgress > .5f)
                assertEquals(DampedDragAnimation.Phase.Settling, m.phase)
                m.press(); advance(2)
                assertEquals(DampedDragAnimation.Phase.Preview, m.phase)
                assertTrue(m.pressProgress > .5f)
                m.updateValue(0f)
                m.settleToValue(0f, trackDeformationVelocity = true)
                advance(360)
                assertIdle(m, 0f)
                assertFalse(coroutineContext[Job]!!.children.any { it.isActive })
            }
        }
    }

    @Test fun disablingMotionDuringDragStopsTheVelocityLoopAndFinishesSettlement() {
        val clock = BroadcastFrameClock()
        val duration = DurationScale(1f)
        runBlocking(clock + duration) {
            withTimeout(5000) {
                val m = motion(this)
                m.press(); m.updateValue(3f)
                repeat(8) { yield(); clock.sendFrame(it * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                duration.scaleFactor = 0f
                m.settleToValue(2f, trackDeformationVelocity = true)
                repeat(8) { yield(); clock.sendFrame((it + 8) * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                assertIdle(m, 2f)
                assertFalse(coroutineContext[Job]!!.children.any { it.isActive })
            }
        }
    }

    @Test fun cancellingTheOwnerCannotLeaveAPerFrameVelocityWriter() {
        val clock = BroadcastFrameClock()
        runBlocking(clock + DurationScale(1f)) {
            withTimeout(5000) {
                val owner = SupervisorJob(coroutineContext[Job])
                val m = motion(CoroutineScope(coroutineContext + owner))
                m.press(); m.updateValue(3f)
                repeat(8) { yield(); clock.sendFrame(it * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                owner.cancelAndJoin()
                val stoppedPosition = m.value
                repeat(4) { yield(); clock.sendFrame((it + 8) * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                assertEquals(stoppedPosition, m.value, 0f)
                assertEquals(0f, m.velocity, 0f)
                assertFalse(owner.children.any { it.isActive })
            }
        }
    }
    @Test fun previewMovesToTheHitCellWithoutClaimingADragOrTrackingVelocity() {
        val clock = BroadcastFrameClock()
        runBlocking(clock + DurationScale(1f)) {
            withTimeout(5000) {
                val m = motion(this)
                var frame = 0L
                suspend fun advance(count: Int) {
                    repeat(count) { yield(); clock.sendFrame(frame++ * 16_666_667L); Snapshot.sendApplyNotifications(); drain() }
                }
                m.press()
                m.previewToValue(2f)
                advance(8)
                assertEquals(DampedDragAnimation.Phase.Preview, m.phase)
                assertTrue(m.value > 0f && m.value < 2f)
                assertEquals(2f, m.targetValue, 0f)
                assertEquals(0f, m.velocity, 0f)
                m.settleToValue(2f, trackDeformationVelocity = false)
                advance(300)
                assertIdle(m, 2f)
                assertFalse(coroutineContext[Job]!!.children.any { it.isActive })
            }
        }
    }

}
