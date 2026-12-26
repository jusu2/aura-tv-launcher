package com.gathin.tvhome.home

import com.gathin.tvhome.MainActivity
/**
 * Explicit, pure JVM-testable state machine replacing implicit boolean flag soup in `MainActivity`.
 * Enforces deterministic lifecycle phase and focus-restoration invariants across out-of-order
 * `onNewIntent(CATEGORY_HOME)`, async package reloads, modal dismissals, and memory trims.
 */
class HomeStateMachine(initialColumns: Int = 4) {
    enum class LifecyclePhase { CREATED, STARTED, RESUMED, PAUSED, STOPPED, DESTROYED }
    enum class LibraryReturn { FOOTER, TOP_BAR, VPN_PILL }
    enum class FocusIntent { NONE, HOME_RESET, LIBRARY_FOOTER }

    sealed class RestoreTarget {
        object HomeFirst : RestoreTarget()
        object LibraryFooter : RestoreTarget()
        data class Tile(val position: Int) : RestoreTarget()
    }

    var phase: LifecyclePhase = LifecyclePhase.CREATED
        private set
    var columns: Int = initialColumns
    var lastFocused: Int = 0
    var lastFocusedKey: String? = null
    var focusIntent: FocusIntent = FocusIntent.NONE
        private set
    var libraryReturn: LibraryReturn = LibraryReturn.FOOTER
    var pillsShown: Boolean = false
    var tilesReady: Boolean = false
        private set
    var orderLoaded: Boolean = false
    var settingsRecreationPending: Boolean = false
    var firstFrameReported: Boolean = false
        private set
    var pendingArtworkFocusKey: String? = null
    var packageSequence: Int = 0
    var networkRequest: Int = 0
    var liveSettingsSeq: Int = 0

    val isStarted: Boolean get() = phase == LifecyclePhase.STARTED || phase == LifecyclePhase.RESUMED || phase == LifecyclePhase.PAUSED
    val isResumed: Boolean get() = phase == LifecyclePhase.RESUMED
    val isStopped: Boolean get() = phase == LifecyclePhase.STOPPED
    val isLibraryFocusPending: Boolean get() = focusIntent == FocusIntent.LIBRARY_FOOTER
    val isHomeFocusPending: Boolean get() = focusIntent == FocusIntent.HOME_RESET

    fun onStart() { phase = LifecyclePhase.STARTED }
    fun onResume() { phase = LifecyclePhase.RESUMED }
    fun onPause() { phase = LifecyclePhase.PAUSED; networkRequest++ }
    fun onStop() { phase = LifecyclePhase.STOPPED }
    fun onDestroy() { phase = LifecyclePhase.DESTROYED }

    fun onTilesLoading() { tilesReady = false }

    /** Marks tiles ready; returns true once on the very first frame for `reportFullyDrawn()`. */
    fun onTilesReady(): Boolean {
        tilesReady = true
        if (firstFrameReported) return false
        firstFrameReported = true
        return true
    }

    fun onTilesLoadFailed(hasExistingApps: Boolean) {
        tilesReady = hasExistingApps
    }

    /** Home key always supersedes pending library focus and anchors back to slot 0. */
    fun onHomeIntent(firstKey: String?) {
        focusIntent = FocusIntent.HOME_RESET
        lastFocused = 0
        lastFocusedKey = firstKey
    }

    fun onLibraryOpened(origin: LibraryReturn = LibraryReturn.FOOTER) {
        if (focusIntent == FocusIntent.LIBRARY_FOOTER) focusIntent = FocusIntent.NONE
        libraryReturn = origin
    }

    /** Consumes the library return origin; arms footer focus restoration only when returning to footer. */
    fun onLibraryClosed(): LibraryReturn {
        val ret = libraryReturn
        libraryReturn = LibraryReturn.FOOTER
        if (ret == LibraryReturn.FOOTER && focusIntent != FocusIntent.HOME_RESET) {
            focusIntent = FocusIntent.LIBRARY_FOOTER
        }
        return ret
    }

    fun onTileFocused(position: Int, key: String?) {
        if (position == 0 && focusIntent == FocusIntent.HOME_RESET) focusIntent = FocusIntent.NONE
        lastFocused = position
        lastFocusedKey = key
    }

    fun onLibraryFocused() {
        if (focusIntent == FocusIntent.LIBRARY_FOOTER) focusIntent = FocusIntent.NONE
    }

    fun clearLibraryFocusPending() {
        if (focusIntent == FocusIntent.LIBRARY_FOOTER) focusIntent = FocusIntent.NONE
    }

    /** Deterministic focus target priority: HOME_RESET > LIBRARY_FOOTER > saved key/slot. */
    fun resolveRestoreTarget(positionOfLastKey: Int): RestoreTarget = when (focusIntent) {
        FocusIntent.HOME_RESET -> RestoreTarget.HomeFirst
        FocusIntent.LIBRARY_FOOTER -> RestoreTarget.LibraryFooter
        FocusIntent.NONE -> RestoreTarget.Tile(if (positionOfLastKey >= 0) positionOfLastKey else lastFocused)
    }

    fun shouldReleaseHiddenMedia(): Boolean = phase == LifecyclePhase.STOPPED
    fun canRestoreFocus(): Boolean = isStarted && phase != LifecyclePhase.DESTROYED
    fun canApplyLiveUi(): Boolean = phase == LifecyclePhase.RESUMED
}
