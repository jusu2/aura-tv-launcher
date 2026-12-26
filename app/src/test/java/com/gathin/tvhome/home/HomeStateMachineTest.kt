package com.gathin.tvhome.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeStateMachineTest {
    @Test fun enforcesLifecyclePhasesAndMediaReleaseInvariant() {
        val sm = HomeStateMachine(5)
        assertEquals(HomeStateMachine.LifecyclePhase.CREATED, sm.phase)
        assertFalse(sm.shouldReleaseHiddenMedia())
        assertFalse(sm.canApplyLiveUi())

        sm.onStart()
        assertTrue(sm.isStarted)
        assertFalse(sm.canApplyLiveUi())

        sm.onResume()
        assertTrue(sm.isResumed)
        assertTrue(sm.canApplyLiveUi())

        val reqBeforePause = sm.networkRequest
        sm.onPause()
        assertFalse(sm.isResumed)
        assertEquals(reqBeforePause + 1, sm.networkRequest)

        sm.onStop()
        assertTrue(sm.isStopped)
        assertTrue(sm.shouldReleaseHiddenMedia())
        assertFalse(sm.canRestoreFocus())

        sm.onDestroy()
        assertFalse(sm.shouldReleaseHiddenMedia())
    }

    @Test fun homeIntentSupersedesPendingLibraryFocusDeterministically() {
        val sm = HomeStateMachine()
        sm.onStart(); sm.onResume()
        sm.onLibraryOpened(HomeStateMachine.LibraryReturn.FOOTER)
        assertEquals(HomeStateMachine.LibraryReturn.FOOTER, sm.onLibraryClosed())
        assertTrue(sm.isLibraryFocusPending)
        assertEquals(HomeStateMachine.RestoreTarget.LibraryFooter, sm.resolveRestoreTarget(3))

        // Pressing Home while library focus return is queued must reset to slot 0!
        sm.onHomeIntent("pkg.first")
        assertTrue(sm.isHomeFocusPending)
        assertFalse(sm.isLibraryFocusPending)
        assertEquals(HomeStateMachine.RestoreTarget.HomeFirst, sm.resolveRestoreTarget(3))

        // Landing on tile 0 clears HOME_RESET intent
        sm.onTileFocused(0, "pkg.first")
        assertFalse(sm.isHomeFocusPending)
        assertEquals(HomeStateMachine.RestoreTarget.Tile(2), sm.resolveRestoreTarget(2))
    }

    @Test fun topBarLibraryReturnDoesNotArmFooterFocus() {
        val sm = HomeStateMachine()
        sm.onLibraryOpened(HomeStateMachine.LibraryReturn.TOP_BAR)
        assertEquals(HomeStateMachine.LibraryReturn.TOP_BAR, sm.onLibraryClosed())
        assertFalse(sm.isLibraryFocusPending)
    }

    @Test fun reportsFirstFrameExactlyOnce() {
        val sm = HomeStateMachine()
        assertTrue(sm.onTilesReady())
        assertFalse(sm.onTilesReady())
        assertTrue(sm.firstFrameReported)
    }
}
