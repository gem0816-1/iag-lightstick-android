package com.iag.lightstick

import kotlin.math.ceil

/** Schedule the next cue boundary as well as the regular preview/gradient sample. */
internal class ArrangementTiming(project: StoredArrangement) {
    private val resolve = project.resolve
    private val boundaries = if (resolve != null) {
        LongArray(0)
    } else {
        val arrangement = project.arrangement
        val enabledTracks = arrangement.tracks.filter { it.enabled }.map { it.id }.toSet()
        val times = arrangement.events.filter { it.trackId in enabledTracks }.flatMap { listOf(it.startMs, it.endMs) }
        (times + arrangement.durationMs).distinct().sorted().toLongArray()
    }

    fun nextDelayMs(positionMs: Long, speed: Float = 1f): Long {
        if (!speed.isFinite() || speed <= 0f) return PREVIEW_INTERVAL_MS
        val mediaDelay = resolve?.nextDelayMs(positionMs) ?: run {
            val index = boundaries.binarySearch(positionMs)
            val next = boundaries.getOrNull(if (index >= 0) index + 1 else -index - 1)
            next?.minus(positionMs) ?: PREVIEW_INTERVAL_MS
        }
        return ceil(mediaDelay.toDouble() / speed).toLong().coerceIn(1L, PREVIEW_INTERVAL_MS)
    }

    companion object {
        const val PREVIEW_INTERVAL_MS = 33L
    }
}
