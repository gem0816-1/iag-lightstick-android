package dev.amenhancer.glass

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The analytic velocity spring recovered from CoolApk 16.7.0's LiquidGlassTabPanelKt.m9667.
 * Evidence: capture/2026-11-10/coolapk-replication/code-inner/; this is not a device result.
 */
object CoolapkMotionPhysics {
    const val VelocityDampingRatio = 0.5f
    const val VelocityStiffness = 300f
    const val MaximumFrameSeconds = 0.064f
    const val IdleThreshold = 0.01f

    data class State(val value: Float, val velocity: Float)

    fun step(
        value: Float,
        velocity: Float,
        target: Float,
        elapsedSeconds: Float,
        dampingRatio: Float = VelocityDampingRatio,
        stiffness: Float = VelocityStiffness,
    ): State {
        if (!value.isFinite() || !velocity.isFinite() || !target.isFinite()) {
            return State(if (target.isFinite()) target else 0f, 0f)
        }
        if (!elapsedSeconds.isFinite() || !dampingRatio.isFinite() || !stiffness.isFinite()) {
            return State(value, velocity)
        }
        val dt = elapsedSeconds.coerceIn(0f, MaximumFrameSeconds)
        if (dt == 0f || stiffness <= 0f) return State(value, velocity)
        val omega = sqrt(stiffness)
        val damping = dampingRatio.coerceAtLeast(0f)
        val displacement = value - target
        if (damping < 0.999f) {
            val decay = damping * omega
            val frequency = omega * sqrt(1f - damping * damping)
            val sineCoefficient = (velocity + decay * displacement) / frequency
            val envelope = exp(-decay * dt)
            val angle = dt * frequency
            val cosine = cos(angle)
            val sine = sin(angle)
            return State(
                target + (displacement * cosine + sineCoefficient * sine) * envelope,
                envelope * ((-decay * displacement + frequency * sineCoefficient) * cosine +
                    (-decay * sineCoefficient - frequency * displacement) * sine),
            )
        }
        if (damping <= 1.001f) {
            val coefficient = omega * displacement + velocity
            val envelope = exp(-omega * dt)
            return State(
                target + (displacement + coefficient * dt) * envelope,
                envelope * (velocity - omega * coefficient * dt),
            )
        }
        val root = sqrt(damping * damping - 1f)
        val slow = -omega * (damping - root)
        val fast = -omega * (damping + root)
        val first = (velocity - fast * displacement) / (slow - fast)
        val second = displacement - first
        val slowEnvelope = exp(slow * dt)
        val fastEnvelope = exp(fast * dt)
        return State(
            target + first * slowEnvelope + second * fastEnvelope,
            slow * first * slowEnvelope + fast * second * fastEnvelope,
        )
    }
}
