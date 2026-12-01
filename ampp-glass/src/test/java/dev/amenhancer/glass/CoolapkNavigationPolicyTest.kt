package dev.amenhancer.glass

import org.junit.Assert.*
import org.junit.Test

class CoolapkNavigationPolicyTest {
    private val slots = listOf(0, 1, 2, 3)

    @Test fun slopUsesLargestAxisAndEqualityDoesNotClaim() {
        assertNull(CoolapkNavigationPolicy.claim(0f, 0f, 8f, 8f, 8f))
        assertNull(CoolapkNavigationPolicy.claim(0f, 0f, 7f, 7f, 8f))
        val claim = CoolapkNavigationPolicy.claim(10f, 10f, 24f, 11f, 8f)!!
        assertEquals(CoolapkNavigationPolicy.Axis.Horizontal, claim.axis)
        assertEquals(18f, claim.anchorX, 0f)
    }

    @Test fun verticalClaimStartsAtCurrentXAndCanThenMoveHorizontally() {
        val claim = CoolapkNavigationPolicy.claim(10f, 10f, 12f, 30f, 8f)!!
        assertEquals(CoolapkNavigationPolicy.Axis.Vertical, claim.axis)
        assertEquals(1f, CoolapkNavigationPolicy.dragValue(1, claim.anchorX, 12f, 80f, true, slots), 0f)
        assertEquals(2f, CoolapkNavigationPolicy.dragValue(1, claim.anchorX, 92f, 80f, true, slots), 0f)
    }

    @Test fun reverseClaimSubtractsSlopAndRtlMirrorsSlotTravel() {
        val claim = CoolapkNavigationPolicy.claim(100f, 0f, 70f, 0f, 8f)!!
        assertEquals(92f, claim.anchorX, 0f)
        assertEquals(0.725f, CoolapkNavigationPolicy.dragValue(1, 92f, 70f, 80f, true, slots), .00001f)
        assertEquals(1.275f, CoolapkNavigationPolicy.dragValue(1, 92f, 70f, 80f, false, slots), .00001f)
    }

    @Test fun aTapPreviewsAndCommitsTheHitIncludingReselection() {
        assertEquals(CoolapkNavigationPolicy.Finish(2, 2), CoolapkNavigationPolicy.finish(0, 2, 0f, false, true, slots))
        assertEquals(CoolapkNavigationPolicy.Finish(2, 2), CoolapkNavigationPolicy.finish(2, 2, 2f, false, true, slots))
    }

    @Test fun draggingBackToInitialSettlesWithoutAnotherCallback() {
        assertEquals(CoolapkNavigationPolicy.Finish(1, null), CoolapkNavigationPolicy.finish(1, 3, 1.2f, true, true, slots))
        assertEquals(CoolapkNavigationPolicy.Finish(3, 3), CoolapkNavigationPolicy.finish(1, 1, 2.7f, true, true, slots))
    }

    @Test fun cancelReturnsToInitialWithoutCommittingPreview() {
        assertEquals(CoolapkNavigationPolicy.Finish(0, null), CoolapkNavigationPolicy.finish(0, 3, 2.8f, true, false, slots))
        assertEquals(CoolapkNavigationPolicy.Finish(0, null), CoolapkNavigationPolicy.finish(0, 3, 3f, false, false, slots))
    }

    @Test fun nearestSelectableSkipsDisabledAndKeepsEarlierTie() {
        val selectable = listOf(0, 2, 3)
        assertEquals(CoolapkNavigationPolicy.Finish(0, 0), CoolapkNavigationPolicy.finish(3, 2, 1f, true, true, selectable))
        assertEquals(3f, CoolapkNavigationPolicy.dragValue(1, 0f, 900f, 80f, true, selectable), 0f)
        assertEquals(0f, CoolapkNavigationPolicy.dragValue(1, 0f, -900f, 80f, true, selectable), 0f)
    }

    @Test fun invalidMeasurementsCannotGenerateNonFiniteMotion() {
        assertNull(CoolapkNavigationPolicy.claim(Float.NaN, 0f, 20f, 0f, 8f))
        assertEquals(1f, CoolapkNavigationPolicy.dragValue(1, 0f, 1f, 0f, true, slots), 0f)
        assertEquals(CoolapkNavigationPolicy.Finish(1, null), CoolapkNavigationPolicy.finish(1, 2, Float.NaN, true, true, slots))
    }
}
