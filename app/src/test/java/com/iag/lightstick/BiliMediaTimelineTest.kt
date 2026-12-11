package com.iag.lightstick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliMediaTimelineTest {
    private var now = 10_000L
    private val video = BiliVideoRef("BV1xx411c7mD", 2)
    private val source = BiliMediaSource(1L, "media-1", video, null)

    private fun timeline(durationMs: Long = 60_000L, startMs: Long = 3_000L) =
        BiliMediaTimeline(durationMs, startMs, video) { now }.also { it.select(source) }

    private fun sample(
        kind: BiliPlaybackKind = BiliPlaybackKind.PLAYING,
        positionMs: Long = 1_000L,
        stampMs: Long = now,
        speed: Float = 1f,
    ) = BiliPlaybackSample(kind, positionMs, stampMs, speed)

    private fun BiliMediaTimeline.read(sample: BiliPlaybackSample? = null) =
        requireNotNull(read(generation, sample))

    @Test fun singleMatchingSessionStartsAutomaticallyAtKnownZero() {
        val timeline = timeline()
        val start = sample(positionMs = 0L)
        val playing = timeline.read(start)
        assertEquals(BiliFollowStatus.PLAYING, playing.status)
        assertEquals(0L, playing.positionMs)
        assertTrue(playing.emitFrame)
        assertTrue(playing.forceOutput)
        assertFalse(timeline.read(start).emitFrame)
    }

    @Test fun elapsedRealtimeUsesEachPlaybackSpeed() {
        listOf(0.5f to 1_500L, 1f to 2_000L, 2f to 3_000L).forEach { (speed, result) ->
            now = 10_000L
            val timeline = timeline()
            val playing = sample(speed = speed)
            timeline.read(playing)
            now += 1_000
            assertEquals(result, timeline.read(playing).positionMs)
        }
    }

    @Test fun aRawCallbackCanReplaceTheNewerTimestampOfAProjectedQuery() {
        val timeline = timeline()
        val projected = sample(positionMs = 2_000L).copy(projected = true)
        assertEquals(2_000L, timeline.read(projected).positionMs)
        now += 100
        val raw = sample(positionMs = 1_800L, stampMs = now - 300)
        val playing = timeline.read(raw)
        assertEquals(BiliFollowStatus.PLAYING, playing.status)
        assertEquals(2_100L, playing.positionMs)
        assertTrue(playing.emitFrame)
        assertEquals(BiliFollowStatus.NO_POSITION, timeline.read(raw.copy(updatedAtMs = now - 301)).status)
    }

    @Test fun pauseSeekAndOffsetNeverEmitUntilPlaybackResumes() {
        val timeline = timeline()
        assertTrue(timeline.read(sample()).emitFrame)
        now += 600
        val paused = sample(BiliPlaybackKind.PAUSED, positionMs = 1_500L, speed = 0f)
        assertEquals(1_500L, timeline.read(paused).positionMs)
        timeline.adjustOffset(500L)
        now += 5_000
        val still = timeline.read(paused)
        assertEquals(500L, still.offsetMs)
        assertEquals(1_500L, still.positionMs)
        assertFalse(still.emitFrame)

        val seek = sample(BiliPlaybackKind.PAUSED, positionMs = 4_000L, speed = 0f)
        assertEquals(4_500L, timeline.read(seek).positionMs)
        assertFalse(timeline.read(seek).emitFrame)
        now += 100
        val resumed = timeline.read(sample(positionMs = 4_000L))
        assertEquals(4_500L, resumed.positionMs)
        assertTrue(resumed.forceOutput)
    }

    @Test fun seeksAndSpeedChangesResetOutputPhase() {
        val timeline = timeline()
        val first = sample()
        timeline.read(first)
        now += 1_000
        assertEquals(2_000L, timeline.read(first).positionMs)
        val forward = sample(positionMs = 20_000L)
        assertTrue(timeline.read(forward).forceOutput)
        now += 200
        val backward = sample(positionMs = 800L)
        assertTrue(timeline.read(backward).forceOutput)
        now += 300
        val faster = sample(positionMs = 1_100L, speed = 2f)
        val aligned = timeline.read(faster)
        assertEquals(1_100L, aligned.positionMs)
        assertTrue(aligned.forceOutput)
        assertFalse(timeline.read(faster).forceOutput)
    }

    @Test fun unknownAndMalformedAnchorsFreezeWithoutInventingZero() {
        val timeline = timeline()
        val playing = sample(positionMs = 10_000L)
        assertEquals(10_000L, timeline.read(playing).positionMs)
        val bad = listOf(
            null, sample(BiliPlaybackKind.UNKNOWN), sample(positionMs = -1),
            sample(speed = Float.NaN), sample(speed = Float.POSITIVE_INFINITY),
            sample(speed = 0f), sample(speed = -1f), sample(stampMs = -1),
            sample(stampMs = 0), sample(stampMs = now - 1), sample(stampMs = now + 1),
        )
        bad.forEach {
            val waiting = timeline.read(it)
            assertEquals(BiliFollowStatus.NO_POSITION, waiting.status)
            assertEquals(10_000L, waiting.positionMs)
            assertFalse(waiting.emitFrame)
        }
        val future = bad.last()
        now += 100
        assertEquals(BiliFollowStatus.NO_POSITION, timeline.read(future).status)
        val recovered = timeline.read(sample(positionMs = 10_100L))
        assertTrue(recovered.forceOutput)
    }

    @Test fun bufferingAndStopHoldTheLastPosition() {
        val timeline = timeline()
        val playing = sample()
        timeline.read(playing)
        now += 500
        assertEquals(1_500L, timeline.read(playing).positionMs)
        now += 1_000
        val buffering = timeline.read(sample(BiliPlaybackKind.BUFFERING, positionMs = 10_000L))
        assertEquals(BiliFollowStatus.BUFFERING, buffering.status)
        assertEquals(1_500L, buffering.positionMs)
        assertFalse(buffering.emitFrame)
        val stopped = timeline.read(sample(BiliPlaybackKind.STOPPED))
        assertEquals(BiliFollowStatus.STOPPED, stopped.status)
        assertEquals(1_500L, stopped.positionMs)
        assertFalse(stopped.emitFrame)
    }

    @Test fun endAndOverflowClampAndAtMostOneTerminalFrameIsEmitted() {
        val timeline = timeline(durationMs = 5_000L)
        val playing = sample()
        timeline.read(playing)
        now = Long.MAX_VALUE
        val enormous = sample(positionMs = Long.MAX_VALUE, stampMs = now - 100, speed = Float.MAX_VALUE)
        timeline.adjustOffset(Long.MAX_VALUE)
        val ended = timeline.read(enormous)
        assertEquals(BiliFollowStatus.ENDED, ended.status)
        assertEquals(5_000L, ended.positionMs)
        assertTrue(ended.forceOutput)
        assertFalse(timeline.read(enormous).emitFrame)

        timeline.adjustOffset(Long.MIN_VALUE)
        val rewound = timeline.read(sample(positionMs = 1L))
        assertEquals(0L, rewound.positionMs)
        assertTrue(rewound.emitFrame)
    }

    @Test fun replacementSessionsStartAutomaticallyAndOldCallbacksAreRejected() {
        val timeline = timeline()
        val first = sample()
        val original = timeline.read(first)
        timeline.select(source.copy(session = 2L))
        assertNull(timeline.read(original.generation, first))
        val newSession = timeline.read(first)
        assertEquals(BiliFollowStatus.PLAYING, newSession.status)
        assertTrue(newSession.forceOutput)

        timeline.select(source.copy(session = 2L, mediaId = "media-2"))
        assertNull(timeline.read(newSession.generation, first))
        assertTrue(timeline.read(first).forceOutput)
    }

    @Test fun sessionLossMultipleSessionsRevocationAndStopRemoveOwnership() {
        val timeline = timeline()
        val first = sample()
        listOf(
            BiliFollowStatus.NO_SESSION, BiliFollowStatus.MULTIPLE_SESSIONS,
            BiliFollowStatus.ACCESS_REVOKED, BiliFollowStatus.WAITING_FOR_LISTENER,
        ).forEach { reason ->
            timeline.select(source)
            timeline.read(first)
            val previousGeneration = timeline.generation
            timeline.block(reason)
            assertNull(timeline.read(previousGeneration, first))
            val blocked = timeline.read(first)
            assertEquals(reason, blocked.status)
            assertFalse(blocked.emitFrame)
            assertEquals(1_000L, blocked.positionMs)
        }
    }

    @Test fun conflictsFreezeWhileUnidentifiedSingleSessionsCanFollow() {
        val timeline = timeline()
        val playing = sample()
        timeline.read(playing)
        timeline.select(source.copy(videoFromUri = video.copy(page = 3)))
        val conflict = timeline.read(playing)
        assertEquals(BiliFollowStatus.VIDEO_MISMATCH, conflict.status)
        assertFalse(conflict.emitFrame)
        timeline.select(source.copy(videoFromId = BiliVideoRef("BV2xx411c7mD", null)))
        assertEquals(BiliFollowStatus.VIDEO_MISMATCH, timeline.read(playing).status)
        timeline.select(source.copy(mediaId = null, videoFromId = null))
        assertTrue(timeline.read(playing).forceOutput)
    }

    @Test fun resumedSessionKeepsTheOffsetAfterAListenerDisconnection() {
        val timeline = BiliMediaTimeline(60_000L, 0L, video, 500L) { now }
        timeline.select(source)
        assertEquals(1_500L, timeline.read(sample()).positionMs)
        timeline.block(BiliFollowStatus.WAITING_FOR_LISTENER)
        assertFalse(timeline.read().emitFrame)
        timeline.select(source.copy(session = 2))
        val resumed = timeline.read(sample(positionMs = 7_000L))
        assertEquals(7_500L, resumed.positionMs)
        assertTrue(resumed.forceOutput)
    }

    @Test fun exactBvidAndExplicitPageAreTheOnlyComparableVideoFields() {
        assertEquals(video, BiliVideoRef.parse("https://www.bilibili.com/video/BV1xx411c7mD/?p=2&share=x"))
        assertEquals(video.copy(page = null), BiliVideoRef.parse(video.id))
        assertEquals(video.copy(page = null), BiliVideoRef.parse("https://m.bilibili.com/video/${video.id}?p=x"))
        assertEquals(video.copy(page = null), BiliVideoRef.parse("https://www.bilibili.com/video/${video.id}?p=1&p=2"))
        assertNotNull(BiliVideoRef.parse("https://bilibili.com/video/${video.id}"))
        assertNull(BiliVideoRef.parse("https://bilibili.com.example.com/video/${video.id}"))
        assertNull(BiliVideoRef.parse("https://b23.tv/${video.id}"))
        assertNull(BiliVideoRef.parse("标题 ${video.id}"))
    }
}
