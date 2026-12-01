package dev.amenhancer.glass

import org.junit.Assert.*
import org.junit.Test

class NavigationGestureSessionTest {
    @Test fun semanticReselectInvalidatesThePreviewBeforeItsOldUpCanCommit() {
        val session = NavigationGestureSession()
        val preview = session.begin()
        var commits = 0
        var releases = 0

        assertTrue(session.interrupt { releases++ })
        if (session.finish(preview)) commits++

        assertEquals(0, commits)
        assertEquals(1, releases)
        assertFalse(session.owns(preview))
    }

    @Test fun externalSelectionAndTheOldCancelOnlyFinishOnce() {
        val session = NavigationGestureSession()
        val drag = session.begin()
        var cleanups = 0

        session.interrupt { cleanups++ }
        session.interrupt { cleanups++ }
        if (session.finish(drag)) cleanups++

        assertEquals(1, cleanups)
    }

    @Test fun interruptedUpCannotTakeOwnershipFromTheNextGesture() {
        val session = NavigationGestureSession()
        val old = session.begin()
        session.interrupt {}
        val current = session.begin()

        assertFalse(session.finish(old))
        assertTrue(session.owns(current))
        assertTrue(session.finish(current))
        assertFalse(session.finish(current))
    }

    @Test fun confirmedPointerCommitDoesNotStartAnotherExternalCleanup() {
        val session = NavigationGestureSession()
        val tap = session.begin()
        var cleanups = 0

        assertTrue(session.finish(tap))
        assertFalse(session.interrupt { cleanups++ })

        assertEquals(0, cleanups)
    }
}
