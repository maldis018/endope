package dev.aldis.endope.viewer.snapshot

import dev.aldis.endope.settings.ViewerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The shutter's state and its one action, with no UI in it. It is owned by [SnapshotViewModel], so a picture being
 * saved when the screen is rebuilt (the tablet turns) still finishes and the new screen shows its thumbnail.
 *
 * Everything runs on [scope]'s dispatcher, which must be the main thread; the heavy work is [SnapshotTaker]'s.
 */
internal class SnapshotCamera(private val taker: SnapshotTaker, private val scope: CoroutineScope) {
    /**
     * @property saving a picture is being saved
     * @property lastUri the newest saved picture, whose thumbnail is shown
     * @property shots how many shots were accepted. A screen flashes when this goes up while it is on screen, and
     *   not for the count it finds when it first appears.
     * @property failures shots that did not end in a saved picture and whose message the user has not seen yet
     */
    data class State(
        val saving: Boolean = false,
        val lastUri: String? = null,
        val shots: Int = 0,
        val failures: Int = 0,
    )

    private val _state = MutableStateFlow(State())

    val state: StateFlow<State> = _state.asStateFlow()

    /** Returns when a failure has not been acknowledged by [failureShown], at once if one is waiting already. */
    suspend fun awaitFailure() {
        _state.first { it.failures > 0 }
    }

    /**
     * The message for the oldest waiting failure was shown. Call this only after it was, so a screen that goes away
     * before showing it leaves the failure for the next one.
     */
    fun failureShown() {
        _state.update { it.copy(failures = (it.failures - 1).coerceAtLeast(0)) }
    }

    /** Whether [shoot] has an effect now, given whether a picture is up and whether the link is [live]. */
    fun enabled(hasPicture: Boolean, live: Boolean): Boolean = shutterEnabled(hasPicture, _state.value.saving, live)

    /**
     * Saves [jpeg], the picture as received, shown turned by [rotationDegrees]. Returns false, doing nothing, when
     * the shutter is not enabled (no picture, the last one still being saved, or the link not [live], so the picture
     * may be stale); the caller then skips the flash and the haptic tick.
     */
    fun shoot(jpeg: ByteArray?, settings: ViewerSettings, rotationDegrees: Float, live: Boolean): Boolean {
        if (!enabled(hasPicture = jpeg != null, live = live)) return false
        _state.update { it.copy(saving = true, shots = it.shots + 1) }
        scope.launch {
            val result = try {
                taker.take(jpeg, settings, rotationDegrees)
            } finally {
                _state.update { it.copy(saving = false) }
            }
            when (result) {
                is SnapshotResult.Saved -> _state.update { it.copy(lastUri = result.uri) }
                SnapshotResult.NoPicture, SnapshotResult.Failed -> _state.update { it.copy(failures = it.failures + 1) }
            }
        }
        return true
    }
}
