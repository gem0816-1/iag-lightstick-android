package com.iag.lightstick

import java.net.URI
import kotlin.math.abs

internal data class BiliVideoRef(val id: String, val page: Int?) {
    companion object {
        private val videoId = Regex("BV[0-9A-Za-z]{8,12}")
        private val videoPath = Regex("/video/(${videoId.pattern})/?")
        private val hosts = setOf("bilibili.com", "www.bilibili.com", "m.bilibili.com")

        fun parse(value: String?): BiliVideoRef? {
            if (value.isNullOrBlank() || value.length > 2048) return null
            if (videoId.matches(value)) return BiliVideoRef(value, null)
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() !in setOf("http", "https") ||
                uri.host?.lowercase() !in hosts || uri.rawUserInfo != null
            ) return null
            val id = videoPath.matchEntire(uri.rawPath.orEmpty())?.groupValues?.get(1) ?: return null
            val page = uri.rawQuery.orEmpty().split('&')
                .filter { it.startsWith("p=") }
                .singleOrNull()?.substringAfter('=')?.toIntOrNull()?.takeIf { it > 0 }
            return BiliVideoRef(id, page)
        }
    }
}

internal data class BiliMediaSource(
    val session: Long,
    val mediaId: String?,
    val videoFromId: BiliVideoRef?,
    val videoFromUri: BiliVideoRef?,
) {
    fun conflictsWith(expected: BiliVideoRef?): Boolean {
        return differs(videoFromId, videoFromUri) || differs(videoFromId, expected) || differs(videoFromUri, expected)
    }

    private fun differs(a: BiliVideoRef?, b: BiliVideoRef?): Boolean =
        a != null && b != null && (a.id != b.id || (a.page != null && b.page != null && a.page != b.page))
}

internal enum class BiliPlaybackKind { PLAYING, PAUSED, BUFFERING, STOPPED, UNKNOWN }

internal data class BiliPlaybackSample(
    val kind: BiliPlaybackKind,
    val positionMs: Long,
    val updatedAtMs: Long,
    val speed: Float,
    val projected: Boolean = false,
)

internal enum class BiliFollowStatus {
    WAITING_FOR_LISTENER, ACCESS_REVOKED, NO_SESSION, MULTIPLE_SESSIONS,
    VIDEO_MISMATCH, NO_POSITION, PLAYING, PAUSED, BUFFERING, STOPPED, ENDED,
}

internal data class BiliFollowReading(
    val generation: Long,
    val status: BiliFollowStatus,
    val positionMs: Long,
    val offsetMs: Long,
    val emitFrame: Boolean = false,
    val forceOutput: Boolean = false,
)

/** A single Bilibili session owns the clock. New sources always start a new output phase. */
internal class BiliMediaTimeline(
    private val durationMs: Long,
    initialPositionMs: Long,
    private val expectedVideo: BiliVideoRef?,
    initialOffsetMs: Long = 0L,
    private val nowMs: () -> Long,
) {
    private var source: BiliMediaSource? = null
    private var blocked = BiliFollowStatus.WAITING_FOR_LISTENER
    private var positionMs = initialPositionMs.coerceIn(0L, durationMs)
    private var offsetMs = initialOffsetMs.coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
    private var latestRawUpdateMs = 0L
    private var lastSample: BiliPlaybackSample? = null
    private var rejectedSample: BiliPlaybackSample? = null
    private var lastStatus = blocked
    private var resetPhase = false

    var generation = 0L
        private set

    fun select(next: BiliMediaSource) {
        if (source == next) return
        source = next
        invalidate()
        latestRawUpdateMs = 0L
        lastSample = null
        rejectedSample = null
    }

    fun block(reason: BiliFollowStatus) {
        if (source != null || blocked != reason) invalidate()
        blocked = reason
        source = null
    }

    private fun invalidate() {
        generation++
        resetPhase = true
    }

    fun adjustOffset(deltaMs: Long) {
        val next = (offsetMs + deltaMs.coerceIn(-2 * MAX_OFFSET_MS, 2 * MAX_OFFSET_MS))
            .coerceIn(-MAX_OFFSET_MS, MAX_OFFSET_MS)
        if (next != offsetMs) {
            offsetMs = next
            resetPhase = true
        }
    }

    fun read(fromGeneration: Long, sample: BiliPlaybackSample?): BiliFollowReading? {
        if (fromGeneration != generation) return null
        val selected = source ?: return reading(blocked)
        if (selected.conflictsWith(expectedVideo)) return reading(BiliFollowStatus.VIDEO_MISMATCH)
        when (sample?.kind) {
            BiliPlaybackKind.BUFFERING -> return reading(BiliFollowStatus.BUFFERING)
            BiliPlaybackKind.STOPPED -> return reading(BiliFollowStatus.STOPPED)
            BiliPlaybackKind.PLAYING, BiliPlaybackKind.PAUSED -> Unit
            else -> return reading(BiliFollowStatus.NO_POSITION)
        }
        val now = nowMs()
        if (sample == rejectedSample || sample.positionMs < 0 || sample.updatedAtMs !in 1..now ||
            (!sample.projected && sample.updatedAtMs < latestRawUpdateMs) || !sample.speed.isFinite() ||
            (sample.kind == BiliPlaybackKind.PLAYING && sample.speed <= 0f)
        ) {
            rejectedSample = sample
            return reading(BiliFollowStatus.NO_POSITION)
        }
        // Android stamps a pulled playing position with the query time. Its next raw callback
        // may carry an earlier timestamp for the same state, even though it is fresh.
        if (!sample.projected) latestRawUpdateMs = sample.updatedAtMs
        val previous = lastSample
        lastSample = sample

        if (sample.kind == BiliPlaybackKind.PAUSED) {
            if (previous != sample || lastStatus != BiliFollowStatus.PAUSED) {
                positionMs = boundedPosition(sample.positionMs.toDouble())
            }
            return reading(BiliFollowStatus.PAUSED)
        }

        val previousPosition = positionMs
        positionMs = boundedPosition(projectedPosition(sample, now))
        val ended = positionMs >= durationMs
        val needsAlignment = resetPhase || lastStatus != BiliFollowStatus.PLAYING ||
            (previous != null && sample != previous &&
                (sample.speed != previous.speed ||
                    abs(sample.positionMs - projectedPosition(previous, sample.updatedAtMs)) >= SEEK_DISCONTINUITY_MS))
        val emit = if (ended) {
            lastStatus == BiliFollowStatus.PLAYING && previousPosition < durationMs
        } else {
            needsAlignment || previousPosition != positionMs
        }
        resetPhase = false
        return reading(
            if (ended) BiliFollowStatus.ENDED else BiliFollowStatus.PLAYING,
            emitFrame = emit,
            forceOutput = emit && (needsAlignment || ended),
        )
    }

    private fun projectedPosition(sample: BiliPlaybackSample, now: Long): Double =
        sample.positionMs.toDouble() + (now - sample.updatedAtMs).toDouble() * sample.speed

    private fun boundedPosition(rawMs: Double): Long =
        (rawMs + offsetMs).coerceIn(0.0, durationMs.toDouble()).toLong()

    private fun reading(
        status: BiliFollowStatus,
        emitFrame: Boolean = false,
        forceOutput: Boolean = false,
    ): BiliFollowReading {
        lastStatus = status
        return BiliFollowReading(generation, status, positionMs, offsetMs, emitFrame, forceOutput)
    }

    companion object {
        private const val MAX_OFFSET_MS = 10_000L
        private const val SEEK_DISCONTINUITY_MS = 80.0
    }
}
