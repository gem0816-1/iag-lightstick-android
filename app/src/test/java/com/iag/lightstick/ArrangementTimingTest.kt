package com.iag.lightstick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ArrangementTimingTest {
    @Test fun aShortCueAndItsBlackoutAreScheduledBetweenPreviewTicks() {
        val arrangement = LightingArrangement(
            1, "Test", "", 1_000L, 120.0, 1, false,
            tracks = listOf(ArrangementTrack("main", "Main", 1, true), ArrangementTrack("muted", "Muted", 2, false)),
            events = listOf(
                ArrangementEvent("short", "main", 105L, 8L, "#00FF00", ArrangementEffect.SOLID, 500L),
                ArrangementEvent("disabled", "muted", 102L, 1L, "#FF0000", ArrangementEffect.SOLID, 500L),
            ),
        )
        val timing = StoredArrangement("test", arrangement).timing
        assertEquals(5L, timing.nextDelayMs(100L))
        assertEquals(8L, timing.nextDelayMs(105L))
        assertEquals(33L, timing.nextDelayMs(113L))
        assertEquals(3L, timing.nextDelayMs(100L, 2f))
        assertEquals(10L, timing.nextDelayMs(100L, 0.5f))
    }

    @Test fun rrnnTimelineAndLampUseTheSameFractionalBoundaries() {
        val cue = RrnnCue("color", 0.1052, 0.006, "#FF0000")
        val rrnn = RrnnPayload("Test", null, "BV1xx411c7mD", 1, "", 1.0, listOf(cue))
        val arrangement = rrnn.toDisplayArrangement()
        val event = arrangement.events.single()
        val timing = StoredArrangement("rrnn", arrangement, rrnn = rrnn).timing
        assertEquals(106L, event.startMs)
        assertEquals(112L, event.endMs)
        assertEquals(1L, timing.nextDelayMs(105L))
        assertEquals(6L, timing.nextDelayMs(106L))
        assertNull(StageCompile.active(rrnn.fxs, 0.105))
        assertNotNull(StageCompile.active(rrnn.fxs, 0.106))
        assertNull(StageCompile.active(rrnn.fxs, 0.112))
    }
}
